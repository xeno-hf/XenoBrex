package xb.container

import xb.tune.Definitions
import xb.tune.Labels
import xb.tune.Platform
import xb.tune.ScaleData
import xb.tune.TuneFile
import okio.FileSystem
import okio.IOException
import okio.Path
import okio.SYSTEM

/**
 * 定義檔資料夾：定義檔、刻度表、名稱與說明。
 * 檔名照 STX 放在「文件」資料夾裡的樣子：`ControlFile_S3`、`ScaleData`、`XECU_TabShortName`…
 * 副檔名 `.dat`（加密）或 `.xml`／`.txt`（已解開）都認；會往下找一層子資料夾。
 * XenoBrex 本身不帶這些檔案，由使用者指到自己的來源。
 * [container]：要讀加密的檔案時才會問它要金鑰；回 null 表示使用者還沒提供。
 */
class DefinitionPack(val root: Path, private val container: () -> TuneContainer?, private val fs: FileSystem = FileSystem.SYSTEM) {
    constructor(root: Path, container: TuneContainer?) : this(root, { container })

    companion object {
        /** 一個定義檔最大多少；匯入安裝檔時用同一個上限（收得下的一定讀得到）。目前最大的約 13 MB。 */
        const val MAX_FILE = 32L shl 20

        /** 檔案對應的定義檔名稱：不看副檔名，也不看 `__` 之前的前綴。 */
        internal fun nameOf(f: Path): String = f.baseName.substringAfterLast("__")
    }

    /** 名稱 → 檔案。點開頭的（系統檔、匯入紀錄）與 .bak 不算。 */
    private val files: Map<String, Path> by lazy {
        val out = HashMap<String, Path>()
        val all = (fs.listOrNull(root) ?: emptyList()).flatMap { f ->
            if (fs.followedMetadata(f)?.isDirectory == true) fs.listOrNull(f) ?: emptyList() else listOf(f)
        }
        // 同名時優先用已解開的，其次是加密的
        for (f in all.filter { fs.followedMetadata(it)?.isRegularFile == true && !it.name.startsWith(".") && it.extension.lowercase() != "bak" }.sortedBy { if (it.extension.lowercase() == "dat") 1 else 0 }) {
            out.getOrPut(nameOf(f)) { f }
        }
        out
    }

    private val defCache = HashMap<String, Definitions?>()
    private val labelCache = HashMap<String, Labels>()

    fun has(name: String): Boolean = name in files

    /** 讀得到幾個定義檔（同名的只算會用到的那一個）。 */
    val count: Int get() = files.size

    /** 讀一個檔案的文字內容；加密的會先解開。找不到回 null。 */
    fun text(name: String): String? {
        val f = files[name] ?: return null
        val bytes = fs.readBounded(f, MAX_FILE)
        val plain = if (!TuneContainer.looksEncrypted(bytes)) bytes else {
            val c = container() ?: throw KeysRequiredException()
            try { c.decrypt(bytes) } catch (e: Exception) { throw TuneOpenException("Cannot decrypt definitions ${f.name}; the keys may be wrong") }
        }
        return plain.utf8Text()
    }

    /** 需要的檔案齊不齊：至少一個平台的定義檔，加上刻度表。只看檔名，不解密。 */
    val complete: Boolean get() = platforms.isNotEmpty() && has("ScaleData")

    /** 資料夾裡一個加密的檔案（挑最小的），拿來試金鑰對不對。沒有加密的檔案回 null；讀不到或太大的檔案跳過。 */
    fun encryptedSample(): ByteArray? =
        files.values.sortedBy { fs.followedMetadata(it)?.size ?: Long.MAX_VALUE }.asSequence()
            .mapNotNull { f -> try { fs.readBounded(f, MAX_FILE) } catch (e: IOException) { null } }.firstOrNull { TuneContainer.looksEncrypted(it) }

    /**
     * 目前的金鑰打不打得開這個資料夾（拿一個加密的檔案試；沒有加密的檔案、或還沒有金鑰就當可以）。
     * [every]＝每個定義檔都要讀得到、打得開（名稱不是定義檔的不看）：上次匯入沒收完的時候用，比較慢。
     */
    fun fits(every: Boolean = false): Boolean {
        val c = container() ?: return true
        if (!every) return encryptedSample()?.let(c::opens) ?: true
        return files.values.filter { f -> runCatching { XTunePackage.isDefinitionName(nameOf(f)) }.getOrDefault(false) }.all { f ->
            val bytes = try { fs.readBounded(f, MAX_FILE) } catch (e: IOException) { return@all false }
            !TuneContainer.looksEncrypted(bytes) || c.opens(bytes)
        }
    }

    val scales: ScaleData? by lazy { text("ScaleData")?.let(ScaleData::parse) }

    fun definitions(name: String, idOffset: Int = 0): Definitions? =
        defCache.getOrPut("$name@$idOffset") { text("ControlFile_$name")?.let { Definitions.parse(it, idOffset) } }

    fun labels(set: String, idOffset: Int = 0): Labels =
        labelCache.getOrPut("$set@$idOffset") {
            Labels.parse(text("${set}_GroupDes"), text("${set}_TabShortName"), text("${set}_ParaAndVarDes"), idOffset)
        }

    /** 這個資料夾裡有哪些平台的定義檔。 */
    val platforms: List<Platform> get() = Platform.entries.filter { has("ControlFile_${it.definition}") }

    /** 這個平台的調校檔版型（XTune 安裝檔的 `Default_<型別>_Template`）原文；沒有就是 null。 */
    fun template(platform: Platform): String? = platform.template?.let { text(it) }

    fun attachedDefinitions(): Definitions? = definitions(Platform.ATTACHED_DEFINITION, TuneFile.SYMGU_ID_OFFSET)
    fun attachedLabels(): Labels = labels(Platform.ATTACHED_LABEL_SET, TuneFile.SYMGU_ID_OFFSET)
}
