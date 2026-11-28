package xb.app

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import platform.CoreLocation.CLLocation
import platform.CoreLocation.CLLocationManager
import platform.CoreLocation.CLLocationManagerDelegateProtocol
import platform.CoreLocation.kCLAuthorizationStatusAuthorizedAlways
import platform.CoreLocation.kCLAuthorizationStatusAuthorizedWhenInUse
import platform.CoreLocation.kCLAuthorizationStatusNotDetermined
import platform.CoreLocation.kCLLocationAccuracyThreeKilometers
import platform.Foundation.NSDate
import platform.Foundation.NSError
import platform.Foundation.timeIntervalSinceDate
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationState
import platform.darwin.DISPATCH_TIME_NOW
import platform.darwin.NSObject
import platform.darwin.dispatch_after
import platform.darwin.dispatch_get_main_queue
import platform.darwin.dispatch_time
import kotlin.coroutines.resume

/**
 * QB 燒錄期間讓 App 在背景繼續跑（同 ReX 的做法）：iPadOS 對宣告 UIBackgroundModes=location、
 * 而且正在接收定位更新的 App 不會暫停。只用最省電的精度，收到的位置直接丟掉、不記錄。
 * 定位更新必須在前景開始（WhenInUse 權限下才能延續到背景），而且 [CLLocationManager.startUpdatingLocation] 只是送出請求：
 * [start] 要等到第一筆**新的**定位回來（或明確失敗、逾時）才算數，之前一幀都不能送；系統先回的快取位置（時間早於開始）不算。
 * 燒錄期間權限被收回或定位出錯：[active] 變 false，並通知 [start] 給的 lost（燒錄不能停，由燒錄那邊提醒使用者留在前景）。
 * 全部只能在主執行緒呼叫。
 */
internal object IosKeepAlive {
    /** 正在等權限詢問的結果。 */
    private var permissionWait: CancellableContinuation<Boolean>? = null
    /** 正在等保活開起來：回 [STARTED]＝收到第一筆定位，其他＝失敗原因。 */
    private var startWait: CancellableContinuation<String>? = null
    private const val STARTED = ""
    /**
     * 收到第一筆新定位的那一刻就設成 true（在交回 [start] 之前）：交接的空檔裡來的失敗也會記成 [lostReason]，不會被漏掉。
     * QB 送第一幀時會在收送的執行緒讀 [active]，所以是 volatile。
     */
    @kotlin.concurrent.Volatile private var running = false
    /** 這次開始的時間：不晚於它的定位是快取的，不代表定位服務真的在跑。 */
    private var startedAt: NSDate? = null
    /** 燒錄期間保活掉了的原因（null＝還在）。 */
    @kotlin.concurrent.Volatile private var lostReason: String? = null
    private var log: (String) -> Unit = {}
    private var lost: (String) -> Unit = {}

    /** 保活中途掉了：記下、通知一次。 */
    private fun lose(why: String) {
        if (!running || lostReason != null) return
        lostReason = why
        log("iPad: location keep-alive lost during QB: $why (the app may be suspended in the background)")
        lost(why)
    }

    private fun permitted(): Boolean = CLLocationManager.authorizationStatus().let {
        it == kCLAuthorizationStatusAuthorizedWhenInUse || it == kCLAuthorizationStatusAuthorizedAlways
    }

    private fun foreground(): Boolean =
        UIApplication.sharedApplication.applicationState == UIApplicationState.UIApplicationStateActive

    private val delegate = object : NSObject(), CLLocationManagerDelegateProtocol {
        override fun locationManager(manager: CLLocationManager, didUpdateLocations: List<*>) {
            val wait = startWait ?: return
            // 只有開始之後才取得的有效位置才算：startUpdatingLocation 可能馬上先回一筆快取的舊位置
            val since = startedAt ?: return
            // Apple：delegate 可能先收到快取的位置；時間不晚於開始的一律不算
            val fresh = didUpdateLocations.filterIsInstance<CLLocation>().any { loc ->
                loc.horizontalAccuracy >= 0.0 && loc.timestamp.timeIntervalSinceDate(since) > 0.0
            }
            if (!fresh) return
            startWait = null
            running = true
            if (wait.isActive) wait.resume(STARTED)
        }

        override fun locationManager(manager: CLLocationManager, didFailWithError: NSError) {
            // 代碼 0（kCLErrorLocationUnknown）是暫時拿不到位置，定位服務還在跑，不算失敗
            if (didFailWithError.code == 0L) return
            val why = didFailWithError.localizedDescription.ifEmpty { "location error ${didFailWithError.code}" }
            startWait?.let { startWait = null; if (it.isActive) it.resume(why); return }
            lose(why)
        }

        override fun locationManagerDidChangeAuthorization(manager: CLLocationManager) {
            if (CLLocationManager.authorizationStatus() != kCLAuthorizationStatusNotDetermined) {
                permissionWait?.let { permissionWait = null; if (it.isActive) it.resume(permitted()) }
            }
            if (!permitted()) {
                startWait?.let { startWait = null; if (it.isActive) it.resume("location permission was withdrawn") }
                lose("location permission was withdrawn")
            }
        }
    }

    private val lm: CLLocationManager by lazy {
        CLLocationManager().apply {
            delegate = this@IosKeepAlive.delegate
            pausesLocationUpdatesAutomatically = false
            desiredAccuracy = kCLLocationAccuracyThreeKilometers
            distanceFilter = 500.0
        }
    }

    init {
        // 詢問畫面沒出現就回到前景（例如問的時候 App 已經不在前景）：狀態沒變就不會有回呼，這裡補一次重查。
        // 詢問剛被回答時，授權回呼可能比「回到前景」晚一點到，所以隔 1 秒再看。
        NSNotificationCenter.defaultCenter.addObserverForName(UIApplicationDidBecomeActiveNotification, null, NSOperationQueue.mainQueue) { _ ->
            val wait = permissionWait ?: return@addObserverForName
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 1_000_000_000L), dispatch_get_main_queue()) {
                // 不管是還沒決定（詢問沒出現）還是已經決定了但授權回呼沒到：都照現在的狀態回報，不留著等到逾時
                if (permissionWait === wait) {
                    permissionWait = null
                    if (wait.isActive) wait.resume(CLLocationManager.authorizationStatus() != kCLAuthorizationStatusNotDetermined && permitted())
                }
            }
        }
    }

    /**
     * 有權限就回 true。還沒問過：App 在前景才跳系統詢問，等使用者回答（最多 2 分鐘）；
     * 不在前景、逾時、被取消或拒絕都回 false，並清掉等待。已經決定過（給了或拒絕）系統不會再問，直接回報。
     */
    suspend fun requestPermission(): Boolean {
        if (CLLocationManager.authorizationStatus() != kCLAuthorizationStatusNotDetermined) return permitted()
        if (!foreground()) return false
        return withTimeoutOrNull(120_000) {
            suspendCancellableCoroutine { c ->
                permissionWait?.let { old -> if (old.isActive) old.resume(false) }
                permissionWait = c
                c.invokeOnCancellation { if (permissionWait === c) permissionWait = null }
                lm.requestWhenInUseAuthorization()
            }
        } ?: run { permissionWait = null; false }
    }

    /**
     * 開始保活並等它生效：要有權限、App 在前景；收到第一筆定位才回 null。
     * 定位明確失敗、15 秒內沒有位置、或權限被收回：停掉並回原因（這時什麼都還沒送）。
     */
    suspend fun start(log: (String) -> Unit, lost: (String) -> Unit = {}): String? {
        if (running) return lostReason?.let { tr("ios.qbKeepAliveFailed", it) }
        if (!permitted()) return tr("ios.qbNeedsLocation")
        if (!foreground()) return tr("ios.qbForeground")
        this.log = log
        this.lost = lost
        lostReason = null
        startedAt = NSDate()
        lm.allowsBackgroundLocationUpdates = true
        lm.showsBackgroundLocationIndicator = true
        val why = try {
            withTimeoutOrNull(15_000) {
                suspendCancellableCoroutine<String> { c ->
                    startWait = c
                    c.invokeOnCancellation { if (startWait === c) startWait = null }
                    lm.startUpdatingLocation()
                }
            } ?: "no location update within 15 s"
        } catch (e: Throwable) {
            startWait = null
            stopUpdates()
            throw e
        }
        startWait = null
        if (why != STARTED) {
            stopUpdates()
            return tr("ios.qbKeepAliveFailed", why)
        }
        // 收到定位到這裡之間來的失敗（定位出錯、權限收回）：一樣不算開起來
        lostReason?.let { r -> stopUpdates(); return tr("ios.qbKeepAliveFailed", r) }
        // 等的期間 App 離開了前景：WhenInUse 的定位不一定延續得到背景，不算開起來
        if (!foreground()) { stopUpdates(); return tr("ios.qbForeground") }
        log("iPad: location keep-alive confirmed")
        return null
    }

    /** 停止保活（燒錄結束，不論成敗）。 */
    fun stop() {
        startWait?.let { startWait = null; if (it.isActive) it.resume("stopped") }
        stopUpdates()
        log = {}
        lost = {}
    }

    private fun stopUpdates() {
        lm.stopUpdatingLocation()
        lm.allowsBackgroundLocationUpdates = false
        running = false
        lostReason = null
        startedAt = null
    }

    /** 保活開著、而且沒有掉。 */
    val active: Boolean get() = running && lostReason == null
}
