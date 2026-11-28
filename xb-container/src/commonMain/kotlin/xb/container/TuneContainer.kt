package xb.container

import xb.crypto.XbCrypto

/**
 * 調校檔（.amx／.asx…）與定義檔的容器：Base64( AES-128-CBC-PKCS7( 內容 ) )。
 * ```
 * dk = PBKDF2-HMAC-SHA1(key1, salt = key2, 1000 次, 32 位元組)
 * AES 金鑰 = dk[0..16)、IV = dk[16..32)
 * ```
 * 金鑰由使用者提供（見 [KeyStore]）；程式不帶金鑰。UMA M9 用另一把鑰，這裡沒有處理。
 */
class TuneContainer(key1: ByteArray, key2: ByteArray) {
    private val dk = pbkdf2Sha1(key1, key2, 1000, 32)
    private val aesKey = dk.copyOfRange(0, 16)
    private val iv = dk.copyOfRange(16, 32)

    /** 解開容器，回傳內容的位元組（通常是 UTF-8 的 XML）。開頭的 BOM 與 Base64 裡的空白會略過。 */
    fun decrypt(file: ByteArray): ByteArray {
        val start = if (file.hasBom()) 3 else 0
        val b64 = ByteArray(file.size - start)
        var n = 0
        for (i in start until file.size) {
            val c = file[i].toInt()
            if (c != ' '.code && c != '\n'.code && c != '\r'.code && c != '\t'.code) b64[n++] = file[i]
        }
        return XbCrypto.aesCbcDecrypt(aesKey, iv, base64.decode(b64, 0, n))
    }

    /** 這組金鑰解不解得開 [file]：解得開、而且內容是 XML 才算。用來確認使用者貼的金鑰對不對。 */
    fun opens(file: ByteArray): Boolean {
        val plain = runCatching { decrypt(file) }.getOrElse { return false }
        val i = if (plain.hasBom()) 3 else 0
        return i < plain.size && plain[i] == '<'.code.toByte()
    }

    /** 包成容器：單行 Base64，沒有 BOM、沒有換行。 */
    fun encrypt(content: ByteArray): ByteArray =
        base64.encodeToByteArray(XbCrypto.aesCbcEncrypt(aesKey, iv, content))

    companion object {
        /** 內容看起來是不是加密的容器（Base64 文字），而不是已解開的 XML。 */
        fun looksEncrypted(file: ByteArray): Boolean {
            var i = if (file.hasBom()) 3 else 0
            while (i < file.size && (file[i] == ' '.code.toByte() || file[i] == '\n'.code.toByte() || file[i] == '\r'.code.toByte() || file[i] == '\t'.code.toByte())) i++
            return i < file.size && file[i] != '<'.code.toByte()
        }

        fun pbkdf2Sha1(password: ByteArray, salt: ByteArray, iterations: Int, dkLen: Int): ByteArray =
            XbCrypto.pbkdf2Sha1(password, salt, iterations, dkLen)
    }
}
