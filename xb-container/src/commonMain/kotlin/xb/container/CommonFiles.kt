package xb.container

import okio.Buffer
import okio.FileSystem
import okio.IOException
import okio.Path
import okio.Source
import okio.buffer
import okio.use

/** 讀檔超過上限。 */
class ReadLimitException(maxBytes: Long) : IOException("File exceeds the $maxBytes byte limit")

/** 只建立新檔時，目標已經存在（[ContainerPlatform.atomicWrite] 的 noReplace）。 */
class TargetExistsException(val path: okio.Path) : IOException("${path.name} already exists")

/** 整個檔案讀進來，超過 [maxBytes] 就丟 [ReadLimitException]（以實際讀到的量為準，不看檔案系統回報的大小）。 */
internal fun FileSystem.readBounded(path: Path, maxBytes: Long): ByteArray = source(path).use { it.readBounded(maxBytes) }

internal fun Source.readBounded(maxBytes: Long): ByteArray {
    require(maxBytes in 0..Int.MAX_VALUE.toLong())
    val out = Buffer()
    val src = buffer()
    while (true) {
        val n = src.read(out, minOf(8192L, maxBytes - out.size + 1))
        if (n < 0) break
        if (out.size > maxBytes) throw ReadLimitException(maxBytes)
    }
    return out.readByteArray()
}

/** 檔名去掉最後一個副檔名（跟 java.io.File.nameWithoutExtension 一樣）。 */
internal val Path.baseName: String get() = name.substringBeforeLast(".")

/** 最後一個副檔名，沒有就是空字串。 */
internal val Path.extension: String get() = name.substringAfterLast('.', "")

/** 跟 java.io.File 的 isFile／isDirectory 一樣跟隨符號連結；讀不到回 null。 */
internal fun FileSystem.followedMetadata(path: Path): okio.FileMetadata? {
    val m = metadataOrNull(path) ?: return null
    if (m.symlinkTarget == null) return m
    return try { metadataOrNull(canonicalize(path)) } catch (e: IOException) { null }
}
