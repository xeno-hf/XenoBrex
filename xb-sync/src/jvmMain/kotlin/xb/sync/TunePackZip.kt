package xb.sync

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import xb.container.DefinitionPack
import xb.container.TuneContainer
import xb.container.TunePackFiles
import xb.tune.TunePack

/** 做調校包（[TunePack]）給 ReX：內容見 [TunePackFiles]，這裡打成 ZIP。 */
object TunePackZip {
    class NoPack(message: String) : Exception(message)

    fun build(pack: DefinitionPack, container: TuneContainer?, mapType: String, tableId: String, app: String): ByteArray =
        try { zip(TunePackFiles.build(pack, container, mapType, tableId, app)) }
        catch (e: TunePackFiles.NoPack) { throw NoPack(e.message ?: "No tune pack") }

    fun zip(files: Map<String, String>): ByteArray {
        val bo = ByteArrayOutputStream()
        ZipOutputStream(bo).use { z ->
            for ((name, text) in files) { z.putNextEntry(ZipEntry(name)); z.write(text.toByteArray(Charsets.UTF_8)); z.closeEntry() }
        }
        return bo.toByteArray()
    }

    /** 解開（測試與 CLI 用；ReX 用自己的 ZIP 讀法）。 */
    fun read(bytes: ByteArray): TunePack {
        val files = LinkedHashMap<String, String>()
        ZipInputStream(bytes.inputStream()).use { z ->
            while (true) { val e = z.nextEntry ?: break; if (!e.isDirectory) files[e.name] = z.readBytes().toString(Charsets.UTF_8) }
        }
        return TunePack.of(files)
    }
}
