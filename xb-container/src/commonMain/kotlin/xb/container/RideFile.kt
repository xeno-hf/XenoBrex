package xb.container

import okio.FileSystem
import okio.Path
import okio.SYSTEM
import okio.buffer
import okio.use

/** 開騎乘紀錄裡的 loga：`.loga` 本身、ReX 打包的 `.xbl`、XTune 分享出來的 ZIP。只讀，一段一段交出內容，不整份放進記憶體。 */
object RideFile {
    /**
     * 把 loga 的內容依序交給 [sink]（位元組、起點、長度）。開不了丟 [XbxException]；中途才發現檔案壞了也是，那時已經交出去的不能用。
     * [check] 每讀一段叫一次，要取消就丟例外；[check] 與 [sink] 丟的例外原樣往外丟，不會變成「檔案壞了」。
     */
    fun readLoga(path: Path, check: () -> Unit = {}, sink: (ByteArray, Int, Int) -> Unit) {
        var own: Throwable? = null
        fun checked() = try { check() } catch (e: Throwable) { own = e; throw e }
        fun give(b: ByteArray, at: Int, n: Int) { checked(); try { sink(b, at, n) } catch (e: Throwable) { own = e; throw e } }
        try { read(path, ::checked, ::give) } catch (e: Throwable) { throw own ?: e }
    }

    private fun read(path: Path, check: () -> Unit, sink: (ByteArray, Int, Int) -> Unit) {
        val fs = FileSystem.SYSTEM
        val size = fs.metadataOrNull(path)?.size ?: throw XbxException("Cannot read the file")
        val head = try { fs.source(path).buffer().use { it.readByteArray(minOf(size, 256L)) } } catch (e: Exception) { throw XbxException("Cannot read the file: ${e.message}") }
        when {
            XblRide.isXbl(head) -> XblRide.open(path, check = check).stream("decoded.loga", sink)
            head.size > 3 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte() -> try {
                fs.openReadOnly(path).use { h ->
                    val z = ZipArchive.open(FileHandleRead(h), ArchiveSafety.RIDE.entries)
                    val e = z.entries.firstOrNull { !it.isDirectory && it.name.endsWith(".loga", ignoreCase = true) } ?: throw XbxException("There is no .loga in this ZIP file")
                    z.chunks(e, ArchiveSafety.RIDE.entry, sink)
                }
            } catch (e: okio.IOException) { throw XbxException("The ZIP file is damaged: ${e.message}") }
            else -> try { fs.source(path).buffer().use { src ->
                val buf = ByteArray(1 shl 16)
                while (true) { val n = src.read(buf, 0, buf.size); if (n <= 0) break; sink(buf, 0, n) }
            } } catch (e: okio.IOException) { throw XbxException("Cannot read the file: ${e.message}") }
        }
    }
}
