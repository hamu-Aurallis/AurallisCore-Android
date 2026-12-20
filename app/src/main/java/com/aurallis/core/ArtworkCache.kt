package com.aurallis.core

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.util.LruCache
import android.util.Size
import java.util.concurrent.ConcurrentHashMap
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Fast async album-art loader with LRU cache.
 * Supports Android 10+ MediaStore thumbnails, MediaMetadataRetriever embedded artwork,
 * and falls back gracefully to a refined Aurallis Obsidian + Champagne Gold monogram.
 */
object ArtworkCache {
    private val cache = object : LruCache<String, ImageBitmap>(64) {}
    private val bitmapCache = object : LruCache<String, Bitmap>(16) {}
    private val missingKeys = mutableSetOf<String>()
    private val smbArtSemaphore = java.util.concurrent.Semaphore(2)
    private val safFolderCoverCache = ConcurrentHashMap<String, String>()
    private val imageExts = setOf("jpg", "jpeg", "png", "webp", "bmp")
    private val coverPriority = listOf(
        "cover.jpg", "cover.jpeg", "cover.png", "cover.webp",
        "folder.jpg", "folder.jpeg", "folder.png", "folder.webp",
        "front.jpg", "front.jpeg", "front.png", "jacket.jpg", "jacket.png",
        "album.jpg", "album.png", "artwork.jpg", "artwork.png"
    )

    fun keyFor(track: TrackItem, highRes: Boolean): String {
        val base = when {
            track.isSmb && !track.smbCoverPath.isNullOrBlank() -> "smbcov:${track.smbServerId}:${track.smbCoverPath}"
            track.isSmb -> "smb:${track.smbServerId}:${track.smbPath}"
            !track.localCoverUri.isNullOrBlank() -> "lcov:${track.uri}:${track.localCoverUri}"
            track.albumId > 0L -> "alb:${track.albumId}"
            else -> "uri:${track.uri}"
        }
        return base + if (highRes) ":hi" else ":lo"
    }

    fun peek(key: String): ImageBitmap? = synchronized(cache) { cache.get(key) }

    fun peekNotificationBitmap(track: TrackItem): Bitmap? {
        val key = keyFor(track, false)
        return synchronized(bitmapCache) { bitmapCache.get(key) }
    }

    fun loadNotificationBitmapBlocking(context: Context, track: TrackItem): Bitmap? {
        val key = keyFor(track, false)
        synchronized(bitmapCache) {
            bitmapCache.get(key)?.let { return it }
        }
        synchronized(cache) {
            if (key in missingKeys) return null
        }
        val bmp = decodeBitmap(context, track, 512)
        if (bmp != null) {
            synchronized(bitmapCache) { bitmapCache.put(key, bmp) }
        } else {
            synchronized(cache) { missingKeys.add(key) }
        }
        return bmp
    }

    suspend fun load(context: Context, track: TrackItem, highRes: Boolean): ImageBitmap? {
        val key = keyFor(track, highRes)
        synchronized(cache) {
            cache.get(key)?.let { return it }
            if (key in missingKeys) return null
        }

        val bmp = withContext(Dispatchers.IO) {
            decodeBitmap(context, track, if (highRes) 720 else 280)
        }
        val img = bmp?.asImageBitmap()
        synchronized(cache) {
            if (img != null) cache.put(key, img)
            else missingKeys.add(key)
        }
        if (bmp != null) {
            val notifKey = keyFor(track, false)
            synchronized(bitmapCache) {
                if (bitmapCache.get(notifKey) == null) bitmapCache.put(notifKey, bmp)
            }
        }
        return img
    }

    private fun decodeBitmap(context: Context, track: TrackItem, targetPx: Int): Bitmap? {
        // 0a. HTTP / HTTPS remote artwork (UPnP albumArtURI)
        val uriStr = track.uri.toString()
        if (uriStr.startsWith("http://", ignoreCase = true) || uriStr.startsWith("https://", ignoreCase = true)) {
            return try {
                val conn = (java.net.URL(uriStr).openConnection() as java.net.HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 5000
                    readTimeout = 6000
                    requestMethod = "GET"
                }
                try {
                    if (conn.responseCode in 200..299) {
                        val bytes = conn.inputStream.use { it.readBytes() }
                        if (bytes.isNotEmpty() && bytes.size <= 8 * 1024 * 1024) {
                            decodeSampled(bytes, targetPx)
                        } else null
                    } else null
                } finally {
                    conn.disconnect()
                }
            } catch (_: Throwable) {
                null
            }
        }

        // 0b. SMB NAS track artwork (folder cover.jpg / embedded FLAC/ID3/MMR with disk cache)
        if (track.isSmb) {
            val cfg = AudioPlaybackEngine.getSmbServer(track.smbServerId) ?: return null
            return try {
                smbArtSemaphore.acquire()
                try {
                    val bytes = SmbClientManager.loadArtworkBytes(context, cfg, track)
                    if (bytes != null && bytes.isNotEmpty()) decodeSampled(bytes, targetPx) else null
                } finally {
                    smbArtSemaphore.release()
                }
            } catch (_: Throwable) {
                null
            }
        }

        // 1a. Try embedded artwork via ParcelFileDescriptor (most reliable on Android SAF content:// URIs!)
        try {
            context.contentResolver.openFileDescriptor(track.uri, "r")?.use { pfd ->
                val mmr = MediaMetadataRetriever()
                try {
                    mmr.setDataSource(pfd.fileDescriptor)
                    val pic = mmr.embeddedPicture
                    if (pic != null && pic.isNotEmpty()) {
                        return decodeSampled(pic, targetPx)
                    }
                } finally {
                    try { mmr.release() } catch (_: Throwable) {}
                }
            }
        } catch (_: Throwable) {}

        // 1b. Fallback embedded artwork via Uri directly
        try {
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(context, track.uri)
                val pic = mmr.embeddedPicture
                if (pic != null && pic.isNotEmpty()) {
                    return decodeSampled(pic, targetPx)
                }
            } finally {
                try { mmr.release() } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}

        // 1c. Folder image artwork in the same local folder (explicit scanned URI or live SAF sibling lookup)
        val folderCoverStr = track.localCoverUri?.takeIf { it.isNotBlank() }
            ?: resolveSiblingSafImageUri(context, track.uri)
        if (!folderCoverStr.isNullOrBlank()) {
            decodeImageUri(context, Uri.parse(folderCoverStr), targetPx)?.let { return it }
        }

        // 2. Try MediaStore content thumbnail (Android 10+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                return context.contentResolver.loadThumbnail(track.uri, Size(targetPx, targetPx), null)
            } catch (_: Throwable) {}
        }

        // 3. Try legacy albumart URI when albumId is known
        if (track.albumId > 0L) {
            try {
                val artUri = ContentUris.withAppendedId(Uri.parse("content://media/external/audio/albumart"), track.albumId)
                context.contentResolver.openInputStream(artUri)?.use { stream ->
                    val bytes = stream.readBytes()
                    if (bytes.isNotEmpty()) return decodeSampled(bytes, targetPx)
                }
            } catch (_: Throwable) {}
        }
        return null
    }

    private fun decodeImageUri(context: Context, imageUri: Uri, targetPx: Int): Bitmap? {
        return try {
            context.contentResolver.openInputStream(imageUri)?.use { stream ->
                val bytes = stream.readBytes()
                if (bytes.size in 32..(12 * 1024 * 1024)) decodeSampled(bytes, targetPx) else null
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Resolves an image file in the same SAF folder as [trackUri] (works immediately even for
     * libraries cached before folder-cover scanning was added; cached once per parent folder).
     */
    private fun resolveSiblingSafImageUri(context: Context, trackUri: Uri): String? {
        return try {
            if (!DocumentsContract.isTreeUri(trackUri)) return null
            val docId = DocumentsContract.getDocumentId(trackUri) ?: return null
            val parentDocId = when {
                docId.contains('/') -> docId.substringBeforeLast('/')
                else -> DocumentsContract.getTreeDocumentId(trackUri)
            } ?: return null
            val cacheKey = "${trackUri.authority}:$parentDocId"
            safFolderCoverCache[cacheKey]?.let { cached ->
                return cached.takeIf { it.isNotBlank() }
            }

            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(trackUri, parentDocId)
            val proj = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            )
            var bestDocId: String? = null
            var bestRank = Int.MAX_VALUE
            context.contentResolver.query(childrenUri, proj, null, null, null)?.use { c ->
                val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                while (c.moveToNext()) {
                    val childId = if (idIdx >= 0) c.getString(idIdx) else null
                    val name = if (nameIdx >= 0) c.getString(nameIdx) else null
                    val mime = if (mimeIdx >= 0) c.getString(mimeIdx) else null
                    if (childId.isNullOrBlank() || name.isNullOrBlank()) continue
                    if (name.startsWith("._") || name.startsWith(".")) continue
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue
                    val lower = name.lowercase()
                    val ext = lower.substringAfterLast('.', "")
                    val isImg = ext in imageExts || (mime?.startsWith("image/", ignoreCase = true) == true)
                    if (!isImg) continue
                    val exactRank = coverPriority.indexOf(lower)
                    val rank = when {
                        exactRank >= 0 -> exactRank
                        lower.contains("cover") || lower.contains("folder") || lower.contains("front") || lower.contains("jacket") || lower.contains("album") -> 100
                        else -> 200
                    }
                    if (rank < bestRank) {
                        bestRank = rank
                        bestDocId = childId
                    }
                }
            }
            val resolved = bestDocId?.let {
                DocumentsContract.buildDocumentUriUsingTree(trackUri, it).toString()
            } ?: ""
            safFolderCoverCache[cacheKey] = resolved
            resolved.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }

    private fun decodeSampled(bytes: ByteArray, reqPx: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        var inSample = 1
        val maxDim = maxOf(opts.outWidth, opts.outHeight)
        while (maxDim / inSample > reqPx * 2) inSample *= 2
        val decOpts = BitmapFactory.Options().apply { inSampleSize = inSample }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decOpts)
    }
}

@Composable
fun TrackArtwork(
    track: TrackItem?,
    highRes: Boolean = false,
    cornerRadius: Dp = 10.dp,
    borderColor: Color = AurallisColors.BorderSubtle,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val key = remember(track?.uri, track?.albumId, track?.localCoverUri, track?.smbCoverPath, highRes) {
        if (track != null) ArtworkCache.keyFor(track, highRes) else ""
    }
    var bitmap by remember(key) { mutableStateOf(if (key.isNotEmpty()) ArtworkCache.peek(key) else null) }

    LaunchedEffect(key) {
        if (track != null && bitmap == null) {
            bitmap = ArtworkCache.load(context, track, highRes)
        }
    }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(cornerRadius))
            .background(
                Brush.linearGradient(
                    if (AurallisColors.isLightMode) {
                        listOf(Color(0xFFEAF2FC), Color(0xFFF6F9FF), Color(0xFFFBF3E4))
                    } else {
                        listOf(Color(0xFF1A2232), Color(0xFF0E131D), Color(0xFF1B1711))
                    }
                )
            )
            .border(1.dp, borderColor, RoundedCornerShape(cornerRadius)),
        contentAlignment = Alignment.Center
    ) {
        val img = bitmap
        if (img != null) {
            Image(
                bitmap = img,
                contentDescription = track?.album ?: track?.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            val monogram = (track?.album?.ifBlank { track.title } ?: "A").take(1).uppercase()
            Text(
                text = monogram,
                color = AurallisColors.Gold.copy(alpha = 0.55f),
                fontSize = if (highRes) 64.sp else 22.sp,
                fontWeight = FontWeight.Light
            )
        }
    }
}
