package xb.app

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlin.coroutines.ContinuationInterceptor
import xb.tune.Tune
import xb.tune.Convert
import xb.link.write
import xb.link.TableRead
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import rx.protocol.Sdo
import xb.container.TuneIo
import xb.link.Amc
import xb.link.EcuLink
import xb.link.WriteNotAdmittedException
import xb.link.QuickBurn
import xb.link.EcuSync
import xb.link.LiveMonitor
import rx.defs.ChannelRegistry
import xb.tune.Scope
import xb.link.LiveTuning
import xb.link.LiveEditor
import xb.link.Snapshot
import xb.link.TableDelta
import okio.Path

/** 連 ECU 的各個階段（畫面依它顯示對話框與狀態列）。 */
sealed interface EcuPhase {
    data class Connecting(val host: String) : EcuPhase
    data class Reading(val done: Int, val total: Int) : EcuPhase
    /** ECU 跟檔案不同，等使用者選。 */
    class Differs(val link: EcuLink, val snapshot: Snapshot, val deltas: List<TableDelta>, val backup: EcuBackup) : EcuPhase
    class Live(val link: EcuLink, val live: LiveTuning, val snapshot: Snapshot, val backup: EcuBackup, val monitor: LiveMonitor? = null) : EcuPhase
    class ReadOnly(val link: EcuLink, val reason: String) : EcuPhase
    /** 寫入失敗後已斷線；必須重新讀回，不能沿用快取。 */
    data class Recovery(val message: String) : EcuPhase
    /** ECU 寫入或還原中；完成讀回驗證後才恢復調校。 */
    class Writing(val live: Live, val what: String, val done: Int, val total: Int) : EcuPhase
    /**
     * QB 整顆燒錄（實驗功能）。[starting]＝還在等背景保活開起來（iPad 等第一筆定位），一幀都還沒送：這段可以收尾、斷線（取消），
     * 進背景要照一般收尾處理。[starting] 為 false 之後才是真的在燒，不能中斷。
     */
    class Burning(val link: EcuLink, val done: Int, val total: Int, val starting: Boolean = false) : EcuPhase
    data class Failed(val message: String) : EcuPhase
}

/** abort 碼的說明。aRacer 自訂的 0x06010004 在 CiA 301 裡沒有。 */
fun abortText(code: Long?): String = when (code) {
    0x06010004L -> tr("abort.notLicensed")
    0x06010003L -> tr("abort.login")
    0x06010002L -> tr("abort.readOnly")
    0x06020000L -> tr("abort.noTable")
    0x06090011L -> tr("abort.rows")
    null -> tr("abort.unknown")
    else -> Sdo.abortText(code)
}

/**
 * 還原原廠前告訴使用者的張數：編輯器內容 [now] 跟原廠檔 [stock] 不同、而且連線時 ECU 讀得到（在 [snapshot] 裡）的表。
 * 照表號看讀值，不只看定義：定義檔裡沒有的表（例如原廠檔帶的附掛表）[xb.tune.TuneCompare] 篩不掉，這些不屬於這次寫入的內容。
 */
internal fun stockDiffering(now: Tune, stock: Tune, snapshot: Snapshot): Int =
    xb.tune.TuneCompare.compare(now, stock) { !it.isEeprom }.count { snapshot.rows(it.absId) != null }

/** 已存到磁碟並讀回比對的備份，綁定這次連線。 */
class EcuBackup(val file: Path, bytes: ByteArray, val generation: Long) {
    private val content = bytes.copyOf()
    val name: String get() = file.name
    val path: String get() = file.toString()
    fun verify() { check(file.readBytes().contentEquals(content)) { "backup verification failed" } }
    fun matches(other: Path): Boolean = other.readBytes().contentEquals(content)
}

/** 連線、讀回、備份與即時調校；整包寫入後必須完整讀回驗證。 */
@OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class) // 收尾用 CoroutineStart.ATOMIC：scope 取消中也要跑完
class EcuController(
    private val state: AppState,
    private val connectLink: suspend (String, Int, CoroutineScope, (String) -> Unit) -> EcuLink = { host, port, scope, log ->
        EcuLink(connectEcu(host, port), scope, log = log)
    },
) {
    private var job: Job? = null
    private var scope: CoroutineScope? = null
    private val liveJobs = LinkedHashSet<Job>()
    /** 已在關程式：不再接受新的連線或寫入。寫入准入（[writeAdmission]）會從別的執行緒讀，所以是 volatile。 */
    @kotlin.concurrent.Volatile private var closing = false
    /** iPad 進背景、正在收尾（[settleAndDisconnect]）：不再接受新的寫入。QB 第一幀前的檢查會在收送的執行緒讀，所以是 volatile。 */
    @kotlin.concurrent.Volatile private var settling = false
    /** 背景時間用完（[backgroundExpired]）：已在進行的交易做到它自己的邊界，不再開始下一筆。回前景（[backgroundResumed]）才解除。 */
    @kotlin.concurrent.Volatile private var stopNewWrites = false
    private val refusing: Boolean get() = closing || settling || stopNewWrites || finisher != null

    /**
     * 斷線、關程式、進背景收尾共用的那一個收尾工作；同時只有一個，之後的請求都等它（[finish]）。
     * 在 App 層 scope 以 ATOMIC 啟動、整段不可取消：scope 正在取消時也一定跑完 finally（回呼一定會被叫到）。
     */
    @kotlin.concurrent.Volatile private var finisherJob: Job? = null
    private val finisher: Job? get() = finisherJob?.takeUnless { it.isCompleted }
    /** 正在收尾時又來的 [settleAndDisconnect]：合併到同一次，收完一起回報。 */
    private val settleWaiters = ArrayList<(Boolean) -> Unit>()
    /** 這次連線有修改沒送進 ECU（收尾期間被擋下的編輯）：進背景收尾要回報「未確認」。 */
    private var droppedEdits = false

    /**
     * 寫入前的平台條件；回 null＝可以寫，否則回給使用者看的原因。
     * iPad：向系統登記背景時間沒成功就不寫（進背景時沒時間收尾，寫到一半會被暫停）。桌面：一律可以。
     * 交易邊界的檢查（[writeAdmission]）會在收送的執行緒呼叫它：實作只能讀執行緒安全的狀態。
     */
    var writeBlocker: () -> String? = { null }

    /**
     * 交易邊界的寫入准入：LiveTuning 每張表、功能頁命令、廠商訊框、改密碼與 QB 在拿到收送鎖之後、送出第一幀前呼叫（[EcuLink.writeAdmission]），
     * 整包寫入與還原在開始送之前也再問一次。回 null＝可以送。任何執行緒都可以呼叫：只讀 volatile 旗標與平台的 [writeBlocker]（也要執行緒安全）。
     * 收尾（settling）本身不擋：收尾就是要把已排的修改送完；背景時間用完、關程式才擋。
     */
    fun writeAdmission(): String? = when {
        stopNewWrites -> tr("ecu.writesStopped")
        closing -> tr("ecu.writesStopped")
        else -> writeBlocker()
    }

    /** 能不能開始一筆新的 ECU 寫入；不行時有原因就顯示出來。 */
    private fun admitWrite(quiet: Boolean = false): Boolean {
        if (refusing) return false
        val why = writeBlocker() ?: return true
        if (!quiet) state.error = why
        return false
    }

    /**
     * 背景時間用完了（iPad 的 expiration handler 呼叫，主執行緒）：之後不再開始新的寫入交易；
     * 正在送的那張表、那一包做到它自己的邊界就停（不會留只寫一半的表），收尾會回報未確認。
     */
    fun backgroundExpired() {
        stopNewWrites = true
        state.ecuLog("Background time ran out: no further ECU write transactions will start")
    }

    /**
     * 回到前景：解除 [backgroundExpired] 的禁止。收尾中不解除（到期之後已在收的那一輪不能又開始送下一張表）；
     * 收尾結束時 settling 先清掉、才叫回呼，所以回呼裡呼叫就會生效。
     */
    fun backgroundResumed() { if (settling) return; stopNewWrites = false }
    /** 改密碼這類不屬於即時調校、但送出後不能被打斷的工作；收尾時要等它們做完。 */
    private val transactions = LinkedHashSet<Job>()
    /** 寫入中有人按了關視窗：等這一輪寫完再接著關。 */
    private var exitPending: (() -> Unit)? = null
    private var exitScope: CoroutineScope? = null

    /**
     * 功能頁與全讀／全寫的工作也要能在整包寫入前取消並等完。[write]＝這個工作會送寫入或命令：背景時間用完、關程式、平台不准寫時不開始
     * （丟例外，訊息是原因）；真正送出前各自在交易邊界再檢查一次（[writeAdmission]）。
     */
    suspend fun <T> liveOperation(p: EcuPhase.Live, write: Boolean = true, block: suspend () -> T): T {
        check(state.ecu === p && p.link.calibrationEnabled && !p.live.closed && !settling) { "live tuning is not active" }
        if (write) writeRefusal()?.let { throw IllegalStateException(it) }
        val active = coroutineContext[Job]!!
        locked(liveJobs) { liveJobs += active }
        try { return block() } finally { locked(liveJobs) { liveJobs -= active } }
    }

    /** 現在不能開始寫入的原因（收尾中、關程式、背景時間用完、平台不准）；null＝可以。功能頁在送命令前先問，好把原因顯示給使用者。 */
    fun writeRefusal(): String? = when {
        settling || finisher != null || closing -> tr("ecu.writesStopped")
        else -> writeAdmission()
    }

    private suspend fun stopLive(p: EcuPhase.Live) {
        val active = coroutineContext[Job]
        val pending = locked(liveJobs) { liveJobs.filter { it !== active } }
        pending.forEach { it.cancel() }
        pending.forEach { it.join() }
        p.live.close()
        p.monitor?.stop()
        state.liveValues = null
    }

    val live: LiveTuning? get() = (state.ecu as? EcuPhase.Live)?.takeIf { it.link.calibrationEnabled }?.live

    /** 這次連線登入用的調校密碼；改密碼時當舊密碼。 */
    private var loginPassword = 888888

    /** 目前連線（已登入）的 link；即時調校、差異確認、唯讀三種階段都算。 */
    val loggedInLink: EcuLink? get() = when (val p = state.ecu) {
        is EcuPhase.Live -> p.link
        is EcuPhase.Differs -> p.link
        is EcuPhase.ReadOnly -> p.link
        else -> null
    }?.takeIf { it.isLoggedIn && it.open.value }

    /** 這次連線用的是不是出廠預設密碼。 */
    val usingDefaultPassword: Boolean get() = loginPassword == 888888

    /**
     * 改密碼已送出、但沒收到 ECU 回覆的那個新密碼：ECU 可能已經改了。留在 App 狀態（不寫進紀錄檔），
     * 斷線、進背景收尾之後，連線畫面仍會顯示並可直接採用；用它登入成功或使用者清掉才消失。
     */
    var unconfirmedPassword: String? by mutableStateOf(null); private set
    /**
     * [unconfirmedPassword] 是送給哪一顆 ECU 的（身分字串 `identity.label`）；null＝送的時候不知道身分。
     * 用同樣的數字登入成功，也要讀回的身分跟這個一樣才清掉：另一顆 ECU 剛好用同一組數字登入不算。
     * 身分只有版本與車種代號，同型號的兩顆 ECU 分不出來（那時以使用者手動清除為準）。
     */
    private var unconfirmedFor: String? = null

    fun forgetUnconfirmedPassword() { unconfirmedPassword = null; unconfirmedFor = null }

    /**
     * 改 ECU 調校密碼（[EcuLink.changePassword]）：用這次登入的密碼當舊密碼。ECU 回成功才存進設定，之後連線用新的。
     * 回 null＝成功，否則原因；以「no reply」開頭＝已送出但沒收到回覆，ECU 可能已經改了（只有這種才記下候選密碼 [unconfirmedPassword]）。
     */
    suspend fun changePassword(new: Int): String? {
        val link = loggedInLink ?: return "not connected"
        if (refusing) return "not connected"
        writeBlocker()?.let { return it }
        val sentTo = when (val p = state.ecu) {
            is EcuPhase.Live -> p.snapshot.identity.label()
            is EcuPhase.Differs -> p.snapshot.identity.label()
            else -> null
        }
        // 送出之後到存好新密碼不能被中斷：ECU 已經改了而設定沒存，下次就登不進去
        return withContext(NonCancellable) {
            val active = coroutineContext[Job]!!
            locked(transactions) { transactions += active }
            try {
                val r = try { link.changePassword(loginPassword, new) } catch (e: Exception) { "no reply (${e.message ?: e::class.simpleName})" }
                val digits = new.toString().padStart(6, '0')
                if (r == null) {
                    loginPassword = new
                    state.settings.ecuPassword = digits
                    // 另一顆 ECU 的候選密碼不受影響：只有確定是同一顆（身分一樣）才清
                    if (sentTo != null && sentTo == unconfirmedFor) forgetUnconfirmedPassword()
                } else if (r.startsWith("no reply")) {
                    unconfirmedPassword = digits
                    unconfirmedFor = sentTo
                }
                state.ecuLog("Tuning password change: ${r ?: "ok"}")
                r
            } finally { locked(transactions) { transactions -= active } }
        }
    }

    /**
     * 沒開檔就連線：讀 ECU 身分與 IO 設定，用 XTune 版型產生新調校檔（同 XTune 離線存檔），設成目前的檔案。
     * 表的值之後由整份讀回填入。
     */
    private suspend fun generateFromEcu(link: EcuLink): xb.container.OpenedTune {
        val platform = link.platform ?: throw IllegalStateException(tr("ecu.err.noPlatform"))
        val id = EcuSync.identity(link)
        val v = id.v ?: throw IllegalStateException(tr("ecu.err.noIdentity"))
        val c = id.c ?: throw IllegalStateException(tr("ecu.err.noIdentity"))
        val tableId = id.tableId ?: throw IllegalStateException(tr("ecu.err.noIdentity"))
        val mapType = EcuSync.mapTypeOf(platform)
        val io = link.readIoConfig()
        val pack = state.pack ?: throw IllegalStateException(tr("ecu.err.noIdentity"))
        val dir = state.settings.lastDir?.toPathOrNull() ?: state.dirs.documents
        val name = xb.container.TuneIo.suggestedName(mapType, tableId, v, c)
        return try {
            xb.container.TuneIo.fromTemplate(pack, state.tuneContainer, mapType, v, c, id.a ?: 0, tableId, io, uniqueIn(dir, name))
        } catch (e: xb.container.TuneIo.NoTemplateException) {
            throw IllegalStateException(tr("ecu.err.noTemplate", e.platform.display))
        }
    }

    fun connect(scope: CoroutineScope, host: String, port: Int, password: Int) {
        val existing = state.tune
        if (state.pack == null) return
        if (state.ecu != null || refusing) return
        loginPassword = password
        droppedEdits = false
        clearOffers()
        // 格子裡打到一半的字是對連線之前的內容打的：連線期間編輯器凍結、之後可能改用 ECU 的值，不留到那時候再提交
        state.entry = null
        state.ecu = EcuPhase.Connecting(host)
        this.scope = scope
        job = scope.launch {
            var link: EcuLink? = null
            // 直接連線產生的新檔：ECU 的值填進去之前它只是版型。沒填成就結束（讀不完整、備份沒存成、換了 ECU、出錯、被取消）一律收掉（finally）
            var made: Tune? = null
            var filled = false
            try {
                link = connectLink(host, port, scope) { state.ecuLog(it) }
                val login = link.connect(password)
                if (login != "ok") { fail(link, tr("ecu.err.login", login)); return@launch }
                if (unconfirmedPassword == password.toString().padStart(6, '0')) {
                    // 同一組數字登入成功：確定是那一顆 ECU（身分一樣）才算確認了改密碼
                    val who = try { EcuSync.identity(link).label() } catch (e: Exception) { if (e is CancellationException) throw e; null }
                    if (who != null && who == unconfirmedFor) forgetUnconfirmedPassword()
                    else state.ecuLog("Logged in with the unconfirmed password, but this ECU's identity does not match the one it was sent to; keeping the hint")
                }
                link.writeAdmission = ::writeAdmission
                // 這次連線的基準世代＝登入成功時的那一個：監看、初讀、備份、校正授權都比它
                val gen = link.loginGeneration
                watchLink(link, gen)
                val generated = existing == null
                val tune = existing ?: try {
                    val opened = generateFromEcu(link)
                    // 身分是分好幾筆讀的：讀的期間換了 ECU，這份新檔不知道是照哪一顆做的，不採用
                    check(link.generation == gen) { tr("ecu.err.connectionChanged") }
                    made = opened.tune   // 先記下來：接管到一半出錯也收得掉
                    state.adoptGenerated(opened)
                    opened.tune
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    // 沒做出新檔（缺版型、IO 設定讀不到…）：沒有檔案可以看，收線，不停在唯讀
                    fail(link, tr("ecu.err.generate", e.message ?: e::class.simpleName)); return@launch
                }
                // 產生的檔案：表 1016／1001 還是版型的值，這兩項檢查等讀回填入之後再做
                if (!generated) {
                    val reason = EcuSync.compatibility(EcuSync.identity(link), link.platform, tune)
                    if (reason != null) { readOnly(link, tr("ecu.err.compatibility", reason)); return@launch }
                    try { Amc.pack(tune) } catch (e: Amc.AmcException) {
                        readOnly(link, tr("ecu.err.layout", e.message)); return@launch
                    }
                }
                val snap = EcuSync.readAll(link, tune) { d, t -> state.ecu = EcuPhase.Reading(d, t) }
                // 整份讀值要是登入時那一顆的：讀的期間換了 ECU（世代變了），這份讀值不能拿來存備份、填進新檔、比差異
                if (link.generation != gen) { fail(link, tr("ecu.err.connectionChanged")); return@launch }
                // 開著檔案連線：讀不完整、備份沒存成，還可以唯讀看 ECU 的狀態。直接連線產生新檔：沒有可以看的檔案（新檔還是版型的值），收線
                if (!snap.complete) { tr("ecu.err.incomplete", snap.failed.size).let { if (generated) fail(link, it) else readOnly(link, it) }; return@launch }
                val backup = try { saveBackup(snap, gen) } catch (e: Exception) {
                    tr("ecu.err.backup", e.message).let { if (generated) fail(link, it) else readOnly(link, it) }; return@launch
                }
                if (generated) {
                    for (r in snap.ok) tune.loadRows(r.def.absId, r.rows)
                    // 讀回的內容就是這份新檔的基準（之前基準還是版型：「回到檔案內容」會把版型的值排進 ECU 寫入）。
                    // 還沒存到磁碟這件事由 AppState 的 unsaved 管，不靠「跟基準不同」
                    tune.rebase(xb.tune.TuneFile.parse(tune.toXml()))
                    filled = true
                    state.recheck()
                    state.contentChanged()
                    try { Amc.pack(tune) } catch (e: Amc.AmcException) {
                        readOnly(link, tr("ecu.err.layout", e.message)); return@launch
                    }
                }
                val fresh = EcuSync.compatibility(EcuSync.identity(link), link.platform, tune)
                if (fresh != null) { readOnly(link, tr("ecu.err.compatibility", fresh)); return@launch }
                if (!link.enableCalibration(snap.ok.map { EcuSync.index(it.def) }.toSet(), snap.complete, gen)) {
                    readOnly(link, tr("ecu.err.connectionChanged")); return@launch
                }
                val deltas = EcuSync.differences(snap, tune)
                if (deltas.isEmpty()) {
                    startLive(link, snap, backup)
                    if (generated) state.message = tr("msg.generated", state.session?.path?.name ?: "", snap.ok.size)
                } else state.ecu = EcuPhase.Differs(link, snap, deltas, backup)
            } catch (e: Exception) {
                if (e is CancellationException) { withContext(NonCancellable) { link?.close() }; throw e }
                fail(link, tr("ecu.err.connect", e.message ?: e::class.simpleName))
            } finally {
                if (!filled) made?.let { state.dropGenerated(it) }
            }
        }
    }

    private fun readOnly(link: EcuLink, reason: String) {
        link.disableCalibration()
        state.ecu = EcuPhase.ReadOnly(link, reason)
        state.message = reason
        state.ecuLog("Read-only: $reason")
    }

    private suspend fun fail(link: EcuLink?, msg: String) {
        state.ecuLog("Failed: $msg")
        link?.close()
        clearOffers()
        state.ecu = EcuPhase.Failed(msg)
    }

    /**
     * TCP 被對方關掉或讀不到資料（[EcuLink.open] 變 false）：畫面不能還當成連著。
     * 即時調校中有沒確認的表就轉成 [EcuPhase.Recovery]（要重新連線讀回），其他轉成 [EcuPhase.Failed]。
     * 斷線通知只有一次：當下畫面由別的工作負責（連線、讀取中，整包寫入、還原、QB 準備或燒錄中）就繼續看，
     * 等那個工作把畫面交出來——交回的若是還拿著這條（已經死掉的）連線的畫面，就在這裡收掉；畫面離開這條連線才停。
     * 正在收尾也不插手（收尾自己會斷線）。
     */
    private fun watchLink(link: EcuLink, gen: Long) {
        val sc = scope ?: return
        sc.launch {
            // 連線斷了，或連線沒斷但換了一顆 ECU（心跳的 node 變了：世代不再是登入時的 [gen]，登入與校正授權都已經收回、這條連線不能再寫）
            kotlinx.coroutines.flow.combine(link.open, link.generations) { open, g -> !open || g != gen }.first { it }
            val why = tr(if (link.open.value) "ecu.err.connectionChanged" else "ecu.err.linkLost")
            while (true) {
                if (finisher != null) return@launch
                val p = state.ecu
                val owned = when (p) {
                    // 這條連線的連線工作還在跑（畫面沒有 link 可比，但同時只有一個連線工作）
                    is EcuPhase.Connecting, is EcuPhase.Reading -> job?.isActive == true
                    is EcuPhase.Writing, is EcuPhase.Burning -> phaseLink(p) === link
                    else -> false
                }
                if (!owned) break
                kotlinx.coroutines.delay(100)
            }
            if (finisher != null || phaseLink(state.ecu) !== link) return@launch
            when (val p = state.ecu) {
                is EcuPhase.Live -> {
                    val unconfirmed = p.live.hasUnsent()
                    withContext(NonCancellable) {
                        runCatching { stopLive(p) }
                        // 丟掉 link 之前先收線：關傳輸、等心跳與讀取結束（不留 socket 和背景工作）
                        runCatching { link.close() }
                    }
                    if (state.ecu !== p) return@launch
                    cancelPreparations()
                    state.ecu = if (unconfirmed) EcuPhase.Recovery(tr("ecu.err.recovery", tr("ecu.live"), why, p.backup.path)) else EcuPhase.Failed(why)
                    state.ecuLog("Connection lost during live tuning${if (unconfirmed) " with unconfirmed tables" else ""}")
                }
                is EcuPhase.Differs, is EcuPhase.ReadOnly -> {
                    withContext(NonCancellable) { runCatching { link.close() } }
                    if (state.ecu !== p) return@launch
                    cancelPreparations()
                    state.ecu = EcuPhase.Failed(why)
                    state.ecuLog("Connection lost")
                }
                else -> Unit
            }
        }
    }

    private fun startLive(link: EcuLink, snap: Snapshot, backup: EcuBackup, current: Snapshot = snap, startMonitor: Boolean = true): LiveTuning {
        check(link.calibrationEnabled && snap.complete)
        val writable = Snapshot(current.identity, current.reads.filter { EcuSync.index(it.def) !in link.refusedCalibrationObjects })
        // 功能互斥（[xb.link.Interlocks]）由即時調校在寫進 ECU 的那一刻執行：功能頁、表格編輯器、貼上、復原、把檔案寫進 ECU 都經過它
        val live = LiveTuning(link, state.tune!!, writable, scope!!, log = { state.ecuLog(it) }, admit = ::writeAdmission, editor = liveEditor(state.tune!!),
            connection = liveConnection(link), interlocks = xb.link.Interlocks.of(link.platform))
        val monitor = registry()?.let { LiveMonitor(link, it, scope!!, log = { l -> state.ecuLog(l) }) }
        state.ecu = EcuPhase.Live(link, live, snap, backup, monitor)
        state.liveValues = monitor?.values
        if (startMonitor) monitorChannelsChanged()
        state.message = tr("msg.liveStarted", current.ok.size) + tr("msg.liveStarted.backup", backup.name)
        return live
    }

    /**
     * 即時調校背景同步把 ECU 上的值換進編輯器的出口（[LiveEditor]）：回畫面的執行緒換（可以復原），換了格子就在訊息列提示。
     * 編輯器換了檔案、或現在不能改（整包寫入、還原中）就不換（那張表維持不確定，下一次送之前再同步）。
     */
    private fun liveEditor(tune: Tune): LiveEditor {
        val ui = scope!!.coroutineContext[ContinuationInterceptor]!!
        return object : LiveEditor {
            override suspend fun onUi(block: () -> Unit) = withContext(ui) { block() }
            override fun load(absId: Int, rows: List<LongArray>): Boolean {
                if (state.tune !== tune || state.editingFrozen) return false
                if (!tune.loadRows(absId, rows, undoable = true)) return false
                state.contentReplaced(absId)
                state.contentChanged()
                return true
            }
            override fun reverted(absId: Int, cells: Int) {
                val def = tune.definition(absId) ?: return
                state.message = tr("msg.liveReverted", state.title(def), cells)
            }
            // ECU 被別的路改過的表：之前的復原紀錄作廢（復原會把別的路改的值整格蓋回去）
            override fun externallyChanged(absId: Int) {
                if (state.tune !== tune) return
                tune.forgetUndo(absId)
                state.contentChanged()
            }
        }
    }

    /**
     * 即時調校比對的連線代號：連著就是 [EcuLink.generation]（換了 ECU、斷線重登就變），斷了是 null。
     * LiveTuning 建立時記下當時的值，之後每次讀寫、換進編輯器之前都比，變了就不再讀寫、不套讀到的值。
     */
    private fun liveConnection(link: EcuLink): () -> Long? = { if (link.open.value) link.generation else null }

    /** 不同的表改用 ECU 的值（編輯器跟著 ECU）。 */
    fun useEcuValues() {
        val p = state.ecu as? EcuPhase.Differs ?: return
        val t = state.tune ?: return
        if (!p.link.calibrationEnabled || refusing) return
        state.entry = null
        // 換成 ECU 的值、這幾張表之前的復原紀錄作廢（[Tune.adoptRows]）：那些是離線時的整張內容，
        // 之後即時調校中按復原會把它整格送進 ECU，蓋掉 ECU 上別的路改過的值
        for (d in p.deltas) p.snapshot.rows(d.def.absId)?.let { t.adoptRows(d.def.absId, it) }
        state.contentChanged()
        startLive(p.link, p.snapshot, p.backup)
        state.message = tr("msg.usedEcu", p.deltas.size)
    }

    /** 把檔案的值寫進 ECU（只寫不同的表）。 */
    fun writeFileToEcu() {
        val p = state.ecu as? EcuPhase.Differs ?: return
        if (!p.link.calibrationEnabled || !admitWrite()) return
        val live = startLive(p.link, p.snapshot, p.backup)
        for (d in p.deltas) live.onEdited(d.def.absId, overEcu = true)
        state.message = tr("msg.wroteFile", p.deltas.size)
    }

    /**
     * 開始收尾工作（[finisher]）：在 App 層 scope 以 ATOMIC 啟動、整段 NonCancellable，scope 正在取消時也會跑完 finally。
     * 已經有一個在跑就回 null（呼叫端改成等它）。
     */
    private fun finish(scope: CoroutineScope, body: suspend () -> Unit): Job? {
        if (finisher != null) return null
        val j = scope.launch(start = CoroutineStart.ATOMIC) { withContext(NonCancellable) { body() } }
        finisherJob = j
        return j
    }

    /** 斷線：把目前的連線收掉（含準備中的 QB／還原原廠）。卡在收送的工作先叫醒再等。 */
    private suspend fun tearDown() {
        // QB：先在 [qbGate] 裡宣告要收線。已經開始燒的不能打斷，等它結束（成功會自己斷線，失敗轉 Failed）
        val committed = locked(qbGate) { qbAbort = true; qbCommitted }
        if (committed) job?.join()
        val active = job; job = null
        cancelPreparations()
        val phase = state.ecu
        // 先斷線，卡在收送的工作才會結束，join 才等得完
        when (phase) {
            is EcuPhase.Live -> runCatching { stopLive(phase) }
            else -> Unit
        }
        phaseLink(phase)?.let { runCatching { it.close() } }
        active?.cancelAndJoin()
        // 連線工作被取消時可能已經換了 phase（例如剛進即時調校）：那條連線也收掉
        val now = state.ecu
        if (now !== phase) {
            if (now is EcuPhase.Live) runCatching { stopLive(now) }
            phaseLink(now)?.let { runCatching { it.close() } }
        }
        state.liveValues = null
    }

    /**
     * 使用者按斷線。整包寫入、還原、燒錄中不中斷（寫入要整筆做完才有確定的結果），只提示；
     * 已經在收尾就併到那一次。寫入失敗、連線失敗的畫面按斷線＝關掉那個畫面。
     */
    fun disconnect(scope: CoroutineScope) {
        val phase = state.ecu
        if (busyWriting(phase)) { state.message = tr("ecu.busyWriting"); return }
        if (finisher != null) return
        if (phase is EcuPhase.Recovery || phase is EcuPhase.Failed) { state.ecu = null; return }
        // QB 還在等保活（一幀都沒送）：斷線＝取消燒錄
        cancelPreparations()
        finish(scope) {
            tearDown()
            if (state.ecu !is EcuPhase.Recovery && state.ecu !is EcuPhase.Failed) state.ecu = null
            state.message = tr("msg.disconnected")
        }
    }

    /**
     * 關程式前收乾淨：ECU 寫入或還原中不中斷，先記下來等它結束（回 false）；
     * 正在收尾（斷線、進背景）就等它收完再關；其他情況先斷線、等連線工作停完，再回呼 [then]（恰好一次）。
     */
    fun requestClose(scope: CoroutineScope, then: () -> Unit): Boolean {
        if (busyWriting(state.ecu)) {
            exitPending = then
            exitScope = scope
            state.message = tr("close.waitWriting")
            return false
        }
        if (closing) return false
        finisher?.let { running ->
            exitPending = then
            exitScope = scope
            // 用完成通知接續（不是在另一個可取消的協程裡 join）：scope 正在取消時，關窗也一定會被接著做
            running.invokeOnCompletion {
                val action = exitPending ?: return@invokeOnCompletion
                exitPending = null; exitScope = null
                runCatching { requestClose(scope, action) }.onFailure { runCatching(action) }
            }
            return false
        }
        closing = true
        cancelPreparations()
        finish(scope) {
            try {
                tearDown()
                state.ecu = null
                state.message = tr("msg.disconnected")
            } finally { then() }
        }
        return true
    }

    /** 連著 ECU（含連線、讀取中）；失敗、待復原的階段不算。TCP 已經斷了的也不算。 */
    val connected: Boolean get() = when (val p = state.ecu) {
        is EcuPhase.Connecting, is EcuPhase.Reading, is EcuPhase.Writing, is EcuPhase.Burning -> true
        is EcuPhase.Differs, is EcuPhase.Live, is EcuPhase.ReadOnly -> phaseLink(p)?.open?.value != false
        else -> false
    }

    /**
     * 先把已送出的寫入做完再斷線（iPad 進背景用）：不再接受新的寫入；整包寫入、還原、燒錄中就等它自己結束；
     * 即時調校中等功能頁的工作與改密碼做完，再把還沒送的修改整張送完（不留只寫一半的表），最後斷線。
     * 寫入失敗或燒錄沒完成的階段（Recovery、Failed）照原樣留著給使用者看。
     * [then] 每次呼叫恰好回呼一次：參數＝所有修改都確認寫進 ECU 了（false＝有表沒確認，回前景要重新連線讀回）。
     * 已經在收尾就合併到那一次一起回報；正在斷線或關程式就等它完成，保守回報 false。
     */
    fun settleAndDisconnect(scope: CoroutineScope, then: (Boolean) -> Unit) {
        if (settling) { settleWaiters += then; return }
        finisher?.let { running ->
            // 完成通知一定會叫到（不能被取消），回呼恰好一次
            running.invokeOnCompletion { runCatching { then(false) } }
            return
        }
        if (!connected) {
            val p = state.ecu
            then(p !is EcuPhase.Recovery && p !is EcuPhase.Failed && !droppedEdits && unconfirmedPassword == null)
            return
        }
        settling = true
        settleWaiters += then
        // 準備中的提案（下載原廠檔、問定位權限）現在就停，不等到斷線
        cancelPreparations()
        // 收尾由 finisher 負責；settling 本身已經擋下新的寫入
        val started = finish(scope) {
            var confirmed = true
            try {
                // 整包寫入、還原、燒錄：等它自己結束（不取消）。結束後可能轉成 Live（再往下收）或 Recovery／Failed。
                // QB 還在等保活（一幀都沒送）不等：下面斷線時取消它，即時調校那時候還沒送完的修改算未確認
                while (busyWriting(state.ecu)) { val j = job ?: break; j.join(); if (job === j) break }
                locked(transactions) { transactions.toList() }.forEach { it.join() }
                val phase = state.ecu
                // 斷線之後要不要給備份提示（Recovery）：收尾時的即時調校；QB 還在「準備開始」就看它開始前的即時調校
                val origin = (phase as? EcuPhase.Live) ?: (phase as? EcuPhase.Burning)?.takeIf { it.starting }?.let { qbOrigin }
                if (phase is EcuPhase.Recovery || phase is EcuPhase.Failed) confirmed = false
                if (phase is EcuPhase.Burning) confirmed = false
                if (phase is EcuPhase.Live) {
                    locked(liveJobs) { liveJobs.toList() }.forEach { it.join() }
                    if (phase.link.calibrationEnabled && !phase.live.closed) {
                        val results = runCatching { phase.live.flushAll(stop = { stopNewWrites }) }
                        if (results.isFailure) confirmed = false
                        results.getOrNull()?.let { r -> if (r.values.any { it != null && it != LiveTuning.TableState.Synced }) confirmed = false }
                    }
                    // 校正權限失效、或任何一張表不是已同步（被拒、讀回不同、超出範圍、失敗、還沒送）：都要重連讀回
                    if (phase.live.states.value.values.any { it != LiveTuning.TableState.Synced }) confirmed = false
                    if (!phase.link.calibrationEnabled && phase.live.hasUnsent()) confirmed = false
                }
                if (connected || phaseLink(state.ecu) != null) {
                    tearDown()
                    if (state.ecu !is EcuPhase.Recovery && state.ecu !is EcuPhase.Failed) {
                        // 即時調校有沒確認寫進 ECU 的表（含斷線途中被擋下的修改）：跟即時調校中斷線一樣，留下附備份路徑的 Recovery，
                        // 回到前景時看得到要重新連線讀回、必要時還原哪一份備份（EOF 跟收尾同時發生時也走這裡）
                        val unconfirmed = origin != null && (origin.live.hasUnsent() || droppedEdits)
                        state.ecu = if (unconfirmed) EcuPhase.Recovery(tr("ecu.err.recovery", tr("ecu.live"), tr("ecu.err.settleUnconfirmed"), origin!!.backup.path)) else null
                    }
                }
            } catch (e: Exception) {
                confirmed = false
                state.ecuLog("Background settle: ${e.message ?: e::class.simpleName}")
            } finally {
                // 最後判定放在斷線之後、回呼之前：斷線（stopLive 會掛起）期間畫面還能編輯，那時被擋下的修改也要算進來。
                // 斷線後留下的階段跟回呼共用同一個判定：留了 Recovery／Failed（例如斷線前一刻複查才讀回不同）就一定回報未確認
                val end = state.ecu
                if (droppedEdits || unconfirmedPassword != null || end is EcuPhase.Recovery || end is EcuPhase.Failed) confirmed = false
                settling = false
                val waiters = settleWaiters.toList(); settleWaiters.clear()
                waiters.forEach { runCatching { it(confirmed) } }
            }
        }
        if (started == null) {
            settling = false
            val waiters = settleWaiters.toList(); settleWaiters.clear()
            waiters.forEach { it(false) }
        }
    }

    /**
     * 整包寫入、還原或燒錄結束：剛才有人按過關視窗就在這裡接著關（QB 成功後已經斷線，也照樣關）；
     * 失敗就留下來看訊息。
     */
    private fun afterWrite() {
        val action = exitPending ?: return
        val scope = exitScope
        exitPending = null
        exitScope = null
        val p = state.ecu
        if (scope != null && (p is EcuPhase.Live || p == null)) scope.launch(start = CoroutineStart.ATOMIC) { requestClose(scope, action) }
        else state.message = tr("close.writeStopped")
    }

    /** 真的在寫（整包寫入、還原、已經開始的 QB）：不能中斷，收尾要等它自己結束。 */
    private fun busyWriting(p: EcuPhase?): Boolean = p is EcuPhase.Writing || (p is EcuPhase.Burning && (!p.starting || qbCommitted))

    /** QB 已經開始燒（第一幀已送或正要送）：iPad 進背景時不收尾，靠定位保活燒完。 */
    val qbBurning: Boolean get() = state.ecu is EcuPhase.Burning && busyWriting(state.ecu)

    private fun phaseLink(p: EcuPhase?): EcuLink? = when (p) {
        is EcuPhase.Live -> p.link
        is EcuPhase.Differs -> p.link
        is EcuPhase.ReadOnly -> p.link
        is EcuPhase.Writing -> p.live.link
        is EcuPhase.Burning -> p.link
        else -> null
    }

    /** 存進 ECU：拒絕或未確認的表只用這次重新讀回的 ECU 原值。 */
    fun saveToEcu(scope: CoroutineScope) = writeImage(scope, stock = null)

    /**
     * 還原原廠調校的整包寫入：把 [stock]（官方原廠檔）有的表照原廠值寫進 ECU，其餘的表照編輯器現在的內容。
     * 編輯器在寫入、整份讀回驗證**之後**才換成原廠值（[writeImage]）；之前任何一步沒過（不准寫、身分變了、寫入失敗）編輯器都不動。
     * 原廠檔自己的內容照原樣寫（兩個互斥的功能在原廠檔裡都開著也照寫，同寫回備份）；但有些表會保留 ECU 現值，
     * 原廠值跟保留的值混出新的互斥組合時不開始（[writeImage]）。
     */
    internal fun writeStockImage(scope: CoroutineScope, stock: Tune) = writeImage(scope, stock)

    /**
     * 整包寫入 ECU flash、整份讀回驗證。[stock]＝null：存進 ECU（寫編輯器的內容）；否則是還原原廠調校（[writeStockImage]）。
     * 要寫的內容先做成一份**獨立的映像**（[source]），不動編輯器：
     * - 存進 ECU：映像就是編輯器（同一個物件）。
     * - 還原原廠：編輯器的複本、把原廠檔有的表換成原廠值。寫入驗證通過才把這些表換進編輯器；開始前被擋下、中途失敗，
     *   編輯器都還是使用者原本的內容（之前是先換進編輯器才檢查，被擋下時畫面已經是原廠值、原本沒存的內容也找不回來）。
     * 功能互斥（[xb.link.Interlocks.newConflicts]）：整包寫入照映像寫、不經過即時調校的逐表互斥，
     * 這次寫入會把某個功能打開、它的衝突對象在要寫的內容裡卻還開著，就不開始。
     * - 存進 ECU：任何一組都擋。
     * - 還原原廠：寫完之後兩邊的值都跟原廠檔一樣的不擋（那是原廠檔自己的組合，照原樣寫）；只要有一邊寫完不是原廠檔的值——
     *   保留的 ECU 現值、整包寫入不帶的表、原廠檔沒有而照編輯器寫的表——就擋：那是原廠檔跟別的值混出來的組合，
     *   原廠檔裡沒有、ECU 上原本也沒有（例：寬域閉迴路被拒過、在 ECU 上開著，原廠檔把自動調校打開）。
     * 「寫完之後的值」只算整包寫入真的會帶的表（[xb.link.Amc.packedIds]）；不帶的表拿 ECU 現值算。
     * 檢查用的是**套完保留規則之後**的內容（[keepsEcuValue]：被拒、沒確認、鎖著等重讀、改成超出範圍的表都保留 ECU 現值），
     * 開始前用快取算一次（被擋下時什麼都沒寫、即時調校照常），拿到連線、整份重讀之後再用 ECU 現值算一次。
     */
    private fun writeImage(scope: CoroutineScope, stock: Tune?) {
        val p = state.ecu as? EcuPhase.Live ?: return
        val tune = state.tune ?: return
        if (!admitWrite()) return
        if (!p.snapshot.complete) { state.error = tr("ecu.err.incomplete", p.snapshot.failed.size); return }
        if (!p.link.wholeImageEnabled) { state.error = tr("ecu.err.connectionChanged"); return }
        // 整包寫入真的會帶的表（AMC 內容）。檔案裡有、ECU 上讀得到，但不在裡面的表整包寫入改不到：互斥檢查拿它在 ECU 上的值算，
        // 還原原廠也不拿原廠值蓋它（寫不進去，寫完讀回還會對不上）。連線時已經驗過表格配置，這裡算不出來就不開始
        val flashed = try { Amc.packedIds(tune) } catch (e: Exception) { state.error = tr("ecu.err.layout", e.message); return }
        // 還原原廠：原廠值放進編輯器的複本，編輯器先不動
        val stockIds = ArrayList<Int>()
        val source = if (stock == null) tune else {
            val copy = Tune(tune.definitions, tune.scales, xb.tune.TuneFile.parse(tune.toXml()), tune.attachedDefinitions)
            for ((absId, t) in stock.file.tables) {
                if (t.attached || absId !in flashed || copy.definition(absId) == null || copy.rows(absId) == null) continue
                val rows = stock.rows(absId) ?: continue
                if (copy.loadRows(absId, rows)) stockIds += absId
            }
            state.ecuLog("Stock tune prepared: ${stockIds.size} tables")
            copy
        }
        val interlocks = xb.link.Interlocks.of(p.link.platform)
        fun first(rows: List<LongArray>?): Long? = rows?.firstOrNull()?.firstOrNull()
        // 這次寫入新開出的互斥組合裡要擋的第一組；[new]＝寫完之後 ECU 上每張表第一格的值。
        // 還原原廠：寫完之後兩邊的值都跟原廠檔一樣的那一組不擋——那是原廠檔自己的組合（看值，不看值是從哪裡來的）
        fun blocked(old: (Int) -> Long?, new: (Int) -> Long?): Pair<Int, Int>? = interlocks.newConflicts(old, new).firstOrNull { (on, still) ->
            stock == null || !listOf(on, still).all { id -> new(id).let { v -> v != null && v == first(stock.rows(id)) } }
        }
        fun interlockError(on: Int, still: Int) = tr(if (stock == null) "ecu.err.interlock" else "ecu.err.stockInterlock",
            tune.definition(on)?.let(state::title) ?: on, tune.definition(still)?.let(state::title) ?: still)
        run {
            val kept = p.live.ecuOverrides().keys + p.link.refusedCalibrationObjects.map { it - EcuSync.TABLE_BASE }
            // 寫完之後還是 ECU 現值的表：整包寫入不帶的、保留的
            fun keeps(id: Int) = id !in flashed || id in kept || keepsEcuValue(source, id, p.live.ecuRows(id))
            blocked(old = { first(p.live.ecuRows(it)) }, new = { first(if (keeps(it)) p.live.ecuRows(it) else source.rows(it)) })
                ?.let { (on, still) -> state.error = interlockError(on, still); return }
        }
        state.entry = null
        state.ecu = EcuPhase.Writing(p, tr("ecu.flash"), 0, 0)
        job = scope.launch {
            try {
                p.backup.verify()
                check(p.backup.generation == p.link.generation) { tr("ecu.err.connectionChanged") }
                stopLive(p)
                val preserve = (p.live.ecuOverrides().keys + p.link.refusedCalibrationObjects.map { it - EcuSync.TABLE_BASE }).toMutableSet()
                val refused = p.live.states.value.filterValues { it is LiveTuning.TableState.Refused }.keys +
                    p.link.refusedCalibrationObjects.map { it - EcuSync.TABLE_BASE }
                p.link.amcExclusive {
                    val before = EcuSync.readAll(p.link, source)
                    val reason = EcuSync.compatibility(before.identity, p.link.platform, source)
                    check(reason == null) { tr("ecu.err.compatibility", reason) }
                    check(before.complete) { tr("ecu.err.incomplete", before.failed.size) }
                    for (d in EcuSync.differences(before, source)) if (keepsEcuValue(source, d.def.absId, before.rows(d.def.absId))) preserve += d.def.absId
                    val overrides = preserve.associateWith { before.rows(it) ?: error("Table $it could not be read") }
                    val expected = Tune(source.definitions, source.scales, xb.tune.TuneFile.parse(source.toXml()), source.attachedDefinitions)
                    for ((id, rows) in overrides) check(expected.loadRows(id, rows))
                    // 用剛讀回的 ECU 現值再確認一次（開始前是用快取算的）：不新開出互斥的組合（還原原廠：原廠檔自己的組合不算）。
                    // 整包寫入不帶的表寫完還是 ECU 現值，不拿映像裡的值算
                    blocked(old = { first(before.rows(it)) }, new = { first(if (it in flashed) expected.rows(it) else before.rows(it)) })
                        ?.let { (on, still) -> error(interlockError(on, still)) }
                    val packed = Amc.pack(expected)
                    // 交易邊界：讀回、比對花了幾秒；這時候背景時間用完或在關程式就不開始送（什麼都還沒寫）
                    writeAdmission()?.let { throw IllegalStateException(it) }
                    val after = Amc.write(p.link, packed, log = { state.ecuLog(it) }) { d, t -> state.ecu = EcuPhase.Writing(p, tr("ecu.flash"), d, t) }
                    // 寫完的整份讀回要是同一顆的：最後一塊收下之後換了 ECU，讀回的值不能拿來驗證、換進編輯器（進復原提示，同驗證不過）
                    check(p.link.generation == p.backup.generation) { tr("ecu.err.connectionChanged") }
                    val left = EcuSync.differences(after, expected)
                    check(after.complete && left.isEmpty()) { tr("ecu.err.verifyFull", after.failed.size, left.size) }
                    // 還原原廠：寫進去、整份讀回一致了，這時才把原廠值換進編輯器。這幾張表之前的復原紀錄一起作廢（[Tune.adoptRows]，
                    // 同還原備份）：那些是還原之前的整張內容，留著的話之後按復原，會把還原前的舊值整張送回 ECU（保留 ECU 現值的表走下面）
                    // 只換真的寫進去（[stockIds] 只收整包寫入會帶的表）、整份讀回裡有、確認過跟映像一致的表：原廠檔裡整包寫入不帶的表
                    //（EEPROM 群組、這個版本不打包的表）不寫，就不換進編輯器（換了的話之後存檔會把沒寫進 ECU 的值帶進檔案）
                    val verified = after.ok.mapTo(HashSet()) { it.def.absId }
                    for (id in stockIds) if (id in verified) expected.rows(id)?.let { check(tune.adoptRows(id, it)) { "stock rows do not fit table $id" } }
                    // 保留 ECU 現值的表（被拒、沒照收、沒確定寫進去、清除學習值後鎖著沒重讀到的）：編輯器換成 ECU 的值，
                    // 這幾張表之前的復原紀錄作廢（[Tune.adoptRows]）——不然之後按復原，會把 ECU 不收的值或清除前的學習值整張送回 ECU
                    for ((id, rows) in overrides) tune.adoptRows(id, rows)
                    // 整包寫入涵蓋每一張表、整份讀回一致：之前被擋下沒送的修改，現在不是寫進去了就是換成 ECU 現值，不再算未確認
                    droppedEdits = false
                    // 拒絕標記跨整包寫入保留，不能改走另一條路送同一張表。
                    refused.forEach { id -> p.link.revokeCalibrationObject(EcuSync.TABLE_BASE + id) }
                    startLive(p.link, p.snapshot, p.backup, after, startMonitor = false)
                    state.contentChanged()
                    state.message = tr("msg.flashed", packed.tables) + if (overrides.isNotEmpty()) tr("msg.flashed.overrides", overrides.size) else ""
                }
                monitorChannelsChanged()
            } catch (e: Exception) { recovery(p, tr("ecu.flash"), e) } finally { afterWrite() }
        }
    }

    /**
     * 整包寫入時這張表要不要保留 ECU 現值：[image] 裡有格子跟 ECU（[ecu]）不同、而且改成的值超出定義檔範圍。
     * ECU 上原本就超出範圍、沒改的格子不算。開始前的互斥檢查和拿到連線後的保留計算用同一條。
     */
    private fun keepsEcuValue(image: Tune, absId: Int, ecu: List<LongArray>?): Boolean {
        val def = image.definition(absId) ?: return false
        val mine = image.rows(absId) ?: return false
        ecu ?: return false
        return mine.indices.any { r -> mine[r].indices.any { c -> mine[r][c] != ecu.getOrNull(r)?.getOrNull(c) && Convert.isOutOfRange(def, mine[r][c]) } }
    }

    /** 還原原廠調校的準備結果：官方原廠檔，和編輯器目前內容不同的表數（只算連線時 ECU 讀得到的表）。 */
    class StockOffer(val stock: xb.container.OfficialStock.Stock, val differing: Int, val identity: String,
                     internal val link: EcuLink, internal val generation: Long)

    /**
     * 準備好的提案（還原原廠、QB）只對準備時的那條連線、那一次登入、那顆 ECU 有效：
     * 斷線重連、換了一顆 ECU 都要重新準備（[clearOffers]）。
     */
    private fun offerValid(link: EcuLink, generation: Long): Boolean =
        loggedInLink === link && link.generation == generation

    /** 準備中的工作（下載官方檔、問定位權限）。斷線、收尾時取消。 */
    private val preparations = LinkedHashSet<Job>()

    private fun clearOffers() {
        stockOffer = null
        qbOffer = null
    }

    private fun cancelPreparations() {
        locked(preparations) { preparations.toList() }.forEach { it.cancel() }
        clearOffers()
    }

    /**
     * 開一個準備工作。[done] 在工作結束時一定會叫到（包括還沒開始跑就被取消、協程本體的 finally 沒機會執行的情況），
     * 用來清掉 loading 狀態。
     */
    private fun prepare(scope: CoroutineScope, done: () -> Unit = {}, block: suspend CoroutineScope.() -> Unit): Job {
        val j = scope.launch(block = block)
        locked(preparations) { preparations += j }
        j.invokeOnCompletion { locked(preparations) { preparations -= j }; done() }
        return j
    }

    /** 每次開始準備原廠／QB 加一：完成通知只清自己這一輪的 loading，不會清掉後來開始的那一輪。 */
    private var stockRound = 0
    private var qbRound = 0

    /** 下載中／準備好的原廠調校；null＝沒在做。 */
    var stockOffer: StockOffer? by androidx.compose.runtime.mutableStateOf(null); private set
    var stockLoading: Boolean by androidx.compose.runtime.mutableStateOf(false); private set

    /**
     * 還原原廠調校第一步：下載這顆 ECU 同平台、同 V／C／Table_ID 的官方原廠檔並驗證（[xb.container.OfficialStock.forEcu]），
     * 算出跟編輯器目前內容不同的表（只算連線時 ECU 讀得到的）。版本對不上就不給（換版本要整顆 QB）。只在即時調校中、備份完整時可用。
     */
    fun prepareStock(scope: CoroutineScope) {
        val p = state.ecu as? EcuPhase.Live ?: return
        if (refusing || stockLoading) return
        val link = p.link
        val gen = link.generation
        if (!p.snapshot.complete) { state.error = tr("ecu.err.incomplete", p.snapshot.failed.size); return }
        val platform = p.link.platform ?: run { state.error = tr("ecu.err.noPlatform"); return }
        val id = p.snapshot.identity
        val v = id.v; val c = id.c; val tid = id.tableId
        if (v == null || c == null || tid == null) { state.error = tr("ecu.err.noIdentity"); return }
        val pack = state.pack ?: return
        stockLoading = true; stockOffer = null
        val round = ++stockRound
        prepare(scope, done = { if (stockRound == round) stockLoading = false }) {
            try {
                val stock = withContext(ioDispatcher) {
                    xb.container.OfficialStock.forEcu(EcuSync.mapTypeOf(platform), v, c, tid, pack, state.tuneContainer)
                }
                val reason = EcuSync.compatibility(id, platform, stock.opened.tune)
                check(reason == null) { tr("stock.err.version", reason) }
                Amc.pack(stock.opened.tune)
                // 跟編輯器目前的內容比：即時調校中編輯器跟著 ECU，連線後的修改（含還沒送出、ECU 不收的）也算進去
                val now = state.tune ?: error("no tune")
                // 只算 ECU 有讀到的表（直接連線產生的檔案裡，沒讀到的表還是版型的值，不算）
                val differing = stockDiffering(now, stock.opened.tune, p.snapshot)
                // 下載期間斷線、重連或換了 ECU：這份結果不屬於現在這顆，不發布。身分從 ECU 重讀（連線時的快取可能已經舊了）
                if (!offerValid(link, gen) || state.ecu !== p || EcuSync.identity(link).label() != id.label() || !offerValid(link, gen)) {
                    state.ecuLog("Stock tune dropped: the connection or the ECU changed while preparing"); return@prepare
                }
                stockOffer = StockOffer(stock, differing, id.label(), link, gen)
                state.ecuLog("Stock tune ready: ${stock.name}${if (stock.checksumVerified) "" else " (no official checksum)"}")
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                state.error = tr("stock.err", e.message ?: e::class.simpleName)
            }
        }
    }

    fun cancelStock() { stockOffer = null }

    /**
     * 還原原廠調校第二步：原廠值整包寫進 ECU flash、完整讀回驗證（[writeStockImage]，被 ECU 拒絕的表照舊保留 ECU 的值），
     * 驗證通過才把原廠值換進編輯器。
     */
    fun applyStock(scope: CoroutineScope) {
        val offer = stockOffer ?: return
        stockOffer = null
        if (state.tune == null) return
        val p = state.ecu as? EcuPhase.Live ?: return
        if (!admitWrite()) return
        // 先確認提案屬於現在這條連線、這顆 ECU
        if (p.link !== offer.link || !offerValid(offer.link, offer.generation) || p.snapshot.identity.label() != offer.identity) {
            state.error = tr("ecu.err.offerStale"); return
        }
        // 連線時讀到的身分可能已經舊了：從 ECU 重讀一次、還是同一顆才開始（之後整包寫入前還會再讀一次）
        stockLoading = true
        val round = ++stockRound
        prepare(scope, done = { if (stockRound == round) stockLoading = false }) {
            try {
                val now = EcuSync.identity(p.link).label()
                if (state.ecu !== p || now != offer.identity || !offerValid(offer.link, offer.generation)) {
                    state.ecuLog("Stock tune not applied: the ECU identity is now $now (prepared for ${offer.identity})")
                    state.error = tr("ecu.err.offerStale"); return@prepare
                }
                if (!admitWrite()) return@prepare
                state.ecuLog("Stock tune: writing ${offer.stock.name}")
                writeStockImage(scope, offer.stock.opened.tune)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                state.error = tr("stock.err", e.message ?: e::class.simpleName)
            }
        }
    }

    // ---- QB 整顆燒錄（實驗功能） ----

    /** 準備好的 QB：要燒的官方韌體與原廠檔，和送出的計畫。 */
    class QbOffer(
        val vehicle: String, val firmware: String, val stock: String, val fromC: Int?, val toC: Int,
        internal val plan: List<QuickBurn.Group>, internal val ioChecksum: Int, internal val calChecksum: Int, internal val calLength: Int,
        internal val ioLength: Int, internal val link: EcuLink, internal val generation: Long, internal val identity: String,
    ) {
        val groups: Int get() = plan.size
        val frames: Int get() = plan.sumOf { it.frames.size }
        /** 粗估分鐘數（每幀約 4 ms）。 */
        val minutes: Int get() = (frames * 4 / 60_000) + 1
    }

    var qbOffer: QbOffer? by androidx.compose.runtime.mutableStateOf(null); private set

    /** 背景保活。 */
    internal var keepAliveStart: suspend (log: (String) -> Unit, lost: (String) -> Unit) -> String? = { log, lost -> qbKeepAliveStart(log, lost) }
    internal var keepAliveStop: suspend () -> Unit = { qbKeepAliveStop() }

    /** 測試用：直接放一份 QB 計畫（不下載官方檔）。 */
    internal fun offerQbForTest(o: QbOffer) { qbOffer = o }
    var qbLoading: Boolean by androidx.compose.runtime.mutableStateOf(false); private set

    /**
     * QB 第一步：依 ECU 的平台與車種代號（Table_ID）從官方 QB 清單取最新的條目，下載韌體包與原廠檔（都核對清單的 md5），
     * 解開韌體、檢查燒錄區段，算好整份計畫（[QuickBurn]）。不送任何東西到 ECU。
     */
    fun prepareQb(scope: CoroutineScope) {
        val link = loggedInLink ?: return
        if (!quickBurnAvailable || !state.settings.qbEnabled || qbLoading) return
        val platform = link.platform ?: run { state.error = tr("ecu.err.noPlatform"); return }
        val pack = state.pack ?: return
        val container = state.tuneContainer ?: run { state.error = tr("qb.err", tr("qb.err.keys")); return }
        if (refusing) return
        val gen = link.generation
        qbLoading = true; qbOffer = null
        val round = ++qbRound
        qbPreparation = prepare(scope, done = { if (qbRound == round) qbLoading = false }) {
            try {
                // iPad：燒錄期間要在背景保活，先確定拿得到定位權限（還沒問過會跳詢問；離開前景或逾時就當沒拿到）
                qbBackgroundBlocker()?.let { throw IllegalStateException(it) }
                val id = EcuSync.identity(link)
                val tid = id.tableId ?: throw IllegalStateException(tr("ecu.err.noIdentity"))
                val mapType = EcuSync.mapTypeOf(platform)
                val offer = withContext(ioDispatcher) {
                    val source = xb.container.OfficialStock.Source.ofMapType(mapType)
                        ?: throw IllegalStateException(tr("qb.err.platform", platform.label))
                    val list = xb.container.OfficialStock.fetchList(source, container)
                    val entry = list.find(tid) ?: throw IllegalStateException(tr("qb.err.vehicle", tid))
                    val (fwName, fwContainer) = xb.container.OfficialStock.firmware(source, entry)
                    val img = QuickBurn.parseHex(container.decrypt(fwContainer).decodeToString())
                    QuickBurn.zones(img)
                    // 原廠檔用同一份清單的同一條目（不再抓一次清單：兩次之間官方更新的話，韌體與原廠檔會分屬不同版本）
                    val stock = xb.container.OfficialStock.baseline(list, entry, tid, pack, container)
                    val tune = stock.opened.tune
                    val io = xb.tune.TuneFile.ioConfigBytes(tune.file.ioConfig)
                    val cal = Amc.pack(tune).data
                    val seed = { xb.crypto.XbCrypto.secureRandom.nextBytes(16) }
                    val plan = QuickBurn.firmwarePlan(img, seed()) + QuickBurn.dataPlan(io, 0x34) + QuickBurn.dataPlan(cal, 0x30, tune.file.cCode, seed())
                    QbOffer("${entry.vehicle} ${entry.styleEn}".trim(), fwName, entry.file, id.c, tune.file.cCode, plan,
                        io.fold(0) { a, b -> (a + (b.toInt() and 0xFF)) and 0xFFFF }, cal.fold(0) { a, b -> (a + (b.toInt() and 0xFF)) and 0xFFFF }, cal.size, io.size,
                        link, gen, id.label())
                }
                if (!offerValid(link, gen) || EcuSync.identity(link).label() != offer.identity) { state.ecuLog("QB plan dropped: the connection changed while preparing"); return@prepare }
                qbOffer = offer
                state.ecuLog("QB ready: ${offer.firmware} + ${offer.stock}, ${offer.groups} groups")
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                state.error = tr("qb.err", e.message ?: e::class.simpleName)
            }
        }
    }

    /** 準備 QB 的工作（下載、等定位權限）；對話框按取消就停掉它。 */
    private var qbPreparation: Job? = null

    fun cancelQb() { qbOffer = null }

    /** 對話框取消：停掉還在準備的 QB（包括正在等定位權限的回答），清掉計畫。 */
    fun cancelQbPrepare() {
        qbPreparation?.cancel(); qbPreparation = null
        qbOffer = null
    }

    /**
     * QB 第二步：整顆燒錄（韌體 → IO → 校正），每組等 ECU 確認才往下；完成後核對 IO 與校正的總和，斷線，請使用者關電門重開。
     * 在 App 層的 scope 跑，不能中斷。失敗時 ECU 可能停在 bootloader，要再燒一次。
     */
    fun runQb(scope: CoroutineScope) {
        if (!quickBurnAvailable) return
        val offer = qbOffer ?: return
        qbOffer = null
        val phase = state.ecu
        val link = loggedInLink ?: return
        if (!admitWrite()) return
        if (link !== offer.link || !offerValid(offer.link, offer.generation)) { state.error = tr("ecu.err.offerStale"); return }
        state.entry = null
        // 先是「準備開始」：一直到第一幀真的送出之前（等保活、停即時調校、等連線鎖）都還沒動到 ECU，
        // 進背景照一般收尾、斷線可以取消。第一幀送出的那一刻（[EcuLink.quickBurn] 的 onStart）才變成不能中斷的燒錄。
        val starting = EcuPhase.Burning(link, 0, offer.groups, starting = true)
        qbOrigin = phase as? EcuPhase.Live
        state.ecu = starting
        qbKeepAliveLost = null
        locked(qbGate) { qbAbort = false; qbCommitted = false }
        job = scope.launch {
            // 第一幀送出時在收送的執行緒設；之後只在這個協程讀
            var sent = false
            var liveStopped = false
            /**
             * 沒送出任何一幀就結束：ECU 沒動過。即時調校還在、連線也還在就回到原本的畫面；否則收線、請使用者重新連線。
             * 原本在即時調校、連線卻斷了（例如等保活時 EOF）：跟即時調校中斷線一樣收尾（[watchLink]）——停掉即時調校的計時與驗證、
             * 關傳輸；有沒確認的表就轉 [EcuPhase.Recovery]（提示用備份重新連線），沒有才轉 Failed。
             */
            suspend fun notStarted(why: String?) = withContext(NonCancellable) {
                if (!liveStopped && link.open.value && state.ecu === starting) state.ecu = phase
                else {
                    val live = phase as? EcuPhase.Live
                    val unconfirmed = live?.live?.hasUnsent() == true
                    if (live != null && !liveStopped) runCatching { stopLive(live) }
                    runCatching { link.close() }
                    state.liveValues = null
                    if (state.ecu === starting || phaseLink(state.ecu) === link) {
                        cancelPreparations()
                        val reason = why ?: tr("ecu.err.linkLost")
                        state.ecu = if (live != null && unconfirmed) EcuPhase.Recovery(tr("ecu.err.recovery", tr("ecu.live"), reason, live.backup.path))
                            else EcuPhase.Failed(tr("qb.err", reason))
                        if (live != null) state.ecuLog("QB not started; live tuning closed${if (unconfirmed) " with unconfirmed tables" else ""}")
                    }
                }
                if (why != null) { state.ecuLog("QB not started: $why"); state.error = tr("qb.err", why) }
            }
            try {
                // 燒錄前再讀一次身分：準備之後換了 ECU 就不燒
                val blocker = if (EcuSync.identity(link).label() != offer.identity) tr("ecu.err.offerStale")
                    // iPad：先確定背景保活真的開起來（收到第一筆新的定位），才往下；開不起來就什麼都不送，回到原本的連線
                    else keepAliveStart({ state.ecuLog(it) }) { why ->
                        qbKeepAliveLost = why
                        // 燒錄中保活掉了（權限收回、定位出錯）：燒錄不能停，提醒留在前景（還沒開始的話，第一幀前的檢查會擋下）
                        state.ecuLog("QB keep-alive lost: $why")
                        state.message = tr("ios.qbKeepAliveLost", why)
                    } ?: qbBoundary(link, offer, starting)
                if (blocker != null) { notStarted(blocker); return@launch }
                // 停掉即時調校（還是「準備開始」：這段期間收尾、斷線仍可取消）
                if (phase is EcuPhase.Live) { liveStopped = true; runCatching { stopLive(phase) } }
                state.ecuLog("QB start: ${offer.firmware} + ${offer.stock}")
                try {
                    link.quickBurn(offer.plan, progress = { d, t -> state.ecu = EcuPhase.Burning(link, d, t) },
                        // 第一幀的交易邊界：拿到送幀鎖之後（排在心跳後面等的也算）、寫入准入通過之後、交給傳輸之前，保活、收尾、連線與提案全部在這裡重新確認。
                        // 判斷與「開始燒」（[qbCommitted]）在同一把鎖裡（[qbGate]）：斷線、收尾、關程式要嘛先擋下這裡，要嘛看到已經開始而等它燒完
                        boundary = { locked(qbGate) { if (qbAbort) tr("ecu.writesStopped") else qbBoundary(link, offer, starting) ?: run { qbCommitted = true; null } } },
                        onStart = {
                            sent = true
                            link.disableCalibration()
                            state.ecu = EcuPhase.Burning(link, 0, offer.groups)
                        })
                } catch (e: WriteNotAdmittedException) {
                    if (sent) throw e
                    notStarted(e.message); return@launch
                }
                kotlinx.coroutines.delay(1500)
                // 燒完的核對也綁這次燒錄的連線世代：換了 ECU 之後讀到的不是剛燒的那一顆的
                val io = link.ioHeader(offer.generation)
                val cal = link.calibrationHeader(offer.toC, offer.calLength, offer.generation)
                // IO 要完全一樣、校正長度要一樣；校正總和不同不算失敗（ECU 開機後照 MAP 套用騎乘按鈕的值，見 QuickBurn.verdict）
                val ioOk = io.size == offer.ioLength && io.checksum == offer.ioChecksum
                check(ioOk && cal.size == offer.calLength) {
                    tr("qb.err.verify", io.checksum.toString(16), offer.ioChecksum.toString(16), cal.checksum.toString(16), offer.calChecksum.toString(16))
                }
                val calSame = cal.checksum == offer.calChecksum
                state.ecuLog("QB acknowledged; IO matches; calibration sum ${cal.checksum.toString(16)} (sent ${offer.calChecksum.toString(16)})")
                link.close()
                state.ecu = null
                state.liveValues = null
                state.message = tr("qb.done") + if (calSame) "" else "\n\n" + tr("qb.calDiffers")
            } catch (e: Exception) {
                if (!sent) {
                    // 還沒送任何一幀：ECU 沒動過（收尾、斷線取消時由它們接著收掉）
                    if (e is CancellationException) withContext(NonCancellable) {
                        if (liveStopped) { runCatching { link.close() }; state.liveValues = null }
                        else if (state.ecu === starting) state.ecu = phase
                    } else notStarted(e.message ?: e::class.simpleName)
                } else withContext(NonCancellable) {
                    runCatching { link.close() }
                    state.liveValues = null
                    val msg = tr("qb.failed", e.message ?: e::class.simpleName)
                    state.ecuLog(msg)
                    state.ecu = EcuPhase.Failed(msg)
                }
                if (e is CancellationException) throw e
            } finally {
                locked(qbGate) { qbCommitted = false }
                withContext(NonCancellable) { keepAliveStop() }
                qbOrigin = null
                afterWrite()
            }
        }
    }

    /**
     * QB 開始燒的那一刻跟斷線／收尾／關程式之間的互斥：第一幀前的檢查在這把鎖裡確認 [qbAbort] 沒設、才設 [qbCommitted]；
     * [tearDown] 在這把鎖裡設 [qbAbort]、讀 [qbCommitted]。所以兩邊一定有一邊先：先收線就一幀都不送，先開始就等它燒完。
     */
    private val qbGate = Any()
    /** QB 開始前的即時調校畫面（還在「準備開始」時收尾，用它判斷要不要給備份提示）。畫面執行緒用。 */
    @kotlin.concurrent.Volatile private var qbOrigin: EcuPhase.Live? = null
    @kotlin.concurrent.Volatile private var qbAbort = false
    @kotlin.concurrent.Volatile private var qbCommitted = false

    /** QB 期間保活掉了的原因（null＝沒掉）。保活的回呼（主執行緒）設，第一幀前的檢查（收送的執行緒）讀。 */
    @kotlin.concurrent.Volatile private var qbKeepAliveLost: String? = null

    /**
     * QB 第一幀之前的條件（回 null＝可以開始）。在收送的執行緒、拿著連線鎖呼叫：只讀 volatile 旗標、連線狀態與保活狀態。
     * 收尾、關程式、背景時間用完、保活掉了、連線斷了或換了、畫面已經不是這次的「準備開始」，都不開始。
     */
    private fun qbBoundary(link: EcuLink, offer: QbOffer, starting: EcuPhase.Burning): String? = when {
        settling || closing || stopNewWrites || finisherJob?.isCompleted == false -> tr("ecu.writesStopped")
        qbKeepAliveLost != null -> tr("ios.qbKeepAliveLost", qbKeepAliveLost ?: "")
        !qbKeepAliveActive() -> tr("ios.qbKeepAliveLost", "-")
        !link.open.value -> tr("ecu.err.linkLost")
        link.generation != offer.generation -> tr("ecu.err.offerStale")
        state.ecu !== starting -> tr("ecu.err.offerStale")
        else -> writeAdmission()
    }

    /** 只還原這次連線已驗證的完整備份；逐列寫入、逐列讀回，不走 AMC。 */
    fun restore(scope: CoroutineScope, file: Path) {
        val p = state.ecu as? EcuPhase.Live ?: return
        val tune = state.tune ?: return
        if (!admitWrite()) return
        if (!p.snapshot.complete) { state.error = tr("ecu.err.incomplete", p.snapshot.failed.size); return }
        if (!p.link.calibrationEnabled) { state.error = tr("ecu.err.connectionChanged"); return }
        try {
            p.backup.verify()
            check(p.backup.matches(file)) { tr("ecu.err.restoreOriginal") }
        } catch (e: Exception) { state.error = tr("ecu.err.restore", e.message); return }
        state.entry = null
        state.ecu = EcuPhase.Writing(p, tr("ecu.restoreWith", file.name), 0, p.snapshot.ok.size)
        job = scope.launch {
            try {
                stopLive(p)
                val refused = p.live.states.value.filterValues { it is LiveTuning.TableState.Refused }.keys +
                    p.link.refusedCalibrationObjects.map { it - EcuSync.TABLE_BASE }
                val original = p.snapshot.ok.filter { it.def.absId !in refused }.associate { it.def.absId to it.rows.map { row -> row.copyOf() } }
                p.link.exclusive {
                    check(p.backup.generation == p.link.generation) { tr("ecu.err.connectionChanged") }
                    val reason = EcuSync.compatibility(EcuSync.identity(p.link), p.link.platform, tune)
                    check(reason == null) { tr("ecu.err.compatibility", reason) }
                    val now = EcuSync.readAll(p.link, tune)
                    check(now.complete) { tr("ecu.err.incomplete", now.failed.size) }
                    writeAdmission()?.let { throw IllegalStateException(it) }
                    val restoring = LiveTuning(p.link, tune, now, scope, log = { state.ecuLog(it) }, editor = liveEditor(tune), connection = liveConnection(p.link))
                    // 學習開關先關、最後寫回（[xb.link.Learning]）；儀表鈕改的開關表先還原
                    val learning = xb.link.Learning.tables(p.link.platform)
                    val dash = rx.protocol.DashFn.entries.mapNotNull { fn -> p.link.platform?.let { rx.protocol.DashTable.index(it.node, fn) } }
                        .filter { it in 0x3000..0x3FFF }.map { it - 0x3000 }.toSet()
                    // 被取消時也要等通道上那件事真的停了才放開連線的鎖（close 會等它）
                    val report = try { restoring.restore(original, recheck = dash, learning = learning) } finally { withContext(NonCancellable) { restoring.close() } }
                    // 編輯器換成備份的值；這幾張表之前的復原紀錄作廢（[Tune.adoptRows]）：還原之後按復原，不會把還原前
                    // （含清除學習值後鎖著沒重讀到）的整張舊內容送回 ECU
                    for (id in report.restored + report.unchanged) original[id]?.let { tune.adoptRows(id, it) }
                    state.contentChanged()
                    check(report.ok) { tr("ecu.err.restoreRows", report.restored.size, report.failed.size) }
                    val after = EcuSync.readAll(p.link, tune)
                    check(after.complete) { tr("ecu.err.incomplete", after.failed.size) }
                    // 最後整份讀回也要跟備份一致（跳過的被拒表除外）：逐張確認之後 ECU 又改了值，不能報成功。
                    // 備份裡學習是開著的：還原最後把它開回來，ECU 之後自己改油表是正常的；其他表在學習關著時已逐張確認，這裡只比學習開關。
                    val resumed = learning.any { id -> original[id]?.any { row -> row.any { it != 0L } } == true }
                    val checked = if (resumed) original.filterKeys { it in learning } else original
                    val drift = checked.count { (id, rows) -> after.rows(id)?.let { got -> rows.size != got.size || rows.indices.any { !rows[it].contentEquals(got[it]) } } ?: true }
                    check(drift == 0) { tr("ecu.err.restoreDrift", drift) }
                    refused.forEach { p.link.revokeCalibrationObject(EcuSync.TABLE_BASE + it) }
                    startLive(p.link, p.snapshot, p.backup, after, startMonitor = false)
                    state.message = tr("msg.restoredRows", report.restored.size, report.unchanged.size, refused.size)
                }
                monitorChannelsChanged()
            } catch (e: Exception) { recovery(p, tr("ecu.restoreWith", file.name), e) } finally { afterWrite() }
        }
    }

    private suspend fun recovery(p: EcuPhase.Live, what: String, e: Exception) {
        withContext(NonCancellable) {
            p.link.disableCalibration()
            p.live.close()
            runCatching { p.monitor?.stop() }
            p.link.close()
            state.liveValues = null
            clearOffers()
            val message = tr("ecu.err.recovery", what, e.message ?: e::class.simpleName, p.backup.path)
            state.ecu = EcuPhase.Recovery(message)
            state.ecuLog(message)
        }
        if (e is CancellationException) throw e
    }

    /** 編輯器改了 [absId]。 */
    fun edited(absId: Int) {
        val p = state.ecu as? EcuPhase.Live ?: return
        // 收尾中、背景時間用完、或平台現在不能寫：這筆修改不送（編輯器裡留著），收尾回報未確認、重連時會看到差異。
        // 斷線途中（收尾的 link.close 先撤銷校正權限、再等背景工作）畫面還是 Live：這時的修改一樣沒送，也要記下來
        if (refusing || !p.link.calibrationEnabled || p.live.closed) { droppedEdits = true; return }
        val l = p.live
        writeBlocker()?.let { droppedEdits = true; state.message = it; return }
        l.onEdited(absId)
    }

    /** 全寫（XTune 油圖頁的「全寫」）：這張表每一列都送進 ECU，不等停手。 */
    fun writeTable(scope: CoroutineScope, absId: Int) {
        if (!admitWrite()) return
        val p = state.ecu as? EcuPhase.Live ?: return
        val l = live ?: return
        val def = state.tune?.definition(absId) ?: return
        if (!l.writable(absId)) { state.message = tr("msg.tableNotWritable", state.title(def)); return }
        scope.launch {
            // 回傳這次全寫的結果（不是事後的畫面狀態：讀回不同之後背景同步會把狀態改成已同步，不能因此說成每一列都寫進去了）
            val st = try { liveOperation(p) { l.writeTable(absId) } } catch (e: CancellationException) { throw e } catch (e: Exception) {
                state.message = tr("msg.tableNotWritable", state.title(def)); return@launch
            }
            state.message = when (st) {
                null -> tr("msg.tableNotWritable", state.title(def))
                LiveTuning.TableState.Synced -> tr("msg.wroteTable", state.title(def))
                is LiveTuning.TableState.Mismatch ->
                    if (st.editorUpdated) tr("msg.wroteTable.differs", state.title(def), st.cells) else tr("msg.wroteTable.differsKept", state.title(def), st.cells)
                LiveTuning.TableState.Pending -> tr("msg.wroteTable.notSent", state.title(def))
                else -> liveDetail(st) ?: liveBadge(st)?.first ?: ""
            }
        }
    }

    /** 全讀（XTune 的「全讀」）：從 ECU 重讀這張表，換進編輯器（可以復原）。 */
    fun readTable(scope: CoroutineScope, absId: Int) {
        val p = state.ecu as? EcuPhase.Live ?: return
        val l = live ?: return
        val tune = state.tune ?: return
        val def = tune.definition(absId) ?: return
        scope.launch {
            // 換進編輯器由 LiveTuning 經 [liveEditor] 在畫面的執行緒一次做完（清除學習值後鎖住的表這樣才解開；連線換了就不套）。
            // 讀不到（逾時、斷線）或換不進編輯器：報成讀表失敗（表若鎖著就維持鎖著）
            val r = try { liveOperation(p, write = false) { l.readTable(absId) } }
                catch (e: CancellationException) { throw e } catch (e: Exception) { Result.failure(e) }
            r.onSuccess { state.message = tr(if (it.changed) "msg.readTable" else "msg.readTable.same", state.title(def)) }
                .onFailure { state.message = tr("msg.readTableFailed", state.title(def), it.message) }
        }
    }

    private var registryFor: Any? = null
    private var registryCache: ChannelRegistry? = null

    /** 這份調校檔平台的即時通道名錄（定義檔裡的 Var）。定義檔讀不到就 null（沒有準星）。 */
    fun registry(): ChannelRegistry? {
        val s = state.session ?: return null
        val pack = state.pack ?: return null
        val key = pack to s.platform
        if (registryFor == key) return registryCache
        registryFor = key
        registryCache = runCatching { pack.text("ControlFile_${s.platform.definition}")?.let(ChannelRegistry::parse) }
            .onFailure { state.ecuLog("Live channels unavailable: ${it.message}") }.getOrNull()
        return registryCache
    }

    /** 功能專頁要看的即時變數（[calWatch]）。 */
    private var calVars: List<Int> = emptyList()

    /** 功能專頁開著時要看的變數；跟準星的通道一起上頻道表。 */
    fun calWatch(vars: List<Int>) {
        if (vars == calVars) return
        calVars = vars
        monitorChannelsChanged()
    }

    /** 要串的通道：每張有準星的表的軸變數，加上四角的值（有開的話），加上功能專頁要的。準星關掉也照串功能頁的。 */
    fun wantedChannels(): List<Int> {
        val t = state.tune ?: return emptyList()
        if (!state.scopeOn) return calVars
        val out = LinkedHashSet<Int>(calVars)
        for (d in t.definitions.tables.values) Scope.vars(d)?.let { (x, y) -> x?.let(out::add); y?.let(out::add) }
        if (state.scopeShowVars) out.addAll(state.scopeVars)
        return out.toList()
    }

    /** 準星設定或四角變數改了：照新的清單重寫頻道表（沒變就不動）。 */
    fun monitorChannelsChanged() {
        val m = (state.ecu as? EcuPhase.Live)?.monitor ?: return
        val sc = scope ?: return
        val want = wantedChannels()
        sc.launch { runCatching { if ((state.ecu as? EcuPhase.Live)?.monitor !== m) return@launch; if (want.isEmpty()) m.stop() else m.watch(want) }.onFailure { state.ecuLog("Live monitor: ${it.message}") } }
    }

    /** ECU 原值存成調校檔，放在 [AppState.ecuBackupDir]（預設設定資料夾/ecu-backups/）。原檔有加密且有金鑰就照樣加密。 */
    private fun saveBackup(snap: Snapshot, generation: Long): EcuBackup {
        check(snap.complete) { "incomplete ECU snapshot" }
        val s = state.session!!
        val dir = state.ecuBackupDir
        check(dir.isDirectory() || runCatching { fs.createDirectories(dir) }.isSuccess && dir.isDirectory()) { "cannot create backup directory" }
        val stamp = backupStamp()
        val text = EcuSync.backup(snap, s.tune, TuneIo.now())
        Amc.pack(Tune(s.tune.definitions, s.tune.scales, xb.tune.TuneFile.parse(text), s.tune.attachedDefinitions))
        val container = state.keys?.container
        val encrypt = s.encrypted && container != null
        val ext = if (encrypt) TuneIo.extension(s.tune) else "xml"
        val bytes = text.encodeToByteArray().let { if (encrypt) container.encrypt(it) else it }
        val f = writeNewFileSynced(dir, "ECU_${stamp}_${utf8Prefix(s.path.nameWithoutExtension, 120)}_", ".$ext", bytes)
        check(f.readBytes().contentEquals(bytes)) { "backup verification failed" }
        return EcuBackup(f, bytes, generation)
    }
}

/** [s] 開頭不超過 [maxBytes] 個 UTF-8 位元組的部分（不切開字元）：檔名有長度上限（多數檔案系統 255 位元組）。 */
internal fun utf8Prefix(s: String, maxBytes: Int): String {
    var bytes = 0
    var i = 0
    while (i < s.length) {
        val cp = if (s[i].isHighSurrogate() && i + 1 < s.length) 2 else 1
        val n = s.substring(i, i + cp).encodeToByteArray().size
        if (bytes + n > maxBytes) break
        bytes += n; i += cp
    }
    return s.substring(0, i)
}

/** 一張表的即時狀態：顯示文字與顏色。沒動過回 null。 */
fun liveBadge(st: LiveTuning.TableState?): Pair<String, Color>? = when (st) {
    null -> null
    LiveTuning.TableState.Synced -> tr("live.synced") to Xb.accent
    LiveTuning.TableState.Pending -> tr("live.pending") to Xb.warn
    LiveTuning.TableState.Writing -> tr("live.writing") to Xb.warn
    is LiveTuning.TableState.Refused -> tr("live.refused") to Xb.bad
    is LiveTuning.TableState.Mismatch -> tr("live.mismatch", st.cells) to Xb.bad
    is LiveTuning.TableState.OutOfRange -> tr("live.outOfRange", st.cells) to Xb.bad
    is LiveTuning.TableState.Failed -> tr("live.failed") to Xb.bad
}

/** 一張表即時狀態的完整說明（表格上方顯示）。 */
fun liveDetail(st: LiveTuning.TableState?): String? = when (st) {
    null, LiveTuning.TableState.Synced, LiveTuning.TableState.Pending, LiveTuning.TableState.Writing -> null
    is LiveTuning.TableState.Refused -> tr("live.refused.detail", st.reason)
    is LiveTuning.TableState.Mismatch -> tr("live.mismatch.detail", st.cells)
    is LiveTuning.TableState.OutOfRange -> tr("live.outOfRange.detail", st.cells)
    is LiveTuning.TableState.Failed -> tr("live.failed.detail", st.reason)
}

@Composable
fun ConnectDialog(state: AppState, onConnect: (String, Int, Int) -> Unit, onClose: () -> Unit) {
    var host by remember { mutableStateOf(state.settings.ecuHost) }
    var pw by remember { mutableStateOf(state.settings.ecuPassword) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(tr("connect.title")) },
        text = {
            Column(Modifier.width(460.dp)) {
                Text(
                    tr(if (state.session == null) "connect.detail.noFile" else "connect.detail"),
                    fontSize = 13.sp, lineHeight = 20.sp,
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(host, { host = it.trim() }, label = { Text(tr("connect.host")) }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("ecuHost"))
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(pw, { pw = it.filter(Char::isDigit) }, label = { Text(tr("connect.password")) }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("ecuPassword"))
                // 上次改密碼沒收到 ECU 回覆：新密碼可能已經生效。斷線、進背景之後也留著，讓使用者可以直接改用
                state.ecuControl.unconfirmedPassword?.let { cand ->
                    Spacer(Modifier.height(8.dp))
                    Text(tr("connect.unconfirmedPassword", cand), fontSize = 12.sp, lineHeight = 18.sp, color = Xb.warn, modifier = Modifier.testTag("pwCandidate"))
                    Row {
                        TextButton(onClick = { pw = cand }, modifier = Modifier.testTag("pwUseCandidate")) { Text(tr("connect.useCandidate")) }
                        TextButton(onClick = { state.ecuControl.forgetUnconfirmedPassword() }) { Text(tr("connect.forgetCandidate")) }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val (h, p) = host.split(":").let { it[0] to (it.getOrNull(1)?.toIntOrNull() ?: ECU_PORT) }
                state.settings.ecuHost = host
                state.settings.ecuPassword = pw
                onConnect(h, p, pw.toIntOrNull() ?: 888888)
            }, enabled = host.isNotBlank(), modifier = Modifier.testTag("ecuConnect")) { Text(tr("connect.go")) }
        },
        dismissButton = { TextButton(onClick = onClose) { Text(tr("common.cancel")) } },
    )
}

/**
 * 還原原廠調校：下載中，或顯示要寫進去的官方原廠檔讓使用者確認。
 * 寫入由 [onWrite] 在 App 層的 scope 上跑：對話框關掉時，寫到一半的整包寫入不能跟著被取消。
 */
@Composable
fun StockDialog(state: AppState, onWrite: () -> Unit, onClose: () -> Unit) {
    val ctl = state.ecuControl
    val offer = ctl.stockOffer
    val backup = (state.ecu as? EcuPhase.Live)?.backup?.name ?: ""
    AlertDialog(
        onDismissRequest = { if (!ctl.stockLoading) { ctl.cancelStock(); onClose() } },
        title = { Text(tr("stock.title")) },
        text = {
            Column(Modifier.width(480.dp)) {
                if (offer == null) {
                    Text(tr("stock.loading"), fontSize = 13.sp)
                    Spacer(Modifier.height(10.dp))
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                } else {
                    Text(tr("stock.offer", offer.stock.name, offer.identity, offer.differing), fontSize = 13.sp, lineHeight = 20.sp, modifier = Modifier.testTag("stockOffer"))
                    Spacer(Modifier.height(6.dp))
                    Text(tr(if (offer.stock.checksumVerified) "stock.verified" else "stock.unverified"), fontSize = 12.sp,
                        color = if (offer.stock.checksumVerified) Xb.dim else Xb.warn)
                    Spacer(Modifier.height(10.dp))
                    Text(tr("stock.notes", backup), fontSize = 12.sp, lineHeight = 18.sp, color = Xb.dim)
                    if (writeNeedsForeground) Text(tr("ios.stayForeground"), fontSize = 12.sp, lineHeight = 18.sp, color = Xb.warn)
                }
            }
        },
        confirmButton = {
            TextButton(enabled = offer != null, onClick = { onWrite(); onClose() }, modifier = Modifier.testTag("stockGo")) { Text(tr("stock.write")) }
        },
        dismissButton = { TextButton(enabled = !ctl.stockLoading, onClick = { ctl.cancelStock(); onClose() }) { Text(tr("common.cancel")) } },
    )
}

/**
 * QB 整顆燒錄（實驗功能）：先要使用者勾選了解風險，再下載並準備，最後顯示要燒的東西讓使用者確認。
 * 燒錄由 [onBurn] 在 App 層的 scope 上跑，關掉對話框不會中斷。
 */
@Composable
fun QbDialog(state: AppState, onPrepare: () -> Unit, onBurn: () -> Unit, onClose: () -> Unit) {
    val ctl = state.ecuControl
    val offer = ctl.qbOffer
    var understood by remember { mutableStateOf(false) }
    // 進度條只看 qbLoading：權限被拒、逾時或失敗後回到同意畫面，可以直接再試；準備中（含等權限）按取消會停掉它
    AlertDialog(
        onDismissRequest = { ctl.cancelQbPrepare(); onClose() },
        title = { Text(tr("qb.title")) },
        text = {
            Column(Modifier.width(500.dp)) {
                when {
                    offer != null -> {
                        Text(tr("qb.offer", offer.vehicle, offer.firmware, offer.stock, offer.fromC ?: "?", offer.toC, offer.groups, offer.minutes),
                            fontSize = 13.sp, lineHeight = 20.sp, modifier = Modifier.testTag("qbOffer"))
                        Spacer(Modifier.height(10.dp))
                        Text(tr("qb.offer.warn"), fontSize = 12.sp, lineHeight = 18.sp, color = Xb.warn)
                        if (writeNeedsForeground) Text(tr("ios.qbBackground"), fontSize = 12.sp, lineHeight = 18.sp, color = Xb.warn)
                    }
                    ctl.qbLoading -> {
                        Text(tr("qb.loading"), fontSize = 13.sp, modifier = Modifier.testTag("qbLoading"))
                        Spacer(Modifier.height(10.dp))
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    else -> {
                        Text(tr("qb.consent"), fontSize = 13.sp, lineHeight = 20.sp)
                        Spacer(Modifier.height(10.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            androidx.compose.material3.Checkbox(understood, { understood = it }, modifier = Modifier.testTag("qbUnderstand"))
                            Text(tr("qb.understand"), fontSize = 13.sp)
                        }
                    }
                }
            }
        },
        confirmButton = {
            when {
                offer != null -> TextButton(onClick = { onBurn(); onClose() }, modifier = Modifier.testTag("qbGo")) { Text(tr("qb.go")) }
                !ctl.qbLoading -> TextButton(enabled = understood, onClick = { onPrepare() }, modifier = Modifier.testTag("qbPrepare")) { Text(tr("qb.prepare")) }
                else -> Unit
            }
        },
        dismissButton = { TextButton(onClick = { ctl.cancelQbPrepare(); onClose() }, modifier = Modifier.testTag("qbCancel")) { Text(tr("common.cancel")) } },
    )
}

/** 改 ECU 調校密碼：新密碼輸入兩次；先講清楚保存時機、忘記的後果與風險。 */
@Composable
fun PasswordDialog(state: AppState, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var a by remember { mutableStateOf("") }
    var b by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    var done by remember { mutableStateOf(false) }
    val digits = Regex("[0-9]{6}")
    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        title = { Text(tr("password.title")) },
        text = {
            Column(Modifier.width(460.dp)) {
                Text(tr(if (state.ecuControl.usingDefaultPassword) "password.default" else "password.custom"), fontSize = 13.sp, lineHeight = 20.sp,
                    color = if (state.ecuControl.usingDefaultPassword) Xb.warn else Xb.dim)
                Spacer(Modifier.height(12.dp))
                if (!done) {
                    // 送出之後（等回覆時）欄位不能再改：結果訊息裡的密碼要是送出去的那一個
                    OutlinedTextField(a, { if (!busy) a = it.filter(Char::isDigit).take(6) }, enabled = !busy, label = { Text(tr("password.new")) }, singleLine = true,
                        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth().testTag("pwNew"))
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(b, { if (!busy) b = it.filter(Char::isDigit).take(6) }, enabled = !busy, label = { Text(tr("password.repeat")) }, singleLine = true,
                        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth().testTag("pwRepeat"))
                    if (digits.matches(a) && digits.matches(b) && a != b) Text(tr("password.mismatch"), color = Xb.bad, fontSize = 12.sp)
                    Spacer(Modifier.height(10.dp))
                    Text(tr("password.notes"), fontSize = 12.sp, lineHeight = 18.sp, color = Xb.dim)
                }
                result?.let { Text(it, fontSize = 13.sp, color = if (done) Xb.accent else Xb.bad, modifier = Modifier.testTag("pwResult")) }
            }
        },
        confirmButton = {
            if (done) TextButton(onClick = onClose) { Text(tr("common.ok")) }
            else TextButton(enabled = !busy && digits.matches(a) && a == b, onClick = {
                busy = true
                // 按下的這一刻固定這一組數字：送出去的、訊息裡告訴使用者的都是它（之後欄位怎麼變都不影響）
                val sent = a
                scope.launch {
                    val r = state.ecuControl.changePassword(sent.toInt())
                    busy = false
                    // 送出了卻沒收到回覆：ECU 可能已經改了。告訴使用者新密碼，登不進去時改用它
                    result = when {
                        r == null -> { done = true; tr("password.done") }
                        r.startsWith("no reply") -> { done = true; tr("password.unknown", sent) }
                        else -> tr("password.failed", r)
                    }
                }
            }, modifier = Modifier.testTag("pwChange")) { Text(tr("password.change")) }
        },
        dismissButton = { if (!done) TextButton(enabled = !busy, onClick = onClose) { Text(tr("common.cancel")) } },
    )
}

/** 連線中、讀取中、跟檔案不同、失敗：這幾個階段的對話框。即時調校中不顯示。 */
@Composable
fun EcuDialogs(state: AppState, onDisconnect: () -> Unit) {
    when (val p = state.ecu) {
        is EcuPhase.Connecting, is EcuPhase.Reading -> AlertDialog(
            onDismissRequest = {},
            title = { Text(tr("bar.ecu")) },
            text = {
                Column(Modifier.width(420.dp)) {
                    if (p is EcuPhase.Reading) {
                        Text(tr("connect.reading", p.done, p.total), fontSize = 13.sp)
                        Spacer(Modifier.height(10.dp))
                        LinearProgressIndicator(progress = { if (p.total == 0) 0f else p.done.toFloat() / p.total }, modifier = Modifier.fillMaxWidth())
                    } else {
                        Text(tr("connect.connecting", (p as EcuPhase.Connecting).host), fontSize = 13.sp)
                        Spacer(Modifier.height(10.dp))
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            },
            confirmButton = { TextButton(onClick = onDisconnect) { Text(tr("common.cancel")) } },
        )
        is EcuPhase.ReadOnly -> AlertDialog(
            onDismissRequest = {},
            title = { Text(tr("ecu.readOnly")) },
            text = { Text(p.reason, modifier = Modifier.testTag("ecuReadOnly")) },
            confirmButton = { TextButton(onClick = onDisconnect) { Text(tr("bar.ecuOff")) } },
        )
        is EcuPhase.Recovery -> AlertDialog(
            onDismissRequest = {},
            title = { Text(tr("ecu.recovery")) },
            text = { Text(p.message, modifier = Modifier.testTag("ecuRecovery")) },
            confirmButton = { TextButton(onClick = onDisconnect) { Text(tr("common.ok")) } },
        )
        is EcuPhase.Differs -> AlertDialog(
            onDismissRequest = {},
            title = { Text(tr("differs.title")) },
            text = {
                Column(Modifier.width(500.dp).testTag("ecuDiffers")) {
                    Text(
                        tr("differs.detail", p.deltas.size, p.deltas.sumOf { it.cells }) + "\n\n" +
                            tr("differs.backup", p.backup.path),
                        fontSize = 13.sp, lineHeight = 20.sp,
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        p.deltas.take(12).joinToString("\n") { tr("differs.row", state.title(it.def), it.def.name, it.cells) } + if (p.deltas.size > 12) "\n…" else "",
                        fontSize = 12.sp, color = Xb.dim, lineHeight = 18.sp,
                    )
                }
            },
            confirmButton = {
                Row {
                    TextButton(onClick = { state.ecuControl.useEcuValues() }, modifier = Modifier.testTag("ecuUseEcu")) { Text(tr("differs.useEcu")) }
                    TextButton(onClick = { state.ecuControl.writeFileToEcu() }, modifier = Modifier.testTag("ecuWriteFile")) { Text(tr("differs.writeFile")) }
                }
            },
            dismissButton = { TextButton(onClick = onDisconnect) { Text(tr("bar.ecuOff")) } },
        )
        is EcuPhase.Burning -> AlertDialog(
            onDismissRequest = {},
            title = { Text(tr("qb.title")) },
            text = {
                Column(Modifier.width(440.dp).testTag(if (p.starting) "qbStarting" else "qbBurning")) {
                    Text(if (p.starting) tr("qb.starting") else tr("qb.burning", p.done, p.total), fontSize = 13.sp)
                    Spacer(Modifier.height(10.dp))
                    LinearProgressIndicator(progress = { if (p.total == 0) 0f else p.done.toFloat() / p.total }, modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(10.dp))
                    Text(tr("qb.burning.keep"), fontSize = 12.sp, color = Xb.warn, lineHeight = 18.sp)
                }
            },
            confirmButton = {},
            // 還在等保活（一幀都沒送）：可以取消（斷線）；真的開始燒之後不能中斷，不給按鈕
            dismissButton = if (p.starting) ({ TextButton(onClick = onDisconnect, modifier = Modifier.testTag("qbStartCancel")) { Text(tr("common.cancel")) } }) else null,
        )
        is EcuPhase.Writing -> AlertDialog(
            onDismissRequest = {},
            title = { Text(p.what) },
            text = {
                Column(Modifier.width(420.dp).testTag("ecuWriting")) {
                    Text(tr("writing.progress", p.done, p.total), fontSize = 13.sp)
                    Spacer(Modifier.height(10.dp))
                    LinearProgressIndicator(progress = { if (p.total == 0) 0f else p.done.toFloat() / p.total }, modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = {},
        )
        is EcuPhase.Failed -> AlertDialog(
            onDismissRequest = { state.ecu = null },
            title = { Text(tr("connect.failed")) },
            text = { Text(p.message, fontSize = 13.sp, lineHeight = 20.sp, modifier = Modifier.testTag("ecuFailed")) },
            confirmButton = { TextButton(onClick = { state.ecu = null }) { Text(tr("common.ok")) } },
        )
        else -> Unit
    }
}

/** 存進 ECU／還原之前的確認。 */
@Composable
fun FlashConfirmDialog(what: String, detail: String, onGo: () -> Unit, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(what) },
        text = {
            Text(
                detail + "\n\n" + tr("flash.checklist") + (if (writeNeedsForeground) "\n\n" + tr("ios.stayForeground") else ""),
                fontSize = 13.sp, lineHeight = 20.sp, modifier = Modifier.width(460.dp),
            )
        },
        confirmButton = { TextButton(onClick = onGo, modifier = Modifier.testTag("flashGo")) { Text(tr("flash.go")) } },
        dismissButton = { TextButton(onClick = onClose) { Text(tr("common.cancel")) } },
    )
}
