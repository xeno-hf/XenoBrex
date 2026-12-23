package xb.container

import okio.FileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import okio.ByteString.Companion.toByteString
import okio.SYSTEM
import okio.use
import xb.crypto.XbCrypto
import xb.tune.Platform
import kotlin.random.Random
import kotlin.time.TimeSource

class XTuneImportException(message: String) : Exception(message)

/**
 * 從使用者自己的 XTune 安裝檔（Android 版）取出需要的東西：金鑰與定義檔。
 * XenoBrex 不帶金鑰也不帶定義檔。使用者手上若有 XTune 的安裝檔（`.xapk`／`.apks`／`.apk`，
 * 或放著這些檔案的資料夾），可以讓程式從裡面讀：
 * - 定義檔：安裝檔裡的 `assets/ECUFile/ControlFile_*`、`ScaleData`。
 * - 金鑰：安裝檔裡的程式庫本來就帶著，這裡把它找出來，再拿同一份安裝檔裡的加密檔實際解一次，解得開才算。
 * 只讀檔案內容，不執行安裝檔裡的任何程式。認 ARM 的程式庫：64 位元（arm64-v8a）和 32 位元（armeabi-v7a）。
 * 下載站給的安裝檔可能只帶其中一種。
 */
object XTunePackage {
    class Result(
        val keys: UserKeys,
        /** 檔名 → 內容，照安裝檔裡的樣子（加密的仍然是加密的）。 */
        val definitions: Map<String, ByteArray>,
    )

    /** 認得的程式庫，照這個順序試。 */
    private val LIBS = listOf("lib/arm64-v8a/libnative-lib.so", "lib/armeabi-v7a/libnative-lib.so")
    private const val ASSETS = "assets/ECUFile/"

    // 安裝檔不可信，下面幾個上限讓刻意做壞的檔案很快就失敗，不會讓匯入跑很久或把記憶體吃光。
    // 真的安裝檔遠低於這些：程式庫約 0.3 MB，最大的定義檔約 13 MB，全部定義檔約 37 MB。
    private const val MAX_LIBRARY = 16L shl 20
    private const val MAX_DEFINITION = DefinitionPack.MAX_FILE
    private const val MAX_DEFINITIONS = 64L shl 20
    /** 有壓縮的巢狀 APK 要整個解進記憶體，另外限制（XTune 的主 APK 約 80 MB；一般是不壓縮的，直接從檔案讀）。 */
    private const val MAX_PACKED_APK = 128L shl 20
    /** 每個函式最多看幾個位址、幾個立即數。 */
    private const val MAX_REFERENCES = 16
    /** 一個程式庫最多試幾組（每一組都要算一次金鑰衍生）。 */
    private const val MAX_ATTEMPTS = 512
    /** 其中最多幾組拿整份檔案實際解一次（第一個區塊碰巧像 XML 的約 256 組才有一組）。 */
    private const val MAX_DECRYPTS = 8

    fun read(source: Path, fs: FileSystem = FileSystem.SYSTEM): Result =
        // 記憶體不夠是 Error 不是 Exception：轉成一般的匯入失敗，不讓整個 App 結束
        try { readNow(source, fs) } catch (e: Error) { throw XTuneImportException("This package needs more memory than this device can give the app") }

    private fun readNow(source: Path, fs: FileSystem): Result {
        val found = scan(source, fs, ArchiveSafety.PACKAGE)
        val libs = LIBS.mapNotNull { found.libs[it] }
        if (libs.isEmpty()) throw XTuneImportException(
            if (found.otherAbi) "The library in this package is not an ARM build, so the keys cannot be read. Use the phone (ARM) package, or enter the keys directly."
            else "No XTune library found. Choose the complete package (.xapk / .apks); the base .apk alone is not enough.",
        )
        val encrypted = found.assets.filterValues { TuneContainer.looksEncrypted(it) }
        if (encrypted.isEmpty()) throw XTuneImportException("No encrypted definitions found, so the keys cannot be verified.")
        val sample = encrypted.values.minBy { it.size }
        val keys = libs.firstNotNullOfOrNull { findKeys(it, sample) }
            ?: throw XTuneImportException("Cannot read the keys: this XTune version is not the expected one. Enter the keys directly.")
        val defs = found.assets.toMap()
        return Result(keys, defs)
    }

    /**
     * 把 [dir] 換成這一套定義檔，回幾個檔案。桌面版、`xbrex import` 與 ReX 共用。[dir] 是 App 自己管理的匯入資料夾，不是使用者另外指定的。
     * 整個資料夾一起換：先確認這份安裝檔自己就是齊的、每個加密的檔案都用 [Result.keys] 解得開，把整套寫到旁邊的暫存資料夾
     * （空間不夠在這裡就會失敗），叫 [beforeSwap]（呼叫端在這裡存金鑰；丟例外就什麼都不換），再把舊資料夾移開、新的移過來。
     * 失敗就把舊的移回來；[beforeSwap] 做完之後才失敗的話，呼叫端要自己把金鑰換回去。
     * [storedKeys]＝目前存著的金鑰，收拾上次沒做完的匯入時用（[recoverInterrupted]）；沒有就用這份安裝檔的。
     * 舊的那一套不留在讀得到的地方，不會跟新的混用。XTune 安裝檔本來就不帶的檔案（表名檔、附掛 MGU 與 UMA M9 的定義檔）帶過來。
     * 舊資料夾裡全是上次匯入寫的、內容沒被改過（照匯入時記下的雜湊）才刪；有任何別的東西（使用者放的、改過的檔案、子資料夾）就整個留成
     * 旁邊的「<名稱>.previous」。[privateFolder]＝使用者碰不到的資料夾（手機 App 的私有空間）：全是一般檔案就刪，不看雜湊。
     */
    fun installDefinitions(r: Result, dir: Path, fs: FileSystem = FileSystem.SYSTEM, storedKeys: () -> TuneContainer? = { null }, privateFolder: Boolean = false, beforeSwap: () -> Unit = {}): Int =
        // 記憶體不夠（檢查每個檔案都要整份解開）：同 [read]，轉成一般的匯入失敗
        try { installNow(r, absolute(dir, fs), fs, storedKeys, privateFolder, beforeSwap) }
        catch (e: Error) { throw XTuneImportException("This package needs more memory than this device can give the app") }

    private fun absolute(p: Path, fs: FileSystem): Path = if (p.isAbsolute) p else fs.canonicalize(".".toPath()) / p

    private fun installNow(r: Result, dir: Path, fs: FileSystem, storedKeys: () -> TuneContainer?, privateFolder: Boolean, beforeSwap: () -> Unit): Int {
        val parent = dir.parent ?: throw XTuneImportException("Cannot use $dir as the definitions folder")
        if (fs.metadataOrNull(dir)?.symlinkTarget != null) throw XTuneImportException("Definitions directory is a symbolic link")
        val names = HashSet<String>()
        for (name in r.definitions.keys) {
            if (!isDefinitionName(name)) throw XTuneImportException("Unexpected definition filename")
            if (!names.add(name.lowercase())) throw XTuneImportException("Duplicate definition member")
        }
        val bases = r.definitions.keys.map { it.toPath().baseName }
        if ("ScaleData" !in bases || Platform.entries.none { "ControlFile_${it.definition}" in bases })
            throw XTuneImportException("This package's definitions are incomplete (ControlFile_... and ScaleData are needed)")
        for ((name, bytes) in r.definitions) if (!readable(bytes, r.keys.container)) throw XTuneImportException("$name in this package is too large or cannot be decrypted; the package may be damaged")

        fs.createDirectories(parent)
        // 上次的還收不完就不接著換
        val earlier = finishEarlier(dir, fs, privateFolder) { storedKeys() ?: r.keys.container }
        if (earlier.failed) throw XTuneImportException("The previous import could not be finished: check that $dir and the folder around it can be written")
        val work = parent / "${workPrefix(dir)}${Random.nextLong().toULong().toString(16)}"
        var keepWork = false
        try {
            fs.createDirectories(work / STAGING)
            for ((name, bytes) in r.definitions) ContainerPlatform.atomicWrite(work / STAGING / SafeNames.requireSafeBasename(name), bytes)
            val carried = HashSet<String>()
            for (f in regularFiles(dir, fs)) if (carriedOver(f, names, bases)) {
                val bytes = try { fs.readBounded(f, DefinitionPack.MAX_FILE) } catch (e: IOException) { continue }
                if (readable(bytes, r.keys.container)) { ContainerPlatform.atomicWrite(work / STAGING / f.name, bytes); carried += f.name }
            }
            // 別的程式可能剛好收掉了這個暫存資料夾（同時開兩個）：少了檔案就不換
            if ((r.definitions.keys + carried).any { fs.metadataOrNull(work / STAGING / it) == null }) throw XTuneImportException("The import was disturbed by another XenoBrex; close it and import the package again")
            // 記下寫了哪些、內容是什麼：下次匯入才分得出使用者有沒有放過、改過東西。帶過來的另外標明，那些不是安裝檔裡的
            fs.write(work / STAGING / MANIFEST) { for (f in regularFiles(work / STAGING, fs)) writeUtf8("${if (f.name in carried) CARRIED else ""}${digest(f, fs)} ${f.name}\n") }
            // 改名成 new 才算備齊：收尾時只認備齊的
            move(work / STAGING, work / NEW, fs)
            beforeSwap()
            val had = fs.metadataOrNull(dir) != null
            if (had) move(dir, work / OLD, fs)
            try { move(work / NEW, dir, fs) } catch (e: Throwable) {
                if (had && runCatching { move(work / OLD, dir, fs) }.isFailure) {
                    // 舊的也移不回來：兩套都還在暫存資料夾裡，不能刪；下次開啟會收好（[recoverInterrupted]）
                    keepWork = true
                    throw XTuneImportException("The definitions could not be replaced (${e.message}); restart the app or import the package again")
                }
                throw e
            }
            putAway(work, dir, fs, privateFolder)
            // 之前分不出該用哪一套、先留著的：現在有完整的一套在用了，可以收
            for (w in earlier.undecided) putAway(w, dir, fs, privateFolder)
        } finally { if (!keepWork && fs.metadataOrNull(work / OLD) == null) runCatching { fs.deleteRecursively(work) } }
        return r.definitions.size
    }

    private const val STAGING = "staging"
    private const val NEW = "new"
    private const val OLD = "old"
    private const val MANIFEST = ".xtune-import"
    private const val CARRIED = "carried "

    private fun digest(f: Path, fs: FileSystem): String = fs.readBounded(f, DefinitionPack.MAX_FILE).toByteString().sha256().hex()

    /** [folder] 整個刪掉會不會少了使用者的東西：全都是匯入寫的、沒被改過才回 true；帶過來的還要 [now]（現在用的那一套）裡有一樣的。讀不到的當成改過。 */
    private fun untouched(folder: Path, now: Path, fs: FileSystem, privateFolder: Boolean): Boolean {
        if (fs.metadataOrNull(folder)?.isDirectory != true) return false
        val all = fs.list(folder)
        if (all.any { fs.metadataOrNull(it)?.isRegularFile != true }) return false
        if (privateFolder || all.isEmpty()) return true
        val written = runCatching { fs.readBounded(folder / MANIFEST, 1L shl 20).decodeToString() }.getOrNull()?.lines()?.toSet() ?: return false
        fun digestOrNull(f: Path) = try { digest(f, fs) } catch (e: IOException) { null }
        return all.all { f ->
            if (f.name == MANIFEST || f.name == ".DS_Store") return@all true
            val d = digestOrNull(f) ?: return@all false
            "$d ${f.name}" in written || "$CARRIED$d ${f.name}" in written && digestOrNull(now / f.name) == d
        }
    }
    private fun workPrefix(dir: Path) = ".${dir.name}-import-"

    private fun readable(bytes: ByteArray, keys: TuneContainer): Boolean =
        bytes.size <= DefinitionPack.MAX_FILE && (!TuneContainer.looksEncrypted(bytes) || keys.opens(bytes))

    private fun regularFiles(dir: Path, fs: FileSystem): List<Path> =
        fs.listOrNull(dir).orEmpty().filter { fs.metadataOrNull(it)?.isRegularFile == true && !it.name.startsWith(".") }

    /** 舊資料夾的 [f] 要不要帶過來：XTune 安裝檔不會帶的定義檔（表名檔、附掛 MGU 等），而且這次的安裝檔也沒有。 */
    private fun carriedOver(f: Path, incoming: Set<String>, bases: List<String>): Boolean {
        if (f.name.lowercase() in incoming || f.baseName in bases || !runCatching { isDefinitionName(f.name) }.getOrDefault(false)) return false
        val n = f.baseName
        return !n.startsWith("Default_") && n != "ScaleData" && (!n.startsWith("ControlFile_") || n == "ControlFile_${Platform.ATTACHED_DEFINITION}" || n == "ControlFile_${Platform.UMA_M9.definition}")
    }

    private fun previousName(dir: Path, fs: FileSystem): Path =
        generateSequence(1) { it + 1 }.map { dir.parent!! / "${dir.name}.previous${if (it == 1) "" else "$it"}" }.first { fs.metadataOrNull(it) == null }

    /** 改名搬移。Windows 上別的程式（防毒）剛好開著裡面的檔案時會暫時失敗：短時間內再試。 */
    private fun move(from: Path, to: Path, fs: FileSystem) {
        val start = TimeSource.Monotonic.markNow()
        while (true) try { fs.atomicMove(from, to); return } catch (e: IOException) {
            if (start.elapsedNow().inWholeMilliseconds > 1_500 || fs.metadataOrNull(from) == null) throw e
        }
    }

    /** [dir] 已經是能用的一套：收掉換下來的那一套（刪或留，見 [installDefinitions]）。收不掉就留在暫存資料夾，下次再收。 */
    private fun putAway(work: Path, dir: Path, fs: FileSystem, privateFolder: Boolean) {
        runCatching {
            val old = work / OLD
            if (fs.metadataOrNull(old) != null) {
                // 匯入紀錄最後才刪：刪到一半被結束的話，下次還認得剩下的是匯入寫的
                if (untouched(old, dir, fs, privateFolder)) { for (f in fs.list(old)) if (f.name != MANIFEST) fs.delete(f); fs.deleteRecursively(old) } else move(old, previousName(dir, fs), fs) }
            fs.deleteRecursively(work)
        }
    }

    /**
     * 上次匯入沒做完（程式被結束、或換不回來）留下的暫存資料夾。App 啟動時與每次匯入前叫。回 false＝該換的換不了，留到下一次。
     * [dir] 不是完整的一套就是不在，不會混到兩套；回 false 時裡面那一套可能跟金鑰對不上（[DefinitionPack.fits]）。
     * 要用哪一套看 [keys]（目前存著的金鑰）：金鑰在換資料夾之前就存了，所以金鑰打得開的那一套才是對的。
     * - [dir] 還在、金鑰打得開它：維持原樣，沒換上去的新的丟掉；
     * - [dir] 不在，或金鑰打不開它、打得開備齊的新的：換上新的；
     * - [dir] 不在、也沒有能用的新的、金鑰打得開舊的：把舊的移回來；
     * - 哪一套都不能用（金鑰不對或讀不到、檔案暫時讀不到、只剩一部分）：都不動、都不刪，回 false。下次再看；重新匯入成功之後才收掉。
     * 只看 [dir] 旁邊、名稱符合 [workPrefix] 的資料夾；新的那一套只認名稱合格的一般檔案，多了別的就不用。連結都不跟。
     */
    fun recoverInterrupted(dir: Path, fs: FileSystem = FileSystem.SYSTEM, privateFolder: Boolean = false, keys: () -> TuneContainer?): Boolean =
        finishEarlier(dir, fs, privateFolder, keys).let { !it.failed && it.undecided.isEmpty() }

    /** [recoverInterrupted] 的結果。[failed]＝有一個搬不動、讀不了；[undecided]＝分不出該用哪一套、原封不動留著的暫存資料夾。 */
    private class Earlier { var failed = false; val undecided = ArrayList<Path>() }

    private fun finishEarlier(dir: Path, fs: FileSystem, privateFolder: Boolean, keys: () -> TuneContainer?): Earlier {
        val result = Earlier()
        val at = runCatching { absolute(dir, fs) }.getOrNull() ?: return result
        val parent = at.parent ?: return result
        fun isFolder(p: Path) = fs.metadataOrNull(p)?.isDirectory == true // 連結的 isDirectory 是 false
        for (work in fs.listOrNull(parent).orEmpty().filter { it.name.startsWith(workPrefix(at)) && isFolder(it) }) try {
            val fresh = work / NEW; val old = work / OLD
            val offered = isFolder(fresh) && fs.list(fresh).let { l -> l.isNotEmpty() && l.all { fs.metadataOrNull(it)?.isRegularFile == true && (it.name == MANIFEST || runCatching { isDefinitionName(it.name) }.getOrDefault(false)) } }
            // 空的資料夾等於不在（別的地方可能先建了一個空的）
            val present = fs.metadataOrNull(at) != null && (!isFolder(at) || fs.list(at).isNotEmpty())
            val container = keys()
            // 金鑰讀不到（還沒存過、或暫時讀不到）就分不出該用哪一套：先不動，舊的還在暫存裡就先移回來用
            if (container == null) {
                if (offered || isFolder(old)) result.undecided += work
                if (!present && isFolder(old)) { if (fs.metadataOrNull(at) != null) fs.delete(at); move(old, at, fs) }
                continue
            }
            // 照實際讀取的規則看：要齊（有平台定義檔與刻度表），用到的每個都打得開。只剩一部分的不算，不能因為它就把旁邊完整的收掉
            fun opens(folder: Path): Boolean = DefinitionPack(folder, { container }, fs).let { it.complete && it.fits(every = true) }
            if (present && opens(at)) {
                // 維持原樣
            } else if (offered && opens(fresh)) {
                if (present) move(at, if (fs.metadataOrNull(old) == null) old else previousName(at, fs), fs) else if (fs.metadataOrNull(at) != null) fs.delete(at)
                move(fresh, at, fs)
            } else if (!present && isFolder(old) && opens(old)) {
                if (fs.metadataOrNull(at) != null) fs.delete(at)
                move(old, at, fs)
            } else if (offered || isFolder(old)) {
                // 沒有一套確定能用：這裡面可能是僅存的一份，留著
                result.undecided += work
                continue
            }
            putAway(work, at, fs, privateFolder) // 收不掉換下來的那一套不影響使用，下次再收
        } catch (e: Exception) { result.failed = true }
        return result
    }

    private class Found {
        /** 路徑 → 內容，只收 [LIBS] 裡的。 */
        val libs = HashMap<String, ByteArray>()
        var otherAbi = false
        val assets = LinkedHashMap<String, ByteArray>()
        var assetBytes = 0L
        val assetNames = HashSet<String>()
    }

    private fun isPackage(name: String) = name.substringAfterLast('.', "").lowercase() in setOf("apk", "xapk", "apks", "apkm", "zip")

    internal fun isDefinitionName(name: String): Boolean {
        SafeNames.requireSafeBasename(name)
        // 讀的時候只看 `__` 之後的部分（[DefinitionPack.nameOf]）：帶 `__` 的會冒充別的檔案，而且不會被之後的匯入換掉
        if ("__" in name) return false
        return Regex("(?:ControlFile_[A-Za-z0-9_]+|ScaleData|Default_[A-Za-z0-9]+_Template|[A-Za-z0-9_]+_(?:TabShortName|GroupDes|ParaAndVarDes))(?:\\.(?:dat|xml|txt))?", RegexOption.IGNORE_CASE).matches(name)
    }

    private fun take(name: String, bytes: ByteArray, found: Found) {
        when {
            name in LIBS -> if (found.libs.put(name, bytes) != null) throw XTuneImportException("Duplicate XTune library")
            name.startsWith("lib/") && name.endsWith("/libnative-lib.so") -> found.otherAbi = true
            name.startsWith(ASSETS) -> {
                val basename = name.substring(ASSETS.length)
                if (!isDefinitionName(basename)) return
                if (!found.assetNames.add(basename.lowercase())) throw XTuneImportException("Duplicate definition member")
                found.assetBytes += bytes.size
                if (found.assetBytes > MAX_DEFINITIONS) throw XTuneImportException("The definition files in this package are too large")
                found.assets[basename] = bytes
            }
        }
    }

    internal fun validateArchive(source: Path, limits: ArchiveLimits = ArchiveSafety.PACKAGE, fs: FileSystem = FileSystem.SYSTEM) {
        scan(source, fs, limits)
    }

    private fun scan(source: Path, fs: FileSystem, limits: ArchiveLimits): Found {
        val found = Found()
        val budget = ArchiveBudget(limits)
        var compressed = 0L
        try {
            val meta = fs.followedMetadata(source) ?: throw IOException("Cannot read $source")
            val files = if (meta.isDirectory) fs.list(source).filter { fs.followedMetadata(it)?.isRegularFile == true } else listOf(source)
            for (file in files) if (isPackage(file.name)) {
                val length = fs.followedMetadata(file)?.size ?: throw IOException("Unknown file size")
                if (length > limits.compressed - compressed) throw IOException("Package input size limit exceeded")
                compressed += length
                fs.openReadOnly(file).use { handle -> scanZip(ZipArchive.open(FileHandleRead(handle), limits.entries), found, budget, 0) }
            }
        } catch (e: XTuneImportException) { throw e }
        catch (e: Exception) { throw XTuneImportException("Cannot read this package: ${e.message}") }
        return found
    }

    /**
     * 一層 ZIP：外層與巢狀 APK 共用同一份總量限制，連未使用的成員也計數、也實際解一次（驗 CRC）。
     * 以中央目錄為準，兼容官方 XAPK 的 STORED data descriptor。
     */
    private fun scanZip(zip: ZipArchive, found: Found, budget: ArchiveBudget, depth: Int) {
        val names = HashSet<String>()
        for (entry in zip.entries) {
            budget.entry(entry.name)
            if (!names.add(entry.name)) throw XTuneImportException("Duplicate archive member")
            scanEntry(zip, entry, found, budget, depth)
        }
        if (names.isEmpty()) throw XTuneImportException("Not a ZIP package")
    }

    private fun scanEntry(zip: ZipArchive, entry: ZipArchive.Entry, found: Found, budget: ArchiveBudget, depth: Int) {
        val name = entry.name
        when {
            entry.isDirectory -> budget.consume(zip, entry)
            name.endsWith(".apk", ignoreCase = true) -> {
                if (depth >= budget.limits.depth) throw XTuneImportException("Nested APK depth limit exceeded")
                // 官方 XAPK 裡的 APK 是 STORED：直接讀外層檔案裡那一段，不整個載入記憶體
                val view = zip.storedView(entry, budget.allowance())
                val inner = if (view != null) { budget.spend(entry.size); view } else BytesRead(budget.read(zip, entry, MAX_PACKED_APK))
                scanZip(ZipArchive.open(inner, budget.limits.entries), found, budget, depth + 1)
            }
            name in LIBS -> take(name, budget.read(zip, entry, MAX_LIBRARY), found)
            name.startsWith(ASSETS) -> {
                if (isDefinitionName(name.substring(ASSETS.length))) take(name, budget.read(zip, entry, MAX_DEFINITION), found)
                else budget.consume(zip, entry)
            }
            else -> {
                if (name.startsWith("lib/") && name.endsWith("/libnative-lib.so")) found.otherAbi = true
                budget.consume(zip, entry)
            }
        }
    }

    // ---- 從程式庫找金鑰 ----

    /**
     * 兩個取金鑰的函式各自引用幾段常數資料、帶幾個立即數。把這些湊成候選，
     * 一組一組拿 [sample]（同一份安裝檔裡的加密檔）試，解得開的就是。
     */
    internal fun findKeys(lib: ByteArray, sample: ByteArray): UserKeys? {
        val elf = Elf.parse(lib) ?: return null
        val f1 = elf.symbolEndingWith("getMxKey1") ?: return null
        val f2 = elf.symbolEndingWith("getMxKey2") ?: return null
        val r1 = elf.references(f1)
        val r2 = elf.references(f2)

        val a1 = r1.addresses.take(MAX_REFERENCES); val a2 = r2.addresses.take(MAX_REFERENCES)
        val immediates = r2.immediates.take(MAX_REFERENCES)

        // 第一段：一個以 0 結尾的字串
        val firsts = a1.mapNotNull { elf.cString(it) }.filter { it.size in 4..128 }.distinctBy { it.toList() }
        // 第二段：一段固定長度的資料，可能再接一個立即數
        val all = ArrayList<ByteArray>()
        for (a in a2) {
            elf.cString(a)?.takeIf { it.size in 4..128 }?.let(all::add)
            for (len in immediates.filter { it in 4..128 }) elf.bytes(a, len)?.let(all::add)
            val head = elf.bytes(a, 16) ?: continue
            all.add(head)
            for (imm in immediates.filter { it in 1..255 }) all.add(head + imm.toByte())
        }
        val seconds = all.distinctBy { it.toList() }
        val prefix = firstBlock(sample) ?: return null
        var attempts = 0; var decrypts = 0
        for (a in firsts) for (b in seconds) {
            if (++attempts > MAX_ATTEMPTS) return null
            if (!plausible(a, b, prefix)) continue
            if (++decrypts > MAX_DECRYPTS) return null
            val keys = UserKeys(a, b)
            if (keys.container.opens(sample)) return keys
        }
        return null
    }

    /** 加密檔開頭的第一個區塊（16 位元組的密文）。 */
    internal fun firstBlock(sample: ByteArray): ByteArray? {
        var i = if (sample.hasBom()) 3 else 0
        val b64 = StringBuilder()
        while (i < sample.size && b64.length < 24) {
            val c = sample[i++].toInt().toChar()
            if (!c.isWhitespace()) b64.append(c)
        }
        return runCatching { base64.decode(b64.toString()).copyOf(16) }.getOrNull()
    }

    /** 快速篩：只解第一個區塊，看起來像 XML 的開頭才值得把整個檔案解開來確認。 */
    internal fun plausible(key1: ByteArray, key2: ByteArray, block: ByteArray): Boolean {
        val dk = TuneContainer.pbkdf2Sha1(key1, key2, 1000, 32)
        val plain = XbCrypto.aesCbcDecrypt(dk.copyOfRange(0, 16), dk.copyOfRange(16, 32), block, padding = false)
        val i = if (plain.hasBom()) 3 else 0
        return plain[i] == '<'.code.toByte()
    }
}

/** ARM 的 ELF（64 或 32 位元、小端序）：只讀找符號和依位址取資料需要的部分。 */
internal class Elf private constructor(private val data: ByteArray, private val wide: Boolean, private val loads: List<Load>, private val symbols: Map<String, Pair<Long, Long>>) {
    private class Load(val vaddr: Long, val offset: Long, val size: Long)
    class Symbol(val address: Long, val size: Long)

    fun symbolEndingWith(suffix: String): Symbol? =
        symbols.entries.firstOrNull { it.key.endsWith(suffix) }?.let { Symbol(it.value.first, it.value.second) }

    fun references(f: Symbol): References = if (wide) Arm64.references(this, f) else Thumb.references(this, f)

    private fun offsetOf(address: Long, length: Int): Int? {
        if (address < 0 || length < 0) return null
        val l = loads.firstOrNull { address >= it.vaddr && address - it.vaddr <= it.size - length } ?: return null
        val offset = l.offset + (address - l.vaddr)
        if (!inFile(offset, length.toLong())) return null
        return offset.toInt()
    }

    /** 位移與長度都先用 Long 檢查，加法不進位、窄化前一定在檔案內。 */
    private fun inFile(offset: Long, size: Long): Boolean =
        offset >= 0 && size >= 0 && offset <= data.size.toLong() && size <= data.size.toLong() - offset

    fun bytes(address: Long, length: Int): ByteArray? = offsetOf(address, length)?.let { data.copyOfRange(it, it + length) }

    /** [address] 開始、以 0 結尾、全是可見 ASCII 字元的字串；不是的話、或超過 [MAX_STRING] 個字回 null。 */
    fun cString(address: Long): ByteArray? {
        val start = offsetOf(address, 1) ?: return null
        var o = start
        while (o < data.size && data[o].toInt() != 0) {
            if (data[o] !in 0x20..0x7E || o - start >= MAX_STRING) return null
            o++
        }
        return if (o < data.size && o > start) data.copyOfRange(start, o) else null
    }

    /** 用到的欄位在各個表裡的位移；[word] 是位址類欄位的位元組數。 */
    private class Layout(
        val machine: Int, val word: Int, val header: Int,
        val phoff: Int, val shoff: Int, val phentsize: Int, val phnum: Int, val shentsize: Int, val shnum: Int,
        val phSize: Int, val phOffset: Int, val phVaddr: Int, val phFilesz: Int,
        val shSize: Int, val shOffset: Int, val shLength: Int, val shLink: Int, val shEntry: Int,
        val symSize: Int, val symValue: Int, val symLength: Int,
    )

    companion object {
        private const val MAX_STRING = 128
        // 真的程式庫：載入區段 3～4 個、符號約 400 個
        private const val MAX_LOADS = 64
        private const val MAX_SYMBOLS = 16_384L
        private const val MAX_SYMBOL_NAME = 256L

        private val ELF64 = Layout(183, 8, 64, 32, 40, 54, 56, 58, 60, 56, 8, 16, 32, 64, 24, 32, 40, 56, 24, 8, 16)
        private val ELF32 = Layout(40, 4, 52, 28, 32, 42, 44, 46, 48, 32, 4, 8, 16, 40, 16, 20, 24, 36, 16, 4, 8)

        fun parse(d: ByteArray): Elf? = runCatching {
            if (d.size < 52 || d[0] != 0x7F.toByte() || d[1] != 'E'.code.toByte() || d[2] != 'L'.code.toByte() || d[3] != 'F'.code.toByte()) return null
            val l = when (d[4].toInt()) { 2 -> ELF64; 1 -> ELF32; else -> return null }
            if (d.size < l.header || d[5].toInt() != 1) return null // 小端序
            fun u16(o: Int) = (d[o].toInt() and 0xFF) or ((d[o + 1].toInt() and 0xFF) shl 8)
            fun u32(o: Int) = (u16(o).toLong() or (u16(o + 2).toLong() shl 16))
            fun word(o: Int) = if (l.word == 8) u32(o) or (u32(o + 4) shl 32) else u32(o)
            fun inFile(o: Long, n: Long) = o >= 0 && n >= 0 && o <= d.size.toLong() && n <= d.size.toLong() - o
            // 表頭欄位都在檔案內才讀；讀不到就當格式不對，不先截成 Int。
            fun u32o(o: Long): Long? = if (inFile(o, 4)) u32(o.toInt()) else null
            fun wordo(o: Long): Long? = if (inFile(o, l.word.toLong())) word(o.toInt()) else null
            if (u16(18) != l.machine) return null
            val phoff = word(l.phoff); val shoff = word(l.shoff)
            val phentsize = u16(l.phentsize); val phnum = u16(l.phnum); val shentsize = u16(l.shentsize); val shnum = u16(l.shnum)
            // 一個項目至少要放得下用到的欄位；長度不合理就整個不認。
            if (phnum > 0 && (phentsize < l.phSize || phentsize > 4096)) return null
            if (shnum > 0 && (shentsize < l.shSize || shentsize > 4096)) return null
            // 整張表也要在檔案內，不能只靠逐項讀到才停。
            if (phnum > 0 && !inFile(phoff, phnum.toLong() * phentsize)) return null
            if (shnum > 0 && !inFile(shoff, shnum.toLong() * shentsize)) return null
            val loads = ArrayList<Load>()
            for (i in 0 until phnum) {
                val ph = phoff + i.toLong() * phentsize
                if (u32o(ph) != 1L) continue
                val offset = wordo(ph + l.phOffset) ?: return null
                val vaddr = wordo(ph + l.phVaddr) ?: return null
                val filesz = wordo(ph + l.phFilesz) ?: return null
                if (!inFile(offset, filesz) || vaddr > Long.MAX_VALUE - filesz) return null
                if (loads.size >= MAX_LOADS) return null
                loads += Load(vaddr, offset, filesz)
            }
            val symbols = HashMap<String, Pair<Long, Long>>()
            for (i in 0 until shnum) {
                val sh = shoff + i.toLong() * shentsize
                if (u32o(sh + 4) != 11L) continue // SHT_DYNSYM
                val symOff = wordo(sh + l.shOffset) ?: return null
                val symSize = wordo(sh + l.shLength) ?: return null
                val rawEntry = wordo(sh + l.shEntry) ?: return null
                val strIndex = u32o(sh + l.shLink) ?: return null
                val entSize = if (rawEntry > 0) rawEntry else l.symSize.toLong()
                if (entSize < l.symSize || entSize > 4096 || !inFile(symOff, symSize)) return null
                val strSh = shoff + strIndex * shentsize
                val strOff = wordo(strSh + l.shOffset) ?: return null
                val strSize = wordo(strSh + l.shLength) ?: return null
                if (!inFile(strOff, strSize) || strSize > Int.MAX_VALUE) return null
                val count = symSize / entSize
                if (count > MAX_SYMBOLS) return null
                for (s in 0 until count) {
                    val e = symOff + s * entSize
                    if (!inFile(e, l.symSize.toLong())) break
                    val nameAt = strOff + (u32o(e) ?: return null)
                    if (nameAt < strOff || nameAt - strOff >= strSize) continue
                    val limit = minOf(strOff + strSize, nameAt + MAX_SYMBOL_NAME)
                    var end = nameAt
                    while (end < limit && d[end.toInt()].toInt() != 0) end++
                    if (end >= limit) continue // 沒有結尾、或長得不合理的名稱不算
                    val name = d.decodeToString(nameAt.toInt(), end.toInt())
                    val value = wordo(e + l.symValue) ?: return null
                    val size = wordo(e + l.symLength) ?: return null
                    if (name.isNotEmpty() && value != 0L && size in 1..4096) symbols[name] = value to size
                }
                break // 動態符號表只有一張
            }
            Elf(d, l === ELF64, loads, symbols)
        }.getOrNull()
    }
}

/** 一個函式引用到的常數位址，以及它放進暫存器的立即數。 */
internal class References(val addresses: List<Long>, val immediates: List<Int>)

/** 64 位元 ARM 的指令：只認「取常數資料的位址」和「放一個小的立即數」這幾種。 */
internal object Arm64 {
    fun references(elf: Elf, f: Elf.Symbol): References {
        val code = elf.bytes(f.address, f.size.toInt()) ?: return References(emptyList(), emptyList())
        val reg = arrayOfNulls<Long>(32)
        val addresses = LinkedHashSet<Long>()
        val immediates = LinkedHashSet<Int>()
        fun sext(v: Long, bits: Int): Long = (v shl (64 - bits)) shr (64 - bits)
        for (i in 0 until code.size / 4) {
            val o = i * 4
            val insn = (code[o].toLong() and 0xFF) or ((code[o + 1].toLong() and 0xFF) shl 8) or ((code[o + 2].toLong() and 0xFF) shl 16) or ((code[o + 3].toLong() and 0xFF) shl 24)
            val pc = f.address + o
            val rd = (insn and 31).toInt()
            val rn = ((insn shr 5) and 31).toInt()
            when {
                (insn and 0x9F000000L) == 0x90000000L -> { // ADRP：取某一頁的位址
                    val imm = sext((((insn shr 5) and 0x7FFFF) shl 2) or ((insn shr 29) and 3), 21) shl 12
                    reg[rd] = (pc and 0xFFFL.inv()) + imm
                }
                (insn and 0x9F000000L) == 0x10000000L -> { // ADR：取附近的位址
                    val a = pc + sext((((insn shr 5) and 0x7FFFF) shl 2) or ((insn shr 29) and 3), 21)
                    reg[rd] = a; addresses.add(a)
                }
                (insn and 0xFF800000L) == 0x91000000L -> { // ADD 立即數：頁位址加上頁內的位移
                    val base = reg[rn]
                    val imm = ((insn shr 10) and 0xFFF) shl (if (((insn shr 22) and 1L) == 1L) 12 else 0)
                    reg[rd] = base?.plus(imm)
                    if (base != null) addresses.add(base + imm)
                }
                (insn and 0x3B000000L) == 0x39000000L -> { // 以暫存器加位移讀寫：位址直接寫在位移裡的情形
                    val base = reg[rn] ?: continue
                    val size = ((insn shr 30) and 3).toInt()
                    val vector = ((insn shr 26) and 1L) == 1L
                    val opc = ((insn shr 22) and 3).toInt()
                    val scale = if (vector && (opc and 2) != 0) 4 else size
                    val load = (opc and 1) != 0
                    if (load) addresses.add(base + (((insn shr 10) and 0xFFF) shl scale))
                    if (load && !vector) reg[rd] = null
                }
                (insn and 0x7F800000L) == 0x52800000L -> { // MOVZ：放一個立即數
                    if (((insn shr 21) and 3L) == 0L) immediates.add(((insn shr 5) and 0xFFFF).toInt())
                    reg[rd] = null
                }
            }
        }
        return References(addresses.toList(), immediates.toList())
    }
}

/**
 * 32 位元 ARM 的 Thumb 指令，同樣只認「取常數資料的位址」和「放一個小的立即數」。
 * 位址的取法：先從函式後面的常數區（或 MOVW／MOVT）拿到相對距離，再加上 PC。
 */
internal object Thumb {
    fun references(elf: Elf, f: Elf.Symbol): References {
        val none = References(emptyList(), emptyList())
        if (f.address and 1L == 0L) return none // 符號最低位是 1 才是 Thumb
        val start = f.address - 1
        val code = elf.bytes(start, f.size.toInt()) ?: return none
        val reg = arrayOfNulls<Long>(16)
        val addresses = LinkedHashSet<Long>()
        val immediates = LinkedHashSet<Int>()
        fun half(o: Int) = (code[o].toInt() and 0xFF) or ((code[o + 1].toInt() and 0xFF) shl 8)
        fun literal(address: Long): Long? = elf.bytes(address, 4)?.let { b ->
            (0..3).fold(0L) { v, i -> v or ((b[i].toLong() and 0xFF) shl (8 * i)) }
        }
        var o = 0
        while (o + 2 <= code.size) {
            val h = half(o)
            val pc = start + o + 4
            val aligned = pc and 3L.inv()
            if ((h shr 11) >= 0x1D) { // 四個位元組的指令
                if (o + 4 > code.size) break
                val h2 = half(o + 2)
                val rd = (h2 shr 8) and 15
                val imm16 = ((h and 15) shl 12) or (((h shr 10) and 1) shl 11) or (((h2 shr 12) and 7) shl 8) or (h2 and 0xFF)
                when {
                    (h and 0xFF7F) == 0xF85F -> { // LDR.W：從 PC 前後的常數區載入
                        val distance = (h2 and 0xFFF).toLong()
                        reg[h2 shr 12] = literal(if ((h and 0x80) != 0) aligned + distance else aligned - distance)
                    }
                    (h and 0xFBF0) == 0xF240 && (h2 and 0x8000) == 0 -> { immediates.add(imm16); reg[rd] = imm16.toLong() } // MOVW
                    (h and 0xFBF0) == 0xF2C0 && (h2 and 0x8000) == 0 -> // MOVT
                        reg[rd] = reg[rd]?.let { (it and 0xFFFF) or (imm16.toLong() shl 16) }
                    (h and 0xFFEF) == 0xF04F && (h2 and 0xF000) == 0 -> { immediates.add(h2 and 0xFF); reg[rd] = null } // MOV.W
                }
                o += 4
                continue
            }
            when (h shr 11) {
                0x09 -> reg[(h shr 8) and 7] = literal(aligned + (h and 0xFF) * 4) // LDR：從後面的常數區載入
                0x14 -> { val a = aligned + (h and 0xFF) * 4; addresses.add(a); reg[(h shr 8) and 7] = a } // ADR
                0x04 -> { immediates.add(h and 0xFF); reg[(h shr 8) and 7] = null } // MOVS
                0x08 -> if ((h and 0xFF78) == 0x4478) { // ADD Rd, PC
                    val rd = ((h shr 4) and 8) or (h and 7)
                    reg[rd] = reg[rd]?.let { (it + pc) and 0xFFFFFFFFL }
                    reg[rd]?.let(addresses::add)
                }
            }
            o += 2
        }
        return References(addresses.toList(), immediates.toList())
    }
}
