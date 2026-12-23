package xb.app

import okio.Path.Companion.toOkioPath

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import rx.protocol.CanId
import rx.protocol.Frame
import rx.protocol.FrameParser
import xb.link.EcuLink
import xb.link.Transport
import xb.link.LiveTuning
import xb.tune.Cell
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** 自造定義、單格表與管線；不需要原廠素材，也不開網路。 */
class EcuWriteSafetyTest {
    /** [open]＝false：不開調校檔（直接連線建檔的情境）；定義檔資料夾裡有一份跟 ECU 內容相同的版型。 */
    private class Fixture(extra: Map<Int, Long> = emptyMap(), max: Map<Int, Long> = emptyMap(), open: Boolean = true, eeprom: Set<Int> = emptySet(), unpacked: Set<Int> = emptySet()) : AutoCloseable {
        val dir = Files.createTempDirectory("xb-write-test").toFile()
        val defs = File(dir, "defs").apply { mkdirs() }
        val tableValues = (linkedMapOf(1 to 10L, 1001 to 2561L, 1002 to 1L, 1016 to 7L) + extra).toSortedMap()
        val file = File(dir, "synthetic.xml")
        val state: AppState
        init {
            val tabs = tableValues.map { (id, _) ->
                """<Tab name="Synthetic$id" absid="$id"><Tinf>$id,0,0,${if (id == 1001) 4 else 1},0,0,0,0,${if (id == 1001) 4294967295 else max[id] ?: 255},0,1,1,0,_,_,${if (id in eeprom) "EEPROM" else "Others"},0,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_</Tinf><Ver c_version="7" status="${if (id in unpacked) "Test" else "En"}"><Model name="Synthetic" mid="10">1</Model></Ver></Tab>"""
            }.joinToString("")
            File(defs, "ControlFile_S3.xml").writeText("<ECUControlFile><Parameters>$tabs</Parameters></ECUControlFile>")
            File(defs, "ScaleData.xml").writeText("<ScaleData/>")
            val rows = tableValues.map { (id, v) -> "<Table name=\"Synthetic$id\" absid=\"$id\">$v</Table>" }.joinToString("")
            val xml = "<AMC_File><MAP_Type>AMX</MAP_Type><V_Code>1</V_Code><C_Code>7</C_Code><A_Code>1</A_Code><Table_ID>00_00_10_01</Table_ID><LastSaveTime/><CarNote/><IO_Config/><TableValue>$rows</TableValue></AMC_File>"
            file.writeText(xml)
            // 直接連線建檔用的版型（XTune 安裝檔裡的 Default_AMX_Template）
            File(defs, "Default_AMX_Template.xml").writeText(xml)
            state = AppState(Settings(File(dir, "settings.properties")), defs, File(dir, "no-keys"))
            state.logToFile = false
            state.ecuBackupDir = File(dir, "backups").toOkioPath()
            if (open) assertTrue(state.open(file), state.error) else state.settings.lastDir = File(dir, "new").apply { mkdirs() }.absolutePath
        }
        override fun close() { dir.deleteRecursively() }
    }

    private class Wire(values: Map<Int, Long>) : Transport {
        private val input = Channel<ByteArray>(Channel.UNLIMITED)
        val rows = values.mapKeys { it.key + 0x3000 }.mapValues { (index, value) ->
            ByteArray(if (index == 0x3000 + 1001) 4 else 1) { (value ushr (8 * it)).toByte() }
        }.toMutableMap()
        val sent = ArrayList<Frame>()
        var cCode = 7
        var unreadable: Int? = null
        /** 每次讀物件（SDO upload 請求）回覆送出之後叫一下，帶物件位址。 */
        var afterRead: (Int) -> Unit = {}
        var failAfterAmc = false
        var failAfterNextWrite = false
        var amcCompleted = false
        var writes = 0
        /** 整包寫完那一刻 ECU 收下的內容（這個測試台不解 AMC 資料：由測試給它「收下之後各表的值」）。 */
        var applyOnAmc: Map<Int, Long> = emptyMap()
        /** 整包寫完（還沒讀回驗證）那一刻叫一下。 */
        var onAmcCompleted: () -> Unit = {}
        init { reply(Frame(CanId.ecuHeartbeat(1), byteArrayOf(5))) }
        private fun reply(f: Frame) { input.trySend(f.encode()) }
        /** 這顆 ECU 的 node：SDO 只回這個 node 的。 */
        var node = 1
        /** 這條連線上出現 [node] 的心跳（換了一顆 ECU，連線沒斷）。 */
        fun heartbeat(node: Int) = reply(Frame(CanId.ecuHeartbeat(node), byteArrayOf(5)))
        /** 換成另一顆 ECU（node [n]），內容一模一樣、照樣回答：最難分辨的情形。 */
        fun swapTo(n: Int) { node = n; heartbeat(n) }
        private fun upload(f: Frame, bytes: ByteArray) {
            val data = byteArrayOf((0x43 or ((4 - bytes.size) shl 2)).toByte(), f.data[1], f.data[2], f.data[3]) + bytes + ByteArray(4 - bytes.size)
            reply(Frame(CanId.rpcReply(node), data))
        }
        /** IO 設定（直接連線建檔時會讀）。 */
        val ioConfig = byteArrayOf(0x55, 0xAA.toByte(), 1, 2)
        private val parser = FrameParser { f ->
            sent += f
            when {
                // 讀 IO 設定：{3C} → {3D,00,_,_,長度,總和}；{3E,seq} → 一個 64 bytes 的區塊（第一幀帶 4 bytes，之後每幀 6 bytes）
                f.canId == CanId.SYS && f.u8(0) == 0x3C -> {
                    val sum = ioConfig.sumOf { it.toInt() and 0xFF } and 0xFFFF
                    reply(Frame(CanId.LOGIN_REPLY, byteArrayOf(0x3D, 0, 0, 0, (ioConfig.size ushr 8).toByte(), ioConfig.size.toByte(), (sum ushr 8).toByte(), sum.toByte())))
                }
                f.canId == CanId.SYS && f.u8(0) == 0x3E -> {
                    val block = ByteArray(64).also { ioConfig.copyInto(it) }
                    reply(Frame(CanId.LOGIN_REPLY, byteArrayOf(0x3F, 1, f.data[1], 1) + block.copyOfRange(0, 4)))
                    for (n in 0 until 10) reply(Frame(CanId.LOGIN_REPLY, byteArrayOf(0x3F, (n + 2).toByte()) + block.copyOfRange(4 + n * 6, 10 + n * 6)))
                }
                f.canId == CanId.SYS && f.u8(0) == 0x88 -> reply(Frame(CanId.LOGIN_REPLY, byteArrayOf(0x89.toByte(), 0)))
                f.canId == CanId.SYS && f.u8(0) == 0x30 -> reply(Frame(CanId.LOGIN_REPLY, byteArrayOf(0x31, 0)))
                f.canId == CanId.SYS && f.u8(0) == 0x32 && f.u8(1) == 171 -> {
                    amcCompleted = true
                    for ((id, v) in applyOnAmc) rows[0x3000 + id] = ByteArray(rows.getValue(0x3000 + id).size) { (v ushr (8 * it)).toByte() }
                    onAmcCompleted()
                    reply(Frame(CanId.LOGIN_REPLY, byteArrayOf(0x33, 0, 2)))
                }
                f.canId == CanId.rpc(node) && f.u8(0) == 0x40 -> {
                    val index = f.u8(1) or (f.u8(2) shl 8); val sub = f.u8(3)
                    when {
                        index == 0x1018 -> upload(f, byteArrayOf((if (sub == 8) cCode else 1).toByte()))
                        index == 0x1008 -> upload(f, byteArrayOf('S'.code.toByte()))
                        index == unreadable || (amcCompleted && failAfterAmc) -> reply(Frame(CanId.rpcReply(node), byteArrayOf(0x80.toByte(), f.data[1], f.data[2], f.data[3], 0, 0, 2, 6)))
                        else -> upload(f, rows[index] ?: error("unexpected read: $index"))
                    }
                    afterRead(index)
                }
                f.canId == CanId.rpc(node) && f.u8(0) in setOf(0x23, 0x27, 0x2B, 0x2F) -> {
                    val index = f.u8(1) or (f.u8(2) shl 8)
                    val n = 4 - ((f.u8(0) shr 2) and 3)
                    rows[index] = f.data.copyOfRange(4, 4 + n)
                    writes++
                    if (failAfterNextWrite) { unreadable = index; failAfterNextWrite = false }
                    reply(Frame(CanId.rpcReply(node), byteArrayOf(0x60, f.data[1], f.data[2], f.data[3])))
                }
            }
        }
        override suspend fun send(bytes: ByteArray) { parser.feed(bytes) }
        /** 改密碼那一幀：交付之前就失敗（一個位元組都沒送）／交付之後停在這裡，放開後這條管線不回覆。 */
        var passwordNotDelivered = false
        var holdPassword: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        override suspend fun send(bytes: ByteArray, onDelivering: () -> Unit) {
            var f: Frame? = null
            FrameParser { f = it }.feed(bytes)
            val password = f?.let { it.canId == CanId.SYS && it.dlc == 8 && it.u8(0) == 0x88 && it.u8(1) == 1 } == true
            if (password && passwordNotDelivered) throw rx.protocol.IOException("synthetic: socket closed")
            onDelivering()
            holdPassword?.takeIf { password }?.let { it.await(); return }
            send(bytes)
        }
        override suspend fun receive(): ByteArray? = input.receiveCatching().getOrNull()
        override fun close() { input.close() }
    }

    private fun controller(f: Fixture, wire: Wire): EcuController {
        val ctrl = EcuController(f.state) { _, _, scope, log ->
            EcuLink(wire, scope, EcuLink.Timing(0, 0, 60_000, 300, 300, 300), log)
        }
        return ctrl
    }
    private suspend fun awaitReady(state: AppState) = withTimeout(5000) {
        while (state.ecu is EcuPhase.Connecting || state.ecu is EcuPhase.Reading) delay(5)
    }
    private suspend fun close(ctrl: EcuController, scope: CoroutineScope, state: AppState) {
        ctrl.disconnect(scope)
        withTimeout(5000) { while (state.ecu != null) delay(5) }
    }

    @Test fun backupFailureLeavesConnectionReadOnly() = runBlocking {
        Fixture().use { f ->
            val blocker = File(f.dir, "not-a-directory").apply { writeText("synthetic") }
            f.state.ecuBackupDir = File(blocker, "backups").toOkioPath()
            val wire = Wire(f.tableValues); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.ReadOnly>(f.state.ecu)
                assertFalse(p.link.calibrationEnabled)
                assertEquals(null, ctrl.live)
                ctrl.saveToEcu(this)
                assertEquals(0, wire.writes)
                assertTrue(wire.sent.none { it.canId == CanId.SYS && it.u8(0) == 0x30 })
            } finally { close(ctrl, this, f.state) }
        }
    }

    @Test fun incompatibleIdentityLeavesConnectionReadOnly() = runBlocking {
        Fixture().use { f ->
            val wire = Wire(f.tableValues).apply { cCode = 8 }; val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                assertFalse(assertIs<EcuPhase.ReadOnly>(f.state.ecu).link.calibrationEnabled)
                assertEquals(0, wire.writes)
                assertFalse(f.state.ecuBackupDir.exists())
            } finally { close(ctrl, this, f.state) }
        }
    }

    @Test fun incompleteReadBackNeverCreatesFallbackBackupOrEnablesWrites() = runBlocking {
        Fixture().use { f ->
            val wire = Wire(f.tableValues).apply { unreadable = 0x3001 }; val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                assertFalse(assertIs<EcuPhase.ReadOnly>(f.state.ecu).link.wholeImageEnabled)
                assertFalse(f.state.ecuBackupDir.exists())
                assertEquals(0, wire.writes)
            } finally { close(ctrl, this, f.state) }
        }
    }

    @Test fun savedLiveTuneRemainsTheEditorsWriteSource() = runBlocking {
        Fixture().use { f ->
            val wire = Wire(f.tableValues); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                p.backup.verify()
                val tune = f.state.tune!!
                f.state.setRaw(1, Cell(0, 0), 11, "synthetic")
                p.live.writeTable(1)
                assertTrue(f.state.save())
                assertSame(tune, f.state.tune)
                assertFalse(f.state.hasChanges)
                f.state.setRaw(1, Cell(0, 0), 12, "synthetic")
                p.live.writeTable(1)
                assertEquals(12, wire.rows.getValue(0x3001)[0].toInt())
                assertEquals(LiveTuning.TableState.Synced, p.live.states.value[1])
                assertTrue(f.state.hasChanges)
            } finally { close(ctrl, this, f.state) }
        }
    }

    @Test fun unreadableAmcVerificationEntersRecoveryAndDiscardsLiveCache() = runBlocking {
        Fixture().use { f ->
            val wire = Wire(f.tableValues).apply { failAfterAmc = true }; val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                ctrl.saveToEcu(this)
                assertTrue(f.state.editingFrozen)
                f.state.setRaw(1, Cell(0, 0), 99, "must be frozen")
                assertEquals(10L, f.state.tune!!.rows(1)!![0][0])
                // 寫完先等 2 秒再讀回，讀不到的表每張重試（Amc.write settleMs／readAttempts），全讀不到要比 10 秒久
                withTimeout(60_000) { while (f.state.ecu is EcuPhase.Writing) delay(5) }
                assertIs<EcuPhase.Recovery>(f.state.ecu)
                assertTrue(p.live.closed)
                assertFalse(p.link.open.value)
                assertFalse(p.link.calibrationEnabled)
                assertEquals(null, ctrl.live)
                assertEquals(null, f.state.liveValues)
            } finally { close(ctrl, this, f.state) }
        }
    }

    @Test fun restoreReadBackFailureIsNotReportedAsRestored() = runBlocking {
        Fixture().use { f ->
            val wire = Wire(f.tableValues); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                f.state.setRaw(1, Cell(0, 0), 11, "synthetic")
                p.live.writeTable(1)
                wire.failAfterNextWrite = true
                ctrl.restore(this, p.backup.file)
                withTimeout(5000) { while (f.state.ecu is EcuPhase.Writing) delay(5) }
                assertIs<EcuPhase.Recovery>(f.state.ecu)
                assertFalse(p.link.calibrationEnabled)
                assertTrue(p.live.closed)
            } finally { close(ctrl, this, f.state) }
        }
    }

    @Test fun restoreRejectsUnverifiedFileWithoutSendingWrites() = runBlocking {
        Fixture().use { f ->
            val wire = Wire(f.tableValues); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                assertIs<EcuPhase.Live>(f.state.ecu)
                val unverified = File(f.dir, "unverified.xml").apply { writeText("not the verified backup") }
                ctrl.restore(this, unverified)
                assertIs<EcuPhase.Live>(f.state.ecu)
                assertEquals(0, wire.writes)
                assertTrue(f.state.error != null)
            } finally { close(ctrl, this, f.state) }
        }
    }
    @Test fun changedIdentityIsRecheckedBeforeAmcRequest() = runBlocking {
        Fixture().use { f ->
            val wire = Wire(f.tableValues); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                assertIs<EcuPhase.Live>(f.state.ecu)
                wire.cCode = 8
                ctrl.saveToEcu(this)
                withTimeout(5000) { while (f.state.ecu is EcuPhase.Writing) delay(5) }
                assertIs<EcuPhase.Recovery>(f.state.ecu)
                assertTrue(wire.sent.none { it.canId == CanId.SYS && it.u8(0) == 0x30 })
            } finally { close(ctrl, this, f.state) }
        }
    }

    @Test fun tamperedBackupCannotEnableWholeImageWrite() = runBlocking {
        Fixture().use { f ->
            val wire = Wire(f.tableValues); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                p.backup.file.toFile().appendText("tampered")
                ctrl.saveToEcu(this)
                withTimeout(5000) { while (f.state.ecu is EcuPhase.Writing) delay(5) }
                assertIs<EcuPhase.Recovery>(f.state.ecu)
                assertFalse(p.link.calibrationEnabled)
                assertTrue(wire.sent.none { it.canId == CanId.SYS && it.u8(0) == 0x30 })
            } finally { close(ctrl, this, f.state) }
        }
    }

    @Test fun refusedTableIsNotWrittenByRestoreOrAmc() = runBlocking {
        Fixture().use { f ->
            val wire = Wire(f.tableValues); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                p.link.revokeCalibrationObject(0x3001)
                f.state.setRaw(1, Cell(0, 0), 12, "refused table edit")
                ctrl.restore(this, p.backup.file)
                withTimeout(5000) { while (f.state.ecu is EcuPhase.Writing) delay(5) }
                val restored = assertIs<EcuPhase.Live>(f.state.ecu)
                assertEquals(0, wire.writes)
                assertFalse(restored.live.writable(1))
                ctrl.saveToEcu(this)
                withTimeout(10_000) { while (f.state.ecu is EcuPhase.Writing) delay(5) }
                val saved = assertIs<EcuPhase.Live>(f.state.ecu)
                assertFalse(saved.live.writable(1))
                assertEquals(10L, f.state.tune!!.rows(1)!![0][0])
                assertEquals(0, wire.writes)
                assertTrue(wire.amcCompleted)
            } finally { close(ctrl, this, f.state) }
        }
    }

    // ---- 即時調校之外把編輯器換成 ECU 值的入口（[xb.tune.Tune.adoptRows]）與整包寫入的互斥檢查 ----

    /**
     * 即時調校中，進功能專頁之後才完成的背景重讀會替頁外的表新增一筆復原紀錄（ECU 上的值換進編輯器，可以復原）。那不是這一頁的修改：
     * 功能專頁上按復原不能把那張表換回重讀前的值、排進 ECU 寫入（用筆數當界線時，這一筆排在界線之上）。
     */
    @Test fun aBackgroundRereadAfterOpeningAFeaturePageIsNotUndoneFromThePage() = runBlocking {
        Fixture(extra = mapOf(28 to 90L)).use { f ->
            val wire = Wire(f.tableValues); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                val tune = f.state.tune!!
                // 進頁之前在全部表改了 #1，寫進 ECU
                f.state.setRaw(1, Cell(0, 0), 11, "synthetic"); p.live.writeTable(1)
                assertEquals(11, wire.rows.getValue(0x3001)[0].toInt())
                // 進「風扇」頁（沒有嵌的表格編輯器）
                f.state.calItem = xb.tune.CalItems.items(1).first { it.key == "CalItem_Fan" }
                // ECU 上的 #1 被別的路改了；背景同步把它換進編輯器——進頁之後才新增的一筆復原紀錄
                wire.rows[0x3001] = byteArrayOf(30)
                assertEquals(null, p.live.refresh(1))
                assertEquals(30L, tune.rows(1)!![0][0]); assertEquals(1, tune.undoTarget)
                val writes = wire.writes
                f.state.undo()
                delay(1500)
                assertEquals(30L, tune.rows(1)!![0][0], "頁外的表沒有被換回重讀前的值")
                assertEquals(writes, wire.writes, "沒有排進 ECU 寫入"); assertEquals(30, wire.rows.getValue(0x3001)[0].toInt())
                // 離開功能專頁之後照常可以復原（使用者自己到全部表去復原）
                f.state.calItem = null
                f.state.undo(); assertEquals(11L, tune.rows(1)!![0][0])
            } finally { close(ctrl, this, f.state) }
        }
    }

    /** 連線後「改用 ECU 的值」：那幾張表之前（離線時）的復原紀錄作廢，之後按復原不會把離線時的整張內容送進 ECU。 */
    @Test fun usingTheEcuValuesForgetsTheOfflineUndo() = runBlocking {
        Fixture().use { f ->
            f.state.setRaw(1, Cell(0, 0), 15, "offline edit")
            assertTrue(f.state.tune!!.canUndo)
            val wire = Wire(f.tableValues + (1 to 20L)); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                assertIs<EcuPhase.Differs>(f.state.ecu)
                ctrl.useEcuValues()
                assertIs<EcuPhase.Live>(f.state.ecu)
                assertEquals(20L, f.state.tune!!.rows(1)!![0][0])
                assertFalse(f.state.tune!!.canUndo)
                f.state.undo()
                delay(1500)
                assertEquals(20L, f.state.tune!!.rows(1)!![0][0])
                assertEquals(0, wire.writes)
            } finally { close(ctrl, this, f.state) }
        }
    }

    /** 還原備份之後：還原的表之前的復原紀錄作廢，按復原不會把還原前的整張內容送回 ECU。 */
    @Test fun restoringTheBackupForgetsUndoOfTheRestoredTables() = runBlocking {
        Fixture().use { f ->
            val wire = Wire(f.tableValues); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                f.state.setRaw(1, Cell(0, 0), 11, "synthetic")
                assertEquals(LiveTuning.TableState.Synced, p.live.writeTable(1))
                assertTrue(f.state.tune!!.canUndo)
                ctrl.restore(this, p.backup.file)
                withTimeout(5000) { while (f.state.ecu is EcuPhase.Writing) delay(5) }
                assertIs<EcuPhase.Live>(f.state.ecu)
                assertEquals(10, wire.rows.getValue(0x3001)[0].toInt())
                assertEquals(10L, f.state.tune!!.rows(1)!![0][0])
                assertFalse(f.state.tune!!.canUndo)
                val writes = wire.writes
                f.state.undo()
                delay(1500)
                assertEquals(10, wire.rows.getValue(0x3001)[0].toInt())
                assertEquals(writes, wire.writes)
            } finally { close(ctrl, this, f.state) }
        }
    }

    /** 整包寫入保留 ECU 現值的表（這裡是 ECU 拒絕的表）：編輯器換成 ECU 的值，那張表之前的復原紀錄作廢。 */
    @Test fun savingToTheEcuForgetsUndoOfTablesKeptAtTheEcuValue() = runBlocking {
        Fixture().use { f ->
            val wire = Wire(f.tableValues); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                p.link.revokeCalibrationObject(0x3001)
                f.state.setRaw(1, Cell(0, 0), 12, "refused table edit")
                assertTrue(f.state.tune!!.canUndo)
                ctrl.saveToEcu(this)
                withTimeout(10_000) { while (f.state.ecu is EcuPhase.Writing) delay(5) }
                assertIs<EcuPhase.Live>(f.state.ecu)
                assertTrue(wire.amcCompleted)
                assertEquals(10L, f.state.tune!!.rows(1)!![0][0])
                assertFalse(f.state.tune!!.canUndo)
            } finally { close(ctrl, this, f.state) }
        }
    }

    /**
     * 整包寫入照編輯器的內容寫、不經過即時調校的逐表互斥：剛把 AT（14）改成開、還在等停手，寬域閉迴路（1059）在 ECU 上開著——
     * 這時按「存進 ECU」不開始（什麼都沒寫、即時調校照常）。停手之後即時調校先關 1059 才開 AT，那時再存就可以。
     */
    @Test fun savingToTheEcuWillNotSwitchOnAConflictingPair() = runBlocking {
        Fixture(mapOf(14 to 0L, 1059 to 1L)).use { f ->
            val wire = Wire(f.tableValues); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                f.state.setRaw(14, Cell(0, 0), 1, "AT on in the table editor")
                ctrl.saveToEcu(this)
                assertSame(p, f.state.ecu, "整包寫入不該開始")
                assertTrue(f.state.error?.isNotBlank() == true)
                assertFalse(wire.amcCompleted)
                assertEquals(0, wire.writes)
                f.state.error = null
                // 停手後由即時調校送：先關 1059，再開 14
                withTimeout(5000) { while (wire.rows.getValue(0x3000 + 14)[0].toInt() != 1) delay(10) }
                assertEquals(0, wire.rows.getValue(0x3000 + 1059)[0].toInt())
                withTimeout(5000) { while (p.live.hasUnsent()) delay(10) }
                assertEquals(0L, f.state.tune!!.rows(1059)!![0][0])
                ctrl.saveToEcu(this)
                withTimeout(10_000) { while (f.state.ecu is EcuPhase.Writing) delay(5) }
                assertIs<EcuPhase.Live>(f.state.ecu)
                assertTrue(wire.amcCompleted)
                assertEquals(null, f.state.error)
            } finally { close(ctrl, this, f.state) }
        }
    }

    /** 一份「原廠檔」：跟目前的檔案同定義、同檔頭，只有 [values] 這幾張表不同。 */
    private fun stockOf(f: Fixture, values: Map<Int, Long>): xb.tune.Tune {
        val t = f.state.tune!!
        val rows = (f.tableValues + values).map { (id, v) -> "<Table name=\"Synthetic$id\" absid=\"$id\">$v</Table>" }.joinToString("")
        val file = xb.tune.TuneFile.parse("<AMC_File><MAP_Type>AMX</MAP_Type><V_Code>1</V_Code><C_Code>7</C_Code><A_Code>1</A_Code><Table_ID>00_00_10_01</Table_ID><LastSaveTime/><CarNote/><IO_Config/><TableValue>$rows</TableValue></AMC_File>")
        return xb.tune.Tune(t.definitions, t.scales, file, t.attachedDefinitions)
    }

    /** 功能專頁自己的宿主（[CalPanel] 建的同一種），連著 ECU；包成那一頁看到的樣子。 */
    private fun pageHost(f: Fixture, p: EcuPhase.Live, item: xb.tune.CalItems.Item, scope: CoroutineScope): xb.calui.CalHost = xb.calui.PageHost(
        XbCalHost(f.state, f.state.tune!!, f.state.pageSession, p, scope, MemoryClipboard(),
            androidx.compose.runtime.mutableStateOf(emptyMap<Int, LiveTuning.TableState>()),
            androidx.compose.runtime.mutableStateOf(emptyMap<Int, Double>()),
            androidx.compose.runtime.mutableStateOf(emptySet<Int>())), item.page)

    /**
     * 還原原廠成功之後，還原的表之前的復原紀錄作廢（同還原備份）。之前原廠值是用不作廢紀錄的方式換進編輯器的：即時調校的風扇頁上改兩次 #28、
     * 還原原廠，解凍後在頁上按復原，會把兩次修改之間的舊值套回去、送進 ECU。
     * 順便驗：換了頁之後，上一頁的宿主不能再發起讀寫（online 是 false）。
     */
    @Test fun restoringStockForgetsUndoOfTheRestoredTables() = runBlocking {
        Fixture(mapOf(28 to 90L)).use { f ->
            val wire = Wire(f.tableValues); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                val tune = f.state.tune!!
                val fan = xb.tune.CalItems.items(1).first { it.key == "CalItem_Fan" }
                f.state.calItem = fan
                val first = pageHost(f, p, fan, this)
                assertTrue(first.online); assertTrue(first.writable(28))
                // 關掉再開：上一次的宿主失效，不能再改表、不能再發起讀寫
                f.state.calItem = null; f.state.calItem = fan
                assertFalse(first.online); assertFalse(first.writable(28))
                assertIs<xb.tune.EditResult.Refused>(xb.calui.D1(first, 28).setRaw(99))
                // 風扇頁上改兩次 #28，都寫進 ECU
                val host = pageHost(f, p, fan, this)
                assertIs<xb.tune.EditResult.Done>(xb.calui.D1(host, 28).setRaw(91))
                assertIs<xb.tune.EditResult.Done>(xb.calui.D1(host, 28).setRaw(92))
                withTimeout(5000) { while (wire.rows.getValue(0x3000 + 28)[0].toInt() != 92 || p.live.hasUnsent()) delay(10) }
                assertEquals(28, tune.undoTargetFor(f.state.pageSession!!), "頁上有自己的復原紀錄")
                val stock = stockOf(f, mapOf(28 to 50L))
                wire.applyOnAmc = mapOf(28 to 50L)
                ctrl.writeStockImage(this, stock)
                withTimeout(30_000) { while (f.state.ecu is EcuPhase.Writing) delay(5) }
                assertIs<EcuPhase.Live>(f.state.ecu, "${(f.state.ecu as? EcuPhase.Recovery)?.message} ${f.state.error}")
                assertEquals(50L, tune.rows(28)!![0][0]); assertFalse(tune.hasUndo(28), "還原之前的復原紀錄作廢")
                assertEquals(fan.key, f.state.calItem?.key, "功能專頁還開著")
                val writes = wire.writes
                f.state.undo()
                delay(1500)
                assertEquals(50L, tune.rows(28)!![0][0], "沒有被換回還原前的舊值")
                assertEquals(writes, wire.writes, "沒有排進 ECU 寫入"); assertEquals(50, wire.rows.getValue(0x3000 + 28)[0].toInt())
            } finally { close(ctrl, this, f.state) }
        }
    }

    // ---- 沒開檔直接連線：用版型做的新檔 ----

    /**
     * 直接連線做出來的新檔還沒存到磁碟：就算讀回的值跟版型一模一樣（表值沒有「改過」），也要算未儲存——「儲存」能按、
     * 換檔與關程式前會問（之前只看表值有沒有改，這種情形儲存鍵是灰的、狀態列寫已儲存，開別的檔也不問，新檔就不見了）。存過之後才不算。
     */
    @Test fun aFileMadeByConnectingWithoutOneCountsAsUnsavedUntilSaved() = runBlocking {
        Fixture(open = false).use { f ->
            val wire = Wire(f.tableValues); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                assertIs<EcuPhase.Live>(f.state.ecu, "${(f.state.ecu as? EcuPhase.Failed)?.message ?: (f.state.ecu as? EcuPhase.ReadOnly)?.reason}")
                val made = f.state.session!!
                assertFalse(f.state.tune!!.hasChanges, "讀回的值跟版型一樣")
                assertTrue(f.state.hasChanges, "還沒存過的新檔算未儲存")
                assertFalse(File(made.path.toString()).exists())
                assertTrue(f.state.save(), f.state.error)
                assertTrue(File(made.path.toString()).exists()); assertFalse(f.state.hasChanges, "存過了")
            } finally { close(ctrl, this, f.state) }
        }
    }

    /**
     * 直接連線做出來的新檔，基準是讀回來的 ECU 值，不是版型：ECU 上的值跟版型不同的表不算「改過」，
     * 「回到檔案內容」不會把版型的值排進 ECU 寫入（之前基準還是版型：剛連上、什麼都沒改，按下去就把版型值送進 ECU）。
     */
    @Test fun aFileMadeByConnectingIsBasedOnWhatWasRead() = runBlocking {
        Fixture(open = false).use { f ->
            val wire = Wire(f.tableValues + (1 to 20L)); val ctrl = controller(f, wire)   // 版型的表 1 是 10，ECU 上是 20
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                assertIs<EcuPhase.Live>(f.state.ecu, "${(f.state.ecu as? EcuPhase.Failed)?.message ?: (f.state.ecu as? EcuPhase.ReadOnly)?.reason}")
                val tune = f.state.tune!!
                assertEquals(20L, tune.rows(1)!![0][0]); assertFalse(tune.isModified(1), "讀回的值就是基準"); assertFalse(tune.canUndo)
                assertTrue(f.state.hasChanges, "還沒存到磁碟")
                val writes = wire.writes
                f.state.select(1); f.state.revertTable()
                delay(1500)
                assertEquals(20L, tune.rows(1)!![0][0]); assertEquals(writes, wire.writes, "沒有把版型的值送進 ECU")
                assertEquals(20, wire.rows.getValue(0x3001)[0].toInt())
                // 之後改了再「回到檔案內容」：回到的是讀回來的值
                f.state.setRaw(1, Cell(0, 0), 25, "x"); f.state.revertTable()
                assertEquals(20L, tune.rows(1)!![0][0])
                withTimeout(5000) { while (wire.rows.getValue(0x3001)[0].toInt() != 20 || (f.state.ecu as EcuPhase.Live).live.hasUnsent()) delay(10) }
            } finally { close(ctrl, this, f.state) }
        }
    }

    /**
     * 直接連線做出來、還沒存過的新檔：第一次存檔不管存到哪裡都只建新檔。另存到一個已經存在的檔案（桌面的另存視窗不一定會問要不要取代）
     * 不能把它蓋掉；換一個不存在的位置才存得進去。存過之後的另存照平常（可以取代，交給另存視窗問）。
     */
    @Test fun theFirstSaveOfAGeneratedFileNeverReplacesAnExistingFile() = runBlocking {
        Fixture(open = false).use { f ->
            val wire = Wire(f.tableValues + (1 to 20L)); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                assertIs<EcuPhase.Live>(f.state.ecu, "${(f.state.ecu as? EcuPhase.Failed)?.message}")
                val mine = File(f.dir, "my-own-tune.amx").apply { writeText("someone's existing tune") }
                assertFalse(f.state.save(mine.toOkioPath()), "另存到既有的檔案")
                assertEquals("someone's existing tune", mine.readText(), "既有的檔案沒有被蓋掉")
                assertTrue(f.state.hasChanges, "還是沒存過"); f.state.error = null
                val fresh = File(f.dir, "fresh.amx")
                assertTrue(f.state.save(fresh.toOkioPath()), f.state.error)
                assertTrue(fresh.exists()); assertFalse(f.state.hasChanges)
                // 存過之後的另存：照平常，可以取代（要不要取代由另存視窗問）
                assertTrue(f.state.save(mine.toOkioPath()), f.state.error)
                assertTrue(mine.readText() != "someone's existing tune")
                // 檢查報告是照讀回的內容算的
                assertEquals(f.state.tune!!.check().tablesChecked, f.state.report!!.tablesChecked)
            } finally { close(ctrl, this, f.state) }
        }
    }

    /**
     * 另存要不要先問「取代嗎」：選到一個已經存在的別的檔案才要（選檔視窗不一定問過）；存回自己、存成新檔都不用。
     * 還沒存過的新檔也不問——它的存檔只建新檔，選到已經存在的檔案本來就不會存。
     */
    @Test fun saveAsAsksBeforeReplacingAnotherExistingFile() = runBlocking {
        Fixture().use { f ->
            val other = File(f.dir, "someone-elses.amx").apply { writeText("another tune") }
            assertTrue(f.state.replacesAnotherFile(other.toOkioPath()), "別的、已經存在的檔案")
            assertFalse(f.state.replacesAnotherFile(f.file.toOkioPath()), "存回自己")
            assertFalse(f.state.replacesAnotherFile(File(f.dir, "brand-new.amx").toOkioPath()), "新檔")
        }
        Fixture(open = false).use { f ->
            val wire = Wire(f.tableValues); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                assertIs<EcuPhase.Live>(f.state.ecu, "${(f.state.ecu as? EcuPhase.Failed)?.message}")
                val other = File(f.dir, "someone-elses.amx").apply { writeText("another tune") }
                assertFalse(f.state.replacesAnotherFile(other.toOkioPath()), "還沒存過的新檔：不問，存檔本身就不會取代")
                assertFalse(f.state.save(other.toOkioPath())); assertEquals("another tune", other.readText())
            } finally { close(ctrl, this, f.state) }
        }
    }

    /** 選檔視窗換成固定的回答（同 Linux 的備用選檔視窗：不問要不要取代）。 */
    private class SaveTo(private val dest: File) : FilePicker {
        override fun openTune(startDir: String?): File? = null
        override fun saveTune(startDir: String?, suggestedName: String): File = dest
        override fun chooseFolder(startDir: String?): File? = null
        override fun openPackage(startDir: String?): File? = null
    }

    /** 另存選到別的既有檔案：畫面上真的先問；取消就一個位元組都不動，按「取代」才寫進去。存成新檔不問。 */
    @OptIn(ExperimentalTestApi::class)
    @Test fun saveAsWritesOverAnotherFileOnlyAfterTheDialogIsConfirmed() {
        Fixture().use { f ->
            val other = File(f.dir, "someone-elses.xml").apply { writeText("another tune") }
            runComposeUiTest {
                setContent { App(f.state, SaveTo(other)) }
                onNodeWithTag("saveAs").performClick()
                onNodeWithTag("replaceYes").assertExists()
                assertEquals("another tune", other.readText(), "還沒確認就寫了")
                onNodeWithText(tr("common.cancel")).performClick()
                onNodeWithTag("replaceYes").assertDoesNotExist()
                assertEquals("another tune", other.readText(), "取消之後不能動到它")
                assertEquals(f.file.name, f.state.session!!.path.name)
                onNodeWithTag("saveAs").performClick()
                onNodeWithTag("replaceYes").performClick()
                waitForIdle()
                assertTrue("<AMC_File>" in other.readText(), "確認之後寫進去：${f.state.error}")
                assertEquals(other.name, f.state.session!!.path.name)
            }
        }
        Fixture().use { f ->
            val fresh = File(f.dir, "brand-new.xml")
            runComposeUiTest {
                setContent { App(f.state, SaveTo(fresh)) }
                onNodeWithTag("saveAs").performClick()
                onNodeWithTag("replaceYes").assertDoesNotExist()
                assertTrue(fresh.exists(), f.state.error)
            }
        }
    }

    /**
     * 改密碼的對話框：送出後等回覆時欄位與按鈕都鎖著；六位數字照原樣送、照原樣告訴使用者（開頭的 0 不能掉）。
     * 沒等到回覆時記下的候選密碼也是同一組六位。
     */
    @OptIn(ExperimentalTestApi::class)
    @Test fun thePasswordDialogLocksItsFieldsAndKeepsLeadingZeros() {
        Fixture().use { f ->
            val wire = Wire(f.tableValues)
            val scope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
            val link = EcuLink(wire, scope, EcuLink.Timing(0, 0, 60_000, 300, 300, 300))
            try {
                runBlocking { assertEquals("ok", link.connect(888888)) }
                f.state.ecu = EcuPhase.ReadOnly(link, "synthetic")
                val hold = kotlinx.coroutines.CompletableDeferred<Unit>(); wire.holdPassword = hold
                runComposeUiTest {
                    setContent { PasswordDialog(f.state) {} }
                    onNodeWithTag("pwNew").performTextReplacement("012345")
                    onNodeWithTag("pwRepeat").performTextReplacement("012345")
                    onNodeWithTag("pwChange").performClick()
                    waitForIdle()
                    for (tag in listOf("pwNew", "pwRepeat", "pwChange")) onNodeWithTag(tag).assertIsNotEnabled()
                    onNodeWithTag("pwResult").assertDoesNotExist()
                    hold.complete(Unit)
                    waitUntil(timeoutMillis = 10_000) { f.state.ecuControl.unconfirmedPassword != null }
                    waitForIdle()
                    onNodeWithTag("pwResult").assertTextContains("012345", substring = true)
                    assertEquals("012345", f.state.ecuControl.unconfirmedPassword)
                }
            } finally { runBlocking { link.close() }; f.state.ecu = null; scope.cancel() }
        }
    }

    /** 改密碼那一幀交付之前連線就壞了：確定沒送，不留「ECU 可能已經改成這一組」的候選密碼；設定裡存的也不動。 */
    @Test fun aPasswordChangeThatWasNeverDeliveredLeavesNoCandidate() = runBlocking {
        Fixture().use { f ->
            val wire = Wire(f.tableValues); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                assertIs<EcuPhase.Live>(f.state.ecu)
                val stored = f.state.settings.ecuPassword
                wire.passwordNotDelivered = true
                val r = ctrl.changePassword(123456)
                assertTrue(r != null && r.startsWith("not sent"), "$r")
                assertEquals(null, ctrl.unconfirmedPassword)
                assertEquals(stored, f.state.settings.ecuPassword)
                wire.passwordNotDelivered = false
                assertEquals(null, ctrl.changePassword(12345), "同一條連線上照樣可以再改")
                assertEquals("012345", f.state.settings.ecuPassword)
            } finally { close(ctrl, this, f.state) }
        }
    }

    /** 還原原廠的確認框：張數只算連線時 ECU 讀得到的表。原廠檔裡沒有定義的表（例如附掛的）、讀不到的表都不算。 */
    @Test fun theStockTuneCountIgnoresTablesTheEcuDidNotReport() = runBlocking {
        Fixture().use { f ->
            val wire = Wire(f.tableValues); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                // 1＝真的不同；3500 在原廠檔裡，但定義檔沒有它、ECU 也沒回報過
                val stock = stockOf(f, mapOf(1 to 33L, 3500 to 5L))
                assertEquals(null, f.state.tune!!.definition(3500))
                assertEquals(1, stockDiffering(f.state.tune!!, stock, p.snapshot))
                assertEquals(0, stockDiffering(f.state.tune!!, stockOf(f, mapOf(3500 to 5L)), p.snapshot))
            } finally { close(ctrl, this, f.state) }
        }
    }

    /** 直接連線但做不出新檔（這裡是版型檔讀不到）：沒有檔案可以看，收線並顯示原因，不停在沒有檔案的唯讀畫面。 */
    @Test fun connectingWithoutAFileAndWithoutATemplateFails() = runBlocking {
        Fixture(open = false).use { f ->
            assertTrue(File(f.defs, "Default_AMX_Template.xml").delete())
            val wire = Wire(f.tableValues); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                assertIs<EcuPhase.Failed>(f.state.ecu, "${f.state.ecu}")
                assertEquals(null, f.state.session); assertFalse(f.state.hasChanges)
                assertEquals(0, wire.writes)
            } finally { close(ctrl, this, f.state) }
        }
    }

    /**
     * 直接連線時整份讀回沒有完成：新檔的表值還是版型的，不是這台 ECU 的——不留在編輯器裡（留著會被另存、或下次連線時被寫進 ECU），
     * 也不停在唯讀（沒有檔案可以看）：收線、回到沒開檔的狀態、不存備份。
     */
    @Test fun aFailedFirstReadLeavesNoHalfMadeFile() = runBlocking {
        Fixture(open = false).use { f ->
            val wire = Wire(f.tableValues).apply { unreadable = 0x3001 }; val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                assertIs<EcuPhase.Failed>(f.state.ecu, "${f.state.ecu}")
                assertEquals(null, f.state.session, "沒做成的新檔不留在編輯器裡")
                assertFalse(f.state.hasChanges)
                assertTrue(File(f.dir, "backups").listFiles().isNullOrEmpty())
                assertTrue(File(f.dir, "new").listFiles().isNullOrEmpty(), "磁碟上也沒有留下檔案")
            } finally { close(ctrl, this, f.state) }
        }
    }

    /**
     * 初讀的期間這條連線上換了一顆 ECU：那份讀值不知道是哪一顆的，不能存成備份、不能拿來開始調校——直接收線（
     * 之前要到授權那一步才擋，備份已經先落盤）。這裡換在整份讀回一開始讀身分的那一筆上：讀身分的個別失敗會被吞掉，
     * 後面每一張表都在新的那一顆上讀成功、整份讀得完——只有世代分得出來。
     */
    @Test fun anEcuSwapWhileReadingTheEcuWritesNoBackup() = runBlocking {
        Fixture().use { f ->
            val wire = Wire(f.tableValues); val ctrl = controller(f, wire)
            // 換上來的那一顆內容一模一樣、照樣回答：讀得完、資料也對，只有世代分得出來
            // 0x1008（名稱）是讀身分的第一筆：第一次是連線後的相容性檢查，第二次是整份讀回的開頭
            var names = 0
            wire.afterRead = { index -> if (index == 0x1008 && ++names == 2) wire.swapTo(2) }
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                assertEquals(2, wire.node, "初讀的時候換了")
                assertIs<EcuPhase.Failed>(f.state.ecu, "${f.state.ecu}")
                val backups = File(f.dir, "backups")
                assertTrue(backups.listFiles().isNullOrEmpty(), "沒有備份落盤：${backups.listFiles()?.map { it.name }}")
            } finally { close(ctrl, this, f.state) }
        }
    }

    /**
     * 整包寫入的最後一塊收下之後換了一顆 ECU（內容剛好跟要寫的一樣、照樣回答）：寫完的整份讀回不是剛寫的那一顆的，不能拿來驗證——
     * 還原原廠不把原廠值換進編輯器、不作廢復原紀錄，進復原提示（之前讀回一致就先換進編輯器，到重建即時調校才發現授權沒了）。
     */
    @Test fun anEcuSwapAfterTheLastBlockOfAWholeImageWriteIsNotVerified() = runBlocking {
        Fixture().use { f ->
            val wire = Wire(f.tableValues); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                f.state.setRaw(1, Cell(0, 0), 12, "the user's own edit")
                withTimeout(5000) { while (wire.rows.getValue(0x3001)[0].toInt() != 12 || p.live.hasUnsent()) delay(10) }
                val stock = stockOf(f, mapOf(1 to 33L))
                wire.applyOnAmc = mapOf(1 to 33L)
                wire.onAmcCompleted = { wire.swapTo(2) }
                ctrl.writeStockImage(this, stock)
                withTimeout(30_000) { while (f.state.ecu is EcuPhase.Writing) delay(5) }
                assertTrue(wire.amcCompleted); assertEquals(2, wire.node)
                assertIs<EcuPhase.Recovery>(f.state.ecu, "${f.state.ecu}")
                assertEquals(12L, f.state.tune!!.rows(1)!![0][0], "沒驗證過的讀回不換進編輯器")
                assertTrue(f.state.tune!!.hasUndo(1), "復原紀錄也沒有作廢")
            } finally { close(ctrl, this, f.state) }
        }
    }

    /**
     * 即時調校把 ECU 上的值換進編輯器（全讀、背景同步）時，對那張表打到一半的字作廢：那是對換掉之前的內容打的，留著的話按 Enter 會把它蓋回去、
     * 送進 ECU。對別張表打的不受影響。回到檔案內容、復原也一樣。
     */
    @Test fun aValueLoadedFromTheEcuDropsAHalfTypedNumberForThatTable() = runBlocking {
        Fixture(extra = mapOf(28 to 90L)).use { f ->
            val wire = Wire(f.tableValues); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                f.state.select(1); f.state.selection = Selection(SelTarget.Body, 0, 0, 0, 0)
                f.state.typeChar('5'); assertEquals("5", f.state.entry)
                // 別張表換進新值：這張表的草稿還在
                wire.rows[0x3000 + 28] = byteArrayOf(70)
                assertEquals(null, p.live.refresh(28)); assertEquals(70L, f.state.tune!!.rows(28)!![0][0])
                assertEquals("5", f.state.entry)
                // 這張表換進新值：草稿作廢，Enter 不會把它蓋回去
                wire.rows[0x3001] = byteArrayOf(30)
                assertEquals(null, p.live.refresh(1)); assertEquals(30L, f.state.tune!!.rows(1)!![0][0])
                assertEquals(null, f.state.entry)
                val writes = wire.writes
                assertTrue(f.state.commitEntry()); delay(1500)
                assertEquals(30L, f.state.tune!!.rows(1)!![0][0]); assertEquals(writes, wire.writes)
                // 復原（把剛換進來的值換回去）、回到檔案內容：也作廢草稿
                f.state.typeChar('6'); f.state.undo(); assertEquals(null, f.state.entry)
                // 沒改過的表按「回到檔案內容」不換內容：草稿留著；改過的才換、才作廢
                f.state.typeChar('7'); f.state.revertTable(); assertEquals("7", f.state.entry)
                f.state.entry = null; f.state.setRaw(1, Cell(0, 0), 12, "x")
                f.state.typeChar('8'); f.state.revertTable(); assertEquals(null, f.state.entry)
            } finally { close(ctrl, this, f.state) }
        }
    }

    /**
     * 連線之前在格子裡打到一半的字不留到連線之後：連線期間編輯器凍結，之後可能改用 ECU 的值——那時再提交，是把對舊內容打的數字套到新內容上
     * （凍結會重建功能專頁，解凍後舊草稿重現）。
     */
    @Test fun connectingDropsAHalfTypedNumber() = runBlocking {
        Fixture().use { f ->
            f.state.select(1); f.state.selection = Selection(SelTarget.Body, 0, 0, 0, 0)
            f.state.typeChar('5'); assertEquals("5", f.state.entry)
            val wire = Wire(f.tableValues + (1 to 20L)); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888)
                assertEquals(null, f.state.entry, "開始連線就清掉")
                awaitReady(f.state)
                assertIs<EcuPhase.Differs>(f.state.ecu)
                f.state.entry = "7"
                ctrl.useEcuValues()
                assertEquals(null, f.state.entry, "改用 ECU 的值")
                assertEquals(20L, f.state.tune!!.rows(1)!![0][0])
            } finally { close(ctrl, this, f.state) }
        }
    }

    /**
     * 連線沒斷、但 ECU 換了一顆（心跳的 node 變了）：登入與校正授權已經收回，這條連線不能再寫——畫面不能停在即時調校
     * （之前只等斷線，會一直停在 Live）。
     */
    @Test fun anEcuSwapOnTheSameConnectionEndsLiveTuning() = runBlocking {
        Fixture().use { f ->
            val wire = Wire(f.tableValues); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                assertTrue(p.link.isLoggedIn); assertTrue(p.link.calibrationEnabled)
                wire.heartbeat(2)
                withTimeout(5000) { while (f.state.ecu is EcuPhase.Live) delay(5) }
                assertIs<EcuPhase.Failed>(f.state.ecu)
                assertFalse(p.link.isLoggedIn); assertFalse(p.link.calibrationEnabled); assertFalse(p.link.open.value)
            } finally { close(ctrl, this, f.state) }
        }
    }

    /**
     * 還原原廠調校：原廠值先做成獨立的映像整包寫入，**寫完、整份讀回一致之後**才換進編輯器（寫完那一刻編輯器還是使用者的內容）。
     * 照原廠檔原樣寫：原廠檔裡互斥的兩個功能都開著也照寫（同樣的內容用「存進 ECU」會被擋，見 savingToTheEcuWillNotSwitchOnAConflictingPair）。
     */
    @Test fun restoringStockUpdatesTheEditorOnlyAfterTheVerifiedWrite() = runBlocking {
        Fixture(mapOf(14 to 0L, 1059 to 0L)).use { f ->
            val wire = Wire(f.tableValues); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                f.state.setRaw(1, Cell(0, 0), 12, "the user's own edit")
                withTimeout(5000) { while (wire.rows.getValue(0x3001)[0].toInt() != 12 || p.live.hasUnsent()) delay(10) }
                val stock = stockOf(f, mapOf(1 to 33L, 14 to 1L, 1059 to 1L))
                wire.applyOnAmc = mapOf(1 to 33L, 14 to 1L, 1059 to 1L)
                var editorAtWrite = -1L
                wire.onAmcCompleted = { editorAtWrite = f.state.tune!!.rows(1)!![0][0] }
                val liveWrites = wire.writes
                ctrl.writeStockImage(this, stock)
                assertIs<EcuPhase.Writing>(f.state.ecu)
                assertEquals(12L, f.state.tune!!.rows(1)!![0][0], "開始寫的時候編輯器還沒換")
                withTimeout(30_000) { while (f.state.ecu is EcuPhase.Writing) delay(5) }
                assertIs<EcuPhase.Live>(f.state.ecu, "${(f.state.ecu as? EcuPhase.Recovery)?.message} ${f.state.error}")
                assertTrue(wire.amcCompleted)
                assertEquals(12L, editorAtWrite, "寫完、還沒驗證時編輯器還是使用者的內容")
                assertEquals(33L, f.state.tune!!.rows(1)!![0][0])
                assertEquals(1L, f.state.tune!!.rows(14)!![0][0]); assertEquals(1L, f.state.tune!!.rows(1059)!![0][0])
                assertEquals(liveWrites, wire.writes, "沒有經過逐表寫入（互斥不會把原廠值關掉）")
                assertEquals(null, f.state.error)
            } finally { close(ctrl, this, f.state) }
        }
    }

    /**
     * 還原原廠調校時有表保留 ECU 現值：原廠值跟保留的值混出新的互斥組合就不開始。
     * 寬域閉迴路（1059，範圍 0～1）在 ECU 上開著，原廠檔給它的值超出範圍、所以保留 ECU 的 1；原廠檔又把 AT（14）打開——
     * 寫進去會是兩個一起開，原廠檔裡沒有這個組合、ECU 上原本也沒有。（兩邊都是原廠值的照寫，見上一個測試。）
     */
    @Test fun restoringStockWillNotMixInAConflictingPair() = runBlocking {
        Fixture(mapOf(14 to 0L, 1059 to 1L), max = mapOf(1059 to 1L)).use { f ->
            val wire = Wire(f.tableValues); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                val stock = stockOf(f, mapOf(1 to 33L, 14 to 1L, 1059 to 2L))
                wire.applyOnAmc = mapOf(1 to 33L, 14 to 1L)
                ctrl.writeStockImage(this, stock)
                assertSame(p, f.state.ecu, "整包寫入不該開始")
                assertTrue(f.state.error?.isNotBlank() == true)
                assertFalse(wire.amcCompleted); assertEquals(0, wire.writes)
                assertEquals(10L, f.state.tune!!.rows(1)!![0][0]); assertEquals(0L, f.state.tune!!.rows(14)!![0][0])
                // 原廠檔不開 AT 就沒有新的組合：照寫，1059 保留 ECU 的 1
                f.state.error = null
                wire.applyOnAmc = mapOf(1 to 33L)
                ctrl.writeStockImage(this, stockOf(f, mapOf(1 to 33L, 1059 to 2L)))
                withTimeout(30_000) { while (f.state.ecu is EcuPhase.Writing) delay(5) }
                assertIs<EcuPhase.Live>(f.state.ecu, "${(f.state.ecu as? EcuPhase.Recovery)?.message} ${f.state.error}")
                assertEquals(33L, f.state.tune!!.rows(1)!![0][0]); assertEquals(1L, f.state.tune!!.rows(1059)!![0][0])
            } finally { close(ctrl, this, f.state) }
        }
    }

    /**
     * 開始前的互斥檢查是用快取算的；拿到連線、整份重讀之後要用 ECU 現值再算一次。連線之後 ECU 上的寬域閉迴路（1059）被別的途徑打開了
     * （快取還是 0）：開始前看不出來，重讀之後才看到原廠檔打開的 AT（14）會跟保留下來的 1059 一起開——不送整包寫入。
     */
    @Test fun restoringStockChecksTheMixAgainstWhatTheEcuHoldsNow() = runBlocking {
        Fixture(mapOf(14 to 0L, 1059 to 0L), max = mapOf(1059 to 1L)).use { f ->
            val wire = Wire(f.tableValues); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                assertIs<EcuPhase.Live>(f.state.ecu)
                wire.rows[0x3000 + 1059] = byteArrayOf(1)
                wire.applyOnAmc = mapOf(1 to 33L, 14 to 1L)
                ctrl.writeStockImage(this, stockOf(f, mapOf(1 to 33L, 14 to 1L, 1059 to 2L)))
                assertIs<EcuPhase.Writing>(f.state.ecu, "開始前用快取看不出來：${f.state.error}")
                withTimeout(30_000) { while (f.state.ecu is EcuPhase.Writing) delay(5) }
                assertIs<EcuPhase.Recovery>(f.state.ecu)
                assertFalse(wire.amcCompleted, "整包寫入沒有送")
                assertEquals(0, wire.rows.getValue(0x3000 + 14)[0].toInt())
                assertEquals(10L, f.state.tune!!.rows(1)!![0][0]); assertEquals(0L, f.state.tune!!.rows(14)!![0][0])
            } finally { close(ctrl, this, f.state) }
        }
    }

    /**
     * 整包寫入不帶的表（檔案裡有、ECU 上讀得到，但這個 C 版本不打包）：還原原廠不拿原廠值蓋它——寫不進去，寫完讀回還會對不上。
     * ECU 上、編輯器裡都維持原值，還原照常完成。
     */
    @Test fun restoringStockLeavesTablesTheFlashWriteDoesNotCarry() = runBlocking {
        Fixture(mapOf(77 to 5L), unpacked = setOf(77)).use { f ->
            val wire = Wire(f.tableValues); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                assertIs<EcuPhase.Live>(f.state.ecu, "${(f.state.ecu as? EcuPhase.ReadOnly)?.reason}")
                wire.applyOnAmc = mapOf(1 to 33L)
                ctrl.writeStockImage(this, stockOf(f, mapOf(1 to 33L, 77 to 9L)))
                withTimeout(30_000) { while (f.state.ecu is EcuPhase.Writing) delay(5) }
                assertIs<EcuPhase.Live>(f.state.ecu, "${(f.state.ecu as? EcuPhase.Recovery)?.message} ${f.state.error}")
                assertEquals(33L, f.state.tune!!.rows(1)!![0][0])
                assertEquals(5L, f.state.tune!!.rows(77)!![0][0], "整包寫入不帶的表不換成原廠值")
                assertEquals(5, wire.rows.getValue(0x3000 + 77)[0].toInt())
            } finally { close(ctrl, this, f.state) }
        }
    }

    /**
     * 互斥檢查裡，整包寫入不帶的開關拿它在 ECU 上的值算（寫完它還是那個值），不拿原廠檔的值：寬域閉迴路（1059）這個版本不打包、
     * 在 ECU 上開著，原廠檔給它 0、又把 AT（14）打開——寫進去只有 AT 被打開，兩個會一起開。不開始。
     */
    @Test fun restoringStockCountsASwitchTheFlashWriteDoesNotCarryAsItIsOnTheEcu() = runBlocking {
        Fixture(mapOf(14 to 0L, 1059 to 1L), unpacked = setOf(1059)).use { f ->
            val wire = Wire(f.tableValues); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                wire.applyOnAmc = mapOf(1 to 33L, 14 to 1L)
                ctrl.writeStockImage(this, stockOf(f, mapOf(1 to 33L, 14 to 1L, 1059 to 0L)))
                assertSame(p, f.state.ecu, "整包寫入不該開始")
                assertTrue(f.state.error?.isNotBlank() == true)
                assertFalse(wire.amcCompleted); assertEquals(0, wire.writes)
            } finally { close(ctrl, this, f.state) }
        }
    }

    /** 同上，但連線之後 ECU 上的 1059 才被別的途徑打開（快取還是 0）：開始前看不出來，整份重讀之後用 ECU 現值算才看到——不送整包寫入。 */
    @Test fun restoringStockChecksASwitchTheFlashWriteDoesNotCarryAgainstTheFreshRead() = runBlocking {
        Fixture(mapOf(14 to 0L, 1059 to 0L), unpacked = setOf(1059)).use { f ->
            val wire = Wire(f.tableValues); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                assertIs<EcuPhase.Live>(f.state.ecu)
                wire.rows[0x3000 + 1059] = byteArrayOf(1)
                wire.applyOnAmc = mapOf(1 to 33L, 14 to 1L)
                ctrl.writeStockImage(this, stockOf(f, mapOf(1 to 33L, 14 to 1L)))
                assertIs<EcuPhase.Writing>(f.state.ecu, "開始前用快取看不出來：${f.state.error}")
                withTimeout(30_000) { while (f.state.ecu is EcuPhase.Writing) delay(5) }
                assertIs<EcuPhase.Recovery>(f.state.ecu)
                assertFalse(wire.amcCompleted, "整包寫入沒有送")
                assertEquals(0, wire.rows.getValue(0x3000 + 14)[0].toInt())
            } finally { close(ctrl, this, f.state) }
        }
    }

    /**
     * 存進 ECU 也一樣：整包寫入不帶的開關，編輯器裡剛改成關（還在等停手、沒送）不算數——寫完它在 ECU 上還是開著。
     * 這時把 AT（14）改成開立刻存，寫進去會是兩個一起開：不開始。
     */
    @Test fun savingToTheEcuCountsASwitchTheFlashWriteDoesNotCarryAsItIsOnTheEcu() = runBlocking {
        Fixture(mapOf(14 to 0L, 1059 to 1L), unpacked = setOf(1059)).use { f ->
            val wire = Wire(f.tableValues); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                f.state.setRaw(1059, Cell(0, 0), 0, "wideband closed loop off in the editor, not sent yet")
                f.state.setRaw(14, Cell(0, 0), 1, "AT on in the editor, not sent yet")
                ctrl.saveToEcu(this)
                assertSame(p, f.state.ecu, "整包寫入不該開始")
                assertTrue(f.state.error?.isNotBlank() == true)
                assertFalse(wire.amcCompleted)
            } finally { close(ctrl, this, f.state) }
        }
    }

    /**
     * 還原原廠調校只把寫完整份讀回、確認過的表換進編輯器：原廠檔裡 EEPROM 群組的表（不屬於 ECU 調校內容，整包寫入不送、也不讀回）
     * 就算跟編輯器不同也不換——換了的話之後存檔會把沒寫進 ECU、沒確認過的值帶進檔案。
     */
    @Test fun restoringStockDoesNotAdoptTablesThatWereNotVerified() = runBlocking {
        Fixture(mapOf(900 to 5L), eeprom = setOf(900)).use { f ->
            val wire = Wire(f.tableValues); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                assertIs<EcuPhase.Live>(f.state.ecu)
                wire.applyOnAmc = mapOf(1 to 33L)
                ctrl.writeStockImage(this, stockOf(f, mapOf(1 to 33L, 900 to 9L)))
                withTimeout(30_000) { while (f.state.ecu is EcuPhase.Writing) delay(5) }
                assertIs<EcuPhase.Live>(f.state.ecu, "${(f.state.ecu as? EcuPhase.Recovery)?.message} ${f.state.error}")
                assertEquals(33L, f.state.tune!!.rows(1)!![0][0], "寫進去、驗證過的表換成原廠值")
                assertEquals(5L, f.state.tune!!.rows(900)!![0][0], "沒寫、沒驗證的表不換")
            } finally { close(ctrl, this, f.state) }
        }
    }

    /**
     * 直接連線做出來的新檔，檢查報告是照 ECU 讀回的內容算的、第一次存檔之前就是：版型裡 #5 是 0（在範圍 0～1 內），
     * ECU 上讀到 2（超出範圍）——報告要看得到這一格，不能還是照版型算的那一份。
     */
    @Test fun aFileMadeByConnectingIsCheckedAgainstWhatWasRead() = runBlocking {
        Fixture(mapOf(5 to 0L), max = mapOf(5 to 1L), open = false).use { f ->
            val wire = Wire(f.tableValues + (5 to 2L)); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                assertIs<EcuPhase.Live>(f.state.ecu, "${(f.state.ecu as? EcuPhase.Failed)?.message}")
                assertEquals(2L, f.state.tune!!.rows(5)!![0][0])
                assertTrue(f.state.hasChanges, "還沒存過")
                assertEquals(1, f.state.report!!.cellsOutOfRange, "報告是照讀回的內容算的")
                assertTrue(5 in f.state.report!!.tablesOutOfRange)
            } finally { close(ctrl, this, f.state) }
        }
    }

    /** 還原原廠調校沒做成（寫完讀回驗證不過、或一開始就不准寫）：編輯器還是使用者原本的內容，沒有被換成原廠值。 */
    @Test fun aStockRestoreThatFailsLeavesTheEditorAlone() = runBlocking {
        Fixture().use { f ->
            val wire = Wire(f.tableValues); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                f.state.setRaw(1, Cell(0, 0), 12, "the user's own edit")
                withTimeout(5000) { while (wire.rows.getValue(0x3001)[0].toInt() != 12 || p.live.hasUnsent()) delay(10) }
                val stock = stockOf(f, mapOf(1 to 33L))
                // 不准寫（背景時間用完）：不開始，編輯器不動
                ctrl.backgroundExpired()
                ctrl.writeStockImage(this, stock)
                assertSame(p, f.state.ecu); assertFalse(wire.amcCompleted)
                assertEquals(12L, f.state.tune!!.rows(1)!![0][0])
                ctrl.backgroundResumed()
                f.state.error = null
                // 寫完讀回全部失敗：進 Recovery，編輯器還是使用者的 12
                wire.applyOnAmc = mapOf(1 to 33L); wire.failAfterAmc = true
                ctrl.writeStockImage(this, stock)
                withTimeout(60_000) { while (f.state.ecu is EcuPhase.Writing) delay(5) }
                assertIs<EcuPhase.Recovery>(f.state.ecu)
                assertTrue(wire.amcCompleted)
                assertEquals(12L, f.state.tune!!.rows(1)!![0][0], "沒驗證過的原廠值不能換進編輯器")
            } finally { close(ctrl, this, f.state) }
        }
    }

    /**
     * 存進 ECU 的互斥檢查用的是套完保留規則的內容：寬域閉迴路（1059，範圍 0～1）剛被改成超出範圍的 2（還在等停手、還沒標成超出範圍），
     * 再把 AT（14）改成 1 立刻存。整包寫入會保留 1059 在 ECU 上的 0，寫進去的內容沒有互斥的組合——不該在開始前被擋。
     */
    @Test fun theInterlockCheckBeforeSavingUsesTheImageThatWillBeWritten() = runBlocking {
        Fixture(mapOf(14 to 0L, 1059 to 0L), max = mapOf(1059 to 1L)).use { f ->
            val wire = Wire(f.tableValues); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                assertIs<EcuPhase.Live>(f.state.ecu)
                f.state.setRaw(1059, Cell(0, 0), 2, "out of range")
                f.state.setRaw(14, Cell(0, 0), 1, "AT on")
                wire.applyOnAmc = mapOf(14 to 1L)
                ctrl.saveToEcu(this)
                assertEquals(null, f.state.error)
                assertIs<EcuPhase.Writing>(f.state.ecu, "不該在開始前被擋")
                withTimeout(30_000) { while (f.state.ecu is EcuPhase.Writing) delay(5) }
                assertIs<EcuPhase.Live>(f.state.ecu, "${(f.state.ecu as? EcuPhase.Recovery)?.message} ${f.state.error}")
                assertTrue(wire.amcCompleted)
                assertEquals(0, wire.rows.getValue(0x3000 + 1059)[0].toInt(), "超出範圍的表保留 ECU 的值")
                assertEquals(1, wire.rows.getValue(0x3000 + 14)[0].toInt())
                assertEquals(0L, f.state.tune!!.rows(1059)!![0][0]); assertEquals(1L, f.state.tune!!.rows(14)!![0][0])
            } finally { close(ctrl, this, f.state) }
        }
    }
}
