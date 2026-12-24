package com.aurallis.core

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ImpersonationLevel
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.security.bc.BCSecurityProvider
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.NamedPipe
import com.hierynomus.smbj.share.PipeShare
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.EnumSet
import java.util.concurrent.TimeUnit

/**
 * Core LAN-only SMB2/SMB3 manager for Aurallis Core:
 * - Connects strictly to validated LAN/private hosts via smbj + BouncyCastle provider.
 * - Enumerates user-visible disk shares via DCE/RPC IPC$\srvsvc NetrShareEnum (Level 1) without extra RPC deps.
 * - Browses share subdirectories, scans audio libraries rapidly (including folder cover art & Hi-Res probing),
 *   caches scanned track indexes & album artwork thumbnails locally, and extracts embedded cover art efficiently.
 */
object SmbClientManager {
    private const val TAG = "AurallisSmb"
    private const val PREF_SERVERS_JSON = "smb_servers_json_v1"

    private val supportedAudioExts = setOf(
        "wav", "wave", "flac", "dsf", "dff", "aif", "aiff", "aifc", "mp3", "m4a", "aac", "ogg", "opus"
    )
    private val coverFilePriority = listOf(
        "cover.jpg", "cover.jpeg", "cover.png",
        "folder.jpg", "folder.jpeg", "folder.png",
        "front.jpg", "front.jpeg", "front.png",
        "album.jpg", "album.jpeg", "album.png",
        "artwork.jpg", "artwork.png"
    )

    private val client: SMBClient by lazy {
        val cfg = SmbConfig.builder()
            .withSecurityProvider(BCSecurityProvider())
            .withMultiProtocolNegotiate(true)
            .withDfsEnabled(false)
            .withReadBufferSize(1024 * 1024)
            .withWriteBufferSize(1024 * 1024)
            .withTransactBufferSize(65536)
            .withTimeout(30, TimeUnit.SECONDS)
            .withSoTimeout(45, TimeUnit.SECONDS)
            .build()
        SMBClient(cfg)
    }

    // ---- Server Config Persistence (passwords encrypted via AndroidKeyStore AES-GCM) ----

    fun loadSavedServers(context: Context): List<SmbServerConfig> {
        val prefs = context.getSharedPreferences("aurallis_prefs", Context.MODE_PRIVATE)
        val raw = prefs.getString(PREF_SERVERS_JSON, null) ?: return emptyList()
        val out = mutableListOf<SmbServerConfig>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id", "")
                val host = obj.optString("host", "")
                val share = obj.optString("shareName", "")
                if (id.isBlank() || host.isBlank() || share.isBlank()) continue
                out.add(
                    SmbServerConfig(
                        id = id,
                        label = obj.optString("label", ""),
                        host = host,
                        port = obj.optInt("port", 445).coerceIn(1, 65535),
                        shareName = share,
                        subPath = obj.optString("subPath", ""),
                        username = obj.optString("username", ""),
                        password = SmbSecurity.decryptSecret(obj.optString("passwordEnc", "")),
                        domain = obj.optString("domain", ""),
                        guest = obj.optBoolean("guest", false),
                        enabled = obj.optBoolean("enabled", true)
                    )
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to load saved SMB servers: ${t.message}")
        }
        return out
    }

    fun saveServers(context: Context, servers: List<SmbServerConfig>) {
        try {
            val arr = JSONArray()
            for (s in servers) {
                val obj = JSONObject()
                obj.put("id", s.id)
                obj.put("label", s.label)
                obj.put("host", s.host)
                obj.put("port", s.port)
                obj.put("shareName", s.shareName)
                obj.put("subPath", s.subPath)
                obj.put("username", s.username)
                obj.put("passwordEnc", SmbSecurity.encryptSecret(s.password))
                obj.put("domain", s.domain)
                obj.put("guest", s.guest)
                obj.put("enabled", s.enabled)
                arr.put(obj)
            }
            context.getSharedPreferences("aurallis_prefs", Context.MODE_PRIVATE).edit()
                .putString(PREF_SERVERS_JSON, arr.toString())
                .apply()
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to save SMB servers: ${t.message}")
        }
    }

    // ---- Scanned Track Index Disk Cache (NDJSON streaming for 10k-100k+ tracks without OOM) ----

    private fun indexCacheFile(context: Context, cacheId: String): File {
        val safe = cacheId.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(context.filesDir, "smb_index_$safe.json")
    }

    fun saveTrackIndexCache(context: Context, cacheId: String, tracks: List<TrackItem>) {
        val tmp = File(context.filesDir, "smb_index_${cacheId.replace(Regex("[^A-Za-z0-9._-]"), "_")}.tmp")
        val dst = indexCacheFile(context, cacheId)
        try {
            tmp.bufferedWriter(Charsets.UTF_8, 65536).use { w ->
                for (t in tracks) {
                    val o = JSONObject()
                    o.put("uri", t.uri.toString())
                    o.put("title", t.title)
                    o.put("artist", t.artist)
                    o.put("album", t.album)
                    if (t.albumArtist.isNotBlank()) o.put("aa", t.albumArtist)
                    o.put("fileName", t.fileName)
                    o.put("ext", t.extension)
                    o.put("folder", t.folderName)
                    val rel = JSONArray()
                    t.relativePath.forEach { rel.put(it) }
                    o.put("rel", rel)
                    o.put("tn", t.trackNumber)
                    if (t.discNumber > 0) o.put("dn", t.discNumber)
                    if (t.year.isNotBlank()) o.put("yr", t.year)
                    if (t.genre.isNotBlank()) o.put("gn", t.genre)
                    o.put("dur", t.durationMs)
                    o.put("sr", t.sampleRate)
                    o.put("bps", t.bitsPerSample)
                    if (!t.smbServerId.isNullOrBlank()) o.put("smbId", t.smbServerId)
                    if (!t.smbPath.isNullOrBlank()) o.put("smbPath", t.smbPath)
                    if (t.smbFileSize > 0L) o.put("sz", t.smbFileSize)
                    if (!t.smbCoverPath.isNullOrBlank()) o.put("cov", t.smbCoverPath)
                    if (!t.localCoverUri.isNullOrBlank()) o.put("lcov", t.localCoverUri)
                    if (!t.cueSheetUri.isNullOrBlank()) o.put("cue", t.cueSheetUri)
                    if (t.cueStartSec > 0.0) o.put("cs", t.cueStartSec)
                    if (t.cueEndSec > 0.0) o.put("ce", t.cueEndSec)
                    if (t.tagsLoaded) o.put("tl", true)
                    if (t.sourceId.isNotBlank()) o.put("src", t.sourceId)
                    w.write(o.toString())
                    w.newLine()
                }
            }
            if (dst.exists()) dst.delete()
            if (!tmp.renameTo(dst)) {
                tmp.copyTo(dst, overwrite = true)
                tmp.delete()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to write track index cache ($cacheId): ${t.message}")
            try { tmp.delete() } catch (_: Throwable) {}
        }
    }

    fun loadTrackIndexCache(context: Context, cacheId: String, defaultSmbServerId: String? = null): List<TrackItem> {
        val f = indexCacheFile(context, cacheId)
        if (!f.exists() || f.length() == 0L) return emptyList()
        return try {
            val out = ArrayList<TrackItem>(1024)
            fun parseObj(o: JSONObject) {
                val smbPath = o.optString("smbPath", "").takeIf { it.isNotBlank() }
                val smbId = o.optString("smbId", "").takeIf { it.isNotBlank() }
                    ?: if (smbPath != null) (defaultSmbServerId ?: cacheId) else null
                val uriStr = o.optString("uri", "")
                val uri = when {
                    uriStr.isNotBlank() -> Uri.parse(uriStr)
                    smbId != null && smbPath != null -> buildSmbTrackUri(smbId, smbPath)
                    else -> return
                }
                val relArr = o.optJSONArray("rel")
                val rel = ArrayList<String>(relArr?.length() ?: 0)
                if (relArr != null) {
                    for (j in 0 until relArr.length()) {
                        val seg = relArr.optString(j, "")
                        if (seg.isNotBlank()) rel.add(seg)
                    }
                }
                val fileName = o.optString("fileName", smbPath?.substringAfterLast('\\') ?: uri.lastPathSegment ?: "track")
                out.add(
                    TrackItem(
                        uri = uri,
                        title = o.optString("title", fileName.substringBeforeLast('.')),
                        artist = o.optString("artist", ""),
                        album = o.optString("album", ""),
                        albumArtist = o.optString("aa", ""),
                        fileName = fileName,
                        extension = o.optString("ext", fileName.substringAfterLast('.', "").lowercase()),
                        folderName = o.optString("folder", ""),
                        relativePath = rel,
                        trackNumber = o.optInt("tn", 0),
                        discNumber = o.optInt("dn", 0),
                        year = o.optString("yr", ""),
                        genre = o.optString("gn", ""),
                        durationMs = o.optLong("dur", 0L),
                        sampleRate = o.optInt("sr", 0),
                        bitsPerSample = o.optInt("bps", 0),
                        smbServerId = smbId,
                        smbPath = smbPath,
                        smbFileSize = o.optLong("sz", 0L),
                        smbCoverPath = o.optString("cov", "").takeIf { it.isNotBlank() },
                        localCoverUri = o.optString("lcov", "").takeIf { it.isNotBlank() },
                        cueSheetUri = o.optString("cue", "").takeIf { it.isNotBlank() },
                        cueStartSec = o.optDouble("cs", 0.0).takeIf { it.isFinite() && it >= 0.0 } ?: 0.0,
                        cueEndSec = o.optDouble("ce", 0.0).takeIf { it.isFinite() && it >= 0.0 } ?: 0.0,
                        tagsLoaded = o.optBoolean("tl", false),
                        sourceId = o.optString("src", cacheId)
                    )
                )
            }

            f.bufferedReader(Charsets.UTF_8, 65536).use { r ->
                val firstLine = r.readLine() ?: return emptyList()
                val trimmed = firstLine.trimStart()
                if (trimmed.startsWith("[")) {
                    // Backward compatibility with v0.9.1 JSONArray format
                    val rest = r.readText()
                    val arr = JSONArray(firstLine + rest)
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { parseObj(it) }
                    }
                } else {
                    if (trimmed.startsWith("{")) {
                        try { parseObj(JSONObject(trimmed)) } catch (_: Throwable) {}
                    }
                    while (true) {
                        val line = r.readLine() ?: break
                        val s = line.trim()
                        if (s.startsWith("{")) {
                            try { parseObj(JSONObject(s)) } catch (_: Throwable) {}
                        }
                    }
                }
            }
            out
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to read track index cache ($cacheId): ${t.message}")
            emptyList()
        }
    }

    fun deleteTrackIndexCache(context: Context, cacheId: String) {
        try { indexCacheFile(context, cacheId).delete() } catch (_: Throwable) {}
    }

    fun buildSmbTrackUri(serverId: String, smbPath: String): Uri =
        Uri.Builder()
            .scheme("aurallis-smb")
            .authority(serverId)
            .path("/" + smbPath.replace('\\', '/').trimStart('/'))
            .build()

    // ---- Low-level LAN-validated SMB Connection & Authentication ----

    fun connectLan(config: SmbServerConfig): Connection {
        val addr = SmbSecurity.resolveAndValidateLanHost(config.host)
        val ip = addr.hostAddress ?: SmbSecurity.normalizeHost(config.host)
        return client.connect(ip, config.port.coerceIn(1, 65535))
    }

    fun authenticate(connection: Connection, config: SmbServerConfig): Session {
        if (config.guest || config.username.isBlank()) {
            return try {
                connection.authenticate(AuthenticationContext.guest())
            } catch (_: Throwable) {
                connection.authenticate(AuthenticationContext.anonymous())
            }
        }
        val ac = AuthenticationContext(
            config.username.trim(),
            config.password.toCharArray(),
            config.domain.trim().ifBlank { null }
        )
        return connection.authenticate(ac)
    }

    // ---- Share Enumeration via DCE/RPC IPC$\srvsvc NetrShareEnum (Level 1) ----

    fun listShares(
        host: String,
        port: Int = 445,
        username: String = "",
        password: String = "",
        domain: String = "",
        guest: Boolean = false
    ): List<String> {
        val cfg = SmbServerConfig(
            id = "probe",
            label = "",
            host = SmbSecurity.normalizeHost(host),
            port = port,
            shareName = "IPC$",
            username = username,
            password = password,
            domain = domain,
            guest = guest
        )
        connectLan(cfg).use { conn ->
            authenticate(conn, cfg).use { sess ->
                val rawShare = sess.connectShare("IPC$")
                val pipeShare = rawShare as? PipeShare
                    ?: throw IOException("IPC$ 共有へ接続できませんでした")
                pipeShare.use { ipc ->
                    ipc.open(
                        "srvsvc",
                        SMB2ImpersonationLevel.Impersonation,
                        EnumSet.of(AccessMask.GENERIC_READ, AccessMask.GENERIC_WRITE),
                        null,
                        EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE),
                        SMB2CreateDisposition.FILE_OPEN,
                        null
                    ).use { pipe ->
                        val bindReq = buildDceRpcBindSrvsvc()
                        val bindAck = pipeTransactOrWriteRead(pipe, bindReq)
                        if (bindAck.size < 16 || bindAck[2].toInt() != 12) {
                            throw IOException("SMB 共有列挙 (srvsvc BIND) に応答がありませんでした")
                        }
                        val enumReq = buildNetShareEnumLevel1Req(cfg.host)
                        val firstFrag = pipeTransactOrWriteRead(pipe, enumReq)
                        val stubBytes = reassembleRpcResponseStub(firstFrag) {
                            val chunk = ByteArray(8192)
                            val n = pipe.read(chunk)
                            if (n > 0) chunk.copyOf(n) else ByteArray(0)
                        }
                        return parseNetShareEnumLevel1DiskShares(stubBytes)
                    }
                }
            }
        }
    }

    private fun pipeTransactOrWriteRead(pipe: NamedPipe, req: ByteArray): ByteArray {
        return try {
            val out = ByteArray(8192)
            val n = pipe.transact(req, 0, req.size, out, 0, out.size)
            if (n > 0) out.copyOf(n) else ByteArray(0)
        } catch (_: Throwable) {
            pipe.write(req)
            val out = ByteArray(8192)
            val n = pipe.read(out)
            if (n > 0) out.copyOf(n) else ByteArray(0)
        }
    }

    private fun buildDceRpcBindSrvsvc(): ByteArray {
        val bb = ByteBuffer.allocate(72).order(ByteOrder.LITTLE_ENDIAN)
        bb.put(5) // ver
        bb.put(0) // ver_minor
        bb.put(11) // BIND
        bb.put(0x03) // FIRST_FRAG | LAST_FRAG
        bb.put(byteArrayOf(0x10, 0x00, 0x00, 0x00)) // NDR LE ASCII IEEE
        bb.putShort(72) // frag_length
        bb.putShort(0) // auth_length
        bb.putInt(1) // call_id
        bb.putShort(4280) // max_xmit_frag
        bb.putShort(4280) // max_recv_frag
        bb.putInt(0) // assoc_group_id
        bb.put(1) // n_context_elem
        bb.put(0); bb.put(0); bb.put(0) // pad
        // Context item 0
        bb.putShort(0) // context_id
        bb.put(1) // n_transfer_syn
        bb.put(0) // pad
        // srvsvc UUID: 4b324fc8-1670-01d3-1278-5a47bf6ee188 v3.0
        bb.put(
            byteArrayOf(
                0xc8.toByte(), 0x4f, 0x32, 0x4b,
                0x70, 0x16,
                0xd3.toByte(), 0x01,
                0x12, 0x78,
                0x5a, 0x47, 0xbf.toByte(), 0x6e, 0xe1.toByte(), 0x88.toByte()
            )
        )
        bb.putShort(3) // if_version
        bb.putShort(0) // if_version_minor
        // NDR32 UUID: 8a885d04-1ceb-11c9-9fe8-08002b104860 v2.0
        bb.put(
            byteArrayOf(
                0x04, 0x5d, 0x88.toByte(), 0x8a.toByte(),
                0xeb.toByte(), 0x1c,
                0xc9.toByte(), 0x11,
                0x9f.toByte(), 0xe8.toByte(),
                0x08, 0x00, 0x2b, 0x10, 0x48, 0x60
            )
        )
        bb.putShort(2) // version
        bb.putShort(0) // version_minor
        return bb.array()
    }

    private fun buildNetShareEnumLevel1Req(host: String): ByteArray {
        val serverUnc = "\\\\${host.trimStart('\\')}\u0000"
        val utf16 = serverUnc.toByteArray(Charsets.UTF_16LE)
        val charCount = serverUnc.length
        val pad = (4 - (utf16.size % 4)) % 4

        val stubLen = 4 + 12 + utf16.size + pad + 20 + 4 + 8
        val totalLen = 24 + stubLen
        val bb = ByteBuffer.allocate(totalLen).order(ByteOrder.LITTLE_ENDIAN)

        // DCE/RPC REQUEST header (24 bytes)
        bb.put(5) // ver
        bb.put(0) // ver_minor
        bb.put(0) // REQUEST
        bb.put(0x03) // FIRST_FRAG | LAST_FRAG
        bb.put(byteArrayOf(0x10, 0x00, 0x00, 0x00))
        bb.putShort(totalLen.toShort())
        bb.putShort(0) // auth_length
        bb.putInt(2) // call_id
        bb.putInt(stubLen) // alloc_hint
        bb.putShort(0) // context_id
        bb.putShort(15) // opnum = NetrShareEnum

        // NDR32 Stub
        // ServerName unique pointer + conformant varying UTF-16LE string
        bb.putInt(0x00020000)
        bb.putInt(charCount) // max_count
        bb.putInt(0) // offset
        bb.putInt(charCount) // actual_count
        bb.put(utf16)
        repeat(pad) { bb.put(0) }

        // InfoStruct: Level = 1, Union switch = 1, Container ptr, EntriesRead = 0, Buffer = NULL
        bb.putInt(1)
        bb.putInt(1)
        bb.putInt(0x00020004)
        bb.putInt(0)
        bb.putInt(0)

        // PreferedMaximumLength = 0xFFFFFFFF
        bb.putInt(-1)

        // ResumeHandle unique ptr -> 0
        bb.putInt(0x00020008)
        bb.putInt(0)

        return bb.array()
    }

    private fun reassembleRpcResponseStub(firstFrag: ByteArray, readNext: () -> ByteArray): ByteArray {
        val stub = ByteArrayOutputStream()
        var frag = firstFrag
        var guard = 0
        while (frag.size >= 24 && guard++ < 64) {
            val ptype = frag[2].toInt() and 0xFF
            if (ptype != 2) break // 2 = RESPONSE
            val flags = frag[3].toInt() and 0xFF
            val fragLen = ((frag[8].toInt() and 0xFF) or ((frag[9].toInt() and 0xFF) shl 8)).coerceAtMost(frag.size)
            val authLen = (frag[10].toInt() and 0xFF) or ((frag[11].toInt() and 0xFF) shl 8)
            val dataEnd = (fragLen - authLen).coerceIn(24, frag.size)
            if (dataEnd > 24) {
                stub.write(frag, 24, dataEnd - 24)
            }
            if ((flags and 0x02) != 0) break // LAST_FRAG
            frag = readNext()
        }
        return stub.toByteArray()
    }

    private fun parseNetShareEnumLevel1DiskShares(stub: ByteArray): List<String> {
        if (stub.size < 20) return emptyList()
        val bb = ByteBuffer.wrap(stub).order(ByteOrder.LITTLE_ENDIAN)
        fun align4() {
            val rem = bb.position() and 3
            if (rem != 0) bb.position((bb.position() + (4 - rem)).coerceAtMost(bb.limit()))
        }
        fun readNdrUtf16String(): String {
            align4()
            if (bb.remaining() < 12) return ""
            bb.int // max_count
            bb.int // offset
            val actualCount = bb.int
            if (actualCount <= 0 || actualCount > 4096 || bb.remaining() < actualCount * 2) return ""
            val bytes = ByteArray(actualCount * 2)
            bb.get(bytes)
            align4()
            return String(bytes, Charsets.UTF_16LE).trimEnd('\u0000')
        }

        val level = bb.int
        val unionSwitch = bb.int
        if (level != 1 || unionSwitch != 1) return emptyList()
        val containerPtr = bb.int
        if (containerPtr == 0) return emptyList()
        val entriesRead = bb.int
        val bufferPtr = bb.int
        if (entriesRead <= 0 || entriesRead > 4096 || bufferPtr == 0) return emptyList()
        if (bb.remaining() < 4) return emptyList()
        val maxCount = bb.int
        val count = minOf(entriesRead, maxCount)
        if (count <= 0 || bb.remaining() < count * 12) return emptyList()

        data class EntryRef(val namePtr: Int, val type: Int, val remarkPtr: Int)
        val refs = ArrayList<EntryRef>(count)
        for (i in 0 until count) {
            val namePtr = bb.int
            val type = bb.int
            val remarkPtr = bb.int
            refs.add(EntryRef(namePtr, type, remarkPtr))
        }

        val shares = mutableListOf<String>()
        for (r in refs) {
            val name = if (r.namePtr != 0) readNdrUtf16String() else ""
            if (r.remarkPtr != 0) readNdrUtf16String() // skip remark
            val isDisk = (r.type and 0x0FFFFFFF) == 0
            val isSpecial = (r.type and Int.MIN_VALUE) != 0
            if (name.isNotBlank() && isDisk && !isSpecial && !name.endsWith("$")) {
                shares.add(name)
            }
        }
        return shares.distinct().sortedBy { it.lowercase() }
    }

    // ---- Browse Subfolders Inside a Share ----

    fun listSubdirectories(config: SmbServerConfig, relativeDir: String): List<String> {
        val normDir = relativeDir.replace('/', '\\').trim('\\')
        connectLan(config).use { conn ->
            authenticate(conn, config).use { sess ->
                val disk = sess.connectShare(config.shareName) as? DiskShare
                    ?: throw IOException("共有「${config.shareName}」を開けません")
                disk.use { share ->
                    val entries = share.list(normDir)
                    val dirs = mutableListOf<String>()
                    for (info in entries) {
                        val name = info.fileName ?: continue
                        if (name == "." || name == ".." || name.startsWith(".")) continue
                        val isDir = (info.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
                        if (isDir) dirs.add(name)
                    }
                    return dirs.sortedBy { it.lowercase() }
                }
            }
        }
    }

    // ---- Fast Recursive Audio Library Scan over SMB (supports 10,000 - 100,000+ tracks cleanly) ----

    fun scanShareTracks(
        config: SmbServerConfig,
        onProgress: (Int) -> Unit = {}
    ): List<TrackItem> {
        val found = ArrayList<TrackItem>(2048)
        val rootSub = config.subPath.replace('/', '\\').trim('\\')
        val rootLabel = config.displayTitle
        val dirTrackSample = LinkedHashMap<String, MutableList<Int>>() // dirPath -> track indices in found
        var lastProgressMs = 0L

        fun reportProgress(force: Boolean = false) {
            val now = System.currentTimeMillis()
            if (force || now - lastProgressMs >= 200L) {
                lastProgressMs = now
                onProgress(found.size)
            }
        }

        // Explicit iterative stack avoids JVM stack overflow on deep hierarchies and cleanly supports reconnection
        data class DirNode(val smbDir: String, val depth: Int, val relSegs: List<String>)
        val stack = ArrayDeque<DirNode>()
        stack.addLast(DirNode(rootSub, 0, emptyList()))

        var conn: Connection? = null
        var sess: Session? = null
        var share: DiskShare? = null

        fun closeAll() {
            try { share?.close() } catch (_: Throwable) {}
            share = null
            try { sess?.close() } catch (_: Throwable) {}
            sess = null
            try { conn?.close() } catch (_: Throwable) {}
            conn = null
        }

        fun openShare(): DiskShare {
            closeAll()
            val c = connectLan(config)
            try {
                val s = authenticate(c, config)
                val d = s.connectShare(config.shareName) as? DiskShare
                    ?: throw IOException("共有「${config.shareName}」に接続できませんでした")
                conn = c
                sess = s
                share = d
                return d
            } catch (t: Throwable) {
                try { c.close() } catch (_: Throwable) {}
                throw t
            }
        }

        try {
            var activeShare = openShare()
            var consecutiveListErrors = 0

            while (stack.isNotEmpty()) {
                val node = stack.removeLast()
                if (node.depth > 32) continue

                val entries = try {
                    val list = activeShare.list(node.smbDir)
                    consecutiveListErrors = 0
                    list
                } catch (firstErr: Throwable) {
                    Log.w(TAG, "list(${node.smbDir}) failed (${firstErr.message}); attempting reconnect")
                    // Try one transparent reconnect in case of idle/transport drop during large scans
                    val retryList = try {
                        activeShare = openShare()
                        val list = activeShare.list(node.smbDir)
                        consecutiveListErrors = 0
                        list
                    } catch (retryErr: Throwable) {
                        consecutiveListErrors++
                        Log.w(TAG, "list(${node.smbDir}) skipped after retry: ${retryErr.message}")
                        if (consecutiveListErrors >= 8 && found.isEmpty()) {
                            throw retryErr
                        }
                        null
                    }
                    retryList ?: continue
                }

                val subDirs = ArrayList<String>()
                val audioFiles = ArrayList<Pair<String, Long>>() // fileName to size
                val cueFiles = ArrayList<Pair<String, Long>>() // .cue fileName to size
                var bestCoverName: String? = null
                var bestCoverRank = Int.MAX_VALUE

                for (e in entries) {
                    val name = e.fileName ?: continue
                    if (name == "." || name == ".." || name.startsWith("._") || name == "@eaDir" || name == "#recycle") continue
                    val isDir = (e.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
                    if (isDir) {
                        subDirs.add(name)
                    } else {
                        val lower = name.lowercase()
                        val ext = lower.substringAfterLast('.', "")
                        if (ext in supportedAudioExts) {
                            audioFiles.add(name to e.endOfFile)
                        } else if (ext == "cue" && e.endOfFile in 16L..(4L * 1024L * 1024L)) {
                            cueFiles.add(name to e.endOfFile)
                        } else if (ext in setOf("jpg", "jpeg", "png", "webp", "bmp")) {
                            val exactRank = coverFilePriority.indexOf(lower)
                            val rank = when {
                                exactRank >= 0 -> exactRank
                                lower.contains("cover") || lower.contains("folder") || lower.contains("front") || lower.contains("jacket") || lower.contains("album") -> 100
                                else -> 200
                            }
                            if (rank < bestCoverRank) {
                                bestCoverRank = rank
                                bestCoverName = name
                            }
                        }
                    }
                }

                val coverRelPath = bestCoverName?.let {
                    if (node.smbDir.isEmpty()) it else "${node.smbDir}\\$it"
                }

                if (audioFiles.isNotEmpty()) {
                    audioFiles.sortBy { it.first.lowercase() }
                    val curFolder = node.relSegs.lastOrNull() ?: config.shareName
                    val parentFolder = if (node.relSegs.size >= 2) node.relSegs[node.relSegs.size - 2] else ""
                    val folderTracks = ArrayList<TrackItem>(audioFiles.size)
                    val embeddedCueByFile = HashMap<String, String>()

                    for ((fileName, size) in audioFiles) {
                        val ext = fileName.substringAfterLast('.', "").lowercase()
                        val smbPath = if (node.smbDir.isEmpty()) fileName else "${node.smbDir}\\$fileName"
                        val (parsedNum, cleanTitle) = parseTrackNumberAndTitle(fileName)
                        val tags = AudioTagReader.readFromSmbFile(activeShare, smbPath, ext, size)
                        if (tags.embeddedCueSheet.isNotBlank()) {
                            embeddedCueByFile[fileName.lowercase()] = tags.embeddedCueSheet
                        }
                        val initSr = when {
                            tags.sampleRate > 0 -> tags.sampleRate
                            ext in AudioHeaderProbe.DSD_EXTS -> 88200
                            else -> 0
                        }
                        val initBps = when {
                            tags.bitsPerSample > 0 -> tags.bitsPerSample
                            ext in AudioHeaderProbe.DSD_EXTS -> 1
                            else -> 0
                        }
                        val (inferredSmbAlbum, inferredSmbArtist) = AudioTagReader.inferAlbumAndArtistFromPath(
                            relSegs = node.relSegs,
                            fallbackRoot = rootLabel,
                            knownAlbum = tags.album
                        )
                        val resolvedAlbum = tags.album.ifBlank { inferredSmbAlbum.ifBlank { curFolder.ifBlank { rootLabel } } }
                        val resolvedArtist = tags.artist.ifBlank {
                            tags.albumArtist.ifBlank { inferredSmbArtist.ifBlank { parentFolder } }
                        }
                        folderTracks.add(
                            TrackItem(
                                uri = buildSmbTrackUri(config.id, smbPath),
                                title = tags.title.ifBlank { cleanTitle },
                                artist = resolvedArtist,
                                album = resolvedAlbum,
                                albumArtist = tags.albumArtist,
                                fileName = fileName,
                                extension = ext,
                                folderName = curFolder.ifBlank { rootLabel },
                                relativePath = node.relSegs,
                                trackNumber = if (tags.trackNumber > 0) tags.trackNumber else parsedNum,
                                discNumber = tags.discNumber,
                                year = tags.year,
                                genre = tags.genre,
                                durationMs = tags.durationMs,
                                sampleRate = initSr,
                                bitsPerSample = initBps,
                                smbServerId = config.id,
                                smbPath = smbPath,
                                smbFileSize = size,
                                smbCoverPath = coverRelPath,
                                tagsLoaded = true,
                                sourceId = config.id
                            )
                        )
                    }

                    // Expand external .cue sheets first, then embedded FLAC CUESHEET comments
                    val claimedLower = HashSet<String>()
                    val cueExpanded = ArrayList<TrackItem>()
                    if (cueFiles.isNotEmpty()) {
                        cueFiles.sortBy { it.first.lowercase() }
                        for ((cueName, cueSize) in cueFiles) {
                            val cueSmbPath = if (node.smbDir.isEmpty()) cueName else "${node.smbDir}\\$cueName"
                            val cueBytes = readSmallSmbFileOnShare(activeShare, cueSmbPath, cueSize.toInt().coerceAtMost(4 * 1024 * 1024))
                                ?: continue
                            val res = CueSheetParser.parseBytes(
                                bytes = cueBytes,
                                cueFileName = cueName,
                                cueSourceId = buildSmbTrackUri(config.id, cueSmbPath).toString(),
                                folderAudioTracks = folderTracks
                            )
                            if (res.cueTracks.isNotEmpty()) {
                                cueExpanded.addAll(res.cueTracks)
                                claimedLower.addAll(res.claimedFileNamesLower)
                            }
                        }
                    }

                    val idxList = if (dirTrackSample.size <= 1500) {
                        dirTrackSample.getOrPut(node.smbDir) { ArrayList() }
                    } else null

                    for (ct in cueExpanded) {
                        idxList?.add(found.size)
                        found.add(ct)
                    }
                    for (t in folderTracks) {
                        val low = t.fileName.lowercase()
                        if (low in claimedLower) continue
                        val embCue = embeddedCueByFile[low]
                        if (!embCue.isNullOrBlank()) {
                            val res = CueSheetParser.parseText(
                                cueText = embCue,
                                cueFileName = t.fileName,
                                cueSourceId = t.uri.toString(),
                                folderAudioTracks = listOf(t),
                                forcedBackingTrack = t
                            )
                            if (res.cueTracks.size >= 2) {
                                for (ct in res.cueTracks) {
                                    idxList?.add(found.size)
                                    found.add(ct)
                                }
                                continue
                            }
                        }
                        idxList?.add(found.size)
                        found.add(t)
                    }
                    reportProgress()
                }

                if (subDirs.isNotEmpty()) {
                    subDirs.sortBy { it.lowercase() }
                    // Push in reverse order so LIFO stack visits directories in natural alphabetical order
                    for (i in subDirs.lastIndex downTo 0) {
                        val sub = subDirs[i]
                        val childDir = if (node.smbDir.isEmpty()) sub else "${node.smbDir}\\$sub"
                        stack.addLast(DirNode(childDir, node.depth + 1, node.relSegs + sub))
                    }
                }
            }

            reportProgress(force = true)

            // Fast 1-representative-per-folder/ext Hi-Res header probe (FLAC/ID3-FLAC/WAV/AIFF/ALAC)
            // with a 10-second wall-clock budget so large libraries still detect Hi-Res accurately without stalling!
            if (dirTrackSample.isNotEmpty()) {
                val probeDeadlineMs = System.currentTimeMillis() + 10000L
                var probeFailures = 0
                outer@ for ((_, indices) in dirTrackSample) {
                    if (System.currentTimeMillis() >= probeDeadlineMs || probeFailures >= 6) break
                    val byExt = indices.groupBy { found[it].extension }
                    for ((ext, extIndices) in byExt) {
                        if (System.currentTimeMillis() >= probeDeadlineMs || probeFailures >= 6) break@outer
                        if (ext !in AudioHeaderProbe.PROBABLE_HIRES_EXTS) continue
                        val rep = found[extIndices.first()]
                        if (rep.sampleRate > 0 || rep.bitsPerSample > 0) continue
                        val path = rep.smbPath ?: continue
                        val (sr, bps) = probeSmbAudioHeaderFast(activeShare, path, ext)
                        if (sr > 0 || bps > 0) {
                            for (idx in extIndices) {
                                found[idx] = found[idx].copy(sampleRate = sr, bitsPerSample = bps)
                            }
                            probeFailures = 0
                        } else {
                            probeFailures++
                        }
                    }
                }
            }
        } finally {
            closeAll()
        }
        return found
    }

    private fun parseTrackNumberAndTitle(fileName: String): Pair<Int, String> {
        val base = fileName.substringBeforeLast('.')
        val m = Regex("^(\\d{1,3})[.\\-_\\s]+(.+)$").find(base.trim())
        return if (m != null) {
            val num = m.groupValues[1].toIntOrNull() ?: 0
            num to base
        } else {
            0 to base
        }
    }

    private fun probeSmbAudioHeaderFast(share: DiskShare, smbPath: String, ext: String): Pair<Int, Int> {
        if (ext in AudioHeaderProbe.DSD_EXTS) return 88200 to 1
        if (ext !in AudioHeaderProbe.PROBABLE_HIRES_EXTS) return 0 to 0
        return try {
            share.openFile(
                smbPath,
                EnumSet.of(AccessMask.GENERIC_READ),
                null,
                EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE, SMB2ShareAccess.FILE_SHARE_DELETE),
                SMB2CreateDisposition.FILE_OPEN,
                null
            ).use { f ->
                if (ext == "flac") {
                    val hdr = ByteArray(64)
                    val n = f.read(hdr, 0L, 0, hdr.size)
                    if (n < 26) return 0 to 0
                    val parsed = AudioHeaderProbe.parseHeaderBytes(hdr, n, "flac")
                    if (parsed.first > 0 || parsed.second > 0) return parsed
                    // Handle ID3v2-prefixed FLAC over SMB by reading directly at ID3 end offset!
                    if (hdr[0] == 'I'.code.toByte() && hdr[1] == 'D'.code.toByte() && hdr[2] == '3'.code.toByte()) {
                        val tagSize = ((hdr[6].toInt() and 0x7F) shl 21) or
                            ((hdr[7].toInt() and 0x7F) shl 14) or
                            ((hdr[8].toInt() and 0x7F) shl 7) or
                            (hdr[9].toInt() and 0x7F)
                        val footer = if ((hdr[5].toInt() and 0x10) != 0) 10 else 0
                        val off = 10L + tagSize.toLong() + footer.toLong()
                        if (off in 10L..(8L * 1024L * 1024L)) {
                            val flacHdr = ByteArray(32)
                            val fn = f.read(flacHdr, off, 0, flacHdr.size)
                            return AudioHeaderProbe.parseHeaderBytes(flacHdr, fn, "flac")
                        }
                    }
                    return 0 to 0
                }
                val readCap = if (ext == "m4a" || ext == "mp4") 16384 else 4096
                val buf = ByteArray(readCap)
                var total = 0
                while (total < readCap) {
                    val n = f.read(buf, total.toLong(), total, readCap - total)
                    if (n <= 0) break
                    total += n
                }
                AudioHeaderProbe.parseHeaderBytes(buf, total, ext)
            }
        } catch (_: Throwable) {
            0 to 0
        }
    }

    /**
     * Batch-probes representative SMB tracks for background Hi-Res badge backfill
     * using a single reused SMB connection per server.
     */
    fun probeSmbHeadersBatch(
        config: SmbServerConfig,
        requests: List<Pair<String, String>>, // (smbPath, extLower)
        budgetMs: Long = 12000L
    ): Map<String, Pair<Int, Int>> {
        if (requests.isEmpty()) return emptyMap()
        val result = HashMap<String, Pair<Int, Int>>(requests.size)
        val deadline = System.currentTimeMillis() + budgetMs
        var client: SMBClient? = null
        var conn: Connection? = null
        var session: Session? = null
        var share: DiskShare? = null
        try {
            val smbCfg = SmbConfig.builder()
                .withTimeout(5000, TimeUnit.MILLISECONDS)
                .withSoTimeout(6000, TimeUnit.MILLISECONDS)
                .build()
            client = SMBClient(smbCfg)
            conn = client.connect(config.host, config.port)
            val auth = if (config.guest) {
                AuthenticationContext.guest()
            } else {
                AuthenticationContext(config.username, config.password.toCharArray(), config.domain)
            }
            session = conn.authenticate(auth)
            share = session.connectShare(config.shareName) as? DiskShare ?: return emptyMap()
            var failures = 0
            for ((path, ext) in requests) {
                if (System.currentTimeMillis() >= deadline || failures >= 6) break
                val probed = probeSmbAudioHeaderFast(share, path, ext)
                if (probed.first > 0 || probed.second > 0) {
                    result[path] = probed
                    failures = 0
                } else {
                    failures++
                }
            }
        } catch (_: Throwable) {
        } finally {
            try { share?.close() } catch (_: Throwable) {}
            try { session?.close() } catch (_: Throwable) {}
            try { conn?.close() } catch (_: Throwable) {}
            try { client?.close() } catch (_: Throwable) {}
        }
        return result
    }

    /**
     * Batch-reads embedded metadata tags over a single reused SMB connection for background backfill
     * of existing cached SMB libraries (populates Artist / Album / AlbumArtist / Title / Hi-Res automatically).
     */
    fun probeSmbMetadataBatch(
        config: SmbServerConfig,
        requests: List<Triple<String, String, Long>>, // (smbPath, extLower, knownSize)
        budgetMs: Long = 25000L,
        onBatchChunk: ((Map<String, AudioMetadataTags>) -> Unit)? = null
    ): Map<String, AudioMetadataTags> {
        if (requests.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, AudioMetadataTags>(requests.size)
        val chunk = LinkedHashMap<String, AudioMetadataTags>(64)
        val deadline = System.currentTimeMillis() + budgetMs
        var conn: Connection? = null
        var session: Session? = null
        var share: DiskShare? = null
        try {
            conn = connectLan(config)
            session = authenticate(conn, config)
            share = session.connectShare(config.shareName) as? DiskShare ?: return emptyMap()
            var failures = 0
            for ((path, ext, sz) in requests) {
                if (System.currentTimeMillis() >= deadline || failures >= 12) break
                val tags = AudioTagReader.readFromSmbFile(share, path, ext, sz)
                if (tags.hasAnyTag || tags.sampleRate > 0 || tags.bitsPerSample > 0 || tags.durationMs > 0L) {
                    result[path] = tags
                    chunk[path] = tags
                    failures = 0
                    if (onBatchChunk != null && chunk.size >= 40) {
                        onBatchChunk(HashMap(chunk))
                        chunk.clear()
                    }
                } else {
                    // Still mark empty result so tracks without embedded tags don't keep re-probing forever
                    result[path] = tags
                    chunk[path] = tags
                }
            }
            if (onBatchChunk != null && chunk.isNotEmpty()) {
                onBatchChunk(HashMap(chunk))
                chunk.clear()
            }
        } catch (_: Throwable) {
        } finally {
            try { share?.close() } catch (_: Throwable) {}
            try { session?.close() } catch (_: Throwable) {}
            try { conn?.close() } catch (_: Throwable) {}
        }
        return result
    }

    private fun readSmallSmbFileOnShare(share: DiskShare, smbPath: String, maxBytes: Int): ByteArray? {
        return try {
            share.openFile(
                smbPath,
                EnumSet.of(AccessMask.GENERIC_READ),
                null,
                EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE, SMB2ShareAccess.FILE_SHARE_DELETE),
                SMB2CreateDisposition.FILE_OPEN,
                null
            ).use { f ->
                val sz = f.fileInformation.standardInformation.endOfFile
                if (sz <= 0L || sz > maxBytes) return null
                val out = ByteArray(sz.toInt())
                var total = 0
                while (total < out.size) {
                    val n = f.read(out, total.toLong(), total, out.size - total)
                    if (n <= 0) break
                    total += n
                }
                if (total > 0) out.copyOf(total) else null
            }
        } catch (_: Throwable) {
            null
        }
    }

    // ---- Efficient SMB Artwork Extraction + Local Disk Thumbnail Cache ----

    private fun artCacheFile(context: Context, key: String): File {
        val dir = File(context.cacheDir, "smb_art_cache").apply { mkdirs() }
        val md = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        val hex = md.take(16).joinToString("") { "%02x".format(it) }
        return File(dir, "$hex.img")
    }

    fun loadArtworkBytes(context: Context, config: SmbServerConfig, track: TrackItem): ByteArray? {
        val cacheKey = if (!track.smbCoverPath.isNullOrBlank()) {
            "${config.id}:cov:${track.smbCoverPath}"
        } else {
            "${config.id}:trk:${track.smbPath}"
        }
        val cachedFile = artCacheFile(context, cacheKey)
        if (cachedFile.exists() && cachedFile.length() > 16L) {
            return try { cachedFile.readBytes() } catch (_: Throwable) { null }
        }

        val bytes = fetchArtworkBytesFromSmb(config, track)
        if (bytes != null && bytes.size in 32..(8 * 1024 * 1024)) {
            try { cachedFile.writeBytes(bytes) } catch (_: Throwable) {}
        }
        return bytes
    }

    private fun fetchArtworkBytesFromSmb(config: SmbServerConfig, track: TrackItem): ByteArray? {
        val smbPath = track.smbPath ?: return null
        val ext = track.extension.lowercase()

        // 1. Prefer folder cover art (cover.jpg / folder.jpg) — single tiny read!
        val coverPath = track.smbCoverPath
        if (!coverPath.isNullOrBlank()) {
            val folderBytes = readSmallSmbFile(config, coverPath, 4 * 1024 * 1024)
            if (folderBytes != null && folderBytes.size > 32) return folderBytes
        }

        // 2. Fast header-only embedded picture parser for FLAC (METADATA_BLOCK_PICTURE)
        if (ext == "flac") {
            val pic = extractFlacPictureFromSmb(config, smbPath)
            if (pic != null && pic.size > 32) return pic
        }

        // 3. Fast ID3v2 APIC parser for MP3 / DSF
        if (ext == "mp3" || ext == "dsf") {
            val pic = extractId3ApicFromSmb(config, smbPath, isDsf = (ext == "dsf"))
            if (pic != null && pic.size > 32) return pic
        }

        // 4. Fallback: MediaMetadataRetriever with ranged SmbBufferedSource (handles M4A/ALAC/OGG/MP3)
        var src: SmbBufferedSource? = null
        val mmr = MediaMetadataRetriever()
        return try {
            src = SmbBufferedSource(config, smbPath, enablePrefetch = false, maxCachedPages = 4)
            val sz = src.open()
            if (sz <= 0L) return null
            mmr.setDataSource(src)
            mmr.embeddedPicture?.takeIf { it.size > 32 }
        } catch (_: Throwable) {
            null
        } finally {
            try { mmr.release() } catch (_: Throwable) {}
            try { src?.close() } catch (_: Throwable) {}
        }
    }

    private fun readSmallSmbFile(config: SmbServerConfig, smbPath: String, maxBytes: Int): ByteArray? {
        return try {
            connectLan(config).use { conn ->
                authenticate(conn, config).use { sess ->
                    val disk = sess.connectShare(config.shareName) as? DiskShare ?: return null
                    disk.use { share ->
                        share.openFile(
                            smbPath,
                            EnumSet.of(AccessMask.GENERIC_READ),
                            null,
                            EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE, SMB2ShareAccess.FILE_SHARE_DELETE),
                            SMB2CreateDisposition.FILE_OPEN,
                            null
                        ).use { f ->
                            val sz = f.fileInformation.standardInformation.endOfFile
                            if (sz <= 0L || sz > maxBytes) return null
                            val out = ByteArray(sz.toInt())
                            var off = 0
                            while (off < out.size) {
                                val n = f.read(out, off.toLong(), off, out.size - off)
                                if (n <= 0) break
                                off += n
                            }
                            if (off > 0) out.copyOf(off) else null
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun extractFlacPictureFromSmb(config: SmbServerConfig, smbPath: String): ByteArray? {
        return try {
            connectLan(config).use { conn ->
                authenticate(conn, config).use { sess ->
                    val disk = sess.connectShare(config.shareName) as? DiskShare ?: return null
                    disk.use { share ->
                        share.openFile(
                            smbPath,
                            EnumSet.of(AccessMask.GENERIC_READ),
                            null,
                            EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE, SMB2ShareAccess.FILE_SHARE_DELETE),
                            SMB2CreateDisposition.FILE_OPEN,
                            null
                        ).use { f ->
                            val sig = ByteArray(4)
                            if (f.read(sig, 0L, 0, 4) < 4) return null
                            if (sig[0] != 'f'.code.toByte() || sig[1] != 'L'.code.toByte() ||
                                sig[2] != 'a'.code.toByte() || sig[3] != 'C'.code.toByte()
                            ) return null

                            var pos = 4L
                            val hdr = ByteArray(4)
                            var guard = 0
                            while (guard++ < 32) {
                                if (f.read(hdr, pos, 0, 4) < 4) break
                                val isLast = (hdr[0].toInt() and 0x80) != 0
                                val blockType = hdr[0].toInt() and 0x7F
                                val blockLen = ((hdr[1].toInt() and 0xFF) shl 16) or
                                    ((hdr[2].toInt() and 0xFF) shl 8) or
                                    (hdr[3].toInt() and 0xFF)
                                pos += 4L
                                if (blockType == 6 && blockLen in 32..(6 * 1024 * 1024)) {
                                    // METADATA_BLOCK_PICTURE
                                    val blk = ByteArray(blockLen)
                                    var got = 0
                                    while (got < blockLen) {
                                        val n = f.read(blk, pos + got, got, blockLen - got)
                                        if (n <= 0) break
                                        got += n
                                    }
                                    if (got == blockLen) {
                                        val bb = ByteBuffer.wrap(blk).order(ByteOrder.BIG_ENDIAN)
                                        bb.int // picture type
                                        val mimeLen = bb.int
                                        if (mimeLen < 0 || mimeLen > bb.remaining()) return null
                                        bb.position(bb.position() + mimeLen)
                                        val descLen = bb.int
                                        if (descLen < 0 || descLen > bb.remaining()) return null
                                        bb.position(bb.position() + descLen)
                                        if (bb.remaining() < 20) return null
                                        bb.int; bb.int; bb.int; bb.int // w, h, depth, colors
                                        val dataLen = bb.int
                                        if (dataLen in 32..bb.remaining()) {
                                            val pic = ByteArray(dataLen)
                                            bb.get(pic)
                                            return pic
                                        }
                                    }
                                }
                                pos += blockLen.toLong()
                                if (isLast) break
                            }
                            null
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun readSmallTextFile(config: SmbServerConfig, smbPath: String, maxBytes: Int = 262144): ByteArray? {
        val normPath = smbPath.replace('/', '\\').trimStart('\\')
        if (normPath.isBlank()) return null
        return readSmallSmbFile(config, normPath, maxBytes)
    }

    private fun extractId3ApicFromSmb(config: SmbServerConfig, smbPath: String, isDsf: Boolean): ByteArray? {
        return try {
            connectLan(config).use { conn ->
                authenticate(conn, config).use { sess ->
                    val disk = sess.connectShare(config.shareName) as? DiskShare ?: return null
                    disk.use { share ->
                        share.openFile(
                            smbPath,
                            EnumSet.of(AccessMask.GENERIC_READ),
                            null,
                            EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE, SMB2ShareAccess.FILE_SHARE_DELETE),
                            SMB2CreateDisposition.FILE_OPEN,
                            null
                        ).use { f ->
                            var id3Offset = 0L
                            if (isDsf) {
                                val dsd = ByteArray(28)
                                if (f.read(dsd, 0L, 0, 28) < 28) return null
                                if (dsd[0] != 'D'.code.toByte() || dsd[1] != 'S'.code.toByte() || dsd[2] != 'D'.code.toByte()) return null
                                val bb = ByteBuffer.wrap(dsd, 20, 8).order(ByteOrder.LITTLE_ENDIAN)
                                id3Offset = bb.long
                                if (id3Offset <= 28L) return null
                            }
                            val h = ByteArray(10)
                            if (f.read(h, id3Offset, 0, 10) < 10) return null
                            if (h[0] != 'I'.code.toByte() || h[1] != 'D'.code.toByte() || h[2] != '3'.code.toByte()) return null
                            val ver = h[3].toInt() and 0xFF
                            val tagSize = ((h[6].toInt() and 0x7F) shl 21) or
                                ((h[7].toInt() and 0x7F) shl 14) or
                                ((h[8].toInt() and 0x7F) shl 7) or
                                (h[9].toInt() and 0x7F)
                            if (tagSize <= 16 || tagSize > 6 * 1024 * 1024) return null
                            val tag = ByteArray(tagSize)
                            var got = 0
                            while (got < tagSize) {
                                val n = f.read(tag, id3Offset + 10L + got, got, tagSize - got)
                                if (n <= 0) break
                                got += n
                            }
                            if (got < 16) return null
                            parseId3v2Apic(tag, got, ver)
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun parseId3v2Apic(tag: ByteArray, len: Int, version: Int): ByteArray? {
        var pos = 0
        while (pos + 10 < len) {
            if (tag[pos] == 0.toByte()) break
            val fid = String(tag, pos, 4, Charsets.ISO_8859_1)
            val fsize = if (version == 4) {
                ((tag[pos + 4].toInt() and 0x7F) shl 21) or
                    ((tag[pos + 5].toInt() and 0x7F) shl 14) or
                    ((tag[pos + 6].toInt() and 0x7F) shl 7) or
                    (tag[pos + 7].toInt() and 0x7F)
            } else {
                ((tag[pos + 4].toInt() and 0xFF) shl 24) or
                    ((tag[pos + 5].toInt() and 0xFF) shl 16) or
                    ((tag[pos + 6].toInt() and 0xFF) shl 8) or
                    (tag[pos + 7].toInt() and 0xFF)
            }
            pos += 10
            if (fsize <= 0 || pos + fsize > len) break
            if (fid == "APIC" && fsize > 16) {
                var p = pos
                val enc = tag[p++].toInt() and 0xFF
                while (p < pos + fsize && tag[p] != 0.toByte()) p++ // mime
                p++ // nul
                if (p >= pos + fsize) return null
                p++ // pic type
                // skip description (1-byte or 2-byte nul depending on encoding)
                if (enc == 1 || enc == 2) {
                    while (p + 1 < pos + fsize && !(tag[p] == 0.toByte() && tag[p + 1] == 0.toByte())) p += 2
                    p += 2
                } else {
                    while (p < pos + fsize && tag[p] != 0.toByte()) p++
                    p++
                }
                if (p < pos + fsize) {
                    return tag.copyOfRange(p, pos + fsize)
                }
            }
            pos += fsize
        }
        return null
    }
}
