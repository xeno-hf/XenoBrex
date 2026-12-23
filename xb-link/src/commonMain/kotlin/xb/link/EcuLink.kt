package xb.link

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.coroutineContext
import rx.protocol.ChannelTable
import rx.protocol.CanId
import rx.protocol.EcuPlatform
import rx.protocol.Frame
import rx.protocol.FrameParser
import rx.protocol.IOException
import rx.protocol.Rpc
import rx.protocol.RpcReply
import rx.protocol.Sdo
import rx.protocol.SdoDownload
import rx.protocol.SdoPort
import rx.protocol.SdoUpload
import rx.protocol.hex
import rx.protocol.hexLower

/** 位元組管線（TCP 6666）。 */
interface Transport {
    suspend fun send(bytes: ByteArray)
    /**
     * 同 [send]，但在**確定要交給系統送出**的前一刻叫 [onDelivering] 一次（已經拿到可用的連線、之後不會再因為排程或取消而跳過）。
     * 在那之前結束的（被取消、連線已關）都表示一個位元組都沒送，[onDelivering] 也不會被叫。
     * 要切執行緒才送的實作（例如 `withContext(Dispatchers.IO)`）必須在切過去之後、真正寫入之前才叫，所以 [onDelivering] 可能在 I/O 執行緒上執行
     * （只能做執行緒安全、不掛起的事，例如設 volatile 旗標）。
     * 預設實作先叫 [onDelivering] 再呼叫 [send]：只適用於 [send] 進去之後不掛起、不先檢查狀態就直接把位元組交出去的傳輸
     *。[send] 會切執行緒、排隊、或可能因為連線已關而一個位元組都不送的，**必須覆寫這個多載**。
     */
    suspend fun send(bytes: ByteArray, onDelivering: () -> Unit) { onDelivering(); send(bytes) }
    /** 收一塊資料；null＝對端關閉。 */
    suspend fun receive(): ByteArray?
    fun close()
}

/**
 * 一條連到 ECU 的線：握手、登入、讀寫物件字典與監控串流。
 * 登入 0x680{88 00 pw} 等 0x6A0 → NMT Start。之後每秒送 0x70A 心跳。
 * 平台從 ECU 心跳 0x700|node 判斷；RPC 走 0x600|node。
 * 每次讀寫都互斥。校正寫入只放行這次連線備份後授權的表；系統與監控幀各有白名單。
 */
/** IO 設定最多幾個位元組（官方約 1.8 KB）。 */
private const val MAX_IO_CONFIG = 8192

/** 還沒聽到 ECU 心跳時假設的 node（Mini X，同 ReX 的預設）。 */
private const val DEFAULT_NODE = 1

class EcuLink(
    private val transport: Transport,
    private val scope: CoroutineScope,
    private val timing: Timing = Timing(),
    private val log: (String) -> Unit = {},
) : SdoPort, WriteTransactions {
    data class Timing(
        val stepMs: Long = 80,
        val sessionOpenMs: Long = 200,
        val heartbeatMs: Long = 1000,
        val platformWaitMs: Long = 1500,
        val loginTimeoutMs: Long = 600,
        val replyTimeoutMs: Long = 1500,
    )

    /** 判斷到的 CANopen node（＝XTune deviceType）；還沒聽到心跳是 null。 */
    private val _node = MutableStateFlow<Int?>(null)
    val node: StateFlow<Int?> = _node
    val platform: EcuPlatform? get() = _node.value?.let { EcuPlatform.ofNode(it) }

    private val _loggedIn = MutableStateFlow(false)
    /** 登入旗標的可訂閱版（畫面、測試等它變）。判斷「現在是不是登入著」用 [isLoggedIn]。 */
    val loggedIn: StateFlow<Boolean> = _loggedIn

    /** 對端關閉或讀取出錯後變 false。 */
    private val _open = MutableStateFlow(true)
    val open: StateFlow<Boolean> = _open

    private val replies = Channel<Frame>(Channel.UNLIMITED)
    private val sendLock = Mutex()
    private val rpcLock = Mutex()
    private val operationLock = Mutex()
    private val trafficEpoch = MutableStateFlow(0L)
    private val amcActive = MutableStateFlow(false)
    private class Operation(val link: EcuLink) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Operation>
        var active = true
    }
    private data class Authorization(val generation: Long, val objects: Set<Int>, val complete: Boolean)
    private val authorization = MutableStateFlow<Authorization?>(null)
    private val epoch = MutableStateFlow(0L)
    private val revoked = MutableStateFlow<Set<Int>>(emptySet())
    val refusedCalibrationObjects: Set<Int> get() = revoked.value
    override val generation: Long get() = epoch.value
    /** 連線世代的可訂閱版：宿主用它發現「連線沒斷、但換了一顆 ECU」。 */
    val generations: StateFlow<Long> get() = epoch
    /** 登入成功時記下的連線世代（送出登入**之前**讀的）；-1＝沒登入過。 */
    private val loginEpoch = MutableStateFlow(-1L)
    /**
     * 現在登入著＝登入是在**現在這個世代**成功的。換了 ECU、斷線，世代一變登入就不算數——不靠清旗標與發布世代誰先誰後；
     * 等登入回覆的期間換了 ECU，晚到的成功回覆記的是舊世代，不會變成新世代的登入。
     */
    val isLoggedIn: Boolean get() = loginEpoch.value == epoch.value
    /**
     * 登入成功時的連線世代（沒登入過是 -1）。[connect] 回 ok 之後，宿主拿它當這次連線的基準：監看、初讀、備份、校正授權都比它
     * （不另外讀「現在的世代」——登入成功之後到讀的那一刻之間換了 ECU，會把換過的世代當成基準）。
     */
    val loginGeneration: Long get() = loginEpoch.value
    val calibrationEnabled: Boolean get() = authorization.value?.let {
        it.generation == generation && _open.value && isLoggedIn && _node.value != null
    } == true
    val wholeImageEnabled: Boolean get() = calibrationEnabled && authorization.value?.complete == true

    /** 呼叫端已持久保存並逐 byte 驗證備份後，才可授權這次連線的表。 */
    fun enableCalibration(objects: Set<Int>, completeSnapshot: Boolean = false, expectGeneration: Long = generation): Boolean {
        require(objects.isNotEmpty() && objects.all { it in EcuSync.TABLE_BASE until EcuSync.TABLE_BASE + 0x1000 }) { "only calibration table objects are allowed" }
        if (expectGeneration != generation || !_open.value || !isLoggedIn || _node.value == null) return false
        authorization.value = Authorization(expectGeneration, objects.toSet(), completeSnapshot)
        if (expectGeneration != generation || !_open.value || !isLoggedIn) { authorization.value = null; return false }
        return true
    }

    fun disableCalibration() { authorization.value = null }

    /** ECU 已拒絕的表在這次連線不再走列寫入；整包寫入也必須保留它的現值。 */
    fun revokeCalibrationObject(index: Int) {
        revoked.value = revoked.value + index
        authorization.value = authorization.value?.let { it.copy(objects = it.objects - index) }
    }

    /**
     * 寫入准入（App 設定；例如 iPad 背景時間用完、正在關程式就回原因）。每一筆寫入交易（[writeTransaction]）在**送出第一個寫入幀的那一刻**
     * （拿到送幀鎖之後、交給傳輸之前）讀一次：回非 null 就一幀都不送、丟 [WriteNotAdmittedException]；通過之後同一筆交易裡的寫入都不再檢查，
     * 做到它自己的邊界（不留只寫一半的表或整包）。排在操作鎖、RPC 鎖、送幀鎖後面等的交易，等到真的要送時才判斷。
     * 寫入幀＝校正列寫入、功能頁命令、廠商訊框、整包寫入、改密碼、QB、監控設定（停止串流除外）。讀取、握手、心跳不算。
     * 可能在任何執行緒呼叫，要執行緒安全。
     */
    var writeAdmission: () -> String? = { null }

    /**
     * 一筆寫入交易：第一個寫入幀送出前檢查一次准入（[granted]），之後同一筆交易都沿用。
     * 第一幀被拒（[refused]）之後，這筆交易裡的寫入幀一律不送、不再詢問准入（准入之後恢復也一樣）：
     * 交易要嘛整筆沒送，要嘛從第一幀起做到完，不會跳過前面的寫入、從中間開始。
     */
    private class WriteTxn(val link: EcuLink) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<WriteTxn>
        @kotlin.concurrent.Volatile var granted = false
        /** 被拒絕過（原因）；交易結束時還沒送出任何寫入幀，就把它往外丟。 */
        @kotlin.concurrent.Volatile var refused: String? = null
    }

    /**
     * 把 [block] 裡的寫入當成同一筆交易：第一個寫入幀送出前檢查 [writeAdmission]，通過之後都不再檢查。
     * 第一幀就被拒絕（一幀都沒送）時，即使 [block] 自己接住了例外，結束時仍丟 [WriteNotAdmittedException]，呼叫端一定知道「沒送」。
     * 已經在同一條連線的交易裡就直接併進去。
     */
    override suspend fun <T> writeTransaction(block: suspend () -> T): T {
        val cur = coroutineContext[WriteTxn]
        if (cur?.link === this) return block()
        val txn = WriteTxn(this)
        val r = withContext(txn) { block() }
        if (!txn.granted) txn.refused?.let { throw WriteNotAdmittedException(it) }
        return r
    }

    override fun heldOperation(context: CoroutineContext): CoroutineContext =
        context[Operation]?.takeIf { it.link === this && it.active } ?: EmptyCoroutineContext

    /** 整個操作共用一把鎖；整包寫入連同讀回驗證都要放在這裡。 */
    suspend fun <T> exclusive(block: suspend () -> T): T {
        val owner = coroutineContext[Operation]
        if (owner?.link === this && owner.active) return block()
        return operationLock.withLock {
            val token = Operation(this)
            try { withContext(token) { block() } } finally { token.active = false }
        }
    }

    private suspend fun <T> withRpc(block: suspend () -> T): T {
        val expected = trafficEpoch.value
        return exclusive {
            check(expected == trafficEpoch.value) { "operation superseded by whole-image write" }
            rpcLock.withLock { block() }
        }
    }

    /** 停止其他操作後，整包寫入與完整驗證共用同一把鎖。 */
    suspend fun <T> amcExclusive(block: suspend () -> T): T = exclusive {
        if (amcActive.value) return@exclusive block()
        amcActive.value = true
        trafficEpoch.value++
        try { block() } finally { trafficEpoch.value++; amcActive.value = false }
    }

    private fun requireCalibration(): Long {
        check(calibrationEnabled) { "calibration writes are off (a verified backup is required)" }
        return generation
    }

    /**
     * 連線換了（開線、斷線、心跳的 node 變了＝換了一顆 ECU，[newNode]）：收回校正授權，**最後**才發布新世代。
     * 換了 ECU 時 node 與 RPC 物件也在發布之前換好。順序的用意：別的執行緒讀到新世代的時候，node／rpc 一定已經是新的那一顆的——
     * 先記世代、再照 node 驗幀的呼叫端（[ackedWrite]）不會拿到「新世代＋舊 node 的幀」；記到舊世代的，幀在交付點比世代時被擋下
     * （[send] 的 sameConnection）。登入不靠順序：[isLoggedIn] 綁定登入時的世代，世代一發布就失效；[loggedIn] 這個旗標前後各清一次。
     */
    private fun invalidate(newNode: Int? = null) {
        disableCalibration()
        revoked.value = emptySet()
        _loggedIn.value = false
        if (newNode != null) { rpc = Rpc(newNode); _node.value = newNode }
        epoch.value = epoch.value + 1
        _loggedIn.value = false
    }
    private var reader: Job? = null
    private var heartbeat: Job? = null
    /** 目前 node 的 RPC 物件；收資料的協程在換了 ECU 時換掉它（[invalidate]），別的執行緒會讀。 */
    @kotlin.concurrent.Volatile private var rpc = Rpc(DEFAULT_NODE)

    private val parser = FrameParser { onRx(it) }
    val parserStats: FrameParser.Stats get() = parser.stats

    /** 監控串流（0x180|node）的每一幀交給它（[LiveMonitor] 用）。在收資料的協程裡呼叫，不要做重的事。 */
    var onBroadcast: ((Frame) -> Unit)? = null

    /** 目前 node 的 RPC 物件（頻道表、監控開關的幀用它組）。 */
    val rpcFrames: Rpc get() = rpc

    private fun onRx(f: Frame) {
        EcuPlatform.ofHeartbeat(f.canId)?.let { p ->
            val known = _node.value
            if (known == null && p.node == DEFAULT_NODE) {
                // 還沒聽過心跳時是照預設的 node 在握手、登入（[connect]：等不到心跳就當 Mini X）。第一個心跳就是預設的 node：這是**確認**，
                // 不是換了一顆 ECU——不換代，已經送出的握手與登入都還算數（晚到的第一個心跳不能讓合法的登入失敗）
                _node.value = p.node
                log("ECU: ${p.label} (node 0x${p.node.hex(2)})")
            } else if (known != p.node) {
                // 第一個心跳不是預設的 node（握手用錯了 node）、或 node 變了：換了一顆，換代
                invalidate(p.node)
                log("ECU: ${p.label} (node 0x${p.node.hex(2)})")
            }
            return
        }
        if (f.canId == CanId.HEARTBEAT_APP) return
        if (f.canId == CanId.broadcast(_node.value ?: 1)) { onBroadcast?.invoke(f); return }
        replies.trySend(f)
    }

    /**
     * 送一幀。[admit]＝這是寫入幀：在送幀鎖裡、交給傳輸之前檢查准入（交易的第一幀才檢查，見 [writeTransaction]；
     * 不在交易裡的寫入幀每次都檢查）。
     * [firstOf]：同樣在送幀鎖裡、准入通過之後、交給傳輸之前叫一次（只在這一幀）；回非 null＝不送，當成准入不准。
     * 呼叫端用它在「真的要送」的那一刻做最後確認或記下「已交給傳輸」（之後被取消也要當成可能送出）。
     * 第一幀（或不在交易裡的寫入幀）送之前發現校正連線換了，也算沒送（丟 [WriteNotAdmittedException]）；交易中途才發現的照舊是錯誤。
     * [onDelivering]：交給傳輸層，由它在確定要寫進 socket 的前一刻叫（見 [Transport.send]）；沒送成的（排程前被取消、連線已關）不會叫。
     * **交付點再確認一次**：上面的檢查在送幀鎖裡、交給傳輸之前；傳輸還要切到 I/O 執行緒才真的寫，這段期間准入可能變了
     * （iPad 背景時間用完、開始關程式）、校正連線可能換了。寫入幀一律在傳輸層的交付前回呼裡再看一次：校正連線還是同一條，
     * 交易的第一幀（或不在交易裡的寫入幀）再問一次 [writeAdmission]——不行就不送（同樣丟 [WriteNotAdmittedException]／連線換了的錯誤）。
     * 交易的「已准入」也在這一刻才記：第一幀沒走到交付就結束（被否決、排在切執行緒之前被取消、連線已關），這筆交易還是一幀都沒送，
     * 下一個寫入幀重新判斷。呼叫端自己帶第一幀條件的（[firstOf]：QB 把「確認」和「宣告開始」原子地做在那裡，宣告之後不能中斷）不再問第二次准入。
     * [sameConnection]：不走校正授權的寫入幀（改密碼、監控設定）綁定開始時的連線世代——排隊、等 I/O 的期間換了 ECU（心跳的 node 變了）、
     * 斷線重登，世代就變：不送（同校正連線換了的處理），兩個時點都看。
     */
    private suspend fun send(f: Frame, writeGeneration: Long? = null, admit: Boolean = writeGeneration != null, firstOf: (() -> String?)? = null,
                             onDelivering: (() -> Unit)? = null, sameConnection: Long? = null) {
        val txn = if (admit) coroutineContext[WriteTxn]?.takeIf { it.link === this } else null
        sendLock.withLock {
            val first = admit && txn?.granted != true
            fun refuse(why: String): Nothing { txn?.refused = why; throw WriteNotAdmittedException(why) }
            // 校正連線換了（斷線重登、換了 ECU、校正權限收回）：第一幀算沒送，交易中途才發現的是錯誤
            fun connectionChecked() {
                if (writeGeneration != null && !(calibrationEnabled && writeGeneration == generation)) {
                    val why = "calibration connection changed"
                    if (first) refuse(why) else throw IllegalStateException(why)
                }
                if (sameConnection != null && sameConnection != generation) {
                    val why = "ECU connection changed"
                    if (first) refuse(why) else throw IllegalStateException(why)
                }
            }
            // 第一幀已經被拒過的交易：後面的寫入幀一律不送（不重新詢問准入）
            if (first) txn?.refused?.let { refuse(it) }
            connectionChecked()
            if (first) writeAdmission()?.let { refuse(it) }
            firstOf?.invoke()?.let { refuse(it) }
            if (!admit && onDelivering == null) { transport.send(f.encode()); return@withLock }
            // 交付點（傳輸層確定要寫進 socket 的前一刻，可能在 I/O 執行緒上：只讀執行緒安全的狀態）
            transport.send(f.encode()) {
                if (admit) {
                    connectionChecked()
                    if (first && firstOf == null) writeAdmission()?.let { refuse(it) }
                }
                // 呼叫端的最後確認可以否決（丟例外＝不送，見 [write] 的 beforeFirstFrame）
                onDelivering?.invoke()
                if (first) txn?.granted = true
            }
        }
    }

    /**
     * 開線：握手、（有密碼就）登入、NMT Start。回傳登入結果文字（"ok"、"no reply"、"rejected (status n)"、"skipped"）。
     * 沒聽到 ECU 心跳就當 Mini X（node 1，ReX 的預設）。
     */
    suspend fun connect(password: Int?): String {
        check(_open.value && reader == null) { "connection already used" }
        invalidate()
        reader = scope.launch {
            try {
                while (true) {
                    val chunk = transport.receive() ?: break
                    parser.feed(chunk)
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                log("receive failed: ${e.message}")
            } finally {
                invalidate()
                _open.value = false
                heartbeat?.cancel()
            }
        }
        // 對端關閉（EOF）、讀取出錯或 close 之後 [_open] 變 false：心跳跟著停，不留在 scope 裡空轉（也不會擋住 scope 結束）
        heartbeat = scope.launch { while (_open.value) { runCatching { send(rpc.heartbeat()) }; delay(timing.heartbeatMs) } }
        withTimeoutOrNull(timing.platformWaitMs) { while (_node.value == null) delay(50) }
        if (_node.value == null) log("No ECU heartbeat yet; assuming node 0x01")

        return withRpc {
            send(rpc.sessionOpen()); delay(timing.sessionOpenMs)
            for (f in rpc.handshake()) { send(f); delay(timing.stepMs) }
            drain()
            val result = if (password == null) "skipped" else {
                // 登入綁定送出時的連線世代（登入走不帶 node 的系統通道，回覆認不出是哪一顆回的）：等回覆的期間換了 ECU（世代變了），
                // 晚到的成功回覆不算現在這一顆的登入
                val gen = generation
                send(rpc.login(password))
                // 只認登入的回覆（0x6A0 `{89,狀態}`，[Rpc.keyReplyStatus]）：同一個通道上別的回覆（第二個 byte 剛好是 0 的）不能當成登入成功
                val status = await(timing.loginTimeoutMs) { Rpc.keyReplyStatus(it) != null }?.let(Rpc::keyReplyStatus)
                when (status) {
                    null -> "no reply"
                    0 -> { loginEpoch.value = gen; if (isLoggedIn) "ok" else "ECU changed during login" }
                    else -> "rejected (status $status)"
                }
            }
            _loggedIn.value = result == "ok" && isLoggedIn
            log("Login: $result")
            send(rpc.nmtStart()); delay(timing.stepMs)
            // 回 ok 的那一刻登入還要算數：成功回覆之後、這裡結束之前換了 ECU，也不是登入成功
            if (result == "ok" && !isLoggedIn) "ECU changed during login" else result
        }
    }

    /**
     * 改調校密碼（XTune 設定頁「調校密碼」的同一個指令，見 [Rpc.changePassword]）。
     * 只在已登入、沒有整包寫入進行中時送；不重送。回 null＝ECU 回成功，否則原因。
     * 呼叫端送出前要讓使用者確認：忘了新密碼只能整顆 QB 燒錄回預設。
     * 這一幀確定交給傳輸之前就結束的失敗（連線已經斷了、寫入前出錯、被整包寫入取代）回「not sent: …」：ECU 一定沒改。
     * 交付之後的例外照樣往外丟，呼叫端要當成結果不明。
     */
    suspend fun changePassword(old: Int, new: Int): String? {
        var delivered = false
        return try { changePasswordNow(old, new) { delivered = true } } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException || delivered) throw e
            "not sent: ${e.message ?: e::class.simpleName}".also { log("Tuning password change: $it") }
        }
    }

    private suspend fun changePasswordNow(old: Int, new: Int, onDelivering: () -> Unit): String? = withRpc {
        // 先記下連線世代，再看登入狀態：之後換了 ECU 或重登（世代變了）就不送。先看登入再記世代的話，
        // 中間插進來的換 ECU 會讓舊的登入結果綁到新的世代上
        val gen = generation
        if (!_open.value) return@withRpc "not connected"
        if (!isLoggedIn) return@withRpc "not logged in"
        writeAdmission()?.let { return@withRpc it }
        if (amcActive.value) return@withRpc "a whole-image write is in progress"
        // 這條連線上一次改密碼沒等到回覆：那個回覆可能晚到，回覆裡只有狀態、分不出是哪一次的——再送一次的話，
        // 晚到的「成功」會被當成這一次的，存下 ECU 沒採用的密碼。要重新連線（重新登入就知道現在是哪個密碼）才能再改
        if (passwordUncertain) return@withRpc "an earlier password change on this connection got no reply; reconnect first"
        // 這一幀走不帶 node 的系統通道，不能靠 ECU 拒收：綁定上面記下的世代（[send] 的 sameConnection）
        val f = try { rpc.changePassword(old, new) } catch (e: IllegalArgumentException) { return@withRpc "the password must be 6 digits" }
        drain()
        // 從這一幀確定要寫進 socket 的那一刻（交付點）到拿到明確的回覆之前都算不確定；在那之前結束的（不准、連線換了、被取消）都是確定沒送
        try { send(f, admit = true, sameConnection = gen, onDelivering = { passwordUncertain = true; onDelivering() }) }
        catch (e: WriteNotAdmittedException) { return@withRpc e.message ?: "not admitted" }
        val status = await(timing.replyTimeoutMs) { Rpc.keyReplyStatus(it) != null }?.let(Rpc::keyReplyStatus)
        // 等回覆的期間世代變了（另一個 node 的心跳、重登）：這個回覆沒有帶 node，不能算是送出去那顆 ECU 的——
        // 結果不明（「成功」不採用、不存新密碼），不確定的旗標留著
        if (generation != gen) {
            log("Tuning password change: the ECU connection changed while waiting for the reply")
            return@withRpc "no reply (the ECU connection changed while waiting)"
        }
        val result = when (status) {
            null -> "no reply"
            0 -> null
            else -> "rejected (status $status)"
        }
        if (status != null) passwordUncertain = false
        log("Tuning password change: ${result ?: "ok"}")
        result
    }

    /** 這條連線（一個 [EcuLink] 就是一條 TCP）上有一次改密碼送出去了卻沒等到回覆（[changePassword]）。 */
    @kotlin.concurrent.Volatile private var passwordUncertain = false

    /**
     * 讀 ECU 的 IO 設定：0x680 `{3C}` → `{3D,00,_,_,長度BE16,總和BE16}`；
     * 再依序 `{3E,seq}` → `{3F,01,seq,區塊數,4B}`＋`{3F,n,6B}…`（一區塊 64 bytes），收滿長度後核對總和。
     * 存調校檔時寫進檔頭的 IO_Config。唯讀，不改 ECU。讀不到或總和不對丟例外。
     */
    suspend fun readIoConfig(): ByteArray = withRpc {
        check(_open.value) { "not connected" }
        check(isLoggedIn) { "not logged in" }
        fun sys(vararg b: Int) = Frame(CanId.SYS, ByteArray(b.size) { b[it].toByte() })
        fun reply(first: Int, match: (Frame) -> Boolean = { true }): suspend () -> Frame = {
            await(timing.replyTimeoutMs) { it.canId == CanId.LOGIN_REPLY && it.dlc >= 2 && it.u8(0) == first && match(it) }
                ?: throw IllegalStateException("IO config: no reply")
        }
        drain()
        send(sys(0x3C))
        val h = reply(0x3D)()
        check(h.dlc >= 8 && h.u8(1) == 0) { "IO config refused" }
        val length = (h.u8(4) shl 8) or h.u8(5)
        val sum = (h.u8(6) shl 8) or h.u8(7)
        check(length in 1..MAX_IO_CONFIG) { "IO config length $length" }
        val out = ArrayList<Byte>(length + 64)
        var seq = 0
        while (out.size < length) {
            check(seq < 256) { "IO config: too many blocks" }
            send(sys(0x3E, seq))
            val first = reply(0x3F)()
            check(first.dlc >= 3 && first.u8(1) != 0) { "IO config error ${if (first.dlc >= 3) first.u8(2) else -1}" }
            check(first.u8(1) == 1 && first.u8(2) == seq && first.dlc == 8) { "IO config: unexpected block header" }
            val want = first.u8(3) * 64
            check(want in 4..MAX_IO_CONFIG) { "IO config: bad block size" }
            for (i in 4 until 8) out += first.data[i]
            var got = 4
            var n = 2
            while (got < want) {
                val f = reply(0x3F) { it.u8(1) == n }()
                for (i in 2 until f.dlc) out += f.data[i]
                got += f.dlc - 2; n++
            }
            seq++
        }
        val bytes = ByteArray(length) { out[it] }
        val check = bytes.fold(0) { a, b -> (a + (b.toInt() and 0xFF)) and 0xFFFF }
        check(check == sum) { "IO config checksum mismatch" }
        log("IO config: $length bytes")
        bytes
    }

    /**
     * QB 整顆燒錄（實驗功能，[QuickBurn]）：依序送 [groups]，每組等 0x6A0 回覆、符合預期才往下。
     * 沒回覆或被拒就停下並丟 [QuickBurn.QbException]；已送出的不會復原（ECU 可能停在 bootloader，要再燒一次）。
     * 期間其他讀寫都停（跟整包寫入同一把鎖）。不需要登入：ECU 停在 bootloader 時也要能燒。
     * [boundary]＝第一幀的最後條件，在送幀鎖裡、准入通過之後、交給傳輸之前叫（回非 null＝一幀都不送，丟 [WriteNotAdmittedException]）；
     * 通過就接著叫 [onStart]（同一個時點，仍在送幀鎖裡）。呼叫端要在 [boundary] 裡原子地「確認＋宣告開始」，才不會跟收尾互相錯過。
     * **每一幀都綁定開始時的連線世代**（[send] 的 sameConnection，送幀鎖裡與交付點各看一次）：燒錄用的系統通道幀不帶 node、回覆也只認指令碼與段號，
     * 這條連線上換了一顆 ECU（心跳的 node 變了）之後，再送出去的資料、再收到的回覆都認不出是哪一顆的——所以世代一變就停，剩下的幀不送、
     * 之後才到的回覆不算數，丟 [QuickBurn.QbException]。第一幀之前就變了＝一幀都沒送（[WriteNotAdmittedException]）。
     * ECU 在 bootloader 裡不送心跳，重開之後用的還是同一個 node：正常的燒錄過程不會看到別的 node，不會被這項檢查中斷。
     * 停在一半的 ECU 留在 bootloader，要再整顆燒一次（同沒回覆、被拒時）。
     */
    suspend fun quickBurn(groups: List<QuickBurn.Group>, paceMs: Long = 4, progress: (Int, Int) -> Unit = { _, _ -> },
                          boundary: () -> String? = { null }, onStart: () -> Unit = {}) {
        amcExclusive { writeTransaction {
            rpcLock.withLock {
                // 這次燒錄的對象＝現在這個連線世代
                val gen = generation
                var started = false
                for ((i, g) in groups.withIndex()) {
                    check(_open.value) { "connection lost during QB at ${g.stage}/${g.kind} (group ${i + 1}/${groups.size})" }
                    fun swapped() = QuickBurn.QbException("The ECU on this connection changed during QB at ${g.stage}/${g.kind} (group ${i + 1}/${groups.size}); nothing more was sent")
                    drain()
                    for (d in g.frames) {
                        // 第一幀：拿到送幀鎖之後（排在心跳、其他送幀後面等的也算）、交給傳輸之前，才檢查准入與呼叫端的條件（[boundary]：
                        // 保活還在、提案仍屬於這條連線…）；通過就叫 [onStart]，從這裡開始不能中斷
                        if (!started) { started = true; send(Frame(CanId.SYS, d), admit = true, firstOf = { boundary() ?: run { onStart(); null } }, sameConnection = gen) }
                        else {
                            if (generation != gen) throw swapped()
                            try { send(Frame(CanId.SYS, d), admit = true, sameConnection = gen) }
                            catch (e: IllegalStateException) {
                                // 交付點發現世代變了（[send] 丟的是一般的錯誤）：講清楚是換了 ECU。取消、准入不准照原樣丟
                                if (e is kotlinx.coroutines.CancellationException || e is WriteNotAdmittedException || generation == gen) throw e
                                throw swapped()
                            }
                        }
                        if (paceMs > 0) delay(paceMs)
                    }
                    val r = await(g.timeoutMs) { QuickBurn.isReplyFor(g, it) }
                        ?: throw QuickBurn.QbException("No reply to ${g.stage}/${g.kind} (group ${i + 1}/${groups.size})")
                    // 等回覆的期間換了 ECU：這個回覆認不出是誰回的，不當成這一組被收下了
                    if (generation != gen) throw swapped()
                    if (!QuickBurn.accepted(g, r)) throw QuickBurn.QbException("The ECU refused ${g.stage}/${g.kind} (group ${i + 1}/${groups.size}): ${r.data.hexLower()}")
                    progress(i + 1, groups.size)
                    if (g.kind == QuickBurn.Kind.RESET) delay(200)
                }
                log("QB: ${groups.size} groups acknowledged")
            }
        } }
    }

    /**
     * [quickBurn] 之後，等 ECU 用新內容開機，在同一條線上讀回 IO 與校正（[cCode]、[calLength]）的長度與總和，
     * 交給 [QuickBurn.verdict] 判斷。
     */
    suspend fun quickBurnAndReadHeaders(groups: List<QuickBurn.Group>, cCode: Int, calLength: Int,
                                        paceMs: Long = 4, progress: (Int, Int) -> Unit = { _, _ -> }): Pair<DataHeader, DataHeader> {
        quickBurn(groups, paceMs, progress)
        delay(1500)
        return ioHeader() to calibrationHeader(cCode, calLength)
    }

    /**
     * IO 或校正在 ECU 上的長度與總和（檔頭），QB 之後核對用。唯讀。[sameConnection]：給了就要還是那個連線世代才讀
     * （QB 燒完的核對：換了 ECU 之後讀到的不是剛燒的那一顆的）。
     */
    class DataHeader(val size: Int, val checksum: Int)

    /** IO：`{3C}` → `{3D,00,_,_,長度BE16,總和BE16}`。 */
    suspend fun ioHeader(sameConnection: Long? = null): DataHeader = header(byteArrayOf(0x3C), 0x3D, sameConnection)

    /** 校正：`{38,C_BE16,長度BE16}` → `{39,00,_,_,長度BE16,總和BE16}`（同 TabReadAll 的開頭）。 */
    suspend fun calibrationHeader(cCode: Int, length: Int, sameConnection: Long? = null): DataHeader =
        header(byteArrayOf(0x38, (cCode ushr 8).toByte(), cCode.toByte(), (length ushr 8).toByte(), length.toByte()), 0x39, sameConnection)

    private suspend fun header(request: ByteArray, reply: Int, sameConnection: Long? = null): DataHeader = withRpc {
        check(_open.value) { "not connected" }
        check(sameConnection == null || sameConnection == generation) { "ECU connection changed" }
        drain()
        send(Frame(CanId.SYS, request))
        val r = await(timing.replyTimeoutMs) { it.canId == CanId.LOGIN_REPLY && it.dlc >= 8 && it.u8(0) == reply }
            ?: throw IllegalStateException("No reply to 0x${request[0].toInt().and(0xFF).hex(2)}")
        check(sameConnection == null || sameConnection == generation) { "ECU connection changed" }
        check(r.u8(1) == 0) { "Header request refused: ${r.data.hexLower()}" }
        DataHeader((r.u8(4) shl 8) or r.u8(5), (r.u8(6) shl 8) or r.u8(7))
    }

    suspend fun close() {
        invalidate()
        _open.value = false
        // 先關傳輸：卡在 send／receive 的心跳與讀取會被叫醒，之後的 join 才等得完
        transport.close()
        heartbeat?.cancelAndJoin(); heartbeat = null
        reader?.cancelAndJoin(); reader = null
        _open.value = false
        _loggedIn.value = false
    }

    private fun drain() { while (replies.tryReceive().isSuccess) { } }

    private suspend fun await(timeoutMs: Long, match: (Frame) -> Boolean): Frame? =
        withTimeoutOrNull(timeoutMs) {
            var hit: Frame? = null
            while (hit == null) replies.receive().let { if (match(it)) hit = it }
            hit
        }

    private fun replyId() = CanId.rpcReply(_node.value ?: 1)

    /**
     * 系統通道 0x680：依序送 [frames]（每幀間隔 [paceMs]），再等第一個符合 [match] 的 0x6A0 回應；逾時回 null。
     * AMC 校正寫入（[Amc]）用。跟 SDO 讀寫互斥。
     */
    internal suspend fun sysExchange(frames: List<Frame>, paceMs: Long, timeoutMs: Long, match: (Frame) -> Boolean): Frame? = withRpc {
        check(_open.value) { "not connected" }
        val gen = requireCalibration()
        check(wholeImageEnabled) { "whole-image writes require a complete verified backup" }
        check(amcActive.value) { "system writes require an exclusive whole-image operation" }
        require(amcFramesAllowed(frames)) { "system frames not allowed" }
        drain()
        for (f in frames) { send(f, gen); if (paceMs > 0) delay(paceMs) }
        await(timeoutMs) { it.canId == CanId.LOGIN_REPLY && match(it) }
    }

    /**
     * 送一個已經組好的 expedited 寫入（頻道表、監控開關），等 ECU 回 0x60；被 abort、逾時或准入不准（沒送）回 false。
     * 跟 SDO 讀寫互斥。做法同 ReX `Session.sendAwaitAck`（逾時重送 [retries] 次）。
     */
    internal suspend fun ackedWrite(f: Frame, retries: Int = 2): Boolean = withRpc {
        // 先記下連線世代，再照現在這顆 ECU 的 node 驗幀：之後換了 ECU（世代變了）就不送（停止串流不綁，照舊一律可以送）
        val gen = generation
        check(_open.value) { "not connected" }
        check(!amcActive.value) { "whole-image operation in progress" }
        require(f.flags == 0 && monitorFrameAllowed(f)) { "monitor frame not allowed" }
        val addr = f.u8(1) or (f.u8(2) shl 8)
        val sub = f.u8(3)
        // 停止串流是收尾的方向，一律可以送；其他監控設定（開始串流、頻道表）跟寫入一樣要准入
        val stopping = f.data.contentEquals(rpc.monitorStop().data)
        repeat(retries + 1) {
            drain()
            try { send(f, admit = !stopping, sameConnection = if (stopping) null else gen) } catch (e: WriteNotAdmittedException) {
                log("Monitor setting not sent: ${e.message}"); return@withRpc false
            }
            val r = await(timing.replyTimeoutMs) {
                it.canId == replyId() && when (val c = RpcReply.classify(it)) {
                    is RpcReply.WriteAck -> c.addr == addr && c.sub == sub
                    is RpcReply.Nack -> c.abort.index == addr && c.abort.sub == sub
                    else -> false
                }
            }
            if (r != null) return@withRpc RpcReply.classify(r) is RpcReply.WriteAck
        }
        false
    }

    /**
     * 功能專頁的命令（自動暖車、怠速調整、TPS 學習、噴嘴校正、保養資訊）：[data] 是 [xb.tune.CalCommands.sdoFrame] 組好的 8 bytes，
     * 不在 [xb.tune.CalCommands] 清單裡就不送。等 ECU 回 0x60；回 null＝收下，否則是原因（abort 原碼、逾時）。不重送。
     * 送出之前的任何拒絕（沒連線、不在清單、校正權限沒開或在排隊時被撤銷、准入不准、連線換了）：丟 [WriteNotAdmittedException]
     * ——命令確定沒送出，跟 ECU 的回答（回傳的原因）分得開。回傳字串一律表示命令已交給傳輸。
     * [onDelivered] 在命令交給傳輸的那一刻叫（見 [LiveTuning.commandThenRead] 的 deliver 版本）。
     */
    suspend fun calCommand(data: ByteArray, onDelivered: () -> Unit = {}): String? = withRpc {
        if (!_open.value) throw WriteNotAdmittedException("not connected")
        if (!xb.tune.CalCommands.frameAllowed(data)) throw WriteNotAdmittedException("command not allowed")
        if (!calibrationEnabled || amcActive.value) throw WriteNotAdmittedException("calibration writes are off")
        writeAdmission()?.let { throw WriteNotAdmittedException(it) }
        val gen = generation
        val f = Frame(rpc.rpcId, data)
        val addr = f.u8(1) or (f.u8(2) shl 8); val sub = f.u8(3)
        drain()
        // [onDelivered]：送幀鎖裡、准入通過之後，由傳輸層在確定要寫進 socket 的前一刻叫（命令從這一刻起算可能已送出；
        // 之前被取消——包括排在切到 I/O 執行緒之前——就是沒送）
        send(f, gen, onDelivering = onDelivered)
        val r = await(timing.replyTimeoutMs * 3) {
            it.canId == replyId() && when (val c = RpcReply.classify(it)) {
                is RpcReply.WriteAck -> c.addr == addr && c.sub == sub
                is RpcReply.Nack -> c.abort.index == addr && c.abort.sub == sub
                else -> false
            }
        } ?: return@withRpc "no reply"
        when (val c = RpcReply.classify(r)) { is RpcReply.WriteAck -> null; is RpcReply.Nack -> c.abort.toString(); else -> "unexpected reply" }
    }

    /**
     * 功能專頁的廠商訊框（ECU 燈效 0x689、每缸 AFR 0x680 `62`）：只送 [xb.tune.CalCommands.rawAllowed] 放行的。
     * [reply]＝要等的回應 CAN id；收到 [count] 筆符合 [match] 的就回傳資料；[reply] 為 null 就不等。
     */
    suspend fun calRaw(canId: Int, data: ByteArray, reply: Int?, count: Int, timeoutMs: Long, match: (ByteArray) -> Boolean): List<ByteArray> = withRpc {
        check(_open.value) { "not connected" }
        check(!amcActive.value) { "whole-image operation in progress" }
        require(xb.tune.CalCommands.rawAllowed(canId, data)) { "frame not allowed" }
        writeAdmission()?.let { throw WriteNotAdmittedException(it) }
        val gen = requireCalibration()
        drain()
        send(Frame(canId, data), gen)
        if (reply == null) return@withRpc emptyList()
        val out = ArrayList<ByteArray>()
        withTimeoutOrNull(timeoutMs) {
            while (out.size < count) replies.receive().let { if (it.canId == reply && match(it.data)) out += it.data }
        }
        if (out.size < count) throw IOException("0x${canId.hex(3)}: ${out.size}/$count replies in $timeoutMs ms")
        out
    }

    /**
     * 讀一個物件（SDO upload）。[block]＝true 走區塊讀（XTune 讀表的方式），false 走一般讀。
     * ECU abort 時丟 [SdoAbortException]，逾時丟 [IOException]。
     */
    override suspend fun read(index: Int, sub: Int, block: Boolean): ByteArray = withRpc {
        check(_open.value) { "not connected" }
        val gen = generation
        val up = SdoUpload(rpc.rpcId, index, sub, block)
        val rpcId = rpc.rpcId
        var finished = false
        drain()
        try {
            send(up.start())
            while (true) {
                val f = await(timing.replyTimeoutMs) { it.canId == replyId() }
                    ?: throw IOException("read 0x${index.hex(4)}/$sub: no reply in ${timing.replyTimeoutMs} ms")
                check(gen == generation && _open.value) { "ECU connection changed" }
                when (val st = up.onReply(f)) {
                    is SdoUpload.Step.Send -> st.frames.forEach { send(it) }
                    SdoUpload.Step.Wait -> Unit
                    is SdoUpload.Step.Done -> { up.pendingEnd?.let { send(it) }; finished = true; return@withRpc st.data }
                    is SdoUpload.Step.Failed -> { finished = true; throw st.abort?.let { SdoAbortException(it) } ?: IOException("read 0x${index.hex(4)}/$sub: ${st.reason}") }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            throw IllegalStateException()
        } finally {
            // 取消正在傳的列時先結束 SDO，下一個操作才不會接到殘留片段。
            if (!finished && _open.value && gen == generation) withContext(NonCancellable) {
                runCatching { send(Sdo.abortFrame(rpcId, index, sub, 0x05040000L)) }
            }
        }
    }

    /**
     * 寫一個物件（SDO download）。4 bytes 以內 expedited，其餘區塊寫入（同 XTune）。
     * ECU abort 時丟 [SdoAbortException]，逾時丟 [IOException]。不自動讀回；要確認就再 [read]。
     */
    override suspend fun write(index: Int, sub: Int, data: ByteArray): Unit = write(index, sub, data) {}

    /**
     * [beforeFirstFrame]：開始幀在送幀鎖裡、准入通過之後交給傳輸層，由它在確定要寫進 socket 的前一刻叫（[Transport.send] 的交付前回呼）——
     * 操作鎖、RPC 鎖、送幀鎖都等過了，切到 I/O 執行緒之後。丟例外＝不送（一個幀都沒送，也不送結束傳輸的 abort），例外原樣往外丟。
     */
    override suspend fun write(index: Int, sub: Int, data: ByteArray, beforeFirstFrame: () -> Unit): Unit = writeTransaction { withRpc {
        check(_open.value) { "not connected" }
        check(!amcActive.value) { "whole-image operation in progress" }
        val gen = requireCalibration()
        require(index in authorization.value!!.objects && sub in 0..255) { "calibration object not authorized" }
        val rpcId = rpc.rpcId
        val dl = SdoDownload(rpcId, index, sub, data)
        var finished = false
        var started = false
        drain()
        try {
            // 「已交給傳輸」由傳輸層在確定要寫進 socket 的前一刻記下（呼叫端的最後確認 [beforeFirstFrame] 過了之後）：
            // 之後才被取消（例如 iOS 的送出切執行緒回來時）也要結束這次下載；之前就結束的（被否決、排隊時被取消）沒有要結束的傳輸
            send(dl.start(), gen, onDelivering = { beforeFirstFrame(); started = true })
            while (true) {
                val f = await(timing.replyTimeoutMs) { it.canId == replyId() }
                    ?: throw IOException("write 0x${index.hex(4)}/$sub: no reply in ${timing.replyTimeoutMs} ms")
                check(gen == generation && calibrationEnabled) { "calibration connection changed" }
                when (val st = dl.onReply(f)) {
                    is SdoDownload.Step.Send -> st.frames.forEach { send(it, gen) }
                    SdoDownload.Step.Wait -> Unit
                    SdoDownload.Step.Done -> { finished = true; return@withRpc }
                    is SdoDownload.Step.Failed -> {
                        finished = true
                        if (st.abort?.code in setOf(0x06010002L, 0x06010003L, 0x06010004L)) revokeCalibrationObject(index)
                        throw st.abort?.let { SdoAbortException(it) } ?: IOException("write 0x${index.hex(4)}/$sub: ${st.reason}")
                    }
                }
            }
        } finally {
            // 開始幀沒交給傳輸（准入不准、交付前被否決、排隊時被取消）就沒有要結束的傳輸
            if (started && !finished && _open.value && gen == generation) withContext(NonCancellable) {
                runCatching { send(Sdo.abortFrame(rpcId, index, sub, 0x05040000L), gen) }
            }
        }
    } }

    private fun monitorFrameAllowed(f: Frame): Boolean {
        if (f.canId != rpc.rpcId || f.dlc != 8) return false
        val addr = f.u8(1) or (f.u8(2) shl 8)
        val sub = f.u8(3)
        if (addr == Rpc.MON_ADDR && sub == Rpc.MON_SUB) return f.data.contentEquals(rpc.monitorStart().data) || f.data.contentEquals(rpc.monitorStop().data)
        if (addr != Rpc.CHAN_TABLE_ADDR) return false
        if (sub == 0) return f.u8(0) == 0x2F && f.u8(4) in 1..ChannelTable.MAX_ENTRIES && (5..7).all { f.u8(it) == 0 }
        return sub in 1..ChannelTable.MAX_ENTRIES && f.u8(0) == 0x23 &&
            f.u8(4) in setOf(8, 16, 24, 32) && f.u8(5) == 0 && (f.u8(6) or (f.u8(7) shl 8)) >= 0x4000
    }

    private fun amcFramesAllowed(frames: List<Frame>): Boolean {
        if (frames.any { it.canId != CanId.SYS || it.flags != 0 }) return false
        if (frames.size == 1) return frames[0].let { it.dlc == 7 && it.u8(0) == Amc.REQUEST && (it.u8(3) or it.u8(4)) != 0 }
        if (frames.size != 171) return false
        return frames.withIndex().all { (i, f) ->
            f.dlc == 8 && f.u8(0) == Amc.DATA && f.u8(1) == i + 1 && (i != 0 || f.u8(3) == 16)
        }
    }

}
