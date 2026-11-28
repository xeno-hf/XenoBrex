package xb.container

import okio.FileSystem
import okio.Path
import okio.SYSTEM
import okio.Path.Companion.toPath
import xb.crypto.XbCrypto
import xb.tune.Xml
import xb.tune.XmlElement

/**
 * 官方原廠校正檔：aRacer 伺服器上的 QB 清單（STX「快速燒錄」用的那份）。
 * 轉換一定要先從這裡拿到目標平台、目標車種組合（Table_ID）的最新原廠檔當基準，拿不到就不轉。
 * 目標車種不限定跟原檔同一台：很多車種共用同一顆引擎，使用者可以選清單裡任何一個；跟原檔不同時要使用者確認。
 * 路徑照 STX（M6／SX／MX2／SX2 的 QBList／QBResource）。清單每次都重抓；原廠檔照清單的 md5 核對，
 * 對得上的才用，下載過而且 md5 相同就用快取。清單與原廠檔都是加密容器，要使用者的金鑰。
 */
object OfficialStock {
    private const val SERVER = "https://file.aracercustomer.com/"
    internal const val MAX_DOWNLOAD = 16L shl 20
    private val VALIDATION_DIR: Path = ".".toPath()

    enum class Source(val display: String, val mapType: String, val prefix: String, val folder: String, val list: String) {
        MX("Mini X", "AMX", "MX", "MX_QB/", "MX_QB_List.dat"),
        SX("Super X", "ASX", "SX", "SuperX_QB_202210/", "SX_QB_List.dat"),
        MX2("Mini XX", "AMX2", "MX2", "XX_Platform/MiniXX_QB/", "MX2_QB_List.dat"),
        SX2("Super XX", "ASX2", "SX2", "XX_Platform/SuperXX_QB/", "SX2_QB_List.dat");

        companion object {
            fun ofMapType(mapType: String): Source? = entries.firstOrNull { it.mapType == mapType.trim() }
        }
    }

    /** 清單裡的一個車種組合。 */
    class Entry(val vehicle: String, val style: String, val styleEn: String, val file: String, val md5: String, val firmware: String?,
                /** 韌體包（[firmware]）的 md5；清單沒給是 null。 */
                val firmwareMd5: String? = null) {
        val cCode: Int? get() = Regex("_v\\d+c(\\d+)").find(file)?.groupValues?.get(1)?.toIntOrNull()
        val vCode: Int? get() = Regex("_v(\\d+)c\\d+").find(file)?.groupValues?.get(1)?.toIntOrNull()
        /** 檔名裡的 Table_ID（`SX2_05_18_10_01_v2c72.asx2` → `05_18_10_01`）。 */
        val tableId: String? get() = Regex("^[A-Z0-9]+?_(\\d+_\\d+_\\d+_\\d+)_v").find(file)?.groupValues?.get(1)
    }

    class QbList(val source: Source, val version: String, val entries: List<Entry>) {
        /** 清單裡的車種組合，同一個原廠檔只列一次；[query] 比對車款、組合說明、Table_ID（不分大小寫）。 */
        fun vehicles(query: String? = null): List<Entry> = entries.distinctBy { it.file }.filter { e ->
            query.isNullOrBlank() || listOf(e.vehicle, e.style, e.styleEn, e.file).any { it.contains(query.trim(), ignoreCase = true) }
        }

        /** 同一個 Table_ID 的原廠檔；同名檔在不同車款下重複列的只算一份，C 版本不同就取最新的。 */
        fun find(tableId: String): Entry? =
            entries.filter { it.file.startsWith("${source.prefix}_${tableId.trim()}_v") }
                .distinctBy { it.file }
                .maxByOrNull { it.cCode ?: -1 }
    }

    /** [content]＝核對過 md5、[opened] 就是從它解析出來的那一份檔案內容（要再用原檔內容的，用它，不要回頭讀 [path]）。 */
    class Baseline(val list: QbList, val entry: Entry, val path: Path, val opened: OpenedTune, val fromCache: Boolean, val content: ByteArray)

    class NoBaselineException(message: String) : Exception(message)

    /** 官方原廠檔的快取資料夾。 */
    fun cachePath(): Path = ContainerDirs.config() / "official-stock"

    private fun get(url: String): ByteArray = checkDownload(ContainerPlatform.httpsGet(url, MAX_DOWNLOAD))

    /** 下載內容的檢查：伺服器回的是網頁（錯誤頁）就不收。 */
    internal fun checkDownload(data: ByteArray): ByteArray {
        val head = data.decodeToString(0, minOf(data.size, 64)).trimStart().lowercase()
        if (head.startsWith("<!doctype html") || head.startsWith("<html")) throw NoBaselineException("Official server returned a web page, not a file")
        return data
    }

    internal fun cacheFile(dir: Path, name: String): Path = try { dir / SafeNames.requireSafeBasename(name) }
        catch (e: IllegalArgumentException) { throw NoBaselineException("Unsafe stock filename") }

    private fun md5(b: ByteArray) = XbCrypto.hex(XbCrypto.md5(b), upper = true)

    fun fetchList(source: Source, container: TuneContainer): QbList {
        val raw = try { get(SERVER + source.folder + source.list) }
            catch (e: NoBaselineException) { throw e }
            catch (e: Exception) { throw NoBaselineException("Cannot reach the official server (${source.display} list): ${e.message}") }
        val xml = try { container.decrypt(raw) } catch (e: Exception) { throw NoBaselineException("Cannot decrypt the ${source.display} list; wrong keys?") }
        return parseList(source, xml)
    }

    internal fun parseList(source: Source, xml: ByteArray): QbList {
        if (xml.size > MAX_DOWNLOAD) throw NoBaselineException("Official list is too large")
        val text = xml.utf8Text()
        // 清單不需要 DTD：有宣告就整份不收（跟原本 DOM 的 disallow-doctype-decl 一樣），實體也不展開
        if (Regex("<!(DOCTYPE|ENTITY)", RegexOption.IGNORE_CASE).containsMatchIn(text)) throw NoBaselineException("Invalid official list XML")
        val doc = try { Xml.parse(text) } catch (e: Exception) { throw NoBaselineException("Invalid official list XML") }
        fun XmlElement.descendants(tag: String): List<XmlElement> = buildList {
            fun walk(e: XmlElement) { for (c in e.children) { if (c.name == tag) add(c); walk(c) } }
            walk(this@descendants)
        }
        fun XmlElement.text(tag: String) = descendants(tag).firstOrNull()?.innerText?.trim()
        val entries = ArrayList<Entry>()
        val models = (if (doc.name == "Model") listOf(doc) else emptyList()) + doc.descendants("Model")
        for (m in models) {
            for (t in m.descendants("type")) {
                val file = t.text("amx") ?: continue
                val md5 = t.text("amx_md5") ?: continue
                cacheFile(VALIDATION_DIR, file)
                if (!Regex("[A-Fa-f0-9]{32}").matches(md5)) throw NoBaselineException("Invalid stock checksum in official list")
                val sox = t.text("sox")?.takeIf { it.isNotEmpty() }
                val soxMd5 = t.text("sox_md5")?.takeIf { it.isNotEmpty() }
                if (sox != null) cacheFile(VALIDATION_DIR, sox)
                if (soxMd5 != null && !Regex("[A-Fa-f0-9]{32}").matches(soxMd5)) throw NoBaselineException("Invalid firmware checksum in official list")
                entries += Entry(m.attr("name") ?: "", t.text("style_zh") ?: "", t.text("style_en") ?: t.text("style_zh") ?: "", file, md5.uppercase(), sox, soxMd5?.uppercase())
            }
        }
        return QbList(source, doc.attr("ver") ?: "", entries)
    }

    /**
     * 目標平台 [mapType]、車種 [tableId] 的官方最新原廠檔，下載（或取快取）、核對 md5、開檔。
     * 拿不到就丟 [NoBaselineException]，原因寫在訊息裡。
     */
    fun baseline(mapType: String, tableId: String, pack: DefinitionPack, container: TuneContainer?): Baseline {
        val source = Source.ofMapType(mapType)
            ?: throw NoBaselineException("No official stock source for $mapType yet (only Mini X, Super X, Mini XX and Super XX)")
        container ?: throw KeysRequiredException()
        val list = fetchList(source, container)
        val entry = list.find(tableId)
            ?: throw NoBaselineException("The official ${source.display} list (ver ${list.version}) has no vehicle with Table_ID $tableId")
        return fetch(source, list, entry, tableId, pack, container)
    }

    /**
     * 同 [baseline]，但用已經取得的清單 [list] 裡的條目 [entry]，不再抓一次清單。
     * QB 用：韌體與原廠檔要出自同一份清單的同一條——各抓一次的話，官方在兩次之間更新清單，兩個檔可以各自通過 md5 卻分屬不同版本。
     */
    fun baseline(list: QbList, entry: Entry, tableId: String, pack: DefinitionPack, container: TuneContainer): Baseline {
        if (list.entries.none { it === entry }) throw NoBaselineException("The stock entry does not belong to this list")
        return fetch(list.source, list, entry, tableId, pack, container)
    }

    /** 下載（或取快取）清單裡的一個原廠檔，核對 md5、平台、版本與 Table_ID 後開檔。 */
    private fun fetch(source: Source, list: QbList, entry: Entry, tableId: String, pack: DefinitionPack, container: TuneContainer): Baseline {
        val c = entry.cCode
        val urls = listOfNotNull(
            SERVER + source.folder + "FileResource/" + entry.file,
            c?.let { SERVER + source.folder + "${source.mapType}_C$it/" + entry.file },
        )
        var content: ByteArray? = null
        val (cached, opened, fromCache) = cached(source, entry.file, urls) { file ->
            validateStock(file, source, entry, tableId, pack, container, onContent = { content = it })
        }
        return Baseline(list, entry, cached, opened, fromCache, content ?: throw NoBaselineException("Stock validation failed"))
    }

    /** 快取資料夾裡的 [name]：有效（[validate] 過得了）就用快取，否則依序下載 [urls]、驗證過才換進快取。 */
    private fun cached(source: Source, name: String, urls: List<String>, validate: (Path) -> OpenedTune): Triple<Path, OpenedTune, Boolean> {
        val fs = FileSystem.SYSTEM
        val root = cachePath()
        fs.createDirectories(root)
        if (fs.metadataOrNull(root)?.symlinkTarget != null) throw NoBaselineException("Stock cache is a symbolic link")
        val dir = root / SafeNames.requireSafeBasename(source.prefix)
        fs.createDirectories(dir)
        if (fs.metadataOrNull(dir)?.symlinkTarget != null) throw NoBaselineException("Stock cache is a symbolic link")
        val cached = cacheFile(dir, name)
        var opened: OpenedTune? = null
        // 不跟隨連結：快取裡只認一般檔案
        if (fs.metadataOrNull(cached)?.let { it.isRegularFile && it.symlinkTarget == null } == true) {
            opened = runCatching { validate(cached) }.getOrNull()
        }
        val fromCache = opened != null
        if (!fromCache) {
            var data: ByteArray? = null
            val errors = ArrayList<String>()
            for (u in urls) {
                data = try { get(u) } catch (e: Exception) { errors += e.message ?: "Download failed"; null }
                if (data != null) break
            }
            val downloaded = data ?: throw NoBaselineException("Cannot download the official stock tune $name: ${errors.joinToString("; ")}")
            ContainerPlatform.atomicWrite(cached, downloaded, validate = { tmp -> opened = validate(tmp) })
        }
        val checked = opened ?: throw NoBaselineException("Stock validation failed")
        return Triple(cached, OpenedTune(checked.tune, cached, checked.encrypted, checked.platform, checked.labels, checked.project), fromCache)
    }

    /**
     * 清單條目指定的韌體包（QB 用）：從官方下載（或取快取），一定要跟清單的 md5 對得上；清單沒給 md5 的不給。
     * 回傳的是加密的容器原文（解開與檢查格式由呼叫端做）。
     */
    fun firmware(source: Source, entry: Entry): Pair<String, ByteArray> {
        val name = entry.firmware ?: throw NoBaselineException("The official list gives no firmware for ${entry.file}")
        val want = entry.firmwareMd5 ?: throw NoBaselineException("The official list gives no checksum for firmware $name; not used")
        val fs = FileSystem.SYSTEM
        val root = cachePath()
        fs.createDirectories(root)
        if (fs.metadataOrNull(root)?.symlinkTarget != null) throw NoBaselineException("Stock cache is a symbolic link")
        val dir = root / SafeNames.requireSafeBasename(source.prefix)
        fs.createDirectories(dir)
        if (fs.metadataOrNull(dir)?.symlinkTarget != null) throw NoBaselineException("Stock cache is a symbolic link")
        val cached = cacheFile(dir, name)
        fun check(data: ByteArray) { if (md5(data) != want) throw NoBaselineException("Firmware $name does not match the md5 in the official list; not used") }
        if (fs.metadataOrNull(cached)?.let { it.isRegularFile && it.symlinkTarget == null } == true) {
            val data = runCatching { fs.readBounded(cached, MAX_FIRMWARE).also(::check) }.getOrNull()
            if (data != null) return name to data
        }
        val data = try { checkDownload(ContainerPlatform.httpsGet(SERVER + source.folder + "FileResource/" + name, MAX_FIRMWARE)) }
            catch (e: NoBaselineException) { throw e }
            catch (e: Exception) { throw NoBaselineException("Cannot download firmware $name: ${e.message}") }
        check(data)
        ContainerPlatform.atomicWrite(cached, data, validate = { tmp -> check(fs.readBounded(tmp, MAX_FIRMWARE)) })
        return name to data
    }

    /** 韌體包最大多少（官方約 1～3 MB 的 Base64 文字）。 */
    internal const val MAX_FIRMWARE = 8L shl 20

    /** ECU 目前這一版的官方原廠檔（還原原廠調校用）。[checksumVerified]＝有用官方清單的 md5 核對過。 */
    class Stock(val opened: OpenedTune, val path: Path, val name: String, val checksumVerified: Boolean, val fromCache: Boolean)

    /**
     * 跟 ECU 同平台、同 V、同 C、同 Table_ID 的官方原廠檔（還原原廠調校用）。
     * 先找官方清單裡完全一樣的條目（md5 核對）；清單裡沒有，就照 STX「從 ECU 建檔」的路徑依 C 碼下載
     * （`Get_AMS_DataBasePath_By_CodeC`＋`get_AMS_NameFormat`），這時沒有官方雜湊可核對，只檢查平台、版本與 Table_ID。
     * 對不上的版本不給（要整顆 QB 才能換）。
     */
    fun forEcu(mapType: String, vCode: Int, cCode: Int, tableId: String, pack: DefinitionPack, container: TuneContainer?): Stock {
        val source = Source.ofMapType(mapType)
            ?: throw NoBaselineException("No official stock source for $mapType yet (only Mini X, Super X, Mini XX and Super XX)")
        container ?: throw KeysRequiredException()
        val id = tableId.trim()
        val list = fetchList(source, container)
        val exact = list.entries.distinctBy { it.file }.firstOrNull { it.tableId == id && it.vCode == vCode && it.cCode == cCode }
        if (exact != null) {
            val b = fetch(source, list, exact, id, pack, container)
            return Stock(b.opened, b.path, exact.file, checksumVerified = true, fromCache = b.fromCache)
        }
        val name = stxName(source, id, vCode, cCode)
        val url = SERVER + source.folder + "${source.mapType}_C$cCode/" + name
        val (path, opened, fromCache) = cached(source, name, listOf(url)) { file -> validateHeader(file, source, vCode, cCode, id, pack, container) }
        return Stock(opened, path, name, checksumVerified = false, fromCache = fromCache)
    }

    /** STX 依 C 碼放的原廠檔檔名（`AppString.get_AMS_NameFormat`）：Mini X／Super X 多一個 `_last`。 */
    internal fun stxName(source: Source, tableId: String, vCode: Int, cCode: Int): String {
        val last = if (source == Source.MX || source == Source.SX) "_last" else ""
        return "${source.prefix}_${tableId}_v${vCode}c$cCode$last." + source.mapType.lowercase()
    }

    /** 沒有 md5 時的檢查：開得了，平台、V、C、Table_ID（檔頭與表 1001／1016）都對。 */
    internal fun validateHeader(file: Path, source: Source, vCode: Int, cCode: Int, tableId: String, pack: DefinitionPack, container: TuneContainer): OpenedTune {
        val opened = try { TuneIo.open(file, pack, container) }
            catch (e: Exception) { throw NoBaselineException("Cannot open the official stock tune ${file.name}: ${e.message}") }
        val f = opened.tune.file
        if (f.mapType.trim() != source.mapType || f.vCode != vCode || f.cCode != cCode || f.tableId.trim() != tableId)
            throw NoBaselineException("The official stock tune ${file.name} has an unexpected platform, version or Table_ID")
        val c1016 = opened.tune.rows(1016)?.firstOrNull()?.firstOrNull()
        if (c1016 != null && c1016.toInt() != cCode) throw NoBaselineException("The official stock tune ${file.name} says C$c1016 in table 1016")
        return opened
    }

    /**
     * 只讀一次檔：核對 md5 的那一份位元組，就是解析出 [OpenedTune] 的那一份（[onContent] 也拿到同一份）。
     * 之前是核對完再照路徑開一次檔——兩次讀取之間快取檔被另一個程序換掉（官方同名檔更新了內容）的話，用到的會是沒核對過的內容。
     */
    internal fun validateStock(file: Path, source: Source, entry: Entry, tableId: String, pack: DefinitionPack, container: TuneContainer,
                               fs: FileSystem = FileSystem.SYSTEM, onContent: (ByteArray) -> Unit = {}): OpenedTune {
        val data = fs.readBounded(file, MAX_DOWNLOAD)
        if (md5(data) != entry.md5) throw NoBaselineException("The official stock tune ${entry.file} does not match the md5 in the list; not used")
        val opened = try { TuneIo.openBytes(data, file, pack, container) }
            catch (e: Exception) { throw NoBaselineException("Cannot open the official stock tune ${entry.file}: ${e.message}") }
        val tune = opened.tune.file
        if (tune.mapType.trim() != source.mapType || tune.vCode != entry.vCode || tune.cCode != entry.cCode)
            throw NoBaselineException("The official stock tune ${entry.file} has an unexpected platform or version")
        if (entry.tableId != tableId.trim() || tune.tableId.trim() != tableId.trim())
            throw NoBaselineException("The official stock tune ${entry.file} has an unexpected Table_ID")
        onContent(data)
        return opened
    }
}
