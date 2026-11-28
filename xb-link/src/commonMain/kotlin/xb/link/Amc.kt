package xb.link

import kotlinx.coroutines.delay
import rx.protocol.CanId
import rx.protocol.IOException
import rx.protocol.Frame
import rx.protocol.hexLower
import xb.tune.TableDef
import xb.tune.Tune
import xb.tune.TuneFile

/**
 * AMC 校正寫入：把整份調校寫進 ECU 的 flash。
 * 內容格式：
 * - 依 ControlFile 的 C 版本，取出這個版本有定義、狀態為 En／Enable／Dis／Disable、且不是 EEPROM 的表，
 *   依表號由小到大排列；每張表的值以 little-endian 接起來。
 * - 請求 0x680 `30 C碼(BE16) 長度(BE16) checksum(BE16)`，checksum＝補 FF 到 1024 倍數後所有 byte 的和（低 16 位）。
 *   ECU 回 `31 00 …`。
 * - 每 1024 bytes 一塊，171 幀：`32 01 塊號 10 +4 bytes`，接著 `32 序號 +6 bytes`（序號 2–171）。
 *   ECU 每塊回 `33 塊號 狀態`，狀態 0＝收下、2＝最後一塊收下（完成）。
 */
object Amc {
    const val REQUEST = 0x30
    const val DATA = 0x32
    const val BLOCK = 1024

    /** 版本識別表。Table ID 用 [EcuSync.TABLE_ID]。 */
    private const val TABLE_V_CODE = 1002
    private const val TABLE_C_CODE = 1016
    private const val MAX_CONTENT = 0xFFFF

    private val PACKED_STATUSES = setOf("En", "Enable", "Dis", "Disable")
    private val VALID_WIDTHS = setOf(1, 2, 4)

    /**
     * 打包後的 AMC 內容。只能由 [pack] 建立；[data]／[padded] 回傳副本，避免呼叫端改到已驗證的內容。
     */
    class Packed internal constructor(content: ByteArray, val cCode: Int, val tables: Int, skippedIds: List<Int>, internal val expected: Tune) {
        private val contentBytes = content.copyOf()
        private val paddedBytes = contentBytes + ByteArray((BLOCK - contentBytes.size % BLOCK) % BLOCK) { 0xFF.toByte() }

        /** 未補齊的內容。 */
        val data: ByteArray get() = contentBytes.copyOf()

        /** 補 FF 到 1024 倍數的內容。 */
        val padded: ByteArray get() = paddedBytes.copyOf()

        val checksum: Int = paddedBytes.sumOf { it.toInt() and 0xFF } and 0xFFFF
        val blocks: Int = paddedBytes.size / BLOCK

        /** 這個 C 版本有定義、但不在內容裡的非附掛表：EEPROM 或狀態不是 En／Dis。 */
        val skipped: List<Int> = skippedIds.toList()

        internal fun contentView(): ByteArray = contentBytes
        internal fun paddedView(): ByteArray = paddedBytes
    }

    class AmcException(message: String) : Exception(message)

    /**
     * 把調校檔目前的內容（含還沒存檔的修改）打包成 AMC，並在建立 [Packed] 前驗證：
     * 檔頭 V／C／Table ID 與表 1002／1016／1001 一致、C 版本的表序完整且順序固定、
     * 沒有重複或多出來的非預期表、每張表寬度與列數正確、總長度等於 ControlFile 算出的長度。
     * [overrides]：這幾張表改用給的值（即時調校時 ECU 不收的表用 ECU 上的值）；只能指定內容裡有的表。
     */
    fun pack(tune: Tune, overrides: Map<Int, List<LongArray>> = emptyMap()): Packed {
        if (tune.file.duplicateIds.isNotEmpty()) {
            throw AmcException("Duplicate tables in the tune: ${tune.file.duplicateIds.sorted().joinToString(", ")}")
        }

        val cCode = identityValue(tune, TABLE_C_CODE, "C code")
        if (cCode !in 0L..0xFFFFL) throw AmcException("C code $cCode exceeds the 16-bit request field")
        if (cCode != tune.file.cCode.toLong()) {
            throw AmcException("The tune header says C${tune.file.cCode} but table $TABLE_C_CODE says C$cCode")
        }
        val vCode = identityValue(tune, TABLE_V_CODE, "V code")
        if (vCode !in 0L..0xFFFFL) throw AmcException("V code $vCode exceeds the ECU identity field")
        if (vCode != tune.file.vCode.toLong()) {
            throw AmcException("The tune header says V${tune.file.vCode} but table $TABLE_V_CODE says V$vCode")
        }
        val tableId = identityValue(tune, EcuSync.TABLE_ID, "Table ID")
        val headerId = tableIdParts(tune.file.tableId)
            ?: throw AmcException("The tune header has no valid Table ID (${tune.file.tableId})")
        val tableIdBytes = listOf(24, 16, 8, 0).map { ((tableId ushr it) and 0xFF).toInt() }
        if (headerId != tableIdBytes) {
            throw AmcException("The tune header says Table ID ${tune.file.tableId} but table ${EcuSync.TABLE_ID} says ${EcuSync.tableIdText(tableId)}")
        }

        val code = cCode.toInt()
        val expected = expectedLayout(tune, code)
        val expectedIds = expected.mapTo(HashSet()) { it.absId }

        val badOverrides = overrides.keys.filter { it !in expectedIds }.sorted()
        if (badOverrides.isNotEmpty()) {
            throw AmcException("Override table(s) ${badOverrides.joinToString(", ")} are not in the C$code AMC layout")
        }

        val skipped = ArrayList<Int>()
        for (id in tune.file.tables.keys.sorted()) {
            val raw = tune.file.tables.getValue(id)
            if (raw.attached) continue
            val def = tune.definitions.tables[id]
                ?: throw AmcException("Table $id (${raw.name}) is not in the definitions")
            val status = def.versions[code]?.status
                ?: throw AmcException("Table $id (${def.name}) has no C$code entry in the definitions")
            if (def.isEeprom || status !in PACKED_STATUSES) {
                if (id in expectedIds) throw AmcException("Table $id (${def.name}) is not part of the C$code AMC layout")
                skipped += id
            } else if (id !in expectedIds) {
                throw AmcException("Table $id (${def.name}) is not part of the C$code AMC layout")
            }
        }

        var total = 0L
        val packedRows = LinkedHashMap<Int, List<LongArray>>(expected.size)
        for (def in expected) {
            val raw = tune.file.tables[def.absId]
                ?: throw AmcException("The tune is missing table ${def.absId} (${def.name}) for C$code")
            if (raw.attached) throw AmcException("Table ${def.absId} (${def.name}) is an attached table and cannot be packed")
            val rows = overrides[def.absId] ?: tune.rows(def.absId) ?: raw.rows
            validateShape(def, rows)
            packedRows[def.absId] = rows
            total += def.storedRows.toLong() * def.storedColumns * def.cellBytes
        }
        if (total < 1L || total > MAX_CONTENT.toLong()) {
            throw AmcException("Bad content length $total (the ECU request field is 16 bits)")
        }

        val out = ArrayList<Byte>(total.toInt())
        for (def in expected) {
            for (row in packedRows.getValue(def.absId)) out.addAll(EcuSync.encodeRow(def, row).toList())
        }
        if (out.size.toLong() != total) {
            throw AmcException("AMC content length ${out.size} does not match the ControlFile layout ($total)")
        }
        val frozen = Tune(tune.definitions, tune.scales, TuneFile.parse(tune.toXml()), tune.attachedDefinitions)
        for ((id, rows) in overrides) {
            if (id in setOf(TABLE_V_CODE, TABLE_C_CODE, EcuSync.TABLE_ID) &&
                (rows.size != 1 || rows[0].size != 1 || rows[0][0] != identityValue(tune, id, "identity"))) {
                throw AmcException("Override table $id disagrees with the tune header")
            }
            check(frozen.loadRows(id, rows.map { it.copyOf() }))
        }
        return Packed(out.toByteArray(), code, expected.size, skipped, frozen)
    }

    /**
     * [tune] 整包寫入時 AMC 內容裡會有的表＝真的會寫進 ECU 的表（照檔頭的 C 版本與定義檔；不做 [pack] 的其他驗證）。
     * 檔案裡有、ECU 上也讀得到，但這個 C 版本的狀態不是 En／Dis 的表不在裡面：整包寫入改不到它，ECU 上維持原值。
     */
    fun packedIds(tune: Tune): Set<Int> = expectedLayout(tune, tune.file.cCode).mapTo(LinkedHashSet()) { it.absId }

    /** 這個 C 版本要放進 AMC 的表，依 ControlFile 的表號排序。 */
    private fun expectedLayout(tune: Tune, code: Int): List<TableDef> {
        val out = ArrayList<TableDef>()
        for (def in tune.definitions.tables.values.sortedBy { it.absId }) {
            val status = def.versions[code]?.status ?: continue
            if (def.isEeprom || status !in PACKED_STATUSES) continue
            if (def.absId !in 0 until 0x1000) throw AmcException("Table ${def.absId} is outside the calibration object range")
            if (def.cellBytes !in VALID_WIDTHS) {
                throw AmcException("Table ${def.absId} (${def.name}) has unsupported width ${def.cellBytes} for C$code")
            }
            if (def.storedRows < 1 || def.storedColumns < 1) {
                throw AmcException("Table ${def.absId} (${def.name}) has an empty shape in the definitions")
            }
            out += def
        }
        return out
    }

    private fun identityValue(tune: Tune, id: Int, label: String): Long {
        val def = tune.definitions.tables[id]
            ?: throw AmcException("The tune has no $label table $id in the definitions")
        if (def.storedRows != 1 || def.storedColumns != 1) {
            throw AmcException("Table $id ($label) must be a single value in the definitions")
        }
        val raw = tune.file.tables[id]
            ?: throw AmcException("The tune is missing $label table $id")
        if (raw.attached) throw AmcException("Table $id ($label) is attached and cannot be packed")
        val rows = tune.rows(id) ?: raw.rows
        validateShape(def, rows)
        return rows[0][0]
    }

    private fun validateShape(def: TableDef, rows: List<LongArray>) {
        if (def.cellBytes !in VALID_WIDTHS) {
            throw AmcException("Table ${def.absId} (${def.name}) has unsupported width ${def.cellBytes}")
        }
        if (rows.size != def.storedRows) {
            throw AmcException("Table ${def.absId} (${def.name}) has ${rows.size} rows, expected ${def.storedRows}")
        }
        for ((r, row) in rows.withIndex()) {
            if (row.size != def.storedColumns) {
                throw AmcException("Table ${def.absId} (${def.name}) row $r has ${row.size} cells, expected ${def.storedColumns}")
            }
            for ((c, v) in row.withIndex()) {
                if (v < 0 || v > def.rawMax) {
                    throw AmcException("Table ${def.absId} (${def.name}) cell ($r,$c) is $v, outside 0..${def.rawMax}")
                }
            }
        }
    }

    private fun tableIdParts(text: String): List<Int>? {
        val parts = text.trim().split('_').map { it.trim().toIntOrNull() ?: return null }
        if (parts.size != 4 || parts.any { it !in 0..255 }) return null
        return parts
    }

    fun requestFrame(p: Packed): Frame {
        val size = p.contentView().size
        val ck = p.checksum
        return Frame(CanId.SYS, byteArrayOf(REQUEST.toByte(), (p.cCode ushr 8).toByte(), p.cCode.toByte(),
            (size ushr 8).toByte(), size.toByte(), (ck ushr 8).toByte(), ck.toByte()))
    }

    fun blockFrames(p: Packed, index: Int): List<Frame> {
        if (index !in 0 until p.blocks) throw AmcException("Block index $index is outside 0..${p.blocks - 1}")
        val d = p.paddedView().copyOfRange(index * BLOCK, (index + 1) * BLOCK)
        val out = ArrayList<Frame>(171)
        out += Frame(CanId.SYS, byteArrayOf(DATA.toByte(), 1, index.toByte(), 16) + d.copyOfRange(0, 4))
        for (seq in 2..171) {
            val o = 4 + (seq - 2) * 6
            out += Frame(CanId.SYS, byteArrayOf(DATA.toByte(), seq.toByte()) + d.copyOfRange(o, o + 6))
        }
        return out
    }
}
