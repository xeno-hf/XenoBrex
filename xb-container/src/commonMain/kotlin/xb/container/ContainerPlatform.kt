package xb.container

import okio.Path

/** 各平台不同的部分：設定資料夾、原子存檔、HTTPS 下載、時間字串。 */
internal expect object ContainerPlatform {
    /** 各系統慣用的設定資料夾（金鑰、設定、紀錄、備份、官方原廠檔快取）。 */
    fun configDir(): Path

    /**
     * 先寫暫存檔再換過去，寫到一半失敗不會毀掉原檔。[secret]＝只給自己讀寫（金鑰）。
     * [validate] 在換過去之前檢查暫存檔，丟例外就不換。父資料夾不存在就建立。
     * [noReplace]＝只建立新檔：最後一步用不覆寫的原子操作（hard link）發布，目標已經存在就丟 [TargetExistsException]，
     * 不會蓋掉任何檔案（包括寫入期間別的程式剛建立的同名檔）。
     */
    fun atomicWrite(target: Path, bytes: ByteArray, secret: Boolean = false, validate: (Path) -> Unit = {}, noReplace: Boolean = false)

    /**
     * HTTPS GET，不跟隨轉址。狀態碼不是 200、或內容超過 [maxBytes]，丟 [OfficialStock.NoBaselineException]；
     * 連不上丟其他例外。
     */
    fun httpsGet(url: String, maxBytes: Long): ByteArray

    /** 本地時間 `yyyy-MM-dd HH:mm:ss`（STX 存檔時間的寫法）。 */
    fun localTimestamp(): String

    /** 含時區的 ISO 8601 時間，到秒（專案紀錄用）。 */
    fun offsetTimestamp(): String

    /** 檔名用的本地時間 `yyyyMMdd_HHmmss`。 */
    fun fileTimestamp(): String

    /** 程式版本（安裝檔裡帶的）；開發中執行沒有就回 null。 */
    fun appVersion(): String?
}

/** App 可以指定設定資料夾（ReX：App 自己的私有資料夾）；沒指定就用各平台慣用的位置。 */
object ContainerDirs {
    var configOverride: Path? = null

    fun config(): Path = configOverride ?: ContainerPlatform.configDir()
}
