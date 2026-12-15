package com.aurallis.core

import android.content.Context
import android.net.Uri
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * Lightweight thread-safe ring buffer logger capturing USB, DSP, safety volume,
 * and UPnP events for inclusion in exported tester / GitHub Issue diagnostic reports.
 */
object DiagnosticLogger {
    private const val TAG = "AurallisDiag"
    private const val MAX_ENTRIES = 200
    private val lock = Any()
    private val entries = ArrayDeque<String>(MAX_ENTRIES + 4)

    fun log(category: String, message: String) {
        val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        val line = "[$ts][$category] $message"
        Log.i(TAG, line)
        synchronized(lock) {
            if (entries.size >= MAX_ENTRIES) {
                entries.removeFirst()
            }
            entries.addLast(line)
        }
    }

    fun dumpRecentLines(): String {
        val snapshot = synchronized(lock) { entries.toList() }
        if (snapshot.isEmpty()) return "  (no recent events)\n"
        return buildString {
            for (line in snapshot) {
                append("  ").append(line).append('\n')
            }
        }
    }

    fun suggestedFileName(): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        return "AurallisCore-diag-$stamp.txt"
    }

    fun writeToCacheFile(context: Context, content: String): File {
        val dir = File(context.cacheDir, "diagnostics").apply { mkdirs() }
        // Clean old files older than the latest 5
        dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(4)?.forEach {
            try { it.delete() } catch (_: Throwable) {}
        }
        val outFile = File(dir, suggestedFileName())
        outFile.writeText(content, Charsets.UTF_8)
        return outFile
    }

    fun writeToUri(context: Context, uri: Uri, content: String): Boolean {
        return try {
            val stream = try {
                context.contentResolver.openOutputStream(uri, "wt")
            } catch (_: Throwable) {
                null
            } ?: context.contentResolver.openOutputStream(uri, "w") ?: return false
            stream.use {
                it.write(content.toByteArray(Charsets.UTF_8))
                it.flush()
            }
            true
        } catch (t: Throwable) {
            log("DIAG", "writeToUri failed: ${t.message}")
            false
        }
    }
}
