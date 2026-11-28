package xb.link

import rx.protocol.CanId
import rx.protocol.Frame

/**
 * QB（Quick Burn）：韌體＋IO＋校正整顆燒錄的協定。照 XTune與 STX 2.3.36
 * （`SOF_Analyze`、`HexInfCenter`、`Task_SOFFlash_Process`），幀與預期回覆跟 STX 宿主產生的逐 byte 相同（見測試）。
 * 這裡只產生要送的幀和每一組的預期回覆；送出、等回覆、出錯停下由連線那一層做（XB `EcuLink`、ReX `Session`）。
 * 實驗功能：沒有在實車上驗證，失敗可能讓 ECU 停在 bootloader，要再整顆燒一次才能用。
 */
object QuickBurn {
    enum class Kind { KEY, ERASE, SEED, ADDRESS, DATA, CHECKSUM, RESET, REQUEST }

    /** 一組要送的幀（全部在 0x680），送完等一個 0x6A0 回覆。[stage]：韌體、IO 或校正。 */
    class Group(val stage: Stage, val kind: Kind, val frames: List<ByteArray>, val expected: ByteArray) {
        /** 等回覆的時間：抹除與重開比較久。 */
        val timeoutMs: Long get() = if (kind == Kind.ERASE || kind == Kind.RESET) 20_000 else 10_000
    }

    enum class Stage { FIRMWARE, IO, CALIBRATION }

    class QbException(message: String) : Exception(message)

    const val FLASH_SIZE = 0x100000
    const val PAGE = 4096
    const val CHUNK = 1024

    // ---- Intel HEX ----

    /** 解開的韌體：1 MB 位址空間，記得哪些位址有資料。 */
    class Image internal constructor(private val data: ByteArray, private val present: BooleanArray) {
        fun has(address: Int) = address in 0 until FLASH_SIZE && present[address]
        operator fun get(address: Int): Int {
            if (!has(address)) throw QbException("Firmware has no data at 0x${address.toString(16)}")
            return data[address].toInt() and 0xFF
        }
        fun u32(address: Int): Long = (0 until 4).fold(0L) { a, i -> a or (get(address + i).toLong() shl (8 * i)) }
        internal fun byteOrFF(address: Int): Byte = if (has(address)) data[address] else 0xFF.toByte()
        val addresses: Sequence<Int> get() = (0 until FLASH_SIZE).asSequence().filter { present[it] }
    }

    /** Intel HEX（韌體包解密後的文字）：逐筆核對 checksum，位址延伸記錄、重疊與結尾都要對。 */
    fun parseHex(text: String): Image {
        val data = ByteArray(FLASH_SIZE) { 0xFF.toByte() }
        val present = BooleanArray(FLASH_SIZE)
        var base = 0L
        var ended = false
        for ((n, raw) in text.removePrefix("﻿").lineSequence().withIndex()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (ended) throw QbException("Data after the end-of-file record (line ${n + 1})")
            if (line[0] != ':' || line.length < 11 || line.length % 2 == 0) throw QbException("Bad Intel HEX record (line ${n + 1})")
            val b = ByteArray((line.length - 1) / 2) { i -> line.substring(1 + 2 * i, 3 + 2 * i).toIntOrNull(16)?.toByte() ?: throw QbException("Bad hex digit (line ${n + 1})") }
            fun u(i: Int) = b[i].toInt() and 0xFF
            val count = u(0)
            if (b.size != count + 5) throw QbException("Intel HEX length mismatch (line ${n + 1})")
            if (b.fold(0) { a, x -> a + (x.toInt() and 0xFF) } and 0xFF != 0) throw QbException("Intel HEX checksum error (line ${n + 1})")
            val offset = (u(1) shl 8) or u(2)
            when (u(3)) {
                0x00 -> for (i in 0 until count) {
                    val a = base + offset + i
                    if (a < 0 || a >= FLASH_SIZE) throw QbException("Firmware data outside the 1 MB flash (line ${n + 1})")
                    if (present[a.toInt()]) throw QbException("Overlapping firmware data at 0x${a.toString(16)}")
                    present[a.toInt()] = true; data[a.toInt()] = b[4 + i]
                }
                0x01 -> ended = true
                0x02 -> { if (count != 2) throw QbException("Bad segment record"); base = (((u(4) shl 8) or u(5)).toLong()) shl 4 }
                0x04 -> { if (count != 2) throw QbException("Bad linear address record"); base = (((u(4) shl 8) or u(5)).toLong()) shl 16 }
                0x03, 0x05 -> Unit // 起始位址：燒錄用不到
                else -> throw QbException("Unknown Intel HEX record type ${u(3)} (line ${n + 1})")
            }
        }
        if (!ended) throw QbException("Intel HEX has no end-of-file record")
        return Image(data, present)
    }

    /** 韌體的燒錄區段與 bootloader 金鑰的位置（SOF 中繼資料，0x7008～0x7017）。只認已驗證的單一區段。 */
    class Zones(val start: Int, val end: Int, val keyPointer: Int)

    fun zones(img: Image): Zones {
        val count = img.u32(0x700C)
        if (count !in 1..16) throw QbException("Unknown SOF zone metadata")
        // 官方解析每個區段只前進 4 bytes；目前的韌體都只有一個區段，其他格式不猜。
        if (count != 1L) throw QbException("Only the verified single-zone firmware layout is supported")
        val start = img.u32(0x7010); val end = img.u32(0x7014)
        if (start < 0x20000 || end > FLASH_SIZE || start >= end) throw QbException("Unexpected firmware program zone")
        val key = img.u32(0x7008)
        if (key < 0 || key > FLASH_SIZE - 4) throw QbException("Bad boot-key pointer")
        return Zones(start.toInt(), end.toInt(), key.toInt())
    }

    /**
     * 區段裡的 4 KB 頁（沒資料的位元組補 0xFF），照位址排。
     * 跟官方一樣不對齊：每頁從第一個還沒被前一頁蓋到的資料位址開始，往後 4096 bytes。
     */
    fun pages(img: Image): List<Pair<Int, ByteArray>> {
        val z = zones(img)
        val bases = ArrayList<Int>()
        for (a in img.addresses) {
            if (a < z.start || a >= z.end) continue
            if (bases.isEmpty() || a >= bases.last() + PAGE) bases += a
        }
        return bases.map { base -> base to ByteArray(PAGE) { i -> if (base + i in z.start until z.end) img.byteOrFF(base + i) else 0xFF.toByte() } }
    }

    // ---- Mix（官方的位元組遮罩） ----

    fun mixBase(seed: ByteArray): ByteArray {
        require(seed.size == 16) { "Mix seed must be 16 bytes" }
        val j = (seed[0].toInt() and 0xFF) % 8 + 1
        val key = IntArray(4) { k -> (seed[j + k].toInt() xor seed[j + k + 4].toInt()) and 0xFF }
        return ByteArray(128) { i -> ((key[i % 4] + i) and 0xFF).toByte() }
    }

    /** 128 bytes 的遮罩，每繞一圈加 13，跨頁接續（[start]＝之前已遮過幾個 bytes）。 */
    fun mix(data: ByteArray, seed: ByteArray, start: Long = 0): ByteArray {
        val key = mixBase(seed)
        return ByteArray(data.size) { i ->
            val p = start + i
            (data[i].toInt() xor ((key[(p % 128).toInt()].toInt() and 0xFF) + 13 * (p / 128).toInt() and 0xFF)).toByte()
        }
    }

    // ---- 幀 ----

    /** 1 KB 分 171 幀：`{cmd,01,index,16,4B}`＋`{cmd,seq,6B}`×170。 */
    fun fragment(command: Int, data: ByteArray, index: Int): List<ByteArray> {
        require(data.size == CHUNK && index in 0..255) { "A transfer chunk is 1024 bytes" }
        val frames = ArrayList<ByteArray>(171)
        frames += byteArrayOf(command.toByte(), 1, index.toByte(), 16) + data.copyOfRange(0, 4)
        for (seq in 2 until 172) {
            val o = 4 + (seq - 2) * 6
            frames += byteArrayOf(command.toByte(), seq.toByte()) + data.copyOfRange(o, o + 6)
        }
        return frames
    }

    fun seedFrames(seed: ByteArray): List<ByteArray> {
        require(seed.size == 16) { "Bad seed length" }
        return listOf(byteArrayOf(0x80.toByte(), 1, 0x10) + seed.copyOfRange(0, 5),
            byteArrayOf(0x80.toByte(), 2) + seed.copyOfRange(5, 11),
            byteArrayOf(0x80.toByte(), 3) + seed.copyOfRange(11, 16))
    }

    private fun ok(op: Int, vararg more: Int) = byteArrayOf((op + 1).toByte(), *more.map { it.toByte() }.toByteArray(), 0)

    /**
     * 韌體燒錄：bootloader 金鑰 → 抹除 → 種子 → 每頁（位址 → 4 段資料 → 總和）→ 重開。
     * 每段資料的預期回覆是 `{47,段,00}`，一頁最後一段是 `{47,03,02}`。
     */
    fun firmwarePlan(img: Image, seed: ByteArray): List<Group> {
        val z = zones(img)
        val key = ByteArray(4) { img[z.keyPointer + it].toByte() }
        val out = ArrayList<Group>()
        out += Group(Stage.FIRMWARE, Kind.KEY, listOf(byteArrayOf(0x40) + key.reversedArray()), ok(0x40))
        out += Group(Stage.FIRMWARE, Kind.ERASE, listOf(byteArrayOf(0x42)), ok(0x42))
        out += Group(Stage.FIRMWARE, Kind.SEED, seedFrames(seed), ok(0x80))
        var offset = 0L
        for ((address, plain) in pages(img)) {
            val mixed = mix(plain, seed, offset)
            offset += plain.size
            out += Group(Stage.FIRMWARE, Kind.ADDRESS, listOf(byteArrayOf(0x44, 1) + be32(address) + be16(plain.size)), byteArrayOf(0x45, 1, 0))
            for (c in 0 until 4) {
                out += Group(Stage.FIRMWARE, Kind.DATA, fragment(0x46, mixed.copyOfRange(c * CHUNK, (c + 1) * CHUNK), c),
                    byteArrayOf(0x47, c.toByte(), if (c == 3) 2 else 0))
            }
            out += Group(Stage.FIRMWARE, Kind.CHECKSUM, listOf(byteArrayOf(0x44, 2) + be16(plain.sum())), byteArrayOf(0x45, 2, 0))
        }
        out += Group(Stage.FIRMWARE, Kind.RESET, listOf(byteArrayOf(0x70)), ok(0x70))
        return out
    }

    /**
     * IO（`0x34`，不遮罩）或校正（`0x30`，有 [seed] 就遮罩）：請求 → （種子）→ 每 1 KB 一段。
     * 請求帶識別值（校正＝C 碼，IO＝內容第 2～3 byte）、長度與總和（IO 不算補的 0xFF，校正算）。
     */
    fun dataPlan(data: ByteArray, command: Int, cCode: Int? = null, seed: ByteArray? = null): List<Group> {
        if (command != 0x30 && command != 0x34) throw QbException("Unsupported data stage")
        if (data.isEmpty() || data.size > 0xFFFF) throw QbException("Data stage size ${data.size} out of range")
        if (command == 0x30 && cCode == null) throw QbException("Calibration needs the C code")
        if (command == 0x34 && seed != null) throw QbException("IO transfer does not use a mix seed")
        val stage = if (command == 0x30) Stage.CALIBRATION else Stage.IO
        val padded = data + ByteArray((CHUNK - data.size % CHUNK) % CHUNK) { 0xFF.toByte() }
        val identity = if (command == 0x30) cCode!! else (data[2].toInt() and 0xFF) or ((data[3].toInt() and 0xFF) shl 8)
        val checksum = (if (command == 0x30) padded else data).sum()
        val out = ArrayList<Group>()
        out += Group(stage, Kind.REQUEST, listOf(byteArrayOf(command.toByte()) + be16(identity) + be16(data.size) + be16(checksum)), ok(command))
        val wire = if (seed != null) {
            out += Group(stage, Kind.SEED, seedFrames(seed), ok(0x80))
            mix(padded, seed)
        } else padded
        val chunks = wire.size / CHUNK
        for (i in 0 until chunks) {
            out += Group(stage, Kind.DATA, fragment(command + 2, wire.copyOfRange(i * CHUNK, (i + 1) * CHUNK), i),
                byteArrayOf((command + 3).toByte(), i.toByte(), if (i == chunks - 1) 2 else 0))
        }
        return out
    }

    /** 等的是不是這一組的回覆（0x6A0，指令碼相同；有段號的段號也要相同）。同 11/17 實車 writer。 */
    fun isReplyFor(g: Group, f: Frame): Boolean {
        val e = g.expected; val d = f.data
        return f.canId == CanId.LOGIN_REPLY && d.isNotEmpty() && d[0] == e[0] && (e.size < 3 || (d.size >= 3 && d[1] == e[1]))
    }

    /** 回覆是否表示成功：資料段的狀態是 0 或 2，其他要跟預期完全一樣。 */
    fun accepted(g: Group, f: Frame): Boolean {
        val e = g.expected; val d = f.data
        return if (g.kind == Kind.DATA) d.size >= 3 && (d[2].toInt() == 0 || d[2].toInt() == 2)
        else d.size >= e.size && (e.indices).all { d[it] == e[it] }
    }

    /** QB 之後 ECU 回報的 IO／校正跟送出的內容比的結果。 */
    enum class Verdict { OK, CALIBRATION_SUM_DIFFERS, FAILED }

    /**
     * IO 的長度與總和要完全一樣、校正的長度要一樣，否則 [Verdict.FAILED]。校正總和不同不算失敗（[Verdict.CALIBRATION_SUM_DIFFERS]）：
     * ECU 開機後會照目前的 MAP 把騎乘按鈕的設定（起步控制等級等）套進校正表，總和就會差一點
     *。呼叫端要讀回各表告訴使用者差在哪。
     * 總和＝送出內容未補齊部分的位元組和（低 16 位）。
     */
    fun verdict(ioSize: Int, ioSum: Int, calSize: Int, calSum: Int, io: ByteArray, cal: ByteArray): Verdict = when {
        ioSize != io.size || ioSum != io.sum() || calSize != cal.size -> Verdict.FAILED
        calSum != cal.sum() -> Verdict.CALIBRATION_SUM_DIFFERS
        else -> Verdict.OK
    }

    private fun be16(v: Int) = byteArrayOf((v ushr 8).toByte(), v.toByte())
    private fun be32(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    private fun ByteArray.sum(): Int = fold(0) { a, b -> (a + (b.toInt() and 0xFF)) and 0xFFFF }
}
