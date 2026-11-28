package xb.link

import kotlinx.coroutines.delay
import rx.protocol.IOException
import rx.protocol.hexLower

// AMC 整包寫入 ECU（走 XB 的 EcuLink）。打包在 Amc.kt；ReX 只編打包（QB 的校正內容用），不編這支。

/**
 * 寫進 ECU。ECU 拒絕或逾時就丟 [AmcException]，不重試、不自動回滾。
 * 寫到一半斷掉時，ECU 上的校正可能是不完整的：要用備份再寫一次。
 * 全程獨占連線，先重新確認 ECU 身分，最後完整讀回；讀不到或不同都算失敗。
 * 最後一塊收下後 ECU 還在處理（XTune 這時等約 2 秒才斷線，讀回留到重連），
 * 所以先等 [settleMs]，讀回時每張表逾時或讀不到最多重讀 [readAttempts] 次。
 * [onProgress]（已確認的塊數、總塊數）。回傳驗證完成的讀回。
 */
suspend fun Amc.write(link: EcuLink, p: Amc.Packed, paceMs: Long = 4, blockTimeoutMs: Long = 10_000, settleMs: Long = 2_000,
                  readAttempts: Int = 4, retryDelayMs: Long = 1_000, log: (String) -> Unit = {},
                  onProgress: (Int, Int) -> Unit = { _, _ -> }): Snapshot {
    // 參數不合理要在寫任何東西之前擋下（不能寫完整份才在讀回時發現）
    require(paceMs >= 0 && blockTimeoutMs > 0 && settleMs >= 0 && readAttempts >= 1 && retryDelayMs >= 0) { "invalid AMC write timing" }
    return writeChecked(link, p, paceMs, blockTimeoutMs, settleMs, readAttempts, retryDelayMs, log, onProgress)
}

private suspend fun Amc.writeChecked(link: EcuLink, p: Amc.Packed, paceMs: Long, blockTimeoutMs: Long, settleMs: Long,
                                 readAttempts: Int, retryDelayMs: Long, log: (String) -> Unit,
                                 onProgress: (Int, Int) -> Unit): Snapshot = link.amcExclusive { link.writeTransaction {
    // 整包是一筆寫入交易：准入在 0x30 請求真的送出那一刻才判斷（身分、被拒表的讀取都在它之前），之後每一塊都沿用
    try {
        check(link.wholeImageEnabled) { "whole-image writes require a complete verified backup" }
        val reason = EcuSync.compatibility(EcuSync.identity(link), link.platform, p.expected)
        if (reason != null) throw Amc.AmcException(reason)
        for (index in link.refusedCalibrationObjects) {
            val id = index - EcuSync.TABLE_BASE
            val def = p.expected.definition(id) ?: throw Amc.AmcException("Refused table $id is missing")
            val back = EcuSync.readTable(link, def) as? TableRead.Ok ?: throw Amc.AmcException("Refused table $id could not be read")
            val rows = p.expected.rows(id) ?: throw Amc.AmcException("Refused table $id is missing")
            if (rows.size != back.rows.size || rows.indices.any { !rows[it].contentEquals(back.rows[it]) }) {
                throw Amc.AmcException("Refused table $id must preserve verified ECU values")
            }
        }
        if (p.blocks > 255) throw Amc.AmcException("Content too large (${p.blocks} blocks)")
        val r0 = link.sysExchange(listOf(requestFrame(p)), 0, blockTimeoutMs) { it.dlc >= 1 && it.u8(0) == 0x31 }
            ?: throw Amc.AmcException("No response from the ECU to the write request")
        log("AMC request: ${p.data.size} B, C${p.cCode}, ${p.blocks} blocks; ECU ${r0.data.hexLower(" ")}")
        if (r0.dlc < 2 || r0.u8(1) != 0) throw Amc.AmcException("The ECU rejected the write (${r0.data.hexLower(" ")})")
        onProgress(0, p.blocks)
        for (i in 0 until p.blocks) {
            val r = link.sysExchange(blockFrames(p, i), paceMs, blockTimeoutMs) { it.dlc >= 1 && it.u8(0) == 0x33 }
                ?: throw Amc.AmcException("No response for block ${i + 1}/${p.blocks} (the calibration on the ECU may be incomplete; write again from the backup)")
            val last = i == p.blocks - 1
            val ok = r.dlc >= 3 && r.u8(1) == i && r.u8(2) == (if (last) 2 else 0)
            if (!ok) throw Amc.AmcException("Block ${i + 1}/${p.blocks} rejected (${r.data.hexLower(" ")}; the calibration on the ECU may be incomplete; write again from the backup)")
            onProgress(i + 1, p.blocks)
        }
        log("AMC write accepted: ${p.blocks} blocks; verifying after $settleMs ms")
        delay(settleMs)
        val after = try {
            EcuSync.readAll(link, p.expected, readAttempts, retryDelayMs, log)
        } catch (e: IOException) {
            throw Amc.AmcException("The ECU accepted all ${p.blocks} blocks, but the read-back failed: ${e.message}")
        }
        val differences = EcuSync.differences(after, p.expected)
        if (!after.complete || differences.isNotEmpty()) {
            after.failed.forEach { log("Unreadable after write: ${it.def.name} (table ${it.def.absId}): ${it.reason}") }
            differences.forEach { log("Differs after write: ${it.def.name} (table ${it.def.absId})") }
            val names = (after.failed.map { it.def.name } + differences.map { it.def.name }).take(5).joinToString()
            throw Amc.AmcException("Full verification failed: ${after.failed.size} unreadable tables, ${differences.size} differing tables ($names)")
        }
        log("AMC write verified: ${after.ok.size} tables, ${p.blocks} blocks")
        after
    } catch (e: Exception) {
        link.disableCalibration()
        throw e
    }
} }
