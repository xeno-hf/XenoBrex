package rx.session

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import rx.protocol.CanId
import rx.protocol.DashFn
import rx.protocol.DashTable
import rx.protocol.EcuPlatform
import rx.protocol.Frame
import rx.protocol.Rpc

class WriteGatePublicTest {
    @Test fun rejectsCalibrationPasswordAndFirmwareWrites() {
        val gate = WriteGate(1)
        // A calibration address must remain blocked for every expedited command variant.
        for (command in listOf(0x23, 0x27, 0x2B, 0x2F)) {
            assertFalse(gate.allows(Frame(0x601, byteArrayOf(command.toByte(), 0x34, 0x12, 0, 1, 0, 0, 0))))
        }
        assertFalse(gate.allows(Frame(CanId.SYS, byteArrayOf(0x88.toByte(), 1, 1, 2, 3))))
        // QB／燒錄的系統命令（金鑰 40、清除 42、位址 44、IO 寫入 34、校正寫入 30、重開 70）一律擋
        for (op in listOf(0x40, 0x42, 0x44, 0x34, 0x30, 0x70)) assertFalse(gate.allows(Frame(CanId.SYS, byteArrayOf(op.toByte()))))
        // 讀 IO 設定（{3C}、{3E,seq}，10/25 實車唯讀讀回用過）放行；其他長度照擋
        assertTrue(gate.allows(Frame(CanId.SYS, byteArrayOf(0x3C))))
        assertTrue(gate.allows(Frame(CanId.SYS, byteArrayOf(0x3E, 5))))
        assertFalse(gate.allows(Frame(CanId.SYS, byteArrayOf(0x3C, 0))))
        assertFalse(gate.allows(Frame(CanId.NMT, byteArrayOf(0x81.toByte(), 0))))
        assertTrue(gate.allows(Frame(CanId.NMT, byteArrayOf(1, 0))))
        assertTrue(gate.allows(Frame(0x601, byteArrayOf(0x40, 8, 0x10, 0, 0, 0, 0, 0))))
    }

    /** QB 計畫：預設全擋；確認後只放清單的下一幀（順序、內容都要一樣），各一次；收回後全擋；其他 CAN id 不受影響。 */
    @Test fun quickBurnSequencePassesOnlyThePlanInOrder() {
        val gate = WriteGate(1)
        val key = byteArrayOf(0x40, 1, 2, 3, 4)
        val erase = byteArrayOf(0x42)
        val seed = byteArrayOf(0x80.toByte(), 1, 0x10, 9, 9, 9, 9, 9)
        assertFalse(gate.allows(Frame(CanId.SYS, key)))
        gate.allowSystemSequence(listOf(key, erase, seed))
        assertFalse(gate.allows(Frame(CanId.SYS, erase)), "out of order")
        assertFalse(gate.allows(Frame(CanId.SYS, byteArrayOf(0x40, 1, 2, 3, 5))), "one byte differs")
        assertFalse(gate.allows(Frame(0x689, key)), "other CAN id")
        gate.check(Frame(CanId.SYS, key))
        assertFailsWith<WriteGate.Refused> { gate.check(Frame(CanId.SYS, key)) }   // 只放一次
        gate.check(Frame(CanId.SYS, erase))
        assertEquals(1, gate.systemSequenceLeft)
        gate.revokeSystemSequence()
        assertFalse(gate.allows(Frame(CanId.SYS, seed)))
        // 心跳、登入照常
        assertTrue(gate.allows(Frame(CanId.SYS, byteArrayOf(0x9A.toByte()))))
    }

    /** 改密碼：預設擋；使用者確認後只放那一幀、只放一次；位元組不同照擋；不能拿來放其他系統命令。 */
    @Test fun passwordChangePassesOnlyTheConfirmedFrameOnce() {
        val gate = WriteGate(1)
        val f = Rpc().changePassword(888888, 246810)
        assertFalse(gate.allows(f))
        gate.allowPasswordChange(f)
        assertFalse(gate.allows(Rpc().changePassword(888888, 246811)))
        assertTrue(gate.allows(f))
        gate.check(f)
        assertFalse(gate.allows(f))
        assertFailsWith<WriteGate.Refused> { gate.check(f) }
        assertFailsWith<IllegalArgumentException> { gate.allowPasswordChange(Frame(CanId.SYS, byteArrayOf(0x3C))) }
        gate.allowPasswordChange(f); gate.revokePasswordChange()
        assertFalse(gate.allows(f))
    }

    /** 儀表物件只收標準 1-byte expedited download（0x2F）；其他命令字（含舊 0x0X、segmented、bit4 設起）一律擋。 */
    @Test fun dashboardWritesAcceptOnlyTheStandardOneByteCommand() {
        for (p in EcuPlatform.entries) {
            val gate = WriteGate(p.node); val rpc = Rpc(p.node)
            val verified = p.node in DashTable.VERIFIED
            val objects = listOf(Rpc.MAP_SWITCH to 1) + DashFn.entries.map { rpc.dashIndex(it) to (if (it == DashFn.EB) 0xA5 else 1) }
            for ((idx, value) in objects) for (b0 in 0..0xFF) {
                val f = Frame(rpc.rpcId, byteArrayOf(b0.toByte(), idx.toByte(), (idx ushr 8).toByte(), 0, value.toByte(), 0, 0, 0))
                val download = (b0 ushr 5) == 1 || (b0 ushr 5) == 0
                if (!download) continue
                assertEquals(verified && b0 == 0x2F, gate.allows(f), "${p.label} 0x${idx.toString(16)} cmd 0x${b0.toString(16)}")
            }
        }
    }
}
