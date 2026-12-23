package xb.app

import okio.sink

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import okio.Path
import okio.Path.Companion.toOkioPath
import xb.container.AppLog
import xb.container.KeyStore
import xb.container.UserKeys
import xb.container.XbPaths
import xb.link.TcpTransport
import xb.link.Transport
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.Properties

// 桌面版（JVM）的平台實作。共用的畫面與狀態在 commonMain，這裡另外保留 java.io.File 的介面給 Main、SelfCheck 和測試。

internal actual fun nowMs(): Long = System.currentTimeMillis()

internal actual fun systemLocale(): Triple<String, String, String> = Locale.getDefault().let { Triple(it.language, it.script, it.country) }

internal actual fun runtimeDescription(): String =
    "Java ${System.getProperty("java.version")}　${System.getProperty("os.name")} ${System.getProperty("os.arch")}"

internal actual fun resourceText(path: String): String? =
    AppState::class.java.getResourceAsStream("/$path")?.use { it.readBytes().toString(Charsets.UTF_8) }

internal actual fun formatFixed(v: Double, decimals: Int): String = String.format(Locale.ROOT, "%.${decimals}f", v)

internal actual fun formatSignificant(v: Double, digits: Int): String =
    java.math.BigDecimal(v).round(java.math.MathContext(digits)).stripTrailingZeros().toPlainString()

internal actual fun backupStamp(): String = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS"))

internal actual fun writeNewFileSynced(dir: Path, prefix: String, suffix: String, bytes: ByteArray): Path {
    val f = File.createTempFile(prefix, suffix, dir.toFile())
    FileOutputStream(f).use { it.write(bytes); it.fd.sync() }
    return f.toOkioPath()
}

internal actual suspend fun connectEcu(host: String, port: Int): Transport = TcpTransport.connect(host, port)

internal actual val ioDispatcher: CoroutineDispatcher get() = Dispatchers.IO

internal actual fun <T> locked(lock: Any, block: () -> T): T = synchronized(lock, block)

internal actual fun digitsFontFamily(): FontFamily = FontFamily(
    Font(resource = "font/oxanium_medium.ttf", weight = FontWeight.Medium),
    Font(resource = "font/oxanium_semibold.ttf", weight = FontWeight.SemiBold),
    Font(resource = "font/oxanium_bold.ttf", weight = FontWeight.Bold),
    Font(resource = "font/oxanium_extrabold.ttf", weight = FontWeight.ExtraBold),
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal actual fun HintArea(tooltip: @Composable () -> Unit, content: @Composable () -> Unit) = TooltipArea(tooltip = tooltip, content = content)

internal actual fun createPhoneSync(state: AppState): PhoneFeed? = PhoneSync(state)

internal actual fun writeAppLog(source: String, line: String) = AppLog.write(source, line)

// ---- 設定：properties 檔 ----

/** 存成一個小的 properties 檔；每次改值就整份寫回（不跟符號連結、權限只給自己）。 */
class PropertiesSettingsStore(private val file: File) : SettingsStore {
    private val props = Properties()

    init {
        if (file.exists()) runCatching { file.inputStream().use(props::load) }
    }

    override fun get(key: String): String? = props.getProperty(key)

    override fun set(key: String, value: String?) {
        if (value == null) props.remove(key) else props.setProperty(key, value)
        runCatching {
            val path = file.toPath()
            // 不跟符號連結：設定檔指到別處時不覆寫
            if (java.nio.file.Files.isSymbolicLink(path)) return@runCatching
            path.toAbsolutePath().parent?.let { xb.container.SafeFiles.ensurePrivateDirectory(it) }
            xb.container.SafeFiles.atomicWrite(path, secret = true) { props.store(it, "XenoBrex") }
        }
    }
}

/** 使用者設定，存成 [file]（properties 檔）。 */
fun Settings(file: File): Settings = Settings(PropertiesSettingsStore(file), XbPaths.defaultDefinitionsDir().path)

fun Settings.Companion.configDir(): File = KeyStore.configDir()

fun Settings.Companion.defaultDefinitionsDir(): File = XbPaths.defaultDefinitionsDir()

fun Settings.Companion.default() = Settings(XbPaths.settingsFile())

// ---- 金鑰：設定資料夾裡的檔案 ----

class FileKeyVault(private val file: File) : KeyVault {
    override fun load(): UserKeys? = KeyStore.load(file)
    override fun save(keys: UserKeys) = KeyStore.save(keys, file)
    override fun clear() = KeyStore.clear(file)
}

/** 桌面版的狀態：資料放在設定資料夾（見 XbPaths）。 */
fun AppState(
    settings: Settings,
    definitionsDir: File = File(settings.definitionsDir),
    keyFile: File = KeyStore.defaultFile(),
    /** 從 XTune 安裝檔匯入的定義檔放在這裡。 */
    importDir: File = XbPaths.importedDefinitionsDir(),
): AppState = AppState(
    settings, definitionsDir.toOkioPath(), FileKeyVault(keyFile),
    AppDirs(
        importedDefinitions = importDir.toOkioPath(),
        backups = XbPaths.backupDir().toOkioPath(),
        config = Settings.configDir().path.let { { it } },
        documents = File(System.getProperty("user.home")).toOkioPath(),
    ),
)

// ---- java.io.File 的介面 ----

fun AppState.open(file: File): Boolean = open(file.absoluteFile.toOkioPath())
fun AppState.save(target: File): Boolean = save(target.absoluteFile.toOkioPath())
fun AppState.openOther(file: File): Boolean = openOther(file.absoluteFile.toOkioPath())
fun AppState.importXTune(file: File): String? = importXTune(file.absoluteFile.toOkioPath())
fun AppState.setDefinitionsDir(dir: File): Boolean = setDefinitionsDir(dir.absoluteFile.toOkioPath())
fun AppState.chooseEcuBackupDir(dir: File) = chooseEcuBackupDir(dir.absoluteFile.toOkioPath())
fun KeySample.Companion.read(file: File?): KeySample = read(file?.toOkioPath())
fun EcuController.restore(scope: CoroutineScope, file: File) = restore(scope, file.absoluteFile.toOkioPath())
fun Lang.Companion.ofLocale(l: Locale): Lang = ofLocale(l.language, l.script, l.country)

/** 桌面版的檔案選擇視窗：當場回傳選到的檔案（取消是 null）。測試時換成假的。 */
interface FilePicker {
    fun openTune(startDir: String?): File?
    fun saveTune(startDir: String?, suggestedName: String): File?
    fun chooseFolder(startDir: String?): File?
    /** 選一個 XTune 的安裝檔（.xapk／.apks／.apk）。 */
    fun openPackage(startDir: String?): File?
    /** 選一份騎乘紀錄（.loga、.xbl、.zip）。 */
    fun openRide(startDir: String?): File? = null
}

fun FilePicker.asPicker(): Picker = object : Picker {
    override fun openTune(startDir: String?, done: (Path) -> Unit) { this@asPicker.openTune(startDir)?.let { done(it.absoluteFile.toOkioPath()) } }
    override fun saveTune(startDir: String?, suggestedName: String, done: (Path) -> Unit) {
        this@asPicker.saveTune(startDir, suggestedName)?.let { done(it.absoluteFile.toOkioPath()) }
    }
    override fun chooseFolder(startDir: String?, done: (Path) -> Unit) { this@asPicker.chooseFolder(startDir)?.let { done(it.absoluteFile.toOkioPath()) } }
    override fun openRide(startDir: String?, done: (Path) -> Unit) { this@asPicker.openRide(startDir)?.let { done(it.absoluteFile.toOkioPath()) } }
    override fun openPackage(startDir: String?, done: (Path) -> Unit) { this@asPicker.openPackage(startDir)?.let { done(it.absoluteFile.toOkioPath()) } }
}

@Composable
fun App(state: AppState, picker: FilePicker, clipboard: ClipboardBridge = remember { MemoryClipboard() }, systemScale: Float = 1f) =
    App(state, remember(picker) { picker.asPicker() }, clipboard, systemScale)

internal actual val writeNeedsForeground: Boolean get() = false

internal actual val quickBurnAvailable: Boolean get() = true

internal actual suspend fun qbBackgroundBlocker(): String? = null

internal actual suspend fun qbKeepAliveStart(log: (String) -> Unit, lost: (String) -> Unit): String? = null

internal actual suspend fun qbKeepAliveStop() {}

internal actual fun qbKeepAliveActive(): Boolean = true

/** java.io.File 的比較：Windows 不分大小寫、Unix 分大小寫（同改版前的 `File.absoluteFile ==`）。 */
internal actual fun samePath(a: Path, b: Path): Boolean =
    java.io.File(a.toString()).absoluteFile == java.io.File(b.toString()).absoluteFile

internal actual fun openExclusive(p: Path): okio.Sink? = try {
    java.nio.file.Files.newOutputStream(p.toNioPath(), java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE).sink()
} catch (e: java.nio.file.FileAlreadyExistsException) { null }
