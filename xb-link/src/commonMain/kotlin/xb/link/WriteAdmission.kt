package xb.link

import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * 寫入准入不准：這筆交易什麼都沒送出（ECU 沒動）。
 * 放在獨立檔案：ReX 不編 [EcuLink]，但 [LiveTuning] 要認得這個例外。
 */
class WriteNotAdmittedException(reason: String) : IllegalStateException(reason)

/**
 * 有「寫入交易」這一層的連線（XB 的 [EcuLink]）：第一個寫入幀真的要送出時才判斷准入，之後整筆沿用。
 * [LiveTuning] 只透過這個介面用它，所以 ReX（沒有 EcuLink）照樣編得過；ReX 的寫入只過它自己的閘門。
 */
interface WriteTransactions {
    suspend fun <T> writeTransaction(block: suspend () -> T): T
    /** 連線世代：換了 ECU（心跳的 node 變了）、斷線重登就變。送出命令之後要重讀套用時，用它確認還是同一顆。 */
    val generation: Long
    /**
     * [context] 目前持有的連線操作權（XB：[EcuLink.exclusive] 裡）；沒有就空。
     * [LiveTuning] 把呼叫端排進通道、呼叫端正等著結果的工作接在這下面跑：操作權看協程上下文，
     * 不接的話通道那邊會去等呼叫端手上的鎖，呼叫端又在等通道（自己等自己）。
     */
    fun heldOperation(context: CoroutineContext): CoroutineContext = EmptyCoroutineContext
}
