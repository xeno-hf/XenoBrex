package rx.session

/** 位元組管線。TCP 6666 與 ECU 離線重播都實作它。 */
interface Transport {
    suspend fun send(bytes: ByteArray)
    /**
     * 同 [send]，但在**確定要交給系統送出**的前一刻叫 [onDelivering] 一次（已經拿到可用的連線、之後不會再因為排程或取消而跳過）。
     * 在那之前結束的（被取消、連線已關）都表示一個位元組都沒送，[onDelivering] 也不會被叫。
     * 要切執行緒才送的實作（例如 `withContext(Dispatchers.IO)`）必須在切過去之後、真正寫入之前才叫，所以 [onDelivering] 可能在 I/O 執行緒上執行
     * （只能做執行緒安全、不掛起的事，例如設 volatile 旗標）。
     *
     * 預設實作先叫 [onDelivering] 再呼叫 [send]：只適用於 [send] 進去之後不掛起、不先檢查狀態就直接把位元組交出去的傳輸
     * （例如記憶體裡的離線重播）。[send] 會切執行緒、排隊、或可能因為連線已關而一個位元組都不送的，**必須覆寫這個多載**。
     */
    suspend fun send(bytes: ByteArray, onDelivering: () -> Unit) { onDelivering(); send(bytes) }
    /** 收一塊資料；null = 對端關閉。 */
    suspend fun receive(): ByteArray?
    fun close()
}
