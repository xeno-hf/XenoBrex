package xb.container

import okio.FileSystem
import okio.SYSTEM
import xb.tune.Definitions
import xb.tune.Platform
import xb.tune.TuneFile
import xb.tune.TunePack

/**
 * 調校包（[TunePack]）的內容：用使用者自己的定義檔與金鑰，把這個車種的官方原廠檔當結構範本。
 * 一定要拿得到官方原廠檔（跟 XB 的轉換一樣，沒基準就不做），不拿隨便一份檔案頂替。
 * XB 同步給 ReX（xb-sync 的 TunePackZip 打成 ZIP）、ReX 自己匯入 XTune 安裝檔之後在手機上做，都用這一份。
 */
object TunePackFiles {
    class NoPack(message: String) : Exception(message)

    /** 檔名 → 內容（含 [TunePack.MANIFEST]）。 */
    fun build(pack: DefinitionPack, container: TuneContainer?, mapType: String, tableId: String, app: String): Map<String, String> {
        if (tableId.isBlank()) throw NoPack("Phone did not say the ECU's Table ID; connect to the ECU first")
        val base = try { OfficialStock.baseline(mapType.uppercase(), tableId.trim(), pack, container) }
            catch (e: OfficialStock.NoBaselineException) { throw NoPack(e.message ?: "No official stock tune") }
        val platform = base.opened.platform
        val tf = base.opened.tune.file
        // 用核對過 md5 的那一份內容（[OfficialStock.Baseline.content]），不回頭再讀一次快取檔
        val raw = base.content
        // 解密後的原廠範本會原封不動放進調校包，只送給已配對的手機或留在使用者自己的手機上（內容與桌機開檔一致，TunePackTest 驗證）。
        val template = (if (TuneContainer.looksEncrypted(raw)) container!!.decrypt(raw) else raw).utf8Text()
        val files = definitionFiles(pack, platform, tf.symgu != null)
        files[TunePack.TEMPLATE] = template
        val manifest = linkedMapOf(
            "format" to TunePack.FORMAT, "app" to app,
            "platform" to platform.definition, "map_type" to tf.mapType, "v" to tf.vCode.toString(), "c" to tf.cCode.toString(),
            "table_id" to tf.tableId.trim(), "vehicle" to base.entry.vehicle, "style" to base.entry.styleEn,
            "stock_file" to base.entry.file, "stock_md5" to base.entry.md5, "list_version" to base.list.version,
            // 定義檔序號：手機開包時跟 control.xml 本身的序號比對，對不上就不用
            "serial" to Definitions.parse(files.getValue(TunePack.CONTROL)).serial,
        )
        return withManifest(manifest, files)
    }

    /**
     * 沒有官方原廠檔可用（沒網路、清單上沒有這台）時：用 XTune 的版型與 ECU 讀到的身分、IO 設定做範本（XTune 離線存檔的做法，
     * 見 [TuneFile.fromTemplate]）。範本的表值是版型的，連上後全部以 ECU 讀回為準；清單沒有 `stock_file`，不能拿來還原原廠。
     */
    fun fromTemplate(pack: DefinitionPack, mapType: String, vCode: Int, cCode: Int, aCode: Int, tableId: String,
                     ioConfig: ByteArray, app: String, time: String = TuneIo.now()): Map<String, String> {
        if (tableId.isBlank()) throw NoPack("Phone did not say the ECU's Table ID; connect to the ECU first")
        val platform = Platform.ofMapType(mapType) ?: throw NoPack("Unknown tune type: $mapType")
        val raw = pack.template(platform) ?: throw TuneIo.NoTemplateException(platform)
        val template = try { TuneFile.fromTemplate(raw, mapType, vCode, cCode, aCode, tableId, ioConfig, time) }
            catch (e: Exception) { throw NoPack("The tune template for ${platform.display} cannot be used: ${e.message}") }
        val tf = TuneFile.parse(template)
        val files = definitionFiles(pack, platform, tf.symgu != null)
        files[TunePack.TEMPLATE] = template
        val manifest = linkedMapOf(
            "format" to TunePack.FORMAT, "app" to app, "source" to "template",
            "platform" to platform.definition, "map_type" to tf.mapType, "v" to tf.vCode.toString(), "c" to tf.cCode.toString(),
            "table_id" to tf.tableId.trim(),
            "serial" to Definitions.parse(files.getValue(TunePack.CONTROL)).serial,
        )
        return withManifest(manifest, files)
    }

    private fun definitionFiles(pack: DefinitionPack, platform: Platform, attached: Boolean): LinkedHashMap<String, String> {
        fun need(name: String) = pack.text(name) ?: throw NoPack("No $name in the definitions")
        val files = linkedMapOf(
            TunePack.CONTROL to need("ControlFile_${platform.definition}"),
            TunePack.SCALES to need("ScaleData"),
        )
        pack.text("${platform.labelSet}_GroupDes")?.let { files[TunePack.GROUP] = it }
        pack.text("${platform.labelSet}_TabShortName")?.let { files[TunePack.SHORT] = it }
        pack.text("${platform.labelSet}_ParaAndVarDes")?.let { files[TunePack.DESC] = it }
        // 附掛 MGU 的定義檔（ControlFile_SYMGU）XTune 安裝檔裡沒有，只有 STX 的定義檔資料夾才有：沒有就不帶附掛的表
        //（範本裡的附掛區段照原樣留著，只是不能看、不能改）
        val attachedControl = if (attached) pack.text("ControlFile_${Platform.ATTACHED_DEFINITION}") else null
        if (attachedControl != null) {
            files[TunePack.ATTACHED + TunePack.CONTROL] = attachedControl
            val set = Platform.ATTACHED_LABEL_SET
            pack.text("${set}_GroupDes")?.let { files[TunePack.ATTACHED + TunePack.GROUP] = it }
            pack.text("${set}_TabShortName")?.let { files[TunePack.ATTACHED + TunePack.SHORT] = it }
            pack.text("${set}_ParaAndVarDes")?.let { files[TunePack.ATTACHED + TunePack.DESC] = it }
        }
        return files
    }

    private fun withManifest(manifest: LinkedHashMap<String, String>, files: Map<String, String>): Map<String, String> {
        files[TunePack.ATTACHED + TunePack.CONTROL]?.let { manifest["attached_serial"] = Definitions.parse(it, TuneFile.SYMGU_ID_OFFSET).serial }
        return linkedMapOf(TunePack.MANIFEST to TunePack.writeManifest(manifest)) + files
    }
}
