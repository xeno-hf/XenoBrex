package xb.app

import androidx.compose.runtime.Composable
import androidx.compose.ui.text.font.FontFamily
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.StateFlow
import okio.BufferedSink
import okio.FileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import okio.SYSTEM
import okio.buffer
import okio.use
import xb.container.UserKeys
import xb.link.Transport

// 桌面版（JVM）與 iPad 版的差異都在這裡：各平台在 jvmMain／iosMain 實作。

/** 現在時間（毫秒）。 */
internal expect fun nowMs(): Long

/** 系統語言：(language, script, country)，例如 ("zh", "Hant", "TW")；沒有的部分是空字串。 */
internal expect fun systemLocale(): Triple<String, String, String>

/** 「關於」視窗的執行環境那一行。 */
internal expect fun runtimeDescription(): String

/** 讀程式附帶的文字資源（例如 `i18n/en.properties`）；沒有就是 null。 */
internal expect fun resourceText(path: String): String?

/** 小數點後固定 [decimals] 位（四捨五入，跟 Java 的 `%.nf` 一樣）。 */
internal expect fun formatFixed(v: Double, decimals: Int): String

/** 有效位數 [digits] 位、去掉尾巴的 0（步進值顯示用）。 */
internal expect fun formatSignificant(v: Double, digits: Int): String

/** ECU 備份檔名的時間：yyyyMMdd_HHmmss_SSS（本地時間）。 */
internal expect fun backupStamp(): String

/** 在 [dir] 建一個新檔（名字不跟既有的撞），寫入 [bytes] 並同步到磁碟。 */
internal expect fun writeNewFileSynced(dir: Path, prefix: String, suffix: String, bytes: ByteArray): Path

/** 連 ECU 的 TCP。 */
internal expect suspend fun connectEcu(host: String, port: Int): Transport

/** 讀寫檔案與網路用的執行緒。 */
internal expect val ioDispatcher: CoroutineDispatcher

/** 互斥執行 [block]（[lock] 是同一個物件就互斥）。 */
internal expect fun <T> locked(lock: Any, block: () -> T): T

/** 數字字型（Oxanium）。 */
internal expect fun digitsFontFamily(): FontFamily

/** 滑鼠停著顯示說明（桌面）；觸控平台直接顯示內容。 */
@Composable
internal expect fun HintArea(tooltip: @Composable () -> Unit, content: @Composable () -> Unit)

/** 手機同步（ReX 連進來）的設定區塊；沒有這個功能的平台什麼都不畫。 */
@Composable
internal expect fun PhoneSyncSettings(state: AppState, picker: Picker)

/** 這個平台的手機同步；沒有就是 null。 */
internal expect fun createPhoneSync(state: AppState): PhoneFeed?

/** 手機同步過來的即時值，給準星用。 */
interface PhoneFeed {
    /** 有新資料就變；畫面靠它重畫。 */
    val changes: StateFlow<Any?>

    /** 這支手機送來的即時資料能不能拿來畫準星：手機用的定義檔要跟開著的調校檔同一個平台。 */
    fun liveFor(definition: String?): Map<Int, Double>?
}

/** 金鑰放在哪：桌面是設定資料夾裡的檔案，iPad 是鑰匙圈。 */
interface KeyVault {
    /** 沒存過回 null；暫時讀不到（例如 iPad 鎖著）丟例外，讓 App 顯示原因並可以重試，不當成沒有金鑰。 */
    fun load(): UserKeys?
    fun save(keys: UserKeys)
    fun clear()
}

/** 使用者設定的存放：桌面是 properties 檔，iPad 是 NSUserDefaults。 */
interface SettingsStore {
    fun get(key: String): String?
    /** null＝刪掉。 */
    fun set(key: String, value: String?)
}

/**
 * 選檔案與資料夾。選好才呼叫 [done]（取消就不呼叫）；桌面版當場回呼，iPad 版等文件選擇器關掉才回呼。
 * iPad 上的檔案都先複製進 App 自己的資料夾再開。
 */
interface Picker {
    /** 開一份調校檔來**取代目前的檔案**（平台可以在完成時再確認目前的檔案沒有被換掉或改過）。 */
    fun openTune(startDir: String?, done: (Path) -> Unit)
    /**
     * 選一份調校檔，但**不取代目前的檔案**（比較用的另一份、寫回 ECU 的備份）：連著 ECU 或目前有未存的修改時也照樣交出路徑，
     * 由呼叫端在交付與執行時自己核對條件。預設同 [openTune]。
     */
    fun pickTune(startDir: String?, done: (Path) -> Unit) = openTune(startDir, done)
    fun saveTune(startDir: String?, suggestedName: String, done: (Path) -> Unit)
    /**
     * [saveTune] 選到的位置只能建立新檔（除非就是目前的檔案）：iPad 沒有「要不要取代」的系統確認，
     * 存檔最後一步用不覆寫的原子操作。桌面可以取代既有檔案，但選檔視窗不一定問過（Linux 的備用選檔視窗不問），
     * 所以由 App 在存檔前自己確認（[AppState.replacesAnotherFile]）。
     */
    val saveAsCreatesNew: Boolean get() = false
    /** 選資料夾；[canChooseFolders] 是 false 的平台不會呼叫。 */
    fun chooseFolder(startDir: String?, done: (Path) -> Unit)
    /** 選一個 XTune 的安裝檔（.xapk／.apks／.apk）。 */
    fun openPackage(startDir: String?, done: (Path) -> Unit)
    /** [openPackage]、[openRide] 交出來的檔案用完了。平台給的是暫存複本的話，這時候才能刪。 */
    fun release(file: Path) {}
    /** 選一份騎乘紀錄（.loga、.xbl 或 XTune 分享的 ZIP）；只讀，不換掉目前的檔案。預設同 [pickTune]。 */
    fun openRide(startDir: String?, done: (Path) -> Unit) = pickTune(startDir, done)
    /** 能不能讓使用者自己指定資料夾（定義檔、備份）；iPad 一律用 App 自己的資料夾。 */
    val canChooseFolders: Boolean get() = true
}

/** 資料放哪：各平台的預設位置。 */
class AppDirs(
    /** 從 XTune 安裝檔匯入的定義檔。 */
    val importedDefinitions: Path,
    /** 連線時 ECU 原值的備份。 */
    val backups: Path,
    /** 「關於」視窗顯示的設定位置（畫面顯示時才取，跟著目前的語言）。 */
    val config: () -> String,
    /** 沒有上次的資料夾時，新檔案預設放這裡。 */
    val documents: Path,
)

// ---- okio Path 的小工具（取代 java.io.File 的寫法） ----

internal val fs: FileSystem get() = FileSystem.SYSTEM

internal fun Path.exists(): Boolean = fs.exists(this)
/** 是資料夾（跟 java.io.File.isDirectory 一樣，指向資料夾的符號連結也算）。 */
internal fun Path.isDirectory(): Boolean {
    val m = fs.metadataOrNull(this) ?: return false
    if (m.isDirectory) return true
    if (m.symlinkTarget == null) return false
    return runCatching { fs.metadataOrNull(fs.canonicalize(this))?.isDirectory == true }.getOrDefault(false)
}
internal fun Path.readBytes(): ByteArray = fs.read(this) { readByteArray() }
internal val Path.extension: String get() = name.substringAfterLast('.', "")
internal val Path.nameWithoutExtension: String get() = name.substringBeforeLast('.')

/**
 * 同一個路徑（不解析符號連結，別名路徑算不同）。桌面版用 java.io.File.absoluteFile 比較，
 * 跟平台的比較規則一致（Windows 不分大小寫）；iPad 的 APFS 分大小寫，用 okio 的路徑比較。
 */
internal expect fun samePath(a: Path, b: Path): Boolean

/** 轉成絕對路徑（相對路徑接在目前資料夾後面），不解析符號連結。 */
internal fun absolutePath(p: Path): Path =
    if (p.isAbsolute) p else (runCatching { fs.canonicalize(".".toPath()) }.getOrNull() ?: ".".toPath()) / p

/** [dir] 裡一個不跟既有檔案撞名的檔名：「名字 (2).amx」…。 */
internal fun uniqueIn(dir: Path, name: String): Path {
    val first = dir / name
    if (!first.exists()) return first
    val base = name.substringBeforeLast('.')
    val ext = name.substringAfterLast('.', "").let { if (it.isEmpty() || it == name) "" else ".$it" }
    var n = 2
    while (true) { val p = dir / "$base ($n)$ext"; if (!p.exists()) return p; n++ }
}

/**
 * 在 [dir] 建一個新檔案（不存在才建立；撞名就換下一個編號重試），交給 [write] 寫內容，回實際的路徑。
 * 寫入失敗就刪掉這個新檔案。不會覆寫任何既有的檔案。
 */
internal fun createNewIn(dir: Path, name: String, write: (BufferedSink) -> Unit): Path {
    repeat(1000) {
        val p = uniqueIn(dir, name)
        // 只有平台明確回報「已存在」才換下一個編號；其他錯誤照實丟出去
        val sink = openExclusive(p) ?: return@repeat
        try { sink.buffer().use(write) } catch (e: Throwable) { runCatching { fs.delete(p) }; throw e }
        return p
    }
    throw IOException("cannot create a new file in $dir")
}

/** 只在 [p] 不存在時原子地建立並開啟（O_CREAT|O_EXCL／CREATE_NEW）；已經存在回 null，其他錯誤丟例外。 */
internal expect fun openExclusive(p: Path): okio.Sink?

/** 兩個檔案內容一樣（串流比較，不整個讀進記憶體）。 */
internal fun sameContent(a: Path, b: Path): Boolean {
    val sa = fs.metadataOrNull(a)?.size ?: return false
    if (sa != fs.metadataOrNull(b)?.size) return false
    return runCatching {
        fs.source(a).buffer().use { x -> fs.source(b).buffer().use { y ->
            var left = sa
            while (left > 0) {
                val n = minOf(left, 8192L)
                if (x.readByteString(n) != y.readByteString(n)) return@runCatching false
                left -= n
            }
            true
        } }
    }.getOrDefault(false)
}

internal fun String.toPathOrNull(): Path? = runCatching { toPath() }.getOrNull()

/** 寫一行到紀錄檔（桌面：設定資料夾/logs；iPad：App 的 Library/Logs）。 */
internal expect fun writeAppLog(source: String, line: String)
internal const val ECU_PORT = 6666

/** 寫入 ECU 期間 App 必須留在前景（iPad：進背景幾十秒後就會被系統暫停）。確認寫入的對話框會多一段提醒。 */
internal expect val writeNeedsForeground: Boolean

/** 這個平台提供 QB 整顆燒錄（設定頁開關、工具列按鈕）。 */
internal expect val quickBurnAvailable: Boolean

/**
 * QB 燒錄要好幾分鐘，期間 App 不能被系統暫停。準備 QB 時呼叫：可以就回 null，不行就回給使用者看的原因。
 * iPad：要定位權限（燒錄期間用定位在背景保活，同 ReX），還沒問過會跳系統詢問。桌面：一律可以。
 */
internal expect suspend fun qbBackgroundBlocker(): String?

/**
 * 燒錄開始前呼叫：開起背景保活，**確認已經生效**才回 null（這時才能送第一幀）；開不起來、逾時或 App 不在前景就回原因，
 * 什麼都不能送。燒錄期間保活掉了（權限被收回、定位出錯）呼叫 [lost]（主執行緒，參數是原因）：燒錄不中斷，由呼叫端提醒使用者留在前景。
 * 桌面：一律 null。
 */
internal expect suspend fun qbKeepAliveStart(log: (String) -> Unit, lost: (String) -> Unit): String?

/** 燒錄結束（不論成敗）：停掉背景保活。沒開過也可以呼叫。 */
internal expect suspend fun qbKeepAliveStop()

/**
 * 保活還在（開起來之後沒有掉）。QB 送第一幀的那一刻（在收送的執行緒、拿著連線鎖）會讀它：實作只能讀執行緒安全的狀態。
 * 沒有保活需求的平台一律 true。
 */
internal expect fun qbKeepAliveActive(): Boolean
