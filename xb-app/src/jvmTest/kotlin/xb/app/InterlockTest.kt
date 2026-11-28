package xb.app

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import rx.protocol.EcuPlatform
import xb.calui.CalHost
import xb.calui.D1
import xb.calui.Interlock
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import xb.calui.PageMsg
import xb.calui.editValues
import xb.calui.unreadable
import xb.calui.usable
import xb.link.LiveTuning
import xb.tune.CalItems
import xb.tune.Definitions
import xb.tune.ScaleData
import xb.tune.Tune
import xb.tune.TuneFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** 功能互斥（xb-calui Interlock）與功能頁能不能開；合成的表與宿主，不連裝置。 */
class InterlockTest {
    private fun offs(p: EcuPlatform, id: Int) = Interlock.conflicts(p.node, id, 1L)!!.first

    /** 超級自動調校只在 Super XX（1500）與 SxS（1580）；Super X Pro 的 1500 是別的設定，開寬域閉迴路不能動它。 */
    @Test fun wideBandOnlyTurnsOffProAtWhereItExists() {
        assertTrue(1500 in offs(EcuPlatform.SUPER_XX, 1059))
        assertTrue(1580 in offs(EcuPlatform.SXS, 1059))
        assertFalse(1500 in offs(EcuPlatform.SXS, 1059))
        for (p in listOf(EcuPlatform.SUPER_X_PRO_RZR, EcuPlatform.SUPER_X_PRO_CYL4, EcuPlatform.MINI_X, EcuPlatform.SUPER_X)) {
            assertFalse(1500 in offs(p, 1059), "$p")
            assertEquals(listOf(60, 14), offs(p, 1059), "$p")
        }
    }

    @Test fun table1500IsNotProAtOnSuperXPro() {
        assertEquals(null, Interlock.conflicts(EcuPlatform.SUPER_X_PRO_RZR.node, 1500, 1L))
        // Super XX 的怠速音效另有兩張獨立的開關表（1571、1572）
        assertEquals(listOf(60, 1059, 1571, 1572), Interlock.conflicts(EcuPlatform.SUPER_XX.node, 1500, 1L)!!.first)
        assertEquals(listOf(60, 1059, 1605, 1606), Interlock.conflicts(EcuPlatform.SXS.node, 1580, 1L)!!.first)
    }

    private fun tune(values: Map<Int, Long>, names: Map<Int, String> = emptyMap()): Tune {
        fun tab(id: Int) = """<Tab name="${names[id] ?: "T$id"}" absid="$id"><Tinf>$id,0,0,1,0,0,0,0,255,0,1,1,0,_,_,Others,0,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_</Tinf><Ver c_version="7" status="En"/></Tab>"""
        val defs = Definitions.parse("<ECUControlFile><Parameters>${values.keys.joinToString("") { tab(it) }}</Parameters></ECUControlFile>")
        val file = TuneFile.parse("""<AMC_File><MAP_Type>AMX</MAP_Type><V_Code>1</V_Code><C_Code>7</C_Code><A_Code>1</A_Code><Table_ID>00_00_10_01</Table_ID><LastSaveTime/><CarNote/><IO_Config/><TableValue>${values.entries.joinToString("") { (id, v) -> """<Table name="T$id" absid="$id">$v</Table>""" }}</TableValue></AMC_File>""")
        return Tune(defs, ScaleData("t", emptyMap()), file)
    }

    private class Host(
        override val tune: Tune,
        override val node: Int,
        override val online: Boolean,
        private val unreadable: Set<Int> = emptySet(),
    ) : CalHost {
        val written = ArrayList<Int>()
        val reads = ArrayList<Int>()
        val refreshes = ArrayList<Int>()
        /** 嵌的表格編輯器每次被叫到時拿到的表。 */
        val editors = java.util.Collections.synchronizedList(ArrayList<List<Int>>())
        var statuses: Map<Int, LiveTuning.TableState> = emptyMap()
        override val cCode: Int? = 7
        override val fwCode: Int? = null
        override val lang = "en-US"
        override val revision = 0
        override fun has(absId: Int) = absId !in unreadable && tune.rows(absId) != null
        override fun writable(absId: Int) = has(absId)
        override fun status(absId: Int): LiveTuning.TableState? = statuses[absId]
        override fun held(absId: Int) = false
        override fun edited(absId: Int) {}
        override suspend fun readTables(ids: List<Int>): String? { reads += ids; return null }
        override suspend fun refreshTables(ids: List<Int>): String? { refreshes += ids; return null }
        override suspend fun writeTables(ids: List<Int>): String? { written += ids; return null }
        override suspend fun writeSwitch(id: Int, mask: Long?): CalHost.SwitchWrite { written += id; return CalHost.SwitchWrite(null) }
        override suspend fun command(index: Int, sub: Int, value: Long, bytes: Int): String? = "no"
        override suspend fun commandThenRead(index: Int, sub: Int, value: Long, bytes: Int, ids: List<Int>, settleMs: Long) = LiveTuning.CommandRead.notSent("no")
        override suspend fun readObject(index: Int, sub: Int): Result<ByteArray> = Result.failure(IllegalStateException())
        override suspend fun raw(canId: Int, data: ByteArray, reply: Int?, count: Int, timeoutMs: Long, match: (ByteArray) -> Boolean): Result<List<ByteArray>> = Result.failure(IllegalStateException())
        override fun watch(vars: List<Int>) {}
        override fun live(varId: Int): Double? = null
        override fun varLabel(varId: Int) = ""
        override fun tableTitle(absId: Int) = "T$absId"
        @Composable override fun TableEditor(ids: List<Int>, modifier: Modifier) { editors += ids }
    }

    /** 幾張單格表的記憶體 ECU。 */
    private class Bank(values: Map<Int, Long>) : rx.protocol.SdoPort {
        val v = java.util.concurrent.ConcurrentHashMap(values)
        val log = java.util.Collections.synchronizedList(ArrayList<String>())
        /** 寫入被 ECU 拒絕的表。 */
        var refuse = emptySet<Int>()
        override suspend fun read(index: Int, sub: Int, block: Boolean): ByteArray = byteArrayOf(v.getValue(index - xb.link.EcuSync.TABLE_BASE).toByte())
        override suspend fun write(index: Int, sub: Int, data: ByteArray) {
            val id = index - xb.link.EcuSync.TABLE_BASE
            if (id in refuse) throw rx.protocol.SdoAbortException(rx.protocol.Sdo.Abort(index, sub, 0x06010002L))
            v[id] = data[0].toLong() and 0xFF
            log += "$id=${v[id]}"
        }
    }

    /** 連著 ECU 的宿主：真的 [LiveTuning]（帶互斥規則）接在記憶體 ECU 上，功能頁的開關走的就是 App 裡那條路。 */
    private class LiveHost(override val tune: Tune, override val node: Int, val ecu: Bank, scope: CoroutineScope, private val unreadable: Set<Int> = emptySet()) : CalHost {
        val live = LiveTuning(ecu, tune, xb.link.Snapshot(xb.link.EcuIdentity(1, 1, 7, 1, "synthetic"), ecu.v.keys.sorted().map { id ->
            val def = tune.definition(id)!!
            if (id in unreadable) xb.link.TableRead.Failed(def, "synthetic") else xb.link.TableRead.Ok(def, listOf(longArrayOf(ecu.v.getValue(id))))
        }), scope, debounceMs = 10_000, verifyMs = 10_000, interlocks = xb.link.Interlocks.ofNode(node))
        override val cCode: Int? = 7
        override val fwCode: Int? = null
        override val lang = "en-US"
        override val online = true
        override val revision = 0
        override fun has(absId: Int) = absId !in unreadable && tune.rows(absId) != null
        override fun writable(absId: Int) = has(absId) && live.writable(absId)
        override fun status(absId: Int): LiveTuning.TableState? = live.states.value[absId]
        override fun held(absId: Int) = absId in live.held.value
        override fun edited(absId: Int) = live.onEdited(absId)
        override suspend fun readTables(ids: List<Int>): String? = ids.mapNotNull { live.readTable(it).exceptionOrNull()?.message }.firstOrNull()
        override suspend fun refreshTables(ids: List<Int>): String? = ids.firstNotNullOfOrNull { live.refresh(it) }
        override suspend fun writeTables(ids: List<Int>): String? {
            for (id in ids) when (val st = live.writeTable(id)) { LiveTuning.TableState.Synced -> Unit; else -> return "T$id: $st" }
            return null
        }
        override suspend fun writeSwitch(id: Int, mask: Long?): CalHost.SwitchWrite = when (val st = live.writeTable(id, revertBlocked = true, revertMask = mask)) {
            LiveTuning.TableState.Synced -> CalHost.SwitchWrite(null)
            is LiveTuning.TableState.Failed -> CalHost.SwitchWrite("T$id: $st", st.reason.takeIf { it.startsWith(LiveTuning.INTERLOCK) }?.removePrefix(LiveTuning.INTERLOCK))
            else -> CalHost.SwitchWrite("T$id: $st")
        }
        override suspend fun command(index: Int, sub: Int, value: Long, bytes: Int): String? = "no"
        override suspend fun commandThenRead(index: Int, sub: Int, value: Long, bytes: Int, ids: List<Int>, settleMs: Long) = LiveTuning.CommandRead.notSent("no")
        override suspend fun readObject(index: Int, sub: Int): Result<ByteArray> = Result.failure(IllegalStateException())
        override suspend fun raw(canId: Int, data: ByteArray, reply: Int?, count: Int, timeoutMs: Long, match: (ByteArray) -> Boolean): Result<List<ByteArray>> = Result.failure(IllegalStateException())
        override fun watch(vars: List<Int>) {}
        override fun live(varId: Int): Double? = null
        override fun varLabel(varId: Int) = ""
        override fun tableTitle(absId: Int) = "T$absId"
        @Composable override fun TableEditor(ids: List<Int>, modifier: Modifier) {}
    }

    /**
     * 線上、自動調校 14 在調校檔裡有、但這次連線讀不到：開寬域閉迴路時確認不了 14 關著，不能開——
     * 一張表都沒寫，編輯器換回 ECU 上的值（不留著「開」等下次再送），留言說明。
     */
    @Test fun unreadableActiveConflictBlocksTheSwitch() = runBlocking {
        val v = mapOf(1059 to 0L, 60 to 0L, 14 to 1L, 42 to 0L)
        val t = tune(v); val ecu = Bank(v)
        val host = LiveHost(t, EcuPlatform.MINI_X.node, ecu, this, unreadable = setOf(14))
        try {
            val msg = PageMsg()
            Interlock.set(host, D1(host, 1059), 1, msg, this)
            withTimeout(5_000) { while (msg.text == null) delay(10) }
            assertTrue(ecu.log.isEmpty(), "${ecu.log}")
            assertEquals(0L, ecu.v[1059])
            assertEquals(0L, t.rows(1059)!![0][0], "寬域閉迴路不能開")
            assertTrue("T14" in msg.text!!, msg.text)
            assertFalse(host.live.hasUnsent())
        } finally { host.live.close() }
    }

    /**
     * 功能頁開 AT：衝突的功能由即時調校在寫進 ECU 的那一刻關掉（不靠功能頁先讀、先看畫面上的狀態）。
     * 表 42 上使用者還沒送的 bit 0 先送出、保留；bit 2／4 清掉；1059 在 ECU 上開著（編輯器不知道）也關掉；最後才開 AT，顯示 XTune 那句提示。
     */
    @Test fun turningAtOnKeepsUnsentEditsOnConflictTables() = runBlocking {
        val v = mapOf(14 to 0L, 1059 to 0L, 60 to 0L, 42 to 0x14L)
        val t = tune(v); val ecu = Bank(v)
        val host = LiveHost(t, EcuPlatform.MINI_X.node, ecu, this)
        try {
            D1(host, 42).setBit(0, true)
            withTimeout(5_000) { while (host.live.states.value[42] != LiveTuning.TableState.Pending) delay(10) }
            ecu.v[1059] = 1
            val msg = PageMsg()
            Interlock.set(host, D1(host, 14), 1, msg, this)
            withTimeout(5_000) { while (msg.text == null) delay(10) }
            assertEquals(xb.calui.CalText.get("SynOff_AT_Related", "en-US"), msg.text)
            assertEquals(listOf("42=21", "1059=0", "42=1", "14=1"), ecu.log.toList())
            assertEquals(0x01L, t.rows(42)!![0][0], "#42 的 bit 0 還在")
            assertEquals(0L, t.rows(1059)!![0][0])
            assertEquals(1L, t.rows(14)!![0][0])
            assertFalse(host.live.hasUnsent())
        } finally { host.live.close() }
    }

    /** 沒連 ECU（編輯檔案）：衝突的開關在編輯器裡一起關掉。 */
    @Test fun offlineTheConflictsAreTurnedOffInTheEditor() {
        val t = tune(mapOf(14 to 0L, 1059 to 1L, 60 to 1L, 42 to 0x15L))
        val host = Host(t, EcuPlatform.MINI_X.node, online = false)
        val msg = PageMsg()
        Interlock.set(host, D1(host, 14), 1, msg, CoroutineScope(Dispatchers.Default))
        assertEquals(1L, t.rows(14)!![0][0])
        assertEquals(0L, t.rows(1059)!![0][0]); assertEquals(0L, t.rows(60)!![0][0])
        assertEquals(0x01L, t.rows(42)!![0][0])
        assertEquals(xb.calui.CalText.get("SynOff_AT_Related", "en-US"), msg.text)
    }

    /** 燈效頁沒有表（0x689 訊框）：X2 平台連著 ECU 就能開，沒連就不行。 */
    @Test fun rgbLightingIsUsableOnConnectedX2() {
        val t = tune(mapOf(14 to 0L))
        for (p in listOf(EcuPlatform.MINI_XX, EcuPlatform.SUPER_XX, EcuPlatform.SXS)) {
            val item = CalItems.items(p.node).first { it.page == CalItems.Page.RgbLed }
            assertTrue(Host(t, p.node, online = true).usable(item), "$p")
            assertFalse(Host(t, p.node, online = false).usable(item), "$p offline")
        }
    }

    /**
     * X2 世代的回火頁：怠速音效的開關是獨立的表（Super XX 1571）。從功能頁打開它，ECU 上開著的自動調校先關掉，顯示 XTune 那句提示；
     * 反過來開超級自動調校（1500），開著的 1571 先關掉。
     */
    @Test fun x2IdleSoundSwitchAndAutoTuneExcludeEachOtherOnThePage() = runBlocking {
        val v = mapOf(14 to 1L, 1500 to 0L, 1059 to 0L, 60 to 0L, 42 to 0L, 1571 to 0L, 1572 to 0L)
        val t = tune(v); val ecu = Bank(v)
        val host = LiveHost(t, EcuPlatform.SUPER_XX.node, ecu, this)
        try {
            var msg = PageMsg()
            Interlock.set(host, D1(host, 1571), 1, msg, this)
            withTimeout(5_000) { while (msg.text == null) delay(10) }
            assertEquals(xb.calui.CalText.get("SynOff_IdleLoop_Related", "en-US"), msg.text)
            assertEquals(listOf("14=0", "1571=1"), ecu.log.toList())
            assertEquals(0L, t.rows(14)!![0][0]); assertEquals(1L, t.rows(1571)!![0][0])
            ecu.log.clear(); msg = PageMsg()
            Interlock.set(host, D1(host, 1500), 1, msg, this)
            withTimeout(5_000) { while (msg.text == null) delay(10) }
            assertEquals(xb.calui.CalText.get("SynOff_ProAT_Related", "en-US"), msg.text)
            assertEquals(listOf("1571=0", "1500=1"), ecu.log.toList())
            assertEquals(0L, t.rows(1571)!![0][0]); assertEquals(1L, t.rows(1500)!![0][0])
            assertFalse(host.live.hasUnsent())
        } finally { host.live.close() }
    }

    /** 沒連 ECU（編輯檔案）時 X2 世代的獨立開關也一起關：Super XX 開 1500，檔案裡的 1571／1572 寫 0。 */
    @Test fun offlineTheX2IdleSoundSwitchesAreTurnedOffInTheEditor() {
        val t = tune(mapOf(14 to 0L, 1500 to 0L, 1059 to 1L, 60 to 0L, 42 to 0x04L, 1571 to 1L, 1572 to 1L))
        val host = Host(t, EcuPlatform.SUPER_XX.node, online = false)
        Interlock.set(host, D1(host, 1500), 1, PageMsg(), CoroutineScope(Dispatchers.Default))
        assertEquals(1L, t.rows(1500)!![0][0])
        assertEquals(0L, t.rows(1059)!![0][0]); assertEquals(0L, t.rows(1571)!![0][0]); assertEquals(0L, t.rows(1572)!![0][0])
        assertEquals(0x00L, t.rows(42)!![0][0])
    }

    /**
     * 功能頁的互斥開關沒開成：只把這個開關換回 ECU 上的值，同一張表其他還沒送的修改留著。表 42 的 bit 0 還在等停手，
     * 再開 bit 2（怠速音效），ECU 拒絕關自動調校——bit 2 換回去、留言說明，bit 0 之後照常送出。之前是整張全讀，bit 0 一起不見。
     */
    @Test fun aBlockedPageSwitchKeepsTheOtherUnsentBitsOfItsTable() = runBlocking {
        val v = mapOf(14 to 1L, 1059 to 0L, 60 to 0L, 42 to 0x00L)
        val t = tune(v); val ecu = Bank(v).apply { refuse = setOf(14) }
        val host = LiveHost(t, EcuPlatform.MINI_X.node, ecu, this)
        try {
            D1(host, 42).setBit(0, true)
            withTimeout(5_000) { while (host.live.states.value[42] != LiveTuning.TableState.Pending) delay(10) }
            val msg = PageMsg()
            Interlock.set(host, D1(host, 42), 1L shl 2, msg, this, mask = 1L shl 2)
            withTimeout(5_000) { while (msg.text == null) delay(10) }
            assertTrue("T14" in msg.text!!, msg.text)
            assertEquals(0x01L, t.rows(42)!![0][0], "bit 2 換回去，bit 0 還在")
            assertTrue(ecu.log.isEmpty(), "${ecu.log}")
            host.live.flushAll()
            assertEquals(listOf("42=1"), ecu.log.toList())
            assertEquals(0x01L, ecu.v[42]); assertEquals(1L, ecu.v[14])
        } finally { host.live.close() }
    }

    /**
     * 回火頁要的是這個平台自己的開關表（連表名一起看）。SxS 的 1569 是皮帶溫度的表：不能因為有 1569 就開這一頁
     * （之前 X2 世代一律用 1569–1573，在 SxS 上會把開關寫進皮帶溫度、爆震的表）；SxS 自己的是 1603。
     */
    @Test fun theBackfirePageNeedsThePlatformsOwnOptionTables() {
        fun item(p: EcuPlatform) = CalItems.items(p.node).first { it.page == CalItems.Page.Backfire }
        val x2 = tune(mapOf(1569 to 0L), names = mapOf(1569 to "D1BackFireOpen_Option"))
        assertTrue(Host(x2, EcuPlatform.MINI_XX.node, online = true).usable(item(EcuPlatform.MINI_XX)))
        assertTrue(Host(x2, EcuPlatform.SUPER_XX.node, online = true).usable(item(EcuPlatform.SUPER_XX)))
        // 同號但不是那張表（控制檔對不上）：不開
        assertFalse(Host(tune(mapOf(1569 to 0L), names = mapOf(1569 to "D2T_Belt_Lin")), EcuPlatform.MINI_XX.node, online = true).usable(item(EcuPlatform.MINI_XX)))
        val belt = tune(mapOf(1569 to 0L, 42 to 0L), names = mapOf(1569 to "D2T_Belt_Lin", 42 to "D1BackFire_Option"))
        assertFalse(Host(belt, EcuPlatform.SXS.node, online = true).usable(item(EcuPlatform.SXS)), "SxS 的 1569 不是回火開關")
        assertFalse(Host(x2, EcuPlatform.SXS.node, online = true).usable(item(EcuPlatform.SXS)), "SxS 不看 1569")
        val sxs = tune(mapOf(1603 to 0L, 1569 to 0L), names = mapOf(1603 to "D1BackFireOpen_Option", 1569 to "D2T_Belt_Lin"))
        assertTrue(Host(sxs, EcuPlatform.SXS.node, online = true).usable(item(EcuPlatform.SXS)))
        assertTrue(Host(tune(mapOf(42 to 0L)), EcuPlatform.MINI_X.node, online = true).usable(item(EcuPlatform.MINI_X)))
        assertFalse(Host(tune(mapOf(14 to 0L)), EcuPlatform.MINI_X.node, online = true).usable(item(EcuPlatform.MINI_X)))
    }

    // ---- 第 30 輪（Sol 第 29 輪）----

    /**
     * 功能頁的位元開關只管自己那一個位元。表 42 的 bit 4 是先前從表格編輯器打開、互斥沒過留著的修改；從回火頁再開 bit 2，互斥又沒過：
     * 只有 bit 2 換回去，bit 4 還在（之前兩個位元一起被換回 0，表格編輯器那筆修改不見了）。
     */
    @Test fun aBlockedPageBitLeavesAnotherEditsBitOfTheSameCellAlone() = runBlocking {
        val v = mapOf(14 to 1L, 1059 to 0L, 60 to 0L, 42 to 0x00L)
        val t = tune(v); val ecu = Bank(v).apply { refuse = setOf(14) }
        val host = LiveHost(t, EcuPlatform.MINI_X.node, ecu, this)
        try {
            D1(host, 42).setBit(4, true)
            assertTrue(host.live.flushAll()[42] is LiveTuning.TableState.Failed)
            assertEquals(0x10L, t.rows(42)!![0][0])
            val msg = PageMsg()
            Interlock.set(host, D1(host, 42), 1L shl 2, msg, this, mask = 1L shl 2)
            withTimeout(5_000) { while (msg.text == null) delay(10) }
            assertTrue("T14" in msg.text!!, msg.text)
            assertEquals(0x10L, t.rows(42)!![0][0], "bit 2 換回去，bit 4 還在")
            assertTrue(host.live.hasUnsent())
            assertTrue(ecu.log.isEmpty(), "${ecu.log}")
        } finally { host.live.close() }
    }

    /**
     * XB 的功能選單（AppState.calUsable）跟頁面（CalHost.usable）看同一條規則：回火頁要這個平台自己的開關表、連表名一起看。
     * 之前選單自己寫「有 42 或 1569」：SxS 只有皮帶溫度的 1569 也能開頁；反過來只帶正確的 1603 卻開不了。
     */
    @Test fun theXbMenuUsesThePagesRuleForTheBackfirePage() {
        fun usable(mapType: String, platform: String, tables: Map<Int, String>): Boolean {
            val dir = java.nio.file.Files.createTempDirectory("xb-menu-test").toFile()
            try {
                val defs = java.io.File(dir, "defs").apply { mkdirs() }
                val tabs = tables.entries.joinToString("") { (id, name) ->
                    """<Tab name="$name" absid="$id"><Tinf>$id,0,0,1,0,0,0,0,255,0,1,1,0,_,_,Others,0,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_</Tinf><Ver c_version="7" status="En"><Model name="Synthetic" mid="10">1</Model></Ver></Tab>"""
                }
                java.io.File(defs, "ControlFile_$platform.xml").writeText("<ECUControlFile><Parameters>$tabs</Parameters></ECUControlFile>")
                java.io.File(defs, "ScaleData.xml").writeText("<ScaleData/>")
                val rows = tables.entries.joinToString("") { (id, name) -> "<Table name=\"$name\" absid=\"$id\">0</Table>" }
                val file = java.io.File(dir, "synthetic.xml")
                file.writeText("<AMC_File><MAP_Type>$mapType</MAP_Type><V_Code>1</V_Code><C_Code>7</C_Code><A_Code>1</A_Code><Table_ID>00_00_10_01</Table_ID><LastSaveTime/><CarNote/><IO_Config/><TableValue>$rows</TableValue></AMC_File>")
                val state = AppState(Settings(java.io.File(dir, "settings.properties")), defs, java.io.File(dir, "no-keys"))
                state.logToFile = false
                assertTrue(state.open(file), state.error)
                val node = state.featureNode!!
                return state.calUsable(CalItems.items(node).first { it.page == CalItems.Page.Backfire })
            } finally { dir.deleteRecursively() }
        }
        assertTrue(usable("SXS", "SXS", mapOf(1603 to "D1BackFireOpen_Option")), "SxS 自己的開關表")
        assertFalse(usable("SXS", "SXS", mapOf(1569 to "D2T_Belt_Lin", 42 to "D1BackFire_Option")), "SxS 的 1569 是皮帶溫度的表")
        assertTrue(usable("AMX2", "X2", mapOf(1569 to "D1BackFireOpen_Option")))
        assertFalse(usable("AMX2", "X2", mapOf(1569 to "D2T_Belt_Lin", 42 to "D1BackFire_Option")), "同號但表名對不上")
        assertTrue(usable("AMX", "S3", mapOf(42 to "D1BackFire_Option")))
        assertFalse(usable("AMX", "S3", mapOf(14 to "D1Auto_Tune")))
    }

    /**
     * 開不了的項目，原因是「調校包裡有、這次連線沒讀到」時要講得出是哪幾張表（選單用它說明，不是只把項目灰掉）。
     * 開得了、沒連 ECU、調校包裡根本沒有那張表：回空的。
     */
    @Test fun aPageThatCannotOpenBecauseItsTablesWereNotReadSaysWhich() {
        val fan = CalItems.items(EcuPlatform.MINI_X.node).first { it.key == "CalItem_Fan" }
        val t = tune(mapOf(28 to 0L, 14 to 0L))
        val lost = Host(t, EcuPlatform.MINI_X.node, online = true, unreadable = setOf(28))
        assertFalse(lost.usable(fan)); assertEquals(listOf(28), lost.unreadable(fan))
        assertTrue(Host(t, EcuPlatform.MINI_X.node, online = true).unreadable(fan).isEmpty(), "開得了")
        assertTrue(Host(t, EcuPlatform.MINI_X.node, online = false, unreadable = setOf(28)).unreadable(fan).isEmpty(), "沒連 ECU")
        assertTrue(Host(tune(mapOf(14 to 0L)), EcuPlatform.MINI_X.node, online = true).unreadable(fan).isEmpty(), "調校包裡沒有")
        // 頁本身要的表（回火頁沒有列表）：照平台的開關表
        val sxs = tune(mapOf(1603 to 0L), names = mapOf(1603 to "D1BackFireOpen_Option"))
        val backfire = CalItems.items(EcuPlatform.SXS.node).first { it.page == CalItems.Page.Backfire }
        assertEquals(listOf(1603), Host(sxs, EcuPlatform.SXS.node, online = true, unreadable = setOf(1603)).unreadable(backfire))
        val mini = tune(mapOf(42 to 0L))
        val backfireMini = CalItems.items(EcuPlatform.MINI_X.node).first { it.page == CalItems.Page.Backfire }
        assertEquals(listOf(42), Host(mini, EcuPlatform.MINI_X.node, online = true, unreadable = setOf(42)).unreadable(backfireMini))
    }

    // ---- 第 31 輪（Sol 第 30 輪）----

    /**
     * 功能專頁照表號找表，表號是照 Mini X／Super X、X2 世代排的；別的平台同號常常是別的設定。
     * 在那些平台上要表名對得上才算是「這一頁以為的那張表」（[xb.tune.CalTableNames]）。
     */
    @Test fun aPageOnlyUsesATableThatIsTheOneItMeans() {
        val sxs = EcuPlatform.SXS.node
        fun m(page: CalItems.Page, node: Int, id: Int, name: String?) = xb.tune.CalTableNames.matches(page, node, id, name)
        // eBoost（X2 那一頁）在 SxS：1230 同名；1418、1391、1567 是暖車最高引擎溫度、快排 ADC 下限、風扇的進氣溫度門檻
        assertTrue(m(CalItems.Page.EBoostX2, sxs, 1230, "D1MGU_eBoost_Option"))
        assertFalse(m(CalItems.Page.EBoostX2, sxs, 1418, "D1Warmup_MaxTEng"))
        assertFalse(m(CalItems.Page.EBoostX2, sxs, 1391, "D1QuickShiftAD_LoLim"))
        assertFalse(m(CalItems.Page.EBoostX2, sxs, 1567, "D1Fan_On_T_Air"))
        assertTrue(m(CalItems.Page.EBoostX2, sxs, 1418, "D1MGU_eBoost_Mode"), "表名對得上就是那張表")
        // 原本對應的平台照表號（同 XTune）
        for (n in listOf(1, 2, 33, 34)) assertTrue(m(CalItems.Page.EBoostX2, n, 1418, "anything"), "$n")
        // 這個平台沒有這張表、這裡沒列的表號：不是
        assertFalse(m(CalItems.Page.EBoostX2, sxs, 1418, null)); assertFalse(m(CalItems.Page.D1, sxs, 9999, "X"))
        // 騎乘按鈕、手排檔位、eCVT 的表號在 SxS 都是別的設定
        assertFalse(m(CalItems.Page.RButton, sxs, 1388, "D1GearPositoinAD_LoLim"))
        assertFalse(m(CalItems.Page.ECvtMt, sxs, 1376, "D1GearRatio_Primary"))
        assertFalse(m(CalItems.Page.ECvtAt, sxs, 1501, "D2UTV_KnockSARetard"))
        // 同一個表號：SxS 自己的頁（爆震）照 SxS 的表
        assertTrue(m(CalItems.Page.SxsD3, sxs, 1501, "D2UTV_KnockSARetard"))
        // SxS 的回火頁、超級自動調校頁另外用的表；別的頁不能拿這些表號
        assertTrue(m(CalItems.Page.Backfire, sxs, 1603, "D1BackFireOpen_Option")); assertTrue(m(CalItems.Page.Backfire, sxs, 1608, "D1BackFireCloseFuelLv"))
        assertFalse(m(CalItems.Page.Backfire, sxs, 1569, "D2T_Belt_Lin")); assertFalse(m(CalItems.Page.D1, sxs, 1603, "D1BackFireOpen_Option"))
        assertTrue(m(CalItems.Page.AutoTunePro, sxs, 1580, "D1Auto_Tune_Pro")); assertTrue(m(CalItems.Page.AutoTunePro, sxs, 1362, "D3Cyl1_VM_Factor"))
        assertTrue(m(CalItems.Page.AutoTunePro, sxs, 159, "D3Cyl2_VM_Factor")); assertTrue(m(CalItems.Page.AutoTunePro, sxs, 14, "D1Auto_Tune"))
        assertFalse(m(CalItems.Page.AutoTunePro, sxs, 1500, "D2UTV_KnockIntegTime")); assertFalse(m(CalItems.Page.ECvtAt, sxs, 1580, "D1Auto_Tune_Pro"))
        // Super X Pro 照 S3 的表號：RZR 的 1065 是別的設定，四缸的還是自動暖車
        val rzr = EcuPlatform.SUPER_X_PRO_RZR.node; val cyl4 = EcuPlatform.SUPER_X_PRO_CYL4.node
        assertFalse(m(CalItems.Page.AutoWarmup, rzr, 1065, "D1MAPSW_Option")); assertTrue(m(CalItems.Page.AutoWarmup, cyl4, 1065, "D1Warmup_Mode"))
        assertTrue(m(CalItems.Page.D1, rzr, 20, "D1IdleDesRPMTrim")); assertFalse(m(CalItems.Page.RButton, cyl4, 1390, "D1QuickShiftAD_HiLim"))
    }

    /**
     * SxS 上開 eBoost 頁（X2 那一頁）：1230 是同一張表、可以用；1418、1391、1567 在 SxS 是別的設定——對這一頁來說就是沒有：
     * 不能改（改值一律先問可不可寫）、整張送出與互斥開關都不送。之前只核對 1230 的表名，點模式會把值寫進暖車最高引擎溫度。
     */
    @Test fun aPageCannotWriteATableThatIsSomethingElseOnThisPlatform() = runBlocking {
        val names = mapOf(1230 to "D1MGU_eBoost_Option", 1202 to "D1MGU_eBoost_Time", 1418 to "D1Warmup_MaxTEng", 1391 to "D1QuickShiftAD_LoLim", 1567 to "D1Fan_On_T_Air")
        val v = names.keys.associateWith { 0L }
        val t = tune(v, names); val ecu = Bank(v)
        val host = LiveHost(t, EcuPlatform.SXS.node, ecu, this)
        try {
            val page = xb.calui.PageHost(host, CalItems.Page.EBoostX2)
            assertTrue(page.has(1230)); assertTrue(page.writable(1230)); assertTrue(page.has(1202))
            for (id in listOf(1418, 1391, 1567)) {
                assertTrue(host.has(id), "$id：這個平台有這個表號")
                assertFalse(page.has(id), "$id"); assertFalse(page.writable(id), "$id"); assertFalse(D1(page, id).present, "$id")
                assertTrue(D1(page, id).setRaw(1) is xb.tune.EditResult.Refused, "$id")
                assertEquals(0L, t.rows(id)!![0][0], "$id")
                assertTrue(page.writeSwitch(id, null).error != null, "$id")
            }
            assertTrue(D1(page, 1230).setRaw(1) is xb.tune.EditResult.Done)
            assertEquals(null, page.writeTables(listOf(1230, 1418, 1391, 1567)))
            assertEquals(listOf("1230=1"), ecu.log.toList(), "只送了這一頁真的有的那張表")
        } finally { host.live.close() }
        // 同樣的表號在 Mini XX（表名是 eBoost 的）：就是這一頁的表
        val x2Names = mapOf(1230 to "D1MGU_eBoost_Option", 1418 to "D1MGU_eBoost_Mode", 1391 to "D1MGU_eBoost_dTPS_Level", 1567 to "D2MGU_eBoost_Torque")
        val x2 = xb.calui.PageHost(Host(tune(x2Names.keys.associateWith { 0L }, x2Names), EcuPlatform.MINI_XX.node, online = true), CalItems.Page.EBoostX2)
        for (id in x2Names.keys) { assertTrue(x2.has(id), "$id"); assertTrue(x2.writable(id), "$id") }
    }

    /**
     * 互斥要關的開關是照平台的規則找的，不經過那一頁的表名核對：SxS 上編輯檔案，從超級自動調校頁開 1580——
     * 寬域閉迴路、表 42 的怠速音效位元、SxS 自己的怠速音效開關（1605、1606）一起關；反過來從回火頁開 1605，關超級自動調校。
     */
    @Test fun offlineInterlocksClearThePlatformsOwnSwitchesFromAnyPage() {
        val sxs = EcuPlatform.SXS.node
        val names = mapOf(1580 to "D1Auto_Tune_Pro", 14 to "D1Auto_Tune", 1059 to "D1WBO2_CL_Option", 60 to "D1NBO2_CL_Option", 42 to "D1BackFire_Option",
            1605 to "D1BackFireIdlelope_Option", 1606 to "D1BackFireIdlelopePlus_Option")
        val t = tune(mapOf(1580 to 0L, 14 to 0L, 1059 to 1L, 60 to 0L, 42 to 0x05L, 1605 to 1L, 1606 to 1L), names)
        val scope = CoroutineScope(Dispatchers.Default)
        val pro = xb.calui.PageHost(Host(t, sxs, online = false), CalItems.Page.AutoTunePro)
        assertFalse(pro.has(1605), "1605 不是超級自動調校頁自己的表")
        Interlock.set(pro, D1(pro, 1580), 1, PageMsg(), scope)
        assertEquals(1L, t.rows(1580)!![0][0])
        assertEquals(0L, t.rows(1059)!![0][0]); assertEquals(0L, t.rows(1605)!![0][0]); assertEquals(0L, t.rows(1606)!![0][0])
        assertEquals(0x01L, t.rows(42)!![0][0])
        val bf = xb.calui.PageHost(Host(t, sxs, online = false), CalItems.Page.Backfire)
        assertFalse(bf.has(1580), "1580 不是回火頁自己的表")
        Interlock.set(bf, D1(bf, 1605), 1, PageMsg(), scope)
        assertEquals(1L, t.rows(1605)!![0][0]); assertEquals(0L, t.rows(1580)!![0][0])
    }

    /** 選單跟頁面看同一條規則：SxS 上，表號都在、卻全是別的設定的項目不能開；原因也不是「沒讀到」。 */
    @Test fun menusDoNotOfferPagesWhoseTablesAreSomethingElseOnThisPlatform() {
        val sxs = EcuPlatform.SXS.node
        fun item(node: Int, key: String) = CalItems.items(node).first { it.key == key }
        val gear = mapOf(1388 to "D1GearPositoinAD_LoLim", 1387 to "D1GearPositoinAD_HiLim", 1389 to "D1MalfGearPositionADTime", 1390 to "D1QuickShiftAD_HiLim")
        val t = tune(gear.keys.associateWith { 0L }, gear)
        assertFalse(Host(t, sxs, online = true).usable(item(sxs, "CalItem_RButton")))
        assertTrue(Host(t, sxs, online = true, unreadable = setOf(1388)).unreadable(item(sxs, "CalItem_RButton")).isEmpty(), "開不了的原因不是沒讀到")
        // 同樣的表號在 Mini XX：照表號，能開
        assertTrue(Host(t, EcuPlatform.MINI_XX.node, online = true).usable(item(EcuPlatform.MINI_XX.node, "CalItem_RButton")))
        // 通用頁：SxS 同號同名的表（風扇 28）照常；同號但表名對不上的不算
        assertTrue(Host(tune(mapOf(28 to 0L), mapOf(28 to "D1Fan_On_T_Eng")), sxs, online = true).usable(item(sxs, "CalItem_Fan")))
        assertFalse(Host(tune(mapOf(28 to 0L), mapOf(28 to "D1Something_Else")), sxs, online = true).usable(item(sxs, "CalItem_Fan")))
    }

    /**
     * 「沒讀到」的說明跟開頁用同一份條件。風鏡頁一定要有 1009：調校包缺 1009、只有 1133，1133 又剛好沒讀到——開不了的原因是缺 1009，
     * 不是 1133 沒讀到（重讀也開不了），不拿它當理由。兩張都在、都沒讀到：說的是必要的那一張。
     */
    @Test fun unreadTablesAreOnlyBlamedWhenReadingThemWouldOpenThePage() {
        val node = EcuPlatform.MINI_XX.node
        val shield = CalItems.items(node, tableId = "01_76_10_01").first { it.page == CalItems.Page.WindShield }
        val names = mapOf(1009 to "D1WindShield_Option", 1133 to "D1WindShield_Up_VS")
        val only1133 = tune(mapOf(1133 to 0L), names)
        assertFalse(Host(only1133, node, online = true).usable(shield))
        assertTrue(Host(only1133, node, online = true, unreadable = setOf(1133)).unreadable(shield).isEmpty())
        val both = tune(mapOf(1009 to 0L, 1133 to 0L), names)
        assertEquals(listOf(1009), Host(both, node, online = true, unreadable = setOf(1009, 1133)).unreadable(shield))
        assertTrue(Host(both, node, online = true, unreadable = setOf(1133)).unreadable(shield).isEmpty(), "必要的表讀到了：開得了")
        assertTrue(Host(both, node, online = true, unreadable = setOf(1133)).usable(shield))
        // 必要的表號在、表名卻不是那張表（同號的別的設定），又剛好沒讀到：重讀也開不了，不列它
        val backfire = CalItems.items(node).first { it.page == CalItems.Page.Backfire }
        val belt = tune(mapOf(1569 to 0L), mapOf(1569 to "D2T_Belt_Lin"))
        assertFalse(Host(belt, node, online = true).usable(backfire))
        assertTrue(Host(belt, node, online = true, unreadable = setOf(1569)).unreadable(backfire).isEmpty())
        // 清除學習值要兩張表都在：缺一張時，另一張沒讀到不是原因
        val mini = EcuPlatform.MINI_X.node
        val clear = CalItems.items(mini).first { it.page == CalItems.Page.ClearLearn }
        assertTrue(Host(tune(mapOf(80 to 0L)), mini, online = true, unreadable = setOf(80)).unreadable(clear).isEmpty())
        assertEquals(listOf(80), Host(tune(mapOf(79 to 0L, 80 to 0L)), mini, online = true, unreadable = setOf(80)).unreadable(clear))
    }

    /** 合成的定義檔與調校檔，用真的 [AppState] 開起來。[tables]：表號 → 表名。 */
    private fun <T> withState(
        mapType: String, platform: String, tables: Map<Int, String>, tableId: String = "00_00_10_01",
        /** 不是單格表的：表號 →（定義檔的欄位字串、調校檔裡的值）。 */
        shapes: Map<Int, Pair<String, String>> = emptyMap(), block: (AppState) -> T,
    ): T {
        val dir = java.nio.file.Files.createTempDirectory("xb-menu-test").toFile()
        try {
            val defs = java.io.File(dir, "defs").apply { mkdirs() }
            val tabs = tables.entries.joinToString("") { (id, name) ->
                """<Tab name="$name" absid="$id"><Tinf>${shapes[id]?.first ?: "$id,0,0,1,0,0,0,0,255,0,1,1,0,_,_,Others,0,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_"}</Tinf><Ver c_version="7" status="En"><Model name="Synthetic" mid="10">1</Model></Ver></Tab>"""
            }
            java.io.File(defs, "ControlFile_$platform.xml").writeText("<ECUControlFile><Parameters>$tabs</Parameters></ECUControlFile>")
            java.io.File(defs, "ScaleData.xml").writeText("<ScaleData/>")
            val rows = tables.entries.joinToString("") { (id, name) -> "<Table name=\"$name\" absid=\"$id\">${shapes[id]?.second ?: "0"}</Table>" }
            val file = java.io.File(dir, "synthetic.xml")
            file.writeText("<AMC_File><MAP_Type>$mapType</MAP_Type><V_Code>1</V_Code><C_Code>7</C_Code><A_Code>1</A_Code><Table_ID>$tableId</Table_ID><LastSaveTime/><CarNote/><IO_Config/><TableValue>$rows</TableValue></AMC_File>")
            val state = AppState(Settings(java.io.File(dir, "settings.properties")), defs, java.io.File(dir, "no-keys"))
            state.logToFile = false
            assertTrue(state.open(file), state.error)
            return block(state)
        } finally { dir.deleteRecursively() }
    }

    /**
     * XB 的功能選單：SxS 的檔案裡，騎乘按鈕頁的表號是檔位感知器的設定——不列在那一項底下、那一項不能點；
     * eBoost 只列同一張表的 1230。同樣的表號在 X2 的檔案（表名是那幾頁的）照常。
     */
    @Test fun theXbMenuDoesNotListTablesThatAreSomethingElseOnThisPlatform() {
        val gear = mapOf(1388 to "D1GearPositoinAD_LoLim", 1387 to "D1GearPositoinAD_HiLim", 1389 to "D1MalfGearPositionADTime", 1390 to "D1QuickShiftAD_HiLim")
        withState("SXS", "SXS", gear + mapOf(1230 to "D1MGU_eBoost_Option", 1418 to "D1Warmup_MaxTEng", 1391 to "D1QuickShiftAD_LoLim")) { state ->
            val items = state.featureItems().associate { it.first.key to it }
            val (rb, rbTables) = items.getValue("CalItem_RButton")
            assertTrue(rbTables.isEmpty(), "$rbTables"); assertFalse(state.calUsable(rb)); assertFalse(state.featureReady(rb, rbTables))
            val (eb, ebTables) = items.getValue("CalItem_eBoost")
            assertEquals(listOf(1230), ebTables); assertTrue(state.calUsable(eb))
        }
        val rbX2 = mapOf(1388 to "D1RBtn_Headlight_SW_En", 1387 to "D1RBtn_Indicator_Option", 1389 to "D1RBtn_Shift_Indicator_RPM", 1390 to "D1RBtn_Eng_Over_Heat_Temp")
        withState("AMX2", "X2", rbX2) { state ->
            val (rb, rbTables) = state.featureItems().first { it.first.key == "CalItem_RButton" }
            assertEquals(listOf(1388, 1387, 1389, 1390), rbTables); assertTrue(state.featureReady(rb, rbTables))
        }
    }

    /**
     * XB 的選單項目能不能點：不是油圖頁的一律問開頁條件。風鏡頁一定要有 1009——調校檔只有 1133 時，雖然這一項底下列得出一張表，也不能點
     * （之前列的表裡有一張在就能點進去，進去才看到缺表）。
     */
    @Test fun anXbMenuItemIsOnlyClickableWhenItsPageCanOpen() {
        withState("AMX2", "X2", mapOf(1133 to "D1WindShield_Up_VS"), tableId = "01_76_10_01") { state ->
            val (item, tables) = state.featureItems().first { it.first.page == CalItems.Page.WindShield }
            assertEquals(listOf(1133), tables)
            assertFalse(state.featureReady(item, tables))
        }
        withState("AMX2", "X2", mapOf(1009 to "D1WindShield_Option", 1133 to "D1WindShield_Up_VS"), tableId = "01_76_10_01") { state ->
            val (item, tables) = state.featureItems().first { it.first.page == CalItems.Page.WindShield }
            assertTrue(state.featureReady(item, tables))
        }
    }

    // ---- 第 32 輪（Sol 第 31 輪）----

    /**
     * 功能專頁裡嵌的表格編輯器是宿主整個 App 共用的那一個。一張表都沒有時，頁面這一層（PageHost）就說缺表，不把空清單交給宿主
     * （宿主沒有表可選時會停在別的表上：XB 是上一張選的表，ReX 之前是第 1 張——可以改、可以全寫）。有表時只交這一頁的表。
     */
    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
    @Test fun anEmbeddedEditorIsNeverHandedAnEmptyListOrATableFromOutsideThePage() {
        val sxs = EcuPlatform.SXS.node
        val names = mapOf(1514 to "D3Tb_BoostTarget", 1418 to "D1Warmup_MaxTEng", 1230 to "D1MGU_eBoost_Option")
        val host = Host(tune(names.keys.associateWith { 0L }, names), sxs, online = true)
        val boost = xb.calui.PageHost(host, CalItems.Page.SxsBoost)
        val eboost = xb.calui.PageHost(host, CalItems.Page.EBoostX2)
        androidx.compose.ui.test.runComposeUiTest {
            setContent {
                androidx.compose.runtime.CompositionLocalProvider(xb.calui.LocalCalColors provides xbCalColors()) {
                    androidx.compose.foundation.layout.Column {
                        boost.TableEditor(emptyList(), Modifier)                 // 這一頁的表沒讀到、沒帶：空的
                        eboost.TableEditor(listOf(1418), Modifier)              // 同號但不是這一頁的表：濾掉之後是空的
                        eboost.TableEditor(listOf(1230, 1418), Modifier)        // 只交這一頁的表
                    }
                }
            }
            waitForIdle()
            assertEquals(listOf(listOf(1230)), host.editors.distinct(), "宿主只拿到非空、屬於這一頁的清單")
        }
    }

    /** 嵌的表格編輯器選哪一張表、能不能復原，兩邊宿主共用的判斷：只能用清單裡的表，空的就沒有表，不退回清單以外的表。 */
    @Test fun embeddedEditorsStayWithinTheirTables() {
        assertEquals(null, xb.calui.embeddedTable(1, emptyList(), restricted = true), "空清單：沒有表（之前落到第 1 張）")
        assertEquals(1514, xb.calui.embeddedTable(1514, listOf(1514, 1515), restricted = true))
        assertEquals(1514, xb.calui.embeddedTable(1418, listOf(1514, 1515), restricted = true), "選著頁外的表：換到這一頁的第一張")
        assertEquals(1418, xb.calui.embeddedTable(1418, listOf(1514), restricted = false), "全部表：照選著的")
        assertFalse(xb.calui.embeddedShows(1418, listOf(1514))); assertFalse(xb.calui.embeddedShows(1418, emptyList())); assertFalse(xb.calui.embeddedShows(null, listOf(1514)))
        assertTrue(xb.calui.embeddedShows(1514, listOf(1514)))
        // 復原：下一步要改的表得在清單裡
        assertFalse(xb.calui.embeddedUndo(1418, listOf(1514), restricted = true)); assertFalse(xb.calui.embeddedUndo(null, listOf(1514), restricted = true))
        assertTrue(xb.calui.embeddedUndo(1514, listOf(1514), restricted = true)); assertTrue(xb.calui.embeddedUndo(1418, listOf(1514), restricted = false))
    }

    /**
     * XB：SxS 渦輪頁，調校檔沒帶目標增壓（1514），App 原本選著暖車最高溫度（1418）。切到目標增壓分頁：不能把 1418 的表格畫出來讓人改
     * （之前共用的表格編輯器照樣顯示上一張選的表）。
     */
    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
    @Test fun theXbPageDoesNotShowTheLastSelectedTableWhenItsOwnTableIsMissing() {
        withState("SXS", "SXS", mapOf(1463 to "D1Tb_BoostCLEn", 1418 to "D1Warmup_MaxTEng")) { state ->
            val item = CalItems.items(EcuPlatform.SXS.node).first { it.page == CalItems.Page.SxsBoost }
            state.select(1418); state.calItem = item
            androidx.compose.ui.test.runComposeUiTest {
                setContent { CalPanel(state, item, MemoryClipboard()) }
                onNodeWithTag("calTabNext").performClick()
                waitForIdle()
                onNodeWithTag("tableTitle").assertDoesNotExist()
                assertEquals(1418, state.selectedTable); assertEquals(item.key, state.calItem?.key)
            }
        }
    }

    /**
     * XB：自動調校頁的 AFR、Fuel 分頁嵌的是表 5、表 1／4——不在選單那一項列的表（14）裡。選到它們時功能專頁要留著
     * （之前選表時發現不是那一項的表，就把功能專頁關掉、退回一般表格）。從表格清單選別的表（不是嵌入的選表）照舊會離開功能專頁。
     */
    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
    @Test fun pickingAnEmbeddedTabsTableKeepsTheXbFeaturePageOpen() {
        val names = mapOf(14 to "D1Auto_Tune", 986 to "D1ATTableSwitch", 5 to "D3AFR", 1 to "D3Cyl1_VM", 4 to "D3TPS_VM", 28 to "D1Fan_On_T_Eng")
        withState("AMX", "S3", names) { state ->
            val item = CalItems.items(EcuPlatform.MINI_X.node).first { it.page == CalItems.Page.AutoTune }
            state.select(28); state.calItem = item
            androidx.compose.ui.test.runComposeUiTest {
                // 同 App：功能專頁開著（calItem 不是 null）才畫 CalPanel
                setContent { state.calItem?.let { CalPanel(state, it, MemoryClipboard()) } }
                onNodeWithTag("at.tab1").performClick(); waitForIdle()
                assertEquals(5, state.selectedTable); assertEquals(item.key, state.calItem?.key, "功能專頁還開著")
                onNodeWithTag("tableTitle").assertExists()
                // 嵌的表格編輯器顯示著：只能動這一頁給的表；上一張／下一張也只在這幾張之間（這個分頁只有一張）
                assertEquals(listOf(5), state.embeddedTables)
                onNodeWithTag("prevTable").assertIsNotEnabled(); onNodeWithTag("nextTable").assertIsNotEnabled()
                onNodeWithTag("at.tab2").performClick(); waitForIdle()
                assertEquals(1, state.selectedTable); assertEquals(item.key, state.calItem?.key)
                // 嵌的表格編輯器還顯示著時，從表格清單點它正顯示的那一張（在嵌入清單裡）：留在頁上
                assertEquals(listOf(1), state.embeddedTables)
                state.select(1); waitForIdle()
                assertEquals(item.key, state.calItem?.key, "點的是嵌的編輯器正顯示的表：不離開功能專頁"); assertEquals(1, state.selectedTable)
                onNodeWithTag("tableTitle").assertExists()
                // Fuel 分頁開著時，從表格清單點這一項列的表（14，不在這個分頁的嵌入清單裡）：就是要看那張表——離開功能專頁，不會被選回嵌的那一張
                state.select(14); waitForIdle()
                assertEquals(null, state.calItem); assertEquals(14, state.selectedTable)
                assertEquals(null, state.embeddedTables, "功能專頁關掉，嵌入的限制也清掉")
            }
            // 不是嵌入的選表（表格清單）：不是這一項的表就離開功能專頁
            state.select(28)
            assertEquals(null, state.calItem)
            // 嵌的表格編輯器已經不在畫面上（嵌入清單清掉了）之後，從表格清單點的剛好是嵌入頁原本選著的那一張（不是那一項列的表）：也離開
            state.calItem = item; state.select(5, keepPage = true)
            assertEquals(item.key, state.calItem?.key)
            state.select(5)
            assertEquals(null, state.calItem); assertEquals(5, state.selectedTable)
        }
    }

    /**
     * 選單的開頁條件用頁面真的在用的表。超級自動調校頁的開關是超級自動調校（SxS 1580）與寬域閉迴路（1059），選單列的 14 這一頁不用：
     * 14 沒讀到不該讓這兩項停用、也不是缺讀的原因。保養資訊走命令物件，連著就能開（不看調校表 8207）。
     */
    @Test fun menusJudgePagesByTheTablesThePagesActuallyUse() {
        val sxs = EcuPlatform.SXS.node
        val names = mapOf(14 to "D1Auto_Tune", 1580 to "D1Auto_Tune_Pro", 1059 to "D1WBO2_CL_Option")
        val t = tune(names.keys.associateWith { 0L }, names)
        for (key in listOf("CalItem_AutoTunePro", "CalItem_WBCLC")) {
            val item = CalItems.items(sxs).first { it.key == key }
            val host = Host(t, sxs, online = true, unreadable = setOf(14))
            assertTrue(host.usable(item), key); assertTrue(host.unreadable(item).isEmpty(), key)
            // 兩個開關都沒讀到：開不了，原因是它們（不是 14）
            val none = Host(t, sxs, online = true, unreadable = setOf(1580, 1059))
            assertFalse(none.usable(item), key); assertEquals(listOf(1580, 1059), none.unreadable(item), key)
        }
        val mini = EcuPlatform.MINI_X.node
        val service = CalItems.items(mini).first { it.page == CalItems.Page.Service }
        assertTrue(Host(tune(mapOf(14 to 0L)), mini, online = true).usable(service))
        assertFalse(Host(tune(mapOf(14 to 0L)), mini, online = false).usable(service))
        assertTrue(Host(tune(mapOf(14 to 0L)), mini, online = false).unreadable(service).isEmpty())
    }

    // ---- 第 33 輪（Sol 第 32 輪）----

    /**
     * XB：功能專頁裡嵌的油圖只能改那一頁給的表，**看實際會改的那張表**。油圖的動態軸改的是軸的來源表（別的油圖也用它），
     * 不在這一頁的清單裡：選了軸打數字、加減、復原都不行。表身照常；把來源表也交給這一頁才可以改。
     * 之前共用的表格編輯器照樣讓人改軸，改到的表會進即時寫入的佇列。
     */
    @Test fun anEmbeddedEditorCannotEditADynamicAxisThatBelongsToAnotherTable() {
        val shapes = mapOf(
            1 to ("1,3,0,1,0,0,Dyna-1255-RPM,0,255,0,1,1,0,_,_,Others,0,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_" to "5,6,7"),
            1255 to ("1255,3,0,1,0,0,0,0,255,0,1,1,0,_,_,Others,0,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_" to "10,20,30"))
        withState("AMX", "S3", mapOf(1 to "D3Cyl1_VM", 1255 to "D2_Scale_RPM", 14 to "D1Auto_Tune"), shapes = shapes) { state ->
            val t = state.tune!!
            fun axis0() = t.rows(1255)!![0][0]
            state.select(1)
            // 平常（表格清單）：軸可以改，改的是 1255
            state.selection = Selection(SelTarget.AxisX, 0, 0, 0, 0)
            state.entry = "11"; assertTrue(state.commitEntry()); assertEquals(11L, axis0())
            // 嵌在功能專頁裡，只給表 1
            state.embeddedTables = listOf(1)
            state.selection = Selection(SelTarget.AxisX, 0, 0, 0, 0)
            state.typeChar('9'); assertEquals(null, state.entry, "選著別張表的軸：不給打")
            state.entry = "12"; assertFalse(state.commitEntry()); assertEquals(11L, axis0())
            state.operand = "5"; state.apply(Op.Add); assertEquals(11L, axis0())
            // 表身照常
            state.selection = Selection(SelTarget.Body, 0, 0, 0, 0)
            state.entry = "9"; assertTrue(state.commitEntry()); assertEquals(9L, t.rows(1)!![0][0])
            // 復原：上一步是表 1，可以；再上一步是 1255，不在這一頁，不復原
            state.undo(); assertEquals(5L, t.rows(1)!![0][0])
            state.undo(); assertEquals(11L, axis0(), "頁外的表不在這裡復原")
            // 這一頁也給了軸的來源表：可以改
            state.embeddedTables = listOf(1, 1255)
            state.selection = Selection(SelTarget.AxisX, 0, 0, 0, 0)
            state.entry = "12"; assertTrue(state.commitEntry()); assertEquals(12L, axis0())
            state.embeddedTables = null
        }
    }

    /** 數值對話框（×、＝）按確定時要還是打開那一刻的表與選取，才套用（兩邊宿主共用的判斷）。 */
    @Test fun aValueDialogOnlyAppliesToTheTableItWasOpenedOn() {
        assertTrue(xb.calui.sameTarget(4 to "A1", 4, "A1"))
        assertFalse(xb.calui.sameTarget(4 to "A1", 1, "A1"), "表換了（分頁改給另一張表）")
        assertFalse(xb.calui.sameTarget(4 to "A1", 4, "B2"), "選取換了")
        assertFalse(xb.calui.sameTarget<String>(null, 4, "A1"), "沒有記下打開時的表")
    }

    // ---- 第 34、35 輪（Sol 第 33、34 輪）：XB 功能專頁開著時的復原、換檔、共用的表格編輯器 ----

    /** 功能專頁自己的宿主（[CalPanel] 建的同一種；沒連 ECU），包成那一頁看到的樣子。頁上的控制項都經過它改表。 */
    private fun pageHost(state: AppState, item: CalItems.Item): CalHost = xb.calui.PageHost(
        XbCalHost(state, state.tune!!, state.pageSession, null, CoroutineScope(Dispatchers.Unconfined), MemoryClipboard(),
            androidx.compose.runtime.mutableStateOf(emptyMap<Int, LiveTuning.TableState>()),
            androidx.compose.runtime.mutableStateOf(emptyMap<Int, Double>()),
            androidx.compose.runtime.mutableStateOf(emptySet<Int>())), item.page)

    private val miniNames = mapOf(14 to "D1Auto_Tune", 986 to "D1ATTableSwitch", 28 to "D1Fan_On_T_Eng", 33 to "D1VSS_Gain", 1 to "D3Cyl1_VM")
    private fun miniItem(key: String) = CalItems.items(EcuPlatform.MINI_X.node).first { it.key == key }

    /**
     * XB：功能專頁開著的期間——不管現在這個分頁有沒有嵌的表格編輯器——只能復原**這一頁自己的操作**留下的紀錄，照紀錄的來源認。
     * 進來之前在全部表改的表、進來之後背景同步從 ECU 換進來的頁外表，都不是這一頁的修改：從這裡復原會把那張表改回去、
     * 即時調校中送進 ECU（Sol 第 33 輪 B1、第 34 輪 B1）。離開功能專頁之後照常依序復原。
     */
    @Test fun aFeaturePageOnlyUndoesItsOwnEdits() {
        withState("AMX", "S3", miniNames) { state ->
            val t = state.tune!!
            fun v(id: Int) = t.rows(id)!![0][0]
            // 進功能專頁之前，在全部表改了 28
            state.select(28); state.selection = Selection(SelTarget.Body, 0, 0, 0, 0)
            state.entry = "7"; assertTrue(state.commitEntry()); assertEquals(7L, v(28))
            val item = miniItem("CalItem_AutoTune")
            state.calItem = item
            assertEquals(null, state.embeddedTables, "這個分頁沒有嵌的表格編輯器")
            state.undo(); assertEquals(7L, v(28), "進來之前改的表不能從功能專頁復原")
            // 頁上的開關（功能專頁自己的宿主改的）
            assertIs<xb.tune.EditResult.Done>(D1(pageHost(state, item), 14).setRaw(1)); assertEquals(1L, v(14))
            // 進來之後，背景同步把頁外的表 1 換成 ECU 上的值：一筆可以復原的紀錄、排在最上面，但不是這一頁的修改
            assertTrue(t.loadRows(1, listOf(longArrayOf(9)), undoable = true)); assertEquals(1, t.undoTarget)
            state.undo(); assertEquals(0L, v(14), "復原的是頁上的開關"); assertEquals(9L, v(1), "背景換進來的頁外表不動")
            state.undo(); assertEquals(9L, v(1)); assertEquals(7L, v(28)); assertTrue(t.canUndo)
            // 再設一次已經開著的同一項不算換頁：頁上的修改還是這一頁的
            D1(pageHost(state, item), 14).setRaw(1); state.calItem = item
            state.undo(); assertEquals(0L, v(14))
            // 換到另一項、或關掉再開同一項：上一次在頁上做的修改不算這一次的
            D1(pageHost(state, item), 14).setRaw(1)
            state.calItem = miniItem("CalItem_Fan"); state.undo(); assertEquals(1L, v(14), "換到另一項")
            state.calItem = null; state.calItem = item; state.undo(); assertEquals(1L, v(14), "關掉再開同一項")
            // 離開功能專頁：照常，依序復原
            state.calItem = null
            state.undo(); assertEquals(0L, v(14))
            state.undo(); assertEquals(0L, v(1))
            state.undo(); assertEquals(0L, v(28))
            assertFalse(t.canUndo)
        }
    }

    /**
     * XB：功能專頁開著、這個分頁沒有嵌的表格編輯器時，共用的表格編輯器的入口（改值、貼上、位元、開關、回到檔案內容）一張表都不能改——
     * 那時畫面上沒有表格編輯器，頁上的控制項走的是功能專頁自己的宿主。嵌的表格編輯器顯示著時只能改它那幾張，改了算這一頁的修改、可以從頁上復原。
     */
    @Test fun theSharedEditorOnlyEditsWhatAnOpenFeaturePageEmbeds() {
        withState("AMX", "S3", miniNames) { state ->
            val t = state.tune!!
            fun v(id: Int) = t.rows(id)!![0][0]
            state.select(28); state.selection = Selection(SelTarget.Body, 0, 0, 0, 0)
            state.calItem = miniItem("CalItem_AutoTune")
            state.typeChar('7'); assertEquals(null, state.entry)
            state.entry = "7"; assertFalse(state.commitEntry())
            state.operand = "5"; state.apply(Op.Add); state.apply(Op.StepUp)
            state.pasteText("3"); state.setRaw(28, xb.tune.Cell(0, 0), 9, "x"); state.setBit(28, xb.tune.Cell(0, 0), 0, true, "x")
            assertEquals(0L, v(28)); assertFalse(t.canUndo)
            // 嵌的表格編輯器顯示著（這個分頁給了表 1）：只能改表 1；改了是這一頁的修改
            state.select(1, keepPage = true); state.embeddedTables = listOf(1); state.selection = Selection(SelTarget.Body, 0, 0, 0, 0)
            state.setRaw(28, xb.tune.Cell(0, 0), 9, "x"); assertEquals(0L, v(28))
            state.entry = "4"; assertTrue(state.commitEntry()); assertEquals(4L, v(1))
            state.undo(); assertEquals(0L, v(1))
            // 關掉功能專頁：嵌入的限制一起清掉，一般的表格編輯器照常
            state.calItem = null
            assertEquals(null, state.embeddedTables)
            state.select(28); state.selection = Selection(SelTarget.Body, 0, 0, 0, 0)
            state.entry = "7"; assertTrue(state.commitEntry()); assertEquals(7L, v(28))
        }
    }

    /**
     * XB：離線存檔會換一個新的 Tune（復原紀錄是空的）。功能專頁還開著：存檔之後在頁上做的修改照樣是這一頁的、可以從頁上復原
     * （之前用筆數當界線，界線留在舊的 Tune 上，存檔後第一筆修改復原不了；Sol 第 34 輪 should-fix）。
     */
    @Test fun aPageEditAfterAnOfflineSaveCanBeUndoneOnThePage() {
        withState("AMX", "S3", miniNames) { state ->
            state.select(28); state.selection = Selection(SelTarget.Body, 0, 0, 0, 0)
            state.entry = "7"; assertTrue(state.commitEntry())
            val item = miniItem("CalItem_AutoTune")
            state.calItem = item
            val before = state.tune!!
            assertTrue(state.save(), state.error)
            val t = state.tune!!
            assertTrue(t !== before, "離線存檔換了一個 Tune"); assertEquals(item.key, state.calItem?.key, "功能專頁還開著")
            assertIs<xb.tune.EditResult.Done>(D1(pageHost(state, item), 14).setRaw(1)); assertEquals(1L, t.rows(14)!![0][0])
            state.undo(); assertEquals(0L, t.rows(14)!![0][0], "存檔之後在頁上做的修改可以從頁上復原")
        }
    }

    /**
     * XB：換了檔案（開檔、採用直接連 ECU 產生的新檔），上一份檔案的功能專頁一定結束——不靠開檔後的選表來關
     * （搜尋字讓清單是空的時候不會選表）。之前舊平台的頁會繼續畫在新檔上：SxS 的渦輪頁開著再開 Mini X 的檔，
     * 增壓開關改到的是 Mini X 的 #1463（另一個設定；Mini X 不核對表名）。還拿著舊宿主的頁面工作也改不到新檔（Sol 第 34 輪 B2）。
     */
    @Test fun openingAnotherFileClosesTheFeaturePage() {
        val dir = java.nio.file.Files.createTempDirectory("xb-switch-test").toFile()
        try {
            val defs = java.io.File(dir, "defs").apply { mkdirs() }
            fun tab(id: Int, name: String) = """<Tab name="$name" absid="$id"><Tinf>$id,0,0,1,0,0,0,0,255,0,1,1,0,_,_,Others,0,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_</Tinf><Ver c_version="7" status="En"><Model name="Synthetic" mid="10">1</Model></Ver></Tab>"""
            fun file(name: String, mapType: String, tables: Map<Int, String>) = java.io.File(dir, name).apply {
                writeText("<AMC_File><MAP_Type>$mapType</MAP_Type><V_Code>1</V_Code><C_Code>7</C_Code><A_Code>1</A_Code><Table_ID>00_00_10_01</Table_ID><LastSaveTime/><CarNote/><IO_Config/><TableValue>" +
                    tables.entries.joinToString("") { (id, n) -> "<Table name=\"$n\" absid=\"$id\">0</Table>" } + "</TableValue></AMC_File>")
            }
            val sxsTables = mapOf(1463 to "D1Tb_BoostCLEn", 1514 to "D3Tb_BoostTarget")
            val miniTables = mapOf(1463 to "D1DiagNBO2_Option", 28 to "D1Fan_On_T_Eng")
            java.io.File(defs, "ControlFile_SXS.xml").writeText("<ECUControlFile><Parameters>${sxsTables.entries.joinToString("") { tab(it.key, it.value) }}</Parameters></ECUControlFile>")
            java.io.File(defs, "ControlFile_S3.xml").writeText("<ECUControlFile><Parameters>${miniTables.entries.joinToString("") { tab(it.key, it.value) }}</Parameters></ECUControlFile>")
            java.io.File(defs, "ScaleData.xml").writeText("<ScaleData/>")
            val sxs = file("sxs.xml", "SXS", sxsTables); val mini = file("mini.xml", "AMX", miniTables)
            val state = AppState(Settings(java.io.File(dir, "settings.properties")), defs, java.io.File(dir, "no-keys"))
            state.logToFile = false
            assertTrue(state.open(sxs), state.error)
            val item = state.featureItems().first { it.first.page == CalItems.Page.SxsBoost }.first
            assertTrue(state.calUsable(item))
            state.calItem = item
            val old = state.tune!!
            val stale = pageHost(state, item)                    // 舊頁面手上的宿主
            assertTrue(stale.writable(1463))
            state.embeddedTables = listOf(1514); state.entry = "5"
            state.query = "no such table"                        // 清單是空的：開檔後不會選表
            assertTrue(state.open(mini), state.error)
            assertEquals(null, state.selectedTable, "清單是空的，沒有選表")
            assertEquals(null, state.calItem, "換了檔案：舊平台的功能專頁結束")
            assertEquals(null, state.embeddedTables); assertEquals(null, state.entry)
            // 還拿著舊宿主的頁面工作：改不到新檔案（宿主認的是它開的那一份調校檔）
            assertSame(old, stale.tune); assertFalse(stale.has(1463)); assertFalse(stale.writable(1463))
            assertIs<xb.tune.EditResult.Refused>(D1(stale, 1463).setRaw(1))
            assertEquals(0L, state.tune!!.rows(1463)!![0][0]); assertEquals(0L, old.rows(1463)!![0][0]); assertFalse(state.hasChanges)
            // 上一份檔案（別的機型）的選單項目開不起來——例如功能清單還沒重畫時點到
            state.calItem = item
            assertEquals(null, state.calItem, "不是這份檔案的選單裡的項目")
            // 採用直接連 ECU 產生的新檔也一樣
            state.query = ""
            state.calItem = miniItem("CalItem_Fan")
            state.adoptGenerated(xb.container.TuneIo.open(okio.Path.Companion.run { sxs.absolutePath.toPath() }, state.pack!!, null))
            assertEquals(null, state.calItem)
        } finally { dir.deleteRecursively() }
    }

    /**
     * XB：每一項功能專頁各有一份頁面狀態。同一種頁的兩項（兩個單值頁）在畫面上是同一個位置：換到另一項時，
     * 上一項開著的數值輸入框不能留著——留著的話，輸入的數字會套到下一項的表上。
     */
    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
    @Test fun aFeaturePagesDialogsDoNotCarryOverToAnotherItem() {
        withState("AMX", "S3", miniNames) { state ->
            state.calItem = miniItem("CalItem_Fan")
            androidx.compose.ui.test.runComposeUiTest {
                setContent { state.calItem?.let { CalPanel(state, it, MemoryClipboard()) } }
                onNodeWithTag("cal.28.inc").performClick(); waitForIdle()
                assertTrue(state.tune!!.rows(28)!![0][0] > 0L, "頁上的控制項改得到這一頁的表")
                onNodeWithTag("cal.28.value", useUnmergedTree = true).performClick(); waitForIdle()
                onNodeWithTag("calNumber").assertExists()
                state.calItem = miniItem("CalItem_SpeedGain"); waitForIdle()
                onNodeWithTag("cal.33.value", useUnmergedTree = true).assertExists()
                onNodeWithTag("calNumber").assertDoesNotExist()
                assertEquals(0L, state.tune!!.rows(33)!![0][0])
            }
        }
    }

    // ---- 第 36 輪（Sol 第 35 輪）----

    /**
     * XB：上一頁還沒收掉的工作（等 ECU 回覆的協程）手上還是上一頁的宿主。換到另一項之後它不能再改表——那時的編輯會被記成新的那一頁的修改
     * （復原紀錄的來源是「現在開著的那一頁」），新的那一頁就能復原、送出這張頁外的表（Sol 第 35 輪 B2：噴嘴校正等最後的回覆時切到風扇頁）。
     * 宿主帶著自己是哪一次開著的哪一頁，動手之前核對。
     */
    @Test fun aPreviousPagesHostCannotEditOnceAnotherPageIsOpen() {
        withState("AMX", "S3", miniNames) { state ->
            val t = state.tune!!
            val at = miniItem("CalItem_AutoTune")
            state.calItem = at
            val old = pageHost(state, at)
            assertTrue(old.writable(14)); assertTrue(old.has(14))
            state.calItem = miniItem("CalItem_Fan")             // 側欄切到風扇頁；上一頁的協程這時才恢復
            assertFalse(old.writable(14)); assertFalse(old.has(14))
            assertIs<xb.tune.EditResult.Refused>(D1(old, 14).setRaw(1))
            assertIs<xb.tune.EditResult.Refused>(old.editValues(14, mapOf(xb.tune.Cell(0, 0) to 1.0)))
            assertEquals(0L, t.rows(14)!![0][0]); assertFalse(t.canUndo, "沒有留下記在風扇頁名下的紀錄")
            state.undo(); assertEquals(0L, t.rows(14)!![0][0])
            // 關掉再開同一項也是另一次：舊宿主一樣失效，新的照常
            state.calItem = null; state.calItem = at
            assertFalse(old.writable(14))
            assertTrue(pageHost(state, at).writable(14))
        }
    }

    /**
     * XB：全部表上打到一半、還沒提交的字不帶進功能專頁（不然在頁上嵌的表格編輯器裡提交，會算成那一頁的修改；Sol 第 35 輪 should-fix）。
     * 換到另一項、關掉功能專頁也一樣清掉。沒開著功能專頁時點清單上已經選著的那張表：照舊，打到一半的字還在。
     */
    @Test fun aHalfTypedNumberDoesNotFollowIntoOrOutOfAFeaturePage() {
        withState("AMX", "S3", miniNames) { state ->
            state.select(1); state.selection = Selection(SelTarget.Body, 0, 0, 0, 0)
            state.typeChar('7'); assertEquals("7", state.entry)
            state.select(1); assertEquals("7", state.entry, "點已經選著的表：草稿還在")
            state.calItem = miniItem("CalItem_AutoTune")
            assertEquals(null, state.entry, "進功能專頁")
            state.embeddedTables = listOf(1); state.typeChar('8'); assertEquals("8", state.entry)
            state.calItem = miniItem("CalItem_Fan")
            assertEquals(null, state.entry, "換到另一項")
            state.calItem = miniItem("CalItem_AutoTune"); state.embeddedTables = listOf(1); state.typeChar('9'); assertEquals("9", state.entry)
            state.calItem = null
            assertEquals(null, state.entry, "關掉功能專頁")
            assertEquals(0L, state.tune!!.rows(1)!![0][0])
        }
    }

    /** XB：取用比較檔的值會換掉這張表的內容：對它打到一半的字作廢（對換掉之前的內容打的）。 */
    @Test fun takingTheComparedFilesValuesDropsAHalfTypedNumber() {
        withState("AMX", "S3", miniNames) { state ->
            val first = java.io.File(state.session!!.path.toString())
            val other = java.io.File(first.parentFile, "other.xml").apply { writeText(first.readText().replace("absid=\"28\">0<", "absid=\"28\">9<")) }
            assertTrue(state.openOther(okio.Path.Companion.run { other.absolutePath.toPath() }), state.error)
            state.select(28); state.selection = Selection(SelTarget.Body, 0, 0, 0, 0)
            state.typeChar('5'); assertEquals("5", state.entry)
            state.takeFromOther(wholeTable = true)
            assertEquals(9L, state.tune!!.rows(28)!![0][0]); assertEquals(null, state.entry)
        }
    }

    /**
     * XB：嵌的表格編輯器離開畫面（同一頁切到沒有嵌的編輯器的分頁），在它的格子裡打到一半的字一起作廢——不留到下次切回來、表號剛好一樣時再出現
     * （Sol 第 37 輪 should-fix）。
     */
    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
    @Test fun leavingAnEmbeddedTabDropsItsHalfTypedNumber() {
        withState("AMX", "S3", miniNames) { state ->
            state.calItem = miniItem("CalItem_AutoTune")
            androidx.compose.ui.test.runComposeUiTest {
                setContent { state.calItem?.let { CalPanel(state, it, MemoryClipboard()) } }
                onNodeWithTag("at.tab2").performClick(); waitForIdle()
                assertEquals(listOf(1), state.embeddedTables); assertEquals(1, state.selectedTable)
                state.selection = Selection(SelTarget.Body, 0, 0, 0, 0)
                state.typeChar('7'); assertEquals("7", state.entry)
                onNodeWithTag("at.tab0").performClick(); waitForIdle()
                assertEquals(null, state.embeddedTables); assertEquals(null, state.entry, "嵌的編輯器不在了，草稿也不留")
                onNodeWithTag("at.tab2").performClick(); waitForIdle()
                assertEquals(null, state.entry); assertEquals(0L, state.tune!!.rows(1)!![0][0])
            }
        }
    }

    /**
     * XB：延後才執行的動作（另存與比較的選檔視窗、補金鑰之後的重試）綁定發起時的檔案；表格編輯器畫面上的回呼綁定畫面畫出來那一刻的
     * 檔案、功能專頁與表。這期間換了（iPad 從別的 App 打開檔案是非同步進來的；換檔、換頁、換表發生在兩次重畫之間）就不執行
     * （Sol 第 35 輪 should-fix：另存會把另一份檔案存到替這一份選的檔名底下；舊畫面的按鈕會改到新檔案、新選的表）。存檔不算換檔。
     */
    @Test fun delayedActionsAndEditorCallbacksAreBoundToTheirFileAndView() {
        withState("AMX", "S3", miniNames) { state ->
            val first = java.io.File(state.session!!.path.toString())
            val second = java.io.File(first.parentFile, "second.xml").apply { writeText(first.readText()) }
            state.select(28); state.selection = Selection(SelTarget.Body, 0, 0, 0, 0)
            val ran = ArrayList<String>()
            val later = state.forThisFile<String> { ran += it }
            val view = state.editorView(28)
            var acted = 0
            state.from(view) { acted++ }; later("same file")
            assertEquals(1, acted); assertEquals(listOf("same file"), ran)
            // 存檔（離線：換了一個 Tune）不算換檔
            state.setRaw(28, xb.tune.Cell(0, 0), 3, "x"); assertTrue(state.save(), state.error)
            state.from(view) { acted++ }; later("after save")
            assertEquals(2, acted); assertEquals(2, ran.size)
            // 換表：舊畫面的回呼不執行；換回來才可以
            state.select(33); state.from(view) { acted++ }; assertEquals(2, acted, "換了表")
            state.select(28); state.from(view) { acted++ }; assertEquals(3, acted)
            // 開了功能專頁：一般表格編輯器畫面的回呼不執行；頁內嵌的編輯器是另一個畫面
            state.calItem = miniItem("CalItem_AutoTune"); state.select(28, keepPage = true); state.embeddedTables = listOf(28)
            state.from(view) { acted++ }; assertEquals(3, acted, "開了功能專頁")
            val embedded = state.editorView(28, embedded = true)
            state.from(embedded) { acted++ }; assertEquals(4, acted)
            // 同一頁切到沒有嵌的表格編輯器的分頁（嵌的那一個卸掉了）、或這個分頁嵌的是別張表：舊的回呼（例如全讀、全寫）不執行
            state.embeddedTables = null; state.from(embedded) { acted++ }; assertEquals(4, acted, "嵌的編輯器卸掉了")
            state.embeddedTables = listOf(1); state.from(embedded) { acted++ }; assertEquals(4, acted, "這個分頁嵌的是別張表")
            state.embeddedTables = listOf(28); state.from(embedded) { acted++ }; assertEquals(5, acted)
            // 換了頁也不執行
            state.calItem = miniItem("CalItem_Fan"); state.select(28, keepPage = true); state.embeddedTables = listOf(28)
            state.from(embedded) { acted++ }; assertEquals(5, acted, "換了頁")
            state.calItem = null
            state.from(view) { acted++ }; assertEquals(6, acted)
            // 換檔：延後的動作與舊畫面的回呼都不執行
            assertTrue(state.open(second), state.error)
            state.select(28)
            state.from(view) { acted++ }; later("another file")
            assertEquals(6, acted, "換了檔案"); assertEquals(2, ran.size, "換了檔案")
            assertEquals(1, 0 + listOf(state.editorView(28)).count { v -> var ok = false; state.from(v) { ok = true }; ok }, "新畫面照常")
        }
    }

    /**
     * 表格編輯器的模態框一次只顯示一個（兩邊宿主共用的判斷；ReX 的 TablesEditor 用它）。還原原廠的確認是背景準備好才出現的：
     * 那時已經有別的框開著（數值框、還原備份或停止調校的確認、選表）就排在後面，不疊在上面、也不取代它；那個框關掉才輪到它
     * （Sol 第 34 輪 should-fix）。
     */
    @Test fun onlyOneModalShowsAndAPreparedStockRestoreWaitsItsTurn() {
        fun m(picking: Boolean = false, value: Boolean = false, session: Boolean = false, stock: Boolean = false) = xb.calui.modalToShow(picking, value, session, stock)
        assertEquals(xb.calui.Modal.None, m())
        assertEquals(xb.calui.Modal.Stock, m(stock = true))
        assertEquals(xb.calui.Modal.Value, m(value = true, stock = true), "數值框開著時原廠還原準備好了：等")
        assertEquals(xb.calui.Modal.Session, m(session = true, stock = true), "還原備份／停止調校的確認開著：不被取代")
        assertEquals(xb.calui.Modal.Picker, m(picking = true, stock = true))
        assertEquals(xb.calui.Modal.Value, m(value = true)); assertEquals(xb.calui.Modal.Session, m(session = true)); assertEquals(xb.calui.Modal.Picker, m(picking = true))
    }
}
