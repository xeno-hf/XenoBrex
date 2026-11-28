package xb.container

/** 檔名檢查（跨平台）。存檔、解壓到資料夾前都先過這裡。 */
object SafeNames {
    private val reserved = Regex("(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\\..*)?")

    /** 只准英數字與 `._-`、不以點開頭或結尾、不是 Windows 保留名；不合格丟 [IllegalArgumentException]。 */
    fun requireSafeBasename(name: String): String {
        require(name.length in 1..180 && name[0] != '.' && name.last() != '.' &&
            name.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it in "._-" } &&
            !reserved.matches(name)) { "Unsafe filename" }
        return name
    }
}
