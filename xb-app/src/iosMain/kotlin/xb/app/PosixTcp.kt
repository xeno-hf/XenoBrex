package xb.app

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocPointerTo
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import platform.Foundation.NSLock
import platform.posix.AF_UNSPEC
import platform.posix.EAGAIN
import platform.posix.EINPROGRESS
import platform.posix.EINTR
import platform.posix.EWOULDBLOCK
import platform.posix.F_GETFL
import platform.posix.F_SETFL
import platform.posix.IPPROTO_TCP
import platform.posix.O_NONBLOCK
import platform.posix.POLLOUT
import platform.posix.SHUT_RDWR
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_ERROR
import platform.posix.SO_NOSIGPIPE
import platform.posix.SO_RCVTIMEO
import platform.posix.SO_SNDTIMEO
import platform.posix.TCP_NODELAY
import platform.posix.addrinfo
import platform.posix.errno
import platform.posix.fcntl
import platform.posix.freeaddrinfo
import platform.posix.getaddrinfo
import platform.posix.getsockopt
import platform.posix.pollfd
import platform.posix.recv
import platform.posix.send
import platform.posix.setsockopt
import platform.posix.shutdown
import platform.posix.socket
import platform.posix.socklen_tVar
import platform.posix.timeval
import platform.posix.connect as posixConnect
import platform.posix.poll as posixPoll
import platform.posix.strerror
import rx.protocol.IOException
import xb.link.Transport
import kotlin.time.TimeSource
import kotlin.time.Duration.Companion.milliseconds
import platform.posix.sockaddr
import platform.posix.gai_strerror
import platform.posix.AI_NUMERICHOST
import platform.posix.AF_INET6
import kotlinx.coroutines.async
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.readBytes

/** iOS（Kotlin/Native）上的 TCP：POSIX socket。Java 的 Socket 在這裡沒有。 */
@OptIn(ExperimentalForeignApi::class)
internal object Posix {
    /** 解析出的一個位址（從 addrinfo 複製出來，原本的串列已釋放）。 */
    class Addr(val family: Int, val socktype: Int, val protocol: Int, val sockaddr: ByteArray, val label: String)

    /**
     * 解析 [host]。數字 IP（ECU 一律是）走 AI_NUMERICHOST，不會碰 DNS；其他名稱可能阻塞，
     * 呼叫端要把它放在期限之外的執行緒（見 [PosixTcpTransport.connect]）。
     */
    fun resolve(host: String, port: Int): List<Addr> {
        numeric(host, port).let { if (it.isNotEmpty()) return it }
        val (rc, named) = lookup(host, port, 0)
        if (named.isEmpty()) throw IOException("Cannot resolve $host (${gai_strerror(rc)?.toKString() ?: "error $rc"})")
        return named
    }

    /** 數字 IP（ECU 一律是）：AI_NUMERICHOST 不碰 DNS、不會阻塞，可以直接在呼叫端的執行緒做。不是數字 IP 回空清單。 */
    fun numeric(host: String, port: Int): List<Addr> = lookup(host, port, AI_NUMERICHOST).second

    /** getaddrinfo 一次：回（錯誤碼, 位址）。 */
    private fun lookup(host: String, port: Int, flags: Int): Pair<Int, List<Addr>> = memScoped {
        val hints = alloc<addrinfo>().apply { ai_family = AF_UNSPEC; ai_socktype = SOCK_STREAM; ai_flags = flags }
        val res = allocPointerTo<addrinfo>()
        val rc = getaddrinfo(host, port.toString(), hints.ptr, res.ptr)
        if (rc != 0 || res.value == null) return@memScoped rc to emptyList()
        try {
            val out = ArrayList<Addr>()
            var ai: CPointer<addrinfo>? = res.value
            while (ai != null) {
                val a = ai.pointed
                val sa = a.ai_addr
                if (sa != null) out += Addr(a.ai_family, a.ai_socktype, a.ai_protocol, sa.readBytes(a.ai_addrlen.toInt()),
                    if (a.ai_family == AF_INET6) "[$host]:$port#${out.size}" else "$host:$port#${out.size}")
                ai = a.ai_next
            }
            0 to out
        } finally { freeaddrinfo(res.value) }
    }

    /**
     * 連 [addrs]：逐個試（非阻塞 connect＋poll），全部共用到 [deadline]；還有下一個位址時，這一個最多用剩餘時間的一半，
     * 不會讓第一個沒回應的位址把整份預算用完。[cancelled] 每 200 ms 檢查一次，取消時及早退出。
     * 成功回 fd；之後的 recv 以 [readTimeoutMs]、send 以 [sendTimeoutMs] 逾時返回，收送都不會無限期卡住。
     * 失敗時例外訊息包含每個位址各自的原因。
     */
    fun connect(addrs: List<Addr>, deadline: TimeSource.Monotonic.ValueTimeMark, cancelled: () -> Boolean,
                readTimeoutMs: Int = 500, sendTimeoutMs: Int = 2000): Int {
        val why = ArrayList<String>()
        for ((i, a) in addrs.withIndex()) {
            if (cancelled()) throw CancellationException("connect cancelled")
            val left = (-deadline.elapsedNow().inWholeMilliseconds).toInt()
            if (left <= 0) { why += "${a.label}: no time left"; break }
            val budget = if (i < addrs.size - 1) maxOf(left / 2, 1) else left
            try { return open(a, budget, cancelled, readTimeoutMs, sendTimeoutMs) } catch (e: IOException) { why += "${a.label}: ${e.message}" }
        }
        throw IOException(if (why.isEmpty()) "connect timed out" else why.joinToString("; "))
    }

    private fun open(a: Addr, timeoutMs: Int, cancelled: () -> Boolean, readTimeoutMs: Int, sendTimeoutMs: Int): Int = memScoped {
        val fd = socket(a.family, a.socktype, a.protocol)
        if (fd < 0) throw IOException("socket(): ${err()}")
        try {
            val one = alloc<IntVar>().apply { value = 1 }
            ok(setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, one.ptr, sizeOf<IntVar>().convert()), "SO_NOSIGPIPE")
            ok(setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, one.ptr, sizeOf<IntVar>().convert()), "TCP_NODELAY")
            val flags = fcntl(fd, F_GETFL, 0)
            ok(flags, "F_GETFL")
            ok(fcntl(fd, F_SETFL, flags or O_NONBLOCK), "F_SETFL")
            val rc = a.sockaddr.usePinned { posixConnect(fd, it.addressOf(0).reinterpret<sockaddr>(), a.sockaddr.size.convert()) }
            if (rc != 0) {
                if (errno != EINPROGRESS) throw IOException("connect: ${err()}")
                val pfd = alloc<pollfd>().apply { this.fd = fd; events = POLLOUT.convert() }
                val start = TimeSource.Monotonic.markNow()
                while (true) {
                    if (cancelled()) throw CancellationException("connect cancelled")
                    val left = timeoutMs - start.elapsedNow().inWholeMilliseconds.toInt()
                    if (left <= 0) throw IOException("connect timed out")
                    val n = posixPoll(pfd.ptr, 1u, minOf(left, 200))
                    if (n > 0) break
                    if (n == 0) continue
                    if (errno != EINTR) throw IOException("poll: ${err()}")
                }
                val soErr = alloc<IntVar>()
                val len = alloc<socklen_tVar>().apply { value = sizeOf<IntVar>().convert() }
                ok(getsockopt(fd, SOL_SOCKET, SO_ERROR, soErr.ptr, len.ptr), "SO_ERROR")
                if (soErr.value != 0) throw IOException("connect: ${strerror(soErr.value)?.toKString()}")
            }
            ok(fcntl(fd, F_SETFL, flags and O_NONBLOCK.inv()), "F_SETFL")
            fun timeout(opt: Int, ms: Int) {
                val tv = alloc<timeval>().apply { tv_sec = (ms / 1000).convert(); tv_usec = ((ms % 1000) * 1000).convert() }
                ok(setsockopt(fd, SOL_SOCKET, opt, tv.ptr, sizeOf<timeval>().convert()), "socket timeout")
            }
            timeout(SO_RCVTIMEO, readTimeoutMs)
            timeout(SO_SNDTIMEO, sendTimeoutMs)
            fd
        } catch (e: Throwable) { platform.posix.close(fd); throw e }
    }

    /** >0：位元組數；0：對端關閉；-1：讀逾時或被訊號打斷（還活著）。 */
    fun recv(fd: Int, buf: ByteArray): Int {
        val n = buf.usePinned { recv(fd, it.addressOf(0), buf.size.convert(), 0).toInt() }
        if (n < 0) {
            val e = errno
            if (e == EAGAIN || e == EWOULDBLOCK || e == EINTR) return -1
            throw IOException("recv: ${err()}")
        }
        return n
    }

    /** 送完為止；送不出去（逾時或斷線）丟例外。 */
    fun sendAll(fd: Int, bytes: ByteArray) {
        var off = 0
        bytes.usePinned { p ->
            while (off < bytes.size) {
                val n = send(fd, p.addressOf(off), (bytes.size - off).convert(), 0).toInt()
                if (n < 0 && errno == EINTR) continue
                if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) throw IOException("send timed out")
                if (n <= 0) throw IOException("send: ${err()}")
                off += n
            }
        }
    }

    /** 叫醒卡在這個 fd 上的 recv／send（之後都會立刻返回），但 fd 本身還沒釋放。 */
    fun wake(fd: Int) { shutdown(fd, SHUT_RDWR) }

    fun close(fd: Int) { platform.posix.close(fd) }

    private fun ok(rc: Int, what: String) { if (rc < 0) throw IOException("$what: ${err()}") }

    private fun err() = strerror(errno)?.toKString() ?: "errno $errno"
}

/**
 * ECU 的 TCP 6666（iPad）。行為同桌面版的 xb.link.TcpTransport：讀逾時只是讓協程能被取消。
 * fd 由這裡統一管理：每次收送先登記，[close] 之後不再開始新的收送，用 shutdown 叫醒進行中的，
 * 等最後一個收送退出才真的 close（只 close 一次），不會有收送用到已關閉、又被系統重用的 fd。
 */
internal class PosixTcpTransport private constructor(private val fd: Int) : Transport {
    private val buf = ByteArray(8192)
    private val lock = NSLock()
    private var closed = false
    private var users = 0
    private var released = false

    /** 登記一次收送；已關閉回 null（不呼叫 [block]）。 */
    private inline fun <T> use(block: (Int) -> T): T? {
        lock.lock()
        val open = !closed
        if (open) users++
        lock.unlock()
        if (!open) return null
        try { return block(fd) } finally { release() }
    }

    /** 還回一次借用；關閉後最後一個還的人負責 close（只 close 一次）。 */
    private fun release() {
        lock.lock()
        users--
        val last = closed && users == 0 && !released
        if (last) released = true
        lock.unlock()
        if (last) Posix.close(fd)
    }

    override suspend fun send(bytes: ByteArray) = withContext(Dispatchers.IO) {
        use { Posix.sendAll(it, bytes) } ?: throw IOException("Socket closed")
    }

    /** 切到 I/O 執行緒、借到還開著的 fd 之後，寫入之前才回報交付：排在切換前被取消、或連線已關的，都沒送、也不回報。 */
    override suspend fun send(bytes: ByteArray, onDelivering: () -> Unit) = withContext(Dispatchers.IO) {
        use { ensureActive(); onDelivering(); Posix.sendAll(it, bytes) } ?: throw IOException("Socket closed")
    }

    override suspend fun receive(): ByteArray? = withContext(Dispatchers.IO) {
        while (true) {
            val n = use { Posix.recv(it, buf) } ?: return@withContext null
            if (n > 0) return@withContext buf.copyOf(n)
            if (n == 0) return@withContext null
            ensureActive()
        }
        @Suppress("UNREACHABLE_CODE") null
    }

    override fun close() {
        lock.lock()
        if (closed) { lock.unlock(); return }
        closed = true
        val idle = users == 0
        // shutdown 本身也算一次借用：它做完之前，最後一個收送退出也不會 close，fd 不會先被系統重用
        if (idle) released = true else users++
        lock.unlock()
        if (idle) { Posix.close(fd); return }
        try { Posix.wake(fd) } finally { release() }
    }

    /** 連線工作與呼叫端之間的 socket 交接：只有一邊會拿到；呼叫端放棄之後再交過來的會被拒（工作自己關）。 */
    private class Handoff {
        private val lock = NSLock()
        private var abandoned = false
        private var ready: PosixTcpTransport? = null
        private inline fun <T> locked(block: () -> T): T { lock.lock(); try { return block() } finally { lock.unlock() } }
        /** 工作連上了：交給呼叫端。呼叫端已經放棄就回 false。 */
        fun offer(t: PosixTcpTransport): Boolean = locked { if (abandoned) false else { ready = t; true } }
        /** 呼叫端拿走（沒有就 null）。 */
        fun take(): PosixTcpTransport? = locked { ready.also { ready = null } }
        /** 呼叫端不等了：之後的 [offer] 都拒絕；已經交過來、還沒拿走的回給呼叫端關。 */
        fun abandon(): PosixTcpTransport? = locked { abandoned = true; ready.also { ready = null } }
    }

    companion object {
        /**
         * 名稱解析專用的執行緒（最多 2 條）：getaddrinfo 會阻塞、也不能中途取消。連續重試、DNS 沒回應時，
         * 卡住的解析只會佔住這 2 條，不會一直吃掉共用的 I/O 執行緒；後來的請求在這裡排隊，排隊時間算在呼叫端的期限內。
         */
        private val resolver = Dispatchers.IO.limitedParallelism(2)
        /** 連線（非阻塞 connect＋poll，每 200 ms 看取消）專用，最多 2 條。 */
        private val connector = Dispatchers.IO.limitedParallelism(2)

        /**
         * 整段（解析＋排隊＋逐個位址連線）共用 [timeoutMs] 的期限，呼叫端最多等這麼久。
         * 數字 IP（ECU 一律是）直接在這裡解析，不排在可能被卡住的 DNS 執行緒後面；名稱才交給 [resolver]。
         * 解析與連線都放在獨立的工作裡，呼叫端用同一個期限等；超過就取消它們（還在排隊的不會再執行；卡在 getaddrinfo 的
         * 會在它自己返回後結束；連線每 200 ms 看一次有沒有被取消），之後才連上的 socket 由連線工作自己關（[Handoff]），不留沒人關的 fd。
         */
        @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        suspend fun connect(host: String, port: Int, timeoutMs: Int = 4000): PosixTcpTransport {
            val deadline = TimeSource.Monotonic.markNow() + timeoutMs.milliseconds
            fun left(): Long = maxOf(0L, -deadline.elapsedNow().inWholeMilliseconds)
            val addrs = Posix.numeric(host, port).ifEmpty {
                val lookup = kotlinx.coroutines.GlobalScope.async(resolver) { Posix.resolve(host, port) }
                try {
                    kotlinx.coroutines.withTimeoutOrNull(left()) { lookup.await() }
                        ?: run { lookup.cancel(); throw IOException("Cannot resolve $host within $timeoutMs ms") }
                } catch (e: CancellationException) { lookup.cancel(); throw e }
            }
            // socket 的所有權明確交接（[Handoff]）：連線工作連上後交給呼叫端；呼叫端已經放棄（逾時、被取消）就由工作自己關。
            // 不靠工作的完成狀態判斷——工作連上之後才被取消時，async 會以「取消」結束，但 socket 已經開了
            val handoff = Handoff()
            val conn = kotlinx.coroutines.GlobalScope.async(connector) {
                val job = coroutineContext[kotlinx.coroutines.Job]
                val t = PosixTcpTransport(Posix.connect(addrs, deadline, { job?.isActive == false }))
                if (!handoff.offer(t)) t.close()
            }
            /** 不等了：取消工作；已經交過來、還沒拿走的關掉，之後才連上的工作自己關。 */
            fun abandon() { conn.cancel(); handoff.abandon()?.close() }
            val done = try {
                kotlinx.coroutines.withTimeoutOrNull(left()) { conn.await(); true }
            } catch (e: CancellationException) { abandon(); throw e }
            if (done == null) { abandon(); throw IOException("Cannot connect to $host:$port within $timeoutMs ms") }
            return handoff.take() ?: run { abandon(); throw IOException("Cannot connect to $host:$port: cancelled") }
        }
    }
}
