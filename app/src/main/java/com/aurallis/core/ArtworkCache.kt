package com.aurallis.core

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.LruCache
import android.util.Size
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

    fun keyFor(track: TrackItem, highRes: Boolean): String {
        val base = when {
            track.isSmb && !track.smbCoverPath.isNullOrBlank() -> "smbcov:${track.smbServerId}:${track.smbCoverPath}"
            track.isSmb -> "smb:${track.smbServerId}:${track.smbPath}"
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
        // 0. SMB NAS track artwork (folder cover.jpg / embedded FLAC/ID3/MMR with disk cache)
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
    val key = remember(track?.uri, track?.albumId, highRes) {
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
                    listOf(Color(0xFF1A2232), Color(0xFF0E131D), Color(0xFF1B1711))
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
