package xb.app

import java.math.BigDecimal
import java.math.MathContext
import java.util.Locale
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/** iPad 用的純 Kotlin 數字格式（Format.kt）跟桌面版用的 Java 結果一樣。 */
class FormatTest {
    private val samples: List<Double> = buildList {
        addAll(listOf(0.0, -0.0, 1.0, -1.0, 0.5, 1.5, 2.5, -2.5, 0.125, 0.15, 0.25, 0.35, 1.005, 2.675, 9.995, 99.5, 999.9999,
            0.001, 0.0049, 0.005, 0.0051, 1e-7, 123456.789, 1e15, 1.0E21, 4.35, 14.7, 0.1 + 0.2, 1.0 / 3, 2.0 / 3, 255.0, 65535.0,
            Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY))
        val r = Random(20261125)
        // 調校表常見的值：raw × 縮放（0.1、0.01、1/256…）再加正負號
        repeat(4000) {
            val scale = listOf(1.0, 0.1, 0.01, 0.001, 1.0 / 256, 0.5, 0.25, 1.0 / 1024, 0.0625)[r.nextInt(9)]
            add((r.nextInt(-70000, 70000) * scale))
        }
        repeat(2000) { add(r.nextDouble(-1e6, 1e6)) }
        repeat(500) { add(r.nextDouble(-1.0, 1.0) * 1e-4) }
    }

    @Test fun fixedMatchesJava() {
        for (v in samples) for (d in 0..6) {
            assertEquals(String.format(Locale.ROOT, "%.${d}f", v), formatFixedPortable(v, d), "v=$v d=$d")
        }
    }

    /** 步進值：6 位有效數字，跟 BigDecimal 一樣以 double 的精確值四捨五入（不是最短十進位）。 */
    @Test fun significantMatchesBigDecimal() {
        val steps = listOf(0.1, 0.5, 1.0, 2.0, 0.25, 0.01, 0.001, 5.0, 10.0, 100.0, 0.0625, 1.0 / 3, 0.2, 0.3, 1.5, 12.5, 1e-5, 123456.0, 1234567.0, 0.00390625, 3.0,
            1.234565, -1.234565, 9.9999995, 999999.5)
        for (v in steps + samples.filter { it.isFinite() }) for (n in 1..8) {
            val want = BigDecimal(v).round(MathContext(n)).stripTrailingZeros().toPlainString()
            assertEquals(want, formatSignificantPortable(v, n), "v=$v n=$n")
        }
    }
}
