package rx.defs

import kotlin.math.abs
import kotlin.math.floor

/**
 * 從一份騎乘紀錄算出每一格的平均實測空燃比。只做統計，不改調校、不給修改建議。
 *
 * - 分格：每一筆歸到最近的軸點（跟油圖準星選格子的規則一樣，剛好在中點時算前一格）。
 * - 平均以時間加權：一筆的權重是到下一筆的時間；隔超過 [AfrRules.maxStepSeconds] 是斷線的空檔，那一筆只算平常的間隔。
 * - 時間倒退的部分不重複算：只算超過目前為止最晚時間的那一段。
 * - 不能代表那一格的時間先排除（[AfrSkip]），排除了多少一起回報。
 * - 實測值只認寬域含氧的 `AFR_WBO2`。沒有就回報沒有（[AfrProblem]），不拿目標值或窄域含氧代替。
 */
object AfrCells {
    /** 兩種分格方式的縱軸。 */
    enum class Axis(val channel: String, val varId: Int) {
        Throttle("TPS_Percent", 34),
        Pressure("Cyl1_Eng_AP", 45),
    }

    const val RPM_VAR = 26

    fun analyze(s: AfrSamples, axes: AfrAxes, rules: AfrRules = AfrRules()): AfrReport {
        val skipped = LinkedHashMap<AfrSkip, AfrReport.Amount>()
        fun fail(p: AfrProblem) = AfrReport(axes, emptyMap(), s.seconds, AfrReport.Amount(0, 0.0), skipped, p)
        if (s.size < 2) return fail(AfrProblem.Empty)
        val rpm = s.rpm ?: return fail(AfrProblem.MissingChannel("RPM"))
        val afr = s.afr ?: return fail(AfrProblem.NoAfrChannel)
        val y = (if (axes.axis == Axis.Throttle) s.throttle else s.pressure) ?: return fail(AfrProblem.MissingChannel(axes.axis.channel))
        if (!usable(s, rpm, afr, rules)) return fail(AfrProblem.NoAfrReading)

        class Sum { var seconds = 0.0; var afr = 0.0; var target = 0.0; var samples = 0 }
        val sums = HashMap<Int, Sum>()
        var usedSamples = 0
        var usedSeconds = 0.0
        var latest = s.time[0]
        for (i in 0 until s.size - 1) {
            latest = maxOf(latest, s.time[i])
            val step = s.time[i + 1] - latest
            val dt = weight(s, step, rules)
            val why = skip(s, rpm, afr, i, step, rules)
            if (why != null) {
                val a = skipped[why]
                skipped[why] = AfrReport.Amount((a?.samples ?: 0) + 1, (a?.seconds ?: 0.0) + dt)
                continue
            }
            val c = sums.getOrPut(nearest(axes.y, y[i]) * axes.rpm.size + nearest(axes.rpm, rpm[i])) { Sum() }
            c.seconds += dt
            c.afr += afr[i] * dt
            s.target?.let { c.target += it[i] * dt }
            c.samples++
            usedSamples++
            usedSeconds += dt
        }
        val cells = sums.entries.associate { (k, c) ->
            AfrReport.At(k / axes.rpm.size, k % axes.rpm.size) to
                AfrCell(c.afr / c.seconds, if (s.target != null) c.target / c.seconds else null, c.seconds, c.samples)
        }
        return AfrReport(axes, cells, s.seconds, AfrReport.Amount(usedSamples, usedSeconds), skipped, null)
    }

    /** 一筆算幾秒：[step]＝到下一筆的時間；中間斷了就只算平常的間隔。平常就隔很久的紀錄最多算 [AfrRules.maxStepSeconds]。 */
    private fun weight(s: AfrSamples, step: Double, r: AfrRules): Double =
        if (step > r.maxStepSeconds) minOf(s.usualStep, r.maxStepSeconds) else maxOf(step, 0.0)

    /** 這一筆不採用的原因；null＝採用。同時符合多個時算最前面的那一個。 */
    private fun skip(s: AfrSamples, rpm: DoubleArray, afr: DoubleArray, i: Int, step: Double, r: AfrRules): AfrSkip? {
        val tps = s.throttle
        return when {
            step <= 0.0 -> AfrSkip.BadTime
            rpm[i] < r.minRpm -> AfrSkip.EngineOff
            s.fuelCut?.get(i) == true -> AfrSkip.FuelCut
            tps != null && tps[i] < r.closedThrottle && rpm[i] > r.coastRpm -> AfrSkip.Coasting
            !reading(s, afr, i, r) -> AfrSkip.NoReading
            tps != null && i > 0 && s.time[i] > s.time[i - 1] &&
                abs(tps[i] - tps[i - 1]) / (s.time[i] - s.time[i - 1]) > r.throttleRate -> AfrSkip.ThrottleMoving
            else -> null
        }
    }

    private fun reading(s: AfrSamples, afr: DoubleArray, i: Int, r: AfrRules) =
        afr[i] >= r.minAfr && afr[i] < r.maxAfr && s.ready?.get(i) != false

    /** 整份紀錄有沒有像樣的寬域讀值。引擎轉了 [AfrRules.stuckSeconds] 秒以上、讀值卻從頭到尾一模一樣，當成沒有在量。 */
    private fun usable(s: AfrSamples, rpm: DoubleArray, afr: DoubleArray, r: AfrRules): Boolean {
        var first = Double.NaN
        var any = false
        var seconds = 0.0
        var latest = s.time[0]
        for (i in 0 until s.size) {
            latest = maxOf(latest, s.time[i])
            if (!reading(s, afr, i, r)) continue
            any = true
            if (rpm[i] < r.minRpm) continue
            if (first.isNaN()) first = afr[i] else if (afr[i] != first) return true
            if (i + 1 < s.size) seconds += weight(s, s.time[i + 1] - latest, r)
        }
        return any && seconds < r.stuckSeconds
    }

    /** 最近的軸點；[axis] 由小到大。 */
    fun nearest(axis: DoubleArray, v: Double): Int {
        var i = 0
        while (i < axis.size && axis[i] < v) i++
        return when {
            i == 0 -> 0
            i == axis.size -> axis.size - 1
            axis[i] - v < v - axis[i - 1] -> i
            else -> i - 1
        }
    }
}

/** 排除與判斷的門檻。 */
class AfrRules(
    /** 兩筆隔超過這麼多秒：中間斷了。 */
    val maxStepSeconds: Double = 0.5,
    /** 轉速低於這個當成引擎沒在轉。 */
    val minRpm: Double = 300.0,
    /** 油門開度低於 [closedThrottle]（%）而且轉速高於 [coastRpm]：收油滑行。 */
    val closedThrottle: Double = 1.0,
    val coastRpm: Double = 2500.0,
    /** 油門每秒變化超過這麼多（%）：正在加減油，讀值跟不上。 */
    val throttleRate: Double = 40.0,
    /** 合理的讀值範圍（含 [minAfr]、不含 [maxAfr]）；沒接或還沒熱好時固定在 25.5 附近。 */
    val minAfr: Double = 8.0,
    val maxAfr: Double = 25.4,
    val stuckSeconds: Double = 30.0,
)

/** 排除的原因。 */
enum class AfrSkip { EngineOff, FuelCut, Coasting, ThrottleMoving, NoReading, BadTime }

/** 算不出來的原因。 */
sealed interface AfrProblem {
    /** 沒有資料列。 */
    data object Empty : AfrProblem
    /** 紀錄裡沒有寬域空燃比這個通道。 */
    data object NoAfrChannel : AfrProblem
    /** 有通道，但沒有可用的讀值（沒接感知器、沒熱好、讀值不動）。 */
    data object NoAfrReading : AfrProblem
    data class MissingChannel(val name: String) : AfrProblem
}

/** 格子的軸，由小到大。[table]＝軸來自哪一張表；null＝內建的預設軸。 */
class AfrAxes(val axis: AfrCells.Axis, val rpm: DoubleArray, val y: DoubleArray, val table: Table? = null) {
    data class Table(val id: Int, val name: String)

    /** 內容一樣就算同一組軸：表格重讀而軸沒變時，畫面不用重算、選取的格子也留著。 */
    override fun equals(other: Any?): Boolean =
        other is AfrAxes && axis == other.axis && table == other.table && rpm.contentEquals(other.rpm) && y.contentEquals(other.y)

    override fun hashCode(): Int = ((axis.hashCode() * 31 + table.hashCode()) * 31 + rpm.contentHashCode()) * 31 + y.contentHashCode()

    init {
        for (a in listOf(rpm, y)) {
            require(a.isNotEmpty()) { "empty axis" }
            for (i in 1 until a.size) require(a[i] >= a[i - 1]) { "axis is not ascending" }
        }
    }

    companion object {
        /** 沒有開調校檔時用的軸：轉速每 800 一格；油門 9 格，或進氣壓力 27.5～105.625 kPa 共 26 格。 */
        fun default(axis: AfrCells.Axis): AfrAxes = AfrAxes(
            axis,
            DoubleArray(20) { 800.0 * (it + 1) },
            when (axis) {
                AfrCells.Axis.Throttle -> doubleArrayOf(0.0, 2.0, 4.7, 9.8, 20.0, 40.0, 60.0, 80.0, 100.0)
                AfrCells.Axis.Pressure -> DoubleArray(26) { 27.5 + 3.125 * it }
            },
        )
    }
}

/** 一格的統計。[target]＝這一格期間的目標空燃比平均；紀錄裡沒有目標值就是 null。 */
class AfrCell(val afr: Double, val target: Double?, val seconds: Double, val samples: Int) {
    val difference: Double? get() = target?.let { afr - it }
}

/** 使用者設的上下限；null＝那一邊不設。 */
data class AfrLimits(val low: Double? = null, val high: Double? = null, val minSeconds: Double = DEFAULT_MIN_SECONDS) {
    /** 下限比上限高：不標，畫面要說明。 */
    val reversed: Boolean get() = low != null && high != null && low > high
    val active: Boolean get() = (low != null || high != null) && !reversed

    enum class Mark { TooShort, Below, Above, None }

    /** 用畫面上看到的兩位小數比：顯示 13.00 的格子不會被說成高於 13。 */
    fun mark(c: AfrCell): Mark {
        val shown = floor(c.afr * 100 + 0.5) / 100
        return when {
            c.seconds < minSeconds - 1e-9 -> Mark.TooShort
            !active -> Mark.None
            low != null && shown < low -> Mark.Below
            high != null && shown > high -> Mark.Above
            else -> Mark.None
        }
    }

    companion object { const val DEFAULT_MIN_SECONDS = 1.0 }
}

class AfrReport(
    val axes: AfrAxes,
    /** 有資料的格子。 */
    val cells: Map<At, AfrCell>,
    /** 整份紀錄的長度。 */
    val seconds: Double,
    val used: Amount,
    val skipped: Map<AfrSkip, Amount>,
    /** null＝算出來了（格子仍可能是空的：全部都被排除）。 */
    val problem: AfrProblem?,
) {
    /** 縱軸第 [row] 格、轉速第 [col] 格，從 0 起。 */
    data class At(val row: Int, val col: Int)
    class Amount(val samples: Int, val seconds: Double)

    /** 超出 [limits] 的格子：高於上限的在前，各自依超出的量由大到小。 */
    fun outside(limits: AfrLimits): List<Pair<At, AfrCell>> {
        fun of(m: AfrLimits.Mark) = cells.entries.filter { limits.mark(it.value) == m }
        val above = of(AfrLimits.Mark.Above).sortedWith(compareBy({ -it.value.afr }, { it.key.row }, { it.key.col }))
        val below = of(AfrLimits.Mark.Below).sortedWith(compareBy({ it.value.afr }, { it.key.row }, { it.key.col }))
        return (above + below).map { it.key to it.value }
    }
}

/**
 * 計算用的欄位，每欄一個陣列、長度都是 [size]。沒有的通道是 null。
 * [time] 是秒。[fuelCut]：那一筆有沒有在斷油；[ready]：寬域含氧有沒有準備好。
 */
class AfrSamples(
    val time: DoubleArray,
    val rpm: DoubleArray?,
    val throttle: DoubleArray?,
    val pressure: DoubleArray?,
    val afr: DoubleArray?,
    val target: DoubleArray? = null,
    val fuelCut: BooleanArray? = null,
    val ready: BooleanArray? = null,
    /** 紀錄裡的進氣壓力是 psi（絕對壓力），[pressure] 已經換成 kPa。 */
    val pressureWasPsi: Boolean = false,
) {
    val size: Int get() = time.size
    /** 平常兩筆之間隔幾秒（中位數，剛好一半一半時取短的，斷訊的空檔才不會被當成平常）；沒有就是 0。建立時算一次，換軸重算格子不用再排序。 */
    val usualStep: Double = DoubleArray(maxOf(0, time.size - 1)) { time[it + 1] - time[it] }.let { d ->
        d.sort()
        val first = d.indexOfFirst { it > 0 }
        if (first < 0) 0.0 else d[(first + d.size - 1) / 2]
    }
    val seconds: Double = if (size < 2) 0.0 else maxOf(0.0, time.max() - time[0])

    init {
        for (n in listOfNotNull(rpm?.size, throttle?.size, pressure?.size, afr?.size, target?.size, fuelCut?.size, ready?.size)) require(n == size) { "column length" }
    }

    companion object {
        /**
         * 同一個通道在紀錄裡的名稱：ReX 錄的位元通道帶容器名（`Mode1.Inj_Cut`），XTune 的不帶（`Inj_Cut`）。
         * 只列出認得的名稱，不用字尾去猜。
         *
         * 斷油只看引擎的 Mode1（實際紀錄裡跟噴油時間 0 對得上）。MGU_Mode1 也有一個 Inj_Cut，XTune 的紀錄裡整趟都是 1、
         * 照樣在噴油，不是引擎斷油；不帶容器名時靠 VAR ID 認，
         * 認不出來就不用（還有噴油時間可以判斷）。
         */
        private const val FUEL_CUT = "Mode1.Inj_Cut"
        private const val BARE_FUEL_CUT = "Inj_Cut"
        private const val ENGINE_INJ_CUT_ID = -96
        private val READY = listOf("Fuel5.WBO2_Ready", "WBO2_Ready")
        private const val PULSE = "Cyl1_Comn_FuelPW"
        private val NEEDED = setOf("Time", "RPM", "TPS_Percent", "Cyl1_Eng_AP", "AFR_WBO2", "AFR_Target", PULSE, FUEL_CUT, BARE_FUEL_CUT) + READY

        /** 給 [LogaReader] 的 keep：只留計算用得到的通道。 */
        fun needs(channel: String): Boolean = channel in NEEDED

        private const val PSI_TO_KPA = 6.894757

        /**
         * XTune 照 App 的單位設定存進氣壓力，檔案裡沒有寫是 kPa 還是 psi，用數值範圍判斷：
         * - 整份都不超過 20：一定是 psi（關著油門的 kPa 也有十幾，但不會整份都這麼低）；
         * - 最高不到 45、而且低於 10：psi（增壓車）。感知器最低約 15 kPa，kPa 的紀錄不會低於 10；
         * - 其他是 kPa。
         *
         * 只看引擎在轉的部分（沒有就全看），而且兩端各去掉 0.5%（至少一筆）：零星的壞值（例如一筆 0）不能改變整份的單位。
         */
        internal fun isPsi(ap: DoubleArray, rpm: DoubleArray?): Boolean {
            val running = ap.indices.filter { rpm != null && rpm[it] > 300 && ap[it] > 0 }.let { on -> DoubleArray(on.size) { ap[on[it]] } }
            val v = if (running.isNotEmpty()) running else ap.filter { it > 0 }.toDoubleArray()
            if (v.isEmpty()) return false
            v.sort()
            val cut = if (v.size < 3) 0 else maxOf(1, v.size / 200)
            val low = v[cut]; val high = v[v.size - 1 - cut]
            return high <= 20.0 || (high < 45.0 && low < 10.0)
        }

        fun of(loga: Loga): AfrSamples {
            fun col(name: String): DoubleArray? = if (name in loga.names) loga.column(name) else null
            val n = loga.rows.size
            val ids = loga.varIds.takeIf { it.size == loga.names.size }
            val flags = loga.names.indices.filter { loga.names[it] == FUEL_CUT || loga.names[it] == BARE_FUEL_CUT && ids?.get(it) == ENGINE_INJ_CUT_ID }.map(loga::columnAt)
            // 減速斷油時旗標不一定會亮，但噴油時間是 0。整份都是 0 代表這台沒有這個值，不拿來判斷
            val pulse = col(PULSE)?.takeIf { p -> p.any { it > 0.0 } }
            val cut = if (flags.isEmpty() && pulse == null) null
                else BooleanArray(n) { i -> flags.any { it[i] >= 1.0 } || (pulse != null && pulse[i] <= 0.0) }
            // 全部是 0＝沒有這個值
            val ap = col("Cyl1_Eng_AP")?.takeIf { p -> p.any { it > 0.0 } }
            val rpm = col("RPM")
            val psi = ap != null && isPsi(ap, rpm)
            if (psi) for (i in ap!!.indices) ap[i] *= PSI_TO_KPA
            return AfrSamples(
                time = (col("Time") ?: throw IllegalArgumentException("no channel Time")).also { t -> for (i in t.indices) t[i] /= 1000.0 },
                rpm = rpm, throttle = col("TPS_Percent"), pressure = ap,
                afr = col("AFR_WBO2"), target = col("AFR_Target"), fuelCut = cut,
                ready = READY.firstNotNullOfOrNull(::col)?.let { r -> BooleanArray(n) { r[it] >= 1.0 } },
                pressureWasPsi = psi,
            )
        }
    }
}
