package com.aurallis.core

import android.content.Context
import android.media.MediaDataSource
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.LinkedHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/**
 * Buffered HTTP/HTTPS MediaDataSource for UPnP AV Renderer streams (Qobuz, TIDAL, BubbleUPnP, mconnect, LAN DLNA).
 *
 * - Supports HTTP Range random-access with an 8 MB LRU RAM page cache + background read-ahead prefetcher
 *   (identical JNI readAt signature to SmbBufferedSource for bit-exact C++ FLAC/WAV/AIFF/DSF decoding).
 * - Automatically falls back to a background-buffered sequential cache stream for chunked / non-Range servers.
 */
class HttpBufferedSource(
    private val context: Context,
    private val streamUrl: String,
    private val protocolInfoHint: String = "",
    private val maxCachedPages: Int = 32 // 32 * 256 KB = 8 MB RAM
) : MediaDataSource() {

    companion object {
        private const val PAGE_SIZE = 256 * 1024
        private const val PREFETCH_AHEAD_PAGES = 12 // 3 MB read-ahead
        private const val CONNECT_TIMEOUT_MS = 12_000
        private const val READ_TIMEOUT_MS = 20_000
        private const val MAX_REDIRECTS = 6
    }

    private val closed = AtomicBoolean(false)
    private val cacheLock = Object()
    private val seqLock = Object()

    @Volatile private var totalSizeBytes: Long = -1L
    @Volatile private var rangeSupported: Boolean = false
    @Volatile private var contentTypeHeader: String = ""
    @Volatile private var resolvedUrl: String = streamUrl
    @Volatile private var readCursorPage: Long = 0L

    private val pageCache = object : LinkedHashMap<Long, ByteArray>(maxCachedPages + 4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?): Boolean {
            return size > maxCachedPages
        }
    }
    private val inFlightPages = HashSet<Long>()
    private var prefetchThread: Thread? = null

    // Sequential streaming fallback (for servers without Content-Length / Range)
    @Volatile private var seqCacheFile: File? = null
    @Volatile private var seqRafRead: RandomAccessFile? = null
    @Volatile private var seqBytesWritten: Long = 0L
    @Volatile private var seqEof: Boolean = false
    @Volatile private var seqError: Throwable? = null
    private var seqDownloadThread: Thread? = null

    val detectedExtension: String
        get() = inferExtension(resolvedUrl, contentTypeHeader, protocolInfoHint)

    fun open(): Long {
        val conn = openHttpConnection(streamUrl, rangeStart = 0L, rangeEnd = PAGE_SIZE - 1L)
        val code = conn.responseCode
        resolvedUrl = conn.url?.toString() ?: streamUrl
        contentTypeHeader = conn.contentType ?: ""

        if (code == HttpURLConnection.HTTP_PARTIAL) {
            // 206 Partial Content: Range supported!
            val cr = conn.getHeaderField("Content-Range") ?: ""
            val total = cr.substringAfter('/', "").trim().toLongOrNull() ?: -1L
            val page0 = conn.inputStream.use { readAllUpTo(it, PAGE_SIZE) }
            conn.disconnect()

            if (total > 0L) {
                totalSizeBytes = total
                rangeSupported = true
                synchronized(cacheLock) {
                    pageCache[0L] = page0
                    cacheLock.notifyAll()
                }
                startPrefetcher()
                DiagnosticLogger.log("UPNP", "HTTP Range stream opened: total=${total}B ext=$detectedExtension")
                return total
            }
        } else if (code in 200..299) {
            val contentLen = conn.contentLengthLong
            val acceptRanges = conn.getHeaderField("Accept-Ranges") ?: ""
            if (contentLen > 0L && acceptRanges.contains("bytes", ignoreCase = true)) {
                val page0 = conn.inputStream.use { readAllUpTo(it, min(PAGE_SIZE.toLong(), contentLen).toInt()) }
                conn.disconnect()
                totalSizeBytes = contentLen
                rangeSupported = true
                synchronized(cacheLock) {
                    pageCache[0L] = page0
                    cacheLock.notifyAll()
                }
                startPrefetcher()
                DiagnosticLogger.log("UPNP", "HTTP Range(200) stream opened: total=${contentLen}B ext=$detectedExtension")
                return contentLen
            } else {
                // Non-Range stream: stream into a background temp cache file so random seeks/headers work!
                totalSizeBytes = contentLen
                rangeSupported = false
                startSequentialReader(conn)
                DiagnosticLogger.log("UPNP", "HTTP sequential stream opened: len=${contentLen}B ext=$detectedExtension")
                return totalSizeBytes
            }
        } else {
            conn.disconnect()
            throw IOException("HTTP stream error ($code)")
        }

        // Fallback if 206 lacked total length
        totalSizeBytes = -1L
        rangeSupported = false
        val fullConn = openHttpConnection(resolvedUrl, rangeStart = -1L, rangeEnd = -1L)
        if (fullConn.responseCode !in 200..299) {
            val c = fullConn.responseCode
            fullConn.disconnect()
            throw IOException("HTTP stream fallback error ($c)")
        }
        totalSizeBytes = fullConn.contentLengthLong
        startSequentialReader(fullConn)
        return totalSizeBytes
    }

    private fun openHttpConnection(urlStr: String, rangeStart: Long, rangeEnd: Long): HttpURLConnection {
        var currentUrl = urlStr
        for (hop in 0..MAX_REDIRECTS) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("User-Agent", "AurallisCore-Android/1.0 UPnP/1.0")
                setRequestProperty("Accept", "*/*")
                if (rangeStart >= 0L && rangeEnd >= rangeStart) {
                    setRequestProperty("Range", "bytes=$rangeStart-$rangeEnd")
                }
            }
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw IOException("Empty HTTP redirect")
                currentUrl = URL(URL(currentUrl), loc).toString()
                continue
            }
            return conn
        }
        throw IOException("Too many HTTP redirects")
    }

    private fun readAllUpTo(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val out = ByteArray(maxBytes)
        var off = 0
        while (off < maxBytes && !closed.get()) {
            val n = input.read(out, off, maxBytes - off)
            if (n <= 0) break
            off += n
        }
        return if (off == maxBytes) out else out.copyOf(off)
    }

    private fun startPrefetcher() {
        if (prefetchThread != null) return
        prefetchThread = Thread({
            while (!closed.get()) {
                val total = totalSizeBytes
                if (total <= 0L) break
                val maxPage = (total - 1L) / PAGE_SIZE
                val base = readCursorPage
                var targetPage = -1L
                synchronized(cacheLock) {
                    for (delta in 0..PREFETCH_AHEAD_PAGES) {
                        val p = base + delta
                        if (p > maxPage) break
                        if (!pageCache.containsKey(p) && !inFlightPages.contains(p)) {
                            targetPage = p
                            break
                        }
                    }
                }
                if (targetPage >= 0L) {
                    try {
                        fetchAndCachePage(targetPage)
                    } catch (_: Throwable) {
                        try { Thread.sleep(150) } catch (_: InterruptedException) { break }
                    }
                } else {
                    synchronized(cacheLock) {
                        if (!closed.get()) {
                            try { cacheLock.wait(250) } catch (_: InterruptedException) {}
                        }
                    }
                }
            }
        }, "AurallisHttpPrefetch").apply {
            isDaemon = true
            start()
        }
    }

    private fun fetchAndCachePage(pageIndex: Long): ByteArray {
        synchronized(cacheLock) {
            pageCache[pageIndex]?.let { return it }
            while (inFlightPages.contains(pageIndex) && !closed.get()) {
                try { cacheLock.wait(50) } catch (_: InterruptedException) {}
                pageCache[pageIndex]?.let { return it }
            }
            if (closed.get()) return ByteArray(0)
            inFlightPages.add(pageIndex)
        }

        try {
            val start = pageIndex * PAGE_SIZE
            val end = min(start + PAGE_SIZE - 1L, totalSizeBytes - 1L)
            if (start >= totalSizeBytes || end < start) return ByteArray(0)
            val wantLen = (end - start + 1L).toInt()
            var lastErr: Throwable? = null
            for (attempt in 0..1) {
                if (closed.get()) return ByteArray(0)
                try {
                    val conn = openHttpConnection(resolvedUrl, start, end)
                    try {
                        val code = conn.responseCode
                        if (code != HttpURLConnection.HTTP_PARTIAL && code !in 200..299) {
                            throw IOException("HTTP page fetch failed ($code)")
                        }
                        val data = conn.inputStream.use { readAllUpTo(it, wantLen) }
                        synchronized(cacheLock) {
                            pageCache[pageIndex] = data
                        }
                        return data
                    } finally {
                        conn.disconnect()
                    }
                } catch (t: Throwable) {
                    lastErr = t
                    if (attempt == 0 && !closed.get()) {
                        try { Thread.sleep(120) } catch (_: InterruptedException) {}
                    }
                }
            }
            throw (lastErr ?: IOException("HTTP page fetch error"))
        } finally {
            synchronized(cacheLock) {
                inFlightPages.remove(pageIndex)
                cacheLock.notifyAll()
            }
        }
    }

    private fun startSequentialReader(conn: HttpURLConnection) {
        val dir = File(context.cacheDir, "upnp_stream").apply { mkdirs() }
        dir.listFiles()?.forEach { try { it.delete() } catch (_: Throwable) {} }
        val file = File(dir, "stream_${System.currentTimeMillis()}.bin")
        file.createNewFile()
        seqCacheFile = file
        seqRafRead = RandomAccessFile(file, "r")

        seqDownloadThread = Thread({
            try {
                RandomAccessFile(file, "rw").use { writer ->
                    conn.inputStream.use { input ->
                        val buf = ByteArray(64 * 1024)
                        while (!closed.get()) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            writer.write(buf, 0, n)
                            synchronized(seqLock) {
                                seqBytesWritten += n
                                seqLock.notifyAll()
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                if (!closed.get()) {
                    synchronized(seqLock) { seqError = t }
                }
            } finally {
                try { conn.disconnect() } catch (_: Throwable) {}
                synchronized(seqLock) {
                    seqEof = true
                    if (totalSizeBytes < 0L) totalSizeBytes = seqBytesWritten
                    seqLock.notifyAll()
                }
            }
        }, "AurallisHttpSeq").apply {
            isDaemon = true
            start()
        }

        // Wait briefly for initial header bytes (up to 64 KB or EOF)
        val deadline = System.currentTimeMillis() + 5000L
        synchronized(seqLock) {
            while (!closed.get() && !seqEof && seqBytesWritten < 65536L && System.currentTimeMillis() < deadline) {
                try { seqLock.wait(50) } catch (_: InterruptedException) { break }
            }
        }
    }

    override fun getSize(): Long = totalSizeBytes

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (closed.get() || size <= 0) return 0
        if (position < 0L) return -1

        if (rangeSupported) {
            val total = totalSizeBytes
            if (total <= 0L || position >= total) return -1
            val toRead = min(size.toLong(), total - position).toInt()
            var copied = 0
            var pos = position
            while (copied < toRead && !closed.get()) {
                val pageIdx = pos / PAGE_SIZE
                val pageOff = (pos % PAGE_SIZE).toInt()
                readCursorPage = pageIdx
                synchronized(cacheLock) { cacheLock.notifyAll() }
                val page = try {
                    fetchAndCachePage(pageIdx)
                } catch (_: Throwable) {
                    if (copied > 0) return copied else return -1
                }
                if (pageOff >= page.size) break
                val take = min(toRead - copied, page.size - pageOff)
                System.arraycopy(page, pageOff, buffer, offset + copied, take)
                copied += take
                pos += take
            }
            return if (copied > 0) copied else -1
        } else {
            // Sequential cached stream
            synchronized(seqLock) {
                while (!closed.get() && !seqEof && seqBytesWritten <= position) {
                    try { seqLock.wait(100) } catch (_: InterruptedException) { return -1 }
                }
                if (closed.get()) return -1
                if (position >= seqBytesWritten) {
                    return if (seqEof) -1 else 0
                }
            }
            val raf = seqRafRead ?: return -1
            synchronized(raf) {
                raf.seek(position)
                val avail = (seqBytesWritten - position).coerceAtLeast(0L)
                val want = min(size.toLong(), avail).toInt()
                if (want <= 0) return if (seqEof) -1 else 0
                val n = raf.read(buffer, offset, want)
                return if (n <= 0 && seqEof) -1 else n
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(cacheLock) {
            pageCache.clear()
            cacheLock.notifyAll()
        }
        synchronized(seqLock) {
            seqLock.notifyAll()
        }
        try { prefetchThread?.interrupt() } catch (_: Throwable) {}
        try { seqDownloadThread?.interrupt() } catch (_: Throwable) {}
        try { seqRafRead?.close() } catch (_: Throwable) {}
        seqRafRead = null
        try { seqCacheFile?.delete() } catch (_: Throwable) {}
        seqCacheFile = null
    }

    private fun inferExtension(url: String, contentType: String, protocolInfo: String): String {
        val ct = (contentType + " " + protocolInfo).lowercase()
        when {
            ct.contains("flac") -> return "flac"
            ct.contains("dsf") -> return "dsf"
            ct.contains("dff") || ct.contains("dsdiff") -> return "dff"
            ct.contains("wav") || ct.contains("wave") -> return "wav"
            ct.contains("aiff") || ct.contains("aifc") -> return "aiff"
            ct.contains("alac") || ct.contains("mp4") || ct.contains("m4a") || ct.contains("aac") -> return "m4a"
            ct.contains("mpeg") || ct.contains("mp3") -> return "mp3"
            ct.contains("ogg") || ct.contains("opus") -> return "ogg"
        }
        val path = url.substringBefore('?').substringBefore('#')
        val ext = path.substringAfterLast('.', "").lowercase()
        if (ext in setOf("flac", "wav", "aiff", "aif", "aifc", "dsf", "dff", "mp3", "m4a", "aac", "ogg", "opus")) {
            return ext
        }
        return "flac"
    }
}
