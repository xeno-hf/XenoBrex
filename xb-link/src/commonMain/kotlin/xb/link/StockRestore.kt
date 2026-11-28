package xb.link

import xb.tune.Tune

/**
 * 還原原廠調校，逐表寫入的做法（ReX）：把官方原廠檔的值當目標，交給 [LiveTuning.restore] 一張一張寫進 ECU 並讀回確認。
 * 不整包寫 flash、不動韌體；原廠檔的平台與 V／C／Table_ID 要先跟 ECU 對上（[EcuSync.compatibility]）。
 * 只挑 ECU 讀得到的表（[Snapshot.ok]）。EEPROM 與附掛（SYMGU）的表不動，格子大小跟 ECU 上不同的也不寫（記在 [Plan.skipped]）。
 * 跟 ECU 現值相同的表不送，但 [always] 裡的表（儀表鈕會直接改的開關、學習開關）照樣交給還原去確認。
 */
object StockRestore {
    class Plan(
        /** 要寫的表與原廠值。 */
        val targets: Map<Int, List<LongArray>>,
        /** 跟 ECU 現值不同的表數。 */
        val differing: Int,
        /** 原廠檔沒有這張表、或格子大小跟 ECU 上不同：不寫。 */
        val skipped: List<Int>,
    )

    /** [current]：ECU 現在的值（即時調校中以 [LiveTuning.ecuRows] 為準）；沒有就用 [snapshot] 讀回的值。 */
    fun plan(snapshot: Snapshot, stock: Tune, current: (Int) -> List<LongArray>? = { null }, always: Set<Int> = emptySet()): Plan {
        val targets = LinkedHashMap<Int, List<LongArray>>()
        val skipped = ArrayList<Int>()
        var differing = 0
        for (r in snapshot.ok) {
            val id = r.def.absId
            if (r.def.isEeprom || stock.file.tables[id]?.attached == true) continue
            val rows = stock.rows(id)
            val now = current(id) ?: r.rows
            if (rows == null || rows.size != now.size || rows.indices.any { rows[it].size != now[it].size }) { skipped += id; continue }
            val same = rows.indices.all { rows[it].contentEquals(now[it]) }
            if (!same) differing++
            if (!same || id in always) targets[id] = rows.map { it.copyOf() }
        }
        return Plan(targets, differing, skipped)
    }
}
