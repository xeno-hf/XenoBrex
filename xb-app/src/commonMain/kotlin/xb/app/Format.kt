package xb.app

import kotlin.math.abs

// 數字轉文字的純 Kotlin 版（iPad 用；桌面版用 Java 的 String.format／BigDecimal，jvmTest 拿兩邊對照）。
// 兩種做法跟 Java 各自一致：
// - 固定小數位（%.nf）：先取能還原成同一個 double 的最短十進位字串，再四捨五入（HALF_UP）。
// - 有效位數：用 double 的精確二進位值（同 BigDecimal(double)）四捨五入，不先取最短十進位。

/** abs(v) 的最短十進位數字：digits 不含前導 0，值＝0.digits × 10^point。v＝0 時 digits 是空的。 */
private fun shortestDigits(v: Double): Pair<String, Int> {
    val s = abs(v).toString()
    val e = s.indexOfFirst { it == 'E' || it == 'e' }
    val mantissa = if (e < 0) s else s.substring(0, e)
    val exp = if (e < 0) 0 else s.substring(e + 1).removePrefix("+").toInt()
    val dot = mantissa.indexOf('.')
    val intPart = if (dot < 0) mantissa else mantissa.substring(0, dot)
    val fracPart = if (dot < 0) "" else mantissa.substring(dot + 1)
    var digits = intPart + fracPart
    var point = intPart.length + exp
    val lead = digits.indexOfFirst { it != '0' }
    if (lead < 0) return "" to 0
    digits = digits.substring(lead).trimEnd('0')
    point -= lead
    return digits to point
}

/** 留前 [keep] 位、看下一位四捨五入；進位可能多出一位（point＋1）。 */
private fun roundDigits(digits: String, point: Int, keep: Int): Pair<String, Int> {
    if (keep < 0) return "" to point
    if (keep >= digits.length) return digits to point
    val up = digits[keep] >= '5'
    var kept = digits.substring(0, keep)
    if (!up) return kept to point
    val chars = kept.toCharArray()
    var i = chars.size - 1
    while (i >= 0) {
        if (chars[i] == '9') { chars[i] = '0'; i-- } else { chars[i] = chars[i] + 1; break }
    }
    kept = chars.concatToString()
    return if (i < 0) ("1$kept") to (point + 1) else kept to point
}

/** 同 `String.format(Locale.ROOT, "%.<decimals>f", v)`。 */
internal fun formatFixedPortable(v: Double, decimals: Int): String {
    if (v.isNaN()) return "NaN"
    if (v.isInfinite()) return if (v > 0) "Infinity" else "-Infinity"
    val negative = v < 0 || (v == 0.0 && 1.0 / v < 0)
    val (d0, p0) = shortestDigits(v)
    val (digits, point) = if (d0.isEmpty()) "" to 0 else roundDigits(d0, p0, p0 + decimals)
    // 整數部分：point 位；不足補 0。小數部分：point 之後 decimals 位
    val intPart = if (point <= 0) "0" else (digits.take(point)).padEnd(point, '0')
    val frac = StringBuilder()
    for (k in 0 until decimals) {
        val idx = point + k
        frac.append(if (idx in digits.indices) digits[idx] else '0')
    }
    val sign = if (negative) "-" else ""
    return if (decimals == 0) sign + intPart else "$sign$intPart.$frac"
}

/**
 * abs(v) 的精確十進位數字（double 的二進位值完整展開，同 `BigDecimal(v)`），格式同 [shortestDigits]。
 * v＝m×2^e：e≥0 時是整數 m×2^e；e<0 時是 m×5^(−e) 再把小數點往左移 −e 位。
 */
private fun exactDigits(v: Double): Pair<String, Int> {
    val bits = v.toRawBits()
    val rawExp = ((bits ushr 52) and 0x7FF).toInt()
    val frac = bits and 0xFFFFFFFFFFFFFL
    if (rawExp == 0 && frac == 0L) return "" to 0
    val m = if (rawExp == 0) frac else frac or (1L shl 52)
    val e = if (rawExp == 0) -1074 else rawExp - 1075
    // 十億進位的大整數（低位在前），只需要乘小整數
    val limbs = ArrayList<Long>()
    var x = m
    while (x > 0) { limbs += x % 1_000_000_000L; x /= 1_000_000_000L }
    fun times(k: Long) {
        var carry = 0L
        for (i in limbs.indices) { val t = limbs[i] * k + carry; limbs[i] = t % 1_000_000_000L; carry = t / 1_000_000_000L }
        while (carry > 0) { limbs += carry % 1_000_000_000L; carry /= 1_000_000_000L }
    }
    repeat(if (e >= 0) e else -e) { times(if (e >= 0) 2L else 5L) }
    val text = StringBuilder(limbs.last().toString())
    for (i in limbs.size - 2 downTo 0) text.append(limbs[i].toString().padStart(9, '0'))
    val all = text.toString()
    val point = all.length + (if (e >= 0) 0 else e)
    return all.trimEnd('0') to point
}

/** 同 `BigDecimal(v).round(MathContext(digits)).stripTrailingZeros.toPlainString`：以 double 的精確值四捨五入（HALF_UP）。 */
internal fun formatSignificantPortable(v: Double, significant: Int): String {
    if (v.isNaN() || v.isInfinite()) return v.toString()
    val (d0, p0) = exactDigits(v)
    if (d0.isEmpty()) return "0"
    val (r, point) = roundDigits(d0, p0, significant)
    val digits = r.trimEnd('0')
    val sign = if (v < 0) "-" else ""
    return sign + when {
        point <= 0 -> "0." + "0".repeat(-point) + digits
        point >= digits.length -> digits + "0".repeat(point - digits.length)
        else -> digits.substring(0, point) + "." + digits.substring(point)
    }
}
