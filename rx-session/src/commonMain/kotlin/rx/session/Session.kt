package rx.session

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import rx.protocol.BroadcastReassembler
import rx.protocol.CanId
import rx.protocol.ChannelTable
import rx.protocol.DashFn
import rx.protocol.EcuPlatform
import rx.protocol.Frame
import rx.protocol.FrameParser
import rx.protocol.Rpc
import rx.protocol.RpcReply
import rx.protocol.RxRaw
import rx.protocol.Sdo
import rx.protocol.SdoAbortException
import rx.protocol.SdoDownload
import rx.protocol.SdoPort
import rx.protocol.SdoUpload
import rx.protocol.IOException
import rx.protocol.hex
import rx.protocol.hexLower
import rx.protocol.monotonicNanos
import kotlinx.coroutines.flow.update
import kotlin.concurrent.Volatile

sealed interface SessionState {
    data object Idle : SessionState
    data class Connecting(val attempt: Int) : SessionState
    data class Arming(val step: String) : SessionState
    data object Streaming : SessionState
    data class NoBroadcast(val hint: String) : SessionState
    data class Reconnecting(val reason: String) : SessionState
    data object Stopped : SessionState
}

interface SessionListener {
    fun onFrame(tNanos: Long, dir: Int, frame: Frame) {}
    fun onRound(tNanos: Long, raw: LongArray) {}
    fun onEvent(tNanos: Long, text: String) {}
    /** 串流中換了頻道表（[Session.requestTable]）：之後的 [onRound] 是新表的欄位。在新表寫進 ECU 之前呼叫。 */
    fun onTableChanged(table: ChannelTable) {}
}

/**
 * 一條 ECU 連線的完整生命週期（唯讀＋W0）。
 *
 * 0x681{00} → 0x682{D1×3,C1,B1} → 0x680{9A} → 登入 → 頻道表 → 0x1805=64。
 * 每條寫入等 ACK 才送下一條（實車：ECU 只能單發 in-flight）。
 *
 * 看門狗：
 * - 2.5s 沒有監控分片 → 偵測停流並重拉；不能單憑停流判定引擎／ECU 重啟
 * - 連續 3 輪 payload 長度不符 → 頻道表遺失 → 重寫表
 * - 6s 沒有任何幀 → 判定斷線 → 重連
 */
private const val LOGIN_NO_REPLY = "no reply"
/** IO 設定最大長度（同 XB 的 EcuLink；實際 MX 是 1820 bytes）。 */
private const val MAX_IO_CONFIG = 8192
/** QB 之後的調校密碼：出廠預設（密碼存在韌體區段，QB 清除後重寫）。 */
private const val DEFAULT_PASSWORD_AFTER_QB = 888888

class Session(
    private val connect: suspend () -> Transport,
    table: ChannelTable,
    password: Int?,
    private val scope: CoroutineScope,
    val deviceType: Int = 1,
    private val nanoTime: () -> Long = ::monotonicNanos,
    private val timing: Timing = Timing(),
    /**
     * 判別平台後（每次連線、寫頻道表前）呼叫：回傳這個平台要用的頻道表。
     * 內建定義依平台換名錄時用；null＝一律用建構時的表。
     */
    private val tableFor: ((EcuPlatform?) -> ChannelTable)? = null,
    /**
     * 每次武裝完成且已登入時，要從 ECU 讀回開關狀態的儀表鈕（一顆一次 SDO 讀取，不輪詢）。
     * 即時通道不一定反映開關：實車 TC 開著、靜止時 TCStatus.TCEnable 仍是 0。
     */
    private val dashSwitches: Set<DashFn> = emptySet(),
) : SdoPort {
    /** 登入用的調校密碼；[changePassword] 成功後換成新的，之後重連用新的登入。 */
    @Volatile private var password: Int? = password

    /** 目前的頻道表；[tableFor] 可能在連線判別平台後換掉。 */
    @Volatile var table: ChannelTable = table; private set

    @Volatile private var pendingTable: ChannelTable? = null

    /**
     * 串流中換頻道表（下一個監看周期生效：先 [SessionListener.onTableChanged]，再重寫頻道表、重新武裝）。
     * 沒連線時直接換，下次武裝就用它。
     */
    fun requestTable(next: ChannelTable) = kotlinx.atomicfu.locks.synchronized(tableLock) { requestLocked(next) }

    private fun requestLocked(next: ChannelTable) {
        if (transport == null) { table = next; return }
        pendingTable = next
    }

    /** [pendingTable]、[table] 的請求與生效在同一把鎖下：監看周期取走請求的同時又來一個請求，不會被蓋掉。 */
    private val tableLock = kotlinx.atomicfu.locks.SynchronizedObject()

    /** 接下來要用的頻道表：還沒生效的請求，沒有就是目前的。 */
    val requestedTable: ChannelTable get() = kotlinx.atomicfu.locks.synchronized(tableLock) { pendingTable ?: table }

    /**
     * 在 [requestedTable] 後面加上 [extra] 裡還沒有的通道（放不下的略過）並請求換表；回傳實際加進去的。
     * 兩次請求在同一個監看周期之前連著來，第二次會接在第一次後面，不會把第一次蓋掉。
     */
    fun requestMoreChannels(extra: List<ChannelTable.Entry>): List<ChannelTable.Entry> = kotlinx.atomicfu.locks.synchronized(tableLock) {
        val base = pendingTable ?: table
        val have = base.entries.map { it.absid }.toHashSet()
        val add = extra.filter { have.add(it.absid) }.take((ChannelTable.MAX_ENTRIES - base.entries.size).coerceAtLeast(0))
        if (add.isNotEmpty()) requestLocked(ChannelTable(base.entries + add))
        add
    }

    data class Timing(
        val stepMs: Long = 80,
        val sessionOpenMs: Long = 200,
        val ackTimeoutMs: Long = 300,
        val ackRetries: Int = 2,
        val firstRoundTimeoutMs: Long = 3000,
        val broadcastLossMs: Long = 2500,
        val linkDeadMs: Long = 6000,
        val heartbeatMs: Long = 1000,
        val rearmIntervalMs: Long = 8000,
        val reconnectMs: Long = 3000,
        val superviseTickMs: Long = 250,
        /** 登入後送 NMT Start（XTune 同序）。 */
        val sendNmtStart: Boolean = true,
        /** 調校寫入每一步等 ECU 回應的時間（同 XB 的 EcuLink）。 */
        val calWriteTimeoutMs: Long = 1500,
        /** 改密碼等 0x6A0 回覆的時間。 */
        val passwordReplyMs: Long = 1500,
    )

    class Stats {
        @Volatile var rxFrames = 0L
        @Volatile var txFrames = 0L
        @Volatile var rounds = 0L
        @Volatile var incompleteRounds = 0L
        @Volatile var ackMisses = 0L
        @Volatile var rearms = 0L
        @Volatile var reconnects = 0L
        /** 實測整輪刷新率（EMA）。 */
        @Volatile var roundHz = 0.0
        @Volatile var lastLogin: String? = null
        /** 目前這條連線的解析統計（重連時換新）。 */
        @Volatile var parser = FrameParser.Stats()
    }

    /**
     * 目前 ECU 的 CANopen node（＝XTune deviceType）。連線時從 ECU 心跳 0x700|node 自動判別（[EcuPlatform]），
     * 判不出來就沿用 [deviceType]（預設 1＝Mini X，維持舊行為）。RPC、串流、寫入閘門都跟著它走。
     */
    @Volatile var node: Int = deviceType; private set
    @Volatile var rpc = Rpc(deviceType); private set
    @Volatile var gate = WriteGate(deviceType); private set
    private val _platform = MutableStateFlow<EcuPlatform?>(EcuPlatform.ofNode(deviceType))
    /** 判別到的平台（未知 node 為 null）。 */
    val platform: StateFlow<EcuPlatform?> = _platform
    @Volatile private var platformSeen = false
    /** 這條 TCP 上換了一顆 ECU（[dropSwappedEcu]）：這條連線已經作廢，之後收到的幀都不看，等連線迴圈重連。 */
    @Volatile private var ecuSwapped = false
    /** 這條 TCP 上已經照 [node] 開始握手（之後可能登入了）。 */
    @Volatile private var handshakeStarted = false

    private fun adoptNode(n: Int) {
        if (n == node) { platformSeen = true; return }
        val refused = gate.refusals
        // 換了 ECU 平台：調校授權不帶過去（新閘門預設關），要使用者重新開始調校
        newGeneration("ECU platform changed")
        node = n; rpc = Rpc(n); gate = WriteGate(n, refused)
        _platform.value = EcuPlatform.ofNode(n)
        platformSeen = true
        event("ECU platform: ${_platform.value?.label ?: "node $n"} (node 0x${n.hex(2)})")
    }

    /**
     * 同一條 TCP 上，已經認得的 ECU 換成了另一顆（[p] 的 node 跟現在的不同；WiFi 模組沒斷線、後面的 ECU 換了）：這條連線立刻作廢。
     * 代號、調校授權、登入、[transport] 在同一把鎖裡一起收掉——之後任何綁定舊連線的操作（改密碼、QB、調校寫入）在送之前、
     * 交付的前一刻都會看到連線換了，一幀都不送；沒綁定的也沒有連線可以送。登入走的系統通道不帶 node，不能靠 ECU 拒收。
     * 新的那一顆不在這條 TCP 上接著用：關線讓連線迴圈重連，重新認平台、重新登入。
     *
     * 在收資料的協程裡呼叫：只拿 [calLock]（從不在拿著它的時候等別的鎖），關線在鎖外做（傳輸自己的鎖與它的交付前回呼會拿 [calLock]）。
     */
    private fun dropSwappedEcu(p: EcuPlatform) {
        ecuSwapped = true
        val t = kotlinx.atomicfu.locks.synchronized(calLock) {
            transport.also {
                generation++
                transport = null
                _loggedIn.value = false
                revokeLocked("a different ECU answered")
            }
        }
        // 重連時聽不到心跳會照 [node] 握手：記成剛才回話的這一顆
        val refused = gate.refusals
        node = p.node; rpc = Rpc(p.node); gate = WriteGate(p.node, refused)
        _platform.value = p
        // 正在等舊那一顆回覆的（QB、改密碼、讀寫）不用等到逾時；已經收到的回覆還讀得到
        replies.close()
        event("A different ECU answered on this connection: ${p.label} (node 0x${p.node.hex(2)}); reconnecting")
        t?.close()
    }
    val stats = Stats()
    private val _state = MutableStateFlow<SessionState>(SessionState.Idle)
    val state: StateFlow<SessionState> = _state

    /** 這次連線是否登入成功（0x6A0 `89 00`）。斷線、重新武裝時歸 false。儀表鈕除 MAP 外都依此決定能不能送。 */
    private val _loggedIn = MutableStateFlow(false)
    val loggedIn: StateFlow<Boolean> = _loggedIn
    /** 登入狀態的文字（診斷頁）。[Stats.lastLogin] 是上一次登入的結果，之後登入可能已經失效，那時不能還寫成 ok。 */
    val loginStatus: String get() = loginStatus(_loggedIn.value, stats.lastLogin)

    /** 儀表鈕在 ECU 上的開關（物件字典讀回值）。沒讀到的不在表裡；換一條 TCP 連線就清空重讀。 */
    private val _dashSwitch = MutableStateFlow<Map<DashFn, Boolean>>(emptyMap())
    val dashSwitch: StateFlow<Map<DashFn, Boolean>> = _dashSwitch
    private fun DashFn.isOn(byte: Int) = if (bit0) byte and 1 == 1 else byte == 1
    private fun noteSwitch(fn: DashFn, byte: Int) = _dashSwitch.update { it + (fn to fn.isOn(byte)) }
    // 寫時複製（CopyOnWriteArrayList 的跨平台替代）：遍歷拿到的永遠是一份不變的快照
    private val listenerList = MutableStateFlow<List<SessionListener>>(emptyList())
    private val listeners: List<SessionListener> get() = listenerList.value

    private var job: Job? = null
    private val sendLock = Mutex()
    @Volatile private var transport: Transport? = null
    @Volatile private var replies = Channel<Frame>(Channel.UNLIMITED)
    @Volatile private var lastAnyRx = 0L
    @Volatile private var lastFragment = 0L
    @Volatile private var lastRound = 0L
    @Volatile private var badLengthStreak = 0
    @Volatile private var streaming = false

    fun addListener(l: SessionListener) { listenerList.update { it + l } }
    fun removeListener(l: SessionListener) { listenerList.update { it - l } }

    private fun nowMs() = nanoTime() / 1_000_000

    fun start() {
        check(job == null) { "already started" }
        job = scope.launch { runLoop() }
    }

    suspend fun stop() {
        revokeCalibration("session stopped")
        // 先關連線（叫醒卡在 send／receive 的 I/O），再等連線迴圈結束：不然卡住的 I/O 會讓 cancelAndJoin 一直等
        kotlinx.atomicfu.locks.synchronized(calLock) { transport }?.close()
        job?.cancelAndJoin()
        job = null
        kotlinx.atomicfu.locks.synchronized(calLock) { transport }?.close()
        kotlinx.atomicfu.locks.synchronized(calLock) { transport = null }
        streaming = false
        _loggedIn.value = false
        _dashSwitch.value = emptyMap()
        _state.value = SessionState.Stopped
        event("Session ended")
    }

    private fun event(text: String) {
        val t = nanoTime()
        listeners.forEach { it.onEvent(t, text) }
    }

    // ---------------- 連線迴圈 ----------------

    private suspend fun runLoop() {
        var attempt = 0
        while (scope.isActive) {
            attempt++
            _loggedIn.value = false; _state.value = SessionState.Connecting(attempt)
            val t = try {
                connect()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                event("Connect failed: ${e.message ?: e::class.simpleName}")
                _state.value = SessionState.Reconnecting("Connect failed, retrying in ${timing.reconnectMs / 1000} s")
                delay(timing.reconnectMs)
                continue
            }
            newGeneration(null)
            event("TCP connected")
            platformSeen = false
            _dashSwitch.value = emptyMap()
            try {
                coroutineScope { runConnected(t) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                event("Connection lost: ${e.message ?: e::class.simpleName}")
            } finally {
                // 斷線：調校授權立刻收回；重連後是不是同一台、ECU 有沒有重開都不知道，要重新讀回
                newGeneration("connection lost", clearTransport = true)
                t.close()
                streaming = false
            }
            stats.reconnects++
            _state.value = SessionState.Reconnecting("Disconnected, reconnecting in ${timing.reconnectMs / 1000} s")
            delay(timing.reconnectMs)
        }
    }

    private suspend fun CoroutineScope.runConnected(t: Transport) {
        kotlinx.atomicfu.locks.synchronized(calLock) { transport = t }
        replies = Channel(Channel.UNLIMITED)
        val now0 = nowMs()
        ecuSwapped = false; handshakeStarted = false
        lastAnyRx = now0; lastFragment = 0; lastRound = 0; badLengthStreak = 0; streaming = false

        var reassembler = BroadcastReassembler(table.payloadLength) { r -> onRound(r) }
        val parser = FrameParser { f -> onRx(f, reassembler) }
        stats.parser = parser.stats
        var readerDone = false
        val reader = launch {
            while (true) {
                val chunk = t.receive() ?: break
                parser.feed(chunk)
            }
            readerDone = true
        }
        val heartbeat = launch {
            while (true) { send(rpc.heartbeat()); delay(timing.heartbeatMs) }
        }

        var lastArm = nowMs()
        // 實車：ISS 停車時 ECU RPC 全無回應（登入、寫入 0 幀），要等橋端 reset TCP 才恢復（多等約 40 s）。
        // 連續 2 次登入無回應就主動斷線重連。
        var silentLogins = 0
        suspend fun armChecked(withTable: Boolean): Boolean {
            val ok = arm(withTable)
            if (password != null) {
                silentLogins = if (stats.lastLogin == LOGIN_NO_REPLY) silentLogins + 1 else 0
                if (silentLogins >= 2) throw IOException("$silentLogins logins without reply, reconnecting")
            }
            return ok
        }
        // 第一次武裝也在收尾範圍內：失敗時一樣先關連線，叫醒卡在送出的心跳
        try {
            // 平台判別：ECU 開機／常態心跳 0x700|node。最多等 1.5 s，沒聽到就沿用 deviceType（MX 舊行為）。
            if (!platformSeen) withTimeoutOrNull(1500) { while (!platformSeen) delay(50) }
            if (!platformSeen) event("No ECU heartbeat yet; assuming node 0x${node.hex(2)}")
            handshakeStarted = true
            tableFor?.invoke(_platform.value)?.let { next ->
                if (kotlinx.atomicfu.locks.synchronized(tableLock) { (next.entries != table.entries).also { if (it) table = next } }) {
                    reassembler = BroadcastReassembler(next.payloadLength) { r -> onRound(r) }
                    event("Channel table for ${_platform.value?.label ?: "node 0x${node.hex(2)}"}: ${next.entries.size} ch")
                }
            }
            armChecked(withTable = true)
            while (true) {
                delay(timing.superviseTickMs)
                // 換了一顆 ECU：QB 進行中也一樣停（剩下的幀綁定舊連線，不會再送）
                if (ecuSwapped) throw IOException("a different ECU answered")
                if (holding) { lastAnyRx = maxOf(lastAnyRx, nowMs() - timing.linkDeadMs / 2); lastArm = nowMs(); lastFragment = nowMs(); continue }
                // 串流中換頻道表（功能專頁要的即時變數）：取走請求並生效在同一把鎖裡；換解碼、通知、重寫頻道表在鎖外
                val changed = kotlinx.atomicfu.locks.synchronized(tableLock) {
                    pendingTable?.also { pendingTable = null }?.takeIf { it.entries != table.entries }?.also { table = it }
                }
                changed?.let { next ->
                    reassembler = BroadcastReassembler(next.payloadLength) { r -> onRound(r) }
                    listeners.forEach { it.onTableChanged(next) }
                    event("Channel table changed: ${next.entries.size} ch")
                    stats.rearms++; lastArm = nowMs()
                    armChecked(withTable = true)
                }
                val n = nowMs()
                if (readerDone) throw IOException("ECU closed the connection")
                if (n - lastAnyRx > timing.linkDeadMs) throw IOException("No frames for ${timing.linkDeadMs / 1000} s")
                when {
                    streaming && badLengthStreak >= 3 -> {
                        event("3 rounds with wrong length, channel table lost, rewriting")
                        stats.rearms++; lastArm = n
                        armChecked(withTable = true)
                    }
                    streaming && n - lastFragment > timing.broadcastLossMs -> {
                        event("0x${CanId.broadcast(node).hex(3)} stream lost >${timing.broadcastLossMs} ms; cause unknown, re-arming")
                        stats.rearms++; lastArm = n
                        if (!armChecked(withTable = false)) armChecked(withTable = true)
                    }
                    !streaming && n - lastArm > timing.rearmIntervalMs -> {
                        stats.rearms++; lastArm = n
                        armChecked(withTable = true)
                    }
                }
            }
        } finally {
            // 先關連線（叫醒卡在 send／receive 的心跳、讀取），外層 coroutineScope 才等得到它們結束
            t.close()
            heartbeat.cancel(); reader.cancel()
        }
    }

    // ---------------- 收 ----------------

    private fun onRx(f: Frame, reassembler: BroadcastReassembler) {
        // 這條連線已經作廢（換了一顆 ECU）：剩下的幀是別顆 ECU 的，不記、不解、不當成回覆
        if (ecuSwapped) return
        val t = nanoTime()
        lastAnyRx = t / 1_000_000
        stats.rxFrames++
        val beat = EcuPlatform.ofHeartbeat(f.canId)
        // 每條連線的第一個心跳認平台；之後同 node 的就是一般心跳，不同 node 的是換了一顆 ECU。已經照別的 node 開始握手（可能登入了）
        // 才第一次聽到心跳的也一樣：那次登入與確認不是對這一顆的。要在通知 listener（錄製寫檔可能卡住）之前就作廢
        if (beat != null && beat.node != node && (platformSeen || handshakeStarted)) { dropSwappedEcu(beat); return }
        listeners.forEach { it.onFrame(t, RxRaw.DIR_RX, f) }
        if (beat != null) { if (!platformSeen) adoptNode(beat.node); return }
        when (f.canId) {
            CanId.broadcast(node) -> { lastFragment = lastAnyRx; reassembler.canId = f.canId; reassembler.feed(f, t) }
            CanId.HEARTBEAT_APP -> Unit
            else -> replies.trySend(f)
        }
    }

    private fun onRound(r: BroadcastReassembler.Round) {
        val raw = if (r.complete) table.unpack(r.payload) else null
        if (raw == null) {
            stats.incompleteRounds++
            if (r.payload.size != table.payloadLength) badLengthStreak++
            return
        }
        badLengthStreak = 0
        val nowMs = r.tLast / 1_000_000
        if (lastRound > 0) {
            val dt = (nowMs - lastRound).coerceAtLeast(1)
            val hz = 1000.0 / dt
            stats.roundHz = if (stats.roundHz == 0.0) hz else stats.roundHz * 0.9 + hz * 0.1
        }
        lastRound = nowMs
        stats.rounds++
        if (!streaming) {
            streaming = true
            _state.value = SessionState.Streaming
        }
        listeners.forEach { it.onRound(r.tLast, raw) }
    }

    // ---------------- 送 ----------------

    /**
     * 所有送出的唯一出口：先過寫入閘門。
     * 心跳和 arm 在不同協程送，要串行化：不然 TCP 寫入可能交錯，離線重播的 FrameParser 也會被兩條執行緒同時餵而炸掉。
     */
    private suspend fun send(f: Frame, onDelivering: (() -> Unit)? = null) = sendLock.withLock {
        gate.check(f)
        val t = transport ?: throw IOException("not connected")
        if (onDelivering != null) t.send(f.encode(), onDelivering) else t.send(f.encode())
        stats.txFrames++
        val ts = nanoTime()
        val logged = ShareExport.redactSecrets(f) // 錄製／同步不保存登入密碼
        listeners.forEach { it.onFrame(ts, RxRaw.DIR_TX, logged) }
    }

    /** RPC 單發 in-flight：arm 與讀物件互斥。 */
    private val rpcLock = Mutex()

    /**
     * 讀 ECU 物件字典一個項目（SDO upload，唯讀）。只由使用者手動觸發，不自動輪詢。
     * 表格位址＝表 ID＋0x3000（XTune 讀表走 block）；0x1008 是裝置名稱。
     */
    suspend fun readObject(index: Int, sub: Int, block: Boolean = true, timeoutMs: Long = 1500): Result<Pair<ByteArray, String>> =
        rpcLock.withLock { readObjectLocked(index, sub, block, timeoutMs) }

    /** [readObject] 的本體，呼叫者須已持有 [rpcLock]。 */
    private suspend fun readObjectLocked(index: Int, sub: Int, block: Boolean = true, timeoutMs: Long = 1500): Result<Pair<ByteArray, String>> =
        try { readObjectNow(index, sub, block, timeoutMs) }
        catch (e: CancellationException) { throw e }
        // 送出時連線剛好關了（斷線、寫入期限、改密碼沒回覆後主動關線）：照宣告的回失敗，不讓例外逸出到呼叫端的協程
        catch (e: Exception) { Result.failure(e) }

    private suspend fun readObjectNow(index: Int, sub: Int, block: Boolean, timeoutMs: Long): Result<Pair<ByteArray, String>> =
        run {
            if (transport == null) return@run Result.failure(IOException("not connected"))
            val up = SdoUpload(rpc.rpcId, index, sub, block)
            drainReplies()
            send(up.start())
            while (true) {
                val f = awaitReply(timeoutMs) { it.canId == CanId.rpcReply(node) }
                    ?: return@run Result.failure<Pair<ByteArray, String>>(IOException(if (ecuSwapped) "the ECU connection changed" else "timeout ($timeoutMs ms without reply)")).also {
                        // 送 abort 時被取消要照樣往外丟：吞掉的話，已經取消的呼叫端會收到一般的逾時結果、繼續往下做
                        if (block) try { send(Sdo.abortFrame(rpc.rpcId, index, sub, 0x05040000L)) }
                            catch (e: CancellationException) { throw e } catch (_: Exception) { }
                    }
                when (val st = up.onReply(f)) {
                    is SdoUpload.Step.Send -> st.frames.forEach { send(it) }
                    SdoUpload.Step.Wait -> Unit
                    is SdoUpload.Step.Done -> {
                        up.pendingEnd?.let { send(it) }
                        event("Read 0x${index.hex(4)}/$sub: ${st.data.size} B (${st.note})")
                        return@run Result.success(st.data to st.note)
                    }
                    is SdoUpload.Step.Failed -> {
                        event("Read 0x${index.hex(4)}/$sub failed: ${st.reason}")
                        return@run Result.failure(st.abort?.let { SdoAbortException(it) } ?: IOException(st.reason))
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            Result.failure(IllegalStateException())
        }

    /**
     * 儀表運行期控制寫入。只放 MAP 與 eBoost 兩項，經 [WriteGate] 二次把關。
     * 回傳 ACK/Abort/逾時；abort 原文如實顯示（06010003 需登入、06010004 需 license），不繞過。
     */
    sealed interface WriteResult {
        data object Ack : WriteResult
        data class Aborted(val abort: Sdo.Abort) : WriteResult
        data class Error(val reason: String) : WriteResult
        data class Unverified(val platform: String) : WriteResult
        /**
         * 要開的功能跟 ECU 上的另一個開關衝突（[Session.MustBeOff]），沒有送出任何寫入幀。
         * [on]＝true：物件 [index] 讀到開著；false：確認不了它關著（[why] 是讀取的結果）。
         */
        data class Conflict(val index: Int, val on: Boolean, val why: String? = null) : WriteResult
    }

    /**
     * 開某顆儀表鈕之前要確認在 ECU 上關著的開關（[setDash] 的 mustBeOff）：物件 [index] 第 0 列。
     * [mask]＝null：整格要是 0；否則第一個 byte 的那幾個位元要是 0（其餘位元不管）。
     */
    class MustBeOff(val index: Int, val mask: Int? = null)

    /**
     * 切 MAP 檔位（1-3）。免登入。[expectGeneration]：給了就綁定那條連線（按下按鈕時的 [generation]）——
     * 排隊等 RPC 鎖的期間斷過線、換了 ECU 就不寫（同 [setDash]），寫入幀也只送到那條連線。
     */
    suspend fun setMap(mapNo: Int, expectGeneration: Long? = null): WriteResult = rpcLock.withLock {
        if (transport == null) return@withLock WriteResult.Error("not connected")
        val bound = expectGeneration?.let { g ->
            kotlinx.atomicfu.locks.synchronized(calLock) { transport?.takeIf { generation == g }?.let { CalOp(generation, it) } }
                ?: run { event("MAP: the connection changed, nothing written"); return@withLock WriteResult.Error("the connection changed") }
        }
        unverifiedDash("MAP", Rpc.MAP_SWITCH)?.let { return@withLock it }
        val written = try { sendWriteLocked(rpc.mapSwitch(mapNo), bound = bound) } catch (e: ConnectionChanged) {
            event("MAP: the connection changed, nothing written")
            return@withLock WriteResult.Error("the connection changed")
        }
        written.also { event("MAP→$mapNo: ${it.describe()}") }
    }

    /**
     * 儀表多功能鈕（AT／Pit／LC／TC／EB）。一律**先讀現值、再決定寫什麼**，讀不到就不寫。
     * - AT：開關看 bit0；TC／Pit／LC：看值＝1。這四顆照 XTune 整 byte 寫 0/1。
     * - 物件依平台而定（Super XX 的 AT 是 a1500），見 [rx.protocol.DashTable]。
     * [on]=null＝依 ECU 讀回的狀態反轉（不拿畫面上的即時通道推，避免狀態對不上時切反）。
     * [expectGeneration]：給了就綁定那條連線（[generation]）——拿到 RPC 鎖時、讀完現值之後都要還是它，
     * 寫入幀也只送到那條連線（送幀鎖裡再比一次）；換了就什麼都不寫，回 [WriteResult.Error]（即時調校排進來的儀表操作用）。
     * [onSend]：寫入幀**確定要交給傳輸送出的前一刻**叫一下（[Transport.send] 的交付前回呼：已經拿到送幀鎖、過了連線檢查；
     * 可能在 I/O 執行緒上，只能做執行緒安全、不掛起的事）。沒被叫就返回＝這次一幀都沒寫（已經是要的狀態、讀不到、連線換了、平台未驗證、有衝突）。
     * 它丟例外＝呼叫的人這一刻決定不送（例如即時調校那邊別的操作先鎖了這張表）：這一幀不送，例外原樣往外丟。
     * [mustBeOff]：這次會把功能**打開**（ECU 上原本關著）的時候，先逐一讀這幾個開關；有一個開著、或確認不了它關著，
     * abort 沒指名物件、或指名別的物件（別的讀取遲到的回覆），都不能當成它不存在，照確認不了處理。
     * 讀和寫在同一把 RPC 鎖裡，中間不會插進這個 App 的別的讀寫。關掉、或本來就開著的時候不讀它們。
     */
    suspend fun setDash(
        fn: DashFn, on: Boolean?, expectGeneration: Long? = null, onSend: (() -> Unit)? = null, mustBeOff: List<MustBeOff> = emptyList(),
    ): WriteResult = rpcLock.withLock {
        if (transport == null) return@withLock WriteResult.Error("not connected")
        val bound = expectGeneration?.let { g ->
            kotlinx.atomicfu.locks.synchronized(calLock) { transport?.takeIf { generation == g }?.let { CalOp(generation, it) } }
                ?: run { event("${fn.name}: the connection changed, nothing written"); return@withLock WriteResult.Error("the connection changed") }
        }
        unverifiedDash(fn.name, rpc.dashIndex(fn))?.let { return@withLock it }
        val cur = readObjectLocked(rpc.dashIndex(fn), 0, block = false).getOrElse { e ->
            val r = if (e is SdoAbortException) WriteResult.Aborted(e.abort) else WriteResult.Error("read before write failed: ${e.message}")
            event("${fn.name}: read refused, nothing written (${r.describe()})")
            return@withLock r
        }
        val old = cur.first.firstOrNull()?.toInt()?.and(0xFF)
            ?: return@withLock WriteResult.Error("read returned 0 bytes, nothing written")
        noteSwitch(fn, old)
        val isOn = fn.isOn(old)
        val want = on ?: !isOn
        val next = when {
            fn == DashFn.EB -> if (want) old or 0x01 else old and 0xFE
            else -> if (want) 1 else 0
        }
        // 讀到的現值是不是綁定的那條連線的：讀的途中換了就不寫（讀到的可能是另一顆 ECU）
        fun moved() = bound != null && (generation != bound.generation || transport !== bound.transport)
        if (moved()) {
            event("${fn.name}: the connection changed during the read, nothing written")
            return@withLock WriteResult.Error("the connection changed")
        }
        // 已經是要的狀態（照各鈕的開／關判斷，不只比整個 byte）：不寫
        if (want == isOn || next == old) return@withLock WriteResult.Ack.also { event("${fn.name} already ${if (want) "on" else "off"} (0x${old.hex(2)})") }
        // 這次會把功能打開：衝突的開關要先確認關著（[mustBeOff]），否則不寫
        if (want) for (m in mustBeOff) {
            val read = readObjectLocked(m.index, 0, block = false)
            val e = read.exceptionOrNull()
            // 這顆 ECU 沒有這個物件：沒有東西開著。abort 要指名這個物件才算（遲到的別筆回覆、沒指名物件的都不算）
            if (e is SdoAbortException && e.abort.code == 0x06020000L && e.abort.index == m.index && e.abort.sub == 0) continue
            val bytes = read.getOrNull()?.first
            val why = when {
                e is SdoAbortException -> e.abort.toString()
                e != null -> e.message ?: "read failed"
                bytes == null || bytes.isEmpty() -> "read returned 0 bytes"
                else -> null
            }
            val conflictOn = why == null && (if (m.mask == null) bytes!!.any { it.toInt() != 0 } else (bytes!![0].toInt() and m.mask) != 0)
            if (why != null || conflictOn) {
                event("${fn.name}: not turned on, 0x${m.index.hex(4)} ${if (conflictOn) "is on" else "is not confirmed off ($why)"}, nothing written")
                return@withLock WriteResult.Conflict(m.index, conflictOn, why)
            }
        }
        if (want && mustBeOff.isNotEmpty() && moved()) {
            event("${fn.name}: the connection changed during the read, nothing written")
            return@withLock WriteResult.Error("the connection changed")
        }
        val written = try { sendWriteLocked(rpc.dashWrite(fn, next), bound = bound, onDelivering = onSend) } catch (e: ConnectionChanged) {
            event("${fn.name}: the connection changed, nothing written")
            return@withLock WriteResult.Error("the connection changed")
        }
        written.also {
            event("${fn.name} ${if (want) "on" else "off"} (0x${old.hex(2)}→0x${next.hex(2)}): ${it.describe()}")
        }
    }

    /** 平台未驗證就不讀也不寫，直接回 [WriteResult.Unverified]。 */
    private fun unverifiedDash(what: String, index: Int): WriteResult? {
        if (gate.dashVerified(index)) return null
        val p = _platform.value?.label ?: "node 0x${node.hex(2)}"
        event("$what: dashboard control not verified on $p, nothing sent")
        return WriteResult.Unverified(p)
    }

    /** 讀 ECU 上某顆儀表鈕目前是開或關（讀不到、或平台未驗證回 null；未驗證時不送任何幀）。 */
    suspend fun readDash(fn: DashFn): Boolean? = rpcLock.withLock {
        if (!gate.dashVerified(rpc.dashIndex(fn))) return@withLock null
        val b = readObjectLocked(rpc.dashIndex(fn), 0, block = false).getOrNull()?.first?.firstOrNull()?.toInt()?.and(0xFF) ?: return@withLock null
        noteSwitch(fn, b)
        fn.isOn(b)
    }

    private fun WriteResult.describe() = when (this) {
        WriteResult.Ack -> "ACK"
        is WriteResult.Aborted -> abort.toString()
        is WriteResult.Error -> "error: $reason"
        is WriteResult.Unverified -> "not verified on $platform"
        is WriteResult.Conflict -> "conflict: 0x${index.hex(4)} ${if (on) "is on" else "not confirmed off ($why)"}"
    }

    /** 送一個已過閘門的 expedited download，等 WriteAck(0x60) 或 Abort(0x80)。須在 rpcLock 內呼叫。 */
    /** [sendBound]：連線換了，這一幀沒送。 */
    private class ConnectionChanged : IOException("the connection changed")

    /** 只送到 [op] 綁定的那條連線（不要求調校模式開著；照樣過閘門）。代號或連線換了就不送，丟 [ConnectionChanged]。 */
    private suspend fun sendBound(f: Frame, op: CalOp, onDelivering: (() -> Unit)? = null) = sendLock.withLock {
        kotlinx.atomicfu.locks.synchronized(calLock) {
            if (generation != op.generation || transport !== op.transport) throw ConnectionChanged()
            gate.check(f)
        }
        // 真的交給系統送出前（iOS 是切到 I/O 執行緒、占住 fd 之後）再比一次：檢查之後才換了連線，這一幀也不送
        op.transport.send(f.encode()) {
            if (generation != op.generation || transport !== op.transport) throw ConnectionChanged()
            onDelivering?.invoke()
        }
        stats.txFrames++
        val ts = nanoTime()
        listeners.forEach { it.onFrame(ts, RxRaw.DIR_TX, ShareExport.redactSecrets(f)) }
    }

    private suspend fun sendWriteLocked(
        f: Frame, op: CalOp? = null, onDelivered: () -> Unit = {}, bound: CalOp? = null, onDelivering: (() -> Unit)? = null,
    ): WriteResult {
        val addr = f.u8(1) or (f.u8(2) shl 8); val sub = f.u8(3)
        drainReplies()
        if (op != null) sendCal(f, op, onDelivered = onDelivered)
        else if (bound != null) { sendBound(f, bound, onDelivering); onDelivered() } else { send(f, onDelivering); onDelivered() }
        val reply = awaitReply(timing.ackTimeoutMs) {
            when (val r = RpcReply.classify(it)) {
                is RpcReply.WriteAck -> r.addr == addr && r.sub == sub
                is RpcReply.Nack -> r.abort.index == addr && r.abort.sub == sub
                else -> false
            }
        } ?: return WriteResult.Error("timeout (${timing.ackTimeoutMs} ms without reply)")
        return when (val r = RpcReply.classify(reply)) {
            is RpcReply.WriteAck -> WriteResult.Ack
            is RpcReply.Nack -> WriteResult.Aborted(r.abort)
            else -> WriteResult.Error("unexpected reply ${reply.data.hexLower()}")
        }
    }

    // ---------------- 即時調校 ----------------

    /** 調校模式准寫的物件（定義包裡讀得到、已備份的表，0x3000＋表號）；null＝關閉。 */
    @Volatile private var calibrationObjects: Set<Int>? = null
    /** 調校模式下放行的命令幀（[WriteGate.commands]）。 */
    @Volatile private var calibrationCommands: ((Frame) -> Boolean)? = null
    /**
     * 調校授權的版本：每次開調校模式、收回授權都加一（拿著 calLock 改、讀）。一筆調校操作綁定開始時的版本（[CalOp.authorization]）：
     * 同一條連線上授權被換成另一份清單（先關再開、直接再開一次），等著送的舊幀過的是舊清單的閘門——版本不同就不送。
     */
    private var calibrationVersion = 0L

    /**
     * 連線代號：每次 TCP 連上、斷線、換平台都會變。開調校模式時要帶開始讀回時的代號，
     * 代號不同（中間斷過線或換了 ECU）就不開。
     */
    @Volatile var generation = 0L; private set

    /**
     * 開調校模式。開了以後 [write] 才會送，而且只送 [objects] 裡的物件（[WriteGate.calibration]）。
     * [expectGeneration] 必須等於目前的 [generation]，而且要連著、登入成功；否則不開，回 false。
     * 斷線、換平台、[stop] 都會自動關掉，不會帶到下一條連線。
     */
    fun enableCalibration(objects: Set<Int>, commands: ((Frame) -> Boolean)?, expectGeneration: Long): Boolean {
        // 檢查與開啟要跟斷線／換平台的收回互斥：不然檢查完、開之前斷了線，授權會留到下一條連線
        val ok = kotlinx.atomicfu.locks.synchronized(calLock) {
            if (expectGeneration != generation || transport == null || !_loggedIn.value) false
            else {
                calibrationObjects = objects.toSet()
                calibrationCommands = commands
                calibrationVersion++
                gate.calibration = calibrationObjects
                gate.commands = calibrationCommands
                true
            }
        }
        if (!ok) {
            event("Calibration writes not enabled: the connection changed")
            return false
        }
        event("Calibration writes on (${objects.size} objects)")
        return true
    }

    /** 關調校模式。 */
    fun disableCalibration() = revokeCalibration("turned off")

    private val calLock = kotlinx.atomicfu.locks.SynchronizedObject()

    /**
     * 連線換了（連上、斷線、換平台）：代號加一，同時收回調校授權（兩件事一起做，[enableCalibration] 不會插在中間）。
     * 回新的代號；給了 [from] 而這時候已經不是那條連線了，回 null（代號照樣加一）。
     */
    private fun newGeneration(why: String?, clearTransport: Boolean = false, from: CalOp? = null): Long? =
        kotlinx.atomicfu.locks.synchronized(calLock) {
            val same = from == null || generation == from.generation && transport === from.transport
            generation++
            if (clearTransport) transport = null
            if (why != null) revokeLocked(why)
            generation.takeIf { same }
        }

    /** 一筆調校操作開始時綁定的連線：之後每一幀只送到這條連線，代號變了就不送。 */
    private class CalOp(val generation: Long, val transport: Transport, val authorization: Long = -1L)

    /** 調校模式開著、連著、登入成功時，綁定目前的連線；否則回 null。 */
    private fun captureCal(): CalOp? = kotlinx.atomicfu.locks.synchronized(calLock) {
        val t = transport
        if (t == null || calibrationObjects == null || !_loggedIn.value) null else CalOp(generation, t, calibrationVersion)
    }

    /**
     * 調校操作的送出口：檢查授權、過閘門、選連線三件事跟斷線／換平台／收回互斥，只送到 [op] 綁定的那條連線。
     * [cleanup]＝true（結束未完成的區塊寫入用）時不要求授權還開著，但連線換了就不送。
     */
    /**
     * [onDelivered]：檢查都過了之後交給傳輸層，由它在確定要寫進 socket 的前一刻叫（在送幀鎖裡，見 [Transport.send]）。
     * 在那之前丟出的例外、被取消（包括排在切到 I/O 執行緒之前）都表示這一幀確定沒送。
     *
     * **交付點再確認一次**：上面的檢查之後，傳輸還要切到 I/O 執行緒才真的寫；這段期間連線可能換了、調校模式可能被關掉
     * （[disableCalibration]、斷線收回授權）。在交付前回呼裡再看一次綁定的連線與授權（同 [sendBound]），不行就不送、丟同樣的例外。
     */
    private suspend fun sendCal(f: Frame, op: CalOp, cleanup: Boolean = false, onDelivered: () -> Unit = {}) = sendLock.withLock {
        // 拿著 calLock 呼叫
        fun stillAllowed() {
            if (generation != op.generation || transport !== op.transport) throw IOException("the connection changed")
            if (!cleanup && calibrationObjects == null) throw WriteGate.Refused("calibration writes are off")
            // 授權換過一份（同一條連線上重開調校模式）：這一幀過的是舊清單的閘門
            if (!cleanup && calibrationVersion != op.authorization) throw WriteGate.Refused("calibration authorization changed")
        }
        kotlinx.atomicfu.locks.synchronized(calLock) {
            stillAllowed()
            gate.check(f)
        }
        op.transport.send(f.encode()) {
            kotlinx.atomicfu.locks.synchronized(calLock) { stillAllowed() }
            onDelivered()
        }
        stats.txFrames++
        val ts = nanoTime()
        listeners.forEach { it.onFrame(ts, RxRaw.DIR_TX, ShareExport.redactSecrets(f)) }
    }

    /**
     * 目前這條連線綁成一筆操作（QB、改密碼用）：要連著、已登入；[expectGeneration]≠null 時還要等於目前的連線代號
     * （使用者確認時看到的那條連線）。不符合回原因。
     */
    private fun bindNow(expectGeneration: Long?): Any = kotlinx.atomicfu.locks.synchronized(calLock) {
        val t = transport
        when {
            t == null -> "not connected"
            !_loggedIn.value -> "not logged in"
            expectGeneration != null && expectGeneration != generation -> "the ECU connection changed"
            else -> CalOp(generation, t)
        }
    }

    /**
     * 在同一條連線上做完 [block]（整份讀回這類要讀很多筆的）：開始時要已登入，做完時連線代號要跟開始時一樣，否則丟例外（[changed] 是原因）。
     * 途中斷線重連、換了 ECU 的話，前後讀到的不是同一顆的，結果不能用。
     */
    suspend fun <T> onOneConnection(changed: String, expectGeneration: Long = generation, block: suspend () -> T): T {
        val gen = expectGeneration
        if (generation != gen) throw IOException(changed)
        if (!_loggedIn.value) throw IOException(changed)
        val r = block()
        if (generation != gen) throw IOException(changed)
        return r
    }

    private fun sameConnection(op: CalOp): Boolean = kotlinx.atomicfu.locks.synchronized(calLock) { generation == op.generation && transport === op.transport }

    /**
     * QB、改密碼的送出口：只送到 [op] 綁定的那條連線（同 [sendCal]，但不看調校授權）、過的是開始時那個閘門 [g]。
     * 連線換了（斷線重連、換平台）就不送，丟 [IOException]——檢查兩次：過閘門前，和傳輸確定要寫進 socket 的前一刻（[onDelivering] 在那之後才叫）。
     * [secret]＝true（QB 的燒錄幀：進 bootloader 的金鑰、種子、韌體內容）：不通知任何 listener——診斷頁的近期幀、錄製、同步都看不到。
     */
    private suspend fun sendBound(f: Frame, op: CalOp, g: WriteGate, secret: Boolean = false, onDelivering: () -> Unit = {}) = sendLock.withLock {
        // 拿著 calLock 呼叫
        fun same() { if (generation != op.generation || transport !== op.transport) throw IOException("the ECU connection changed") }
        kotlinx.atomicfu.locks.synchronized(calLock) { same(); g.check(f) }
        op.transport.send(f.encode()) {
            kotlinx.atomicfu.locks.synchronized(calLock) { same() }
            onDelivering()
        }
        stats.txFrames++
        if (secret) return@withLock
        val ts = nanoTime()
        val logged = ShareExport.redactSecrets(f) // 錄製／同步不保存密碼
        listeners.forEach { it.onFrame(ts, RxRaw.DIR_TX, logged) }
    }

    private fun revokeCalibration(why: String) = kotlinx.atomicfu.locks.synchronized(calLock) { revokeLocked(why) }

    private fun revokeLocked(why: String) {
        val was = calibrationObjects != null
        calibrationObjects = null
        calibrationCommands = null
        calibrationVersion++
        gate.calibration = null
        gate.commands = null
        if (was) event("Calibration writes off ($why)")
    }

    val calibrationEnabled: Boolean get() = calibrationObjects != null

    /** [SdoPort]：讀一個物件（同 [readObject]），失敗丟例外。 */
    override suspend fun read(index: Int, sub: Int, block: Boolean): ByteArray =
        readObject(index, sub, block).getOrThrow().first

    /**
     * [SdoPort]：寫一個物件（SDO download）。4 bytes 以內 expedited，其餘區塊寫入（[SdoDownload]，同 XTune、同 XB）。
     * 只在調校模式、物件在准寫清單裡才送；每一幀照樣過 [WriteGate]。ECU abort 丟 [SdoAbortException]，逾時丟 [IOException]。
     * 不自動讀回；要確認就再 [read]（xb-link 的 LiveTuning 會讀回）。
     */
    override suspend fun write(index: Int, sub: Int, data: ByteArray): Unit = write(index, sub, data) {}

    /**
     * [beforeFirstFrame]：開始幀過了授權、閘門、連線檢查之後交給傳輸層，由它在確定要寫進 socket 的前一刻叫（[Transport.send] 的交付前回呼）——
     * RPC 鎖、送幀鎖都等過了，切到 I/O 執行緒之後。丟例外＝不送（一個幀都沒送，也不送結束區塊寫入的 abort），例外原樣往外丟。
     */
    override suspend fun write(index: Int, sub: Int, data: ByteArray, beforeFirstFrame: () -> Unit): Unit = rpcLock.withLock {
        val op = captureCal() ?: throw if (transport == null) IOException("not connected") else WriteGate.Refused("calibration writes are off")
        val allowed = calibrationObjects ?: throw WriteGate.Refused("calibration writes are off")
        if (index !in allowed) throw WriteGate.Refused("object 0x${index.hex(4)} is not in the calibration set")
        val gateNow = gate
        val dl = SdoDownload(rpc.rpcId, index, sub, data)
        drainReplies()
        var finished = false
        // 開始幀交給傳輸了（呼叫端的最後確認過了之後才記）：沒交出去就沒有要結束的傳輸
        var started = false
        try {
            sendCal(dl.start(), op, onDelivered = { beforeFirstFrame(); started = true })
            while (true) {
                val f = awaitReply(timing.calWriteTimeoutMs) { it.canId == CanId.rpcReply(node) }
                if (f == null) {
                    event("Write 0x${index.hex(4)}/$sub: no reply")
                    throw IOException("write 0x${index.hex(4)}/$sub: no reply in ${timing.calWriteTimeoutMs} ms")
                }
                when (val st = dl.onReply(f)) {
                    is SdoDownload.Step.Send -> { gateNow.blockAcknowledged(); st.frames.forEach { sendCal(it, op) } }
                    SdoDownload.Step.Wait -> Unit
                    SdoDownload.Step.Done -> { finished = true; event("Write 0x${index.hex(4)}/$sub: ${data.size} B"); return@withLock }
                    is SdoDownload.Step.Failed -> {
                        finished = st.abort != null // ECU 自己 abort 的：交易已經結束
                        event("Write 0x${index.hex(4)}/$sub failed: ${st.reason}")
                        throw st.abort?.let { SdoAbortException(it) } ?: IOException("write 0x${index.hex(4)}/$sub: ${st.reason}")
                    }
                }
            }
        } finally {
            // 區塊寫入沒正常結束（逾時、取消、協定錯）：先送 abort 讓 ECU 結束這筆交易；送不出去就斷線，
            // 重連後一切重來（調校授權也會收回）
            // 結束幀送出後閘門已不算「進行中」，但 ECU 的最後確認還沒到也算沒結束
            // 只動這筆交易綁定的那條連線，不碰換上來的新連線
            // 開始幀沒交給傳輸（交付前被否決、被閘門擋下、排隊時被取消、連線換了）：ECU 那邊沒有這筆交易，不送 abort
            if (started && !finished && !dl.expedited) withContext(NonCancellable) {
                runCatching { sendCal(Sdo.abortFrame(rpc.rpcId, index, sub, 0x05040000L), op, cleanup = true) }
                    .onFailure { event("Abort not sent after an unfinished block write; dropping the connection"); runCatching { op.transport.close() } }
            }
            gateNow.endBlock()
        }
    }

    /**
     * 功能專頁的命令：送一個組好的 SDO expedited 寫入幀（8 bytes，見 xb-tune CalCommands.sdoFrame），等 0x60 或 abort。
     * 只在調校模式、幀在命令清單裡才送（[WriteGate]）。回 null＝ECU 收下，否則原因。不重送。
     * 送出前就被拒（沒連線、調校模式關著、不在命令清單、閘門擋下）也回原因；要分辨「確定沒送」用 [calCommandOrNotSent]。
     */
    suspend fun calCommand(data: ByteArray): String? = try { calCommandOrNotSent(data) } catch (e: CalCommandNotSent) { e.message }

    /** [calCommandOrNotSent] 在送出前就拒絕：命令確定沒送出，ECU 沒動。 */
    class CalCommandNotSent(reason: String) : IllegalStateException(reason)

    /**
     * 同 [calCommand]，但送出前的拒絕丟 [CalCommandNotSent]；回傳（null 或原因）一律表示命令已交給傳輸。
     * [onDelivered] 在命令交給傳輸的那一刻叫：在那之前結束的（任何例外、被取消）都表示命令確定沒送。
     * 「命令＋重讀」（清除學習值）用：確定沒送就不重讀、不丟掉待送的修改。
     */
    suspend fun calCommandOrNotSent(data: ByteArray, onDelivered: () -> Unit = {}): String? = rpcLock.withLock {
        val op = captureCal() ?: throw CalCommandNotSent(if (transport == null) "not connected" else "calibration writes are off")
        val f = Frame(rpc.rpcId, data)
        if (!gate.allows(f)) throw CalCommandNotSent("command not allowed")
        when (val r = try { sendWriteLocked(f, op, onDelivered) } catch (e: WriteGate.Refused) { throw CalCommandNotSent("command not allowed") }) {
            WriteResult.Ack -> null.also { event("Cal command ${data.hexLower()}: ACK") }
            is WriteResult.Aborted -> r.abort.toString().also { event("Cal command ${data.hexLower()}: $it") }
            is WriteResult.Error -> r.reason.also { event("Cal command ${data.hexLower()}: $it") }
            is WriteResult.Unverified -> "not verified"
            is WriteResult.Conflict -> "conflict"
        }
    }

    /**
     * 功能專頁的廠商訊框（ECU 燈效 0x689、每缸 AFR 0x680 `62`）：過閘門後送出，[reply]≠null 就收 [count] 筆該 CAN id、
     * 符合 [match] 的回應（收齊回傳；逾時丟例外）。
     */
    suspend fun calRaw(canId: Int, data: ByteArray, reply: Int?, count: Int, timeoutMs: Long, match: (ByteArray) -> Boolean): List<ByteArray> = rpcLock.withLock {
        val op = captureCal() ?: throw if (transport == null) IOException("not connected") else WriteGate.Refused("calibration writes are off")
        val f = Frame(canId, data)
        if (!gate.allows(f)) throw WriteGate.Refused("frame 0x${canId.hex(3)} ${data.hexLower()} not allowed")
        drainReplies()
        sendCal(f, op)
        if (reply == null) return@withLock emptyList()
        val out = ArrayList<ByteArray>()
        withTimeoutOrNull(timeoutMs) { while (out.size < count) (replies.receiveCatching().getOrNull() ?: break).let { if (it.canId == reply && match(it.data)) out += it.data } }
        if (out.size < count) throw IOException("0x${canId.hex(3)}: ${out.size}/$count replies in $timeoutMs ms")
        out
    }

    /**
     * 有一筆金鑰操作（改密碼、或登入）沒等到回覆的那條 TCP 連線；null＝沒有。記的是傳輸本身，不是 [generation]：同一條 TCP 上世代也會變
     * （晚到的平台心跳），遲到的回覆還是會從這條 TCP 進來。改密碼沒回覆的，那條連線在 [changePassword] 裡就被關掉了，之後重連的是新的 TCP；
     * 登入沒回覆的不主動關（照原本的重新武裝與重連節奏），但那條 TCP 上不再改密碼。
     */
    @Volatile private var passwordUncertainOn: Transport? = null

    /** [changePassword] 的結果。 */
    sealed interface PasswordChange {
        /** ECU 回了成功：新密碼生效，之後重連用它登入。 */
        data object Changed : PasswordChange
        /** 確定沒改：這一幀沒送出去，或 ECU 明確回了拒絕。 */
        class NotChanged(val reason: String) : PasswordChange
        /** 這一幀交給連線了，但沒等到這條連線上的回覆：ECU 可能已經改了、也可能沒有。不重送；之後登入仍用舊密碼。 */
        class Unknown(val reason: String) : PasswordChange
    }

    /**
     * 改調校密碼（XTune 設定頁「調校密碼」同一個指令，見 [Rpc.changePassword]）。只在已登入時送；寫入閘門只放這一幀一次。不重送。
     * [expectGeneration]：使用者開確認框時的連線代號（[generation]）——之後斷過線、換了 ECU 就不送（[PasswordChange.NotChanged]）。
     * 這一幀只送到開始時那條連線，回覆也只認那條連線上的。
     *
     * 忘了新密碼只能整顆 QB 燒錄回預設 888888。呼叫端送出前要讓使用者確認這兩點。
     */
    suspend fun changePassword(old: Int, new: Int, expectGeneration: Long? = null): PasswordChange = rpcLock.withLock {
        // 這條 TCP 上一次改密碼沒等到回覆（[PasswordChange.Unknown]）：那個回覆可能晚到，回覆裡只有狀態、分不出是哪一次的——
        // 再送一次的話，晚到的「成功」會被當成這一次的。那條連線已經被關掉、正在重連；重連好（新的 TCP、重新登入）才能再改。
        // 比登入狀態先看：那條連線在 [PasswordChange.Unknown] 之後已經不算登入，原因要講這一個
        val now = kotlinx.atomicfu.locks.synchronized(calLock) { transport }
        if (now != null && passwordUncertainOn === now)
            return@withLock PasswordChange.NotChanged("an earlier login or password change on this connection got no reply; disconnect and connect again first")
        val op = when (val b = bindNow(expectGeneration)) { is CalOp -> b; else -> return@withLock PasswordChange.NotChanged(b as String) }
        val f = try { rpc.changePassword(old, new) } catch (e: IllegalArgumentException) { return@withLock PasswordChange.NotChanged("the password must be 6 digits") }
        val g = gate
        // 交給傳輸了（確定要寫進 socket）：在那之前結束的都是確定沒送
        var delivered = false
        g.allowPasswordChange(f)
        val result: PasswordChange = try {
            drainReplies()
            sendBound(f, op, g) { delivered = true }
            val status = awaitReply(timing.passwordReplyMs) { Rpc.keyReplyStatus(it) != null }?.let(Rpc::keyReplyStatus)
            when {
                // 等回覆的時候連線換了：收到的（或沒收到）不是那條連線的回覆
                !sameConnection(op) -> PasswordChange.Unknown("the ECU connection changed before the reply")
                status == null -> PasswordChange.Unknown("no reply")
                status == 0 -> PasswordChange.Changed
                else -> PasswordChange.NotChanged("rejected (status $status)")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val why = if (e is WriteGate.Refused) "not allowed" else e.message ?: e::class.simpleName ?: "error"
            if (delivered) PasswordChange.Unknown(why) else PasswordChange.NotChanged("not sent: $why")
        } finally {
            g.revokePasswordChange()
        }
        if (result == PasswordChange.Changed) password = new
        if (result is PasswordChange.Unknown) {
            // 不確定的回覆之後，這條 TCP 不再用：關掉它、讓連線迴圈重連。遲到的回覆只會到這條舊的 TCP，
            // 不會被重新武裝的登入、或下一次改密碼當成自己的回覆（三者的回覆長得一樣）。重連後用舊密碼登入，登不進去使用者就知道已經改了
            passwordUncertainOn = op.transport
            // 關線之後到連線迴圈發現、開始重連之前也不算登入：這段時間發起的操作直接被擋下，不會送到已經關掉的連線
            // （登入成功只在 [rpcLock] 裡設，這裡拿著它：不會清到新連線的登入）
            _loggedIn.value = false
            runCatching { op.transport.close() }
        }
        event("Tuning password change: " + when (result) {
            PasswordChange.Changed -> "ok"
            is PasswordChange.NotChanged -> result.reason
            is PasswordChange.Unknown -> "sent, result unknown (${result.reason})"
        })
        result
    }

    /**
     * 讀 ECU 的 IO 設定（XTune 任務 17「ReadbackIOConfig」，同 XB 的 EcuLink.readIoConfig）：0x680 `{3C}` → `{3D,00,_,_,長度BE16,總和BE16}`；
     * 再依序 `{3E,seq}` → `{3F,01,seq,區塊數,4B}`＋`{3F,n,6B}…`（一區塊 64 bytes），收滿長度後核對總和。
     * 用版型做新調校檔時寫進檔頭的 IO_Config。唯讀，不改 ECU；只在已登入時送。讀不到或總和不對丟例外。
     */
    suspend fun readIoConfig(): ByteArray = rpcLock.withLock {
        if (transport == null) throw IOException("not connected")
        check(_loggedIn.value) { "not logged in" }
        fun sys(vararg b: Int) = Frame(CanId.SYS, ByteArray(b.size) { b[it].toByte() })
        suspend fun reply(first: Int, match: (Frame) -> Boolean = { true }): Frame =
            awaitReply(timing.passwordReplyMs) { it.canId == CanId.LOGIN_REPLY && it.dlc >= 2 && it.u8(0) == first && match(it) }
                ?: throw IOException("IO config: no reply")
        drainReplies()
        send(sys(0x3C))
        val h = reply(0x3D)
        check(h.dlc >= 8 && h.u8(1) == 0) { "IO config refused" }
        val length = (h.u8(4) shl 8) or h.u8(5)
        val sum = (h.u8(6) shl 8) or h.u8(7)
        check(length in 1..MAX_IO_CONFIG) { "IO config length $length" }
        val out = ArrayList<Byte>(length + 64)
        var seq = 0
        while (out.size < length) {
            check(seq < 256) { "IO config: too many blocks" }
            send(sys(0x3E, seq))
            val first = reply(0x3F)
            check(first.dlc >= 3 && first.u8(1) != 0) { "IO config error ${if (first.dlc >= 3) first.u8(2) else -1}" }
            check(first.u8(1) == 1 && first.u8(2) == seq && first.dlc == 8) { "IO config: unexpected block header" }
            val want = first.u8(3) * 64
            check(want in 4..MAX_IO_CONFIG) { "IO config: bad block size" }
            for (i in 4 until 8) out += first.data[i]
            var got = 4
            var n = 2
            while (got < want) {
                val f = reply(0x3F) { it.u8(1) == n }
                for (i in 2 until f.dlc) out += f.data[i]
                got += f.dlc - 2; n++
            }
            seq++
        }
        val bytes = ByteArray(length) { out[it] }
        val check = bytes.fold(0) { a, b -> (a + (b.toInt() and 0xFF)) and 0xFFFF }
        check(check == sum) { "IO config checksum mismatch" }
        event("IO config: $length bytes")
        bytes
    }

    /**
     * QB 整顆燒錄（實驗功能）的一組系統幀：依序送 [frames]（0x680），等第一個符合 [isReply] 的 0x6A0 回覆，[accepted] 才往下。
     * 計畫怎麼組、回覆怎麼判在 xb-link 的 QuickBurn（XB 用同一份），這裡只負責照順序送、照規則等。
     */
    class SysGroup(val label: String, val frames: List<ByteArray>, val timeoutMs: Long,
                   val isReply: (Frame) -> Boolean, val accepted: (Frame) -> Boolean, val settleMs: Long = 0)

    /** ECU 回報的長度與總和（IO：`{3C}`；校正：`{38,C,長度}`）。 */
    class DataHeader(val size: Int, val checksum: Int)

    /** [quickBurn] 做完了：ECU 回報的 [io] 與 [cal]；[generation]＝燒錄那條連線現在的代號（已經不是那條連線就是 -1，跟哪一條都不符）。 */
    class QbDone(val io: DataHeader, val cal: DataHeader, val generation: Long)

    /** QB 進行中：監看迴圈不重新武裝、不判斷斷線（ECU 在 bootloader 裡不廣播），心跳照送（同 XB）。 */
    @Volatile private var holding = false

    /** [quickBurn] 一幀都沒送就結束（沒連線、連線換了、開始前被否決）：ECU 沒動。 */
    class QbNotStarted(reason: String) : IOException(reason)

    /**
     * QB 整顆燒錄：先收回調校授權，寫入閘門只放 [groups] 全部的幀、照順序、各一次（[WriteGate.allowSystemSequence]），
     * 每組等 ECU 確認才往下；沒回覆或被拒就停（已送出的不會復原，ECU 可能停在 bootloader，要再燒一次）。
     * 燒完等 ECU 用新內容開機，在同一條線上讀回 IO 與校正（[cCode]、[calLength]）的長度與總和交給呼叫端核對。
     * 之後調校密碼是出廠的 888888：重新武裝改用它登入。只在已登入時開始。期間其他讀寫都停。
     *
     * **整份燒錄綁定開始時那條連線**：[expectGeneration]≠null 時要等於目前的連線代號（準備計畫時的那條連線；之後斷過線、換了 ECU 就不開始）。
     * 開始之後每一幀只送到那條連線（[sendBound]），每組的回覆收到之後也再確認還是那條連線；中途斷線重連，剩下的幀不會送到新連線上，
     * 丟例外（韌體燒完、ECU 自己重開機時連線不會斷，那不算換連線；重開之後不另外確認 ECU 的身分）。
     * [beforeFirstFrame]：第一幀確定要寫進 socket 的前一刻叫（可能在 I/O 執行緒）；丟例外＝不開始。
     * 一幀都沒送就結束的丟 [QbNotStarted]，這時連線狀態不動。
     */
    suspend fun quickBurn(groups: List<SysGroup>, cCode: Int, calLength: Int, paceMs: Long = 4, expectGeneration: Long? = null,
                          beforeFirstFrame: () -> Unit = {},
                          progress: (Int, Int) -> Unit = { _, _ -> }): QbDone = rpcLock.withLock {
        require(groups.isNotEmpty() && groups.all { it.frames.isNotEmpty() }) { "empty QB plan" }
        val op = when (val b = bindNow(expectGeneration)) { is CalOp -> b; else -> throw QbNotStarted(b as String) }
        revokeCalibration("QB")
        val g = gate
        g.allowSystemSequence(groups.flatMap { it.frames })
        holding = true
        // 第一幀交給傳輸了：在那之前結束的都是一幀都沒送
        var started = false
        var after: Long? = null
        // 寫入卡住（對端不收、送出緩衝滿了）由傳輸層的寫入期限處理（JVM 的 TcpTransport、iOS 的 SO_SNDTIMEO）：超過期限就關線，
        // 卡住的那一幀丟例外，燒錄以失敗結束——燒錄中監看迴圈不判斷斷線（[holding]），不能靠它
        val (io, cal) = try {
            event("QB start: ${groups.size} groups, ${groups.sumOf { it.frames.size }} frames")
            for ((i, grp) in groups.withIndex()) {
                val at = "${grp.label} (group ${i + 1}/${groups.size})"
                drainReplies()
                for (d in grp.frames) {
                    try {
                        if (started) sendBound(Frame(CanId.SYS, d), op, g, secret = true)
                        else sendBound(Frame(CanId.SYS, d), op, g, secret = true) { beforeFirstFrame(); started = true }
                    } catch (e: CancellationException) { throw e
                    } catch (e: Exception) { throw IOException("QB stopped at $at: ${e.message ?: e::class.simpleName}") }
                    if (paceMs > 0) delay(paceMs)
                }
                val r = awaitReply(grp.timeoutMs) { grp.isReply(it) }
                // 等回覆的時候連線換了：收到的不是那顆 ECU 的回覆，不往下送
                if (!sameConnection(op)) throw IOException("QB stopped at $at: the ECU connection changed")
                r ?: throw IOException("No reply to $at")
                if (!grp.accepted(r)) throw IOException("The ECU refused $at: ${r.data.hexLower()}")
                progress(i + 1, groups.size)
                if (grp.settleMs > 0) delay(grp.settleMs)
            }
            g.revokeSystemSequence()
            password = DEFAULT_PASSWORD_AFTER_QB
            event("QB: ${groups.size} groups acknowledged")
            delay(1500)
            header(byteArrayOf(0x3C), 0x3D, op, g) to
                header(byteArrayOf(0x38, (cCode ushr 8).toByte(), cCode.toByte(), (calLength ushr 8).toByte(), calLength.toByte()), 0x39, op, g)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!started) throw QbNotStarted(e.message ?: e::class.simpleName ?: "error")
            throw e
        } finally {
            g.revokeSystemSequence()
            holding = false
            // 送過東西：ECU 換了內容重新開機（或停在 bootloader），登入狀態沒了，監看迴圈會重新武裝、重新登入；調校要重新讀回。
            // 一幀都沒送就不動連線狀態
            if (started) {
                _loggedIn.value = false
                after = newGeneration("QB", from = op)
            }
        }
        QbDone(io, cal, after ?: -1L)
    }

    private suspend fun header(request: ByteArray, reply: Int, op: CalOp, g: WriteGate): DataHeader {
        drainReplies()
        sendBound(Frame(CanId.SYS, request), op, g)
        val r = awaitReply(timing.passwordReplyMs) { it.canId == CanId.LOGIN_REPLY && it.dlc >= 8 && it.u8(0) == reply }
        if (!sameConnection(op)) throw IOException("the ECU connection changed")
        r ?: throw IOException("No reply to 0x${request[0].toInt().and(0xFF).hex(2)}")
        check(r.u8(1) == 0) { "Header request refused: ${r.data.hexLower()}" }
        return DataHeader((r.u8(4) shl 8) or r.u8(5), (r.u8(6) shl 8) or r.u8(7))
    }

    private fun drainReplies(): List<Frame> = buildList { while (true) add(replies.tryReceive().getOrNull() ?: break) }

    /** 等第一個符合條件的回應幀；逾時、或這條連線作廢了（[dropSwappedEcu]）回 null。 */
    private suspend fun awaitReply(timeoutMs: Long, match: (Frame) -> Boolean): Frame? =
        withTimeoutOrNull(timeoutMs) {
            var hit: Frame? = null
            while (hit == null) (replies.receiveCatching().getOrNull() ?: break).let { if (match(it)) hit = it }
            hit
        }

    private suspend fun sendAwaitAck(f: Frame): Boolean {
        val addr = f.u8(1) or (f.u8(2) shl 8)
        val sub = f.u8(3)
        val seen = mutableListOf<Frame>()
        repeat(timing.ackRetries + 1) {
            drainReplies()
            send(f)
            val ack = awaitReply(timing.ackTimeoutMs) {
                val r = RpcReply.classify(it)
                (r is RpcReply.WriteAck && r.addr == addr && r.sub == sub).also { ok -> if (!ok && seen.size < 4) seen += it }
            }
            if (ack != null) return true
        }
        // 診斷：前幾次漏 ACK 時記下收到了什麼（沒收到也記）
        if (stats.ackMisses < 3) event("No ACK ${addr.hex(4)}/$sub sent ${f.data.hexLower()} | got " +
            if (seen.isEmpty()) "none" else seen.joinToString(" ") { "${it.canId.hex(3)}:${it.data.hexLower()}" })
        stats.ackMisses++
        return false
    }

    /** 武裝廣播。回傳是否在時限內收到完整一輪。 */
    private suspend fun arm(withTable: Boolean): Boolean = rpcLock.withLock { armLocked(withTable) }

    private suspend fun armLocked(withTable: Boolean): Boolean {
        streaming = false
        _loggedIn.value = false
        _state.value = SessionState.Arming("handshake")
        send(rpc.sessionOpen()); delay(timing.sessionOpenMs)
        for (f in rpc.handshake()) { send(f); delay(timing.stepMs) }
        val hs = drainReplies()
        if (hs.isNotEmpty()) event("Handshake reply ${hs.size} frames: " + hs.take(6).joinToString(" | ") { "${it.canId.hex(3)}:${it.data.hexLower()}" })

        val pw = password
        if (pw != null) {
            _state.value = SessionState.Arming("login")
            send(rpc.login(pw))
            // 只認登入的回覆（0x6A0 `{89,狀態}`）：同一個通道上別的回覆不能當成登入成功（同 XB 的 EcuLink.connect）
            val reply = awaitReply(600) { Rpc.keyReplyStatus(it) != null }
            stats.lastLogin = when (val status = reply?.let(Rpc::keyReplyStatus)) {
                null -> LOGIN_NO_REPLY
                0 -> "ok"
                else -> "rejected (status $status)"
            }
            // 等回覆的期間換了一顆 ECU：晚到的成功是舊那一顆的，不算登入
            kotlinx.atomicfu.locks.synchronized(calLock) { _loggedIn.value = stats.lastLogin == "ok" && transport != null }
            event("Login: ${stats.lastLogin}")
            // ECU 連登入都不回時寫表只會 78×3 次逾時（實車多卡約 70 s），直接判失敗交給重連邏輯。
            // 廣播要是早就在跑（重連後、握手途中已收到一輪），onRound 不會再設狀態，這裡不收尾就會卡在 Arming
            //（實車：畫面顯示「連線中」，資料照跑）。
            if (reply == null) {
                // 這條 TCP 上有一筆登入沒等到回覆：它的回覆可能晚到，而登入與改密碼的回覆長得一樣。
                // 之後在這條 TCP 上不改密碼（[changePassword]）——晚到的登入成功會被當成改密碼成功。重新連線（新的 TCP）之後才行
                passwordUncertainOn = transport
                if (streaming) _state.value = SessionState.Streaming
                return false
            }
        }
        if (timing.sendNmtStart) { send(rpc.nmtStart()); delay(timing.stepMs) }

        if (withTable) {
            _state.value = SessionState.Arming("channel table ${table.entries.size} ch")
            var miss = 0
            for (f in table.writeSequence(rpc)) if (!sendAwaitAck(f)) miss++
            event("Channel table written: ${table.entries.size} ch, ${table.payloadLength} B/round, no ACK $miss")
        } else {
            _state.value = SessionState.Arming("resend startmon")
            sendAwaitAck(rpc.monitorStart())
        }

        val before = stats.rounds
        val got = withTimeoutOrNull(timing.firstRoundTimeoutMs) {
            while (stats.rounds == before) delay(50)
            true
        } ?: false
        // ECU 本來就在廣播時，第一輪會在握手途中就到，onRound 先設了 Streaming 又被後面的 Arming 蓋掉，
        // 而 streaming 旗標已是 true 不會再設一次 → 畫面卡「連線中」但資料在跑。收到就明確收尾成 Streaming。
        if (got) { streaming = true; _state.value = SessionState.Streaming }
        // 讀不到（被拒、逾時）就保留同一條連線上次讀到的值；從沒讀到過的不在表裡，畫面自己退回看即時通道
        if (got && _loggedIn.value) for (fn in dashSwitches) if (gate.dashVerified(rpc.dashIndex(fn))) {
            readObjectLocked(rpc.dashIndex(fn), 0, block = false, timeoutMs = 600).getOrNull()?.first?.firstOrNull()?.let { noteSwitch(fn, it.toInt() and 0xFF) }
        }
        if (!got) {
            _state.value = SessionState.NoBroadcast(
                "ECU is not streaming yet; retrying in ${timing.rearmIntervalMs / 1000} s. Make sure the ignition is on."
            )
            event("No complete broadcast within ${timing.firstRoundTimeoutMs} ms after arming")
        }
        return got
    }
}

internal fun loginStatus(loggedIn: Boolean, last: String?): String = when {
    loggedIn -> "ok"
    last == null -> "-"
    last == "ok" -> "not logged in (last login: ok)"
    else -> last
}
