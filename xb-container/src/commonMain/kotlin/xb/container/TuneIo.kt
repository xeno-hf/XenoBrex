package xb.container

import xb.tune.Labels
import xb.tune.Platform
import xb.tune.Tune
import xb.tune.TuneFile
import okio.FileSystem
import okio.Path
import okio.SYSTEM

class TuneOpenException(message: String) : Exception(message)

/** 開起來的一份調校檔，連同它是怎麼來的。 */
class OpenedTune(
    val tune: Tune,
    val path: Path,
    /** 原檔是不是加密的容器；存檔時預設照原樣。 */
    val encrypted: Boolean,
    val platform: Platform,
    val labels: Labels,
    /** 從 .xbx 開的就是那個專案（[path] 是 .xbx 本身）；一般調校檔是 null。 */
    val project: XbxProject? = null,
)

object TuneIo {
    /** STX 存檔時間的寫法。 */
    fun now(): String = ContainerPlatform.localTimestamp()

    /** 開檔。[container]：使用者的金鑰；檔案或定義檔有加密而沒有金鑰時丟 [KeysRequiredException]。 */
    fun open(file: Path, pack: DefinitionPack, container: TuneContainer?, fs: FileSystem = FileSystem.SYSTEM): OpenedTune {
        val fileBytes = try { fs.readBounded(file, ArchiveSafety.PROJECT.compressed) } catch (e: Exception) { throw TuneOpenException("Cannot read the file: ${e.message}") }
        return openBytes(fileBytes, file, pack, container)
    }

    /**
     * 同 [open]，但內容由呼叫端給（[fileBytes]＝[file] 的內容，已經讀好）：要先對內容做別的檢查（官方原廠檔核對 md5）再開的話，
     * 檢查的跟開的要是同一份位元組，不能各讀一次檔——兩次之間檔案可能被換掉。
     */
    fun openBytes(fileBytes: ByteArray, file: Path, pack: DefinitionPack, container: TuneContainer?): OpenedTune {
        val project = if (XbxProject.isXbx(fileBytes)) {
            try { XbxProject.read(fileBytes) } catch (e: XbxException) { throw TuneOpenException(e.message ?: "Not an .xbx project") }
        } else null
        val bytes = project?.tuneBytes ?: fileBytes
        val encrypted = TuneContainer.looksEncrypted(bytes)
        if (encrypted && container == null) throw KeysRequiredException()
        val text = try {
            (if (encrypted) container!!.decrypt(bytes) else bytes).utf8Text()
        } catch (e: Exception) {
            throw TuneOpenException("Cannot decrypt this file; it may not be a tune, or the keys are wrong (UMA M9 is not supported yet)")
        }
        val tuneFile = try { TuneFile.parse(text) } catch (e: Exception) { throw TuneOpenException("Not a tune file: ${e.message}") }
        val platform = Platform.ofMapType(tuneFile.mapType) ?: throw TuneOpenException("Unknown tune type: ${tuneFile.mapType}")
        val scales = pack.scales ?: throw TuneOpenException("No ScaleData in the definitions folder")
        val defs = pack.definitions(platform.definition)
            ?: throw TuneOpenException("No ControlFile_${platform.definition} in the definitions folder (needed for ${platform.display})")
        val attached = if (tuneFile.symgu != null) pack.attachedDefinitions() else null
        val labels = pack.labels(platform.labelSet) + (if (attached != null) pack.attachedLabels() else Labels.EMPTY)
        return OpenedTune(Tune(defs, scales, tuneFile, attached), file, encrypted, platform, labels, project)
    }

    /** 找不到這個平台的調校檔版型（舊版匯入的定義檔資料夾沒有；重新匯入 XTune 安裝檔即可）。 */
    class NoTemplateException(val platform: Platform) : Exception("No tune template for ${platform.display} in the definitions folder")

    /**
     * 沒有調校檔時，用 XTune 的版型與 ECU 讀到的身分、IO 設定產生一份新的（XTune 離線存檔的做法，見 [TuneFile.fromTemplate]）。
     * 表的值先照版型；呼叫端把 ECU 讀回的表填進去。[path] 是存檔時的預設位置（還沒寫檔）。
     * 有金鑰就照官方的寫法存成加密的容器。
     */
    fun fromTemplate(pack: DefinitionPack, container: TuneContainer?, mapType: String, vCode: Int, cCode: Int, aCode: Int,
                     tableId: String, ioConfig: ByteArray, path: Path, time: String = now()): OpenedTune {
        val platform = Platform.ofMapType(mapType) ?: throw TuneOpenException("Unknown tune type: $mapType")
        val template = pack.template(platform) ?: throw NoTemplateException(platform)
        val text = try { TuneFile.fromTemplate(template, mapType, vCode, cCode, aCode, tableId, ioConfig, time) }
            catch (e: Exception) { throw TuneOpenException("The tune template for ${platform.display} cannot be used: ${e.message}") }
        val tuneFile = TuneFile.parse(text)
        val scales = pack.scales ?: throw TuneOpenException("No ScaleData in the definitions folder")
        val defs = pack.definitions(platform.definition)
            ?: throw TuneOpenException("No ControlFile_${platform.definition} in the definitions folder (needed for ${platform.display})")
        val attached = if (tuneFile.symgu != null) pack.attachedDefinitions() else null
        val labels = pack.labels(platform.labelSet) + (if (attached != null) pack.attachedLabels() else Labels.EMPTY)
        return OpenedTune(Tune(defs, scales, tuneFile, attached), path, container != null, platform, labels)
    }

    /** 新調校檔的預設檔名（同 STX 從 ECU 建檔的寫法）：`ECU_<Table_ID>_v<V>c<C>.<副檔名>`。 */
    fun suggestedName(mapType: String, tableId: String, vCode: Int, cCode: Int): String =
        "ECU_${tableId.trim()}_v${vCode}c$cCode." + XbxProject.extension(mapType)

    /** 調校檔的副檔名：跟官方一樣，是 MAP_Type 小寫（Mini X＝amx、Super X＝asx、X2 Mini＝amx2…）。 */
    fun extension(tune: Tune): String = XbxProject.extension(tune.file.mapType)

    /**
     * 存成 .xbx：把 [opened] 目前的內容放進 [project]（沒有就新開一個），換成目標的型號副檔名，[entries] 記進修改紀錄。
     * 調校檔照官方的寫法存：[encrypted] 預設照原檔。
     * [project] 本身不動：改的是它的複本，存好才回傳複本（存檔失敗、另存撞名時，呼叫端手上的專案與修改紀錄照舊）。
     */
    fun saveProject(opened: OpenedTune, target: Path, project: XbxProject? = opened.project, entries: List<Map<String, Any?>> = emptyList(),
                    encrypted: Boolean = opened.encrypted, time: String? = now(), container: TuneContainer?, noReplace: Boolean = false): XbxProject {
        val bytes = content(opened.tune, encrypted, time, container)
        val p = project?.copy() ?: XbxProject("tune." + extension(opened.tune), bytes).also { it.log(mapOf("kind" to "new", "from" to opened.path.name)) }
        p.replaceTune(bytes, opened.tune.file.mapType)
        entries.forEach(p::log)
        p.save(target, noReplace)
        return p
    }

    /**
     * 存檔。先寫到暫存檔再換過去，寫到一半失敗不會毀掉原檔。
     * [encrypted]：要不要包成加密的容器；預設照原檔。[noReplace]：只建立新檔，已存在丟 [TargetExistsException]。
     */
    fun save(opened: OpenedTune, target: Path, encrypted: Boolean = opened.encrypted, time: String? = now(), container: TuneContainer?,
             noReplace: Boolean = false) {
        val bytes = content(opened.tune, encrypted, time, container)
        ContainerPlatform.atomicWrite(target, bytes, noReplace = noReplace)
    }

    fun content(tune: Tune, encrypted: Boolean, time: String?, container: TuneContainer?): ByteArray {
        val xml = tune.toXml(time).encodeToByteArray()
        return if (encrypted) (container ?: throw KeysRequiredException()).encrypt(xml) else xml
    }
}
