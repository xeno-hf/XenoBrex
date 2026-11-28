package xb.app

import androidx.compose.runtime.Composable
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import platform.Foundation.NSThread
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer
import okio.use
import platform.Foundation.NSBundle
import platform.Foundation.NSDate
import platform.Foundation.NSDateFormatter
import platform.Foundation.NSLocale
import platform.Foundation.NSRecursiveLock
import platform.Foundation.preferredLanguages
import platform.Foundation.timeIntervalSince1970
import platform.UIKit.UIDevice
import platform.posix.O_CREAT
import platform.posix.O_EXCL
import platform.posix.O_WRONLY
import platform.posix.EEXIST
import platform.posix.errno
import platform.posix.EINTR
import platform.posix.fsync
import platform.posix.link
import platform.posix.unlink
import platform.posix.open
import platform.posix.write
import xb.link.Transport
import kotlin.random.Random

// iPad 版的平台實作。檔案都在 App 自己的沙盒裡（見 IosEntry 的 IosDirs）。

internal actual fun nowMs(): Long = (NSDate().timeIntervalSince1970 * 1000).toLong()

/**
 * 系統替這個 App 選的語言：iOS 依使用者的偏好語言順序，從 Info.plist 宣告的 CFBundleLocalizations 裡挑第一個有支援的
 * （偏好依序是法文、日文時選日文）。例如 "zh-Hant" → ("zh", "Hant", "")。
 */
internal actual fun systemLocale(): Triple<String, String, String> {
    val tag = (NSBundle.mainBundle.preferredLocalizations.firstOrNull() ?: NSLocale.preferredLanguages.firstOrNull()) as? String
        ?: return Triple("en", "", "")
    val parts = tag.split('-', '_')
    val script = parts.drop(1).firstOrNull { it.length == 4 && it.all(Char::isLetter) } ?: ""
    val country = parts.drop(1).firstOrNull { it.length == 2 && it.all(Char::isLetter) }?.uppercase() ?: ""
    return Triple(parts[0].lowercase(), script, country)
}

internal actual fun runtimeDescription(): String =
    UIDevice.currentDevice.let { "${it.systemName} ${it.systemVersion}　${it.model}" }

/** App bundle 裡的資源（xb-ios/build.sh 把 i18n、字型、版本檔放進去）。 */
internal actual fun resourceText(path: String): String? {
    val root = NSBundle.mainBundle.resourcePath ?: return null
    val p = "$root/$path".toPath()
    return runCatching { if (p.exists()) p.readBytes().decodeToString() else null }.getOrNull()
}

internal actual fun formatFixed(v: Double, decimals: Int): String = formatFixedPortable(v, decimals)

internal actual fun formatSignificant(v: Double, digits: Int): String = formatSignificantPortable(v, digits)

internal actual fun backupStamp(): String = NSDateFormatter().apply {
    locale = NSLocale("en_US_POSIX")
    dateFormat = "yyyyMMdd_HHmmss_SSS"
}.stringFromDate(NSDate())

/**
 * 跟 Java 的 File.createTempFile 一樣用亂數取名，不覆寫既有檔案。先寫到同資料夾的隱藏暫存檔、fsync、讀回比對，
 * 全部通過才用 link 掛上正式檔名（撞名就換一個名字）；任何一步失敗都刪掉暫存檔，不會留下看起來完整的半成品。
 */
@OptIn(ExperimentalForeignApi::class)
internal actual fun writeNewFileSynced(dir: Path, prefix: String, suffix: String, bytes: ByteArray): Path {
    fun rnd() = Random.nextLong().toULong().toString()
    var tmp: Path? = null
    for (i in 0 until 100) {
        val p = dir / (".tmp-" + rnd() + suffix)
        val fd = open(p.toString(), O_WRONLY or O_CREAT or O_EXCL, 0x180) // 0600
        if (fd < 0) {
            if (errno == EEXIST) continue
            throw IllegalStateException("cannot create a file in ${dir.name} (errno $errno)")
        }
        tmp = p
        try {
            var off = 0
            bytes.usePinned { pin ->
                while (off < bytes.size) {
                    val n = write(fd, pin.addressOf(off), (bytes.size - off).convert()).toInt()
                    if (n < 0 && errno == EINTR) continue
                    check(n > 0) { "write failed (errno $errno)" }
                    off += n
                }
            }
            check(fsync(fd) == 0) { "fsync failed (errno $errno)" }
        } catch (e: Throwable) {
            platform.posix.close(fd); unlink(p.toString()); throw e
        }
        if (platform.posix.close(fd) != 0) { unlink(p.toString()); throw IllegalStateException("close failed (errno $errno)") }
        break
    }
    val t = tmp ?: throw IllegalStateException("cannot create a unique file in $dir")
    try {
        check(t.readBytes().contentEquals(bytes)) { "backup verification failed" }
        repeat(100) {
            val p = dir / (prefix + rnd() + suffix)
            if (link(t.toString(), p.toString()) == 0) return p
            if (errno != EEXIST) throw IllegalStateException("cannot create ${p.name} (errno $errno)")
        }
        throw IllegalStateException("cannot create a unique file in $dir")
    } finally { unlink(t.toString()) }
}

internal actual suspend fun connectEcu(host: String, port: Int): Transport = PosixTcpTransport.connect(host, port)

internal actual val ioDispatcher: CoroutineDispatcher get() = Dispatchers.IO

/** 每個被鎖的物件各一把可重入的鎖（同 JVM 的 synchronized(lock)）；物件不在了，鎖跟著回收。 */
@OptIn(kotlin.experimental.ExperimentalNativeApi::class)
private val locks = HashMap<kotlin.native.ref.WeakReference<Any>, NSRecursiveLock>()
private val locksLock = NSRecursiveLock()

private fun lockFor(lock: Any): NSRecursiveLock {
    locksLock.lock()
    try {
        @OptIn(kotlin.experimental.ExperimentalNativeApi::class)
        run {
            locks.keys.removeAll { it.get() == null }
            locks.entries.firstOrNull { it.key.get() === lock }?.let { return it.value }
            return NSRecursiveLock().also { locks[kotlin.native.ref.WeakReference(lock)] = it }
        }
    } finally { locksLock.unlock() }
}

internal actual fun <T> locked(lock: Any, block: () -> T): T {
    val l = lockFor(lock)
    l.lock()
    try { return block() } finally { l.unlock() }
}

internal actual fun digitsFontFamily(): FontFamily {
    fun font(name: String, weight: FontWeight): androidx.compose.ui.text.font.Font? {
        val root = NSBundle.mainBundle.resourcePath ?: return null
        val p = "$root/font/$name.ttf".toPath()
        val data = runCatching { p.readBytes() }.getOrNull() ?: return null
        return Font("xb-$name", data, weight)
    }
    val fonts = listOfNotNull(
        font("oxanium_medium", FontWeight.Medium),
        font("oxanium_semibold", FontWeight.SemiBold),
        font("oxanium_bold", FontWeight.Bold),
        font("oxanium_extrabold", FontWeight.ExtraBold),
    )
    return if (fonts.isEmpty()) FontFamily.Default else FontFamily(fonts)
}

/** 觸控沒有「滑鼠停著」：不顯示提示，直接畫內容。 */
@Composable
internal actual fun HintArea(tooltip: @Composable () -> Unit, content: @Composable () -> Unit) = content()

/** iPad 不當手機同步的伺服器（直接連 ECU）。 */
@Composable
internal actual fun PhoneSyncSettings(state: AppState, picker: Picker) {}

internal actual fun createPhoneSync(state: AppState): PhoneFeed? = null

/** 紀錄檔：Library/Logs/xenobrex.log，超過 2 MB 就換新（舊的留一份 .1）。 */
internal actual fun writeAppLog(source: String, line: String) {
    runCatching {
        val dir = IosDirs.logs
        fs.createDirectories(dir)
        val f = dir / "xenobrex.log"
        if ((fs.metadataOrNull(f)?.size ?: 0) > 2L * 1024 * 1024) fs.atomicMove(f, dir / "xenobrex.log.1")
        fs.appendingSink(f).buffer().use { it.writeUtf8("${backupStamp()} [$source] $line\n") }
    }
}

internal actual val writeNeedsForeground: Boolean get() = true

/**
 * QB 一次要好幾分鐘，iPad 進背景幾十秒就會被系統暫停，燒到一半 ECU 會停在 bootloader。
 * 所以燒錄期間用定位在背景保活（[IosKeepAlive]，同 ReX）；沒有定位權限就不讓燒。
 */
internal actual val quickBurnAvailable: Boolean get() = true

/** 定位權限：在主執行緒、App 在前景時問；離開前景、逾時或取消都當沒拿到（[IosKeepAlive.requestPermission]）。 */
internal actual suspend fun qbBackgroundBlocker(): String? = withContext(Dispatchers.Main) {
    if (IosKeepAlive.requestPermission()) null else tr("ios.qbNeedsLocation")
}

internal actual suspend fun qbKeepAliveStart(log: (String) -> Unit, lost: (String) -> Unit): String? = withContext(Dispatchers.Main) {
    IosKeepAlive.start(log, lost)
}

internal actual suspend fun qbKeepAliveStop() = withContext(Dispatchers.Main + NonCancellable) { IosKeepAlive.stop() }

internal actual fun qbKeepAliveActive(): Boolean = IosKeepAlive.active

/** iPad 的 APFS 分大小寫：直接比絕對路徑。 */
internal actual fun samePath(a: Path, b: Path): Boolean = absolutePath(a) == absolutePath(b)

/** O_CREAT|O_EXCL：已存在時原子地失敗（EEXIST）。 */
@OptIn(ExperimentalForeignApi::class)
internal actual fun openExclusive(p: Path): okio.Sink? {
    val fd = open(p.toString(), O_WRONLY or O_CREAT or O_EXCL, 0x1A4) // 0644
    if (fd < 0) {
        val e = errno
        if (e == EEXIST) return null
        throw okio.IOException("cannot create ${p.name} (errno $e)")
    }
    return FdSink(fd)
}

/** 寫進一個已開啟的 fd 的 okio Sink；close 時 fsync 並關閉。 */
@OptIn(ExperimentalForeignApi::class)
private class FdSink(private val fd: Int) : okio.Sink {
    private var closed = false
    override fun write(source: okio.Buffer, byteCount: Long) {
        val bytes = source.readByteArray(byteCount)
        var off = 0
        bytes.usePinned { pin ->
            while (off < bytes.size) {
                val n = write(fd, pin.addressOf(off), (bytes.size - off).convert()).toInt()
                if (n < 0 && errno == EINTR) continue
                if (n <= 0) throw okio.IOException("write failed (errno $errno)")
                off += n
            }
        }
    }
    override fun flush() {}
    override fun timeout(): okio.Timeout = okio.Timeout.NONE
    override fun close() {
        if (closed) return
        closed = true
        val synced = fsync(fd) == 0
        val ok = platform.posix.close(fd) == 0
        if (!synced || !ok) throw okio.IOException("close failed (errno $errno)")
    }
}
