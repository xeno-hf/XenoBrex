package xb.container

import okio.IOException

internal data class ArchiveLimits(
    val compressed: Long,
    val entry: Long,
    val total: Long,
    val entries: Int,
    val depth: Int = 2,
)

internal object ArchiveSafety {
    val PROJECT = ArchiveLimits(128L shl 20, 64L shl 20, 256L shl 20, 4096)
    val RIDE = ArchiveLimits(1L shl 30, 1L shl 30, 2L shl 30, 4096)
    val PACKAGE = ArchiveLimits(1L shl 30, 256L shl 20, 2L shl 30, 30_000, 2)

    private val reserved = Regex("(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\\..*)?")

    fun validateMemberName(name: String) {
        val parts = name.removeSuffix("/").split('/')
        if (name.isEmpty() || name.length > 512 || '\\' in name || parts.any { part ->
            part.isEmpty() || part == "." || part == ".." || ':' in part || part.last() == '.' || part.last() == ' ' ||
                part.any { it.code < 32 || it in "<>\"|?*" } ||
                reserved.matches(part)
        }) throw IOException("Unsafe archive member name")
    }
}

/** 計算實際解壓位元組；不採信 ZIP 宣告的大小。 */
internal class ArchiveBudget(val limits: ArchiveLimits) {
    private var count = 0
    private var expanded = 0L

    fun entry(name: String) {
        ArchiveSafety.validateMemberName(name)
        if (++count > limits.entries) throw IOException("Too many archive members (limit ${limits.entries})")
    }

    /** 這一個成員最多還能解出幾個位元組。 */
    fun allowance(): Long = minOf(limits.entry, limits.total - expanded)

    /** 記下實際解出的位元組；超過額度就丟例外。 */
    fun spend(n: Long) {
        if (n < 0 || n > allowance()) throw IOException("Archive expands beyond its size limit")
        expanded += n
    }

    /** 讀出整個成員內容，算進額度；[max] 是這一個成員自己的上限。 */
    fun read(zip: ZipArchive, entry: ZipArchive.Entry, max: Long = Long.MAX_VALUE): ByteArray {
        val bytes = zip.readBytes(entry, minOf(max, allowance()))
        spend(bytes.size.toLong())
        return bytes
    }

    /** 不需要內容的成員：照樣完整解一次（驗 CRC、算額度），不留資料；給了 [sink] 就一段一段交給它。 */
    fun consume(zip: ZipArchive, entry: ZipArchive.Entry, sink: ((ByteArray, Int, Int) -> Unit)? = null): Long {
        val n = if (sink == null) zip.drain(entry, allowance()) else zip.chunks(entry, allowance(), sink)
        spend(n)
        return n
    }
}
