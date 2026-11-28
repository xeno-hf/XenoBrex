package xb.link

import rx.protocol.SdoPort

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import xb.tune.Convert
import xb.tune.TableDef
import xb.tune.Tune

/**
 * [LiveTuning] 把 ECU 上的值換進編輯器的出口（背景同步、全讀、命令後重讀）。
 * [onUi]：在編輯器的執行緒（畫面的執行緒，跟 [LiveTuning.onEdited] 同一個）跑完 [block] 才返回；[load]、[reverted] 只在 [block] 裡呼叫。
 */
interface LiveEditor {
    suspend fun onUi(block: () -> Unit)
    /** 把 [rows] 換進編輯器（可以復原）；換不進去（尺寸不合、編輯器已經換了檔案、正在做別的事）回 false。 */
    fun load(absId: Int, rows: List<LongArray>): Boolean
    /** 背景同步把編輯器裡 [cells] 格換成了 ECU 上的值（ECU 沒照收、或 ECU 自己改了）：給畫面提示用。 */
    fun reverted(absId: Int, cells: Int) {}
    /**
     * ECU 上的 [absId] 被別的路改過（儀表直寫、清除命令、鎖著等重讀的表重讀到了），編輯器剛換成 ECU 上的值（在 [load] 之後、同一個 [onUi] 裡呼叫）：
     * 這張表之前的復原紀錄都要作廢（[Tune.forgetUndo]）。那些都是別的路改之前的整張內容，復原回去會把別的路改的值（例如儀表開的 EB）整格蓋回舊值送進 ECU。
     */
    fun externallyChanged(absId: Int) {}

    companion object {
        /** 編輯器不屬於任何畫面執行緒（測試、命令列）：直接在呼叫的地方換。 */
        fun direct(tune: Tune): LiveEditor = object : LiveEditor {
            override suspend fun onUi(block: () -> Unit) = block()
            override fun load(absId: Int, rows: List<LongArray>): Boolean = tune.loadRows(absId, rows, undoable = true)
            override fun externallyChanged(absId: Int) = tune.forgetUndo(absId)
        }
    }
}

/**
 * 即時調校：編輯器裡改了表，停手 [debounceMs] 之後把改過的列寫進 ECU，再讀回確認。
 * 改一格就標那一列待寫，停手 1.2 秒才送，中途再改就重新計時（同 XTune）。
 * 另有 [writeTable]（「全寫」：整張每一列都送）、[readTable]（「全讀」：從 ECU 重讀整張）與 [restore]（寫回備份）。
 * 前提：開始時 ECU 與 [tune] 已經一致（見 [EcuSync]），而且呼叫的人已經存好整份備份。
 * 這裡記著「ECU 上目前是什麼」（[ecuRows]）與使用者改了哪幾格（[intent]），只送有使用者修改的列（全寫例外，見下）。
 * 只有 [snapshot] 裡讀得到的表能寫。
 * **一條通道**：所有內部狀態只在一個協程（[inbox] 的處理迴圈）上依序改。畫面的修改（[onEdited]）、停手計時到了、
 * 全寫、全讀、背景同步、清除命令、延遲複查、還原，全部排進同一條通道，一件做完才做下一件；一件事在等 ECU 回話的時候，
 * 別的事不會插進來改它的狀態。畫面的修改在做別的事的期間照樣排著，輪到時再算。
 * **換進編輯器一次做完**：要把 ECU 上的值換進編輯器的地方（背景同步、全讀、命令後重讀）都在畫面的執行緒上一次做完：
 * 確認連線還是同一條（[connection]）、合併、換進編輯器、更新這裡的狀態（世代、使用者修改、待送），中間沒有可以被取消的掛起點。
 * 換進去了就算數（之後被取消也一樣）；沒換進去就什麼都沒改。
 * - 寫的是 ECU 的 RAM：馬上生效。ECU 關電門時會自己把校正存進 flash（有條件），要確定留下來得整包寫入。
 * - ECU 拒絕的表標成 [TableState.Refused]，之後不再送。
 * - 讀回跟寫的不一樣（ECU 沒照收、或寫的時候韌體改了別格）：當場整張重讀、換進編輯器（[resync]），讀不到才標 [TableState.Mismatch]。
 *   韌體可能過一陣子才把不收的值改回去，所以寫完 [verifyMs] 再讀一次。
 * - 改過的格子超出定義檔的 Min～Max 就不送（[TableState.OutOfRange]）；原本就超出、這次沒改的格子不管。
 * - 使用者改了哪幾格逐格記著（[intent]：每次編輯跟上一次交來的內容比）。即時寫入只送有修改的列，每一列送之前先讀那一列，
 *   只有使用者改過的格子用編輯器的值，其他格子用剛讀到的 ECU 現值（不拿編輯器的舊值蓋掉 ECU 自己學到的值）。
 *   一格修改只有真的送出去（那一列寫了），或最後讀回的值就是使用者要的，才算處理完；沒送出、ECU 上又不是那個值的，留著再送。
 *   「全寫」例外：使用者明確要求整張照編輯器送，每一列都寫、每一格都檢查範圍。全寫排著到做完的期間，畫面不該讓人改那張表（[writable]、[editLocked]）；畫面還是交來的修改照收，排在全寫後面處理。
 * - 背景同步（[resync]）：ECU 上的值跟編輯器對不上（讀回不同、延遲複查發現 ECU 改了值、送到一半出錯、命令後沒重讀成功）的表
 *   記成不確定（[uncertain]），不在這種狀態下寫：先整張重讀，換進編輯器——使用者還沒確認的修改、還排著沒處理的修改疊回去，
 *   其他格子換成 ECU 上的值——再照一般寫入送。讀回不同、延遲複查時當場就做；其他的在下一次送之前、或畫面打開那張表時（[prepare]）做。
 *   不改畫面上的狀態、編輯器照樣可以改；換掉了格子才經 [LiveEditor.reverted] 提示。
 * - 鎖表（[held]）：ECU 被別的路改了、編輯器還沒換成 ECU 上的值的期間——儀表直寫（[externalWrite]）從輪到它到重讀完、
 *   清除命令（[commandThenRead]）與寫回備份（[restore] 的 commit）從呼叫到做完、原廠還原（[confirmedRestore]）定案到做完、
 *   互斥關衝突的那幾張表（[clearConflicts]）從上鎖到重讀完——畫面不給改那幾張表；
 *   重讀不到就一直鎖著，背景自動重讀（間隔加倍），讀到、換進編輯器才解開。所以使用者看到、改到的永遠是 ECU 上的值，
 *   位元欄位的開關也只要整格送（不必逐位元跟 ECU 現值合併）。
 * **規則各只有一個地方**（每個入口都經過，不靠各自記得做）：
 * - 整張 ECU 值換進編輯器：[adopt]（全讀、各種重讀、寫回備份的結果）。背景同步（[resync]）是合併使用者修改的另一條，鎖著的表一樣整張換。
 * - 解鎖等重讀的表＋作廢它的復原紀錄：[unlockReread]（[_reread] 只從那裡拿掉）。
 * - 上鎖＋收起鎖之前排著的修改：[locking]；先送那些修改：[sendPending]；別的路改了 ECU 之後重讀、讀不到就鎖：[rereadOrLock]。
 * - 功能互斥（[Interlocks]）：[interlock]，在 [flush]（一般寫入、全寫）與 [externalWrite]（直寫）要把值寫進 ECU 的那一刻做。
 *   衝突的開關一律看 ECU 現值：能寫的關掉、整張重讀後以最後的值為準（[clearOne]）；這裡關不了的（外層正在打開、調校檔沒帶、開始時沒讀到）
 *   只讀不寫，確認關著才放行（[confirmOff]）。
 * - 送第一幀之前再看一次鎖：[flush]（每張表的第一筆寫入）、[clearOne]、[externalWrite]（開始之前與送幀的前一刻）。
 *   寫回備份、清除命令從畫面呼叫的那一刻就鎖，通道上正在做的事可能已經過了入口的檢查、正在等 ECU——還沒送第一幀的不送，已經送了的整張做完。
 * - 保護（[_guarded]，整包寫入改用 ECU 現值）：最後一次寫入沒被 ECU 照收的表。**只有整張讀過、跟編輯器一致才解除**
 *   （保護中的表寫完一律整張讀回；背景同步讀到的整張跟編輯器一樣也算）。
 * 執行緒：[onEdited]、[writeTable] 由畫面呼叫（在畫面的執行緒讀 [tune]，把要送的內容複製一份）；其餘狀態只在通道上改，
 * 對外只透過 [states]、[ecu] 這些 StateFlow 公開。[close] 之後不再接受任何工作。
 */
class LiveTuning(
    private val link: SdoPort,
    private val tune: Tune,
    snapshot: Snapshot,
    scope: CoroutineScope,
    private val debounceMs: Long = 1200,
    private val verifyMs: Long = 1000,
    private val log: (String) -> Unit = {},
    /**
     * 寫入准入：每張表（與 [commandThenRead] 的命令）在送出第一幀之前讀一次；回非 null（原因）就不開始，
     * 表留在 [TableState.Pending]（沒送、不算確認）。由呼叫端提供，可能在任何執行緒呼叫，要執行緒安全。
     */
    private val admit: () -> String? = { null },
    /** 把 ECU 上的值換進編輯器的出口。編輯器屬於畫面的執行緒時一定要給（預設直接在通道上換，只適合測試、命令列）。 */
    private val editor: LiveEditor = LiveEditor.direct(tune),
    /**
     * 連線代號（斷線、重登、換了 ECU 就變；連線關了可以回 null）。建立時記下當時的值，之後每次讀寫、換進編輯器之前都比：
     * 變了就不再讀寫、不再把讀到的值換進編輯器（讀到的可能是另一顆 ECU 的值）。可能在任何執行緒呼叫，要執行緒安全。
     * 預設用連線本身的 [WriteTransactions.generation]（沒有的連線就不比）。
     */
    private val connection: () -> Long? = { (link as? WriteTransactions)?.generation },
    /**
     * 鎖著等重讀的表（直寫、清除命令、還原之後沒重讀成功）在背景自己重讀的間隔：第一次等這麼久，之後每次加倍，
     * 最多 [rereadRetryMaxMs]。讀到、換進編輯器就解開；連線換了、關閉了就停。
     */
    private val rereadRetryMs: Long = 300,
    private val rereadRetryMaxMs: Long = 5000,
    /**
     * 功能互斥的規則（[Interlocks]，照平台）。給了就由這裡在寫進 ECU 的那一刻執行：一般寫入、全寫（[flush]）與直寫（[externalWrite] 的 turnsOn）
     * 會把互斥的功能打開時，先把 ECU 上衝突的功能關掉、讀回確認，才寫這一個。null＝不管（測試、XB 還原時另開的那個）。
     */
    private val interlocks: Interlocks? = null,
) {
    sealed interface TableState {
        /** 跟 ECU 一致。 */
        data object Synced : TableState
        /** 改了，等停手。 */
        data object Pending : TableState
        data object Writing : TableState
        /** ECU 拒絕寫這張表；不再送。 */
        data class Refused(val reason: String) : TableState
        /**
         * 讀回跟寫的不同（[cells] 格）。[editorUpdated]＝之後整張重讀、編輯器已換成 ECU 上的值（只在 [writeTable] 的回傳值有意義；
         * 畫面狀態停在這個值時一定是 false：重讀換進去之後狀態就不是讀回不同了）。
         */
        data class Mismatch(val cells: Int, val editorUpdated: Boolean = false) : TableState
        /** 改過的格子有 [cells] 格超出定義檔的範圍，沒送。 */
        data class OutOfRange(val cells: Int) : TableState
        /** 連線出錯，沒確定寫進去。下次改這張表會再送。 */
        data class Failed(val reason: String) : TableState
    }

    /** 寫回備份的結果：[restored]＝重寫後讀回跟備份一致；[failed]＝原因；[unchanged]＝重讀 ECU 本來就是備份的值。 */
    class RestoreReport(val restored: List<Int>, val failed: Map<Int, String>, val unchanged: List<Int>) {
        val ok: Boolean get() = failed.isEmpty()
    }

    /**
     * [commandThenRead] 的結果：[sent]＝命令有交給連線（ECU 可能已經執行）；[command]＝命令的結果（null＝ECU 收下）；
     * [read]＝重讀成功、已換進編輯器的表；[failed]＝重讀失敗的原因（這些表鎖著不能寫，背景自動重讀、[readTable] 或打開那張表的背景同步成功才解開）。
     */
    class CommandRead(val sent: Boolean, val command: String?, val read: List<Int>, val failed: Map<Int, String>) {
        val ok: Boolean get() = sent && command == null && failed.isEmpty()
        companion object { fun notSent(reason: String) = CommandRead(false, reason, emptyList(), emptyMap()) }
    }

    /** [readTable] 的結果：[rows]＝ECU 上讀到的值（已換進編輯器）；[changed]＝編輯器原本跟它不同。 */
    class ReadBack(val rows: List<LongArray>, val changed: Boolean)

    /** 處理迴圈跑在這個排程上（一次一個協程）。 */
    private val serial = Dispatchers.Default.limitedParallelism(1)
    /** 這個物件開的所有協程（處理迴圈、計時、延遲複查、等結果的）都掛在這下面；[close] 一起收掉。 */
    private val work = SupervisorJob(scope.coroutineContext[Job])
    private val ws = CoroutineScope(scope.coroutineContext + work + serial)

    private val _ecu = MutableStateFlow<Map<Int, List<LongArray>>>(snapshot.ok.associate { it.def.absId to it.rows.map { r -> r.copyOf() } })
    /**
     * 開始時讀到（有備份）的表：只有這些能即時寫、能換進編輯器。還原途中讀到的學習開關（[switchOff]）會進 [_ecu]，
     * 但開始時沒讀到、沒備份，不能因此變成可寫，也不換進編輯器（ReX 匯出時這類表用範本值、檔名加 _incomplete）。
     */
    private val initial: Set<Int> = snapshot.ok.map { it.def.absId }.toSet()
    /** ECU 上每張表目前的值（最後一次確認的）。只有讀得到的表。 */
    val ecu: StateFlow<Map<Int, List<LongArray>>> = _ecu

    private val _states = MutableStateFlow<Map<Int, TableState>>(emptyMap())
    /** 有動過的表的狀態（沒列出的＝沒動過、跟 ECU 一致）。 */
    val states: StateFlow<Map<Int, TableState>> = _states

    /** 這次連線寫了幾列、幾格。 */
    private val _written = MutableStateFlow(0 to 0)
    val written: StateFlow<Pair<Int, Int>> = _written

    /** 這次連線送過寫入幀的表（不管成功與否）：[restore] 一定要重寫的範圍。 */
    private val _touched = MutableStateFlow<Set<Int>>(emptySet())
    val touched: StateFlow<Set<Int>> = _touched

    private val _closed = MutableStateFlow(false)
    val closed: Boolean get() = _closed.value

    /** 建立時的連線代號：之後跟 [connection] 比，變了就是換了連線。 */
    private val connectedAs: Long? = connection()
    private fun connected(): Boolean = !_closed.value && connection() == connectedAs

    // ---- 通道 ----

    private sealed interface Msg
    /** 畫面交來的內容（[onEdited]）。[epoch]＝複製時那張表的世代。 */
    private class Edit(val absId: Int, val rows: List<LongArray>, val epoch: Long, val overEcu: Boolean) : Msg
    /** 停手計時到了。[token] 跟現在的計時不同就是舊的（中途又改過、或已經送了）。 */
    private class Due(val absId: Int, val token: Long) : Msg
    private class Op(val run: suspend () -> Unit) : Msg

    private val inbox = Channel<Msg>(Channel.UNLIMITED)
    /**
     * 已經交進通道、還沒處理的修改（照順序）。畫面的執行緒加、處理迴圈拿掉。
     * 換進編輯器時（在畫面的執行緒，處理迴圈正停著等它）用來找出「使用者已經改了、這裡還沒看到」的格子。
     */
    private val queued = MutableStateFlow<List<Edit>>(emptyList())

    init {
        ws.launch {
            for (m in inbox) {
                try {
                    when (m) {
                        is Edit -> { queued.update { l -> l.filter { it !== m } }; if (epoch(m.absId) == m.epoch) schedule(m.absId, m.rows, m.overEcu) }
                        is Due -> if (timers[m.absId]?.first == m.token) { timers.remove(m.absId); flush(m.absId) }
                        is Op -> m.run()
                    }
                } catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive()
                } catch (e: Throwable) {
                    log("live tuning: ${e.message ?: e::class.simpleName}")
                }
            }
        }
    }

    /**
     * 排一件事進通道，等它做完拿結果。呼叫的人被取消不會中斷那件事（做到完，或 [close]）。關閉後丟 [CancellationException]。
     * 呼叫的人持有連線操作權（[WriteTransactions.heldOperation]，例如 App 的還原在 [EcuLink.exclusive] 裡叫 [restore]）：
     * 這件事接著那個操作權跑（呼叫的人正停著等它），不然會去等呼叫的人手上的鎖而卡死。
     * 這時通道裡排在它前面、要用連線的事一樣會等那把鎖，所以這種用法只給沒有別的工作排著的物件（App 還原時另開的那個）。
     */
    private suspend fun <T> submit(block: suspend () -> T): T {
        val d = CompletableDeferred<T>(work)
        val held = (link as? WriteTransactions)?.heldOperation(currentCoroutineContext()) ?: EmptyCoroutineContext
        val op = Op {
            try { d.complete(withContext(held) { block() }) } catch (e: Throwable) { d.completeExceptionally(e); if (e is CancellationException) throw e }
        }
        if (_closed.value || inbox.trySend(op).isFailure) d.cancel()
        return d.await()
    }

    /** 排一件事進通道，不等結果。 */
    private fun post(block: suspend () -> Unit) { if (!_closed.value) inbox.trySend(Op(block)) }

    // ---- 只在通道上動的狀態 ----

    /** 等著送的內容（畫面交來的、或換進編輯器的）。 */
    private val desired = HashMap<Int, List<LongArray>>()
    /** [desired] 有哪些表（畫面的執行緒也會看：[hasUnsent]）。 */
    private val _unsent = MutableStateFlow<Set<Int>>(emptySet())
    private fun setDesired(absId: Int, rows: List<LongArray>?) {
        if (rows == null) desired.remove(absId) else desired[absId] = rows
        _unsent.value = desired.keys.toSet()
    }
    /**
     * 沒確定 ECU 上是什麼、或 ECU 跟編輯器對不上的表（寫了沒讀回、中途出錯、讀回不同、延遲複查發現 ECU 改了值、命令後沒重讀成功）。
     * 快取的 ECU 值對這些表不算數：一般寫入之前先背景同步（[resync]），同步、全寫整張讀回一致、或重新全讀，才拿掉。
     */
    private val uncertain = HashSet<Int>()
    /**
     * 最後一次寫入沒被 ECU 照收的表（讀回不同、被拒、失敗）：整包寫入要改用 ECU 現值（[ecuOverrides]）。
     * 跟畫面狀態分開記：之後又有新的待送修改也不解除，**要整張讀過、跟編輯器一致**（保護中的表寫完一律整張讀回；
     * 或背景同步整張讀到的跟編輯器一樣）、重新全讀、或整包寫入確認之後才拿掉。畫面的執行緒也會讀，所以用 StateFlow。
     */
    private val _guarded = MutableStateFlow<Set<Int>>(emptySet())
    /**
     * 編輯器每張表最後一次交來的內容：下一次編輯跟它比，找出使用者這次改了哪幾格。
     * 初值取開始時的編輯器內容（不是 ECU 快照）：兩者不同時（例如還原後 ECU 又學了），之後改成 ECU 的值也算使用者的修改。
     */
    private val seen = HashMap<Int, List<LongArray>>().apply {
        for (t in snapshot.ok) put(t.def.absId, (tune.rows(t.def.absId) ?: t.rows).map { it.copyOf() })
    }
    /**
     * 使用者改過、還沒確認寫進 ECU 的格子：表 →（列, 格）→ 使用者要的值（永遠跟編輯器交來的值一樣）。
     * 只送這些格子的編輯器值，其他格子用送之前剛讀到的 ECU 現值。不靠 ECU 快取判斷「使用者改過」：
     * 快取可能過時，使用者也可能剛好改成跟快取一樣的值。真的送出去、或讀回就是要的值才拿掉；全讀、命令後重讀、還原、整包寫入後清掉。
     */
    private val intent = HashMap<Int, HashMap<Pair<Int, Int>, Long>>()
    /** 停手計時：表 →（代號, 協程）。 */
    private val timers = HashMap<Int, Pair<Long, Job>>()
    private var timerSeq = 0L
    /** 每張表成功寫入的次數：延遲複查只在之後沒有再寫過時才做。 */
    private val writes = HashMap<Int, Long>()

    // ---- 畫面的執行緒也會看的狀態 ----

    /** 排著、還沒做完的清除命令（[commandThenRead]）各鎖哪幾張表：從呼叫那一刻到結束。背景同步不碰這些表。 */
    private class Hold(val ids: Set<Int>)
    private val _commands = MutableStateFlow<List<Hold>>(emptyList())
    /** 命令已經送出、還沒重讀成功的表：只能整張換成 ECU 上的值才解開（[readTable]、打開那張表的背景同步）。 */
    private val _reread = MutableStateFlow<Set<Int>>(emptySet())
    private val _held = MutableStateFlow<Set<Int>>(emptySet())
    /** 鎖著的表（清除命令排著、送了還沒重讀成功）：不能即時寫，編輯器也不該讓人改。 */
    val held: StateFlow<Set<Int>> = _held
    private fun publishHeld() { _held.update { _commands.value.flatMapTo(HashSet()) { it.ids } + _reread.value } }
    /**
     * 鎖著等重讀的表（ECU 被別的路改過、編輯器還是舊值）：編輯器不能當 ECU 現值。[close] 之後照舊留著——
     * 宿主收掉即時調校、改用別的路把 ECU 值換進編輯器時（整包寫入、還原），這幾張表的復原紀錄要作廢（[xb.tune.Tune.adoptRows]）。
     */
    val stale: Set<Int> get() = _reread.value
    /**
     * 鎖著等重讀的表換成了 ECU 上的值：解鎖，這張表之前的復原紀錄作廢（[LiveEditor.externallyChanged]）——
     * 那些都是別的路改之前的整張內容，復原回去會把別的路改的值整格蓋回舊值送進 ECU。只在畫面的執行緒呼叫。
     * **[_reread] 只從這裡拿掉**：解鎖和作廢復原紀錄是同一件事，不靠各個入口自己記得。
     */
    private fun unlockReread(absId: Int) {
        if (absId !in _reread.value) return
        editor.externallyChanged(absId)
        _reread.update { it - absId }; publishHeld()
    }
    private fun name(absId: Int): String = tune.definition(absId)?.name ?: absId.toString()
    /**
     * 現在這件通道工作自己上的鎖（[locking]；巢狀時不只一把，例如直寫鎖著開關表、互斥又鎖著衝突表）。只在通道上動；
     * 畫面的執行緒只在通道停著等它的時候（[LiveEditor.onUi] 裡）看。
     */
    private val owned = ArrayList<Hold>()
    /**
     * 除了呼叫的人自己的鎖之外，還有別的鎖（排著的清除命令、還原）鎖著 [absId]。[except]＝呼叫的人自己的鎖；
     * 有給的話，同一件通道工作上的其他鎖（[owned]）也算自己的。
     */
    private fun commandPending(absId: Int, except: Hold? = null) =
        _commands.value.any { it !== except && !(except != null && owned.any { o -> o === it }) && absId in it.ids }

    /** 按了全寫、還沒做完的表（次數）：這段期間畫面不給改（全寫送的是做的那一刻的編輯器內容）；交來的修改照收、排在全寫後面。 */
    private val _fullWriting = MutableStateFlow<Map<Int, Int>>(emptyMap())
    private fun fullWriting(absId: Int, delta: Int) = _fullWriting.update { m ->
        val n = (m[absId] ?: 0) + delta
        if (n <= 0) m - absId else m + (absId to n)
    }

    /**
     * 每張表的世代：清除命令鎖表、換進編輯器（背景同步、全讀、命令後重讀）時加一。畫面的執行緒複製編輯器內容時記下世代，
     * 到了通道上世代變了就丟掉（那份是換掉之前的內容）。
     */
    private val _epochs = MutableStateFlow<Map<Int, Long>>(emptyMap())
    private fun epoch(absId: Int): Long = _epochs.value[absId] ?: 0L
    private fun bumpEpochs(ids: Collection<Int>) = _epochs.update { m -> m + ids.associateWith { (m[it] ?: 0L) + 1 } }

    /**
     * 一筆寫入交易（[WriteTransactions.writeTransaction]，XB 的 EcuLink 有）：連線那一層在第一個寫入幀真的要送出時才判斷准入，之後整筆沿用。
     * 沒有這一層的連線（ReX、測試的假連線），只靠 [admit]。
     */
    private suspend fun <T> txn(block: suspend () -> T): T = (link as? WriteTransactions)?.writeTransaction(block) ?: block()

    /** 測試用停點（同模組的測試才設）：在畫面的執行緒上，檢查可寫之後、複製之後各叫一次。 */
    internal var testSeam: ((String) -> Unit)? = null

    /** 這張表在 ECU 上讀得到、沒被拒絕、沒鎖著、還沒關閉（不管全寫）。 */
    private fun open(absId: Int, own: Hold? = null): Boolean =
        !_closed.value && absId in _ecu.value && absId in initial && _states.value[absId] !is TableState.Refused &&
            (if (own == null) absId !in _held.value else absId !in _reread.value && !commandPending(absId, except = own))

    /**
     * 畫面現在不該讓使用者改 [absId]：清除命令鎖著（[held]）或正在全寫。[absId] 為 null＝任何一張是這樣（復原不知道會動到哪張）。
     * 要在改 [xb.tune.Tune] **之前**檢查。
     */
    fun editLocked(absId: Int?): Boolean =
        if (absId == null) _held.value.isNotEmpty() || _fullWriting.value.isNotEmpty() else absId in _held.value || absId in _fullWriting.value

    /** 這張表能即時寫：ECU 上讀得到、沒被拒絕、沒鎖著（清除命令）、沒在全寫、還沒關閉。 */
    fun writable(absId: Int): Boolean = open(absId) && absId !in _fullWriting.value

    /** ECU 上這張表目前的值（最後一次確認的）。 */
    fun ecuRows(absId: Int): List<LongArray>? = _ecu.value[absId]?.map { it.copyOf() }

    private fun copyRows(absId: Int): List<LongArray>? = tune.rows(absId)?.map { it.copyOf() }

    /** 編輯器交來新內容：跟上一次交來的比，改了的格子記成使用者要的值；已記著的格子跟著編輯器目前的值。 */
    private fun noteEdit(absId: Int, rows: List<LongArray>) {
        val base = seen[absId]
        val m = intent.getOrPut(absId) { HashMap() }
        for (r in rows.indices) for (c in rows[r].indices) {
            if (base == null || r >= base.size || c >= base[r].size || base[r][c] != rows[r][c]) m[r to c] = rows[r][c]
        }
        for (k in m.keys.toList()) { val row = rows.getOrNull(k.first); if (row == null || k.second >= row.size) m.remove(k) else m[k] = row[k.second] }
        if (m.isEmpty()) intent.remove(absId)
        seen[absId] = rows.map { it.copyOf() }
    }

    /** 編輯器換成 [rows]（全讀、命令後重讀、整包寫入）：之前記的使用者修改都不算了。 */
    private fun resetIntent(absId: Int, rows: List<LongArray>) {
        intent.remove(absId)
        seen[absId] = rows.map { it.copyOf() }
    }

    private fun cancelTimer(absId: Int) { timers.remove(absId)?.second?.cancel() }
    private fun startTimer(absId: Int) {
        cancelTimer(absId)
        val token = ++timerSeq
        timers[absId] = token to ws.launch { delay(debounceMs); inbox.trySend(Due(absId, token)) }
    }

    /**
     * 編輯器改了 [absId]（改值、復原、整張複製都算）。在畫面的執行緒呼叫；停手後送出。
     * [overEcu]：使用者確認要把編輯器（檔案）的值寫進 ECU（差異確認的「把檔案寫進 ECU」）——跟 ECU 快取不同的格子全部算使用者的修改。
     */
    fun onEdited(absId: Int, overEcu: Boolean = false) {
        // 世代最先讀：之後才鎖表的清除、之後才換進編輯器的同步，一定會讓這份複本作廢
        val e = epoch(absId)
        // 全寫中（[writable] 是 false、畫面該擋著）還是交來了：照收，排在全寫後面，全寫做完再照一般修改處理，不丟
        if (!open(absId)) return
        testSeam?.invoke("checked")
        val rows = copyRows(absId) ?: return
        testSeam?.invoke("copied")
        val m = Edit(absId, rows, e, overEcu)
        queued.update { it + m }
        if (_closed.value || inbox.trySend(m).isFailure) queued.update { l -> l.filter { it !== m } }
    }

    private fun schedule(absId: Int, rows: List<LongArray>, overEcu: Boolean = false) {
        // 排著的清除命令還沒開始：這筆比命令早，照收（命令開始時收起來）。命令送出後、還沒重讀成功的表不收
        if (_closed.value || absId !in _ecu.value || _states.value[absId] is TableState.Refused || absId in _reread.value) return
        noteEdit(absId, rows)
        if (overEcu) _ecu.value[absId]?.let { ecu ->
            val m = intent.getOrPut(absId) { HashMap() }
            for (r in rows.indices) for (c in rows[r].indices) if (r < ecu.size && c < ecu[r].size && rows[r][c] != ecu[r][c]) m[r to c] = rows[r][c]
            if (m.isEmpty()) intent.remove(absId)
        }
        setDesired(absId, rows)
        // 沒有還沒確認的使用者修改、快取可信（不確定、保護中的表不算）而且一樣：不用送。
        // 有修改就照送（送之前逐列讀 ECU，ECU 上已經是那個值就不寫）：快取裡沒讀過的列可能已經被 ECU 改掉
        if (intent[absId].isNullOrEmpty() && absId !in uncertain && absId !in _guarded.value && same(rows, _ecu.value[absId])) {
            cancelTimer(absId); setDesired(absId, null); setState(absId, null); return
        }
        setState(absId, TableState.Pending)
        startTimer(absId)
    }

    /**
     * 不等停手，馬上送出所有還沒送的表（例如要整包寫入或斷線前）。排在這之前的修改都先算進來。
     * [stop] 在每張表開始送之前檢查（排隊時一次、送第一幀前再一次）：true 就不再開始下一張（正在送的那張照樣整張送完，不留只寫一半的表），
     * 剩下的表停掉計時、維持 [TableState.Pending]。
     * 回傳這次要送的每張表最後的狀態：[TableState.Synced] 或 null＝確認跟 ECU 一樣；其他（被拒、讀回不同、超出範圍、失敗、沒送）都不算確認。
     */
    suspend fun flushAll(stop: () -> Boolean = { false }): Map<Int, TableState?> =
        try { submit { flushAllNow(stop) } } catch (e: CancellationException) { currentCoroutineContext().ensureActive(); emptyMap() }

    /**
     * 存檔用：在同一件通道工作裡，先把還沒送的都送完，再到畫面的執行緒跑 [block]（檢查狀態、擷取要存的內容）。
     * [block] 跑的時候通道停著等它、畫面也不會同時編輯：看到的狀態跟編輯器內容是一致的，之後的編輯不會混進擷取的內容。
     * 有已經交進通道還沒處理的修改（[queued]）就不跑、回 null（呼叫端稍後再試）。關閉了回 null。
     */
    suspend fun <T : Any> settled(block: () -> T): T? {
        if (_closed.value) return null
        return try {
            submit {
                flushAllNow { false }
                var r: T? = null
                editor.onUi { if (!_closed.value && queued.value.isEmpty()) r = block() }
                r
            }
        } catch (e: CancellationException) { currentCoroutineContext().ensureActive(); null }
    }

    /** [confirmed] 的結果。 */
    sealed interface Confirmed<out T> {
        /** 都確認了，[value] 是 block 在畫面的執行緒上的結果。 */
        class Ok<T>(val value: T) : Confirmed<T>
        /** 這幾張表還沒跟 ECU 確認（送不出去、重讀不到、換不進編輯器）：block 沒跑。 */
        class Unconfirmed(val ids: List<Int>) : Confirmed<Nothing>
        /** 途中又交來修改（或關閉了）：block 沒跑，稍後再試。 */
        data object Busy : Confirmed<Nothing>
    }

    /**
     * 存檔、規劃原廠還原用：在同一件通道工作裡
     * 1. 先把還沒送的都送完；
     * 2. 整張重讀 [reread]（例如儀表鈕會直接寫的表）和鎖著等重讀的表，換進編輯器、更新快取、解鎖；
     *    其中還有沒送出的修改（送失敗）就不重讀（重讀會蓋掉它），算沒確認；
     * 3. 其他快取不算數的表（[uncertain]：寫了沒確定收到、讀回不同、直寫後沒重讀成功…）背景同步（[resync]，合併使用者的修改）；
     *    還有沒送出的修改、同步不了、同步後又有要送的修改，都算沒確認——不拿過期的快取當 ECU 現值；
     * 4. 到畫面的執行緒跑 [block]（檢查狀態、擷取內容）。跑的時候通道停著、畫面不會同時編輯。
     * 排在前面的還原、命令都做完了才輪到它；開始時沒讀到的表不重讀。
     */
    suspend fun <T> confirmed(reread: Collection<Int>, block: () -> T): Confirmed<T> {
        if (_closed.value) return Confirmed.Busy
        return try {
            submit {
                confirmNow(reread)?.let { return@submit it }
                var r: Confirmed<T> = Confirmed.Busy
                editor.onUi {
                    // 切到畫面的執行緒的期間換了連線：快取可能已經不是這條連線的 ECU 現值，不擷取
                    if (!_closed.value && !connected()) r = Confirmed.Unconfirmed(_ecu.value.keys.filter { it in initial }.sorted())
                    else if (!_closed.value && queued.value.isEmpty()) r = Confirmed.Ok(block())
                }
                r
            }
        } catch (e: CancellationException) { currentCoroutineContext().ensureActive(); Confirmed.Busy }
    }

    /** [confirmed] 的 1～3 步（只在通道上）：null＝都確認了，快取就是 ECU 現值；否則回 [Confirmed.Busy] 或 [Confirmed.Unconfirmed]。 */
    private suspend fun confirmNow(reread: Collection<Int>): Confirmed<Nothing>? {
        flushAllNow { false }
        if (!connected()) return Confirmed.Unconfirmed(_ecu.value.keys.filter { it in initial }.sorted())
        val ids = (reread + _reread.value).filter { it in _ecu.value && it in initial }.distinct().sorted()
        val bad = ArrayList<Int>()
        for (id in ids) {
            if (id in desired) { bad += id; continue }
            val e = readTableNow(id, keepQueued = true).exceptionOrNull() ?: continue
            // 重讀途中又改了這張表：不蓋掉，整件稍後再試
            if (e is EditedDuringRead) return Confirmed.Busy
            bad += id
        }
        // 其他還沒確認的表：送不出去的（還在 desired）不同步（會蓋掉它）；被拒的表不再寫、快取是最後讀回的值，照舊
        val rest = (uncertain + desired.keys).filter { it in _ecu.value && it in initial && it !in ids && _states.value[it] !is TableState.Refused }.distinct().sorted()
        for (id in rest) {
            if (id in desired) { bad += id; continue }
            if (resync(id, inline = false) != null || id in desired || id in uncertain) bad += id
        }
        // 確認途中（最後一張換進去之後、回到通道之前也算）換了連線：快取可能混著另一條連線讀到的值，全部不算確認
        if (!connected()) return Confirmed.Unconfirmed(_ecu.value.keys.filter { it in initial }.sorted())
        return if (bad.isNotEmpty()) Confirmed.Unconfirmed(bad.distinct().sorted()) else null
    }

    /**
     * 還原原廠調校（ReX）用：確認（同 [confirmed] 的 1～3 步）、重算目標、寫回，三件事在同一件通道工作裡做——
     * 確認之後、真的寫之前，不會有別的還原、儀表直寫、即時寫入插進來讓目標過期。
     * [plan] 用確認過的快取（[ecuRows]）算這次要寫的表；回 null＝跟使用者確認過的計畫不同，不開始還原，回 `Ok(null)`（請使用者重新確認；
     * 確認那一步照樣會先送出排著的修改）。確認途中畫面又交來要還原的表的修改，回 [Confirmed.Busy]、不開始（還原會蓋掉它）。
     * 其餘同 [restore]（`commit = true`）。
     */
    suspend fun confirmedRestore(
        reread: Collection<Int>, recheck: Set<Int> = emptySet(), learning: List<Int> = emptyList(),
        plan: () -> Map<Int, List<LongArray>>?,
    ): Confirmed<RestoreReport?> {
        if (_closed.value) return Confirmed.Busy
        return try {
            submit {
                confirmNow(reread)?.let { return@submit it }
                if (_closed.value) return@submit Confirmed.Busy
                val targets = plan() ?: return@submit Confirmed.Ok(null)
                // 還原範圍確定了：從這一刻鎖到還原做完（畫面不給改、交來的修改不收），還原中途交來的修改不會被蓋掉。
                // 上鎖和檢查都在畫面的執行緒做：畫面改值（檢查可寫 → 改編輯器 → 交進通道）是一整段，不會夾在上鎖和檢查中間
                val hold = Hold(restoreScope(targets.keys, learning))
                var busy = true
                try {
                    editor.onUi {
                        _commands.update { it + hold }; publishHeld()
                        // 鎖之前畫面已經交來要還原的表的修改：還原會蓋掉它（換世代作廢），不開始，稍後再試。
                        // 已經進了待送的（[desired]）不會在這裡：上面的確認先送完了，送不出去的整件回沒確認
                        busy = _closed.value || queued.value.any { it.absId in hold.ids || it.absId in targets.keys || it.absId in learning }
                    }
                    if (busy) return@submit Confirmed.Busy
                    Confirmed.Ok(commitRestore(targets, restoreNow(targets, recheck, learning), hold))
                } finally { _commands.update { l -> l.filter { it !== hold } }; publishHeld() }
            }
        } catch (e: CancellationException) { currentCoroutineContext().ensureActive(); Confirmed.Busy }
    }

    /**
     * 不經即時寫入、直接寫 ECU 的操作（ReX 的儀表鈕）：排在通道上跟其他寫入、存檔依序做，做完整張重讀 [ids] 換進編輯器。
     * **鎖表**：輪到它時，在畫面的執行緒上把 [ids] 鎖住（畫面不給改，[held]），一直鎖到重讀換進編輯器為止。
     * 編輯器裡那幾張表因此不會在「ECU 已經被直寫改了、編輯器還是舊值」的時候被改——使用者看到、改到的永遠是 ECU 上的值，
     * 不需要逐位元合併。鎖之前已經交來、還排在通道後面的修改，上鎖時一起收進來（通道裡那份換世代作廢），直寫之前照一般寫入先送。
     * 正常情況下重讀只要一次往返，鎖的時間很短。
     * 重讀不到：表維持鎖著（同清除命令後沒重讀成功），記成不確定，背景自動重讀（[rereadRetryMs] 起、加倍到 [rereadRetryMaxMs]），
     * 讀到、換進編輯器才解開；[readTable]、打開那張表的背景同步（[prepare]）、存檔和規劃前的確認（[confirmed]）也會解開它。
     * 排著的修改沒被 ECU 確認（被拒、讀回不同、超出範圍、送失敗、不准寫）：不做直寫、解鎖、丟例外（使用者看得到；直寫之後的重讀會蓋掉那筆修改的痕跡）。
     * 排隊期間換了連線也不做。重讀換進編輯器之後，這張表之前的復原紀錄作廢（[LiveEditor.externallyChanged]）。
     * 呼叫的人被取消不中斷。
     * [turnsOn]：這次直寫會把哪張表的第一格改成什麼值（ReX 儀表開 AT：那張開關表 → 1）。照互斥規則（[Interlocks]）會把功能打開的，
     * 直寫之前先把 ECU 上衝突的功能關掉、讀回確認（跟功能頁同一套，[interlock]）；關不掉就不做直寫、丟例外。
     * [changed]：[block] 回來之後問它這次有沒有送出寫入幀。確定沒送（例如 ECU 上已經是要的狀態）而重讀又讀不到時，
     * 只記成不確定（下次寫之前先同步），不鎖表、不作廢復原紀錄；[block] 丟例外一律當成可能送了。
     * **別的操作先鎖了這幾張表**（寫回備份、清除命令從畫面那邊呼叫的那一刻就鎖，這件直寫可能還在送排著的修改、關衝突）：
     * 使用者已經確認那個操作，直寫不搶在它前面寫——開始 [block] 之前看一次；[block] 拿到的函式（beforeFrame）要在**真的送出寫入幀的前一刻**再叫一次，
     * 這時被鎖了（或已經關閉）就丟例外、一幀都不送（可能在 I/O 執行緒上叫，只讀執行緒安全的狀態）。已經送出的照舊做完。
     */
    suspend fun <T> externalWrite(
        ids: Collection<Int>, turnsOn: Map<Int, Long> = emptyMap(), changed: (T) -> Boolean = { true }, block: suspend (beforeFrame: () -> Unit) -> T,
    ): T = submit {
        val mine = ids.filter { it in _ecu.value && it in initial }.toSet()
        locking(mine) { hold ->
            // 先送排著的修改，看每一張這次的結果：ECU 拒絕、沒照收（讀回不同）、超出範圍沒送、送失敗、不准寫，都不算送成——
            // 這時候不做直寫（使用者的修改沒進 ECU，直寫加重讀會把它的痕跡蓋掉、還回報儀表鈕成功），丟例外讓使用者看到
            sendPending(mine, hold)?.let { (id, st) ->
                throw IllegalStateException("${name(id)}: pending changes were not confirmed by the ECU (${st ?: "not sent"}); direct write not sent")
            }
            // 排隊期間換了連線（斷線重連、換了 ECU）：不做（直寫會送到另一條連線）
            if (!connected()) throw IllegalStateException("ECU connection changed")
            // 互斥：直寫要打開的功能，先關掉 ECU 上衝突的（這幾張正要直寫的表不算衝突對象）
            switching += turnsOn.keys
            try {
                for ((id, value) in turnsOn) interlock(id, value)?.let { b -> throw IllegalStateException("${b.why}; direct write not sent") }
            } finally { switching -= turnsOn.keys }
            // 這件工作自己的鎖（含巢狀的）以外，還有別的鎖鎖著這幾張表：別的操作（寫回備份、清除命令）已經排在後面等。
            // 只讀 StateFlow 與這裡複製的清單，送幀的執行緒也能叫
            // 看的是這次直寫會動的**每一張**表（[ids]、[turnsOn]），不只開始時讀到、要重讀換進編輯器的那幾張（[mine]）：
            // 開始時沒讀到的開關，寫回備份照樣會處理它（先關掉），直寫不能搶在前面把它打開
            val ours = owned.toList()
            val watched = ids.toSet() + turnsOn.keys
            fun taken(): Boolean = _commands.value.any { h -> ours.none { it === h } && h.ids.any { it in watched } }
            val veto = Delivery()
            val beforeFrame: () -> Unit = {
                if (_closed.value || taken()) {
                    veto.done = true
                    throw IllegalStateException(if (_closed.value) "live tuning closed; direct write not sent" else HELD_FIRST)
                }
            }
            if (taken()) throw IllegalStateException(HELD_FIRST)
            var maybe = true
            try { block(beforeFrame).also { maybe = changed(it) } } finally {
                // 鎖著：畫面交不來修改，重讀直接整張換進編輯器；沒換進去就鎖到重讀成功。送幀前被擋下的確定沒送
                for (id in mine) rereadOrLock(id, hold, "a direct ECU write", lock = maybe && !veto.done)
            }
        }
    }

    /**
     * 鎖住 [ids]（畫面不給改，[held]）再做 [block]，做完解鎖——直寫（[externalWrite]）與互斥關衝突（[clearConflicts]）共用。只在通道上呼叫。
     * 上鎖、收起排著的修改都在畫面的執行緒做：畫面改值（檢查可寫 → 改編輯器 → 交進通道）是一整段，不會夾在中間。
     * 鎖之前已經交來、還排在通道後面的修改一起收進來（通道裡同一份換世代作廢，不會再算一次），照交來的順序算進待送；
     * 要不要先送由 [block] 決定（[sendPending]）。
     */
    private suspend fun <T> locking(ids: Set<Int>, block: suspend (Hold) -> T): T {
        val hold = Hold(ids)
        var taken: List<Edit> = emptyList()
        var epochs: Map<Int, Long> = emptyMap()
        owned += hold
        try {
            editor.onUi {
                _commands.update { it + hold }; publishHeld()
                taken = queued.value.filter { it.absId in ids }
                if (taken.isNotEmpty()) queued.update { l -> l.filter { q -> taken.none { it === q } } }
                epochs = ids.associateWith { epoch(it) }
            }
            bumpEpochs(ids)
            for (q in taken) if (q.epoch == epochs[q.absId]) schedule(q.absId, q.rows, q.overEcu)
            return block(hold)
        } finally { owned.removeAll { it === hold }; _commands.update { l -> l.filter { it !== hold } }; publishHeld() }
    }

    /**
     * 把 [ids] 排著的修改照一般寫入送完（[own]＝呼叫的人自己的鎖，它鎖著的表照樣送）。只在通道上呼叫。
     * 回 null＝都確認進 ECU 了；否則是第一張沒確認的表和它的狀態（null＝沒送）。
     */
    private suspend fun sendPending(ids: Collection<Int>, own: Hold): Pair<Int, TableState?>? {
        val sent = ids.filter { it in desired }.associateWith { flush(it, own = own) }
        val id = ids.firstOrNull { it in desired } ?: sent.entries.firstOrNull { (_, st) -> st != null && st != TableState.Synced }?.key ?: return null
        return id to (sent[id] ?: _states.value[id])
    }

    /**
     * ECU 上的 [absId] 被別的路改了（直寫、互斥關衝突）之後整張重讀、換進編輯器。沒換進去——讀不到、讀取自己逾時、連線換了、
     * 編輯器不收——都鎖到整張重讀換進編輯器為止（[lockUntilRead]，背景自動重讀）；真的被關閉才往外丟（鎖照樣留著，整包寫入改用 ECU 現值）。
     * [lock]＝false：呼叫的人確定這次沒送出任何寫入幀——沒換進去只記成不確定（下次寫之前先同步），不鎖。只在通道上呼叫。
     * 回重讀到、已經換進編輯器的整張值；沒換進去回 null。
     */
    private suspend fun rereadOrLock(absId: Int, own: Hold?, after: String, lock: Boolean = true): List<LongArray>? {
        fun keep() { if (lock) lockUntilRead(absId) else uncertain += absId }
        val why = try {
            val r = readTableNow(absId, own = own)
            r.getOrNull()?.let { return it.rows }
            r.exceptionOrNull()!!.let { it.message ?: it::class.simpleName ?: "error" }
        } catch (e: CancellationException) {
            // 讀取自己的逾時（工作還活著）當成一般失敗；真的被中斷（關閉）也先把鎖留下再往外丟
            if (!currentCoroutineContext().isActive) { keep(); throw e }
            e.message ?: "read timed out"
        }
        log("${name(absId)}: not re-read after $after ($why)" + if (lock) "; locked until re-read" else "")
        keep()
        return null
    }

    /** 正在做互斥處理的表（只在通道上動）：巢狀的關衝突不回頭動它們（它們正要被打開，還沒寫）。 */
    private val switching = HashSet<Int>()

    /**
     * 互斥（[Interlocks]）：[absId] 第一格要改成 [new]。讀 ECU 現值，這一步會把功能打開的話，先把衝突的功能關掉、讀回確認（[clearConflicts]）。
     * 回 null＝可以寫（沒有規則、本來就開著、或衝突都確認關了）；否則是不能寫的原因（[Blocked.why]，以 [INTERLOCK] 開頭）
     * 和這次寫入想打開的位元（[Blocked.bits]）。只在通道上呼叫。
     */
    private suspend fun interlock(absId: Int, new: Long): Blocked? {
        val rules = interlocks ?: return null
        if (!rules.governs(absId)) return null
        // 定義檔裡沒有這張表（直寫的對象不在調校包裡）：讀不了現值，當成原本關著
        val old = tune.definition(absId)?.takeIf { absId in _ecu.value }?.let { def ->
            try { readRow(def, 0)[0] } catch (e: CancellationException) {
                if (!currentCoroutineContext().isActive) throw e
                return Blocked("$INTERLOCK${def.name} could not be read (${e.message ?: "timed out"})", null)
            } catch (e: Exception) { return Blocked("$INTERLOCK${def.name} could not be read (${e.message ?: e::class.simpleName})", null) }
        } ?: 0L
        val rule = rules.rule(absId, old, new) ?: return null
        return clearConflicts(rule.clears)?.let { Blocked(INTERLOCK + it, rule.turnedOn) }
    }

    /**
     * 互斥沒過：[why]＝原因（以 [INTERLOCK] 開頭）；[bits]＝這次寫入想在第一格打開、沒開成的位元（整格的開關是全部位元）。
     * null＝連這張表自己的現值都讀不到，不知道哪幾個位元是這次想打開的——不換回，內容留著、標成失敗。
     */
    private class Blocked(val why: String, val bits: Long?)

    /**
     * 把 [clears] 這幾個開關在 ECU 上關掉並確認（只在通道上呼叫）。回 null＝都確認關著；否則是原因，呼叫的人就不開它要開的功能。
     * - 定義檔裡沒有的表＝這顆 ECU（這個版本）沒有那個功能，不算。
     * - **這裡關不了的表**——正在被外層的操作打開（[switching]）、定義檔有但調校檔沒帶這張表、這次連線開始時沒讀到（沒有備份）——
     *   不寫，但照樣讀 ECU 現值（[confirmOff]）：確認關著（或 ECU 回這個物件不存在）才算；開著、確認不了就回原因，一幀都不寫。
     *   調校檔沒帶不代表 ECU 上沒開著；外層正要打開的表可能本來就開著一部分（表 42 的另一個怠速音效位元）。
     * - **跟著別張表變的開關**（[Interlocks.Clear.follows]：Super XX 的 14 跟著 1500）照規則的順序排在那張表後面：先關那張表，
     *   再看這一個（這時讀起來已經是關的，不用寫；直接寫它本來就不生效）。它自己關不了（只能讀）時，也等那張表關了才讀——
     *   這一項確認不了的話，前面那張表已經關掉了（跟其他衝突關到一半失敗一樣：關掉的維持關著，要開的那一個不開）。
     * - 其餘的表先鎖住（[locking]）；鎖之前使用者排著的修改照一般寫入先送（例如表 42 的別的位元），送不成就回原因——
     *   不拿編輯器裡沒送出的值判斷 ECU 上關了沒，也不讓之後整格重送把剛關掉的位元帶回來。
     * - 每一張讀 ECU 現值：開著才寫（只清該清的位元）、讀回確認；最後整張重讀換進編輯器（編輯器跟著 ECU，
     *   換了值的表之前的復原紀錄作廢——復原不能把剛關掉的功能整格開回來），**以最後重讀到的值為準**（[clearOne]）。
     */
    private suspend fun clearConflicts(clears: List<Interlocks.Clear>): String? {
        var inTune: Set<Int> = emptySet()
        editor.onUi { inTune = clears.filter { tune.rows(it.absId) != null }.map { it.absId }.toSet() }
        val todo = ArrayList<Interlocks.Clear>()
        val probes = ArrayList<Pair<Interlocks.Clear, String>>()
        for (c in clears) {
            if (tune.definition(c.absId) == null) continue
            when {
                c.absId in switching -> probes += c to "it is being switched by the same operation"
                c.absId !in inTune -> probes += c to "it is not in this tune"
                c.absId !in _ecu.value || c.absId !in initial -> probes += c to "it was not read when live tuning started"
                else -> todo += c
            }
        }
        val ids = todo.map { it.absId }.toSet()
        // 跟著別張表變的開關（[Interlocks.Clear.follows]：Super XX 的 14 跟著 1500），而那張表這次就要在這裡關掉：現在讀到的是那張表還開著時的值，
        // 等它關了、重讀確認之後才看（[todo] 照規則的順序，那張表排在前面）。其他關不了的先看：有一個開著（或確認不了）就整件不做，一幀都還沒寫
        val (later, first) = probes.partition { (c, _) -> c.follows != null && c.follows in ids }
        for ((c, cannot) in first) confirmOff(c, cannot)?.let { return it }
        if (todo.isEmpty()) return null
        return locking(ids) { hold ->
            sendPending(ids, hold)?.let { (id, st) -> return@locking "${name(id)} has changes the ECU did not confirm (${st ?: "not sent"})" }
            if (!connected()) return@locking "ECU connection changed"
            for (c in todo) clearOne(c, hold)?.let { why -> return@locking "${name(c.absId)} $why" }
            for ((c, cannot) in later) confirmOff(c, cannot)?.let { return@locking it }
            null
        }
    }

    /**
     * 這裡關不了的衝突開關（原因 [cannot]，見 [clearConflicts]）：讀 ECU 現值。回 null＝確認關著，或 ECU 明確回「這個物件不存在」
     * （0x06020000，而且 abort 指名的就是這個物件——別的讀取遲到的 abort 不算）；開著、讀不到都回原因。只讀不寫。只在通道上呼叫。
     */
    private suspend fun confirmOff(c: Interlocks.Clear, cannot: String): String? {
        val def = tune.definition(c.absId) ?: return null
        if (!connected()) return "ECU connection changed"
        val cell = try { readRow(def, 0)[0] } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            return "${def.name} is not confirmed off (${e.message ?: "timed out"})"
        } catch (e: SdoAbortException) {
            if (e.abort.code == NO_OBJECT && e.abort.index == EcuSync.index(def) && e.abort.sub == 0) return null
            return "${def.name} is not confirmed off (${e.abort})"
        } catch (e: Exception) { return "${def.name} is not confirmed off (${e.message ?: e::class.simpleName ?: "error"})" }
        return if (c.isOn(cell)) "${def.name} is on and cannot be turned off here ($cannot)" else null
    }

    /**
     * [clearConflicts] 的一張：讀 ECU 現值，開著就寫成關、讀回確認，最後整張重讀換進編輯器。回 null＝確認關著。
     * - 寫之前再看一次鎖：別的操作（寫回備份、清除命令）已經從畫面那邊鎖了這張表，就不寫（使用者確認了那個操作，不搶在它前面）。
     *   看兩次：送之前，和**寫入幀交給傳輸的前一刻**（[SdoPort.write] 的 beforeFirstFrame——連線的鎖都等過了；等鎖的期間被鎖的也擋得住）。
     * - **以最後取得的值為準**：寫後那一列讀回是關的、接著整張重讀卻又開著（韌體自己改回去），不算關掉；
     *   寫後那一列讀回還開著、接著整張重讀已經關了（韌體慢一拍才生效），算關掉；寫了卻沒重讀到的（表鎖著等重讀），確認不了。
     *   寫入收到 ACK 之後那一列的讀回失敗（逾時、讀取被拒）不算這次關閉失敗：一樣看最後整張重讀——重讀到關著就算關了，沒重讀到才確認不了。
     *   寫入本身失敗（ECU 拒絕、沒回 ACK、不准寫、被別的操作鎖了）照舊回原因。
     */
    private suspend fun clearOne(c: Interlocks.Clear, hold: Hold): String? {
        val id = c.absId
        val def = tune.definition(id) ?: return null
        fun on(row: LongArray) = c.isOn(row[0])
        val touchedBefore = id in _touched.value
        val uncertainBefore = id in uncertain
        // 寫入幀交給傳輸了（交付的前一刻設，可能在 I/O 執行緒上）
        val out = Delivery()
        var writing = false
        // 寫入收到 ACK、那一列讀回卻還開著：先不下結論，看最後整張重讀
        var stillOn = false
        // 寫入收到 ACK 了（之後的讀回失敗不算這次關閉失敗）
        var acked = false
        // 這件通道工作自己的鎖以外的鎖（交付前回呼可能在 I/O 執行緒上叫：只讀 StateFlow 與這裡複製的清單）
        val ours = owned.toList()
        fun taken(): Boolean = _commands.value.any { h -> h !== hold && ours.none { it === h } && id in h.ids }
        val why: String? = try {
            val cur = readRow(def, 0)
            when {
                !on(cur) -> null
                _states.value[id] is TableState.Refused -> "is on and the ECU refuses writes to it"
                commandPending(id, except = hold) -> "is on and was not turned off (another ECU operation is waiting for this table)"
                else -> admit()?.let { "was not turned off ($it)" } ?: run {
                    val off = cur.copyOf().also { it[0] = if (c.mask == null) 0L else it[0] and c.mask.inv() }
                    uncertain += id
                    val back = txn {
                        writing = true
                        link.write(EcuSync.index(def), 0, EcuSync.encodeRow(def, off)) {
                            if (taken()) throw HeldBeforeFirstFrame()
                            _touched.update { it + id }
                            out.done = true
                        }
                        writing = false
                        acked = true
                        _written.update { (a, b) -> (a + 1) to (b + 1) }
                        log("${def.name}: turned off for an interlock")
                        readRow(def, 0)
                    }
                    stillOn = on(back)
                    null
                }
            }
        } catch (e: WriteNotAdmittedException) {
            // 第一幀就不准：一幀都沒送
            out.done = false
            if (!touchedBefore) _touched.update { it - id }
            if (!uncertainBefore) uncertain.remove(id)
            "was not turned off (${e.message})"
        } catch (e: HeldBeforeFirstFrame) {
            // 等連線的期間別的操作鎖了這張表：一幀都沒送
            if (!uncertainBefore) uncertain.remove(id)
            "is on and was not turned off (another ECU operation is waiting for this table)"
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) { if (out.done) lockUntilRead(id); throw e }
            "was not confirmed off (${e.message ?: "timed out"})"
        } catch (e: SdoAbortException) {
            if (writing && refusal(e.abort.code)) setState(id, TableState.Refused(e.abort.toString()))
            "was not confirmed off (${e.abort})"
        } catch (e: Exception) { "was not confirmed off (${e.message ?: e::class.simpleName ?: "error"})" }
        // 編輯器跟著 ECU：送了寫入幀卻沒重讀到就鎖著；沒送的讀不到只記成不確定
        val after = rereadOrLock(id, hold, "an interlock write", lock = out.done)
        // 寫入收到 ACK、之後那一列讀回出錯，但整張重讀到了：以重讀到的值為準（下面）；其餘的錯誤照實回
        if (why != null && !(acked && after != null)) return why
        // 以最後取得的值為準：整張重讀到了就看它（寫後那一列讀回還開著、整張重讀已經關了，算關了）；
        // 沒重讀到——寫過的確認不了，沒寫的照剛才讀到的（關著）
        return when {
            after != null -> when {
                !on(after[0]) -> null
                // 那一列讀回就還開著，或讀回出錯、沒看到它關過
                stillOn || why != null -> "is still on after it was written off"
                else -> "is on again after it was turned off"
            }
            out.done -> "was written off but could not be re-read"
            else -> null
        }
    }

    /**
     * 直寫、清除命令、還原之後沒重讀成功：ECU 上是什麼不確定、編輯器可能是舊值。鎖到整張重讀換進編輯器為止，背景自動重讀（只在通道上呼叫）。
     * 開始時就讀不到的表（不在 [_ecu]）本來就不能寫、畫面也不能全讀：不鎖（鎖了解不開）。
     */
    private fun lockUntilRead(absId: Int) {
        uncertain += absId
        if (absId !in _ecu.value) return
        _reread.update { it + absId }; publishHeld()
        retryLocked(absId)
    }

    /** 正在背景重讀的鎖著的表（只在通道上動）：同一張只排一個。 */
    private val retrying = HashSet<Int>()

    /** 背景重讀鎖著的表：讀到、換進編輯器（解鎖）就停；讀不到隔一陣子再試（間隔加倍）。連線換了、關閉了、已經解開了就停。 */
    private fun retryLocked(absId: Int, attempt: Int = 0) {
        if (_closed.value) return
        if (attempt == 0 && !retrying.add(absId)) return
        val wait = (rereadRetryMs shl attempt.coerceAtMost(5)).coerceAtMost(rereadRetryMaxMs)
        ws.launch {
            delay(wait)
            post {
                if (_closed.value || absId !in _reread.value || !connected()) { retrying -= absId; return@post }
                // 清除命令排著：命令自己會重讀，之後再看
                val why = if (commandPending(absId)) "ECU command pending" else try {
                    readTableNow(absId, yieldToCommand = true).exceptionOrNull()?.let { it.message ?: it::class.simpleName ?: "error" }
                } catch (e: CancellationException) {
                    // 真的被中斷（關閉）：不再排。讀取自己的逾時（工作還活著）當成一般失敗，照樣再排——不然鎖會一直留著、也排不了下一次
                    if (!currentCoroutineContext().isActive) { retrying -= absId; throw e }
                    e.message ?: "read timed out"
                }
                if (absId !in _reread.value) { retrying -= absId; return@post }
                log("${tune.definition(absId)?.name ?: absId}: background re-read of a locked table failed (${why ?: "not applied"})")
                retryLocked(absId, attempt + 1)
            }
        }
    }

    private suspend fun flushAllNow(stop: () -> Boolean): Map<Int, TableState?> {
        val pending = (desired.keys + _states.value.filterValues { it is TableState.Failed }.keys).toSet()
        for (id in pending) {
            if (stop()) { pending.forEach { cancelTimer(it) }; break }
            flush(id, halt = stop)
        }
        return pending.associateWith { _states.value[it] }
    }

    /** 還有修改沒確認寫進 ECU（排著沒處理、排著沒送、或狀態不是已同步）。 */
    fun hasUnsent(): Boolean = queued.value.isNotEmpty() || _unsent.value.isNotEmpty() || _fullWriting.value.isNotEmpty() ||
        _states.value.values.any { it != TableState.Synced }

    private fun same(a: List<LongArray>?, b: List<LongArray>?): Boolean =
        a != null && b != null && a.size == b.size && a.indices.all { a[it].contentEquals(b[it]) }

    private fun setState(absId: Int, s: TableState?) {
        when (s) {
            is TableState.Refused, is TableState.Mismatch, is TableState.Failed -> _guarded.update { it + absId }
            null, TableState.Synced -> _guarded.update { it - absId }
            else -> Unit // Pending／Writing／OutOfRange：保護照舊（新的待送修改不代表前一筆已被 ECU 收下）
        }
        _states.update { if (s == null) it - absId else it + (absId to s) }
    }
    private fun setEcu(absId: Int, rows: List<LongArray>) = _ecu.update { it + (absId to rows.map { r -> r.copyOf() }) }

    /**
     * 全寫：不等停手，整張表每一列都送一次，跟 ECU 上一樣的列也送。在畫面的執行緒呼叫。
     * 快取不算數的表（[uncertain]，例如儀表直寫後沒重讀成功）先背景同步：使用者改過的格子保留，其他換成 ECU 現值，
     * 再整張照合併後的編輯器送、逐格檢查範圍（同步帶進原本就超出範圍的 ECU 值，整張照規則回 [TableState.OutOfRange]）；讀不到就不送。
     * 從按下到做完，這張表在畫面上不給改（[writable]、[editLocked]）；送的是輪到它時的編輯器內容（排在前面的修改都算進去了）。
     * 畫面還是交來修改（[onEdited]）的話照收，排在全寫後面、做完後照一般修改送，不會被全寫的結果吃掉。
     * 範圍檢查照舊：有格子超出定義檔範圍就整張不送。
     * 回傳這次全寫的結果：[TableState.Synced]＝每一列都寫進去、讀回一致；[TableState.Mismatch]＝ECU 回了確認但有 [TableState.Mismatch.cells] 格
     * 讀回不同（ECU 沒照收，編輯器已換成 ECU 上的值）；[TableState.Pending]＝不准寫、沒送；其他照狀態；null＝不能寫（鎖著、被拒、關閉）。
     * [revertBlocked]（功能頁的互斥開關用）：互斥沒過（衝突的功能沒能先關掉，這張表沒寫）時，在**同一件通道工作**裡
     * （全寫的凍結還沒解除、畫面還不能改這張表）把沒開成的開關換回 ECU 上的值——只換這次想打開的位元；同一張表其他還沒送的修改
     * （同一格的別的位元、別的格子、凍結期間交來排著的）留著、照一般寫入再送（[resync] 的 revert）。回傳照樣是
     * [TableState.Failed]（原因以 [INTERLOCK] 開頭），畫面上的狀態則是換回之後的（已同步或等停手）。換不回去（讀不到）就照沒帶這個參數的做法：
     * 內容留著、標成失敗。不帶這個參數（表格編輯器、貼上、復原）一律是內容留著、標成失敗。
     * [revertMask]：按的那個控制項管第一格的哪幾個位元（位元開關；null＝整格）。換回只換這幾個位元裡沒開成的——
     * 整張送出的是當時編輯器的整格，同一格別的位元可能是別筆還沒送成的修改（例如表格編輯器先前打開、互斥沒過留著的另一個位元），
     * 那些照表格那條路的規則留著（內容留著、之後照一般寫入再送，再沒過就標成失敗），不跟著這個控制項一起換回。
     */
    suspend fun writeTable(absId: Int, revertBlocked: Boolean = false, revertMask: Long? = null): TableState? {
        if (!writable(absId)) return null
        testSeam?.invoke("checked")
        fullWriting(absId, +1)
        testSeam?.invoke("copied")
        return try { submit { try { fullWrite(absId, revertBlocked, revertMask) } finally { fullWriting(absId, -1) } } }
        catch (e: CancellationException) {
            // 呼叫的人被取消：全寫照樣做完（凍結在做完時解除）。關閉：收掉
            if (_closed.value) _fullWriting.value = emptyMap()
            throw e
        }
    }

    private suspend fun fullWrite(absId: Int, revertBlocked: Boolean = false, revertMask: Long? = null): TableState? {
        if (!open(absId)) return null
        // 快取不算數的表（儀表直寫後沒重讀成功、寫了沒確定收到…）：編輯器裡沒改的格子可能是 ECU 上已經被別的路改掉的舊值。
        // 先背景同步（保留使用者的修改，其他格子換成 ECU 現值）再整張送；讀不到就不送（不把舊值整列寫回）
        if (absId in uncertain) {
            val why = resync(absId, inline = true)
            if (why != null) {
                log("${tune.definition(absId)?.name ?: absId}: full write not sent, re-read failed ($why)")
                if (_states.value[absId] !is TableState.Refused) setState(absId, TableState.Failed(why))
                return _states.value[absId]
            }
            if (!open(absId)) return null
        }
        var rows: List<LongArray>? = null
        editor.onUi { if (!_closed.value) rows = copyRows(absId) }
        val mine = rows ?: return null
        if (!open(absId)) return null
        noteEdit(absId, mine)
        setDesired(absId, mine)
        cancelTimer(absId)
        return flush(absId, full = true, revertBlocked = revertBlocked, revertMask = revertMask)
    }

    /**
     * 全讀：從 ECU 重讀整張表，換進編輯器（可以復原），ECU 現值以它為準。沒送的改動被讀到的值蓋掉（XTune 也是）。
     * 命令後鎖住的表（[commandThenRead]）這樣解開。讀不到、換不進編輯器（[LiveEditor.load] 回 false、連線換了）回失敗，什麼都不改。
     */
    suspend fun readTable(absId: Int): Result<ReadBack> {
        if (_closed.value) return Result.failure(IllegalStateException("live tuning closed"))
        return try { submit { readTableNow(absId, implicit = false) } } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            Result.failure(IllegalStateException("live tuning closed"))
        }
    }

    /** 重讀時畫面已經交來這張表的新修改（還在 [queued]）：不換進編輯器（換了會蓋掉它），呼叫端稍後再試或改走背景同步。 */
    private class EditedDuringRead : IllegalStateException("the table was edited during the re-read")

    /**
     * [keepQueued]：隱含的重讀（[confirmed]、[externalWrite]）不能蓋掉重讀途中交來的修改；使用者按的全讀照舊整張換。
     * [implicit]：不是使用者按的全讀（[readTable] 給 false）。隱含的重讀讀到跟編輯器不同（ECU 被別的路改了）、或表鎖著等重讀，
     * 換進去之後這張表之前的復原紀錄作廢（[LiveEditor.externallyChanged]）。
     */
    private suspend fun readTableNow(absId: Int, keepQueued: Boolean = false, yieldToCommand: Boolean = false, own: Hold? = null, implicit: Boolean = true): Result<ReadBack> {
        val def = tune.definition(absId) ?: return Result.failure(IllegalArgumentException("table $absId not in definitions"))
        if (!connected()) return Result.failure(IllegalStateException("ECU connection changed"))
        val rows = try {
            when (val r = EcuSync.readTable(link, def)) {
                is TableRead.Ok -> r.rows
                is TableRead.Failed -> return Result.failure(IllegalStateException(r.reason))
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { return Result.failure(e) }
        if (!connected()) return Result.failure(IllegalStateException("ECU connection changed"))
        val c = commitRead(absId, rows, own, keepQueued, yieldToCommand, implicit)
        return c.exceptionOrNull()?.let { Result.failure(it) } ?: Result.success(ReadBack(rows.map { it.copyOf() }, c.getOrThrow()))
    }

    /**
     * 把整張讀到的 [rows] 換進編輯器（全讀、命令後重讀）：在畫面的執行緒一次做完（見類別說明）。
     * 回傳編輯器原本是否不同；換不進去回失敗（什麼都沒改）。[own]＝呼叫的清除命令自己（它的鎖不算擋著）。
     */
    private suspend fun commitRead(absId: Int, rows: List<LongArray>, own: Hold?, keepQueued: Boolean = false, yieldToCommand: Boolean = false, implicit: Boolean = true): Result<Boolean> {
        var result: Result<Boolean> = Result.failure(IllegalStateException("editor not updated"))
        var committed = false
        try {
            editor.onUi {
                if (_closed.value) { result = Result.failure(IllegalStateException("live tuning closed")); return@onUi }
                if (!connected()) { result = Result.failure(IllegalStateException("ECU connection changed")); return@onUi }
                if (keepQueued && queued.value.any { it.absId == absId }) { result = Result.failure(EditedDuringRead()); return@onUi }
                // 定時更新（[refresh]）：讀的途中排進了這張表的清除命令，不把清除前的值換進去（命令自己會重讀）
                if (yieldToCommand && commandPending(absId, except = own)) { result = Result.failure(IllegalStateException("ECU command pending")); return@onUi }
                // 使用者自己按的全讀照舊可以復原（XTune 也是）；隱含的重讀讀到不同、鎖著等重讀的表，復原紀錄作廢（見 [adopt]）
                val why = adopt(absId, rows, own, external = implicit) { result = Result.success(it) }
                if (why != null) result = Result.failure(IllegalStateException(why)) else committed = true
            }
        } catch (e: CancellationException) {
            if (!committed) throw e
        }
        return result
    }

    /**
     * 把整張確認過的 ECU 值 [rows] 換進編輯器、結清這張表——**唯一的出口**：全讀與各種重讀（[commitRead]）、寫回備份的結果（[commitRestore]）都到這裡。
     * 只在畫面的執行緒（[LiveEditor.onUi] 裡）呼叫，中間沒有掛起點。回 null＝換進去了（[changed] 收到編輯器原本是否不同）；否則是原因，什麼都沒改。
     * 換進編輯器的規則都在這裡，不靠各個入口自己記得：
     * - 換之前確認沒關閉、連線沒換、尺寸相合；編輯器不收（[LiveEditor.load] 回 false）就不換。
     * - **復原紀錄**：鎖著等重讀的表（ECU 被別的路改過、編輯器是舊值），或 [external]（不是使用者自己要的換入）而且跟編輯器不同——
     *   換進去之後這張表之前的復原紀錄作廢，連這一次換入留下的那一筆也是：復原不能把別的路改之前的整格值送回 ECU。
     * - 這裡的狀態一起換：換世代（之前排著的複本作廢）、快取、待送、使用者的修改、不確定、解鎖（[unlockReread]）。
     * [own]＝呼叫的人自己的鎖（別的清除命令還排著這張表就不清狀態）；[badge]＝有過狀態的表留著「已同步」。
     */
    private fun adopt(absId: Int, rows: List<LongArray>, own: Hold?, external: Boolean, badge: Boolean = false, changed: (Boolean) -> Unit = {}): String? {
        if (_closed.value) return "live tuning closed"
        if (!connected()) return "ECU connection changed"
        val now = tune.rows(absId) ?: return "not in the tune"
        if (now.size != rows.size || now.indices.any { now[it].size != rows[it].size }) return "ECU rows do not fit the tune"
        val differs = !same(now, rows)
        // 比對、複製完、真的換進去之前再確認一次連線
        if (!connected()) return "ECU connection changed"
        if (differs && !editor.load(absId, rows.map { it.copyOf() })) return "editor not updated"
        val locked = absId in _reread.value
        if (!locked && external && differs) editor.externallyChanged(absId)
        bumpEpochs(listOf(absId))
        if (absId in _ecu.value) setEcu(absId, rows)
        cancelTimer(absId); setDesired(absId, null)
        resetIntent(absId, rows)
        uncertain.remove(absId)
        if (_states.value[absId] !is TableState.Refused && !commandPending(absId, except = own))
            setState(absId, if (badge && _states.value[absId] != null) TableState.Synced else null)
        // 解鎖放最後：世代、快取、編輯基準都換好了才讓畫面改。先解鎖的話，別的執行緒（沒有畫面執行緒的編輯器、看 [held] 的人）
        // 會在換世代之前看到「沒鎖」，那時交來的修改會被當成換入之前的舊複本丟掉
        if (locked) unlockReread(absId)
        changed(differs)
        return null
    }

    /**
     * 送一個會讓 ECU 自己改掉 [ids] 的命令（清除學習值），等 [settleMs] 再重讀 [ids]，每張讀到就換進編輯器（[editor]）。
     * 從呼叫那一刻起 [ids] 就鎖住（不能即時寫，畫面的改動不送；之前複製的作廢）。輪到它時，[ids] 還沒送的改動先收起來；
     * 整段做完之前別的事都排在後面。工作在這個物件自己的通道上，呼叫的頁面離開也會做完（[close] 才會中斷）。
     * 這個版本不知道命令「什麼時候交給傳輸」：[command] 丟 [WriteNotAdmittedException] 算確定沒送，其他（回傳、別的例外、被取消）都當成可能已送。
     * 連線層能回報交付時點的，用 [deliver] 那個版本。
     */
    suspend fun commandThenRead(
        ids: List<Int>, settleMs: Long, attempts: Int = 3, retryDelayMs: Long = 300,
        command: suspend () -> String?,
    ): CommandRead = commandThenRead(ids, settleMs, attempts, retryDelayMs, deliver = { delivered ->
        try { command().also { delivered() } } catch (e: WriteNotAdmittedException) { throw e } catch (e: Throwable) { delivered(); throw e }
    })

    /** [commandThenRead] 的 [deliver] 回報命令已交給傳輸（可能在別的執行緒呼叫）。 */
    private class Delivery { @kotlin.concurrent.Volatile var done = false }

    /**
     * 同上，但 [deliver] 會在命令的第一幀**交給傳輸的那一刻**呼叫它拿到的回呼（例如 [EcuLink.calCommand] 的 onDelivered）。
     * 收起來的改動：回呼沒被叫就結束的（正常返回、丟例外、被取消——例如排在連線鎖後面時整包寫入停掉即時調校）都算確定沒送：
     * 放回待送、標 [TableState.Pending]，不重讀（回 [CommandRead.notSent]，或照樣往外丟取消；呼叫端讓編輯器重交最新內容）。
     * 回呼被叫過就算已送出：收起來的改動作廢，表鎖到重讀換進編輯器為止。命令有回（含沒回、回錯）就等 [settleMs] 再重讀；
     * 送出之後才被中斷（[close]）不重讀，那幾張表標 [TableState.Failed]、維持鎖住（同重讀失敗）。
     * 重讀前、讀到之後、換進編輯器那一刻都確認連線沒變（[connection]）；換了 ECU 就不套。換進編輯器成功才更新快取、解鎖。
     * [ids] 每一張都要在 ECU 上讀得到，否則不送。
     */
    suspend fun commandThenRead(
        ids: List<Int>, settleMs: Long, attempts: Int = 3, retryDelayMs: Long = 300,
        deliver: suspend (delivered: () -> Unit) -> String?,
    ): CommandRead {
        require(attempts >= 1 && retryDelayMs >= 0 && settleMs >= 0)
        if (_closed.value) return CommandRead.notSent("live tuning closed")
        val missing = ids.firstOrNull { tune.definition(it) == null || it !in _ecu.value }
        if (missing != null) return CommandRead.notSent("table $missing not read from the ECU")
        // 先鎖住：從這一刻起畫面不能再改（[writable]）。之前交進通道的修改比命令早，輪到命令之前照常處理（命令開始時收起來）
        val hold = Hold(ids.toSet())
        _commands.update { it + hold }; publishHeld()
        var sent = false
        val done = ArrayList<Int>()
        // 鎖由通道上的那件事解開（做完、或被 [close] 中斷時）：呼叫的頁面離開（取消等待）時命令還排著或正在做，表要一直鎖著
        fun release() { _commands.update { l -> l.filter { it !== hold } }; publishHeld() }
        try {
            return submit { try { runCommand(ids, hold, settleMs, attempts, retryDelayMs, deliver, onSent = { sent = true }, done = done) } finally { release() } }
        } catch (e: CancellationException) {
            // 關閉了、或整個物件的工作被取消（父 scope 取消、沒叫 [close]）：那件事可能根本沒跑到，鎖在這裡解開
            val stopping = _closed.value || work.isCancelled
            if (stopping) release()
            currentCoroutineContext().ensureActive()
            // 工作被 [close] 中斷，呼叫的人還在：等通道上那件事真的停了（它的收尾會記下「已送出」、標沒確定），再照實回報。
            // 關閉時這裡的等待會比那邊的收尾先醒，不等的話可能把已送出的命令報成沒送。沒關閉就不等（不會一直等到 Live 關閉）
            if (stopping) work.join()
            return CommandRead(sent, null, done.toList(), ids.filter { it !in done }.associateWith { "live tuning stopped before the re-read" })
        }
    }

    private suspend fun runCommand(
        ids: List<Int>, hold: Hold, settleMs: Long, attempts: Int, retryDelayMs: Long,
        deliver: suspend (delivered: () -> Unit) -> String?, onSent: () -> Unit, done: MutableList<Int>,
    ): CommandRead {
        // 換世代：呼叫之前複製、卻排在命令後面才到的內容（別的執行緒）到時就丟掉，不能在清除之後送出去
        bumpEpochs(ids)
        // 還沒送的改動先收起來，命令真的送出才丟掉；沒送就放回去（收起來時在保護中的維持保護）
        val parked = HashMap<Int, List<LongArray>>()
        val guardedAtPark = HashSet<Int>()
        for (id in ids) { cancelTimer(id); desired[id]?.let { parked[id] = it; setDesired(id, null); if (id in _guarded.value) guardedAtPark += id } }
        val before = ids.associateWith { _states.value[it] }
        for (id in ids) if (_states.value[id] !is TableState.Refused) setState(id, TableState.Writing)
        var delivered = false
        val waiting = LinkedHashSet<Int>()
        val delivery = Delivery()
        var settleDone = false
        try {
            // 交易邊界：命令還沒送。不准寫、連線換了就不送（finally 恢復狀態）
            admit()?.let { why -> return CommandRead.notSent(why) }
            if (!connected()) return CommandRead.notSent("ECU connection changed")
            val uncertainBefore = ids.filter { it in uncertain }.toSet()
            uncertain += ids
            /** 命令確定沒交給傳輸：ECU 沒動。不重讀，改動放回去（下面的 finally）。 */
            fun notSentNow() { uncertain.removeAll(ids.filter { it !in uncertainBefore }.toSet()) }
            /** 命令交給傳輸了：收起來的改動作廢（ECU 會自己改這些表），表鎖到重讀換進編輯器為止，重讀前都算沒確定。 */
            fun sentNow() {
                delivered = true; onSent()
                parked.clear()
                _reread.update { it + ids }; publishHeld()
                waiting += ids
            }
            val r = try { deliver { delivery.done = true } } catch (e: CancellationException) {
                if (!currentCoroutineContext().isActive) {
                    // 真的被中斷（[close]，例如整包寫入先停掉即時調校）。交給傳輸之後才中斷的一樣算送出了——
                    // 這幾張表標沒確定（下面的 finally 標 Failed、等滿 settleMs），整包寫入改用之後讀到的 ECU 現值，不把清除前的值寫回去
                    if (!delivery.done) notSentNow() else sentNow()
                    throw e
                }
                // 命令自己的取消（例如 [deliver] 裡的 withTimeout 逾時），這件事沒被中斷：當成一般錯誤
                if (!delivery.done) { notSentNow(); return CommandRead.notSent(e.message ?: "command timed out") }
                e.message ?: "command timed out"
            } catch (e: Exception) {
                if (!delivery.done) { notSentNow(); return CommandRead.notSent(e.message ?: e::class.simpleName ?: "not sent") }
                e.message ?: e::class.simpleName ?: "error"
            }
            // 正常返回但沒叫交付回呼（例如呼叫端送出前自己回了拒絕原因）：一樣算沒送，改動放回、不重讀
            if (!delivery.done) { notSentNow(); return CommandRead.notSent(r ?: "not sent") }
            // 命令送出了
            sentNow()
            delay(settleMs)
            settleDone = true
            val failed = LinkedHashMap<Int, String>()
            for (id in ids) {
                val def = tune.definition(id)!!
                val why = try {
                    if (!connected()) "ECU connection changed"
                    else when (val t = EcuSync.readTableRetrying(link, def, attempts, retryDelayMs, log)) {
                        // 讀的途中換了 ECU：讀到的不是這顆的值，不套。換進編輯器時（畫面的執行緒）再確認一次
                        is TableRead.Ok -> if (!connected()) "ECU connection changed" else commitRead(id, t.rows, hold).exceptionOrNull()?.let { it.message ?: "editor not updated" }
                        is TableRead.Failed -> t.reason
                    }
                } catch (e: CancellationException) {
                    // 真的被中斷（關閉）才往外丟；讀取自己的逾時（工作還活著）當成一般失敗：表鎖著、照樣排背景重讀
                    if (!currentCoroutineContext().isActive) throw e
                    e.message ?: "read timed out"
                } catch (e: Exception) { e.message ?: e::class.simpleName ?: "error" }
                waiting -= id
                if (why == null) done += id else {
                    failed[id] = why
                    log("${def.name}: not re-read after the ECU command: $why")
                    if (_states.value[id] !is TableState.Refused) setState(id, TableState.Failed("not re-read after the ECU command: $why"))
                    // 表從送出那一刻就鎖著（[_reread]）：背景自動重讀，讀到才解開
                    retryLocked(id)
                }
            }
            return CommandRead(true, r, done.toList(), failed)
        } finally {
            if (!delivered) {
                // 命令沒送：狀態照舊，收起來的改動放回去標成還沒送，重新排停手計時（呼叫的頁面已經離開也照樣會送）
                // 狀態直接放回（不經 [setState]：保護維持命令開始時的樣子）
                for (id in ids) if (_states.value[id] == TableState.Writing) _states.update { m -> before[id]?.let { m + (id to it) } ?: (m - id) }
                for ((id, rows) in parked) {
                    setDesired(id, rows)
                    if (_states.value[id] !is TableState.Refused) setState(id, TableState.Pending)
                    if (id in guardedAtPark) _guarded.update { it + id }
                    if (!_closed.value) startTimer(id)
                }
            } else {
                // 中斷（關閉）：還沒重讀的表維持鎖住，標成沒確定
                for (id in waiting) if (_states.value[id] !is TableState.Refused) setState(id, TableState.Failed("not re-read after the ECU command"))
                // 命令交出去了、還沒等滿 settleMs 就被中斷：照樣等滿（[close] 會等這件事收尾）。
                // 韌體下一輪才處理命令，接著做的事（整包寫入的預讀）太早讀會讀到命令前的值
                // 從中斷這一刻起等滿整段 settleMs（不從交付回呼算：iOS 的回呼在 socket 寫入之前，寫入可能被背壓拖住，回呼的時刻不準）
                // 正常的 settle 已經等完（在重讀時才被中斷）就不再等
                if (waiting.isNotEmpty() && !settleDone) withContext(NonCancellable) { if (settleMs > 0) delay(settleMs) }
            }
        }
    }

    private fun refusal(code: Long) = code == 0x06010004L || code == 0x06010002L || code == 0x06010003L

    private suspend fun readRow(def: TableDef, r: Int): LongArray =
        EcuSync.decodeRow(def, link.read(EcuSync.index(def), r, block = EcuSync.rowBytes(def) > 4))

    /**
     * 送 [absId] 待送的內容（只在通道上）。回傳這次送的結果（見 [writeTable]）；畫面上的狀態另外設。
     * [full]＝全寫：每一列照編輯器送、每一格檢查範圍、最後整張讀回。
     * [own]＝呼叫的直寫（[externalWrite]）自己的鎖：它鎖著的表照樣送（直寫之前先送完排著的修改）。
     * [revertBlocked]、[revertMask]：見 [writeTable]。
     */
    private suspend fun flush(
        absId: Int, full: Boolean = false, halt: () -> Boolean = { false }, own: Hold? = null, revertBlocked: Boolean = false, revertMask: Long? = null,
    ): TableState? {
        cancelTimer(absId)
        // 清除命令排著：待送的內容留給命令收起來（沒送的話放回），不在命令前面送、也不丟
        if (!full && commandPending(absId, except = own) && absId in desired) return _states.value[absId]
        // 鎖著（清除命令排著）的：待送留給命令收起來／放回；其他關閉、被拒、讀不到的才丟
        if (!open(absId, own)) { if (!commandPending(absId, except = own)) setDesired(absId, null); return _states.value[absId] }
        val def = tune.definition(absId) ?: return null
        if (absId !in desired) return _states.value[absId]
        if (!connected()) {
            if (_states.value[absId] !is TableState.Refused) setState(absId, TableState.Failed("ECU connection changed"))
            return _states.value[absId]
        }
        // 不確定的表（快取的 ECU 值不算數）不在這個狀態下寫：先整張重讀、換進編輯器（使用者還沒確認的修改疊回去），再照一般寫入送。
        // 全寫例外：使用者要整張照編輯器送（最後整張讀回）
        if (!full && absId in uncertain) {
            val why = resync(absId, inline = true, own = own)
            if (why != null) {
                // 讀不到：內容留著、標成沒確定。下一次送（再改、全部送出）或打開這張表時再讀
                log("${def.name}: not sent, re-read failed ($why)")
                if (_states.value[absId] !is TableState.Refused) setState(absId, TableState.Failed(why))
                return _states.value[absId]
            }
            // 同步途中排進了這張表的清除命令：換進去的待送留給命令收起來（命令沒送會放回、重排計時），不在這裡丟
            if (!open(absId, own)) { if (!commandPending(absId, except = own)) setDesired(absId, null); return _states.value[absId] }
            if (commandPending(absId, except = own)) return _states.value[absId]
            if (absId !in desired) return _states.value[absId]
        }
        val mine = desired.getValue(absId)
        val ecu = _ecu.value.getValue(absId)
        if (mine.size != ecu.size || mine.indices.any { mine[it].size != ecu[it].size }) {
            setState(absId, TableState.Failed("table size differs from the ECU")); return _states.value[absId]
        }
        // 保護中：寫完一律整張讀回，跟編輯器一致才解除
        val guardedBefore = absId in _guarded.value
        val want = intent[absId]?.toMap().orEmpty()
        fun wanted(r: Int, c: Int) = (r to c) in want
        /** 這一格要送的值：全寫照編輯器；其他只有使用者改過的格子用使用者要的值，其餘用剛讀到的 ECU 現值。 */
        fun value(r: Int, c: Int, fresh: LongArray): Long = if (full) mine[r][c] else want[r to c] ?: fresh[c]
        val rows = if (full) mine.indices.toList() else mine.indices.filter { r -> mine[r].indices.any { c -> wanted(r, c) } }
        if (rows.isEmpty()) {
            // 沒有使用者的修改：跟編輯器一樣、也不在保護中，就是已同步
            val diff = mine.indices.sumOf { r -> mine[r].indices.count { c -> mine[r][c] != ecu[r][c] } }
            if (diff == 0 && !guardedBefore) {
                setDesired(absId, null); setState(absId, if (_states.value[absId] == null) null else TableState.Synced); return TableState.Synced
            }
            // 不一樣（ECU 自己改的）、或保護中：不送，整張重讀、換進編輯器（整張跟編輯器一樣才解除保護）；讀不到才照實標
            uncertain += absId
            if (diff > 0) _guarded.update { it + absId }
            if (resync(absId, inline = false, own = own) != null && diff > 0) setState(absId, TableState.Mismatch(diff))
            return _states.value[absId]
        }
        // 範圍：全寫看每一格；其他只看使用者改過的格子（原本就超出、沒改的格子不管）
        val bad = rows.sumOf { r -> mine[r].indices.count { c -> (full || wanted(r, c)) && Convert.isOutOfRange(def, if (full) mine[r][c] else want[r to c] ?: mine[r][c]) } }
        if (bad > 0) {
            setState(absId, TableState.OutOfRange(bad)); return _states.value[absId]
        }
        // 交易邊界：還沒送第一幀。這時候不准寫（背景時間用完、關程式）就整張不送，
        // 內容留著、標成還沒送（不重排計時：解除後下一次編輯或 flushAll 才送）
        val refusedNow = if (halt()) "stopped" else admit()
        if (refusedNow != null) {
            setState(absId, TableState.Pending)
            log("${def.name}: not sent ($refusedNow)")
            return TableState.Pending
        }
        // 互斥（[Interlocks]）：這次寫入會把互斥的功能打開，就先把 ECU 上衝突的功能關掉、讀回確認（[interlock]）；關不掉就不送這張表
        // （內容留著、標成失敗，原因以 [INTERLOCK] 開頭）。修改從哪個入口來都經過這裡：功能頁、表格編輯器、貼上、復原、把檔案寫進 ECU。
        // 巢狀進來的（關衝突時先送那張表排著的修改，它又要關回正在處理的表）不回頭動正在處理的表
        if (interlocks?.governs(absId) == true && absId !in switching) {
            val new = if (full) mine.firstOrNull()?.firstOrNull() else want[0 to 0]
            if (new != null) {
                switching += absId
                val blocked = try { interlock(absId, new) } finally { switching -= absId }
                if (blocked != null) {
                    log("${def.name}: not sent (${blocked.why})")
                    // 功能頁的開關：沒開成的位元當場換回 ECU 上的值，其他還沒送的修改留著（見 [writeTable]）；換不回去才照下面標成失敗
                    // 只換這次按的那個控制項的位元（[revertMask]）；它一個都沒有（沒開成的是同一格別筆修改的位元）就不換，照下面標成失敗
                    val bits = blocked.bits?.let { if (revertMask != null) it and revertMask else it }
                    if (revertBlocked && bits != null && bits != 0L && resync(absId, inline = false, own = own, revert = bits) == null) return TableState.Failed(blocked.why)
                    setState(absId, TableState.Failed(blocked.why))
                    return _states.value[absId]
                }
            }
        }
        setState(absId, TableState.Writing)
        // 送出去之前就算不確定：取消或出錯也留著
        val wasUncertain = absId in uncertain
        uncertain += absId
        val touchedBefore = absId in _touched.value
        val confirmed = ecu.map { it.copyOf() }.toMutableList()
        // 這張表的第一個寫入幀交給傳輸了（交付的前一刻設，可能在 I/O 執行緒上）：從這一刻起這張表算開始了
        val first = Delivery()
        // 這件通道工作自己的鎖以外的鎖（交付前回呼可能在 I/O 執行緒上叫：只讀 StateFlow 與這裡複製的清單；同 [commandPending]）
        val ours = if (own != null) owned.toList() else emptyList()
        fun taken(): Boolean = _commands.value.any { h -> h !== own && ours.none { it === h } && absId in h.ids }
        val writtenRows = HashSet<Int>()
        // 正在讀（不是寫）：這時候出錯是讀取失敗，不算 ECU 拒絕寫入
        var reading = false
        try {
            // 整張表一筆交易：連線層在第一列的第一幀送出那一刻判斷准入（排在連線鎖後面等的也算），通過之後整張送完
            txn {
                for (r in rows) {
                    // 寫這一列之前才讀（前面的列寫進去可能讓韌體改了這一列）；全寫照編輯器送、不用先讀
                    reading = true
                    val base = if (full) ecu[r] else readRow(def, r).also { confirmed[r] = it }
                    reading = false
                    val target = LongArray(mine[r].size) { c -> value(r, c, base) }
                    if (!full && target.contentEquals(base)) continue
                    // 第一幀之前再看一次鎖：進來之後（同步、關衝突、送前這一次讀取都在等 ECU）別的操作可能已經從畫面那邊鎖了這張表——
                    // 寫回備份、清除命令從呼叫那一刻就鎖。使用者已經確認那個操作，這筆修改不能搶在它前面寫進 ECU。
                    // 看兩次：這裡，和**第一幀交給傳輸的前一刻**（[SdoPort.write] 的 beforeFirstFrame）——交給連線之後還要等它的鎖
                    // （操作鎖、RPC 鎖、送幀鎖）、切到 I/O 執行緒，這段期間被鎖的也擋得住。「這張表開始了」也在那一刻才記：
                    // 已經交出第一幀的照舊整張做完（不留寫一半的表）
                    if (!first.done && taken()) throw HeldBeforeFirstFrame()
                    link.write(EcuSync.index(def), r, EcuSync.encodeRow(def, target)) {
                        if (!first.done) {
                            if (taken()) throw HeldBeforeFirstFrame()
                            _touched.update { it + absId }
                            first.done = true
                        }
                    }
                    writtenRows += r
                    reading = true
                    confirmed[r] = readRow(def, r)
                    reading = false
                    _written.update { (a, b) -> (a + 1) to (b + target.indices.count { target[it] != base[it] }) }
                }
                reading = true
                // 全寫、保護中：最後整張再讀一次（寫後面的列時韌體可能改了前面已經讀回的列；保護要整張確認才解除）
                if (full || guardedBefore) { for (r in mine.indices) confirmed[r] = readRow(def, r) }
                // 一般寫入：寫了就把這次處理的列（含先讀之後跳過的）再讀一次——寫某一列可能讓韌體改了另一列
                else if (first.done && rows.size > 1) { for (r in rows) confirmed[r] = readRow(def, r) }
                reading = false
            }
        } catch (e: WriteNotAdmittedException) {
            // 第一幀就不准：一幀都沒送。內容留著、標成還沒送（跟上面的檢查一樣，不重排計時）
            if (!wasUncertain) uncertain.remove(absId)
            if (!touchedBefore) _touched.update { it - absId }
            setState(absId, TableState.Pending)
            log("${def.name}: not sent (${e.message})")
            return TableState.Pending
        } catch (e: HeldBeforeFirstFrame) {
            // 第一幀之前被別的操作鎖了：一幀都沒送。內容留著、標成還沒送——清除命令輪到時收起來（沒送就放回），寫回備份輪到時作廢
            if (!wasUncertain) uncertain.remove(absId)
            setState(absId, TableState.Pending)
            log("${def.name}: not sent (${e.message})")
            return TableState.Pending
        } catch (e: Exception) {
            setEcu(absId, confirmed)
            if (!first.done) {
                // 還沒寫任何一幀：ECU 沒動
                if (!wasUncertain) uncertain.remove(absId)
                if (!touchedBefore) _touched.update { it - absId }
            }
            // 出錯（讀取、寫入、被中斷都一樣）：使用者的修改還沒確認，內容留著，下一次照樣送。
            // 寫過的表維持不確定：重送之前先整張重讀、換進編輯器
            if (e is CancellationException) {
                setState(absId, TableState.Failed("cancelled"))
                throw e
            }
            val why = if (e is SdoAbortException) e.abort.toString() else e.message ?: e::class.simpleName ?: "error"
            log("${def.name}: ${if (reading) "read failed" else "write failed"} ($why)")
            // 只有寫入被 ECU 拒絕才停用這張表；讀取被拒照一般失敗處理
            setState(absId, if (e is SdoAbortException && !reading && refusal(e.abort.code)) TableState.Refused(why) else TableState.Failed(why))
            if (_states.value[absId] is TableState.Refused) setDesired(absId, null)
            return _states.value[absId]
        }
        setEcu(absId, confirmed)
        writes[absId] = (writes[absId] ?: 0L) + 1
        // 這次真的送出去的格子（那一列寫了）ECU 都回了答案（收了、或沒收）：處理完了。
        // 沒送出去的（先讀時已經是那個值、跳過了）只有最後讀回還是那個值才算；不是的留著再送
        intent[absId]?.let { m ->
            m.entries.removeAll { (k, v) -> full || k.first in writtenRows || confirmed[k.first][k.second] == v }
            if (m.isEmpty()) intent.remove(absId)
        }
        // 比對的是編輯器的內容，整張都比：這次沒讀的列用快取（剛同步過，或一直是確認過的值）
        val mismatched = mine.indices.sumOf { r -> confirmed[r].indices.count { confirmed[r][it] != mine[r][it] } }
        log("${def.name}: wrote ${writtenRows.size} row(s)" + if (mismatched > 0) ", $mismatched cell(s) differ from the editor" else "")
        if (mismatched == 0) {
            setDesired(absId, null)
            uncertain.remove(absId)
            // 保護中的表這次整張讀回了（見上），一致才走到這裡。
            // 但通道裡還排著這張表較新的修改（送的途中又改了，例如復原回 ECU 先前沒收的值）：那份還沒確認，保護照舊
            setState(absId, TableState.Synced)
            if (guardedBefore && queued.value.any { it.absId == absId }) _guarded.update { it + absId }
            if (first.done) {
                val seq = writes[absId]
                val again = if (full) mine.indices.toList() else rows
                ws.launch { delay(verifyMs); post { verify(def, again, seq) } }
            }
            return TableState.Synced
        }
        // ECU 沒照收（或寫的時候韌體改了別格）：當場整張重讀、換進編輯器（沒收的格子顯示 ECU 上的值；還沒送出的修改留著、照一般寫入再送）。
        // 讀不到才照實標讀回不同（表維持不確定，下一次送之前再讀）。
        // 編輯器換成 ECU 上的值不代表 ECU 收了使用者的值：保護到之後整張讀回一致（整包寫入改用 ECU 現值）
        _guarded.update { it + absId }
        // 送出去的都有了答案：沒有剩下的修改就不留待送（編輯器跟 ECU 的差別由同步處理）
        if (intent[absId].isNullOrEmpty()) setDesired(absId, null)
        val updated = resync(absId, inline = false, own = own) == null
        if (!updated) setState(absId, TableState.Mismatch(mismatched))
        return TableState.Mismatch(mismatched, editorUpdated = updated)
    }

    /**
     * 背景同步：整張重讀 [absId]，換進編輯器，之後這張表照一般寫入送。只在通道上呼叫。
     * 換進編輯器在畫面的執行緒一次做完（跟使用者的編輯不會交錯，處理迴圈停著等它）：
     * 使用者的修改——還沒確認的（[intent]）、已經交進通道還沒處理的（[queued]，每一筆都比，改了又改回原值的也算）、
     * 編輯器裡還沒交來的（跟 [seen] 不同）——用編輯器的值，而且**全部記成使用者的修改**（就算剛好跟讀到的值一樣：
     * 送之前逐列再讀一次，ECU 上已經是那個值才不寫）；其他格子換成 ECU 上的值。命令後鎖著的表整張換成 ECU 上的值、解鎖。
     * 換進去之後才換世代、改這裡的狀態：通道裡排著的舊複本到時就丟掉（內容已經在換進去的結果裡）。
     * 整張讀到的跟編輯器完全一樣、也沒有待送的修改，就解除保護。
     * [inline]：呼叫的人（[flush]）接著就送，不重排計時。回 null＝做完；否則是讀不到、換不進去的原因（表維持不確定，什麼都沒改）。
     * [revert]：互斥沒過（[writeTable] 的 revertBlocked）——第一格這幾個位元是使用者想打開、沒開成的，**不算使用者的修改**，換成 ECU 上的值；
     * 同一格其他位元、其他格子照上面的規則（使用者的修改留著、照一般寫入再送）。
     */
    private suspend fun resync(absId: Int, inline: Boolean, own: Hold? = null, revert: Long? = null): String? {
        val def = tune.definition(absId) ?: return "not in definitions"
        // 清除命令排著或正在做：不搶在命令前面換編輯器、解鎖（命令自己會重讀）
        if (commandPending(absId, except = own)) return "ECU command pending"
        if (_states.value[absId] is TableState.Refused) return "refused by the ECU"
        if (!connected()) return "ECU connection changed"
        val fresh = try {
            when (val r = EcuSync.readTable(link, def)) {
                is TableRead.Ok -> r.rows
                is TableRead.Failed -> return r.reason
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { return e.message ?: e::class.simpleName ?: "error" }
        // 讀的途中換了 ECU：讀到的不是這顆的值，不套
        if (!connected()) return "ECU connection changed"
        if (absId in _ecu.value) setEcu(absId, fresh)
        var failed: String? = "editor not updated"
        var committed = false
        var schedule = false
        try {
            editor.onUi {
                if (_closed.value) { failed = "live tuning closed"; return@onUi }
                // 換進去之前最後確認連線：派到畫面的執行緒的期間換了 ECU，就不套
                if (!connected()) { failed = "ECU connection changed"; return@onUi }
                if (commandPending(absId, except = own)) { failed = "ECU command pending"; return@onUi }
                val now = tune.rows(absId) ?: return@onUi
                if (now.size != fresh.size || now.indices.any { now[it].size != fresh[it].size }) { failed = "table size differs from the ECU"; return@onUi }
                val replace = absId in _reread.value
                // 使用者的修改：還沒確認的、排著還沒處理的（一筆一筆比）、編輯器裡還沒交來的
                val users = HashSet<Pair<Int, Int>>()
                if (!replace) {
                    intent[absId]?.keys?.let { users += it }
                    var prev: List<LongArray>? = seen[absId]
                    val e = epoch(absId)
                    for (q in queued.value) if (q.absId == absId && q.epoch == e) {
                        for (r in q.rows.indices) for (c in q.rows[r].indices) {
                            val p = prev?.getOrNull(r)?.getOrNull(c)
                            if (p == null || p != q.rows[r][c]) users += r to c
                            if (q.overEcu && fresh.getOrNull(r)?.getOrNull(c) != q.rows[r][c]) users += r to c
                        }
                        prev = q.rows
                    }
                    for (r in now.indices) for (c in now[r].indices) {
                        val p = prev?.getOrNull(r)?.getOrNull(c)
                        if (p == null || p != now[r][c]) users += r to c
                    }
                }
                var changed = 0
                val merged = fresh.indices.map { r ->
                    LongArray(fresh[r].size) { c ->
                        var v = if ((r to c) in users) now[r][c] else fresh[r][c]
                        // 互斥沒過：沒開成的那幾個位元換回 ECU 上的值（同一格其他位元照上面）
                        if (revert != null && r == 0 && c == 0) v = (v and revert.inv()) or (fresh[r][c] and revert)
                        if (v != now[r][c]) changed++
                        v
                    }
                }
                // 換回之後這一格就是 ECU 上的值：沒有要送的了
                if (revert != null && merged.firstOrNull()?.firstOrNull() == fresh.firstOrNull()?.firstOrNull()) users -= 0 to 0
                // 合併花了時間：真的換進去前再確認一次連線
                if (!connected()) { failed = "ECU connection changed"; return@onUi }
                if (changed > 0 && !editor.load(absId, merged.map { it.copyOf() })) return@onUi
                // 換進去了：這裡的狀態一起換
                val guardedBefore = absId in _guarded.value
                bumpEpochs(listOf(absId))
                seen[absId] = merged.map { it.copyOf() }
                cancelTimer(absId)
                uncertain.remove(absId)
                val m = HashMap<Pair<Int, Int>, Long>()
                for (k in users) m[k] = merged[k.first][k.second]
                if (m.isEmpty()) intent.remove(absId) else intent[absId] = m
                if (m.isEmpty()) {
                    setDesired(absId, null)
                    setState(absId, if (_states.value[absId] == null) null else TableState.Synced)
                } else {
                    setDesired(absId, merged.map { it.copyOf() })
                    setState(absId, TableState.Pending)
                    schedule = !inline
                }
                // 保護：整張讀到的跟編輯器完全一樣、沒有待送的修改才解除；否則照舊（命令後鎖著的表整張換成 ECU 值，算確認）
                if (guardedBefore && !replace && (changed > 0 || m.isNotEmpty())) _guarded.update { it + absId }
                // 鎖著等重讀的表（ECU 被別的路改過）整張換成 ECU 值：解鎖、之前的復原紀錄作廢（[unlockReread]，同 [adopt]）。
                // 放最後：世代、編輯基準、待送都換好了才讓畫面改
                if (replace) unlockReread(absId)
                committed = true
                failed = null
                if (changed > 0 && !replace) editor.reverted(absId, changed)
            }
        } catch (e: CancellationException) {
            if (!committed) throw e
        }
        if (schedule) startTimer(absId)
        return failed
    }

    /**
     * 定時更新（ECU 開著學習、自己改表時，功能頁每幾秒更新畫面）：背景同步 [absId]（[resync]）——使用者的修改
     * （還沒確認的、排著還沒處理的、編輯器裡還沒交來的）保留並照一般寫入送，其他格子換成 ECU 上的值。
     * 跟全讀（[readTable]）不同：不會蓋掉、取消還沒送的修改。回 null＝做完；否則是讀不到、換不進去的原因（什麼都沒改）。
     */
    suspend fun refresh(absId: Int): String? {
        if (_closed.value) return "live tuning closed"
        if (absId !in _ecu.value || absId !in initial) return "table $absId not read from the ECU"
        return try { submit {
            // 被拒的表不再寫（使用者的修改本來就送不出去）：照樣讀，整張換成 ECU 上的值（唯讀更新，可以復原），狀態維持被拒
            if (_states.value[absId] is TableState.Refused) {
                if (commandPending(absId)) "ECU command pending"
                else readTableNow(absId, keepQueued = true, yieldToCommand = true).exceptionOrNull()?.let { it.message ?: it::class.simpleName ?: "error" }
            } else resync(absId, inline = false)
        } } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive(); "live tuning closed"
        }
    }

    /**
     * 畫面要顯示 [absId]（打開這張表、或這張表的狀態變了）：快取的 ECU 值不算數（[uncertain]），或命令後鎖著等重讀，就在背景同步（[resync]），
     * 使用者動手的時候編輯器已經是 ECU 上的值。不改狀態、不顯示讀取中；讀不到就照舊（下一次送之前再讀）。
     */
    fun prepare(absId: Int) {
        if (_closed.value || absId !in _ecu.value) return
        post {
            if (_closed.value || (absId !in uncertain && absId !in _reread.value)) return@post
            resync(absId, inline = false)?.let { log("${tune.definition(absId)?.name}: background re-read failed ($it)") }
        }
    }

    /**
     * 寫完一陣子再讀一次那幾列：韌體把值改掉了，ECU 的值以讀回為準，表當成不確定、當場背景同步（[resync]）；
     * 同步不了才標 Mismatch（下一筆即時寫入之前再同步）。之後又寫過（[seq] 不同）、或狀態不是已同步就不做。
     */
    private suspend fun verify(def: TableDef, rows: List<Int>, seq: Long?) {
        val absId = def.absId
        if (_closed.value || _states.value[absId] != TableState.Synced || writes[absId] != seq || absId in desired) return
        if (!connected()) return
        val ecu = _ecu.value[absId]?.map { it.copyOf() }?.toMutableList() ?: return
        var changed = 0
        try {
            for (r in rows) {
                val back = readRow(def, r)
                changed += back.indices.count { back[it] != ecu[r][it] }
                ecu[r] = back
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log("${def.name}: verify read failed: ${e.message}")
            return
        }
        if (changed > 0) {
            setEcu(absId, ecu)
            // ECU 事後改了值：這張表的快取不能當作已確認
            uncertain += absId
            _guarded.update { it + absId }
            log("${def.name}: $changed cell(s) changed by the ECU after writing")
            // 當場整張重讀、換進編輯器（使用者在這之後的修改留著）；讀不到才照實標讀回不同
            if (resync(absId, inline = false) != null) setState(absId, TableState.Mismatch(changed))
        }
    }


    /**
     * 寫回備份：[original]（開始時讀回的 ECU 值）每一張都處理，不信快取：這次連線寫過或不確定的表直接重寫
     * （被 ECU 拒絕過的例外：先讀，ECU 上已經是備份的值就不送）；其他表先重讀 ECU，跟備份不同才重寫，讀不到就算沒做成、不寫。重寫是每一列照備份原值寫（不經過編輯器、不看範圍），再一列一列讀回比對；
     * 只有讀回跟備份一致才算還原成功。**有一步沒做成就停**：記在報告裡，之後這次還原不再送任何寫入（還沒輪到的表不寫、也記成失敗）。
     * 例外：整筆還原是一筆寫入交易，第一個寫入幀就不准（[WriteNotAdmittedException]）時立刻整筆停下、一幀都沒寫，往外丟給呼叫端。
     * ECU 開著學習（[learning]，見 [Learning.tables]）時會自己改油表，還原途中已確認的列也可能被改掉，所以：
     * 1. 定義檔裡有的學習開關全部確認關掉（開著就寫 0 並讀回）——包括備份時讀不到、不在 [original] 裡的；
     * 2. 還原其他表：[recheck]（儀表鈕等別的路會改的開關表）先，其餘照順序；
     * 3. 學習還關著時，再把還原過、本來就一樣的表整份重讀一次跟備份比（後面的表動到前面的也抓得到），學習開關也再確認沒被打開；
     * 4. 最後才把學習開關寫回備份的值（原本開著的才會再開）。備份裡沒有的開關無從寫回，維持關著並記成失敗——這也算沒做成，
     *    其他開關一樣不寫回（都留在關著）。
     * 1 關不掉：其他表一張都不寫。1 或 3 確認不了學習關著：其他表就算讀回一致也不算還原成功，全部記成失敗；
     * 前面任何一步停下來之後，學習開關都不寫回備份的值（已經關掉的留在關著）。
     */
    suspend fun restore(
        original: Map<Int, List<LongArray>>, recheck: Set<Int> = emptySet(), learning: List<Int> = emptyList(),
        commit: Boolean = false,
    ): RestoreReport {
        val closedReport = { RestoreReport(emptyList(), original.keys.associateWith { "live tuning closed" }, emptyList()) }
        if (_closed.value) return closedReport()
        if (!commit) return try { submit { restoreNow(original, recheck, learning) } }
            catch (e: CancellationException) { currentCoroutineContext().ensureActive(); closedReport() }
        // 還原的結果要換進編輯器（ReX 的「還原本次備份」）。使用者確認了「整份回到備份」，所以：
        // - **從呼叫這一刻**鎖住還原範圍（同清除命令），做完才解開：之後畫面不能再改這些表，排在它前面的寫入也不會再送這些表。
        // - 鎖之前交來、還沒寫進 ECU 的修改——還排在通道裡的、等停手的、送失敗或超出範圍留著的——**一律作廢、不送**：
        //   通道裡的換世代丟掉，待送的由 [restoreNow] 收掉，編輯器由 [commitRestore] 換成備份（可以復原找回）。
        //   不分「剛交來」還是「留著很久」：待送可能一直留著（超出範圍、送失敗），要它先清掉才肯還原的話，救援用的還原反而做不了。
        val scope = restoreScope(original.keys, learning)
        val hold = Hold(scope)
        _commands.update { it + hold }; publishHeld()
        // 鎖由通道上的那件事解開（做完、或被 [close] 中斷時）：呼叫的頁面離開（取消等待）時還原還排著或正在做，表要一直鎖著
        fun release() { _commands.update { l -> l.filter { it !== hold } }; publishHeld() }
        return try {
            submit { try { bumpEpochs(scope); commitRestore(original, restoreNow(original, recheck, learning), hold) } finally { release() } }
        } catch (e: CancellationException) {
            // 關閉了、或整個物件的工作被取消：那件事可能根本沒跑到，鎖在這裡解開
            if (_closed.value || work.isCancelled) release()
            currentCoroutineContext().ensureActive(); closedReport()
        }
    }

    /**
     * 還原會寫的表＝還原鎖的範圍：要還原的表，加上定義檔裡有的學習開關——**開始時讀不到、不在快取裡的也算**
     * （[restoreNow] 照樣把它確認關掉；儀表直寫 [externalWrite] 看到這把鎖就不搶在前面把它打開）。
     * 鎖的範圍跟寫的範圍是同一批；換進編輯器、重讀只做開始時讀到的（[commitRestore]）。
     */
    private fun restoreScope(targets: Collection<Int>, learning: List<Int>): Set<Int> =
        (targets + learning.filter { tune.definition(it) != null }).toSet()

    /**
     * [restore] 的 `commit`（ReX：編輯器就是 ECU 的畫面）：還原的結果換進編輯器（可以復原；鎖著等重讀的表例外，見 [adopt]）。
     * 呼叫的人鎖著還原範圍到做完（[own]；[restore] 從呼叫那一刻、[confirmedRestore] 從計畫確定那一刻）：還原途中畫面不給改。
     * - 確認了的表換成 [original]。
     * - 沒確認的表先整張重讀：讀到就換成讀到的值（寫到一半的表，快取不是 ECU 現值，不拿它換）；
     *   讀不到就編輯器不動、標 [TableState.Failed]、記成不確定（之後寫之前先同步；ReX 存檔會擋）。
     * 跟還原在通道上的同一件事裡、在畫面的執行緒做完：呼叫的頁面離開也照做，而且一定在之後排著的修改、寫入之前。
     * 換進去的表換世代：還原途中畫面交來、還排著的舊複本作廢（還原蓋過它們，跟全讀一樣，可以復原找回）。
     * 每張表換之前都確認連線；換不進去的表（連線換了、尺寸不合、[LiveEditor.load] 不收）在回傳的報告裡改成失敗。
     */
    private suspend fun commitRestore(original: Map<Int, List<LongArray>>, report: RestoreReport, own: Hold): RestoreReport {
        val failed = LinkedHashMap(report.failed)
        val fresh = HashMap<Int, List<LongArray>>()
        for (id in report.failed.keys) {
            // 開始時沒讀到的表：不重讀、不換進編輯器、不改狀態，只留在報告的失敗裡
            if (id !in initial) continue
            val def = tune.definition(id) ?: continue
            val why = if (!connected()) "ECU connection changed" else try {
                when (val r = EcuSync.readTable(link, def)) {
                    is TableRead.Ok -> { if (!connected()) "ECU connection changed" else { if (id in _ecu.value) setEcu(id, r.rows); fresh[id] = r.rows; null } }
                    is TableRead.Failed -> r.reason
                }
            } catch (e: CancellationException) { throw e } catch (e: Exception) { e.message ?: e::class.simpleName ?: "error" }
            if (why != null) {
                // 不知道 ECU 上現在是什麼（可能寫了一半）：鎖到整張重讀換進編輯器為止（同清除命令後沒重讀成功）——
                // 不能即時寫、不能全寫（全寫會把還原前的值送回去）；被拒的表也一樣，快取不再算數。背景自動重讀、[readTable]、打開表的背景同步會解開
                lockUntilRead(id)
                if (_states.value[id] !is TableState.Refused) setState(id, TableState.Failed("not re-read after the restore: $why"))
                failed[id] = "${failed[id]}; not re-read: $why"
            }
        }
        val ids = (report.restored + report.unchanged + fresh.keys).distinct().filter { it in initial }
        val unapplied = LinkedHashMap<Int, String>()
        editor.onUi {
            for (id in ids) {
                val rows = (if (id in report.failed) fresh[id] else original[id]) ?: continue
                // 換進去的是整張確認過的 ECU 值（還原讀回一致，或剛整張重讀）：編輯器＝ECU，狀態結清（還原前排著的 Pending 不再留著）。
                // 每張換之前都確認連線；之前鎖著等重讀的表（編輯器是舊值）這次換進了確認過的整張就解開，而且不留復原紀錄——
                // 都由 [adopt] 做（跟全讀、重讀同一個出口）
                adopt(id, rows, own, external = false, badge = true)?.let { unapplied[id] = it }
            }
        }
        // 換不進編輯器的：ECU 上已經是那個值，編輯器卻不是——不算還原完成，表記成不確定
        for ((id, why) in unapplied) {
            lockUntilRead(id)
            if (_states.value[id] !is TableState.Refused) setState(id, TableState.Failed("editor not updated after the restore: $why"))
            failed[id] = failed[id]?.let { "$it; editor not updated: $why" } ?: "restored on the ECU but the editor was not updated: $why"
        }
        return RestoreReport(report.restored.filter { it !in failed }, failed, report.unchanged.filter { it !in failed })
    }

    private suspend fun restoreNow(original: Map<Int, List<LongArray>>, recheck: Set<Int>, learning: List<Int>): RestoreReport {
        // 只收掉還原範圍內（要寫的表、學習開關）的待送：範圍外的修改照舊排著，還原做完照常送（例如原廠還原只寫跟原廠不同的表）
        val scope = original.keys + learning
        for (id in timers.keys.toList()) if (id in scope) cancelTimer(id)
        for (id in desired.keys.toList()) if (id in scope) setDesired(id, null)
        // 整個還原是一筆寫入交易：第一個寫入幀送出那一刻判斷准入，之後做到完（不准就一幀都沒送，丟 [WriteNotAdmittedException]）
        return txn {
            val restored = ArrayList<Int>(); val failed = LinkedHashMap<Int, String>(); val unchanged = ArrayList<Int>()
            // 定義檔裡沒有的開關＝這台不適用；有定義就一定要確認關了，不管備份時讀不讀得到
            val learn = learning.distinct().filter { tune.definition(it) != null }
            // **第一個沒做成的步驟之後，這次還原不再送任何寫入**（[stopped]＝停在哪裡）。沒做成的每一種都算：學習關不掉或確認不了、
            // 表讀不到／被拒／寫不進去／讀回不同、確認時發現值又變了或學習又開著、學習開關在備份裡沒有值可以寫回。
            // 失敗一律經 [fail] 記下，記下的同時就停——所以報告的失敗裡一有東西，之後就不會再有寫入。
            // ECU 這時不是預期的狀態（不收寫入、連線不穩、學習還在改油表），再寫下去只會讓更多表停在寫到一半、確認不了的樣子。
            // 還沒輪到的表不寫、記在失敗裡；學習開關也不寫回備份的值（已經關掉的就留在關著）。之後只讀、不寫。
            var stopped: String? = null
            fun fail(absId: Int, why: String, what: String = "table") {
                failed[absId] = failed[absId]?.let { "$it; $why" } ?: why
                if (stopped == null) stopped = "$what $absId ($why)"
            }
            fun notWritten() = "not written: the restore stopped at $stopped"
            // 1. 關學習：有一個關不掉（或確認不了）就停，油表一張都不寫——學習開著時寫回去的值 ECU 馬上又會改
            var learningOff = true
            for (absId in learn) {
                if (stopped != null) { learningOff = false; fail(absId, notWritten()); continue }
                val reason = switchOff(absId)
                if (reason != null) { learningOff = false; fail(absId, "could not turn learning off: $reason", "learning switch") }
            }
            // 2. 其他表
            val order = original.keys.filter { it !in learn }.sortedWith(compareBy<Int>({ it !in recheck }, { it }))
            for (absId in order) {
                if (stopped != null) { fail(absId, notWritten()); continue }
                when (val r = restoreTable(absId, original.getValue(absId))) {
                    Done.Restored -> restored += absId
                    Done.Same -> unchanged += absId
                    is Done.Failed -> fail(absId, r.why)
                }
            }
            // 3. 學習還關著：整份再比一次，學習開關也再確認（都只讀）
            if (learningOff) {
                for (absId in restored + unchanged) {
                    val why = recheckTable(absId, original.getValue(absId)) ?: continue
                    fail(absId, why)
                }
                restored.removeAll(failed.keys); unchanged.removeAll(failed.keys)
                for (absId in learn) {
                    val reason = switchOff(absId, writeIfOn = false)
                    if (reason != null) { learningOff = false; fail(absId, "learning was on during restore: $reason", "learning switch") }
                }
            }
            if (!learningOff) {
                val why = "learning not confirmed off during restore"
                for (id in restored + unchanged) fail(id, why)
                restored.clear(); unchanged.clear()
            }
            // 4. 學習開關寫回備份。先看每一個在備份裡有沒有值：有一個沒有（備份時讀不到、或呼叫端排掉了）就算沒做成、停下來，
            //    別的開關也不開回來——不管它排在前面還是後面
            val clean = stopped == null
            for (absId in learn) if (original[absId] == null) {
                // 前三步都確認關著的才說得出「留在關著」；前面就停了的，不知道它現在的狀態
                fail(absId, if (clean) "not in the backup, left off" else "not in the backup, not written", "learning switch")
            }
            for (absId in learn) {
                val rows = original[absId] ?: continue
                // 還原停下來了：學習開關不寫回備份的值（不在沒確認的內容上把學習開回來），留在現在的狀態
                if (stopped != null) { fail(absId, "not written back: the restore stopped at $stopped", "learning switch"); continue }
                when (val r = restoreTable(absId, rows)) {
                    Done.Restored -> restored += absId
                    Done.Same -> unchanged += absId
                    is Done.Failed -> fail(absId, r.why, "learning switch")
                }
            }
            log("Restore: ${restored.size} restored, ${failed.size} failed, ${unchanged.size} unchanged" + (if (learningOff) "" else " (learning not confirmed off)") +
                (stopped?.let { "; stopped at $it, nothing was written after that" } ?: ""))
            RestoreReport(restored, failed, unchanged)
        }
    }

    /** 還原後再讀一次整張跟備份比；一樣回 null，不一樣或讀不到回原因。只在 [restore] 裡呼叫。 */
    private suspend fun recheckTable(absId: Int, rows: List<LongArray>): String? {
        val def = tune.definition(absId) ?: return "not in definitions"
        return try {
            when (val r = EcuSync.readTable(link, def)) {
                is TableRead.Ok -> {
                    setEcu(absId, r.rows)
                    if (same(rows, r.rows)) null else {
                        val cells = rows.indices.sumOf { i -> r.rows.getOrNull(i)?.let { got -> rows[i].indices.count { c -> got.getOrNull(c) != rows[i][c] } } ?: rows[i].size }
                        uncertain += absId; setState(absId, TableState.Mismatch(cells))
                        "$cells cell(s) changed after the table was restored"
                    }
                }
                is TableRead.Failed -> "final read failed: ${r.reason}"
            }
        } catch (e: WriteNotAdmittedException) { throw e
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            "final read failed: ${e.message ?: e::class.simpleName}"
        }
    }

    /**
     * 把學習開關 [absId] 關掉（每格 0）並讀回確認。[writeIfOn]＝false 時只讀、不寫：讀到開著就回原因。
     * 回 null＝確認關了。只在 [restore] 裡（在通道上）呼叫。
     */
    private suspend fun switchOff(absId: Int, writeIfOn: Boolean = true): String? {
        val def = tune.definition(absId) ?: return "not in definitions"
        val small = EcuSync.rowBytes(def) <= 4
        val touchedBefore = absId in _touched.value
        val uncertainBefore = absId in uncertain
        return try {
            val now = when (val r = EcuSync.readTable(link, def)) {
                is TableRead.Ok -> r.rows
                is TableRead.Failed -> return r.reason
            }
            setEcu(absId, now)
            if (now.all { row -> row.all { it == 0L } }) return null
            if (!writeIfOn) return "switched on"
            val off = now.map { LongArray(it.size) }
            val back = now.map { it.copyOf() }.toMutableList()
            uncertain += absId
            for (r in off.indices) {
                _touched.update { it + absId }
                link.write(EcuSync.index(def), r, EcuSync.encodeRow(def, off[r]))
            }
            for (r in off.indices) back[r] = EcuSync.decodeRow(def, link.read(EcuSync.index(def), r, block = !small))
            setEcu(absId, back)
            if (back.all { row -> row.all { it == 0L } }) null else "read back on"
        } catch (e: SdoAbortException) {
            setState(absId, if (refusal(e.abort.code)) TableState.Refused(e.abort.toString()) else TableState.Failed(e.abort.toString()))
            e.abort.toString()
        } catch (e: WriteNotAdmittedException) {
            // 第一個寫入幀就不准：整筆還原停下（[restore] 的交易丟出「沒送」），不當成這張表的失敗繼續往下
            if (!touchedBefore) _touched.update { it - absId }
            if (!uncertainBefore) uncertain.remove(absId)
            throw e
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            e.message ?: e::class.simpleName ?: "error"
        }
    }

    /**
     * 還原一張表（見 [restore]）：[Done.Restored]＝重寫並讀回一致；[Done.Same]＝重讀 ECU 本來就是備份的值。
     * 只在 [restore] 裡（在通道上）呼叫。
     */
    private sealed interface Done {
        data object Restored : Done
        data object Same : Done
        class Failed(val why: String) : Done
    }

    private suspend fun restoreTable(absId: Int, rows: List<LongArray>): Done {
        val def = tune.definition(absId) ?: return Done.Failed("not in definitions")
        val small = EcuSync.rowBytes(def) <= 4
        val touchedBefore = absId in _touched.value
        val uncertainBefore = absId in uncertain
        return try {
            // 這次寫過或不確定的表直接重寫；但被拒過的表先讀：ECU 上已經是目標值就不送（送了一定被拒，整份還原會報失敗）
            val sure = (absId in _touched.value || absId in uncertain) && _states.value[absId] !is TableState.Refused
            if (!sure) {
                when (val r = EcuSync.readTable(link, def)) {
                    is TableRead.Ok -> { setEcu(absId, r.rows); if (same(rows, r.rows)) return Done.Same }
                    // 讀不到（ECU 拒絕讀、回的長度不對）：不知道 ECU 上是什麼，不拿備份硬寫——算沒做成，整份還原停下來（[restoreNow]）
                    is TableRead.Failed -> return Done.Failed("could not be read before the restore: ${r.reason}")
                }
            }
            val now = (_ecu.value[absId] ?: rows).map { it.copyOf() }.toMutableList()
            uncertain += absId
            for (r in rows.indices) {
                _touched.update { it + absId }
                link.write(EcuSync.index(def), r, EcuSync.encodeRow(def, rows[r]))
            }
            var diff = 0
            for (r in rows.indices) {
                val back = EcuSync.decodeRow(def, link.read(EcuSync.index(def), r, block = !small))
                now[r] = back
                diff += back.indices.count { back[it] != rows[r][it] }
            }
            setEcu(absId, now)
            if (diff == 0) {
                uncertain.remove(absId)
                // ECU 上已是備份值：之前記的修改不再要送（編輯器由呼叫端換成備份）
                intent.remove(absId)
                // 命令後鎖著的表：ECU 上已是備份值，但編輯器還沒換，維持鎖住、標成要重讀（功能頁的重讀鈕才看得到）
                setState(absId, when {
                    _states.value[absId] is TableState.Refused -> _states.value[absId]
                    absId in _reread.value -> TableState.Failed("restored; re-read the table to edit it again")
                    else -> null
                })
                Done.Restored
            }
            else { setState(absId, TableState.Mismatch(diff)); Done.Failed("$diff cell(s) read back different") }
        } catch (e: SdoAbortException) {
            uncertain += absId
            setState(absId, if (refusal(e.abort.code)) TableState.Refused(e.abort.toString()) else TableState.Failed(e.abort.toString()))
            Done.Failed(e.abort.toString())
        } catch (e: WriteNotAdmittedException) {
            // 第一個寫入幀就不准：整筆還原停下（見 [switchOff]）
            if (!touchedBefore) _touched.update { it - absId }
            if (!uncertainBefore) uncertain.remove(absId)
            throw e
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            uncertain += absId
            val why = e.message ?: e::class.simpleName ?: "error"
            setState(absId, TableState.Failed(why))
            Done.Failed(why)
        }
    }


    /**
     * 獨占：先把還沒送的送完，之後在 [block] 跑完之前不送任何東西（[block] 在通道上跑，別的事都排在後面）。
     * [block] 期間畫面的修改照樣排著，結束後才處理。[block] 裡不能再叫這個物件會排進通道的方法（會等不到）。
     */
    suspend fun <T> exclusive(block: suspend () -> T): T = submit {
        flushAllNow { false }
        for (id in timers.keys.toList()) cancelTimer(id)
        block()
    }

    /**
     * 整包寫進 ECU（[Amc]）時要改用 ECU 現值的表：ECU 拒絕、被 ECU 改掉、超出範圍沒送、沒確定寫進去的。
     * ECU 不收的值不該換一條路寫進 flash。之後又排了新修改（狀態是 [TableState.Pending]）的也算：
     * 前一筆讀回不同／失敗還沒被整張讀回確認，編輯器裡仍可能帶著 ECU 沒收的值（見 [_guarded]）。
     * 鎖著等重讀的表（[stale]：ECU 被別的路改過、還沒重讀到）也算——編輯器是舊值。這幾張的快取同樣可能是舊的：
     * 回傳的值只是最後一次確認的，呼叫端要拿表號去用自己剛讀到的 ECU 現值（XB 整包寫入前整份重讀，就是這樣用）。
     */
    fun ecuOverrides(): Map<Int, List<LongArray>> = (_states.value.filterValues {
        it is TableState.Refused || it is TableState.Mismatch || it is TableState.OutOfRange || it is TableState.Failed
    }.keys + _guarded.value + _reread.value).mapNotNull { id -> _ecu.value[id]?.let { id to it.map { r -> r.copyOf() } } }.toMap()

    /**
     * 整包寫進 ECU 並讀回確認之後：ECU 現值換成 [verified]（整份讀回的結果）。被拒的表維持被拒，其他狀態清掉。
     */
    fun afterFullWrite(verified: Map<Int, List<LongArray>>) {
        // 全部在通道上一次做：先重設編輯基準、不確定，才解鎖、清狀態（不會在基準重設之前就讓畫面改、讓一般寫入送）
        post {
            uncertain.removeAll(verified.keys); for ((id, rows) in verified) resetIntent(id, rows)
            _ecu.update { m -> m.mapValues { (id, rows) -> verified[id]?.map { it.copyOf() } ?: rows } }
            // 解鎖跟作廢復原紀錄一起做（[unlockReread]，在畫面的執行緒）
            editor.onUi { for (id in verified.keys) unlockReread(id) }
            _states.update { m -> m.filterValues { it is TableState.Refused } }
            _guarded.value = _states.value.keys
        }
    }

    /** 停掉計時與複查，之後不再接受任何工作（不送還沒送的；要送先 [flushAll]）。正在做的那件事被中斷。 */
    suspend fun close() {
        _closed.value = true
        inbox.close()
        work.cancel()
        work.join()
        _fullWriting.value = emptyMap()
        // 排著、沒輪到就關掉的清除命令：鎖在這裡拿掉（送了還沒重讀的 [_reread] 照舊）
        _commands.value = emptyList(); publishHeld()
    }

    /** [flush] 送第一幀之前發現別的操作已經鎖了這張表：一幀都沒送。 */
    private class HeldBeforeFirstFrame : IllegalStateException("another ECU operation is waiting for this table")

    companion object {
        /** 互斥沒過（衝突的功能沒能先關掉）而沒送的表，[TableState.Failed] 的原因以這個開頭。 */
        const val INTERLOCK = "interlock: "
        /** [externalWrite]：別的操作（寫回備份、清除命令）先鎖了這幾張表，直寫沒送。 */
        const val HELD_FIRST = "another ECU operation is waiting for these tables; direct write not sent"
        /** SDO abort「物件不存在」。 */
        private const val NO_OBJECT = 0x06020000L
    }

    /** 這張表在 ECU 上被拒絕時，提示用的文字。 */
    fun refusal(def: TableDef): String? = (_states.value[def.absId] as? TableState.Refused)?.reason
}
