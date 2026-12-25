package com.aurallis.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class GitHubReleaseInfo(
    val tagName: String,
    val title: String,
    val body: String,
    val htmlUrl: String,
    val apkUrl: String,
    val apkName: String,
    val apkSizeBytes: Long,
    val isPrerelease: Boolean
)

data class UpdateUiState(
    val checking: Boolean = false,
    val downloading: Boolean = false,
    val downloadProgress: Float = 0f,
    val availableRelease: GitHubReleaseInfo? = null,
    val statusMessage: String? = null,
    val needInstallPermission: Boolean = false
)

/**
 * Self-contained GitHub Releases APK updater for Aurallis Core for Android.
 * Queries hamu-Aurallis/AurallisCore-Android releases (supporting both beta pre-releases and stable releases),
 * downloads the APK into app cache, and launches Android's package installer via FileProvider.
 */
object GitHubUpdater {
    private const val TAG = "AurallisUpdater"
    const val REPO_OWNER = "hamu-Aurallis"
    const val REPO_NAME = "AurallisCore-Android"
    const val REPO_URL = "https://github.com/$REPO_OWNER/$REPO_NAME"
    const val RELEASES_API_URL = "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases?per_page=10"
    const val BOOTH_URL = "https://hamu-aurallis.booth.pm/"

    private val _state = MutableStateFlow(UpdateUiState())
    val state: StateFlow<UpdateUiState> = _state.asStateFlow()

    @Volatile private var autoChecked = false

    fun currentVersionName(context: Context): String {
        return try {
            val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    android.content.pm.PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            pi.versionName ?: "1.3.2"
        } catch (_: Throwable) {
            "1.3.2"
        }
    }

    fun checkOnStartupOnce(context: Context) {
        if (autoChecked) return
        autoChecked = true
        checkForUpdates(context, silent = true)
    }

    fun checkForUpdates(context: Context, silent: Boolean = false) {
        if (_state.value.checking || _state.value.downloading) return
        val appCtx = context.applicationContext
        val currentVer = currentVersionName(appCtx)

        _state.update {
            it.copy(
                checking = true,
                needInstallPermission = false,
                statusMessage = if (silent) it.statusMessage else trBg("GitHub の最新リリースを確認中...", "Checking GitHub for updates...")
            )
        }

        Thread({
            try {
                val conn = (URL(RELEASES_API_URL).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 10000
                    readTimeout = 12000
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "AurallisCore-Android/$currentVer")
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    conn.disconnect()
                    if (!silent) {
                        _state.update { it.copy(checking = false, statusMessage = trBg("確認に失敗しました (HTTP $code)", "Update check failed (HTTP $code)")) }
                    } else {
                        _state.update { it.copy(checking = false) }
                    }
                    return@Thread
                }
                val bodyText = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()

                val arr = JSONArray(bodyText)
                var bestRelease: GitHubReleaseInfo? = null
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    if (obj.optBoolean("draft", false)) continue
                    val tag = obj.optString("tag_name", "").trim()
                    if (tag.isBlank()) continue
                    val assets = obj.optJSONArray("assets") ?: continue
                    var apkUrl = ""
                    var apkName = ""
                    var apkSize = 0L
                    for (a in 0 until assets.length()) {
                        val asset = assets.optJSONObject(a) ?: continue
                        val name = asset.optString("name", "")
                        if (name.endsWith(".apk", ignoreCase = true)) {
                            apkName = name
                            apkUrl = asset.optString("browser_download_url", "")
                            apkSize = asset.optLong("size", 0L)
                            break
                        }
                    }
                    if (apkUrl.isBlank()) continue
                    val candidate = GitHubReleaseInfo(
                        tagName = tag,
                        title = obj.optString("name", tag).ifBlank { tag },
                        body = obj.optString("body", ""),
                        htmlUrl = obj.optString("html_url", REPO_URL),
                        apkUrl = apkUrl,
                        apkName = apkName,
                        apkSizeBytes = apkSize,
                        isPrerelease = obj.optBoolean("prerelease", false)
                    )
                    if (bestRelease == null || compareVersions(candidate.tagName, bestRelease.tagName) > 0) {
                        bestRelease = candidate
                    }
                }

                if (bestRelease != null && compareVersions(bestRelease.tagName, currentVer) > 0) {
                    _state.update {
                        it.copy(
                            checking = false,
                            availableRelease = bestRelease,
                            statusMessage = trBg("新バージョン ${bestRelease.tagName} が利用可能です", "New version ${bestRelease.tagName} is available")
                        )
                    }
                } else {
                    _state.update {
                        it.copy(
                            checking = false,
                            availableRelease = null,
                            statusMessage = if (silent) null else trBg("最新バージョンです（$currentVer）", "Up to date ($currentVer)")
                        )
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Update check failed: ${t.message}")
                _state.update {
                    it.copy(
                        checking = false,
                        statusMessage = if (silent) it.statusMessage else trBg("確認エラー（オフラインまたは接続不可）", "Check error (offline or unreachable)")
                    )
                }
            }
        }, "AurallisUpdateCheck").start()
    }

    fun downloadAndInstall(context: Context, release: GitHubReleaseInfo) {
        if (_state.value.downloading) return
        val appCtx = context.applicationContext

        // On Android 8+, check "Install unknown apps" permission first so installer opens seamlessly
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !appCtx.packageManager.canRequestPackageInstalls()) {
            _state.update {
                it.copy(
                    needInstallPermission = true,
                    statusMessage = trBg("「この提供元のアプリを許可」を ON にして戻り、再度「ダウンロード＆更新」を押して下さい", "Enable \"Allow from this source\", return, and tap Update again")
                )
            }
            try {
                val intent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${appCtx.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                appCtx.startActivity(intent)
            } catch (_: Throwable) {}
            return
        }

        _state.update {
            it.copy(
                downloading = true,
                downloadProgress = 0f,
                needInstallPermission = false,
                statusMessage = trBg("${release.tagName} をダウンロード中...", "Downloading ${release.tagName}...")
            )
        }

        Thread({
            try {
                val updateDir = File(appCtx.cacheDir, "updates").apply { mkdirs() }
                // Clean old cached APKs
                updateDir.listFiles()?.forEach { f ->
                    if (f.name.endsWith(".apk", ignoreCase = true)) {
                        try { f.delete() } catch (_: Throwable) {}
                    }
                }
                val safeName = release.apkName.replace(Regex("[^A-Za-z0-9._-]"), "_")
                val outFile = File(updateDir, safeName)

                val conn = (URL(release.apkUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 15000
                    readTimeout = 30000
                    setRequestProperty("User-Agent", "AurallisCore-Android/${currentVersionName(appCtx)}")
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    conn.disconnect()
                    _state.update {
                        it.copy(downloading = false, statusMessage = trBg("ダウンロード失敗 (HTTP $code)", "Download failed (HTTP $code)"))
                    }
                    return@Thread
                }

                val totalBytes = conn.contentLengthLong.takeIf { it > 0 } ?: release.apkSizeBytes
                var downloaded = 0L
                val buf = ByteArray(32 * 1024)
                conn.inputStream.use { input ->
                    FileOutputStream(outFile).use { output ->
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            downloaded += n
                            if (totalBytes > 0) {
                                val pct = (downloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                                _state.update { it.copy(downloadProgress = pct) }
                            }
                        }
                    }
                }
                conn.disconnect()

                _state.update {
                    it.copy(
                        downloading = false,
                        downloadProgress = 1f,
                        statusMessage = trBg("インストーラーを起動しています...", "Launching installer...")
                    )
                }

                val apkUri = FileProvider.getUriForFile(
                    appCtx,
                    "${appCtx.packageName}.fileprovider",
                    outFile
                )
                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(apkUri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                appCtx.startActivity(installIntent)
            } catch (t: Throwable) {
                Log.e(TAG, "APK download/install failed", t)
                _state.update {
                    it.copy(
                        downloading = false,
                        statusMessage = trBg("更新失敗: ${t.message ?: t.javaClass.simpleName}", "Update failed: ${t.message ?: t.javaClass.simpleName}")
                    )
                }
            }
        }, "AurallisApkDownload").start()
    }

    /**
     * Semantic version comparator supporting tags like "v0.9.0-beta", "0.9.0-β", "v0.9.1-beta.2", "v1.0.0".
     * Returns >0 if a > b, <0 if a < b, 0 if equal.
     */
    internal fun compareVersions(a: String, b: String): Int {
        data class Parsed(val maj: Int, val min: Int, val pat: Int, val stage: Int, val stageNum: Int)

        fun parse(raw: String): Parsed {
            val cleaned = raw.trim()
                .removePrefix("v")
                .removePrefix("V")
                .replace("β", "beta")
                .replace("α", "alpha")
            val dashIdx = cleaned.indexOf('-')
            val core = if (dashIdx >= 0) cleaned.substring(0, dashIdx) else cleaned
            val pre = if (dashIdx >= 0) cleaned.substring(dashIdx + 1).lowercase() else ""
            val parts = core.split('.')
            val maj = parts.getOrNull(0)?.toIntOrNull() ?: 0
            val min = parts.getOrNull(1)?.toIntOrNull() ?: 0
            val pat = parts.getOrNull(2)?.toIntOrNull() ?: 0
            val stage = when {
                pre.isEmpty() -> 4 // stable
                pre.startsWith("rc") -> 3
                pre.startsWith("beta") || pre.startsWith("b") -> 2
                pre.startsWith("alpha") || pre.startsWith("a") -> 1
                else -> 0
            }
            val numMatch = Regex("(\\d+)").find(pre)
            val stageNum = numMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            return Parsed(maj, min, pat, stage, stageNum)
        }

        val pa = parse(a)
        val pb = parse(b)
        if (pa.maj != pb.maj) return pa.maj.compareTo(pb.maj)
        if (pa.min != pb.min) return pa.min.compareTo(pb.min)
        if (pa.pat != pb.pat) return pa.pat.compareTo(pb.pat)
        if (pa.stage != pb.stage) return pa.stage.compareTo(pb.stage)
        return pa.stageNum.compareTo(pb.stageNum)
    }
}
