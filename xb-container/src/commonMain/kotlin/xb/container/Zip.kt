package xb.container

import okio.Buffer
import okio.Deflater
import okio.DeflaterSink
import okio.FileHandle
import okio.IOException
import okio.Inflater
import okio.InflaterSource
import okio.Source
import okio.Timeout
import okio.buffer

/** 可以從任意位置讀的資料：檔案或記憶體。ZIP 讀取用；巢狀的 STORED 成員也是一段這種資料，不必複製。 */
interface RandomRead {
    val size: Long

    /** 從 [offset] 讀滿 [count] 個位元組到 [dst]；讀不滿就丟 [IOException]。 */
    fun readFully(offset: Long, dst: ByteArray, dstOffset: Int = 0, count: Int = dst.size - dstOffset)

    /** 其中一段；範圍超出就丟 [IOException]。 */
    fun slice(offset: Long, length: Long): RandomRead {
        if (offset < 0 || length < 0 || offset > size || length > size - offset) throw IOException("Range outside the data")
        return SliceRead(this, offset, length)
    }

    fun bytes(offset: Long, count: Int): ByteArray = ByteArray(count).also { readFully(offset, it) }
}

/** 記憶體裡的資料。 */
class BytesRead(private val data: ByteArray) : RandomRead {
    override val size: Long get() = data.size.toLong()
    override fun readFully(offset: Long, dst: ByteArray, dstOffset: Int, count: Int) {
        if (offset < 0 || count < 0 || offset > size || count > size - offset) throw IOException("Unexpected end of data")
        data.copyInto(dst, dstOffset, offset.toInt(), offset.toInt() + count)
    }
}

/** 檔案（okio 的 [FileHandle]，JVM 與 iOS 都有）。關檔由呼叫端負責。 */
class FileHandleRead(private val handle: FileHandle) : RandomRead {
    override val size: Long = handle.size()
    override fun readFully(offset: Long, dst: ByteArray, dstOffset: Int, count: Int) {
        if (offset < 0 || count < 0 || offset > size || count > size - offset) throw IOException("Unexpected end of file")
        var done = 0
        while (done < count) {
            val n = handle.read(offset + done, dst, dstOffset + done, count - done)
            if (n <= 0) throw IOException("Unexpected end of file")
            done += n
        }
    }
}

private class SliceRead(private val parent: RandomRead, private val base: Long, override val size: Long) : RandomRead {
    override fun readFully(offset: Long, dst: ByteArray, dstOffset: Int, count: Int) {
        if (offset < 0 || count < 0 || offset > size || count > size - offset) throw IOException("Unexpected end of data")
        parent.readFully(base + offset, dst, dstOffset, count)
    }
}

/** 把一段 [RandomRead] 當成循序的 okio [Source]（給解壓用）。 */
private class RangeSource(private val data: RandomRead) : Source {
    private var position = 0L
    private val chunk = ByteArray(64 * 1024)
    override fun read(sink: Buffer, byteCount: Long): Long {
        val left = data.size - position
        if (left <= 0) return -1
        val n = minOf(byteCount, left, chunk.size.toLong()).toInt()
        data.readFully(position, chunk, 0, n)
        sink.write(chunk, 0, n)
        position += n
        return n.toLong()
    }
    override fun timeout(): Timeout = Timeout.NONE
    override fun close() {}
}

/**
 * ZIP 讀取：只看中央目錄（大小、位置都以它為準，兼容 STORED＋data descriptor 的官方 XAPK），支援 ZIP64。
 * 不支援加密、多磁碟、STORED／DEFLATED 以外的壓縮法。
 * 成員內容一律實際解一次並算位元組，CRC 與宣告大小都要對；不採信宣告的大小來決定額度。
 */
class ZipArchive private constructor(private val data: RandomRead, val entries: List<Entry>) {
    class Entry internal constructor(
        val name: String,
        val method: Int,
        val crc: Long,
        val compressedSize: Long,
        val size: Long,
        internal val headerOffset: Long,
        internal val flags: Int,
    ) {
        val isDirectory: Boolean get() = name.endsWith('/')
    }

    /** 成員壓縮後的資料範圍（跳過本地標頭）。 */
    private fun raw(e: Entry): RandomRead {
        val h = data.bytes(e.headerOffset, 30)
        if (h.u32le(0) != LOCAL_SIG) throw IOException("Bad local header")
        val start = e.headerOffset + 30 + h.u16le(26) + h.u16le(28)
        return data.slice(start, e.compressedSize)
    }

    private fun requireSupported(e: Entry) {
        if (e.flags and 1 != 0) throw IOException("Encrypted archive members are not supported")
        if (e.method != STORED && e.method != DEFLATED) throw IOException("Unsupported compression method ${e.method}")
        if (e.method == STORED && e.size != e.compressedSize) throw IOException("Stored member size mismatch")
    }

    /**
     * STORED 成員直接當成一段資料（巢狀 APK 用，不複製），先整段算過 CRC 才給。
     * 有壓縮的回 null，請改用 [readBytes]。
     */
    fun storedView(e: Entry, maxBytes: Long): RandomRead? {
        requireSupported(e)
        if (e.method != STORED) return null
        val r = raw(e)
        stream(e, maxBytes) { _, _, _ -> }
        return r
    }

    /** 整個成員的內容。超過 [maxBytes] 就丟例外。 */
    fun readBytes(e: Entry, maxBytes: Long): ByteArray {
        if (maxBytes < 0 || maxBytes > Int.MAX_VALUE) throw IOException("Read limit out of range")
        val out = Buffer()
        stream(e, maxBytes) { b, off, len -> out.write(b, off, len) }
        return out.readByteArray()
    }

    /** 解一次但不留資料（驗 CRC、算位元組），回實際大小。 */
    fun drain(e: Entry, maxBytes: Long): Long = stream(e, maxBytes) { _, _, _ -> }

    /** 一段一段交給 [block]（例如串流算雜湊），驗 CRC，回實際大小。 */
    fun chunks(e: Entry, maxBytes: Long, block: (ByteArray, Int, Int) -> Unit): Long = stream(e, maxBytes, block)

    private inline fun stream(e: Entry, maxBytes: Long, consume: (ByteArray, Int, Int) -> Unit): Long {
        requireSupported(e)
        val crc = Crc32()
        var total = 0L
        val source: Source = if (e.method == STORED) RangeSource(raw(e)) else InflaterSource(RangeSource(raw(e)), Inflater(true) /* nowrap：ZIP 是不帶 zlib 標頭的 raw deflate */)
        val buffered = source.buffer()
        val chunk = ByteArray(64 * 1024)
        try {
            while (true) {
                val n = buffered.read(chunk, 0, chunk.size)
                if (n < 0) break
                if (n == 0) continue
                if (n > maxBytes - total) throw IOException("Archive member exceeds its size limit")
                crc.update(chunk, 0, n)
                consume(chunk, 0, n)
                total += n
            }
        } catch (ex: IOException) {
            throw ex
        } catch (ex: Exception) {
            throw IOException("Corrupt archive member: ${ex.message}")
        } finally {
            buffered.close()
        }
        if (total != e.size) throw IOException("Archive member size mismatch")
        if (crc.value != e.crc) throw IOException("Archive member CRC mismatch")
        return total
    }

    companion object {
        const val STORED = 0
        const val DEFLATED = 8
        private const val LOCAL_SIG = 0x04034b50L
        private const val CENTRAL_SIG = 0x02014b50L
        private const val END_SIG = 0x06054b50L
        private const val END64_SIG = 0x06064b50L
        private const val LOCATOR64_SIG = 0x07064b50L
        private const val MAX_CENTRAL = 64L shl 20

        /** 開一個 ZIP。[maxEntries]：中央目錄最多幾個成員，超過就不讀（防惡意的超大目錄）。 */
        fun open(data: RandomRead, maxEntries: Int): ZipArchive {
            val tailLen = minOf(data.size, 22L + 0xFFFF).toInt()
            if (tailLen < 22) throw IOException("Not a ZIP archive")
            val tailStart = data.size - tailLen
            val tail = data.bytes(tailStart, tailLen)
            var at = -1
            for (i in tailLen - 22 downTo 0) {
                if (tail.u32le(i) == END_SIG && i + 22 + tail.u16le(i + 20) <= tailLen) { at = i; break }
            }
            if (at < 0) throw IOException("Not a ZIP archive")
            if (tail.u16le(at + 4) != 0 || tail.u16le(at + 6) != 0) throw IOException("Multi-disk archives are not supported")
            var count = tail.u16le(at + 10).toLong()
            var cdSize = tail.u32le(at + 12)
            var cdOff = tail.u32le(at + 16)
            val endPos = tailStart + at
            if (count == 0xFFFFL || cdSize == 0xFFFFFFFFL || cdOff == 0xFFFFFFFFL) {
                if (endPos < 20) throw IOException("Bad ZIP64 locator")
                val loc = data.bytes(endPos - 20, 20)
                if (loc.u32le(0) != LOCATOR64_SIG) throw IOException("Bad ZIP64 locator")
                val end64 = loc.u64le(8)
                if (end64 < 0 || end64 > data.size - 56) throw IOException("Bad ZIP64 end record")
                val e = data.bytes(end64, 56)
                if (e.u32le(0) != END64_SIG) throw IOException("Bad ZIP64 end record")
                count = e.u64le(32); cdSize = e.u64le(40); cdOff = e.u64le(48)
            }
            if (count < 0 || count > maxEntries) throw IOException("Too many archive members (limit $maxEntries)")
            if (cdSize < 0 || cdSize > MAX_CENTRAL || cdOff < 0 || cdOff > data.size || cdSize > data.size - cdOff) throw IOException("Bad ZIP central directory")
            val cd = data.bytes(cdOff, cdSize.toInt())
            val entries = ArrayList<Entry>(count.toInt())
            var p = 0
            for (n in 0 until count) {
                if (p + 46 > cd.size || cd.u32le(p) != CENTRAL_SIG) throw IOException("Bad ZIP central directory")
                val flags = cd.u16le(p + 8)
                val method = cd.u16le(p + 10)
                val crc = cd.u32le(p + 16)
                var csize = cd.u32le(p + 20)
                var usize = cd.u32le(p + 24)
                val nlen = cd.u16le(p + 28); val elen = cd.u16le(p + 30); val clen = cd.u16le(p + 32)
                var lho = cd.u32le(p + 42)
                if (p + 46 + nlen + elen + clen > cd.size) throw IOException("Bad ZIP central directory")
                val name = cd.copyOfRange(p + 46, p + 46 + nlen).decodeToString()
                if (usize == 0xFFFFFFFFL || csize == 0xFFFFFFFFL || lho == 0xFFFFFFFFL) {
                    var x = p + 46 + nlen
                    val xEnd = x + elen
                    var found = false
                    while (x + 4 <= xEnd) {
                        val id = cd.u16le(x); val len = cd.u16le(x + 2)
                        if (x + 4 + len > xEnd) break
                        if (id == 1) {
                            var f = x + 4
                            fun next(): Long { if (f + 8 > x + 4 + len) throw IOException("Bad ZIP64 extra field"); return cd.u64le(f).also { f += 8 } }
                            if (usize == 0xFFFFFFFFL) usize = next()
                            if (csize == 0xFFFFFFFFL) csize = next()
                            if (lho == 0xFFFFFFFFL) lho = next()
                            found = true
                            break
                        }
                        x += 4 + len
                    }
                    if (!found) throw IOException("Missing ZIP64 extra field")
                }
                if (usize < 0 || csize < 0 || lho < 0 || lho > data.size - 30) throw IOException("Bad ZIP central directory")
                entries += Entry(name, method, crc, csize, usize, lho, flags)
                p += 46 + nlen + elen + clen
            }
            return ZipArchive(data, entries)
        }
    }
}

/**
 * ZIP 寫入：大小直接寫在本地標頭（不用 data descriptor），檔名標成 UTF-8，時間固定（1980-01-01），
 * 同樣的內容寫出同樣的位元組。總大小超過 [limit] 就丟例外。
 */
internal class ZipWriter(private val limit: Long) {
    private val out = Buffer()
    private val central = Buffer()
    private var count = 0

    fun add(name: String, content: ByteArray, deflate: Boolean) {
        val nameBytes = name.encodeToByteArray()
        if (nameBytes.size > 0xFFFF) throw IOException("Archive member name too long")
        val data = if (deflate) {
            val b = Buffer()
            val sink = DeflaterSink(b, Deflater(-1, true))
            try { sink.write(Buffer().write(content), content.size.toLong()) } finally { sink.close() }
            b.readByteArray()
        } else content
        val method = if (deflate) ZipArchive.DEFLATED else ZipArchive.STORED
        val crc = Crc32.of(content)
        if (content.size.toLong() >= 0xFFFFFFFFL || data.size.toLong() >= 0xFFFFFFFFL || out.size >= 0xFFFFFFFFL) throw IOException("Archive too large")
        val offset = out.size
        out.writeIntLe(0x04034b50).writeShortLe(20).writeShortLe(FLAGS).writeShortLe(method).writeShortLe(DOS_TIME).writeShortLe(DOS_DATE)
            .writeIntLe(crc.toInt()).writeIntLe(data.size).writeIntLe(content.size).writeShortLe(nameBytes.size).writeShortLe(0)
            .write(nameBytes).write(data)
        central.writeIntLe(0x02014b50).writeShortLe(20).writeShortLe(20).writeShortLe(FLAGS).writeShortLe(method).writeShortLe(DOS_TIME).writeShortLe(DOS_DATE)
            .writeIntLe(crc.toInt()).writeIntLe(data.size).writeIntLe(content.size).writeShortLe(nameBytes.size).writeShortLe(0).writeShortLe(0)
            .writeShortLe(0).writeShortLe(0).writeIntLe(0).writeIntLe(offset.toInt()).write(nameBytes)
        count++
        if (count > 0xFFFE) throw IOException("Too many archive members")
        if (out.size + central.size > limit) throw IOException("Archive exceeds its size limit")
    }

    fun finish(): ByteArray {
        val cdOff = out.size
        val cdSize = central.size
        out.writeAll(central)
        out.writeIntLe(0x06054b50).writeShortLe(0).writeShortLe(0).writeShortLe(count).writeShortLe(count)
            .writeIntLe(cdSize.toInt()).writeIntLe(cdOff.toInt()).writeShortLe(0)
        if (out.size > limit) throw IOException("Archive exceeds its size limit")
        return out.readByteArray()
    }

    private companion object {
        const val FLAGS = 0x0800 // 檔名是 UTF-8
        const val DOS_TIME = 0
        const val DOS_DATE = (0 shl 9) or (1 shl 5) or 1 // 1980-01-01
    }
}
