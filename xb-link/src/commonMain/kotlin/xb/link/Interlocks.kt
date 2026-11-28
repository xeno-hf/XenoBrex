package xb.link

import rx.protocol.EcuPlatform

/**
 * 回火頁五個分頁的開關表。X2 世代每個分頁一張獨立的 0／1 表，號碼照平台不同；
 * 其他平台五個分頁共用表 42（每頁一個位元），[options] 回 null。
 * 依據：（Mini XX／Super XX：1569–1573，關閉油門頁的觸發靈敏度 1416）、
 * （SxS：1603–1607，觸發靈敏度 1608）、，以及各平台控制檔裡的表名
 * （`D1BackFireOpen_Option`、`D1BackFireClose_Option`、`D1BackFireIdlelope_Option`、`D1BackFireIdlelopePlus_Option`、
 * `D1BackFireQuickShift_Option`、`D1BackFireCloseFuelLv`）。
 * SxS 控制檔的 1569–1573、1416 是別的表（皮帶溫度、爆震門檻與退角、TC 點火退角），不能跟著 Mini XX／Super XX 用。
 */
object BackfireTables {
    class Options(val open: Int, val close: Int, val idleLope: Int, val idleLopePlus: Int, val quickShift: Int, val closeFuel: Int) {
        /** 照表 42 的位元序號（＝XTune 虛擬分頁號的低位）：0 開啟油門、1 關閉油門、2 怠速音效、3 快排、4 怠速音效 Plus。 */
        fun ofBit(bit: Int): Int? = when (bit) { 0 -> open; 1 -> close; 2 -> idleLope; 3 -> quickShift; 4 -> idleLopePlus; else -> null }
        /** 怠速音效的兩個開關（跟自動調校互斥，同表 42 的 bit2／bit4）。 */
        val idle: List<Int> get() = listOf(idleLope, idleLopePlus)
    }

    /** 開關表的表名（控制檔），照 [Options.ofBit] 的位元序號。 */
    val NAMES = mapOf(0 to "D1BackFireOpen_Option", 1 to "D1BackFireClose_Option", 2 to "D1BackFireIdlelope_Option",
        3 to "D1BackFireQuickShift_Option", 4 to "D1BackFireIdlelopePlus_Option")

    fun options(platform: EcuPlatform?): Options? = when (platform) {
        EcuPlatform.MINI_XX, EcuPlatform.SUPER_XX -> Options(1569, 1570, 1571, 1572, 1573, closeFuel = 1416)
        EcuPlatform.SXS -> Options(1603, 1604, 1605, 1606, 1607, closeFuel = 1608)
        else -> null
    }
    fun optionsOfNode(node: Int): Options? = options(EcuPlatform.ofNode(node))
}

/**
 * 功能互斥：開了其中一個，ECU 上衝突的功能要先關掉，否則一起作用。
 * - 開 自動調校（14）：關 1059、60，怠速音效（表 42 的 bit2／bit4；X2 世代另有獨立的開關表，見下）。
 * - 開 超級自動調校（Super XX 1500；SxS 1580）：關 60、1059、怠速音效。
 * - 開 寬域閉迴路（1059）：關 60、14、超級自動調校。開 窄域閉迴路（60）：關 1059、14、超級自動調校。
 * - 開 怠速音效（回火頁的怠速音效、怠速音效 Plus）：關 14、超級自動調校。
 * **互斥是雙向的**：甲打開時要關乙，乙打開時也要關甲。XTune 的表有三處只做了一個方向——
 * 開超級自動調校會關窄域閉迴路與怠速音效，反過來開窄域閉迴路、開怠速音效卻只關 14、不關超級自動調校。
 * 照 XTune 做的話，Super XX／SxS 上先開超級自動調校、再開怠速音效，兩個就同時開著（ECU 一邊自己學油表、一邊改怠速的點火與噴油）。
 * 這裡把反方向補上（寫 0 就是 XTune 關掉超級自動調校的同一筆寫入）；沒有超級自動調校的平台跟 XTune 完全一樣。
 * **怠速音效的開關照平台**（[BackfireTables]）：Mini X／Super X 是表 42 的 bit2／bit4；X2 世代是獨立的 0／1 表
 * （Mini XX／Super XX 1571、1572；SxS 1605、1606）。XTune 在 X2 世代打開這兩張表時一樣關 14
 * （ 記下打開、 呼叫 `u(42)` → `s(14)`）。
 * 反方向（開自動調校時）XTune 只清表 42 的位元，沒有關 X2 世代真正在用的那兩張表；
 * 這裡照互斥的意思兩邊都關：開自動調校／超級自動調校時，表 42 的位元照 XTune 清，這個平台的獨立開關表也寫 0
 * （寫 0 就是回火頁把那個開關關掉的同一筆寫入）。
 * 規則放在連線這一層，由 [LiveTuning] 在**把值寫進 ECU 的那一刻**執行（[LiveTuning] 的 `interlock`）：
 * 修改不管從哪裡來——功能頁的開關、表格編輯器直接改值、貼上、復原、把檔案寫進 ECU、ReX 的儀表鈕——只要這次寫入會把其中一個打開，
 * 都先讀 ECU 現值、把衝突的關掉並讀回確認，才寫這一個。不靠每個畫面入口各自記得做。
 * 寫回備份（[LiveTuning.restore]）與原廠還原照原樣寫，不套這裡的規則（要的是跟備份／原廠檔一模一樣）；
 * 但 XB 的原廠還原有些表會保留 ECU 現值，原廠值跟保留的值**混出來**的新組合照樣要擋（[newConflicts]）。
 */
class Interlocks private constructor(private val proAt: Int?, private val idle: List<Int>) {
    /**
     * 要先關掉的開關：[absId] 第一格清掉 [mask] 的位元；[mask]＝null 是整格寫 0。
     * [follows]：這個開關在這個平台上**跟著另一張表變**（Super XX 的自動調校 14 跟著超級自動調校 1500：1500 開著時 14 讀起來就是開，
     * 直接寫 14 不生效）。那張表也在同一條規則裡時，要先把它關掉，再看這一個——規則裡它一定排在這一個前面，
     * [LiveTuning] 關衝突時也照這個順序（連「只能讀、不能寫」的確認都等那張表關了才讀）。
     */
    class Clear(val absId: Int, val mask: Long?, val follows: Int? = null) {
        /** 第一格的值 [cell] 算不算開著。 */
        fun isOn(cell: Long): Boolean = if (mask == null) cell != 0L else (cell and mask) != 0L
    }

    /**
     * 打開某個功能時要先關的（[clears]，照 XTune 的順序）與 XTune 的提示字串鍵（[message]）。
     * [turnedOn]：這次寫入在第一格打開的位元（整格的開關是全部位元）——互斥沒過、要把沒開成的開關換回 ECU 上的值時只換這幾個位元。
     */
    class Rule(val clears: List<Clear>, val message: String, val turnedOn: Long = -1L)

    /** 這張表是互斥的開關（寫之前要看規則）。 */
    fun governs(absId: Int): Boolean =
        absId == 14 || absId == 1059 || absId == 60 || absId == 42 || (proAt != null && absId == proAt) || absId in idle

    /**
     * [absId] 第一格從 [old] 改成 [new]：這一步把功能打開了（原本不是開著）才有規則，否則 null。
     * 開關表看整格是不是 1（同 XTune）；表 42 看 bit2／bit4 有沒有從 0 變 1（改別的位元不算）；X2 世代的怠速音效開關看是不是從 0 變成不是 0。
     */
    fun rule(absId: Int, old: Long, new: Long): Rule? {
        val on = new == 1L && old != 1L
        // 怠速音效：表 42 的位元（照 XTune）＋這個平台的獨立開關表
        val idleOff = listOf(Clear(42, IDLE_SOUND)) + idle.map { Clear(it, null) }
        // 自動調校那一邊：有超級自動調校的平台先關它（控制來源），再看 14（跟著它，見 [Clear.follows]；同 [Learning.tables] 還原時的順序）
        val atOff = listOfNotNull(proAt?.let { Clear(it, null) }, Clear(14, null, follows = proAt))
        return when {
            absId == 14 && on -> Rule(listOf(Clear(1059, null), Clear(60, null)) + idleOff, "SynOff_AT_Related")
            proAt != null && absId == proAt && on -> Rule(listOf(Clear(60, null), Clear(1059, null)) + idleOff, "SynOff_ProAT_Related")
            absId == 1059 && on -> Rule(listOf(Clear(60, null)) + atOff, "SynOff_WBCL_Related")
            absId == 60 && on -> Rule(listOf(Clear(1059, null)) + atOff, "SynOff_NBCL_Related")
            absId == 42 && (new and old.inv() and IDLE_SOUND) != 0L ->
                Rule(atOff, "SynOff_IdleLoop_Related", turnedOn = new and old.inv() and IDLE_SOUND)
            absId in idle && new != 0L && old == 0L -> Rule(atOff, "SynOff_IdleLoop_Related")
            else -> null
        }
    }

    /**
     * 把 [absId]（整格寫 1 的開關）從關打開之前，ECU 上要先關著的開關（同 [rule] 的 clears）；[absId] 不是互斥開關回空的。
     * 沒有寫調校表權限的入口（ReX 沒在調校時的儀表鈕）用它：關不了衝突的功能，就只在它們都確認關著時才開。
     */
    fun beforeOn(absId: Int): List<Clear> = rule(absId, 0L, 1L)?.clears.orEmpty()

    /** 這個平台的互斥開關表。 */
    val switches: List<Int> get() = listOfNotNull(14, proAt, 1059, 60, 42) + idle

    /**
     * 整份寫入（[new] 蓋過 ECU 上的 [old]，各給每張表第一格的值；沒有那張表回 null）會不會**新開出**互斥的組合：
     * 某個功能被這次寫入打開，而它的衝突對象在 [new] 裡還開著。回（被打開的表, 還開著的表）；沒有回 null。
     * 整包寫入照檔案內容寫、不經過 [LiveTuning] 的逐表互斥，寫之前用這個擋下來。ECU 上原本就同時開著的組合（不是這次打開的）不算。
     */
    fun newConflict(old: (Int) -> Long?, new: (Int) -> Long?): Pair<Int, Int>? = newConflicts(old, new).firstOrNull()

    /**
     * 同 [newConflict]，但回**全部**新開出的組合（照 [switches] 與規則的順序）。原廠還原要一組一組看是不是兩邊都是原廠值，
     * 只看第一組會漏掉排在後面的。
     */
    fun newConflicts(old: (Int) -> Long?, new: (Int) -> Long?): List<Pair<Int, Int>> {
        val found = ArrayList<Pair<Int, Int>>()
        for (id in switches) {
            val to = new(id) ?: continue
            val rule = rule(id, old(id) ?: 0L, to) ?: continue
            for (c in rule.clears) {
                val other = new(c.absId) ?: continue
                if (c.isOn(other)) found += id to c.absId
            }
        }
        return found
    }

    companion object {
        /** 表 42 的怠速音效位元（bit2、bit4）。 */
        const val IDLE_SOUND = 0x14L

        /**
         * 只有 Super XX（1500）與 SxS（1580）有超級自動調校；Super X Pro 的 1500 是別的設定，不能跟著關（[Learning.proAt]）。
         * 怠速音效的獨立開關表只有 X2 世代有（[BackfireTables]）。
         */
        fun of(platform: EcuPlatform?): Interlocks = Interlocks(Learning.proAt(platform), BackfireTables.options(platform)?.idle.orEmpty())
        fun ofNode(node: Int): Interlocks = of(EcuPlatform.ofNode(node))
    }
}
