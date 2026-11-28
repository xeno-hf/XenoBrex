package xb.container

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import okio.FileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import okio.SYSTEM
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSBundle
import platform.Foundation.NSData
import platform.Foundation.NSDate
import platform.Foundation.NSDateFormatter
import platform.Foundation.NSError
import platform.Foundation.NSFileManager
import platform.Foundation.NSFilePosixPermissions
import platform.Foundation.NSFileProtectionComplete
import platform.Foundation.NSFileProtectionKey
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSHomeDirectory
import platform.Foundation.NSISO8601DateFormatter
import platform.Foundation.NSLocale
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSTimeZone
import platform.Foundation.NSURL
import platform.Foundation.NSURLRequest
import platform.Foundation.NSURLResponse
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSURLSessionTask
import platform.Foundation.NSURLSessionTaskDelegateProtocol
import platform.Foundation.NSUUID
import platform.Foundation.NSUserDomainMask
import platform.Foundation.dataTaskWithRequest
import platform.Foundation.localTimeZone
import platform.darwin.DISPATCH_TIME_FOREVER
import platform.darwin.NSObject
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_wait
import platform.posix.memcpy

/** iPad／iPhone：App 沙盒裡的 Application Support；檔案用資料保護、HTTPS 走 NSURLSession。 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
internal actual object ContainerPlatform {
    actual fun configDir(): Path {
        val url = NSFileManager.defaultManager.URLsForDirectory(NSApplicationSupportDirectory, NSUserDomainMask).firstOrNull() as? NSURL
        val base = url?.path ?: (NSHomeDirectory() + "/Library/Application Support")
        return "$base/XenoBrex".toPath()
    }

    actual fun atomicWrite(target: Path, bytes: ByteArray, secret: Boolean, validate: (Path) -> Unit, noReplace: Boolean) {
        val fs = FileSystem.SYSTEM
        val dir = target.parent ?: throw IOException("No parent directory")
        fs.createDirectories(dir)
        if (fs.metadataOrNull(dir)?.symlinkTarget != null) throw IOException("Refusing a symbolic-link directory")
        if (secret && fs.metadataOrNull(target)?.symlinkTarget != null) throw IOException("Refusing a symbolic-link secret file")
        val tmp = dir / ".xb-${NSUUID().UUIDString}.tmp"
        try {
            fs.write(tmp, mustCreate = true) { write(bytes) }
            if (secret) protect(tmp)
            validate(tmp)
            if (noReplace) {
                // link 在目標已存在時原子地失敗（EEXIST），不會蓋掉任何檔案
                if (platform.posix.link(tmp.toString(), target.toString()) != 0) {
                    val e = platform.posix.errno
                    if (e == platform.posix.EEXIST) throw TargetExistsException(target)
                    throw IOException("Cannot create ${target.name} (errno $e)")
                }
            } else fs.atomicMove(tmp, target)
        } finally {
            fs.delete(tmp, mustExist = false)
        }
    }

    /** 只給自己讀寫，裝置上鎖時也讀不到（金鑰用）。 */
    private fun protect(path: Path) {
        val ok = NSFileManager.defaultManager.setAttributes(
            mapOf<Any?, Any?>(NSFileProtectionKey to NSFileProtectionComplete, NSFilePosixPermissions to 0x180),
            ofItemAtPath = path.toString(), error = null,
        )
        if (!ok) throw IOException("Cannot restrict access to this file; refusing to store a secret")
    }

    /** 不跟隨轉址：拿到的會是 3xx 回應本身，狀態碼不是 200 就不收。 */
    private class NoRedirect : NSObject(), NSURLSessionTaskDelegateProtocol {
        override fun URLSession(session: NSURLSession, task: NSURLSessionTask, willPerformHTTPRedirection: NSHTTPURLResponse,
                                newRequest: NSURLRequest, completionHandler: (NSURLRequest?) -> Unit) = completionHandler(null)
    }

    actual fun httpsGet(url: String, maxBytes: Long): ByteArray {
        require(url.startsWith("https://")) { "Official downloads require HTTPS" }
        val nsurl = NSURL.URLWithString(url) ?: throw IllegalArgumentException("Bad URL")
        val config = NSURLSessionConfiguration.ephemeralSessionConfiguration
        config.timeoutIntervalForRequest = 15.0
        config.timeoutIntervalForResource = 60.0
        val session = NSURLSession.sessionWithConfiguration(config, NoRedirect(), null)
        val request = NSMutableURLRequest.requestWithURL(nsurl)
        val done = dispatch_semaphore_create(0)
        var data: NSData? = null
        var response: NSURLResponse? = null
        var error: NSError? = null
        session.dataTaskWithRequest(request) { d, r, e -> data = d; response = r; error = e; dispatch_semaphore_signal(done) }.resume()
        dispatch_semaphore_wait(done, DISPATCH_TIME_FOREVER)
        session.finishTasksAndInvalidate()
        error?.let { throw IOException(it.localizedDescription) }
        val status = (response as? NSHTTPURLResponse)?.statusCode?.toInt() ?: -1
        if (status != 200) throw OfficialStock.NoBaselineException("Official server returned $status: $url")
        val d = data ?: return ByteArray(0)
        val length = d.length.toLong()
        if (length > maxBytes) throw OfficialStock.NoBaselineException("Official download exceeds its size limit")
        val out = ByteArray(length.toInt())
        if (out.isNotEmpty()) out.usePinned { memcpy(it.addressOf(0), d.bytes, d.length) }
        return out
    }

    private fun format(pattern: String): String {
        val f = NSDateFormatter()
        f.locale = NSLocale(localeIdentifier = "en_US_POSIX")
        f.timeZone = NSTimeZone.localTimeZone
        f.dateFormat = pattern
        return f.stringFromDate(NSDate())
    }

    actual fun localTimestamp(): String = format("yyyy-MM-dd HH:mm:ss")

    actual fun offsetTimestamp(): String {
        val f = NSISO8601DateFormatter()
        f.timeZone = NSTimeZone.localTimeZone
        return f.stringFromDate(NSDate())
    }

    actual fun fileTimestamp(): String = format("yyyyMMdd_HHmmss")

    actual fun appVersion(): String? = NSBundle.mainBundle.infoDictionary?.get("CFBundleShortVersionString") as? String
}
