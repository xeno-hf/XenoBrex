package rx.protocol

/**
 * 讀寫 ECU 物件字典的介面。XB 的 EcuLink（自己開 TCP 線）和 ReX 的 Session（共用監控那條線）都實作它，
 * 調校層（xb-link 的 EcuSync／LiveTuning）只認這個介面，兩邊用同一份寫入流程。
 */
interface SdoPort {
    /** 讀一個物件。[block]＝true 走區塊讀（XTune 讀表的方式）。ECU abort 丟 [SdoAbortException]，逾時丟 [IOException]。 */
    suspend fun read(index: Int, sub: Int, block: Boolean = true): ByteArray
    /** 寫一個物件：4 bytes 以內 expedited，其餘區塊寫入（[SdoDownload]）。不自動讀回。 */
    suspend fun write(index: Int, sub: Int, data: ByteArray)
    /**
     * 同 [write]，但這次寫入的**第一個幀確定要交給系統送出的前一刻**叫 [beforeFirstFrame] 一次——已經排到了（連線的各把鎖都拿到、
     * 該切的執行緒也切過去了），下一步就是把位元組交出去。呼叫端用它做最後確認、記下「從這一刻起可能已經送出」：
     * - [beforeFirstFrame] 丟例外＝不送：這次寫入一個幀都沒送出，例外原樣往外丟。
     * - 還沒叫到 [beforeFirstFrame] 就結束的（排隊時被取消、不准寫、連線已關）也是一個幀都沒送。
     * 可能在 I/O 執行緒上叫：只能做執行緒安全、不掛起的事（讀 StateFlow、設 volatile 旗標、丟例外）。
     *
     * 預設實作先叫 [beforeFirstFrame] 再呼叫 [write]：只適用於 [write] 進去之後不排隊、不掛起就直接送的連線（測試用的記憶體 ECU）。
     * 進去之後還要等鎖、切執行緒的連線（XB 的 EcuLink、ReX 的 Session）**必須覆寫**，在真正交付的地方才叫。
     */
    suspend fun write(index: Int, sub: Int, data: ByteArray, beforeFirstFrame: () -> Unit) { beforeFirstFrame(); write(index, sub, data) }
}

class SdoAbortException(val abort: Sdo.Abort) : IOException(abort.toString())
