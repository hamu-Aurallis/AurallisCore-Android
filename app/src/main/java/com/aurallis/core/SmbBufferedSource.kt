package com.aurallis.core

import android.media.MediaDataSource
import android.util.Log
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File as SmbFile
import java.io.IOException
import java.util.EnumSet
import java.util.LinkedHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/**
 * Random-access SMB2/SMB3 file streamer with an 8 MB in-RAM paged LRU cache and background
 * read-ahead prefetcher.
 *
 * - Implements Android [MediaDataSource] directly for MediaExtractor (MP3/M4A/AAC/ALAC/OGG/OPUS)
 *   and MediaMetadataRetriever.
 * - Exposes [readAt] with exact JNI signature `(J[BII)I` for C++ AndroidNativeFileReader
 *   (FLAC / WAV / AIFF / DSF bit-exact FP64 streaming without touching local phone storage).
 * - Automatically absorbs Wi-Fi latency spikes and transparently reconnects once on dropped sockets.
 */
class SmbBufferedSource(
    private val config: SmbServerConfig,
    private val smbRelativePath: String,
    private val enablePrefetch: Boolean = true,
    private val maxCachedPages: Int = if (enablePrefetch) 32 else 4 // 32 * 256 KB = 8 MB RAM
) : MediaDataSource() {

    companion object {
        private const val TAG = "AurallisSmbSrc"
        private const val PAGE_SIZE = 256 * 1024 // 256 KB per SMB2 multi-credit read
        private const val PREFETCH_AHEAD_PAGES = 16 // 4 MB continuous look-ahead
    }

    private val closed = AtomicBoolean(false)
    private val smbIoLock = Any()
    private val cacheLock = Object()

    @Volatile private var connection: Connection? = null
    @Volatile private var session: Session? = null
    @Volatile private var share: DiskShare? = null
    @Volatile private var smbFile: SmbFile? = null
    @Volatile private var fileSizeBytes: Long = -1L

    // LRU cache of pageIndex -> ByteArray (guarded by cacheLock)
    private val pageCache = object : LinkedHashMap<Long, ByteArray>(maxCachedPages + 4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?): Boolean {
            return size > maxCachedPages
        }
    }
    private val inFlightPages = HashSet<Long>()
    @Volatile private var readCursorPage: Long = 0L
    private var prefetchThread: Thread? = null

    /**
     * Opens the SMB file handle, obtains exact byte size, and starts background read-ahead prefetching.
     */
    fun open(): Long {
        synchronized(smbIoLock) {
            openHandleLocked()
        }
        val total = fileSizeBytes
        if (enablePrefetch && total > 0L) {
            // Synchronously warm page 0 (header/metadata) so initial codec open is instantaneous
            fetchAndCachePage(0L)
            startPrefetcher()
        }
        return total
    }

    private fun openHandleLocked() {
        closeHandleOnlyLocked()
        val conn = SmbClientManager.connectLan(config)
        try {
            val sess = SmbClientManager.authenticate(conn, config)
            val disk = sess.connectShare(config.shareName) as? DiskShare
                ?: throw IOException("共有「${config.shareName}」を開けません")
            val normPath = smbRelativePath.replace('/', '\\').trimStart('\\')
            val f = disk.openFile(
                normPath,
                EnumSet.of(AccessMask.GENERIC_READ),
                null,
                EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE, SMB2ShareAccess.FILE_SHARE_DELETE),
                SMB2CreateDisposition.FILE_OPEN,
                null
            )
            val len = f.fileInformation.standardInformation.endOfFile
            connection = conn
            session = sess
            share = disk
            smbFile = f
            fileSizeBytes = len
        } catch (t: Throwable) {
            try { conn.close() } catch (_: Throwable) {}
            throw t
        }
    }

    private fun closeHandleOnlyLocked() {
        try { smbFile?.close() } catch (_: Throwable) {}
        smbFile = null
        try { share?.close() } catch (_: Throwable) {}
        share = null
        try { session?.close() } catch (_: Throwable) {}
        session = null
        try { connection?.close() } catch (_: Throwable) {}
        connection = null
    }

    private fun startPrefetcher() {
        if (prefetchThread != null) return
        prefetchThread = Thread({
            while (!closed.get()) {
                val total = fileSizeBytes
                if (total <= 0L) break
                val maxPage = (total - 1L) / PAGE_SIZE
                var targetPage = -1L

                synchronized(cacheLock) {
                    val base = readCursorPage.coerceIn(0L, maxPage)
                    val end = min(maxPage, base + PREFETCH_AHEAD_PAGES)
                    for (p in base..end) {
                        if (!pageCache.containsKey(p) && !inFlightPages.contains(p)) {
                            targetPage = p
                            inFlightPages.add(p)
                            break
                        }
                    }
                    if (targetPage < 0L) {
                        try {
                            cacheLock.wait(200L)
                        } catch (_: InterruptedException) {
                            return@Thread
                        }
                    }
                }

                if (targetPage >= 0L && !closed.get()) {
                    var data: ByteArray? = null
                    try {
                        data = readPageFromSmbWithRetry(targetPage)
                    } catch (t: Throwable) {
                        if (!closed.get()) {
                            Log.w(TAG, "Prefetch page $targetPage failed: ${t.message}")
                        }
                    }
                    synchronized(cacheLock) {
                        inFlightPages.remove(targetPage)
                        if (data != null && !closed.get()) {
                            pageCache[targetPage] = data
                        }
                        cacheLock.notifyAll()
                    }
                    if (data == null && !closed.get()) {
                        try { Thread.sleep(150L) } catch (_: InterruptedException) { break }
                    }
                }
            }
        }, "AurallisSmbPrefetch").apply {
            isDaemon = true
            start()
        }
    }

    private fun fetchAndCachePage(pageIdx: Long): ByteArray? {
        if (closed.get()) return null
        val total = fileSizeBytes
        if (total <= 0L) return null
        val pageOffset = pageIdx * PAGE_SIZE
        if (pageOffset >= total) return null

        while (!closed.get()) {
            var shouldFetch = false
            synchronized(cacheLock) {
                pageCache[pageIdx]?.let { return it }
                if (inFlightPages.contains(pageIdx)) {
                    try {
                        cacheLock.wait(250L)
                    } catch (_: InterruptedException) {
                        return null
                    }
                } else {
                    inFlightPages.add(pageIdx)
                    shouldFetch = true
                }
            }
            if (shouldFetch) {
                var fetched: ByteArray? = null
                try {
                    fetched = readPageFromSmbWithRetry(pageIdx)
                } catch (t: Throwable) {
                    if (!closed.get()) {
                        Log.w(TAG, "Read page $pageIdx failed: ${t.message}")
                    }
                }
                synchronized(cacheLock) {
                    inFlightPages.remove(pageIdx)
                    if (fetched != null && !closed.get()) {
                        pageCache[pageIdx] = fetched
                    }
                    cacheLock.notifyAll()
                }
                return fetched
            }
        }
        return null
    }

    private fun readPageFromSmbWithRetry(pageIdx: Long): ByteArray? {
        val total = fileSizeBytes
        val offset = pageIdx * PAGE_SIZE
        if (offset >= total || closed.get()) return null
        val want = min(PAGE_SIZE.toLong(), total - offset).toInt()
        if (want <= 0) return ByteArray(0)

        for (attempt in 0..1) {
            if (closed.get()) return null
            try {
                return synchronized(smbIoLock) {
                    if (closed.get()) return@synchronized null
                    if (smbFile == null) openHandleLocked()
                    val f = smbFile ?: return@synchronized null
                    val buf = ByteArray(want)
                    var filled = 0
                    while (filled < want && !closed.get()) {
                        val n = f.read(buf, offset + filled, filled, want - filled)
                        if (n <= 0) break
                        filled += n
                    }
                    if (filled == want) buf else buf.copyOf(filled)
                }
            } catch (t: Throwable) {
                if (closed.get()) return null
                Log.w(TAG, "SMB read retry=$attempt off=$offset err=${t.message}")
                if (attempt == 0) {
                    // Transparent single reconnect on broken Wi-Fi socket
                    try {
                        synchronized(smbIoLock) {
                            if (!closed.get()) openHandleLocked()
                        }
                    } catch (_: Throwable) {}
                } else {
                    throw t
                }
            }
        }
        return null
    }

    override fun getSize(): Long = fileSizeBytes

    /**
     * Thread-safe random-access read used by BOTH MediaExtractor (MediaDataSource)
     * and C++ AndroidNativeFileReader (via JNI).
     */
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (closed.get() || size <= 0) return 0
        val total = fileSizeBytes
        if (total < 0L || position < 0L) return -1
        if (position >= total) return -1

        val toRead = min(size.toLong(), total - position).toInt()
        if (toRead <= 0) return -1

        val startPage = position / PAGE_SIZE
        if (startPage != readCursorPage) {
            readCursorPage = startPage
            synchronized(cacheLock) { cacheLock.notifyAll() }
        }

        var copied = 0
        var curPos = position
        while (copied < toRead && !closed.get()) {
            val pageIdx = curPos / PAGE_SIZE
            val inPageOff = (curPos % PAGE_SIZE).toInt()
            val pageData = fetchAndCachePage(pageIdx) ?: break
            if (inPageOff >= pageData.size) break
            val take = min(toRead - copied, pageData.size - inPageOff)
            System.arraycopy(pageData, inPageOff, buffer, offset + copied, take)
            copied += take
            curPos += take
            readCursorPage = curPos / PAGE_SIZE
            if (pageData.size < PAGE_SIZE) break // Hit actual EOF
        }
        if (enablePrefetch) {
            synchronized(cacheLock) { cacheLock.notifyAll() }
        }
        return if (copied > 0) copied else -1
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(cacheLock) {
            pageCache.clear()
            inFlightPages.clear()
            cacheLock.notifyAll()
        }
        prefetchThread?.interrupt()
        prefetchThread = null
        synchronized(smbIoLock) {
            closeHandleOnlyLocked()
        }
    }
}
