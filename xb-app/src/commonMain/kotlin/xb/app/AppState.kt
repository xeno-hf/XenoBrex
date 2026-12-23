package xb.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import xb.container.DefinitionPack
import xb.container.KeyText
import xb.container.KeysRequiredException
import xb.container.TargetExistsException
import xb.container.OpenedTune
import xb.container.TuneContainer
import xb.container.TuneIo
import xb.container.TuneOpenException
import xb.container.UserKeys
import xb.container.XTuneImportException
import xb.container.XTunePackage
import xb.tune.CalStep
import xb.tune.AdjustOp
import xb.tune.AxisLookup
import xb.tune.Cell
import xb.tune.DiffKind
import xb.tune.EditResult
import xb.tune.Platform
import xb.tune.TableDef
import xb.tune.TableDiff
import xb.tune.Tune
import xb.tune.TuneCompare
import xb.tune.TuneReport
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import okio.Buffer
import okio.Path
import okio.Path.Companion.toPath
import okio.use

enum class SelTarget { Body, AxisX, AxisY }

/** 選取範圍：從起點（r0,c0）拉到終點（r1,c1）的矩形。軸上的選取只用到 c。 */
data class Selection(val target: SelTarget, val r0: Int, val c0: Int, val r1: Int, val c1: Int) {
    val top get() = minOf(r0, r1)
    val bottom get() = maxOf(r0, r1)
    val left get() = minOf(c0, c1)
    val right get() = maxOf(c0, c1)
    fun contains(r: Int, c: Int) = r in top..bottom && c in left..right
    val count get() = (bottom - top + 1) * (right - left + 1)
    fun cells(): List<Cell> = (top..bottom).flatMap { r -> (left..right).map { c -> Cell(r, c) } }
}

typealias TableEntry = xb.tune.TableEntry
typealias GroupEntry = xb.tune.GroupEntry

enum class Op { Add, Subtract, Multiply, Divide, Set, Linear, Smooth, StepUp, StepDown }

/**
 * 表格編輯器畫面畫出來那一刻的對象：哪一份檔案（[AppState.fileEpoch]）、哪一次開著的功能專頁（[AppState.pageSession]；
 * 一般的表格編輯器是 null）、哪一張表。畫面上的按鈕、鍵盤、格子的回呼都帶著它，執行前核對（[AppState.from]）。
 */
class EditorView internal constructor(internal val file: Int, internal val page: Any?, internal val table: Int, internal val embedded: Boolean)

/**
 * 正在跟使用者要金鑰。
 * [sample]：拿來試金鑰的加密檔內容；[retry]：金鑰對了以後要接著做的事；[manage]：使用者自己點開來看或換金鑰。
 */
class KeyPrompt(val sample: ByteArray?, val retry: (() -> Unit)?, val manage: Boolean)

/** 拿檔案試金鑰時讀到的樣本；太大的檔不整份讀進來。 */
sealed interface KeySample {
    class Bytes(val value: ByteArray) : KeySample
    class TooLarge(val limit: Int) : KeySample
    object Unreadable : KeySample

    companion object {
        /** 最多讀這麼多；加密的調校檔遠小於這個大小。 */
        const val LIMIT = 4 * 1024 * 1024

        /** 讀 [file] 當樣本：最多讀 [LIMIT] 位元組，再大就回 [TooLarge]。 */
        fun read(file: Path?): KeySample {
            if (file == null) return Unreadable
            return runCatching {
                fs.source(file).use { src ->
                    val buf = Buffer()
                    while (buf.size <= LIMIT) if (src.read(buf, LIMIT + 1 - buf.size) == -1L) break
                    if (buf.size > LIMIT) TooLarge(LIMIT) else Bytes(buf.readByteArray())
                }
            }.getOrElse { Unreadable }
        }
    }
}

/**
 * XB 的狀態（桌面版與 iPad 版共用）。調校檔本身不是可觀察的；每次編輯後把 [revision] 加一，畫面跟著重算。
 * 桌面版用 jvmMain 的 `AppState(settings, …)`（java.io.File 參數）建立。
 */
class AppState(
    val settings: Settings,
    definitionsDir: Path,
    private val keyVault: KeyVault,
    /** 各平台的預設資料夾（匯入的定義檔、ECU 備份…）。 */
    val dirs: AppDirs,
) {
    /** 從 XTune 安裝檔匯入的定義檔放在這裡。 */
    private val importDir: Path get() = dirs.importedDefinitions

    /** 讀金鑰失敗的原因（不是「沒存過」，而是暫時讀不到）；null＝讀到了或本來就沒有。 */
    var keysLoadError: String? by mutableStateOf(null)
        private set

    /** 使用者的金鑰；程式不帶，沒有就是 null。 */
    var keys: UserKeys? by mutableStateOf(loadKeys())
        private set

    private fun loadKeys(): UserKeys? = try { keyVault.load().also { keysLoadError = null } } catch (e: Exception) {
        keysLoadError = e.message ?: e::class.simpleName
        null
    }

    /** 重讀金鑰（先前暫時讀不到）。讀到了回 true。 */
    fun reloadKeys(): Boolean {
        val k = loadKeys() ?: return false
        keys = k
        return true
    }
    var keyPrompt: KeyPrompt? by mutableStateOf(null)
        private set
    private val container: TuneContainer? get() = keys?.container

    var pack: DefinitionPack? by mutableStateOf(loadPack(definitionsDir))
        private set
    var session: OpenedTune? by mutableStateOf(null)
        private set
    /** 目前的檔案是直接連 ECU 產生、還沒存過的：第一次存檔只建新檔，不會把同名的既有檔案當成原檔蓋掉。 */
    private var unsaved = false
    var report: TuneReport? by mutableStateOf(null)
        private set
    var revision by mutableIntStateOf(0)
        private set

    /**
     * 會換掉目前檔案的開檔請求的序號（iPad：選擇器開檔、從別的 App 打開；畫面的執行緒用）。每個請求開始時 [beginOpenRequest]，
     * 完成時序號已經變了（有更晚開始的請求）就不換檔。補金鑰後的重試也看它：等金鑰的期間有新的開檔請求，就讓新的那個決定。
     */
    var openRequest = 0
        private set
    fun beginOpenRequest(): Int = ++openRequest
    /** 調校檔在編輯動作以外被改了（例如改用 ECU 的值）。 */
    fun contentChanged() { recompare(); revision++ }

    /**
     * [absId] 的內容整張被換掉或還原了（ECU 的值換進來、回到檔案內容、取用比較檔、復原）——不是提交草稿。
     * 格子裡打到一半的字是對換掉之前的內容打的：要改的就是這張表（選著它，或選著的是以它為來源的軸）的話作廢，不留到之後再按 Enter 蓋回去。
     */
    fun contentReplaced(absId: Int) { if (entry != null && (selectedTable == absId || editTarget() == absId)) entry = null }
    var selectedTable: Int? by mutableStateOf(null)
        private set
    var selection: Selection? by mutableStateOf(null)
    /** 正在格子裡打的字；null 表示沒有在打字。 */
    var entry: String? by mutableStateOf(null)
    var showAll by mutableStateOf(settings.showAll)
    /** 實驗功能 QB（設定頁開關，預設關）。 */
    var qbEnabled by mutableStateOf(settings.qbEnabled)
    var query by mutableStateOf("")
    /** 左邊清單：true＝功能（XTune 調校選單），false＝全部表。 */
    var features by mutableStateOf(settings.features)
    /** 開著的功能專頁（xb-calui）；null＝編輯區顯示表格。 */
    private var calItemState by mutableStateOf<xb.tune.CalItems.Item?>(null)
    /**
     * 代表「這一次開著的功能專頁」的物件：打開（換成另一項）時換一個新的，關掉是 null。功能專頁開著的期間，編輯在復原紀錄上記的來源就是它
     * （[Tune.undoOrigin]）；這期間的復原只找它的紀錄（[undo]）。功能專頁的宿主（[CalPanel]）與嵌的表格編輯器的畫面（[EditorView]）
     * 各自記著自己是哪一次的，動手之前核對——上一頁還沒收掉的工作不能把修改記到下一頁名下。
     */
    var pageSession: Any? by mutableStateOf(null)
        private set

    /** 第幾份檔案：換檔（[switchTo]）加一。存檔、另存（同一份內容）不算換檔。延後才執行的動作、畫面上的回呼用它認「還是不是發起時的那一份」。 */
    var fileEpoch = 0
        private set
    /**
     * 開著的功能專頁。打開、換成另一項、關掉時，頁的身分（[pageOrigin]）一起換掉、嵌入的限制（[embeddedTables]）清掉
     * （新的那一頁畫出嵌的表格編輯器時再設）——上一頁的狀態不帶到下一頁。再設一次已經開著的同一項不算換頁。
     * 只能開**這份檔案**的選單裡的項目（[menu]）：別的機型的項目（同一個 key 在別的機型可能是另一種頁、另一組表，
     * 表號在這個機型常常是別的設定）不開，當成關掉功能專頁——例如剛換了檔案、功能清單還沒重畫時點到上一份檔案的項目。
     */
    var calItem: xb.tune.CalItems.Item?
        get() = calItemState
        set(v0) {
            val v = v0?.takeIf { want -> menu().any { it.key == want.key && it.page == want.page && it.tables == want.tables } }
            if (v?.key != calItemState?.key) {   // 打開、換成另一項、關掉；本來就沒開著時設 null 不算
                pageSession = if (v == null) null else Any()
                embeddedTables = null
                // 打到一半的字是在上一個畫面打的：不帶到下一頁（不然在新的頁上提交，會算成那一頁的修改）
                entry = null
            }
            calItemState = v
            tune?.undoOrigin = pageSession
        }
    var operand by mutableStateOf("1")

    /** 目前這張表的步進值文字（XTune 的步進：每張表各自記住，＋步進／−步進用它）。 */
    var stepText by mutableStateOf("2")
        private set

    private fun loadStep(absId: Int?) {
        val def = absId?.let { tune?.definition(it) } ?: return
        stepText = fmtStep(settings.calStep(CalStep.key(def)) ?: CalStep.default(def.absId))
    }

    private fun fmtStep(v: Double): String = formatSignificant(v, 6)

    /** 改步進值：數字對就記到這張表。 */
    fun editStep(text: String) {
        stepText = text.filter { it.isDigit() || it == '.' }.take(10)
        val v = stepText.toDoubleOrNull()?.takeIf { it > 0 } ?: return
        val def = selectedTable?.let { tune?.definition(it) } ?: return
        settings.setCalStep(CalStep.key(def), v)
    }
    var message: String? by mutableStateOf(null)
    private var errorState: String? by mutableStateOf(null)
    /** 要彈窗的錯誤；設定時也寫進紀錄檔。 */
    var error: String?
        get() = errorState
        set(v) { errorState = v; if (v != null && logToFile) writeAppLog("error", v) }
    /** 「關於」視窗是不是開著（按字標打開）。 */
    var about by mutableStateOf(false)
    /** 設定頁是不是開著。 */
    var showSettings by mutableStateOf(false)

    init { I18n.lang = Lang.resolve(settings.language) }

    /** 語言設定：[Lang.SYSTEM] 或某個語言的 tag。 */
    var languageSetting by mutableStateOf(settings.language)
        private set

    fun pickLanguage(setting: String) {
        languageSetting = setting
        settings.language = setting
        I18n.lang = Lang.resolve(setting)
    }

    // ---- 油圖準星（Scope.kt）----
    /** 有定義準星的表顯示準星（XTune 的 scope 開關）。 */
    var scopeOn by mutableStateOf(settings.scopeOn)
        private set
    /** 手放開 3 秒後自動選到準星所在的格子（XTune「Cell Track」）。 */
    var cellTrack by mutableStateOf(settings.cellTrack)
        private set
    /** 準星四角顯示即時值。 */
    var scopeShowVars by mutableStateOf(settings.scopeShowVars)
        private set
    /** 四角的 4 個即時變數 absid（左上、右上、右下、左下；XTune 預設 26,45,34,55）。 */
    var scopeVars by mutableStateOf(settings.scopeVars)
        private set

    fun switchScope(on: Boolean) { scopeOn = on; settings.scopeOn = on; ecuControl.monitorChannelsChanged() }
    fun switchCellTrack(on: Boolean) { cellTrack = on; settings.cellTrack = on }
    fun switchScopeVars(on: Boolean) { scopeShowVars = on; settings.scopeShowVars = on; ecuControl.monitorChannelsChanged() }
    fun setScopeVar(i: Int, absid: Int) {
        scopeVars = scopeVars.toMutableList().also { it[i] = absid }
        settings.scopeVars = scopeVars
        ecuControl.monitorChannelsChanged()
    }

    /** 即時值（通道 absid → 物理值）：連著 ECU 時是監控串流，測試時可以直接給。null＝沒有即時資料。 */
    var liveValues: kotlinx.coroutines.flow.StateFlow<Map<Int, Double>>? by mutableStateOf(null)

    /** 使用者最後一次動表格的時間（Cell Track：停手 3 秒後才跟著準星）。 */
    var lastTouchMs = 0L

    // ---- 即時調校（Ecu.kt）----
    /** 連 ECU 的階段；null＝沒連。 */
    var ecu: EcuPhase? by mutableStateOf(null)
    val ecuControl = EcuController(this)
    /** 整包寫入與連線準備時，不讓編輯器改動正在核對的內容。 */
    val editingFrozen: Boolean get() = ecu != null && ecu !is EcuPhase.Live && ecu !is EcuPhase.ReadOnly
    /** 手機同步（ReX 連進來）；沒有這個功能的平台是 null。 */
    val phoneSync: PhoneFeed? = createPhoneSync(this)
    /** 連線時 ECU 原值的備份放這裡。 */
    var ecuBackupDir: Path = settings.ecuBackupDir?.toPathOrNull() ?: dirs.backups

    fun chooseEcuBackupDir(dir: Path?) {
        settings.ecuBackupDir = dir?.toString()
        ecuBackupDir = dir ?: dirs.backups
    }
    /** 寫紀錄檔（測試時關掉）。 */
    var logToFile = true
    /** 連線過程的紀錄（最近 200 行），給狀態列與除錯用。 */
    val ecuLogLines = androidx.compose.runtime.mutableStateListOf<String>()
    fun ecuLog(line: String) {
        if (logToFile) writeAppLog("ecu", line)
        ecuLogLines.add(line)
        while (ecuLogLines.size > 200) ecuLogLines.removeAt(0)
    }

    var theme by mutableStateOf(ThemeChoice.parse(settings.theme))
        private set

    fun pickTheme(c: ThemeChoice, quiet: Boolean = false) {
        theme = c
        settings.theme = c.name
        if (!quiet) message = tr("msg.theme", c.hint)
    }

    /** 換到下一套配色：翠晶 → 緋焰 → 曦光 → 自動 → 翠晶。 */
    fun nextTheme() {
        val all = ThemeChoice.entries
        pickTheme(all[(theme.ordinal + 1) % all.size])
    }

    /** 使用者調的介面縮放（Ctrl 加號／減號／0）。 */
    var zoom by mutableStateOf(settings.zoom)
        private set

    fun zoomBy(steps: Int) {
        val z = if (steps == 0) 1f else (roundHalfUp((zoom + steps * 0.1f) * 10f) / 10f).coerceIn(Settings.ZOOM_MIN, Settings.ZOOM_MAX)
        zoom = z
        settings.zoom = z
        message = tr("msg.zoom", roundHalfUp(z * 100))
    }

    /** 比較對象。 */
    var other: OpenedTune? by mutableStateOf(null)
        private set
    var diffs: Map<Int, TableDiff> by mutableStateOf(emptyMap())
        private set
    var diffOnly by mutableStateOf(false)

    /** 定義檔名稱檔用的語言（跟著介面語言）。 */
    val lang: String get() = I18n.lang.labelTag
    val tune: Tune? get() = session?.tune

    private fun loadPack(dir: Path): DefinitionPack? {
        // 上次匯入換檔換到一半程式就結束的話，先把那一套收好再讀
        val finished = !samePath(dir, importDir) || runCatching { XTunePackage.recoverInterrupted(importDir) { container } }.getOrDefault(false)
        return if (dir.isDirectory()) DefinitionPack(dir, { container })
            // 收不完、而且金鑰打不開現在這一套：當成還沒設定，畫面會請使用者重新匯入
            .takeIf { it.complete && (finished || it.fits(every = true)) } else null
    }

    // ---- 金鑰 ----

    private fun askForKeys(file: Path?, retry: () -> Unit) {
        // 金鑰其實存著、只是剛才讀不到：先重讀一次，讀到就直接重試，不叫使用者重貼
        if (keysLoadError != null) {
            if (reloadKeys()) { retry(); return }
            // 重讀後還是讀不到才顯示錯誤；變成確定沒有存過（錯誤清掉了）就照常請使用者提供金鑰
            keysLoadError?.let { why -> error = tr("keys.err.load", why); return }
        }
        val read = KeySample.read(file)
        if (read is KeySample.TooLarge) error = tr("keys.err.sampleTooLarge", read.limit / (1024 * 1024))
        val own = (read as? KeySample.Bytes)?.value?.takeIf { TuneContainer.looksEncrypted(it) }
        keyPrompt = KeyPrompt(own ?: pack?.encryptedSample(), retry, manage = false)
    }

    /** 使用者自己點開金鑰視窗（看有沒有設、換一組、刪掉）。 */
    fun manageKeys() {
        val read = KeySample.read(session?.takeIf { it.encrypted }?.path)
        if (read is KeySample.TooLarge) error = tr("keys.err.sampleTooLarge", read.limit / (1024 * 1024))
        val own = (read as? KeySample.Bytes)?.value
        keyPrompt = KeyPrompt(own ?: pack?.encryptedSample(), null, manage = true)
    }

    fun cancelKeys() { keyPrompt = null }

    /**
     * 使用者貼上金鑰。拿加密的檔案實際試過才收下，順序貼反了會自動對調。
     * 成功回 null，否則回要顯示的說明。
     */
    fun submitKeys(text: String): String? {
        val prompt = keyPrompt
        val parsed = KeyText.parse(text) ?: return tr("keys.err.twoParts")
        val sample = prompt?.sample
            ?: return tr("keys.err.noSample")
        val good = KeyText.matching(parsed, sample) ?: return tr("keys.err.wrong")
        try { keyVault.save(good) } catch (e: Exception) { return tr("keys.err.save", e.message) }
        keys = good
        keysLoadError = null
        keyPrompt = null
        message = tr("msg.keysSaved")
        prompt.retry?.invoke()
        return null
    }

    /**
     * 從使用者自己的 XTune 安裝檔讀金鑰與定義檔（見 [XTunePackage]）。
     * 金鑰一定會存下來；定義檔只有在還沒設定定義檔資料夾、或目前用的就是匯入的那個資料夾時才寫入，
     * 不會動使用者自己指定的資料夾。成功回 null，否則回要顯示的說明。
     */
    fun importXTune(file: Path): String? = finishImport(runImport(file, keys, container, importsDefinitions()))

    /** 正在匯入安裝檔（[importXTune]）。這段期間定義檔與金鑰正在換，畫面蓋住、不能做別的。 */
    var importing by mutableStateOf(false)
        private set

    /** 同 [importXTune]，讀安裝檔與換檔在背景做，畫面不會卡住。已經在匯入就不理。 */
    suspend fun importXTuneInBackground(file: Path): String? {
        if (importing) return null
        importing = true
        return try {
            val previous = keys; val stored = container; val definitions = importsDefinitions()
            finishImport(withContext(ioDispatcher + NonCancellable) { runImport(file, previous, stored, definitions) })
        } finally { importing = false }
    }

    private fun importsDefinitions() = pack == null || settings.definitionsDir.toPathOrNull()?.let { samePath(it, importDir) } == true

    /** 匯入的結果：[wrote]＝寫了幾個定義檔；[stored]＝現在存著的新金鑰（null＝沒換、或已經換回原來的）；[error]＝沒做成的原因。 */
    private class ImportOutcome(val wrote: Int, val stored: UserKeys?, val error: String?)

    /** 讀、寫檔案與金鑰的部分：不碰畫面狀態，可以在背景跑。 */
    private fun runImport(file: Path, previous: UserKeys?, storedContainer: TuneContainer?, definitions: Boolean): ImportOutcome {
        val r = try { XTunePackage.read(file) } catch (e: XTuneImportException) { return ImportOutcome(0, null, e.message ?: "import failed") }
        var saveFailed: String? = null
        var keyTouched = false
        var stored: UserKeys? = null
        fun saveKeys() = try { keyTouched = true; keyVault.save(r.keys); stored = r.keys } catch (e: Exception) { saveFailed = tr("keys.err.save", e.message); throw e }
        if (!definitions) return try { saveKeys(); ImportOutcome(0, stored, null) } catch (e: Exception) { ImportOutcome(0, stored, saveFailed) }
        // 定義檔都準備好、要換上去之前才存金鑰；換不成就把金鑰換回來，不留下新金鑰配舊定義檔
        return try {
            ImportOutcome(XTunePackage.installDefinitions(r, importDir, storedKeys = { storedContainer }, beforeSwap = ::saveKeys), stored, null)
        } catch (e: Exception) {
            val why = saveFailed ?: tr("defs.err.write", importDir.toString(), e.message)
            // 原本就沒有金鑰（或讀不到）的不刪新存的：不能把讀不到當成沒有
            if (keyTouched && previous != null) try { keyVault.save(previous); stored = null }
                catch (k: Exception) { return ImportOutcome(0, stored, tr("defs.err.write", importDir.toString(), e.message) + "\n" + tr("keys.err.save", k.message)) }
            ImportOutcome(0, stored, why)
        }
    }

    private fun finishImport(o: ImportOutcome): String? {
        o.stored?.let { keys = it; keysLoadError = null }
        o.error?.let { return it }
        if (o.wrote > 0 && !setDefinitionsDir(importDir)) return error.also { error = null }
        val prompt = keyPrompt
        keyPrompt = null
        message = if (o.wrote > 0) tr("msg.importedBoth", o.wrote) else tr("msg.importedKeys")
        // 新的金鑰與定義檔都換好了：補完金鑰接著開檔時不能還被當成匯入中
        importing = false
        prompt?.retry?.invoke()
        return null
    }

    fun forgetKeys() {
        try { keyVault.clear() } catch (e: Exception) { error = tr("keys.err.forget", e.message); return }
        keys = null
        keysLoadError = null
        keyPrompt = null
        message = tr("msg.keysForgotten")
    }

    fun setDefinitionsDir(dir: Path): Boolean {
        val p = loadPack(dir)
        if (p == null) {
            error = tr("defs.err.incomplete")
            return false
        }
        settings.definitionsDir = dir.toString()
        pack = p
        return true
    }

    // ---- 檔案 ----

    fun open(file: Path): Boolean {
        if (importing) { error = tr("import.busy"); return false }
        if (ecu != null) { error = tr("open.err.connected"); return false }
        val p = pack ?: return false
        return try {
            val o = TuneIo.open(file, p, container)
            switchTo(o, unsaved = false)
            settings.lastDir = file.parent?.toString()
            val r = report!!
            message = tr("msg.opened", file.name, o.platform.display, o.tune.file.tables.size) +
                (if (r.cellsOutOfRange > 0) tr("msg.opened.outOfRange", r.cellsOutOfRange) else "")
            tables().firstOrNull()?.tables?.firstOrNull()?.let { select(it.def.absId) }
            true
        } catch (e: KeysRequiredException) {
            // 補金鑰之後的重試：等金鑰的期間換了檔案、目前的檔案有新的修改（開檔前的未存確認已經過時）、或有更晚開始的開檔請求，就不換檔
            val before = session
            val rev = revision
            val req = openRequest
            askForKeys(file) {
                if (openRequest == req && session === before && (revision == rev || !hasChanges) && ecu == null) open(file)
                else message = tr("open.skippedChanged", file.name)
            }; false
        } catch (e: TuneOpenException) {
            error = e.message; false
        }
    }

    /** 直接連 ECU 時產生的新調校檔（還沒存檔）當成目前的檔案。 */
    fun adoptGenerated(o: OpenedTune) {
        switchTo(o, unsaved = true)
        tables().firstOrNull()?.tables?.firstOrNull()?.let { select(it.def.absId) }
    }

    /**
     * 換成另一份調校檔（開檔、採用直接連 ECU 產生的新檔）。上一份檔案的畫面狀態都不帶過來：功能專頁是照上一份檔案的機型與表開的
     * （別的機型同一個表號常常是別的設定），一定結束；嵌入的限制、打到一半的字、選取、比較對象一起清掉。
     * 不靠之後的 [select] 來關頁——搜尋字讓清單是空的時候不會選表。
     */
    private fun switchTo(o: OpenedTune, unsaved: Boolean) {
        calItem = null
        fileEpoch++
        replaceSession(o)
        this.unsaved = unsaved
        report = o.tune.check()
        other = null; diffs = emptyMap(); diffOnly = false
        selectedTable = null; selection = null; entry = null; embeddedTables = null
        revision++
    }

    /**
     * 換掉 [session]。Tune 換了一個時（另一份檔案；離線存檔後重讀的那一份），頁的身分跟著移到新的 Tune 上：
     * 功能專頁還開著（離線存檔）的話，之後在頁上的修改照樣記成這一頁的、可以從頁上復原。
     */
    private fun replaceSession(o: OpenedTune) {
        val old = session?.tune
        session = o
        if (old !== o.tune) { old?.undoOrigin = null; o.tune.undoOrigin = pageSession }
    }

    /**
     * 延後才執行的動作（另存與比較的選檔視窗、補金鑰之後的重試）：回一個「到時候還是同一份檔案才做」的版本。
     * 這期間換了檔案（iPad 從別的 App 打開檔案是非同步進來的；選檔視窗、金鑰視窗開著時也會發生）就不做、提示——
     * 不然另存會把另一份檔案的內容存到替這一份選的檔名底下。
     */
    fun <T> forThisFile(action: (T) -> Unit): (T) -> Unit {
        val file = fileEpoch
        return { if (fileEpoch == file) action(it) else message = tr("msg.fileChanged") }
    }

    /** 現在的表格編輯器畫面的對象（[TableEditor] 每次重畫時取一份，交給它的回呼）。[embedded]＝嵌在功能專頁裡的那一個。 */
    fun editorView(table: Int, embedded: Boolean = false) = EditorView(fileEpoch, pageSession, table, embedded)

    /**
     * [view] 畫的還是現在的對象：同一份檔案、同一次開著的功能專頁（或都不是功能專頁）、選著的還是那張表，而且那個表格編輯器還在畫面上——
     * 嵌的要還掛著、那張表還是它那幾張之一（[embeddedTables]；同一頁切到沒有嵌的編輯器的分頁就不是了）；一般的要沒有嵌的編輯器在。
     */
    fun shows(view: EditorView): Boolean = view.file == fileEpoch && view.page === pageSession && view.table == selectedTable &&
        (if (view.embedded) embeddedTables?.contains(view.table) == true else embeddedTables == null)

    /**
     * 表格編輯器畫面上的回呼都經過這裡：[view]（畫面畫出來那一刻的檔案、功能專頁、表、是不是嵌的）還是現在的才執行（[shows]）。
     * 換檔、換功能專頁、換分頁、換表發生在兩次重畫之間時，畫面上還是上一個對象的按鈕與格子，那時收到的事件不是對現在的對象做的——
     * 不執行、提示再做一次。入口本身（[apply]、[commitEntry]、全讀全寫…）用的是「現在選著的表」，不知道事件是哪一個畫面送來的，所以在這裡擋。
     */
    fun from(view: EditorView, block: () -> Unit) {
        if (!shows(view)) { message = tr("msg.viewChanged"); return }
        block()
    }

    /**
     * 直接連 ECU 產生的新檔沒做成（整份讀回沒完成、備份沒存成、中途換了 ECU 或斷線）：把它收掉，回到沒有開檔的狀態。
     * 它的表值還是版型的，不是這台 ECU 的——留在編輯器裡會被當成讀出來的調校另存，或下次連線時被「把檔案寫進 ECU」。
     * 只收 [generated] 這一份、而且它還沒存過；已經換了別的檔案就不動。
     */
    fun dropGenerated(generated: Tune) {
        if (session?.tune !== generated || !unsaved) return
        calItem = null
        fileEpoch++
        generated.undoOrigin = null
        session = null
        unsaved = false
        report = null
        other = null; diffs = emptyMap(); diffOnly = false
        selectedTable = null; selection = null; entry = null; embeddedTables = null
        revision++
    }

    /**
     * 另存到 [dest] 會不會**取代一個已經存在的別的檔案**：是的話畫面要先問過使用者（[save] 本身不問）。
     * 有些系統的選檔視窗自己不問要不要取代（Linux 上 AWT 退回的 X11 選檔視窗），選到既有的調校檔會直接被蓋掉、沒有備份。
     * 存回目前這個檔案不算（那是一般的儲存，會留 .bak）；還沒存過的新檔也不算（[save] 只建新檔，已存在就不存）。
     */
    fun replacesAnotherFile(dest: Path): Boolean {
        val o = session ?: return false
        return !unsaved && !samePath(dest, o.path) && dest.exists()
    }

    /** 目前內容的檢查報告重算一次（直接連 ECU 產生的新檔填進 ECU 的值之後：之前的報告是照版型算的）。 */
    fun recheck() { report = session?.tune?.check() }

    /** 金鑰（存新調校檔時加密用）；沒有就是 null。 */
    val tuneContainer: TuneContainer? get() = container

    /**
     * 存檔。覆蓋原檔前，先留一份 `.bak`（只留第一次的）。存完重新讀回，確認內容和記憶體裡一致。
     * [createOnly]＝這個位置只能建立新檔（iPad 另存）。還沒存過的新檔（直接連 ECU 產生的）第一次存檔也一樣——不管存回預設位置還是另存到別處：
     * 桌面的另存視窗不一定會問要不要取代（Linux 的備用選檔視窗不問），選到既有的調校檔不能直接蓋掉。
     * 只建立新檔時，最後一步用不覆寫的原子操作發布：已經有同名檔案（包括寫入期間別的程式剛建立的）就不存，請使用者另存。
     * 補金鑰後的重試沿用同一個條件。
     */
    fun save(target: Path? = null, createOnly: Boolean = false): Boolean {
        if (editingFrozen) return false
        val o = session ?: return false
        val dest = target ?: o.path
        val fresh = createOnly || unsaved
        return try {
            if (!fresh && dest.exists() && samePath(dest, o.path)) {
                val bak = (dest.toString() + ".bak").toPath()
                if (!bak.exists()) fs.copy(dest, bak)
            }
            // 另存：副檔名 .xml 不加密；原檔有加密就照樣加密；原檔沒加密時，有金鑰才加密。
            val encrypted = if (target == null) o.encrypted else dest.extension.lowercase() != "xml" && (o.encrypted || keys != null)
            if (o.project != null || dest.extension.lowercase() == "xbx") {
                // .xbx：調校檔放回專案、改過的表記進修改紀錄（每張表一筆，含每格改前改後）；不會把專案蓋成一般調校檔
                val entries = o.tune.modifiedTables.map { id ->
                    linkedMapOf<String, Any?>("kind" to "edit", "by" to "XenoBrex", "table" to id, "name" to o.tune.definition(id)?.name,
                        "cells" to xb.container.XbxProject.changedCells(o.tune.file.tables[id]?.rows, o.tune.rows(id)))
                }
                TuneIo.saveProject(o, dest, o.project, entries, encrypted, container = container, noReplace = fresh)
            } else TuneIo.save(o, dest, encrypted, container = container, noReplace = fresh)
            val again = TuneIo.open(dest, pack!!, container)
            val diff = TuneCompare.compare(o.tune, again.tune)
            if (diff.isNotEmpty()) {
                error = tr("save.err.verify", diff.size, dest.toString())
                return false
            }
            val keep = selectedTable
            val sel = selection
            // 連線中保留 Tune 本體，LiveTuning 才會繼續讀到編輯器後續的改動；
            // 檔案基準換成剛存好的內容，「回到檔案內容」才不會把舊值排進 ECU。
            if (ecu != null) o.tune.rebase(again.tune.file)
            replaceSession(if (ecu != null) OpenedTune(o.tune, again.path, again.encrypted, again.platform, again.labels, again.project) else again)
            unsaved = false
            report = session!!.tune.check()
            recompare()
            selectedTable = keep; selection = sel
            revision++
            message = tr("msg.saved", dest.name)
            true
        } catch (e: KeysRequiredException) {
            // 補金鑰之後的重試：這期間換了檔案就不存（不然會把另一份檔案存到替這一份選的位置）
            val retry = forThisFile<Unit> { save(target, createOnly) }
            askForKeys(o.path) { retry(Unit) }; false
        } catch (e: TargetExistsException) {
            error = tr("save.err.exists", dest.name); false
        } catch (e: Exception) {
            error = tr("save.err", e.message); false
        }
    }

    fun openOther(file: Path): Boolean {
        val p = pack ?: return false
        val s = session ?: return false
        return try {
            val o = TuneIo.open(file, p, container)
            if (o.platform != s.platform) {
                error = tr("compare.err.platform", s.platform.display, o.platform.display)
                return false
            }
            other = o
            recompare()
            diffOnly = true
            message = tr("msg.comparing", file.name, diffs.size)
            revision++
            true
        } catch (e: KeysRequiredException) {
            val retry = forThisFile<Unit> { openOther(file) }
            askForKeys(file) { retry(Unit) }; false
        } catch (e: TuneOpenException) {
            error = e.message; false
        }
    }

    fun closeOther() { other = null; diffs = emptyMap(); diffOnly = false; revision++ }

    private fun recompare() {
        val s = session ?: return
        val o = other ?: return
        diffs = TuneCompare.compare(s.tune, o.tune).associateBy { it.absId }
    }

    // ---- 清單 ----

    fun title(def: TableDef): String = session?.labels?.shortName(def.absId, lang) ?: def.name

    fun level(def: TableDef): Int? = tune?.level(def)

    /** 左邊清單：依群組排好、依等級與搜尋字過濾。 */
    fun tables(): List<GroupEntry> {
        val s = session ?: return emptyList()
        return xb.tune.TableList.groups(s.tune, s.labels, lang, showAll, query) { d -> !diffOnly || d.absId in diffs }
    }

    /** 這份檔案的機型 node：連著 ECU 也一樣用檔案類型判斷（XB 只接受同類型的 ECU）。 */
    val featureNode: Int? get() = session?.tune?.file?.mapType?.let { xb.tune.CalItems.nodeOfMapType(it) }

    /** 這份檔案的機型的功能選單項目（照 XTune 的順序）；沒有檔案、認不出機型是空的。 */
    private fun menu(): List<xb.tune.CalItems.Item> {
        val t = tune ?: return emptyList()
        val node = featureNode ?: return emptyList()
        return xb.tune.CalItems.items(node, t.file.modelId, t.file.tableId.trim())
    }

    /** 功能選單：照 XTune 的順序；每項只留調校包裡有、讀得到的表。 */
    fun featureItems(): List<Pair<xb.tune.CalItems.Item, List<Int>>> {
        val t = tune ?: return emptyList()
        val node = featureNode ?: return emptyList()
        // 表要是那一頁以為的那一張（[xb.tune.CalTableNames]：SxS 同號常常是別的設定）；不是就不列在那一項底下
        return menu().map { item ->
            item to item.tables.filter { id -> t.definition(id) != null && t.rows(id) != null && xb.tune.CalTableNames.matches(item.page, node, id, t.definition(id)?.name) }
        }
    }

    /**
     * 功能選單的一項能不能點。[usable]＝[featureItems] 給這一項的表。油圖頁（直接選表）看有沒有能用的表；其他頁一律問開頁條件
     * （[calUsable]：頁本身必要的表、表名、要不要連線）——不能因為它列的表裡剛好有一張在，就繞過開頁條件。
     */
    fun featureReady(item: xb.tune.CalItems.Item, usable: List<Int>): Boolean = if (item.page.grid) usable.isNotEmpty() else calUsable(item)

    /** 功能專頁在這份檔案／這台 ECU 上能不能開（命令頁要連 ECU）。 */
    fun calUsable(item: xb.tune.CalItems.Item): Boolean {
        val t = tune ?: return false
        val node = featureNode ?: return false
        // 調校檔裡有、而且是這一頁以為的那一張表（同 xb-calui 的 CalHost.usable）
        fun has(id: Int) = t.definition(id) != null && t.rows(id) != null && xb.tune.CalTableNames.matches(item.page, node, id, t.definition(id)?.name)
        val online = ecu is EcuPhase.Live
        // 頁本身要的表（回火頁照平台的開關表、連表名一起看…）：跟頁面用同一條規則（xb-calui 的 pageTables）
        return xb.calui.pageTables(item.page, node, online, ::has) { t.definition(it)?.name } ?: when (item.page) {
            xb.tune.CalItems.Page.IdleAdj, xb.tune.CalItems.Page.TpsLearn, xb.tune.CalItems.Page.RgbLed -> online
            // 清除學習值：要連著 ECU，而且兩張學習表都在（清完要重讀它們；同 xb-calui 的 usable）
            xb.tune.CalItems.Page.ClearLearn -> online && xb.tune.CalItems.CLEAR_LEARN_TABLES.all(::has)
            else -> item.tables.any(::has)
        }
    }

    /**
     * 選表。明確選表（表格清單、搜尋、比較清單；[keepPage]＝false）就是要看那張表：離開功能專頁——除非嵌的表格編輯器正顯示著、
     * 而且這張表是它那幾張之一（[embeddedTables]），那就留在頁上、在頁內換過去。
     * [keepPage]＝true 是功能專頁裡嵌的表格編輯器自己在選（[CalPanel] 的宿主、嵌入時的上一張／下一張）：功能專頁留著——
     * 頁內分頁用的表不一定列在選單那一項底下（自動調校頁的 AFR 表、燃油表，超級自動調校的每缸修正表）。
     */
    fun select(absId: Int, keepPage: Boolean = false) {
        // 先判斷要不要離開功能專頁（在「同一張表」的早退之前）。明確選表（表格清單、搜尋、比較清單）就是要看那張表：離開功能專頁，
        // 除非嵌的表格編輯器正顯示著、而且這張表是它那幾張之一（那就在頁內換過去）。頁內自己的選表帶 keepPage
        if (!keepPage && embeddedTables?.contains(absId) != true) calItem = null
        if (selectedTable == absId) return
        entry = null
        selectedTable = absId
        selection = Selection(SelTarget.Body, 0, 0, 0, 0)
        loadStep(absId)
    }

    // ---- 編輯 ----

    private fun done(r: EditResult, what: String, absId: Int? = null) {
        when (r) {
            is EditResult.Done -> {
                if (r.changed > 0 && absId != null) ecuControl.edited(absId)
                message = if (r.changed == 0) tr("msg.edit.none", what) else tr("msg.edit.changed", what, r.changed)
                recompare()
                revision++
            }
            is EditResult.Refused -> message = tr("msg.edit.refused", what, r.reason)
        }
    }

    /**
     * 功能專頁裡嵌的表格編輯器正顯示著時，它能動的表（[CalPanel] 的宿主在畫嵌的編輯器時設、離開時清掉；沒有嵌的編輯器是 null）。
     * 共用的表格編輯器（[TableEditor]）在這期間只能改這幾張表——**用實際會改的那張表判斷**：油圖的動態軸改的是軸的來源表
     * （表 1 的轉速軸是另一張表，別的油圖也用它），不在這一頁的清單裡就不能從這裡改。上一張／下一張也只在這幾張表之間。
     */
    var embeddedTables: List<Int>? by mutableStateOf(null)

    /**
     * 共用的表格編輯器（[TableEditor]）現在不能改 [absId]（提示到表格清單去改）。功能專頁開著時，它只能改嵌的表格編輯器正顯示的那幾張表
     * （[embeddedTables]）；這個分頁沒有嵌的表格編輯器（null）就一張都不能改——那時畫面上沒有表格編輯器，頁上的控制項走的是功能專頁自己的宿主
     * （[CalPanel]），不經過這裡的入口。所有改表的入口都經過 [liveLocked]，一起擋。
     */
    private fun offPage(absId: Int): Boolean {
        val allowed = embeddedTables
        if (allowed == null && calItem == null) return false
        if (allowed != null && absId in allowed) return false
        message = tr("msg.notOnThisPage")
        return true
    }

    /** 現在的選取要改的是哪一張表：表身是選著的表；軸是軸的來源表（固定軸沒有來源表，回選著的表）。 */
    private fun editTarget(): Int? {
        val t = tune ?: return selectedTable
        val def = selectedTable?.let { t.definition(it) } ?: return selectedTable
        val sel = selection ?: return def.absId
        if (sel.target == SelTarget.Body) return def.absId
        val lookup = if (sel.target == SelTarget.AxisX) t.axisX(def) else t.axisY(def)
        return (lookup as? AxisLookup.Found)?.axis?.sourceTable ?: def.absId
    }

    /**
     * 即時調校鎖著的表（清除學習值之後等重讀、或正在全寫，[xb.link.LiveTuning.editLocked]）：編輯器不讓改，
     * 否則改的值不會送、重讀後又被蓋掉，或全寫讀回一致就被當成已同步。[absId] 為 null＝任何一張鎖著（復原不知道會動到哪張）。
     * 一定要在改 [tune] **之前**、用實際會改的那張表檢查（軸改的是來源表）。
     */
    private fun liveLocked(absId: Int?): Boolean {
        if (absId != null && offPage(absId)) return true
        val live = (ecu as? EcuPhase.Live)?.live ?: return false
        val locked = live.editLocked(absId)
        if (locked) message = tr("msg.tableLocked")
        return locked
    }

    fun apply(op: Op) {
        if (editingFrozen || liveLocked(selectedTable)) return
        val t = tune ?: return
        val def = selectedTable?.let { t.definition(it) } ?: return
        val sel = selection ?: run { message = tr("msg.selectFirst"); return }
        val stepOp = op == Op.StepUp || op == Op.StepDown
        val v = if (stepOp) stepText.trim().toDoubleOrNull()?.takeIf { it > 0 } else operand.trim().toDoubleOrNull()
        val needsValue = op != Op.Linear && op != Op.Smooth
        if (needsValue && v == null) { message = tr(if (stepOp) "msg.stepNaN" else "msg.operandNaN"); return }
        val label = when (op) {
            Op.StepUp -> tr("op.add", stepText); Op.StepDown -> tr("op.sub", stepText)
            Op.Add -> tr("op.add", operand); Op.Subtract -> tr("op.sub", operand); Op.Multiply -> tr("op.mul", operand); Op.Divide -> tr("op.div", operand)
            Op.Set -> tr("op.set", operand); Op.Linear -> "LINEAR"; Op.Smooth -> "SMOOTH"
        }
        val adj = when (op) {
            Op.Add -> AdjustOp.Add to v!!
            Op.Subtract -> AdjustOp.Add to -v!!
            Op.StepUp -> AdjustOp.Add to v!!
            Op.StepDown -> AdjustOp.Add to -v!!
            Op.Multiply -> AdjustOp.Multiply to v!!
            Op.Divide -> AdjustOp.Divide to v!!
            Op.Set -> AdjustOp.Set to v!!
            else -> null
        }
        if (sel.target == SelTarget.Body) {
            val cells = sel.cells()
            done(when (op) {
                Op.Linear -> t.linear(def.absId, cells)
                Op.Smooth -> t.smooth(def.absId, cells)
                else -> t.adjust(def.absId, cells, adj!!.first, adj.second)
            }, label, def.absId)
            return
        }
        // 軸：改的是另一張表的第 0 列，改完整理成遞增
        val lookup = if (sel.target == SelTarget.AxisX) t.axisX(def) else t.axisY(def)
        val axis = (lookup as? AxisLookup.Found)?.axis
        val src = axis?.sourceTable ?: run { message = tr("msg.axisFixed"); return }
        if (adj == null) { message = tr("msg.axisNotFor", label); return }
        // 改的是來源表：鎖要看那張
        if (liveLocked(src)) return
        val cols = (sel.left..sel.right).toList()
        val users = t.axisUsers(src).size
        done(t.editAxis(src, axis.values.size, cols, adj.first, adj.second), tr("op.onAxis", label, users), src)
    }

    fun typeChar(ch: Char) {
        // 選著軸的時候要改的是軸的來源表：從這裡就擋（不等打完數字才說不行）
        if (editingFrozen || liveLocked(selectedTable) || editTarget()?.let { offPage(it) } == true) return
        val cur = entry ?: ""
        if (cur.length >= 12) return
        if (ch == '-' && cur.isNotEmpty()) return
        if (ch == '.' && cur.contains('.')) return
        entry = cur + ch
    }

    fun backspace() { entry = entry?.dropLast(1) }

    /** 把打的數字放進選取的格子（選了一片就整片都設成這個值）。回傳是否成功。 */
    fun commitEntry(): Boolean {
        if (editingFrozen || liveLocked(selectedTable)) { entry = null; return false }
        val text = entry ?: return true
        entry = null
        if (text.isEmpty()) return true
        val v = text.toDoubleOrNull() ?: run { message = tr("msg.notNumber", text); return false }
        val t = tune ?: return false
        val def = selectedTable?.let { t.definition(it) } ?: return false
        val sel = selection ?: return false
        if (sel.target == SelTarget.Body) {
            done(t.setValues(def.absId, sel.cells().associateWith { v }), tr("op.set", text), def.absId)
        } else {
            val lookup = if (sel.target == SelTarget.AxisX) t.axisX(def) else t.axisY(def)
            val axis = (lookup as? AxisLookup.Found)?.axis
            val src = axis?.sourceTable ?: run { message = tr("msg.axisFixed"); return false }
            if (liveLocked(src)) return false
            done(t.editAxis(src, axis.values.size, (sel.left..sel.right).toList(), AdjustOp.Set, v), tr("op.onAxis", tr("op.set", text), t.axisUsers(src).size), src)
        }
        return true
    }

    /** 選取的格子轉成文字：欄用 Tab、列用換行分隔，可以貼進試算表。 */
    fun copyText(): String? {
        val t = tune ?: return null
        val def = selectedTable?.let { t.definition(it) } ?: return null
        val sel = selection?.takeIf { it.target == SelTarget.Body } ?: return null
        val rows = t.rows(def.absId) ?: return null
        val text = (sel.top..sel.bottom).joinToString("\n") { r -> (sel.left..sel.right).joinToString("\t") { c -> cellText(def, rows[r][c]) } }
        message = tr("msg.copied", sel.count)
        return text
    }

    /**
     * 貼上：文字裡是 Tab／逗號／空白分隔的數字。
     * 只有一個數字時填滿選取範圍；否則從選取的左上角開始放，超出表的部分略過。
     */
    fun pasteText(text: String) {
        if (editingFrozen || liveLocked(selectedTable)) return
        val t = tune ?: return
        val def = selectedTable?.let { t.definition(it) } ?: return
        val sel = selection?.takeIf { it.target == SelTarget.Body } ?: run { message = tr("msg.pasteWhere"); return }
        val block = text.lines().filter { it.isNotBlank() }.map { line ->
            line.trim().split('\t', ',', ' ').filter { it.isNotBlank() }.map { it.toDoubleOrNull() }
        }
        if (block.isEmpty() || block.any { row -> row.any { it == null } }) { message = tr("msg.pasteNaN"); return }
        val nx = minOf(t.effectiveColumns(def), def.storedColumns)
        val ny = minOf(t.effectiveRows(def), def.storedRows)
        val values = HashMap<Cell, Double>()
        if (block.size == 1 && block[0].size == 1) {
            for (c in sel.cells()) values[c] = block[0][0]!!
        } else {
            for ((dr, row) in block.withIndex()) for ((dc, v) in row.withIndex()) {
                val r = sel.top + dr
                val c = sel.left + dc
                if (r < ny && c < nx) values[Cell(r, c)] = v!!
            }
        }
        done(t.setValues(def.absId, values), tr("op.paste"), def.absId)
    }

    fun setRaw(absId: Int, cell: Cell, raw: Long, what: String) {
        if (editingFrozen || liveLocked(absId)) return
        val t = tune ?: return
        done(t.setRaw(absId, cell, raw), what, absId)
    }

    /**
     * 位元選項：只改 [cell] 的第 [bit] 位。其他位元取**現在**編輯器上的值（不用畫面重組時捕捉的舊值，連點兩個位元不會互蓋）。
     * 即時調校中，ECU 被直寫改了、還沒重讀到的表鎖著（[liveLocked]），編輯器上的值就是 ECU 上的值。
     */
    fun setBit(absId: Int, cell: Cell, bit: Int, on: Boolean, what: String) {
        if (editingFrozen || liveLocked(absId)) return
        val t = tune ?: return
        val cur = t.rows(absId)?.getOrNull(cell.row)?.getOrNull(cell.col) ?: return
        val m = 1L shl bit
        done(t.setRaw(absId, cell, if (on) cur or m else cur and m.inv()), what, absId)
    }

    fun undo() {
        if (editingFrozen || liveLocked(null)) return
        val t = tune ?: return
        // 功能專頁開著（不管這個分頁有沒有嵌的表格編輯器）：只復原這一頁自己的操作（頁上的控制項、嵌的表格編輯器）留下的紀錄——
        // 照紀錄的來源認（[pageSession]），不照先後、不照筆數。進來之前在別處改的、進來之後背景同步或全讀從 ECU 換進來的，
        // 都不是這一頁的修改：從這裡復原會把那張表改回去、即時調校中送進 ECU
        val page = pageSession
        val target = if (page != null) t.undoTargetFor(page) else t.undoTarget
        if (target == null) { message = tr(if (page != null && t.canUndo) "msg.undoNotThisPage" else "msg.nothingToUndo"); return }
        // 嵌的表格編輯器顯示著：要復原的不是它那幾張表（同一頁別的分頁改的）就不在這個分頁復原
        if (embeddedTables?.contains(target) == false) { message = tr("msg.notOnThisPage"); return }
        contentReplaced(target)
        val id = (if (page != null) t.undo(page) else t.undo()) ?: return
        recompare(); revision++
        ecuControl.edited(id)
        message = tr("msg.undone", t.definition(id)?.let(::title) ?: id)
    }

    fun revertTable() {
        if (editingFrozen || liveLocked(selectedTable)) return
        val t = tune ?: return
        val id = selectedTable ?: return
        if (!t.isModified(id)) { message = tr("msg.notModified"); return }
        contentReplaced(id)
        t.revert(id); recompare(); revision++
        ecuControl.edited(id)
        message = tr("msg.reverted")
    }

    /** 選取的格子（或整張表）改用比較對象的值。 */
    fun takeFromOther(wholeTable: Boolean) {
        if (editingFrozen || liveLocked(selectedTable)) return
        val t = tune ?: return
        val o = other ?: return
        val id = selectedTable ?: return
        val sel = selection
        if (!wholeTable && (sel == null || sel.target != SelTarget.Body)) { message = tr("msg.selectFirst"); return }
        contentReplaced(id)
        done(t.copyFrom(o.tune, id, if (wholeTable) null else sel!!.cells()), if (wholeTable) tr("op.takeTable") else tr("op.takeCells"), id)
    }

    /**
     * 有還沒存到磁碟的內容：表值改過，或這份檔案是直接連 ECU 產生、還沒存過的（讀回的值就算跟版型一模一樣，這份檔案也還不在磁碟上——
     * 「儲存」要能按、換檔與關程式前要問）。
     */
    val hasChanges: Boolean get() = unsaved || tune?.hasChanges == true

    fun diffKind(absId: Int): DiffKind? = diffs[absId]?.kind
}

/** 跟 java.lang.Math.round(float) 一樣：加 0.5 再取下限。 */
internal fun roundHalfUp(v: Float): Int = kotlin.math.floor(v.toDouble() + 0.5).toInt()
