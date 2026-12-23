package rx.defs

import rx.protocol.ByteSink

/**
 * XTune `.loga` 讀取（純文字 CSV；格式 ）。
 *
 * 規則與分析管線 `analysis/loga_analyze2.parse` 對齊：空行略過；任何欄位無法轉數字
 * 或欄數 ≠ VAR NAME 數的列一律拒收並計數，**不補零**。
 */
class Loga(
    val header: Map<String, String>,
    val varIds: List<Int>,
    val groups: List<String>,
    val names: List<String>,
    /** 列優先：rows[i][j]＝第 i 列第 j 欄（第 0 欄為 Time ms）。 */
    val rows: List<DoubleArray>,
    val rejectedRows: Int,
) {
    fun column(name: String): DoubleArray {
        val j = names.indexOf(name)
        require(j >= 0) { "no channel $name" }
        return columnAt(j)
    }

    /** 第 [j] 欄（名稱可能重複，見 [names]）。 */
    fun columnAt(j: Int): DoubleArray = DoubleArray(rows.size) { rows[it][j] }

    companion object {
        /** 整份在記憶體裡的紀錄。很長的紀錄用 [LogaReader] 一段一段餵。 */
        fun parse(bytes: ByteArray): Loga = LogaReader().run { feed(bytes, 0, bytes.size); finish() }
    }
}

/**
 * 分段讀 `.loga`：[feed] 依序餵檔案內容（切在哪裡都可以），最後 [finish]。規則跟 [Loga.parse] 是同一份。
 *
 * [keep]：只留名稱符合的通道（null＝全留）。沒留的欄照樣檢查能不能轉數字，整列收不收不變；
 * 幾十分鐘、兩百多個通道的紀錄全留會用掉上百 MB，只看幾個通道時就給 [keep]。留下的資料量有上限（[maxValues]），超過丟 [LogaTooLongException]。
 */
class LogaReader(private val keep: ((String) -> Boolean)? = null, private val maxValues: Long = if (keep == null) MAX_ALL_VALUES else MAX_VALUES) {
    private val line = ByteSink(4096)
    private var head: StringBuilder? = StringBuilder()
    private var header: Map<String, String> = emptyMap()
    private var names = emptyList<String>()
    private var ids = emptyList<Int>()
    private var groups = emptyList<String>()
    private var columns = 0
    /** 第 j 欄存到第幾格；−1＝不留。 */
    private var slot = IntArray(0)
    private val rows = ArrayList<DoubleArray>(20000)
    private var rejected = 0

    fun feed(b: ByteArray, from: Int, to: Int) {
        var start = from
        for (i in from until to) if (b[i] == NL) {
            add(b, start, i)
            endLine()
            start = i + 1
        }
        add(b, start, to)
    }

    /** 不是 loga 的檔案（沒有換行、一直沒有資料段）不會整份堆在記憶體裡。 */
    private fun add(b: ByteArray, from: Int, to: Int) {
        require(line.size + (to - from) <= MAX_LINE) { NOT_LOGA }
        line.write(b, from, to - from)
    }

    fun finish(): Loga {
        if (line.size > 0) endLine()
        require(head == null) { NOT_LOGA }
        return Loga(header, ids, groups, names, rows, rejected)
    }

    private fun endLine() {
        val text = line.toByteArray().decodeToString()
        line.reset()
        val h = head
        if (h == null) { row(text); return }
        val ds = text.indexOf("<DATA START>")
        if (ds < 0) { require(h.length + text.length < MAX_HEAD) { NOT_LOGA }; h.append(text).append('\n'); return }
        require(h.length + ds < MAX_HEAD) { NOT_LOGA }
        head = null
        readHead(h.append(text, 0, ds).toString())
    }

    private fun readHead(headText: String) {
        val map = LinkedHashMap<String, String>()
        for (raw in headText.lineSequence()) {
            val l = raw.trimEnd('\r')
            if (l.startsWith("<")) continue
            val k = l.indexOf(':')
            if (k > 0) map[l.substring(0, k)] = l.substring(k + 1)
        }
        fun section(tag: String): List<String> {
            val i = headText.indexOf("<$tag>")
            if (i < 0) return emptyList()
            val start = headText.indexOf('\n', i) + 1
            var end = headText.indexOf('\n', start)
            if (end < 0) end = headText.length
            val line = headText.substring(start, end)
            require(line.count { it == ',' } < MAX_COLUMNS) { NOT_LOGA }
            return line.trimEnd('\r').split(',')
        }
        val all = section("VAR NAME").map { it.trim() }
        // 壞掉的編號留著位置（記成 0）：拿掉的話後面的會對到別的欄
        val allIds = section("VAR ID").dropLastWhile { it.isBlank() }.map { it.trim().toIntOrNull() ?: 0 }
        val allGroups = section("VAR GROUP")
        header = map
        columns = all.size
        slot = IntArray(all.size)
        var n = 0
        for (j in all.indices) slot[j] = if (keep == null || keep.invoke(all[j])) n++ else -1
        fun <T> kept(list: List<T>): List<T> = if (n == all.size || list.size != all.size) list else list.filterIndexed { j, _ -> slot[j] >= 0 }
        names = kept(all); ids = kept(allIds); groups = kept(allGroups)
    }

    private fun row(raw: String) {
        if (raw.isBlank()) return
        val parts = raw.trimEnd('\r').split(',')
        if (parts.size != columns) { rejected++; return }
        val out = DoubleArray(names.size)
        for (j in parts.indices) {
            val v = parts[j].trim().toDoubleOrNull()
            if (v == null || !v.isFinite()) { rejected++; return }
            if (slot[j] >= 0) out[slot[j]] = v
        }
        // 每一列另外算陣列本身的負擔
        if ((rows.size + 1L) * (out.size + 3) > maxValues) throw LogaTooLongException()
        rows += out
    }

    companion object {
        /** 約 64 MB：留 10 個通道時約 60 萬列（每秒 20 列可以放 8 小時）。 */
        const val MAX_VALUES = 8L shl 20
        /** 全部通道都留（體驗模式重播）：約 400 MB，兩百多個通道約兩個多小時。 */
        const val MAX_ALL_VALUES = 48L shl 20
        /** 真的紀錄兩百多欄。 */
        private const val MAX_COLUMNS = 4096
        private const val NL: Byte = 10
        private const val MAX_LINE = 4 shl 20
        private const val MAX_HEAD = 8 shl 20
        private const val NOT_LOGA = "not a loga: missing <DATA START>"
    }
}

/** 紀錄太長，留在記憶體裡會不夠用（[LogaReader]）。 */
class LogaTooLongException : RuntimeException("The log is too long")
