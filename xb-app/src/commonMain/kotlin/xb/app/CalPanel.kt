package xb.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import xb.calui.CalColors
import xb.calui.CalHost
import xb.calui.CalPage
import xb.calui.Pill
import xb.link.LiveTuning
import xb.tune.CalCommands
import xb.tune.CalItems
import xb.tune.Tune

/**
 * 功能專頁（xb-calui，跟 ReX 同一份畫面）放在編輯區：XB 這邊提供調校檔、即時寫入（[EcuController]）、監控值與表格編輯器。
 * 沒連 ECU 時改的是檔案；命令類的頁（暖車、怠速、TPS 學習…）要連上才能用。
 */
@Composable
fun CalPanel(state: AppState, item: CalItems.Item, clipboard: ClipboardBridge, modifier: Modifier = Modifier) {
    if (state.editingFrozen) { Text(tr("ecu.editingFrozen"), modifier = modifier); return }
    val scope = rememberCoroutineScope()
    val live = (state.ecu as? EcuPhase.Live)
    val states = (live?.live?.states ?: EMPTY_STATES).collectAsState()
    val values = (state.liveValues ?: EMPTY_VALUES).collectAsState()
    // 鎖表（等重讀）單獨變化也要重畫：控制項的可寫、全讀全寫的結果看它
    val held = (live?.live?.held ?: EMPTY_HELD).collectAsState()
    // 宿主是替「這一份檔案、這一次開著的這一頁、這一個連線階段」建的：三樣有一樣換了就換一個新的，舊的失效（見 XbCalHost.current）
    val host = remember(state.session, live, state.pageSession) { XbCalHost(state, state.tune!!, state.pageSession, live, scope, clipboard, states, values, held) }
    Column(modifier) {
        // 每一次開著的功能專頁各有一份頁面狀態（訊息、分頁、等確認的對話框、打到一半的數字、頁上的協程）：換到另一項、關掉再開，都不沿用上一次的。
        // 同一種頁的兩項（例如兩個單值頁）在 Compose 裡是同一個位置，不分開的話狀態會留給下一項
        // 返回只關自己這一次開著的頁：換了頁之後才收到的殘留事件不能把新的那一頁關掉
        val mine = state.pageSession
        androidx.compose.runtime.key(mine) { CalPage(host, item, xbCalColors()) { if (state.pageSession === mine) state.calItem = null } }
    }
}

private val EMPTY_STATES: StateFlow<Map<Int, LiveTuning.TableState>> = MutableStateFlow(emptyMap())
private val EMPTY_VALUES: StateFlow<Map<Int, Double>> = MutableStateFlow(emptyMap())
private val EMPTY_HELD: StateFlow<Set<Int>> = MutableStateFlow(emptySet())

fun xbCalColors() = CalColors(
    bg = Xb.bg, card = Xb.panel, line = Xb.line, text = Xb.text, muted = Xb.dim, brand = Xb.brand, onBrand = Xb.onBrand,
    accent = Xb.accent, warn = Xb.warn, danger = Xb.bad, ok = Xb.accent, digits = Xb.digits,
)

internal class XbCalHost(
    private val state: AppState,
    /**
     * 這個宿主是替哪一份調校檔開的。編輯器換了檔案之後（[AppState.tune] 不是它了），還拿著這個宿主的頁面工作不能改到新的檔案上：
     * [has]、[writable] 都是 false，[edited] 不轉給即時調校。
     */
    private val opened: Tune,
    /**
     * 這個宿主是替哪一次開著的功能專頁建的（[AppState.pageSession]）。換到另一項、關掉之後，上一頁還沒收掉的工作（等 ECU 回覆的協程）
     * 手上還是這個宿主：它不能再改表——那時編輯會被記成新的那一頁的修改（復原紀錄的來源是「現在開著的那一頁」），新的那一頁就能復原、送出這張頁外的表。
     */
    private val page: Any?,
    private val phase: EcuPhase.Live?,
    private val scope: CoroutineScope,
    private val clipboard: ClipboardBridge,
    private val states: State<Map<Int, LiveTuning.TableState>>,
    private val values: State<Map<Int, Double>>,
    private val heldState: State<Set<Int>>,
) : CalHost {
    override val tune: Tune get() = opened
    /** 編輯器現在開著的還是這個宿主的那一份調校檔、那一次開著的那一頁。不是的話這個宿主已經失效：不能改表、不能再發起讀寫與命令。 */
    private val current: Boolean get() = state.tune === opened && state.pageSession === page
    override val node: Int get() = phase?.link?.node?.value ?: state.featureNode ?: 1
    override val cCode: Int? get() = opened.file.cCode
    override val fwCode: Int? get() = null
    override val lang: String get() = calLang()
    private val active: Boolean get() = current && phase != null && state.ecu === phase && phase.link.calibrationEnabled && !phase.live.closed
    override val online: Boolean get() = active
    override val revision: Int get() = state.revision + states.value.hashCode() + 31 * heldState.value.hashCode()

    override fun has(absId: Int): Boolean {
        if (!current) return false
        if (opened.definition(absId) == null || opened.rows(absId) == null) return false
        return phase == null || phase.live.ecuRows(absId) != null
    }

    override fun writable(absId: Int): Boolean = current && !state.editingFrozen && if (phase != null) active && phase.live.writable(absId) else opened.definition(absId) != null
    // 回的是即時調校現在的狀態（不是畫面收集到的那一份，那份可能慢一拍）；讀一下收集的 State 只為了訂閱：
    // 狀態、鎖表單獨變化時，直接叫這兩個函式的子畫面也會重畫
    override fun status(absId: Int): LiveTuning.TableState? { states.value; return phase?.live?.states?.value?.get(absId) }
    override fun held(absId: Int): Boolean { heldState.value; return phase?.live?.held?.value?.contains(absId) == true }

    override fun edited(absId: Int) { if (!current) return; state.ecuControl.edited(absId); state.contentChanged() }

    override suspend fun readTables(ids: List<Int>): String? {
        val p = phase?.takeIf { active } ?: return tr("ecu.readOnly")
        val l = p.live
        return state.ecuControl.liveOperation(p, write = false) {
            // 每張都讀（一張失敗不跳過下一張），錯誤合在一起回報
            val errors = ids.mapNotNull { id ->
                // 換進編輯器由 LiveTuning 經編輯器出口在畫面的執行緒一次做完（命令後鎖住的表這樣才解開）
                val r = try { l.readTable(id) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { Result.failure(e) }
                r.exceptionOrNull()?.let { "${state.title(tune.definition(id)!!)}: ${it.message}" }
            }
            errors.takeIf { it.isNotEmpty() }?.joinToString("; ")
        }
    }

    override suspend fun refreshTables(ids: List<Int>): String? {
        val p = phase?.takeIf { active } ?: return tr("ecu.readOnly")
        val l = p.live
        return state.ecuControl.liveOperation(p, write = false) {
            // 背景同步（[LiveTuning.refresh]）：保留還沒送的修改，其他格子換成 ECU 上的值
            val errors = ids.mapNotNull { id ->
                val why = try { l.refresh(id) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { e.message ?: "error" }
                why?.let { "${state.title(tune.definition(id)!!)}: $it" }
            }
            errors.takeIf { it.isNotEmpty() }?.joinToString("; ")
        }
    }

    override suspend fun writeTables(ids: List<Int>): String? = writeAll(ids, revertBlocked = false) {}

    override suspend fun writeSwitch(id: Int, mask: Long?): CalHost.SwitchWrite {
        var blocked: String? = null
        val why = writeAll(listOf(id), revertBlocked = true, revertMask = mask) { st ->
            if (st is LiveTuning.TableState.Failed && st.reason.startsWith(LiveTuning.INTERLOCK)) blocked = st.reason.removePrefix(LiveTuning.INTERLOCK)
        }
        return CalHost.SwitchWrite(why, blocked)
    }

    /** [writeTables]／[writeSwitch] 共用：[seen] 收到每一張這次全寫的結果。 */
    private suspend fun writeAll(ids: List<Int>, revertBlocked: Boolean, revertMask: Long? = null, seen: (LiveTuning.TableState?) -> Unit): String? {
        if (phase == null) return if (state.editingFrozen) tr("ecu.editingFrozen") else null
        if (!active) return tr("ecu.readOnly")
        // 收尾中、背景時間用完、關程式、平台不准寫：不開始（每張表拿到寫入鎖後還會再檢查一次）
        state.ecuControl.writeRefusal()?.let { return it }
        val l = phase.live
        return state.ecuControl.liveOperation(phase) {
            for (id in ids) {
                // 看這次全寫的結果（讀回不同之後背景同步會把畫面狀態改成已同步，不能當成寫進去了）
                when (val st = l.writeTable(id, revertBlocked, revertMask).also(seen)) {
                    LiveTuning.TableState.Synced -> Unit
                    null -> return@liveOperation tr("msg.tableNotWritable", state.title(tune.definition(id)!!))
                    is LiveTuning.TableState.Mismatch -> return@liveOperation tr(if (st.editorUpdated) "msg.wroteTable.differs" else "msg.wroteTable.differsKept", state.title(tune.definition(id)!!), st.cells)
                    LiveTuning.TableState.Pending -> return@liveOperation tr("msg.wroteTable.notSent", state.title(tune.definition(id)!!))
                    else -> return@liveOperation liveDetail(st) ?: liveBadge(st)?.first ?: st.toString()
                }
            }
            null
        }
    }

    override suspend fun command(index: Int, sub: Int, value: Long, bytes: Int): String? {
        val link = phase?.takeIf { active }?.link ?: return xb.calui.CalText.get("cal_need_online", calLang())
        if (!CalCommands.writeAllowed(index, sub, value, bytes)) return "command not allowed"
        state.ecuControl.writeRefusal()?.let { return it }
        // 送出那一刻不准（背景時間用完、關程式）：命令沒送，回原因
        val r = try { state.ecuControl.liveOperation(phase) { link.calCommand(CalCommands.sdoFrame(index, sub, value, bytes)) } }
            catch (e: xb.link.WriteNotAdmittedException) { state.ecuLog("Cal command 0x${index.toString(16)}/$sub not sent: ${e.message}"); return e.message }
        state.ecuLog("Cal command 0x${index.toString(16)}/$sub=0x${value.toString(16)}: ${r ?: "ACK"}")
        return r
    }

    override suspend fun commandThenRead(index: Int, sub: Int, value: Long, bytes: Int, ids: List<Int>, settleMs: Long): LiveTuning.CommandRead {
        val p = phase?.takeIf { active } ?: return LiveTuning.CommandRead.notSent(xb.calui.CalText.get("cal_need_online", calLang()))
        if (!CalCommands.writeAllowed(index, sub, value, bytes)) return LiveTuning.CommandRead.notSent("command not allowed")
        state.ecuControl.writeRefusal()?.let { return LiveTuning.CommandRead.notSent(it) }
        val frame = CalCommands.sdoFrame(index, sub, value, bytes)
        // 工作開在 LiveTuning 上：離開頁面也會做完；整包寫入前停止即時調校會中斷它，沒重讀的表標成沒確定。
        // 重讀到的值由 LiveTuning 經編輯器出口在畫面的執行緒換進去（換之前確認連線沒變，換了 ECU 就不套、維持鎖住）
        return state.ecuControl.liveOperation(p) {
            p.live.commandThenRead(ids, settleMs, deliver = { delivered ->
                p.link.calCommand(frame, onDelivered = delivered).also { state.ecuLog("Cal command 0x${index.toString(16)}/$sub=0x${value.toString(16)}: ${it ?: "ACK"}") }
            })
        }.also { r ->
            r.failed.forEach { (id, why) -> state.ecuLog("Re-read table $id after the command failed: $why") }
            // 命令沒送（准入不准）：那幾張表的改動照舊要送，讓編輯器重新交一次最新的內容（不准寫時會記成未確認）
            if (!r.sent) ids.forEach { state.ecuControl.edited(it) }
        }
    }

    override suspend fun readObject(index: Int, sub: Int): Result<ByteArray> {
        val link = phase?.takeIf { active }?.link ?: return Result.failure(IllegalStateException(xb.calui.CalText.get("cal_need_online", calLang())))
        if (!CalCommands.readAllowed(index, sub)) return Result.failure(IllegalArgumentException("read not allowed"))
        return runCatching { link.read(index, sub, block = false) }
    }

    override suspend fun raw(canId: Int, data: ByteArray, reply: Int?, count: Int, timeoutMs: Long, match: (ByteArray) -> Boolean): Result<List<ByteArray>> {
        val p = phase?.takeIf { active } ?: return Result.failure(IllegalStateException(xb.calui.CalText.get("cal_need_online", calLang())))
        state.ecuControl.writeRefusal()?.let { return Result.failure(IllegalStateException(it)) }
        return runCatching { state.ecuControl.liveOperation(p) { p.link.calRaw(canId, data, reply, count, timeoutMs, match) } }
    }

    override fun watch(vars: List<Int>) { state.ecuControl.calWatch(vars.map { if (it < 0) -it / 10 else it }.distinct()) }

    override fun live(varId: Int): Double? {
        if (varId < 0) return values.value[-varId / 10]?.let { ((it.toLong() shr (-varId % 10)) and 1L).toDouble() }
        return values.value[varId]
    }

    override fun varLabel(varId: Int): String {
        val ch = state.ecuControl.registry()?.values?.get(if (varId < 0) -varId / 10 else varId) ?: return "#$varId"
        return ch.label + if (ch.unit.isNotBlank() && ch.unit != "NA") " ${ch.unit}" else ""
    }

    override fun tableTitle(absId: Int): String = opened.definition(absId)?.let { state.title(it) } ?: "#$absId"

    /**
     * 功能專頁裡嵌的表格編輯器：用的是整個 App 共用的那一個（跟著 [AppState.selectedTable]），所以這裡把關——
     * 只在選到的表是這一頁給的（[ids]）時才畫它。還沒換過來（剛進頁、從別處選了頁外的表）先換到這一頁的第一張，換好之前不畫；
     * [ids] 是空的就什麼都不畫（不然畫出來的是上一張選的、不屬於這一頁的表，可以改、可以全寫）。
     * 選表用 keepPage：頁內分頁的表不一定列在選單那一項底下，選了不能把功能專頁關掉。
     */
    @Composable
    override fun TableEditor(ids: List<Int>, modifier: Modifier) {
        if (ids.isEmpty()) return
        // 共用的表格編輯器在這裡只能動這幾張表（[AppState.embeddedTables]：改表的入口看它，動態軸的來源表不在裡面就不能改；上一張／下一張也看它）。
        // 每次重組之後設（使用者的輸入事件之前）；這一塊離開畫面就清掉
        androidx.compose.runtime.SideEffect { state.embeddedTables = ids }
        // 離開畫面（切到沒有嵌的編輯器的分頁、關頁）：嵌入的限制清掉；在這個編輯器的格子裡打到一半的字也作廢（編輯器不在了，不留到下次掛上來）
        androidx.compose.runtime.DisposableEffect(Unit) { onDispose { state.embeddedTables = null; state.entry = null } }
        LaunchedEffect(ids, state.selectedTable) { if (current && state.selectedTable !in ids) state.select(ids.first(), keepPage = true) }
        Column(modifier) {
            if (ids.size > 1) Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (id in ids) Pill(tableTitle(id), on = state.selectedTable == id, modifier = Modifier.testTag("calTable.$id")) { if (current) state.select(id, keepPage = true) }
            }
            if (xb.calui.embeddedShows(state.selectedTable, ids)) xb.app.TableEditor(state, clipboard, Modifier.weight(1f), only = ids)
        }
    }
}
