package xb.app

import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.window.ComposeUIViewController
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okio.Path
import okio.buffer
import okio.use
import okio.Path.Companion.toPath
import platform.CoreFoundation.CFDictionaryAddValue
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFMutableDictionaryRef
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFTypeRef
import platform.CoreFoundation.CFTypeRefVar
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSFileCoordinator
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSLibraryDirectory
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSString
import platform.Foundation.NSURL
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUserDefaults
import platform.Foundation.NSUserDomainMask
import platform.Foundation.create
import platform.Foundation.dataUsingEncoding
import platform.Security.SecItemAdd
import platform.Security.SecItemCopyMatching
import platform.Security.SecItemDelete
import platform.Security.SecItemUpdate
import platform.Security.errSecItemNotFound
import platform.Security.errSecSuccess
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrService
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecMatchLimit
import platform.Security.kSecMatchLimitOne
import platform.Security.kSecReturnData
import platform.Security.kSecValueData
import platform.UIKit.UIAlertAction
import platform.UIKit.UIAlertActionStyleCancel
import platform.UIKit.UIAlertActionStyleDefault
import platform.UIKit.UIAlertController
import platform.UIKit.UIAlertControllerStyleAlert
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationState
import platform.UIKit.UIApplicationWillEnterForegroundNotification
import platform.UIKit.UIBackgroundTaskIdentifier
import platform.UIKit.UIBackgroundTaskInvalid
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerViewController
import platform.UIKit.UIPasteboard
import platform.UIKit.UITextField
import platform.UIKit.UIViewController
import platform.UniformTypeIdentifiers.UTTypeData
import platform.darwin.NSObject
import xb.container.KeyText
import xb.container.UserKeys

// iPad 版的進入點與平台元件。整個畫面在 commonMain（跟桌面版同一份），這裡只接 iOS 的系統功能。

/** App 沙盒裡的資料夾。調校檔與 ECU 備份放「文件」：在「檔案」App 的「我的 iPad › XenoBrex」看得到。 */
internal object IosDirs {
    private fun dir(kind: ULong): Path =
        (NSSearchPathForDirectoriesInDomains(kind, NSUserDomainMask, true).first() as String).toPath()

    val documents: Path by lazy { dir(NSDocumentDirectory) }
    val backups: Path by lazy { documents / "ECU backups" }
    /** 從 XTune 安裝檔匯入的定義檔（使用者看不到）。 */
    val definitions: Path by lazy { dir(NSApplicationSupportDirectory) / "definitions" }
    val logs: Path by lazy { dir(NSLibraryDirectory) / "Logs" }
}

/**
 * 設定存 NSUserDefaults。資料夾類的設定不存：App 更新或重裝後沙盒路徑會變，存下來的絕對路徑會失效，
 * iPad 一律用 [IosDirs] 的位置。
 */
internal class IosSettingsStore : SettingsStore {
    private val d = NSUserDefaults.standardUserDefaults
    private val pathKeys = setOf("definitionsDir", "lastDir", "ecuBackupDir", "ridesDir")
    override fun get(key: String): String? = if (key in pathKeys) null else d.stringForKey("xb.$key")
    override fun set(key: String, value: String?) {
        if (key in pathKeys) return
        if (value == null) d.removeObjectForKey("xb.$key") else d.setObject(value, "xb.$key")
    }
}

/**
 * 金鑰存鑰匙圈（generic password，service＝XenoBrex），內容是金鑰檔的文字格式（[KeyText.toFile]）。
 * 換金鑰用更新（沒有才新增），失敗時鑰匙圈裡原本的金鑰還在；讀取失敗也不會動到它。
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
internal class KeychainKeyVault : KeyVault {
    /** 一次查詢用的 CF 字典；放進去的 Objective-C 物件由這裡持有，[release] 時一併釋放。 */
    private class Query {
        val dict: CFMutableDictionaryRef? =
            CFDictionaryCreateMutable(null, 0, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr)
        private val owned = ArrayList<CFTypeRef?>()
        fun put(key: COpaquePointer?, value: COpaquePointer?) = CFDictionaryAddValue(dict, key, value)
        fun putObject(key: COpaquePointer?, value: Any) { val r = CFBridgingRetain(value); owned += r; put(key, r) }
        fun release() { owned.forEach { CFRelease(it) }; CFRelease(dict) }
    }

    private inline fun <T> query(withItem: Boolean = true, fill: Query.() -> Unit = {}, block: (CFMutableDictionaryRef?) -> T): T {
        val q = Query()
        try {
            if (withItem) {
                q.put(kSecClass, kSecClassGenericPassword)
                q.putObject(kSecAttrService, "XenoBrex")
                q.putObject(kSecAttrAccount, "xtune-keys")
            }
            q.fill()
            return block(q.dict)
        } finally { q.release() }
    }

    override fun load(): UserKeys? = memScoped {
        val out = alloc<CFTypeRefVar>()
        val rc = query(fill = { put(kSecReturnData, kCFBooleanTrue); put(kSecMatchLimit, kSecMatchLimitOne) }) { SecItemCopyMatching(it, out.ptr) }
        // 找不到＝還沒存過；其他錯誤（例如裝置鎖著）不當成沒有：丟出狀態碼，App 顯示原因並可以重試，鑰匙圈裡的不動
        if (rc == errSecItemNotFound) return null
        check(rc == errSecSuccess) { "Keychain error $rc" }
        // 鑰匙圈裡有項目、但內容讀不出來：不當成沒有金鑰（那樣會叫使用者重貼並蓋掉它），回報錯誤
        val data = CFBridgingRelease(out.value) as? NSData ?: throw IllegalStateException("Keychain item has no data")
        val text = NSString.create(data, NSUTF8StringEncoding)?.toString() ?: throw IllegalStateException("Keychain item is not UTF-8 text")
        KeyText.parse(text) ?: throw IllegalStateException("Keychain item is not a key pair")
    }

    override fun save(keys: UserKeys) {
        val data = NSString.create(string = KeyText.toFile(keys)).dataUsingEncoding(NSUTF8StringEncoding)
            ?: throw IllegalStateException("cannot encode keys")
        val updated = query { q -> query(withItem = false, fill = { putObject(kSecValueData, data) }) { attrs -> SecItemUpdate(q, attrs) } }
        val rc = if (updated == errSecItemNotFound) query(fill = { putObject(kSecValueData, data) }) { SecItemAdd(it, null) } else updated
        check(rc == errSecSuccess) { "Keychain error $rc" }
    }

    override fun clear() {
        val rc = query { SecItemDelete(it) }
        check(rc == errSecSuccess || rc == errSecItemNotFound) { "Keychain error $rc" }
    }
}

internal class IosClipboard : ClipboardBridge {
    override fun get(): String? = UIPasteboard.generalPasteboard.string
    override fun set(text: String) { UIPasteboard.generalPasteboard.string = text }
}

internal fun topViewController(): UIViewController? {
    var vc = UIApplication.sharedApplication.keyWindow?.rootViewController
    while (vc?.presentedViewController != null) vc = vc.presentedViewController
    return vc
}

/** 檔名不能有路徑分隔（/、\\、:），也不能是空的或以「.」開頭；結果一定是 [dir] 底下直接的一個檔案。 */
private fun cleanName(dir: Path, s: String): String? {
    val name = s.trim().replace('/', '_').replace('\\', '_').replace(':', '_').takeIf { it.isNotEmpty() && !it.startsWith(".") } ?: return null
    return name.takeIf { (dir / it).parent == dir && (dir / it).name == it }
}

/**
 * 「檔案」App 的文件選擇器。調校檔一律在 App 的「文件」資料夾裡開：選到別處的檔案就先複製進來，
 * 存檔也存在這裡（桌面版是對話框選位置）。資料夾不能選（[canChooseFolders]＝false）。
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosPicker(private val current: () -> Path?) : Picker {
    override val canChooseFolders: Boolean get() = false
    override val saveAsCreatesNew: Boolean get() = true

    // 選擇器的 delegate 是弱參照：開著的時候要自己留著
    private var delegate: NSObject? = null
    /** 每次選檔加一：慢的讀取（例如雲端檔案）晚完成時，已經有更新的選擇就丟掉，不會蓋過後選的檔案。 */
    private var request = 0

    /**
     * 顯示文件選擇器。選到檔案後，[onUrl] 在 I/O 執行緒跑（協調讀取、複製大檔都不卡畫面），整段都在 security scope 內；
     * 它的結果交回主執行緒給 [done]。選擇器沒能顯示出來就清掉 delegate 並回報。
     */
    private fun <T> present(asCopy: Boolean, onUrl: (NSURL) -> T, stale: (T) -> Unit = {}, done: (T) -> Unit) {
        val mine = ++request
        val d = object : NSObject(), UIDocumentPickerDelegateProtocol {
            override fun documentPicker(controller: UIDocumentPickerViewController, didPickDocumentsAtURLs: List<*>) {
                if (delegate === this) delegate = null
                val url = didPickDocumentsAtURLs.firstOrNull() as? NSURL ?: return
                XbIos.inBackground(url, onUrl) { r -> if (mine == request) done(r) else stale(r) }
            }
            override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) { if (delegate === this) delegate = null }
        }
        val top = topViewController() ?: run { XbIos.state.error = tr("ios.err.noWindow"); return }
        delegate = d
        val picker = UIDocumentPickerViewController(forOpeningContentTypes = listOf(UTTypeData), asCopy = asCopy)
        picker.delegate = d
        top.presentViewController(picker, animated = true, completion = null)
        // 呈現沒有開始（例如上面已經有別的畫面正在呈現）：不會有回呼，delegate 不留著
        if (picker.presentingViewController == null) {
            if (delegate === d) delegate = null
            XbIos.state.error = tr("ios.err.noWindow")
        }
    }

    /**
     * 開調校檔。讀取在背景做，可能要一陣子：完成時已經有更新的選擇（[request]）就只留在「文件」不開；
     * 這段期間目前的檔案被改了、或連上了 ECU，也不換檔（選檔前的未存確認已經過時），只告訴使用者檔案在哪。
     */
    override fun openTune(startDir: String?, done: (Path) -> Unit) {
        val state = XbIos.state
        val before = state.session
        val beforeRevision = state.revision
        // 跟「用 XenoBrex 打開」共用一個序號：哪一個比較晚開始，就只有它能換檔
        val mine = state.beginOpenRequest()
        present(asCopy = false, { url -> XbIos.intoDocuments(url) },
            stale = { p -> state.message = tr("ios.copiedToDocuments", p.name) }) { p ->
            if (mine != state.openRequest || state.session !== before || (state.revision != beforeRevision && state.hasChanges) || state.ecu != null) state.message = tr("ios.copiedToDocuments", p.name)
            else done(p)
        }
    }

    /** 選比較用的檔案或要寫回的備份：不換掉目前的檔案，連著 ECU 也照樣交出（呼叫端自己核對）；有更新的選擇時才丟掉。 */
    override fun pickTune(startDir: String?, done: (Path) -> Unit) =
        present(asCopy = false, { url -> XbIos.intoDocuments(url) }, stale = { p -> XbIos.state.message = tr("ios.copiedToDocuments", p.name) }, done = done)

    override fun openPackage(startDir: String?, done: (Path) -> Unit) = present(asCopy = true, { url ->
        (url.path ?: error("Cannot read file")).toPath()
    }, stale = { p -> if (p !in copies) runCatching { fs.delete(p) } }) { p -> copies[p] = (copies[p] ?: 0) + 1; done(p) }

    /** 騎乘紀錄只看一次：用系統的暫存複本，不留一份在「文件」（裡面有位置與車輛資料）。 */
    override fun openRide(startDir: String?, done: (Path) -> Unit) = openPackage(startDir, done)

    /** asCopy 交出去的暫存複本（安裝檔快 100 MB）：用完才刪，匯入與讀紀錄都在背景做。 */
    private val copies = HashMap<Path, Int>()
    override fun release(file: Path) {
        // 同一個路徑又選了一次、前一次還沒讀完：最後一個用完才刪
        val left = (copies[file] ?: return) - 1
        if (left > 0) copies[file] = left else { copies.remove(file); runCatching { fs.delete(file) } }
    }

    override fun chooseFolder(startDir: String?, done: (Path) -> Unit) {}

    /**
     * 另存：問檔名，存在「文件」資料夾。跟既有的檔案（目前開著的除外）撞名就自動加編號；
     * 不先佔位：存檔最後一步只建立新檔（[saveAsCreatesNew]），這期間別的 App 建了同名檔案就不存、不會蓋掉它。
     */
    override fun saveTune(startDir: String?, suggestedName: String, done: (Path) -> Unit) {
        val top = topViewController() ?: run { XbIos.state.error = tr("ios.err.noWindow"); return }
        val alert = UIAlertController.alertControllerWithTitle(tr("bar.saveAs"), null, UIAlertControllerStyleAlert)
        alert.addTextFieldWithConfigurationHandler { tf -> tf?.text = suggestedName }
        alert.addAction(UIAlertAction.actionWithTitle(tr("common.cancel"), UIAlertActionStyleCancel, null))
        alert.addAction(UIAlertAction.actionWithTitle(tr("common.confirm"), UIAlertActionStyleDefault) { _ ->
            try {
                val docs = IosDirs.documents
                val typed = (alert.textFields?.firstOrNull() as? UITextField)?.text
                val name = typed?.let { cleanName(docs, it) } ?: cleanName(docs, suggestedName) ?: error(tr("ios.err.fileName"))
                fs.createDirectories(docs)
                val want = docs / name
                val cur = current()
                done(if (cur != null && samePath(cur, want)) want else uniqueIn(docs, name))
            } catch (e: Exception) { XbIos.state.error = e.message ?: e.toString() }
        })
        top.presentViewController(alert, animated = true, completion = null)
    }
}

/** iPad 整個 App 共用一份狀態。 */
internal object XbIos {
    val scope = MainScope()

    /**
     * 在 I/O 執行緒對 [url] 跑 [work]（整段都在 security scope 內），結果回主執行緒交給 [done]；出錯就顯示。
     */
    fun <T> inBackground(url: NSURL, work: (NSURL) -> T, done: (T) -> Unit) {
        scope.launch {
            val r = withContext(ioDispatcher) {
                val access = url.startAccessingSecurityScopedResource()
                try { runCatching { work(url) } } finally { if (access) url.stopAccessingSecurityScopedResource() }
            }
            r.onSuccess { runCatching { done(it) }.onFailure { e -> state.error = e.message ?: e.toString() } }
                .onFailure { state.error = it.message ?: it.toString() }
        }
    }

    val state: AppState by lazy {
        val dirs = AppDirs(
            importedDefinitions = IosDirs.definitions,
            backups = IosDirs.backups,
            config = { tr("ios.configLocation") },
            documents = IosDirs.documents,
        )
        val settings = Settings(IosSettingsStore(), IosDirs.definitions.toString())
        AppState(settings, IosDirs.definitions, KeychainKeyVault(), dirs).also { watch(it) }
    }

    /**
     * 選到或從別的 App 打開的檔案：已經在「文件」裡就直接用，否則複製進來（不覆寫既有的檔案；內容一樣就用既有的那份）。
     * 別的 App 的檔案（就地開啟）透過 NSFileCoordinator 讀，對方正在寫的時候會等它寫完。
     */
    fun intoDocuments(url: NSURL): Path {
        val src = (url.path ?: error("Cannot read file")).toPath()
        val docs = IosDirs.documents
        if (src.parent == docs) return src
        fs.createDirectories(docs)
        return coordinatedRead(url) { readable ->
            val existing = docs / src.name
            if (existing.exists() && sameContent(existing, readable)) existing
            else createNewIn(docs, src.name) { sink -> fs.source(readable).buffer().use { sink.writeAll(it) } }
        }
    }

    @OptIn(BetaInteropApi::class, ExperimentalForeignApi::class)
    private fun <T> coordinatedRead(url: NSURL, block: (Path) -> T): T = memScoped {
        val err = alloc<ObjCObjectVar<NSError?>>()
        var result: Result<T>? = null
        NSFileCoordinator(filePresenter = null).coordinateReadingItemAtURL(url, 0u, err.ptr) { u ->
            result = runCatching { block(((u ?: url).path ?: error("Cannot read file")).toPath()) }
        }
        err.value?.let { throw IllegalStateException(it.localizedDescription) }
        (result ?: error("Cannot read file")).getOrThrow()
    }

    @kotlin.concurrent.Volatile private var backgroundTask: UIBackgroundTaskIdentifier = UIBackgroundTaskInvalid
    /** 這次進背景，系統給的背景時間用完了（之後不再開始新的寫入，收尾回報未確認）。 */
    private var expired = false
    /** 進背景後正在收尾（[EcuController.settleAndDisconnect]）。 */
    private var settling = false

    /**
     * 連著 ECU 時螢幕不自動鎖定，並在連線一開始（App 還在前景、第一筆寫入之前）就向系統登記背景工作，
     * 進背景時才確定有時間收尾；登記不到（系統回無效 ID）就不准開始寫入（[EcuController.writeBlocker]）。
     * 進背景：不再接受新的寫入，等已送出的寫入（整張表、整包寫入、還原、改密碼）做完再斷線。
     * 背景時間用完：立刻記下「未確認」、不再開始下一筆寫入（正在送的那張表做到它的邊界），回前景時提醒要重新連線讀回確認。
     * 寫入失敗或燒錄中斷的畫面（Recovery、Failed）照原樣留著，不清掉。
     * QB 燒錄中例外：燒錄期間開著定位保活（[IosKeepAlive]），進背景照樣燒完，燒完 runQb 自己斷線，這裡不收尾。
     */
    private fun watch(s: AppState) {
        // 交易邊界的檢查會在收送的執行緒呼叫：只讀 volatile 的背景任務 ID（沒連線時本來就不會寫）
        s.ecuControl.writeBlocker = {
            if (backgroundTask == UIBackgroundTaskInvalid) tr("ios.noBackgroundTime") else null
        }
        scope.launch {
            snapshotFlow { s.ecuControl.connected }.distinctUntilChanged().collect { on ->
                UIApplication.sharedApplication.idleTimerDisabled = on
                if (on) beginBackgroundTask(s) else if (!settling) endBackgroundTask()
            }
        }
        NSNotificationCenter.defaultCenter.addObserverForName(UIApplicationWillEnterForegroundNotification, null, NSOperationQueue.mainQueue) { _ ->
            if (settling) return@addObserverForName
            expired = false
            s.ecuControl.backgroundResumed()
            // 背景任務在背景期間被結束了、但連線還在（例如 QB 燒錄中）：重新登記，之後的寫入才有收尾時間
            if (s.ecuControl.connected) beginBackgroundTask(s)
        }
        // 補一個時機：收尾在回前景途中完成、或前景通知被跳過時，變成 active 就解除禁寫
        NSNotificationCenter.defaultCenter.addObserverForName(UIApplicationDidBecomeActiveNotification, null, NSOperationQueue.mainQueue) { _ ->
            if (settling) return@addObserverForName
            expired = false
            s.ecuControl.backgroundResumed()
            if (s.ecuControl.connected) beginBackgroundTask(s)
        }
        NSNotificationCenter.defaultCenter.addObserverForName(UIApplicationDidEnterBackgroundNotification, null, NSOperationQueue.mainQueue) { _ ->
            if (!s.ecuControl.connected || settling) return@addObserverForName
            // 真的開始燒了才不收尾；還在等保活、停即時調校、等連線鎖（一幀都沒送）照一般收尾，收尾會取消它
            if (s.ecuControl.qbBurning) {
                s.ecuLog("iPad: in the background during QB; the burn continues (location keep-alive ${if (IosKeepAlive.active) "on" else "OFF"})")
                return@addObserverForName
            }
            settling = true
            s.ecuControl.settleAndDisconnect(scope) { confirmed ->
                settling = false
                s.message = tr(if (confirmed && !expired) "ios.disconnectedBackground" else "ios.backgroundUnconfirmed")
                endBackgroundTask()
                // 收尾完成時已經回到前景（含 WillEnterForeground 之後、還沒 active 的 inactive 階段）：在這裡解除，
                // 不然 WillEnterForeground 因為收尾中跳過了、之後又沒有別的時機，禁寫會一直卡著
                if (UIApplication.sharedApplication.applicationState != UIApplicationState.UIApplicationStateBackground) {
                    expired = false
                    s.ecuControl.backgroundResumed()
                }
            }
        }
    }

    private fun beginBackgroundTask(s: AppState) {
        if (backgroundTask != UIBackgroundTaskInvalid) return
        expired = false
        var id: UIBackgroundTaskIdentifier = UIBackgroundTaskInvalid
        id = UIApplication.sharedApplication.beginBackgroundTaskWithExpirationHandler {
            expired = true
            if (IosKeepAlive.active) state.ecuLog("iPad: background task time ran out; QB keeps running on location keep-alive")
            else {
                state.ecuLog("iPad: background time ran out before the ECU work finished")
                s.ecuControl.backgroundExpired()
                // 立刻記下：App 隨後會被暫停，回前景時才看得到
                s.message = tr("ios.backgroundUnconfirmed")
            }
            endBackgroundTask(id)
        }
        backgroundTask = id
        if (id == UIBackgroundTaskInvalid) s.ecuLog("iPad: the system gave no background time; ECU writes stay disabled until it does")
    }

    /** 結束背景任務；給 [id] 時只結束那一個（到期回呼不會把之後新登記的結束掉）。 */
    private fun endBackgroundTask(id: UIBackgroundTaskIdentifier = backgroundTask) {
        if (id == UIBackgroundTaskInvalid) return
        UIApplication.sharedApplication.endBackgroundTask(id)
        if (backgroundTask == id) backgroundTask = UIBackgroundTaskInvalid
    }
}

/** Swift 呼叫：`IosEntryKt.MainViewController`。 */
fun MainViewController(): UIViewController {
    val state = XbIos.state
    val picker = IosPicker { state.session?.path }
    val clipboard = IosClipboard()
    return ComposeUIViewController { App(state, picker, clipboard) }
}

/** Swift 呼叫：AppDelegate 的 application(_:open:options:)。從「檔案」或分享面板用 XenoBrex 打開調校檔。 */
fun handleOpenUrl(url: NSURL): Boolean {
    val state = XbIos.state
    val before = state.session
    val beforeRevision = state.revision
    val mine = state.beginOpenRequest()
    XbIos.inBackground(url, { XbIos.intoDocuments(it) }) { p ->
        // 有沒存的修改、讀取期間換了檔案或改過、或之後又有新的開檔請求：不換檔，只先放進「文件」，讓使用者自己決定
        if (mine != state.openRequest || state.hasChanges || state.ecu != null || state.session !== before || state.revision != beforeRevision) state.message = tr("ios.copiedToDocuments", p.name)
        else state.open(p)
    }
    return true
}
