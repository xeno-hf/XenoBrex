package xb.calui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import kotlinx.coroutines.launch
import xb.link.LiveTuning
import xb.tune.CalItems
import xb.tune.CalTableNames
import xb.tune.Tune

/**
 * 功能專頁入口：照 XTune 的頁種類（[CalItems.Page]）開對應的頁。每頁的依據寫在該頁的註解與
 *。
 */
@Composable
fun CalPage(host0: CalHost, item: CalItems.Item, colors: CalColors, onBack: () -> Unit) {
    // 每一頁拿到的都是 [PageHost]：這個平台上表號對得上、卻不是這一頁以為的那張表的，對這一頁來說就是沒有
    val host: CalHost = remember(host0, item.page) { PageHost(host0, item.page) }
    CompositionLocalProvider(LocalCalColors provides colors) {
        host.revision // 調校檔一變就重畫
        val title = CalItems.name(item.key, host.lang)
        when (item.page) {
            CalItems.Page.D1, CalItems.Page.D1x4, CalItems.Page.D1x5 -> SingleValuesPage(host, item, title, onBack)
            CalItems.Page.D3, CalItems.Page.SxsD3 -> GridPage(host, item, title, onBack)
            CalItems.Page.D3InjAngle -> InjAnglePage(host, item, title, onBack)
            CalItems.Page.Backfire -> BackfirePage(host, title, onBack)
            CalItems.Page.AutoWarmup -> AutoWarmupPage(host, title, onBack)
            CalItems.Page.NbClosedLoop -> NbClosedLoopPage(host, title, onBack)
            CalItems.Page.QsSetting -> QsSettingPage(host, title, onBack)
            CalItems.Page.QsWizard -> QsWizardPage(host, title, onBack)
            CalItems.Page.RButton -> RButtonPage(host, title, onBack)
            CalItems.Page.ResButton -> MatrixPage(host, title, onBack)
            CalItems.Page.AutoTune -> AutoTunePage(host, title, onBack)
            CalItems.Page.AutoTunePro -> AutoTuneProPage(host, item, title, onBack)
            CalItems.Page.EBoost -> EBoostPage(host, title, onBack)
            CalItems.Page.EBoostX2 -> EBoostX2Page(host, title, onBack)
            CalItems.Page.Exup -> ExupPage(host, title, onBack)
            CalItems.Page.WindShield -> WindShieldPage(host, title, onBack)
            CalItems.Page.RgbLed -> RgbLedPage(host, title, onBack)
            CalItems.Page.Service -> ServicePage(host, title, onBack)
            CalItems.Page.IdleAdj -> IdleAdjPage(host, title, onBack)
            CalItems.Page.TpsLearn -> TpsLearnPage(host, title, onBack)
            CalItems.Page.ClearLearn -> ClearLearnPage(host, title, onBack)
            CalItems.Page.InjectorCal -> InjectorCalPage(host, title, onBack)
            CalItems.Page.ECvtAt -> ECvtAtPage(host, title, onBack)
            CalItems.Page.ECvtMt -> ECvtMtPage(host, title, onBack)
            CalItems.Page.SxsBoost -> SxsBoostPage(host, title, onBack)
        }
    }
}

/**
 * 頁本身要的表在不在（頁內自己組表、或同號在別的平台是別的表的那幾頁）：回 null＝這一頁沒有這種規則，看它列的表（[CalItems.Item.tables]）。
 * [CalHost.usable]（ReX 的選單、頁面）與 XB 的功能選單（`AppState.calUsable`）共用這一份——選單跟頁面看的是同一條規則，不各寫各的。
 * [has]：有這張表；[name]：這張表在定義檔裡的表名（沒有回 null）。
 */
fun pageTables(page: CalItems.Page, node: Int, online: Boolean, has: (Int) -> Boolean, name: (Int) -> String?): Boolean? {
    fun named(id: Int, n: String) = name(id) == n && has(id)
    return when (page) {
        // X2 世代每個分頁一張獨立的開關表，號碼照平台（[xb.link.BackfireTables]）；連表名一起看，控制檔對不上就不開
        CalItems.Page.Backfire -> xb.link.BackfireTables.optionsOfNode(node)?.let { named(it.open, xb.link.BackfireTables.NAMES.getValue(0)) } ?: has(42)
        // SxS 的控制檔同號是別的表（官方只看機型，在 SxS 上這兩頁是壞的）：看表名
        CalItems.Page.EBoostX2 -> named(1230, "D1MGU_eBoost_Option")
        CalItems.Page.WindShield -> named(1009, "D1WindShield_Option")
        // 超級自動調校頁（選單的「超級自動調校」「寬域閉迴路」兩項都開這一頁）：頁上的開關是超級自動調校（Super XX 1500、SxS 1580）
        // 與寬域閉迴路（1059）；選單列的 14 這一頁不用——有一個開關在就能開
        CalItems.Page.AutoTunePro -> autoTuneProTables(node).any { has(it) }
        // 保養資訊走命令物件（0x200F），不是調校表：連著 ECU 就能開
        CalItems.Page.Service -> online
        else -> null
    }
}

/** 超級自動調校頁的開關表：這個平台的超級自動調校（[xb.link.Learning.proAt]）與寬域閉迴路 1059。 */
private fun autoTuneProTables(node: Int): List<Int> = listOfNotNull(xb.link.Learning.proAt(rx.protocol.EcuPlatform.ofNode(node)), 1059)

/** [pageTables] 那幾頁各看哪幾張表（[CalHost.unreadable] 用）。 */
private fun pageTableIds(page: CalItems.Page, node: Int): List<Int> = when (page) {
    CalItems.Page.Backfire -> listOf(xb.link.BackfireTables.optionsOfNode(node)?.open ?: 42)
    CalItems.Page.EBoostX2 -> listOf(1230)
    CalItems.Page.WindShield -> listOf(1009)
    CalItems.Page.ClearLearn -> CalItems.CLEAR_LEARN_TABLES.toList()
    CalItems.Page.AutoTunePro -> autoTuneProTables(node)
    else -> emptyList()
}

/** 這一頁不靠調校表（命令頁、廠商訊框）：開不了不會是因為哪張表沒讀到。 */
private fun tableless(page: CalItems.Page) = page == CalItems.Page.Service || page == CalItems.Page.RgbLed || page == CalItems.Page.IdleAdj || page == CalItems.Page.TpsLearn

/**
 * 這個平台上表 [absId] 是不是 [page] 以為的那一張（[CalTableNames.matches]：Mini X／Super X／Mini XX／Super XX 照表號，
 * 其他平台要表名對得上）。功能專頁、兩邊的功能選單都用它，不照表號直接認。
 */
fun CalHost.sameTable(page: CalItems.Page, absId: Int): Boolean = CalTableNames.matches(page, node, absId, tune.definition(absId)?.name)

/**
 * 功能專頁看到的宿主（[CalPage] 包的）。功能專頁照表號找表，表號是照 Mini X／Super X 與 X2 世代排的；別的平台（SxS、Super X Pro）
 * 同一個表號常常是別的設定（[CalTableNames]）。這裡把「不是這一頁以為的那張表」當成沒有：[has]、[writable] 都是 false
 * （頁面改值一律先問 [writable]：[D1.setRaw]、[editValues]、[groupBlocked]），整張讀寫、嵌的表格編輯器也濾掉——
 * 頁面不用各自記得核對表名，漏核對的表號也寫不出去。命令、監控值、狀態照原樣轉給宿主。
 */
internal class PageHost(internal val inner: CalHost, private val page: CalItems.Page) : CalHost {
    /** 表 [absId] 是這一頁以為的那一張。 */
    internal fun same(absId: Int) = inner.sameTable(page, absId)
    override val tune: Tune get() = inner.tune
    override val node: Int get() = inner.node
    override val cCode: Int? get() = inner.cCode
    override val fwCode: Int? get() = inner.fwCode
    override val lang: String get() = inner.lang
    override val online: Boolean get() = inner.online
    override val revision: Int get() = inner.revision
    override fun has(absId: Int): Boolean = same(absId) && inner.has(absId)
    override fun writable(absId: Int): Boolean = same(absId) && inner.writable(absId)
    override fun status(absId: Int): LiveTuning.TableState? = inner.status(absId)
    override fun held(absId: Int): Boolean = inner.held(absId)
    override fun edited(absId: Int) = inner.edited(absId)
    override suspend fun readTables(ids: List<Int>): String? = inner.readTables(ids.filter { same(it) })
    override suspend fun refreshTables(ids: List<Int>): String? = inner.refreshTables(ids.filter { same(it) })
    override suspend fun writeTables(ids: List<Int>): String? = inner.writeTables(ids.filter { same(it) })
    override suspend fun writeSwitch(id: Int, mask: Long?): CalHost.SwitchWrite =
        if (same(id)) inner.writeSwitch(id, mask) else CalHost.SwitchWrite(CalText.format("cal_missing", lang, id))
    override suspend fun command(index: Int, sub: Int, value: Long, bytes: Int): String? = inner.command(index, sub, value, bytes)
    override suspend fun commandThenRead(index: Int, sub: Int, value: Long, bytes: Int, ids: List<Int>, settleMs: Long): LiveTuning.CommandRead =
        inner.commandThenRead(index, sub, value, bytes, ids, settleMs)
    override suspend fun readObject(index: Int, sub: Int): Result<ByteArray> = inner.readObject(index, sub)
    override suspend fun raw(canId: Int, data: ByteArray, reply: Int?, count: Int, timeoutMs: Long, match: (ByteArray) -> Boolean): Result<List<ByteArray>> =
        inner.raw(canId, data, reply, count, timeoutMs, match)
    override fun watch(vars: List<Int>) = inner.watch(vars)
    override fun live(varId: Int): Double? = inner.live(varId)
    override fun varLabel(varId: Int): String = inner.varLabel(varId)
    override fun tableTitle(absId: Int): String = inner.tableTitle(absId)
    /**
     * 嵌的表格編輯器只拿得到這一頁的表。一張都沒有（調校檔沒帶、這次連線沒讀到、這個平台同號是別的設定）就在這裡說缺表，
     * **不把空清單交給宿主**——宿主的表格編輯器是整個 App 共用的那一個，沒有表可選時會停在別的表上（XB 是上一張選的表，ReX 是第一張）。
     */
    @Composable
    override fun TableEditor(ids: List<Int>, modifier: Modifier) {
        val mine = ids.filter { same(it) }
        if (mine.isEmpty()) androidx.compose.material3.Text(CalText.get("cal_no_table", lang), color = LocalCalColors.current.muted, modifier = modifier)
        else inner.TableEditor(mine, modifier)
    }
}

/** 這一項在這台 ECU 上能不能開（XTune 是表不存在就 NPE；這裡改成不讓開、說明缺表）。表要是這一頁以為的那一張（[sameTable]）。 */
fun CalHost.usable(item: CalItems.Item): Boolean = usableWith(item) { sameTable(item.page, it) && has(it) }

/** [usable] 的規則本體；[has] 由呼叫的人給（[unreadable] 用它問「這幾張表要是讀得到，開不開得了」）。 */
private fun CalHost.usableWith(item: CalItems.Item, has: (Int) -> Boolean): Boolean =
    pageTables(item.page, node, online, has) { tune.definition(it)?.name } ?: when (item.page) {
        // 燈效不是表，是 0x689 的廠商訊框：X2 平台、連著 ECU 才能用
        CalItems.Page.RgbLed -> online && isX2
        CalItems.Page.IdleAdj, CalItems.Page.TpsLearn -> online
        // 清除學習值：要連著 ECU，而且兩張學習表都在調校包裡（清完要重讀它們）
        CalItems.Page.ClearLearn -> online && CalItems.CLEAR_LEARN_TABLES.all { has(it) }
        else -> item.tables.any { has(it) }
    }

/**
 * 這一項開不了（[usable]＝false），而且**原因就是**它要的表「調校包裡有、這次連線沒讀到」：回那幾張表。選單用它講清楚原因
 * （不然這一項只是灰掉，使用者看不出是哪幾張表沒讀到）。開得了、沒連 ECU 回空的。
 * 用同一份開頁條件判斷：假設調校包裡有的表都讀得到，這一項還是開不了（缺必要的表、表名對不上、這個平台同號是別的設定），
 * 原因就不是沒讀到——也回空的，不拿剛好沒讀到的次要表當理由（重讀也開不了）。回的是頁本身必要的表（[pageTables] 的那幾張）；
 * 沒有這種規則的頁（有一張能用就能開）回它列的表裡沒讀到的。
 */
fun CalHost.unreadable(item: CalItems.Item): List<Int> {
    if (!online || usable(item)) return emptyList()
    fun inTune(id: Int) = tune.definition(id) != null && tune.rows(id) != null && sameTable(item.page, id)
    if (tableless(item.page) || !usableWith(item) { inTune(it) }) return emptyList()
    return pageTableIds(item.page, node).ifEmpty { item.tables }.filter { inTune(it) && !has(it) }
}

val CalHost.isX2: Boolean get() = node == 33 || node == 34 || node == 37
val CalHost.isMini: Boolean get() = node == 1 || node == 33
val CalHost.isMiniOrSuper: Boolean get() = node == 1 || node == 2 || node == 33 || node == 34

/** XTune 頁頂監控列的預設 4 個即時變數（各頁不同；沒寫的頁用這組）。 */
val MONITOR_DEFAULT = listOf(26, 34, 55, 33)

/** d3 頁：一張或幾張表，用宿主的表格編輯器（XTune 的分頁＝這裡的表切換）。 */
@Composable
private fun GridPage(host: CalHost, item: CalItems.Item, title: String, onBack: () -> Unit) {
    // SxS 爆震：韌體機型碼個位數＝有爆震控制的缸數（1～3），只列那幾缸的表
    val knock = when (host.fwCode?.rem(10)) {
        1 -> listOf(1501, 1497, 1496, 1613)
        2 -> listOf(1501, 1513, 1497, 1512, 1496, 1613, 977)
        3 -> listOf(1501, 1513, 1571, 1497, 1512, 1570, 1496, 1613, 977, 1358)
        else -> null
    }
    val ids = (if (item.key == "CalItem_Knock" && knock != null) knock else item.tables).filter { host.has(it) }
    CalFrame(host, title, emptyList(), emptyList(), onBack, scroll = false) {
        host.TableEditor(ids, Modifier.fillMaxSize())
    }
}

/**
 *；這裡把列舉做成多選一的按鈕，其餘是 −／＋、可拖的長條、點數字直接輸入。
 * 開 1059（寬域閉迴路）時照 連帶關掉衝突的功能（[Interlock]）。
 */
@Composable
private fun SingleValuesPage(host: CalHost, item: CalItems.Item, title: String, onBack: () -> Unit) {
    val msg = remember { PageMsg() }
    val first = item.tables.firstOrNull()
    val monitor = when (first) { 20 -> listOf(26, 34, 78, 33); 1059 -> listOf(26, 34, 55, 22); 33 -> listOf(26, 34, 55, 51); else -> MONITOR_DEFAULT }
    CalFrame(host, title, item.tables, monitor, onBack, msg) {
        for (id in item.tables) {
            Card { ValueControl(host, D1(host, id), msg) }
        }
    }
}

/** 一個單值表的控制項：ON／OFF、列舉、位元選項或數值。 */
@Composable
fun ValueControl(host: CalHost, d: D1, msg: PageMsg, label: String = host.tableTitle(d.id), step: Double? = null, lo: Double? = null, hi: Double? = null) {
    val def = d.def
    if (!d.present || def == null) { MissingRow(host, label, d.id); return }
    val en = d.writable || !host.online
    val opts = Enums.options(host, d.id)
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    when {
        opts != null -> {
            ChoiceRow(label, opts.map { it.first to it.second }, Enums.current(host, d.id, d.value), en, tag = "cal.${d.id}") { v ->
                Interlock.set(host, d, d.rawFor(v.toDouble()), msg, scope)
            }
            TableState(host, d.id)
        }
        def.mark == "Option" -> {
            def.optionBits.split('-').forEachIndexed { bit, name ->
                if (name.isBlank() || name == "_") return@forEachIndexed
                SwitchRow(host, name, d.bit(bit), en, tag = "cal.${d.id}.b$bit") { on -> Interlock.set(host, d, if (on) 1L shl bit else 0L, msg, scope, mask = 1L shl bit) }
            }
            TableState(host, d.id)
        }
        Enums.isBool(d.id) || def.adjustDisabled -> {
            val yesNo = d.id == 1127
            SwitchRow(host, label, d.raw != 0L, en, tag = "cal.${d.id}", onText = if (yesNo) "YES" else null, offText = if (yesNo) "NO" else null) { on ->
                Interlock.set(host, d, if (on) 1 else 0, msg, scope)
            }
            TableState(host, d.id)
        }
        else -> AdjustRow(host, d, label, step = step, lo = lo, hi = hi, text = Enums.text(host, d.id), msg = msg, tag = "cal.${d.id}")
    }
}

/**
 * 單值表的特殊顯示。
 */
object Enums {
    /** XTune 顯示 ON／OFF 的表。 */
    private val BOOL = setOf(60, 1059, 22, 1067, 1283, 1311, 1573, 1501, 1463, 1009)
    fun isBool(id: Int) = id in BOOL

    /** 列舉表：(顯示值, 字串) 清單；不是列舉回 null。 */
    fun options(host: CalHost, id: Int): List<Pair<Long, String>>? {
        fun s(k: String) = CalText.get(k, host.lang)
        return when (id) {
            138 -> if (host.isMini) listOf(0L to s("OFF"), 1L to s("TC_Weak"), 4L to s("TC_Medium"), 7L to s("TC_Sensitive")) else null
            1408 -> listOf(0L to s("OFF"), 1L to s("TC_Sport"), 2L to s("TC_Normal"), 3L to s("TC_Slippery"))
            1010 -> listOf(0L to s("PitByRPM"), 1L to s("PitByVSS"))
            1128, 1150 -> listOf(0L to s("TCS_CVT"), 1L to s("TCS_MT"))
            1401 -> listOf(0L to s("EXUP_OFF"), 1L to s("EXUP_ON"), 2L to s("EXUP_RPM"), 3L to s("EXUP_MAP"))
            1418 -> listOf(0L to s("eBoostM_Disable"), 1L to s("eBoostM_Normal"), 2L to s("eBoostM_Street"), 3L to s("eBoostM_Track"))
            1065 -> (0L..6L).map { it to if (it == 0L) s("Warmup_Mode0") else CalText.format("Warmup_ModeN", host.lang, it.toDouble()) }
            else -> null
        }
    }

    /** 目前選的是哪一個（138 在 Mini 上照 進位到 0／1／4／7）。 */
    fun current(host: CalHost, id: Int, v: Double): Long = when {
        id == 138 && host.isMini -> listOf(0L, 1L, 4L, 7L).firstOrNull { v <= it } ?: 7L
        else -> kotlin.math.round(v).toLong()
    }

    /** 數值表的特殊文字：1402 是 0 顯示 OFF；138（非 Mini）0 顯示 OFF。 */
    fun text(host: CalHost, id: Int): ((Double) -> String)? = when (id) {
        1402 -> { v -> if (v == 0.0) CalText.get("EXUP_OFF", host.lang) else num(v) }
        138 -> { v -> if (v == 0.0) "OFF" else num(v) }
        else -> null
    }
}

/**
 * 功能互斥：開了其中一個，ECU 上衝突的功能要關掉，否則一起作用。規則在連線層的 [xb.link.Interlocks]。
 * 連著 ECU 時，互斥由 [xb.link.LiveTuning] 在**把值寫進 ECU 的那一刻**執行（讀 ECU 現值 → 關衝突 → 讀回確認 → 才開這一個），
 * 整段在即時調校的通道上一次做完，不看畫面上的狀態；表格編輯器、復原、ReX 的儀表鈕走的是同一段。這裡只負責改編輯器、
 * 馬上整張送出、把結果講給使用者聽。沒連 ECU（XB 編輯檔案）時在編輯器裡照順序一起改。
 */
object Interlock {
    /** 把 [id] 改成 [raw] 時要先關掉的功能：（要關的表、要不要清 42 的 bit2／bit4、提示字串）。沒有衝突回 null。 */
    private fun conflicts(host: CalHost, id: Int, raw: Long) = conflicts(host.node, id, raw)

    internal fun conflicts(node: Int, id: Int, raw: Long): Triple<List<Int>, Boolean, String>? {
        val rule = xb.link.Interlocks.ofNode(node).rule(id, 0L, raw) ?: return null
        return Triple(rule.clears.filter { it.mask == null }.map { it.absId }, rule.clears.any { it.absId == 42 && it.mask != null }, rule.message)
    }

    /**
     * 把 [d] 改成 [raw]。會跟其他功能互斥時：連著 ECU 就改編輯器、馬上整張送出——
     * 衝突的功能由即時調校先關掉、讀回確認，**才**開這一個；關不掉（被拒、讀回還開著、讀不到、那張表有沒送成的修改）就不開，
     * 即時調校在同一件工作裡把這個開關換回 ECU 上的值（同一張表其他還沒送的修改留著，[CalHost.writeSwitch]），這裡留言說明。
     * 沒連 ECU（編輯檔案）照順序一起改。
     * [mask]：只改這幾個位元（位元開關）；其他位元取當下編輯器的值。null＝整格。
     */
    fun set(host: CalHost, d: D1, raw: Long, msg: PageMsg?, scope: kotlinx.coroutines.CoroutineScope, mask: Long? = null) {
        fun apply() = if (mask != null) d.setMasked(raw, mask) else d.setRaw(raw)
        val c = conflicts(host, d.id, raw)
        // 衝突的開關是照**這個平台**的互斥規則找的（[xb.link.Interlocks]：SxS 的超級自動調校 1580、怠速音效 1605／1606），
        // 不是這一頁照表號認的表：不經過這一頁的表名核對（[PageHost]），直接問宿主
        val base = (host as? PageHost)?.inner ?: host
        if (c == null || !host.online) {
            // 沒有衝突，或編輯檔案：衝突的開關在編輯器裡一起關掉
            val changed = ArrayList<Int>()
            if (c != null) {
                for (o in c.first) if (o != d.id && base.has(o)) { val x = D1(base, o); if (x.raw != 0L) { x.setRaw(0); changed += o } }
                if (c.second && d.id != 42 && base.has(42)) { val x = D1(base, 42); if (x.raw and xb.link.Interlocks.IDLE_SOUND != 0L) { x.setMasked(0L, xb.link.Interlocks.IDLE_SOUND); changed += 42 } }
            }
            val r = apply()
            if (msg != null) { if (r is xb.tune.EditResult.Refused) msg.text = CalText.format("cal_edit_refused", host.lang, r.reason) else if (changed.isNotEmpty()) msg.text = CalText.get(c!!.third, host.lang) }
            return
        }
        // 連著 ECU：衝突表現在在編輯器上的值，送完再比一次——即時調校關掉了哪一個，就顯示 XTune 那句提示
        val watch = (c.first + if (c.second) listOf(42) else emptyList()).filter { it != d.id && base.has(it) }
        val before = watch.associateWith { D1(base, it).raw }
        val r = apply()
        if (r is xb.tune.EditResult.Refused) { msg?.text = CalText.format("cal_edit_refused", host.lang, r.reason); return }
        scope.launch {
            val r = host.writeSwitch(d.id, mask)
            when {
                r.error == null -> if (watch.any { D1(base, it).raw != before[it] }) msg?.text = CalText.get(c.third, host.lang)
                // 衝突的功能沒能先關掉：這一個沒寫進 ECU，即時調校已經把它換回 ECU 上的值（不留著「開」等下次再送）。
                // 這裡不再全讀那張表——全讀會把同一張表其他還沒送的修改一起蓋掉
                r.blockedBy != null -> msg?.text = CalText.format("cal_interlock_failed", host.lang, r.blockedBy)
                else -> msg?.text = r.error
            }
        }
    }
}
