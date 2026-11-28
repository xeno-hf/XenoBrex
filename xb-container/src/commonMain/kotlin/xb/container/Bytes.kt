package xb.container

import kotlin.io.encoding.Base64

/** 開頭是不是 UTF-8 的 BOM（EF BB BF）。 */
internal fun ByteArray.hasBom(): Boolean =
    size >= 3 && this[0] == 0xEF.toByte() && this[1] == 0xBB.toByte() && this[2] == 0xBF.toByte()

/** UTF-8 文字，去掉開頭的 BOM。 */
internal fun ByteArray.utf8Text(): String = decodeToString().removePrefix("﻿")

/** Base64：解碼時結尾的 `=` 可有可無（跟 JDK 的基本解碼器一樣），編碼時照標準補齊。 */
internal val base64: Base64 = Base64.Default.withPadding(Base64.PaddingOption.PRESENT_OPTIONAL)

/** 小端序讀取；呼叫端先確認範圍。 */
internal fun ByteArray.u16le(o: Int): Int = (this[o].toInt() and 0xFF) or ((this[o + 1].toInt() and 0xFF) shl 8)
internal fun ByteArray.u32le(o: Int): Long = u16le(o).toLong() or (u16le(o + 2).toLong() shl 16)
internal fun ByteArray.u64le(o: Int): Long = u32le(o) or (u32le(o + 4) shl 32)

/***/
internal class Crc32 {
    private var crc = 0xFFFFFFFFL

    fun update(b: ByteArray, off: Int = 0, len: Int = b.size - off) {
        var c = crc
        for (i in off until off + len) c = TABLE[((c xor b[i].toLong()) and 0xFF).toInt()] xor (c ushr 8)
        crc = c
    }

    val value: Long get() = crc xor 0xFFFFFFFFL

    companion object {
        private val TABLE = LongArray(256) { n ->
            var c = n.toLong()
            repeat(8) { c = if (c and 1L != 0L) 0xEDB88320L xor (c ushr 1) else c ushr 1 }
            c
        }

        fun of(b: ByteArray): Long = Crc32().also { it.update(b) }.value
    }
}
