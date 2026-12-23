package xb.container

import okio.FileSystem
import okio.Path
import okio.SYSTEM
import okio.buffer
import okio.use
import xb.crypto.XbCrypto

/**
 * `.xbl`：XB／ReX 共用的騎乘紀錄（ReX 打包，規格見 README「自家檔案格式」）。這裡只讀。
 * ```
 * mimetype application/vnd.xenobrex.ride+zip（第一個成員、不壓縮）
 * manifest.json 格式版本、寫入的程式、起訖時間、車子型號、分享模式、各成員的 SHA-256
 * meta.json ReX 錄製的 meta
 * frames.rxraw 原始封包（唯一的原始資料）
 * decoded.loga 解碼後的 loga（XTune 可以直接開）
 * events.jsonl 連線事件與標記
 * writes.jsonl App 寫進 ECU 的動作（從 frames.rxraw 整理）
 * ```
 * 開檔時把每個成員的實際內容串流算一次 SHA-256，不只看 manifest 有沒有列；
 * 之後 [bytes] 再核對一次，檔案在開檔後被換掉也擋得住。
 */
class XblRide private constructor(
    val path: Path,
    val manifest: Map<String, Any?>,
    val members: List<String>,
    private val hashes: Map<String, String>,
    private val manifestSha: String,
) {
    @Suppress("UNCHECKED_CAST")
    val vehicle: Map<String, Any?> get() = manifest["vehicle"] as? Map<String, Any?> ?: emptyMap()

    /** 讀一個成員的內容（核對 manifest 的 SHA-256；manifest 自己核對開檔時算的雜湊）。 */
    fun bytes(name: String): ByteArray {
        val out = okio.Buffer()
        stream(name) { b, at, n -> out.write(b, at, n) }
        return out.readByteArray()
    }

    /** 同 [bytes]，一段一段交給 [sink]（位元組、起點、長度）。雜湊最後才核對得出來：丟例外的話，已經交出去的不能用。 */
    fun stream(name: String, sink: (ByteArray, Int, Int) -> Unit) {
        val normalized = XbxArchive.safeName(name)
        if (normalized != name) throw XbxException("Bad member name: $name")
        if (name !in members) throw XbxException("$name is not in this ride log")
        val want = when (name) {
            "manifest.json" -> manifestSha
            "mimetype" -> XbxProject.sha256(MIME.encodeToByteArray())
            else -> hashes[name] ?: throw XbxException("$name is not listed in the manifest")
        }
        val fs = FileSystem.SYSTEM
        if ((fs.followedMetadata(path)?.size ?: 0L) > ArchiveSafety.RIDE.compressed) throw XbxException("The ride log is too large")
        try {
            fs.openReadOnly(path).use { h ->
                val z = ZipArchive.open(FileHandleRead(h), ArchiveSafety.RIDE.entries)
                val e = z.entries.firstOrNull { it.name == name } ?: throw XbxException("$name is not in this ride log")
                if (e.isDirectory) throw XbxException("$name is a directory")
                val budget = ArchiveBudget(ArchiveSafety.RIDE)
                XbxArchive.entry(budget, HashSet(), name)
                val got = XbCrypto.sha256Stream().use { md ->
                    budget.consume(z, e) { b, off, len -> md.update(b, off, off + len); sink(b, off, len) }
                    XbCrypto.hex(md.digest())
                }
                if (got != want) throw XbxException(if (name == "mimetype") "Not an .xbl ride log" else "$name does not match its checksum; the ride log is damaged")
            }
        } catch (e: XbxException) {
            throw e
        } catch (e: Exception) {
            throw XbxException("Cannot read $name: ${e.message}")
        }
    }

    /** writes.jsonl 每一行。 */
    fun writes(): List<Map<String, Any?>> = if ("writes.jsonl" !in members) emptyList() else
        bytes("writes.jsonl").decodeToString().lines().filter { it.isNotBlank() }.map { Json.obj(it) }

    companion object {
        const val MIME = "application/vnd.xenobrex.ride+zip"
        const val FORMAT = "xbl-1"

        fun isXbl(bytes: ByteArray): Boolean = XbxProject.mimetypeOf(bytes) == MIME

        /** [check]：核對內容時每一段叫一次，要取消就丟例外。 */
        fun open(path: Path, fs: FileSystem = FileSystem.SYSTEM, check: () -> Unit = {}): XblRide {
            val meta = fs.followedMetadata(path)
            if (meta?.isRegularFile != true) throw XbxException("Cannot read the file")
            val length = meta.size ?: throw XbxException("Cannot read the file")
            XbxArchive.checkCompressed(length, ArchiveSafety.RIDE)
            val head = try { fs.source(path).buffer().use { it.readByteArray(minOf(length, 256L)) } } catch (e: Exception) { throw XbxException("Cannot read the file: ${e.message}") }
            if (!isXbl(head)) throw XbxException("Not an .xbl ride log")
            try {
                fs.openReadOnly(path).use { h ->
                    val z = ZipArchive.open(FileHandleRead(h), ArchiveSafety.RIDE.entries)
                    val budget = ArchiveBudget(ArchiveSafety.RIDE)
                    val seen = HashSet<String>()
                    val entries = LinkedHashMap<String, ZipArchive.Entry>()
                    for (e in z.entries) {
                        val name = XbxArchive.entry(budget, seen, e.name)
                        if (e.isDirectory) {
                            if (budget.consume(z, e) != 0L) throw XbxException("Directory entry has content: ${e.name}")
                            continue
                        }
                        if (name != e.name) throw XbxException("Bad member name: ${e.name}")
                        if (entries.put(name, e) != null) throw XbxException("Duplicate member: ${e.name}")
                    }
                    val manifestEntry = entries["manifest.json"] ?: throw XbxException("No manifest.json")
                    val manifestBytes = XbxArchive.read(z, manifestEntry, budget, XbxArchive.MANIFEST_MAX)
                    val manifest = try { Json.obj(manifestBytes.decodeToString()) }
                        catch (e: Json.ParseException) { throw XbxException("manifest.json: ${e.message}") }
                    XbxArchive.requireFormat(manifest["format"] as? String, "xbl", "ride log")

                    val mimeEntry = entries["mimetype"] ?: throw XbxException("No mimetype")
                    val mime = XbxArchive.read(z, mimeEntry, budget, XbxArchive.MIMETYPE_MAX)
                    if (!mime.contentEquals(MIME.encodeToByteArray())) throw XbxException("Not an .xbl ride log")

                    val listed = XbxArchive.readFileList(manifest["files"], "manifest.json")
                    for (name in listed.keys) {
                        if (name !in entries) throw XbxException("$name is listed in the manifest but missing")
                    }
                    for (name in entries.keys) {
                        if (name == "mimetype" || name == "manifest.json") continue
                        if (name !in listed) throw XbxException("$name is not listed in the manifest; the ride log is damaged")
                    }
                    // XB 目前一定要有原始資料與可給 XTune 開的 loga。
                    for (name in listOf("frames.rxraw", "decoded.loga")) {
                        if (name !in entries) throw XbxException("The ride log is missing $name")
                    }

                    // 串流核對每個成員的實際內容；不把整份原始錄影讀進記憶體。
                    for ((name, want) in listed) {
                        val e = entries.getValue(name)
                        val got = XbCrypto.sha256Stream().use { md ->
                            budget.consume(z, e) { b, off, len -> check(); md.update(b, off, off + len) }
                            XbCrypto.hex(md.digest())
                        }
                        if (got != want) throw XbxException("$name does not match its checksum; the ride log is damaged")
                    }
                    return XblRide(path, manifest, entries.keys.toList(), listed, XbxProject.sha256(manifestBytes))
                }
            } catch (e: XbxException) {
                throw e
            } catch (e: Exception) {
                throw XbxException("The ride log is damaged: ${e.message}")
            }
        }
    }
}
