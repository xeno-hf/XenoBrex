package xb.link

import rx.defs.AfrAxes
import rx.defs.AfrCells
import xb.tune.AxisLookup
import xb.tune.Scope
import xb.tune.Tune

/**
 * 每格空燃比統計（[AfrCells]）用的軸：直接拿這份調校檔裡油圖自己的軸，算出來的格子才跟編輯器上的同一格。
 * - 轉速×油門：表 4（燃油，依油門）、表 54（目標空燃比）；兩張的軸通常不同，由使用者挑。
 * - 轉速×進氣壓力：表 1（VM 燃油）。
 * 各平台都是這幾個表號；仍然核對那張表的準星變數真的是轉速與油門／壓力，不是就不用。
 */
object AfrTables {
    /** 會拿來用的表，依優先順序。 */
    val CANDIDATES: List<Pair<AfrCells.Axis, Int>> = listOf(AfrCells.Axis.Throttle to 4, AfrCells.Axis.Throttle to 54, AfrCells.Axis.Pressure to 1)

    /**
     * [tune] 裡可以用的軸；沒有就是空的（改用 [AfrAxes.default]）。
     * [read]：[tune] 是從 ECU 讀回來的時候，真的讀到的表；null＝整份都算數（使用者自己的檔案）。
     * 軸的刻度在沒讀到的表裡就不用——[tune] 裡留著的是範本的值，不是 ECU 的。
     */
    fun of(tune: Tune, read: Set<Int>? = null): List<AfrAxes> = CANDIDATES.mapNotNull { (axis, id) -> of(tune, axis, id, read) }

    /** 用指定的表 [id] 的軸；那張表不是轉速×油門、也不是轉速×進氣壓力就是 null。 */
    fun of(tune: Tune, id: Int): AfrAxes? = AfrCells.Axis.entries.firstNotNullOfOrNull { of(tune, it, id, null) }

    private fun of(tune: Tune, axis: AfrCells.Axis, id: Int, read: Set<Int>?): AfrAxes? {
        val def = tune.definition(id) ?: return null
        if (Scope.vars(def) != AfrCells.RPM_VAR to axis.varId) return null
        val x = (tune.axisX(def) as? AxisLookup.Found)?.axis ?: return null
        val y = (tune.axisY(def) as? AxisLookup.Found)?.axis ?: return null
        if (read != null && listOf(x, y).any { a -> a.sourceTable?.let { it !in read } == true }) return null
        // 跟編輯器顯示的格數一樣：軸比表長時只取表有的部分
        return axes(axis, x.values, def.storedColumns, y.values, def.storedRows, id, def.name)
    }

    /** 軸有兩格以上、由小到大才能用。 */
    fun axes(axis: AfrCells.Axis, rpm: FloatArray, columns: Int, y: FloatArray, rows: Int, id: Int, name: String): AfrAxes? {
        fun clean(a: FloatArray, n: Int): DoubleArray? = a.take(n).map { it.toDouble() }
            .takeIf { v -> v.size >= 2 && v.zipWithNext().all { (p, q) -> q >= p } && v.last() > v.first() }?.toDoubleArray()
        return AfrAxes(axis, clean(rpm, columns) ?: return null, clean(y, rows) ?: return null, AfrAxes.Table(id, name))
    }
}
