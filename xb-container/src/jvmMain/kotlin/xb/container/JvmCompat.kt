package xb.container

import okio.Path.Companion.toOkioPath
import xb.tune.Labels
import xb.tune.Platform
import xb.tune.Tune
import java.io.File
import java.io.InputStream

// 桌面版、xbrex 與 ReX Android 用 java.io.File 的介面。核心在 commonMain（okio Path），這裡只轉型別。

// ---- 調校檔 ----

/** 跟 [OpenedTune] 的主建構子一樣，只是用 [File]。 */
fun OpenedTune(tune: Tune, file: File, encrypted: Boolean, platform: Platform, labels: Labels, project: XbxProject? = null): OpenedTune =
    OpenedTune(tune, file.toOkioPath(), encrypted, platform, labels, project)

val OpenedTune.file: File get() = path.toFile()

fun TuneIo.open(file: File, pack: DefinitionPack, container: TuneContainer?): OpenedTune = open(file.toOkioPath(), pack, container)

fun TuneIo.save(opened: OpenedTune, target: File, encrypted: Boolean = opened.encrypted, time: String? = now(), container: TuneContainer?) =
    save(opened, target.toOkioPath(), encrypted, time, container)

fun TuneIo.saveProject(opened: OpenedTune, target: File, project: XbxProject? = opened.project, entries: List<Map<String, Any?>> = emptyList(),
                       encrypted: Boolean = opened.encrypted, time: String? = now(), container: TuneContainer?): XbxProject =
    saveProject(opened, target.toOkioPath(), project, entries, encrypted, time, container)

// ---- 定義檔資料夾 ----

fun DefinitionPack(dir: File, container: () -> TuneContainer?): DefinitionPack = DefinitionPack(dir.toOkioPath(), container)

fun DefinitionPack(dir: File, container: TuneContainer?): DefinitionPack = DefinitionPack(dir.toOkioPath(), container)

val DefinitionPack.dir: File get() = root.toFile()

// ---- XTune 安裝檔 ----

fun XTunePackage.read(source: File): XTunePackage.Result = read(source.toOkioPath())

fun XTunePackage.installDefinitions(r: XTunePackage.Result, dir: File, storedKeys: () -> TuneContainer? = { null }, beforeSwap: () -> Unit = {}): Int = installDefinitions(r, dir.toOkioPath(), storedKeys = storedKeys, beforeSwap = beforeSwap)
fun XTunePackage.recoverInterrupted(dir: File, keys: () -> TuneContainer?): Boolean = recoverInterrupted(dir.toOkioPath(), keys = keys)

internal fun XTunePackage.validateArchive(source: File, limits: ArchiveLimits = ArchiveSafety.PACKAGE) = validateArchive(source.toOkioPath(), limits)

// ---- 專案與騎乘紀錄 ----

fun XbxProject.Companion.read(file: File): XbxProject = read(file.toOkioPath())

fun XbxProject.save(target: File) = save(target.absoluteFile.toOkioPath())

internal fun XbxProject.save(target: File, limits: ArchiveLimits) = save(target.absoluteFile.toOkioPath(), limits)

fun XblRide.Companion.open(file: File): XblRide = open(file.toOkioPath())

val XblRide.file: File get() = path.toFile()

// ---- 官方原廠檔 ----

fun OfficialStock.cacheDir(): File = cachePath().toFile()

val OfficialStock.Baseline.file: File get() = path.toFile()

internal fun OfficialStock.cacheFile(dir: File, name: String): File = cacheFile(dir.absoluteFile.toOkioPath(normalize = true), name).toFile()

internal fun OfficialStock.readDownload(input: InputStream, maxBytes: Long = OfficialStock.MAX_DOWNLOAD): ByteArray {
    val data = try { SafeFiles.boundedRead(input, maxBytes) }
        catch (e: SafeFiles.SizeLimitException) { throw OfficialStock.NoBaselineException("Official download exceeds its size limit") }
    return checkDownload(data)
}

internal fun OfficialStock.validateStock(file: File, source: OfficialStock.Source, entry: OfficialStock.Entry, tableId: String,
                                         pack: DefinitionPack, container: TuneContainer): OpenedTune =
    validateStock(file.toOkioPath(), source, entry, tableId, pack, container)

// ---- 壓縮檔額度（串流版，給 InputStream 來源用） ----

/** 讀完 [input]，以實際讀到的位元組扣額度；超過就丟 [java.io.IOException]。 */
internal fun ArchiveBudget.read(input: InputStream): ByteArray {
    val bytes = SafeFiles.boundedRead(input, allowance())
    spend(bytes.size.toLong())
    return bytes
}
