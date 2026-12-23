package xb.container

import okio.Path.Companion.toOkioPath
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 用真正的 XTune 安裝檔驗。安裝檔與金鑰都是使用者自己的，本機沒有就略過。 */
class XTunePackageTest {
    private val pkg = File(System.getProperty("xb.xtune") ?: "")

    @Test
    fun readsKeysAndDefinitionsFromARealPackage() {
        val mine = KeyStore.load()
        if (!pkg.exists() || mine == null) { println("  略過：本機沒有 XTune 安裝檔或金鑰"); return }
        val t = System.nanoTime()
        val r = XTunePackage.read(pkg)
        println("  ${pkg.name}：${(System.nanoTime() - t) / 1_000_000} ms，定義檔 ${r.definitions.keys.sorted()}")
        assertTrue(mine.key1.contentEquals(r.keys.key1), "keys differ")
        assertTrue(mine.key2.contentEquals(r.keys.key2), "keys differ")
        assertTrue("ControlFile_S3.dat" in r.definitions && r.definitions.keys.any { it.startsWith("ScaleData") })
        for ((name, bytes) in r.definitions) if (TuneContainer.looksEncrypted(bytes)) assertTrue(r.keys.container.opens(bytes), name)
    }

    @Test
    fun rejectsFilesThatAreNotPackages() {
        val junk = File.createTempFile("xb-junk", ".apk").apply { writeText("not a zip") }
        try {
            assertTrue(runCatching { XTunePackage.read(junk) }.exceptionOrNull() is XTuneImportException)
        } finally { junk.delete() }
    }

    // ---- 下面用測試自己做的假安裝檔，任何機器都會跑 ----

    private val k1 = "made-up first part 21".toByteArray()
    private val k2 = "made-up second 17".toByteArray()

    /** 做一個最小的 64 位元 ARM 程式庫：兩個函式各自引用一段常數，第二個另外帶一個立即數。 */
    private fun fakeLibrary(): ByteArray {
        val b = ByteBuffer.allocate(0x3000).order(ByteOrder.LITTLE_ENDIAN)
        val names = "\u0000Java_demo_App_getMxKey1\u0000Java_demo_App_getMxKey2\u0000".toByteArray(Charsets.US_ASCII)
        val f1 = 0x1000; val f2 = 0x1020; val s1 = 0x2056; val s2 = 0x2100
        val dynsym = 0x400; val dynstr = 0x500; val shoff = 0x600
        // 檔頭
        b.put(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2, 1, 1, 0)); b.position(16)
        b.putShort(3); b.putShort(183); b.putInt(1); b.putLong(0); b.putLong(64); b.putLong(shoff.toLong())
        b.putInt(0); b.putShort(64); b.putShort(56); b.putShort(1); b.putShort(64); b.putShort(3); b.putShort(2)
        // 一個載入區段：整個檔案照原位置載入
        b.position(64); b.putInt(1); b.putInt(5); b.putLong(0); b.putLong(0); b.putLong(0); b.putLong(0x3000); b.putLong(0x3000); b.putLong(0x1000)
        // 符號表
        b.position(dynstr); b.put(names)
        b.position(dynsym + 24); b.putInt(1); b.put(0x12); b.put(0); b.putShort(1); b.putLong(f1.toLong()); b.putLong(12)
        b.putInt(1 + "Java_demo_App_getMxKey1".length + 1); b.put(0x12); b.put(0); b.putShort(1); b.putLong(f2.toLong()); b.putLong(12)
        b.position(shoff + 64); b.putInt(0); b.putInt(11); b.putLong(2); b.putLong(dynsym.toLong()); b.putLong(dynsym.toLong()); b.putLong(72); b.putInt(2); b.putInt(1); b.putLong(8); b.putLong(24)
        b.putInt(0); b.putInt(3); b.putLong(2); b.putLong(dynstr.toLong()); b.putLong(dynstr.toLong()); b.putLong(names.size.toLong()); b.putInt(0); b.putInt(0); b.putLong(1); b.putLong(0)
        // 函式一：ADRP x9, 頁；ADD x9, x9, #頁內位移；RET
        val page = (s1 and 0xFFF.inv()) - (f1 and 0xFFF.inv()) shr 12
        b.position(f1); b.putInt((0x90000000L or ((page and 3).toLong() shl 29) or ((page shr 2).toLong() shl 5) or 9).toInt())
        b.putInt((0x91000000L or ((s1 and 0xFFF).toLong() shl 10) or (9L shl 5) or 9).toInt()); b.putInt(0xD65F03C0.toInt())
        // 函式二：ADR x8, 位址；MOVZ w8, #最後一個位元組；RET
        val rel = s2 - f2
        b.position(f2); b.putInt((0x10000000L or ((rel and 3).toLong() shl 29) or ((rel shr 2).toLong() shl 5) or 8).toInt())
        b.putInt((0x52800000L or ((k2[16].toLong() and 0xFF) shl 5) or 8).toInt()); b.putInt(0xD65F03C0.toInt())
        // 常數：第一段是以 0 結尾的字串；第二段只放前 16 個位元組，後面接別的資料
        b.position(s1); b.put(k1); b.put(0)
        b.position(s2); b.put(k2, 0, 16); b.put("XXXX".toByteArray())
        return b.array()
    }

    /** 同樣的內容做成 32 位元（Thumb）：位址用「常數區裡的相對距離＋PC」取，最後一個位元組用 MOVS 放。 */
    private fun fakeLibrary32(movw: Boolean = false): ByteArray {
        val b = ByteBuffer.allocate(0x3000).order(ByteOrder.LITTLE_ENDIAN)
        val names = "\u0000Java_demo_App_getMxKey1\u0000Java_demo_App_getMxKey2\u0000".toByteArray(Charsets.US_ASCII)
        val f1 = 0x1000; val f2 = 0x1022; val s1 = 0x2057; val s2 = 0x2100
        val dynsym = 0x400; val dynstr = 0x500; val shoff = 0x600
        b.put(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 1, 1, 1, 0)); b.position(16)
        b.putShort(3); b.putShort(40); b.putInt(1); b.putInt(0); b.putInt(52); b.putInt(shoff); b.putInt(0x5000200)
        b.putShort(52); b.putShort(32); b.putShort(1); b.putShort(40); b.putShort(3); b.putShort(2)
        // 載入位址和檔案位置差 0x4000，確認有照區段換算
        val at = 0x4000
        b.position(52); b.putInt(1); b.putInt(0); b.putInt(at); b.putInt(at); b.putInt(0x3000); b.putInt(0x3000); b.putInt(5); b.putInt(0x4000)
        b.position(dynstr); b.put(names)
        b.position(dynsym + 16)
        b.putInt(1); b.putInt(at + f1 + 1); b.putInt(16); b.put(0x12); b.put(0); b.putShort(1)
        b.putInt(1 + "Java_demo_App_getMxKey1".length + 1); b.putInt(at + f2 + 1); b.putInt(18); b.put(0x12); b.put(0); b.putShort(1)
        b.position(shoff + 40); b.putInt(0); b.putInt(11); b.putInt(2); b.putInt(at + dynsym); b.putInt(dynsym); b.putInt(48); b.putInt(2); b.putInt(1); b.putInt(4); b.putInt(16)
        b.putInt(0); b.putInt(3); b.putInt(2); b.putInt(at + dynstr); b.putInt(dynstr); b.putInt(names.size); b.putInt(0); b.putInt(0); b.putInt(1); b.putInt(0)
        if (movw) { // MOVW r0, #距離；MOVT r0, #0；ADD r0, PC；BX LR
            val d = s1 - (f1 + 8 + 4)
            b.position(f1)
            b.putShort((0xF240 or ((d shr 12) and 15) or (((d shr 11) and 1) shl 10)).toShort()); b.putShort(((((d shr 8) and 7) shl 12) or (d and 0xFF)).toShort())
            b.putShort(0xF2C0.toShort()); b.putShort(0)
            b.putShort(0x4478); b.putShort(0x4770)
        } else { // LDR r0, [pc, #4]；MOVS r1, #13；ADD r0, PC；BX LR；常數區
            b.position(f1); b.putShort(0x4801); b.putShort(0x210D); b.putShort(0x4478); b.putShort(0x4770)
            b.putInt(s1 - (f1 + 4 + 4))
        }
        // 函式二不在 4 的倍數上；中間夾一個四位元組的指令（LDR.W r2, [r0, #0x2c0]）；距離是負的也要對
        b.position(f2); b.putShort(0x4802); b.putShort(0xF8D0.toShort()); b.putShort(0x22C0); b.putShort(0x4478)
        b.putShort((0x2000 or (k2[16].toInt() and 0xFF)).toShort()); b.putShort(0x4770); b.putShort(0)
        b.position(((f2 + 4) and 3.inv()) + 8); b.putInt(s2 - (f2 + 6 + 4))
        b.position(s1); b.put(k1); b.put(0)
        b.position(s2); b.put(k2, 0, 16); b.put("XXXX".toByteArray())
        return b.array()
    }

    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z -> for ((n, d) in entries) { z.putNextEntry(ZipEntry(n)); z.write(d); z.closeEntry() } }
        return out.toByteArray()
    }

    @Test
    fun malformedElfTablesAreRejectedBeforeArithmetic() {
        val lib = fakeLibrary()
        fun patched(offset: Int, bytes: ByteArray) = lib.copyOf().also { bytes.copyInto(it, offset) }
        fun u64(v: Long) = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array()
        fun u16(v: Int) = byteArrayOf(v.toByte(), (v ushr 8).toByte())

        assertNull(Elf.parse(ByteArray(32)))
        // 程式表頭：位置、項目大小、項目數都不能讓整張表跑出檔案
        assertNull(Elf.parse(patched(32, u64(lib.size.toLong() - 8))))
        assertNull(Elf.parse(patched(32, u64(Long.MAX_VALUE))))
        assertNull(Elf.parse(patched(54, u16(0))))
        assertNull(Elf.parse(patched(56, u16(0xFFFF))))
        // 區段表頭一樣
        assertNull(Elf.parse(patched(40, u64(lib.size.toLong() - 8))))
        assertNull(Elf.parse(patched(40, u64(Long.MAX_VALUE))))
        assertNull(Elf.parse(patched(58, u16(1))))
        assertNull(Elf.parse(patched(60, u16(0xFFFF))))
        // 載入區段的位移、長度、位址相加都不行
        assertNull(Elf.parse(patched(64 + 8, u64(Long.MAX_VALUE))))
        assertNull(Elf.parse(patched(64 + 32, u64(Long.MAX_VALUE))))
        assertNull(Elf.parse(patched(64 + 16, u64(Long.MAX_VALUE - 8))))

        val symSh = 0x640
        val strSh = 0x680
        // 符號表在檔案外、項目大小不合理、字串表索引或位移在檔案外
        assertNull(Elf.parse(patched(symSh + 24, u64(Long.MAX_VALUE))))
        assertNull(Elf.parse(patched(symSh + 32, u64(Long.MAX_VALUE))))
        assertNull(Elf.parse(patched(symSh + 56, u64(1))))
        assertNull(Elf.parse(patched(symSh + 40, u16(0xFFFF) + u16(0xFFFF))))
        assertNull(Elf.parse(patched(strSh + 24, u64(Long.MAX_VALUE))))
        assertNull(Elf.parse(patched(strSh + 32, u64(Long.MAX_VALUE))))

        // 壞掉的符號名稱不會撐大配置，也不會把後面的解析弄成例外
        val parsed = Elf.parse(patched(0x418, u16(0xFFFF) + u16(0xFFFF)))
        assertNull(parsed?.symbolEndingWith("getMxKey1"))
    }

    @Test
    fun readsKeysFromA32BitLibrary() {
        val c = TuneContainer(k1, k2)
        val sample = c.encrypt("<ECUControlFile/>".toByteArray())
        for (lib in listOf(fakeLibrary32(), fakeLibrary32(movw = true))) {
            val keys = XTunePackage.findKeys(lib, sample)
            assertContentEquals(k1, keys?.key1)
            assertContentEquals(k2, keys?.key2)
        }
        // 解不開這份安裝檔的定義檔就不算讀到
        assertNull(XTunePackage.findKeys(fakeLibrary32(), TuneContainer("other one".toByteArray(), "other two".toByteArray()).encrypt("<ECUControlFile/>".toByteArray())))
    }

    @Test
    fun malformed32BitElfIsRejected() {
        val lib = fakeLibrary32()
        fun patched(offset: Int, vararg bytes: Int) = lib.copyOf().also { for ((i, v) in bytes.withIndex()) it[offset + i] = v.toByte() }
        val max = intArrayOf(0xFF, 0xFF, 0xFF, 0xFF)
        assertTrue(Elf.parse(lib) != null)
        assertNull(Elf.parse(lib.copyOf(51)))
        assertNull(Elf.parse(patched(4, 3)))
        assertNull(Elf.parse(patched(18, 183)))          // 32 位元的檔頭配 64 位元的處理器
        assertNull(Elf.parse(patched(28, *max)))         // 程式表頭在檔案外
        assertNull(Elf.parse(patched(32, *max)))         // 區段表頭在檔案外
        assertNull(Elf.parse(patched(42, 31, 0)))        // 項目放不下用到的欄位
        assertNull(Elf.parse(patched(46, 39, 0)))
        assertNull(Elf.parse(patched(52 + 4, *max)))     // 載入區段在檔案外
        assertNull(Elf.parse(patched(52 + 16, *max)))
        assertNull(Elf.parse(patched(0x628 + 16, *max))) // 符號表、字串表在檔案外
        assertNull(Elf.parse(patched(0x628 + 24, *max)))
        assertNull(Elf.parse(patched(0x650 + 16, *max)))
        // 檔案截短在任何位置都只會回 null 或讀不到金鑰，不丟例外
        val sample = TuneContainer(k1, k2).encrypt("<ECUControlFile/>".toByteArray())
        for (n in 0 until lib.size step 7) XTunePackage.findKeys(lib.copyOf(n), sample)
        // 常數區指到檔案外、函式不是 Thumb：讀不到，不丟例外
        assertNull(XTunePackage.findKeys(patched(0x1008, *max), sample))
        assertNull(XTunePackage.findKeys(patched(0x410 + 4, 0x00), sample))
    }

    /** 刻意做壞的程式庫要很快就放棄：候選爆量、同一張大符號表重複列很多次、很長的名稱與字串。 */
    @Test
    fun hostileLibrariesGiveUpQuickly() {
        val sample = TuneContainer(k1, k2).encrypt("<ECUControlFile/>".toByteArray())
        fun givesUp(what: String, lib: ByteArray) {
            val t = System.nanoTime()
            assertNull(XTunePackage.findKeys(lib, sample), what)
            val ms = (System.nanoTime() - t) / 1_000_000
            println("  $what: $ms ms")
            assertTrue(ms < 5_000, "$what took $ms ms")
        }
        fun le(size: Int, fill: (ByteBuffer) -> Unit) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).also(fill).array()

        // 兩個函式塞滿「取位址」與「放立即數」，每個位址都指到不同的字串：候選有幾十萬組以上，每一組都要算一次金鑰衍生
        fun strings(b: ByteBuffer, from: Int, to: Int) {
            for (o in from until to) b.put(o, if ((o - from) % 12 == 11) 0 else ('a'.code + (o * 7 + (o - from) / 12) % 26).toByte())
        }
        val many32 = fakeLibrary32().copyOf(0x8000)
        ByteBuffer.wrap(many32).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(52 + 16, 0x8000); putInt(52 + 20, 0x8000)
            for ((n, f) in listOf(0x3000, 0x4000).withIndex()) {
                putInt(0x410 + 16 * n + 4, 0x4000 + f + 1); putInt(0x410 + 16 * n + 8, 512)
                strings(this, f + 512, f + 0x1000)
                // ADR r0（後面 512～1020 位元組，落在字串區）與 MOVS r1 交錯
                for (i in 0 until 256) putShort(f + 2 * i, (if (i % 2 == 0) 0xA000 or (128 + i / 2 % 128) else 0x2100 or (4 + i / 2 % 120)).toShort())
            }
        }
        givesUp("many candidates (32-bit)", many32)
        val many64 = fakeLibrary().copyOf(0x9000)
        ByteBuffer.wrap(many64).order(ByteOrder.LITTLE_ENDIAN).apply {
            putLong(64 + 32, 0x9000); putLong(64 + 40, 0x9000)
            strings(this, 0x5000, 0x9000)
            for ((n, f) in listOf(0x3000, 0x4000).withIndex()) {
                putLong(0x400 + 24 * (n + 1) + 8, f.toLong()); putLong(0x400 + 24 * (n + 1) + 16, 4096)
                for (i in 0 until 1024) {
                    val rel = 0x5000 + 12 * (i / 2) - (f + 4 * i)
                    putInt(f + 4 * i, if (i % 2 == 0) (0x10000000L or ((rel and 3).toLong() shl 29) or ((rel shr 2).toLong() and 0x7FFFF shl 5) or 8).toInt()
                        else (0x52800000L or ((4 + i / 2 % 120).toLong() shl 5) or 9).toInt())
                }
            }
        }
        givesUp("many candidates (64-bit)", many64)

        // 筆數在上限內的符號表、沒有結尾的字串表，同一張表列在幾千個區段裡
        val big = 1 shl 20; val sections = 4_000
        givesUp("repeated symbol tables", le(52 + 2 * big + 40 * sections) { b ->
            b.put(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 1, 1, 1, 0))
            b.putShort(18, 40); b.putInt(32, 52 + 2 * big); b.putShort(46, 40); b.putShort(48, sections.toShort())
            for (i in 0 until big) b.put(52 + big + i, 'a'.code.toByte())
            for (i in 0 until sections) {
                val sh = 52 + 2 * big + 40 * i
                b.putInt(sh + 4, if (i == 1) 3 else 11); b.putInt(sh + 16, if (i == 1) 52 + big else 52); b.putInt(sh + 20, if (i == 1) big else 16_000 * 16); b.putInt(sh + 24, 1); b.putInt(sh + 36, 16)
            }
        })
        // 常數指到好幾 MB 沒有結尾的字串
        givesUp("endless string", fakeLibrary32().copyOf(8 shl 20).also { l ->
            for (i in 0x2057 until l.size) l[i] = 'a'.code.toByte()
            ByteBuffer.wrap(l).order(ByteOrder.LITTLE_ENDIAN).apply { putInt(52 + 16, l.size); putInt(52 + 20, l.size) }
        })
    }

    @Test
    fun oversizedMembersAreRefused() {
        val c = TuneContainer(k1, k2)
        val def = "assets/ECUFile/ControlFile_S3.dat" to c.encrypt("<ECUControlFile/>".toByteArray())
        val f = File.createTempFile("xb-pkg", ".xapk")
        try {
            f.writeBytes(zip(def, "lib/arm64-v8a/libnative-lib.so" to ByteArray((16 shl 20) + 1)))
            assertTrue(runCatching { XTunePackage.read(f) }.exceptionOrNull() is XTuneImportException)
            f.writeBytes(zip(def, "lib/arm64-v8a/libnative-lib.so" to fakeLibrary(), "assets/ECUFile/ControlFile_X2.dat" to ByteArray((32 shl 20) + 1)))
            assertTrue(runCatching { XTunePackage.read(f) }.exceptionOrNull() is XTuneImportException)
            // 一個一個都不大，加起來太大
            f.writeBytes(zip(def, "lib/arm64-v8a/libnative-lib.so" to fakeLibrary(), *Array(3) { "assets/ECUFile/ControlFile_T$it.dat" to ByteArray(24 shl 20) }))
            assertTrue(runCatching { XTunePackage.read(f) }.exceptionOrNull()?.message.orEmpty().contains("too large"))
        } finally { f.delete() }
    }

    /** 第一個區塊碰巧像 XML 的候選要拿整份檔案實際解：只給幾次機會，不能讓刻意湊出來的一直解下去。 */
    @Test
    fun fullDecryptionsAreLimited() {
        val sample = TuneContainer(k1, k2).encrypt("<ECUControlFile/>".toByteArray())
        val block = XTunePackage.firstBlock(sample)!!
        val near = generateSequence(0) { it + 1 }.map { "wrong-key-%07d".format(it).toByteArray() }.filter { XTunePackage.plausible(k1, it, block) }.take(9).toList()
        /** 函式二依序指到 [wrong] 和真正的第二段。 */
        fun lib(wrong: List<ByteArray>) = fakeLibrary32().copyOf(0x5000).also { l ->
            ByteBuffer.wrap(l).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(52 + 16, 0x5000); putInt(52 + 20, 0x5000)
                putInt(0x420 + 4, 0x4000 + 0x4000 + 1); putInt(0x420 + 8, 64)
                for ((i, k) in (wrong + k2).withIndex()) {
                    val at = 0x4000 + 64 + 32 * i; val pc = (0x4000 + 2 * i + 4) and 3.inv()
                    putShort(0x4000 + 2 * i, (0xA000 or ((at - pc) / 4)).toShort()); position(at); put(k); put(0)
                }
            }
        }
        assertContentEquals(k2, XTunePackage.findKeys(lib(near.take(3)), sample)?.key2)
        assertNull(XTunePackage.findKeys(lib(near), sample))
    }

    // ---- 換定義檔 ----

    /** 一個用完就刪的地方，裡面的 `definitions` 是匯入資料夾。 */
    private inner class Place(val keys: UserKeys = UserKeys(k1, k2)) : AutoCloseable {
        val root = File.createTempFile("xb-defs", "").apply { delete(); mkdirs() }
        val dir = File(root, "definitions")
        fun enc(s: String, by: UserKeys = keys) = TuneContainer(by.key1, by.key2).encrypt("<$s/>".toByteArray())
        /** 一套齊的，每個檔案的內容都標著 [tag]。 */
        fun set(tag: String, by: UserKeys = keys) = linkedMapOf("ControlFile_S3.dat" to enc(tag, by), "ControlFile_X2.dat" to enc(tag, by), "ScaleData.dat" to enc(tag, by))
        fun install(defs: Map<String, ByteArray>, by: UserKeys = keys, fs: okio.FileSystem = okio.FileSystem.SYSTEM, before: () -> Unit = {}) =
            XTunePackage.installDefinitions(XTunePackage.Result(by, defs), dir.toOkioPath(), fs, beforeSwap = before)
        fun recover(by: UserKeys? = keys, fs: okio.FileSystem = okio.FileSystem.SYSTEM) = XTunePackage.recoverInterrupted(dir.toOkioPath(), fs) { by?.container }
        /** 讀到的是哪一套；混到不同套會是好幾個。 */
        fun tags(by: UserKeys = keys) = DefinitionPack(dir, by.container).let { p -> listOf("ControlFile_S3", "ControlFile_X2", "ScaleData").map { p.text(it)?.trim('<', '/', '>') }.toSet() }
        fun left() = root.list()!!.sorted()
        override fun close() { root.deleteRecursively() }
    }
    private val otherKeys = UserKeys("another first".toByteArray(), "another second".toByteArray())

    /** 做到第 [n] 次搬移或刪除就像程式被結束：之後什麼都做不了，連收拾也沒有。 */
    private class Dying(private val n: Int) : okio.ForwardingFileSystem(okio.FileSystem.SYSTEM) {
        var steps = 0
        private fun step() { if (steps++ >= n) throw IllegalStateException("killed") }
        override fun atomicMove(source: okio.Path, target: okio.Path) { step(); super.atomicMove(source, target) }
        override fun delete(path: okio.Path, mustExist: Boolean) { step(); super.delete(path, mustExist) }
    }

    @Test
    fun aFailedReplacementChangesNothing() = Place().use { p ->
        p.install(p.set("Old")); File(p.dir, "notes.txt").writeText("keep")
        fun same(what: String) { assertEquals(setOf("Old"), p.tags(), what); assertEquals("keep", File(p.dir, "notes.txt").readText(), what); assertEquals(listOf("definitions"), p.left(), what) }
        // 有一個檔案解不開（損壞、或是別的金鑰）
        assertTrue(runCatching { p.install(p.set("New") + ("ControlFile_RZR.dat" to p.enc("X", otherKeys))) }.exceptionOrNull() is XTuneImportException); same("damaged")
        // 這份安裝檔自己不齊：不能靠舊檔補足
        var stored = false
        for (missing in listOf(p.set("New") - "ScaleData.dat", mapOf("ScaleData.dat" to p.enc("New")))) {
            val e = runCatching { p.install(missing) { stored = true } }.exceptionOrNull()
            assertTrue(e is XTuneImportException && "incomplete" in e.message!!); same("incomplete")
        }
        assertTrue(!stored)
        // 存金鑰失敗
        assertTrue(runCatching { p.install(p.set("New")) { error("no key store") } }.isFailure); same("keys")
        // 新的移不過去：舊的移回來
        val fails = object : okio.ForwardingFileSystem(okio.FileSystem.SYSTEM) {
            override fun atomicMove(source: okio.Path, target: okio.Path) { if (target.name == "definitions" && source.name == "new") throw okio.IOException("disk error"); super.atomicMove(source, target) }
        }
        assertTrue(runCatching { p.install(p.set("New"), fs = fails) { stored = true } }.isFailure); assertTrue(stored); same("move")
    }

    /** 換完之後讀到的只有這一套：舊的平台定義、已解開的同名檔、子資料夾裡的都不混進來；安裝檔不會帶的表名檔留著。 */
    @Test
    fun onlyTheNewSetIsReadAfterwards() = Place().use { p ->
        p.install(p.set("Old") + ("ControlFile_RZR.dat" to p.enc("Old")))
        File(p.dir, "ControlFile_S3.xml").writeText("<Mine/>"); File(p.dir, "x__ScaleData.xml").writeText("<Mine/>")
        File(p.dir, "sub").mkdirs(); File(p.dir, "sub/ControlFile_X2.xml").writeText("<Mine/>")
        File(p.dir, "XECU_GroupDes.txt").writeText("<names/>"); File(p.dir, "ControlFile_SYMGU.xml").writeText("<Mgu/>")
        p.install(p.set("New"))
        assertEquals(setOf("New"), p.tags())
        val pack = DefinitionPack(p.dir, p.keys.container)
        assertTrue(!pack.has("ControlFile_RZR") && pack.has("ControlFile_SYMGU")); assertEquals("<names/>", pack.text("XECU_GroupDes")); assertEquals(5, pack.count)
        // 使用者自己放的都還在旁邊
        assertEquals(listOf("definitions", "definitions.previous"), p.left())
        assertEquals("<Mine/>", File(p.root, "definitions.previous/sub/ControlFile_X2.xml").readText())
        // 沒有別的東西時，舊的那一套直接收掉
        p.install(p.set("Newer")); assertEquals(setOf("Newer"), p.tags()); assertEquals(listOf("definitions", "definitions.previous"), p.left())
        assertTrue(!XTunePackage.isDefinitionName("ControlFile_x__ScaleData.xml"))
    }

    /** 使用者改過匯入的檔案（名稱都一樣）：不能跟著舊的那一套被刪掉。沒有匯入紀錄的舊版資料夾也當成可能改過。 */
    @Test
    fun aChangedDefinitionFileIsKept() {
        for (old in listOf(true, false)) Place().use { p ->
            p.install(p.set("Old")); if (old) File(p.dir, ".xtune-import").delete() else File(p.dir, "ControlFile_S3.dat").writeBytes(p.enc("Mine"))
            p.install(p.set("New"))
            assertEquals(setOf("New"), p.tags()); assertEquals(listOf("definitions", "definitions.previous"), p.left())
            assertEquals(if (old) "<Old/>" else "<Mine/>", DefinitionPack(File(p.root, "definitions.previous"), p.keys.container).text("ControlFile_S3"))
        }
    }

    /** 中斷在「舊的移開、新的還沒就位」，下次啟動時兩套都打不開（新的暫時讀不到、舊的是別的金鑰）：兩套都要留著，不能當成收完了刪掉。 */
    @Test
    fun recoveryKeepsBothSetsWhenNeitherOpens() {
        fun interrupted(p: Place) {
            p.install(p.set("Old"))
            runCatching { p.install(p.set("New", otherKeys), otherKeys, Dying(2)) }
            assertTrue(!p.dir.exists())
        }
        val unreadable = object : okio.ForwardingFileSystem(okio.FileSystem.SYSTEM) {
            override fun source(file: okio.Path): okio.Source { if (file.parent?.name == "new") throw okio.IOException("busy"); return super.source(file) }
            override fun openReadOnly(file: okio.Path): okio.FileHandle { if (file.parent?.name == "new") throw okio.IOException("busy"); return super.openReadOnly(file) }
        }
        Place().use { p ->
            interrupted(p)
            for (private in listOf(false, true)) assertTrue(!XTunePackage.recoverInterrupted(p.dir.toOkioPath(), unreadable, private) { otherKeys.container })
            assertTrue(!p.dir.exists())
            // 之後讀得到了：新的換上去；或是金鑰換回舊的：舊的移回來
            assertTrue(p.recover(otherKeys)); assertEquals(setOf("New"), p.tags(otherKeys)); assertEquals(listOf("definitions"), p.left())
        }
        Place().use { p ->
            interrupted(p); assertTrue(!p.recover(otherKeys, unreadable)); assertTrue(p.recover()); assertEquals(setOf("Old"), p.tags()); assertEquals(listOf("definitions"), p.left())
        }
        // 兩套都打不開也不擋重新匯入，匯入成功之後才收掉
        val third = UserKeys("third first".toByteArray(), "third second".toByteArray())
        Place().use { p ->
            interrupted(p); assertTrue(!p.recover(third))
            p.install(p.set("Again", third), third); assertEquals(setOf("Again"), p.tags(third)); assertEquals(listOf("definitions"), p.left())
        }
        // 現在這一套也打不開：旁邊備齊的不能丟
        Place().use { p ->
            p.install(p.set("Old")); runCatching { p.install(p.set("New", otherKeys), otherKeys, Dying(1)) }
            assertTrue(!p.recover(third)); assertTrue(!DefinitionPack(p.dir, third.container).fits(every = true))
            assertTrue(p.recover(otherKeys)); assertEquals(setOf("New"), p.tags(otherKeys))
        }
    }

    /** 中斷之後正式的資料夾只剩一部分（例如自己從備份只放回刻度表）：不能當成能用的一套，把旁邊完整的收掉。 */
    @Test
    fun aPartialFolderDoesNotReplaceTheCompleteSets() = Place().use { p ->
        p.install(p.set("Old")); runCatching { p.install(p.set("New"), fs = Dying(2)) }
        assertTrue(!p.dir.exists()); p.dir.mkdirs(); File(p.dir, "ScaleData.xml").writeText("<Mine/>")
        assertTrue(p.recover()); assertEquals(setOf("New"), p.tags())
        assertEquals("<Mine/>", File(p.root, "definitions.previous/ScaleData.xml").readText())
    }

    /** 不是定義檔的東西（備份、太大的檔案）不影響判斷哪一套能用。 */
    @Test
    fun otherFilesDoNotBlockRecovery() = Place().use { p ->
        p.install(p.set("Old")); runCatching { p.install(p.set("New"), fs = Dying(3)) }
        java.io.RandomAccessFile(File(p.dir, "backup.zip"), "rw").use { it.setLength(DefinitionPack.MAX_FILE + 1) }; File(p.dir, "ScaleData.bak").writeBytes(p.enc("Bak", otherKeys))
        assertTrue(p.recover()); assertEquals(setOf("New"), p.tags()); assertEquals(listOf("definitions"), p.left()); assertTrue(File(p.dir, "backup.zip").exists())
    }

    /** 使用者放的檔案被帶過來之後，下一次沒帶到（新安裝檔自己有同名的）：不能因為記在匯入紀錄裡就跟著舊的那一套刪掉。 */
    @Test
    fun aCarriedFileIsNotLostWhenTheNextImportReplacesIt() = Place().use { p ->
        p.install(p.set("Old")); File(p.dir, "XECU_GroupDes.txt").writeText("<mine/>")
        p.install(p.set("Mid")); File(p.root, "definitions.previous").deleteRecursively()
        p.install(p.set("Next")); assertEquals(listOf("definitions"), p.left(), "還在新的那一套裡，不用另外留")
        p.install(p.set("New") + ("XECU_GroupDes.dat" to p.enc("Theirs")))
        assertEquals("<mine/>", File(p.root, "definitions.previous/XECU_GroupDes.txt").readText())
    }

    /** 舊資料夾裡有大到讀不進來的檔案：照樣移到旁邊給使用者，不會卡在隱藏的暫存資料夾。 */
    @Test
    fun anOversizedFileIsMovedAsideToo() = Place().use { p ->
        p.install(p.set("Old")); java.io.RandomAccessFile(File(p.dir, "backup.zip"), "rw").use { it.setLength(DefinitionPack.MAX_FILE + 1) }
        p.install(p.set("New"))
        assertEquals(setOf("New"), p.tags()); assertEquals(listOf("definitions", "definitions.previous"), p.left())
        assertTrue(File(p.root, "definitions.previous/backup.zip").exists())
    }

    /** 上次匯入沒收完時每個檔案都要確認：只有最小的那個打得開不算。 */
    @Test
    fun everyFileIsCheckedAfterAnUnfinishedImport() = Place().use { p ->
        p.install(p.set("New")); File(p.dir, "ControlFile_X2.dat").writeBytes(p.enc("A much longer one with other keys".replace(' ', '_'), otherKeys))
        val pack = DefinitionPack(p.dir, p.keys.container)
        assertTrue(pack.fits() && !pack.fits(every = true))
    }

    /** 點開頭的檔案與 .bak 不當定義檔讀。 */
    @Test
    fun backupsAndHiddenFilesAreNotRead() = Place().use { p ->
        p.install(p.set("New")); File(p.dir, "ScaleData.bak").writeText("<Bak/>"); File(p.dir, "._ScaleData.xml").writeText("<Mac/>")
        assertEquals(setOf("New"), p.tags()); assertEquals(3, DefinitionPack(p.dir, p.keys.container).count)
    }

    /** 跟定義檔同名的資料夾：裡面的東西不能跟著舊的那一套被刪掉。 */
    @Test
    fun aFolderNamedLikeADefinitionIsNeverDeleted() = Place().use { p ->
        p.install(p.set("Old")); File(p.dir, "ScaleData.dat").delete(); File(p.dir, "ScaleData.dat").mkdirs(); File(p.dir, "ScaleData.dat/work.txt").writeText("mine")
        p.install(p.set("New"))
        assertEquals(setOf("New"), p.tags()); assertEquals("mine", File(p.root, "definitions.previous/ScaleData.dat/work.txt").readText())
    }

    /** 不管在哪一步被結束，下次收尾之後讀到的都是完整的一套，而且目前的金鑰打得開；收尾途中又被結束也一樣。 */
    @Test
    fun anInterruptionNeverLeavesAMixedSet() {
        for (sameKeys in listOf(true, false)) for (first in listOf(true, false)) for (n in 0..9) for (m in listOf(0, 1, 2, 3, 99)) Place().use { p ->
            val what = "sameKeys=$sameKeys first=$first n=$n m=$m"
            val newKeys = if (sameKeys) p.keys else otherKeys
            var current: UserKeys? = if (first) null else p.keys
            if (!first) p.install(p.set("Old"))
            val finished = runCatching { p.install(p.set("New", newKeys), newKeys, Dying(n)) { current = newKeys } }.isSuccess
            runCatching { p.recover(current, Dying(m)) }
            assertTrue(p.recover(current) || current == null, what)
            // 還沒有金鑰就分不出該用哪一套：暫存先留著，下一次匯入會收掉
            if (current == null) { assertTrue(first && !finished && !p.dir.exists(), what); p.install(p.set("New")); assertEquals(setOf("New"), p.tags(), what); assertEquals(listOf("definitions"), p.left(), what) }
            else { assertTrue(p.left().all { it == "definitions" }, "$what ${p.left()}")
                 val t = p.tags(current!!); assertTrue(t == setOf("New") || t == setOf("Old") && !finished && current === p.keys, "$what $t") }
        }
    }

    /** 別人放的暫存資料夾不能藉收尾塞進別的檔案、子資料夾，或把連結指到的地方搬進來。 */
    @Test
    fun recoveryOnlyUsesPlainDefinitionFiles() = Place().use { p ->
        val outside = File(p.root, "outside").apply { mkdirs() }; File(outside, "ScaleData.xml").writeText("mine")
        fun offer(n: String, fill: (File) -> Unit) { val w = File(p.root, ".definitions-import-$n").apply { mkdirs() }; fill(w) }
        offer("a") { File(it, "new").mkdirs(); File(it, "new/ScaleData.xml").writeText("<Evil/>"); File(it, "new/evil.sh").writeText("x") }
        offer("b") { File(it, "new/ScaleData.xml").mkdirs() }
        offer("c") { runCatching { java.nio.file.Files.createSymbolicLink(File(it, "new").toPath(), outside.toPath()) } }
        offer("e") { runCatching { java.nio.file.Files.createSymbolicLink(File(it, "old").toPath(), outside.toPath()) } }
        offer("f") { File(it, "old").writeText("not a folder") }
        offer("d") { File(it, "staging").mkdirs(); File(it, "staging/ScaleData.xml").writeText("<Half/>") }
        assertTrue(p.recover()); assertTrue(!p.dir.exists())
        assertEquals("mine", File(outside, "ScaleData.xml").readText())
        assertTrue(p.left().all { it == "outside" || it.startsWith("definitions.previous") }, "${p.left()}")
        // 這些都不會擋住之後的匯入
        p.install(p.set("New")); assertEquals(setOf("New"), p.tags()); assertEquals("mine", File(outside, "ScaleData.xml").readText())
    }

    /** 金鑰暫時讀不到的時候收尾：不能把已經備齊、等著換上去的那一套丟掉。 */
    @Test
    fun recoveryWaitsWhenTheKeysCannotBeRead() = Place().use { p ->
        p.install(p.set("Old"))
        runCatching { p.install(p.set("New", otherKeys), otherKeys, Dying(1)) }
        p.recover(null); assertEquals(setOf("Old"), p.tags())
        assertTrue(p.recover(otherKeys)); assertEquals(setOf("New"), p.tags(otherKeys)); assertEquals(listOf("definitions"), p.left())
    }

    /** 匯入收得下的大小，讀取也要收得下；太大的檔案不能讓找樣本的動作丟例外。 */
    @Test
    fun importAndReadingShareOneSizeLimit() {
        val c = TuneContainer(k1, k2); val dir = File.createTempFile("xb-defs", "").apply { delete(); mkdirs() }
        try {
            val big = c.encrypt(("<A>" + "x".repeat(14 shl 20) + "</A>").toByteArray()); assertTrue(big.size in (16 shl 20)..DefinitionPack.MAX_FILE.toInt())
            XTunePackage.installDefinitions(XTunePackage.Result(UserKeys(k1, k2), mapOf("ControlFile_S3.dat" to big, "ScaleData.xml" to "<S/>".toByteArray())), dir)
            val pack = DefinitionPack(dir, c)
            assertTrue(pack.complete && pack.encryptedSample() != null && pack.text("ControlFile_S3")!!.startsWith("<A>"))
            File(dir, "ControlFile_S3.dat").writeBytes(ByteArray(DefinitionPack.MAX_FILE.toInt() + 1) { 'A'.code.toByte() })
            assertNull(DefinitionPack(dir, c).encryptedSample())
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun picksWhicheverArmLibraryWorks() {
        val c = TuneContainer(k1, k2)
        val base = zip("assets/ECUFile/ControlFile_S3.dat" to c.encrypt("<ECUControlFile/>".toByteArray()))
        val v7 = zip("lib/armeabi-v7a/libnative-lib.so" to fakeLibrary32())
        fun read(vararg e: Pair<String, ByteArray>): XTunePackage.Result {
            val f = File.createTempFile("xb-pkg", ".xapk").apply { writeBytes(zip("base.apk" to base, *e)) }
            try { return XTunePackage.read(f) } finally { f.delete() }
        }
        // 只有 32 位元
        assertContentEquals(k1, read("config.armeabi_v7a.apk" to v7).keys.key1)
        // 兩種都有；64 位元那份讀不出來就用 32 位元的
        assertContentEquals(k2, read("config.arm64_v8a.apk" to zip("lib/arm64-v8a/libnative-lib.so" to fakeLibrary()), "config.armeabi_v7a.apk" to v7).keys.key2)
        assertContentEquals(k2, read("config.arm64_v8a.apk" to zip("lib/arm64-v8a/libnative-lib.so" to ByteArray(80)), "config.armeabi_v7a.apk" to v7).keys.key2)
        // 同一種出現兩次照舊不收
        assertTrue(runCatching { read("a.apk" to v7, "b.apk" to v7) }.exceptionOrNull() is XTuneImportException)
    }

    /** 真的 32 位元安裝檔（本機有才跑）。 */
    @Test
    fun readsKeysFromAReal32BitPackage() {
        val p = File(System.getProperty("xb.xtune32") ?: ""); val mine = KeyStore.load()
        if (!p.exists() || mine == null) { println("  略過：本機沒有 32 位元的 XTune 安裝檔或金鑰"); return }
        val r = XTunePackage.read(p)
        assertTrue(mine.key1.contentEquals(r.keys.key1) && mine.key2.contentEquals(r.keys.key2), "keys differ")
        for ((name, bytes) in r.definitions) if (TuneContainer.looksEncrypted(bytes)) assertTrue(r.keys.container.opens(bytes), name)
    }

    @Test
    fun readsKeysAndDefinitionsFromAMadeUpPackage() {
        val c = TuneContainer(k1, k2)
        val base = zip(
            "assets/ECUFile/ControlFile_S3.dat" to c.encrypt("<ECUControlFile/>".toByteArray()),
            "assets/ECUFile/ScaleData.xml" to "<TableScale/>".toByteArray(),
            "assets/ECUFile/Default_AMX_Template.dat" to c.encrypt("<AMC_File/>".toByteArray()),
            "assets/other.txt" to "x".toByteArray(),
        )
        val split = zip("lib/arm64-v8a/libnative-lib.so" to fakeLibrary())
        val dir = File.createTempFile("xb-pkg", "").apply { delete(); mkdirs() }
        try {
            // 外層包兩個安裝檔
            val xapk = File(dir, "fake.xapk").apply { writeBytes(zip("base.apk" to base, "config.arm64_v8a.apk" to split, "icon.png" to ByteArray(4))) }
            val r = XTunePackage.read(xapk)
            assertContentEquals(k1, r.keys.key1)
            assertContentEquals(k2, r.keys.key2)
            // 調校檔版型也收（沒開檔直接連 ECU 時用它產生新檔，同 XTune 離線存檔）；其他檔案不收
            assertEquals(setOf("ControlFile_S3.dat", "ScaleData.xml", "Default_AMX_Template.dat"), r.definitions.keys)
            // 兩個安裝檔放在同一個資料夾裡
            val folder = File(dir, "apks").apply { mkdirs() }
            File(folder, "base.apk").writeBytes(base); File(folder, "split_config.arm64_v8a.apk").writeBytes(split)
            assertContentEquals(k1, XTunePackage.read(folder).keys.key1)
            // 只有主程式、沒有程式庫：說清楚缺什麼
            val only = File(dir, "base.apk").apply { writeBytes(base) }
            val e = runCatching { XTunePackage.read(only) }.exceptionOrNull()
            assertTrue(e is XTuneImportException && e.message!!.contains("library"))
            // 程式庫是別的處理器的版本
            val x86 = File(dir, "x86.xapk").apply { writeBytes(zip("base.apk" to base, "config.x86_64.apk" to zip("lib/x86_64/libnative-lib.so" to ByteArray(8)))) }
            val e2 = runCatching { XTunePackage.read(x86) }.exceptionOrNull()
            assertTrue(e2 is XTuneImportException && e2.message!!.contains("ARM"))
        } finally { dir.deleteRecursively() }
    }
}
