package com.homeinfra.airplay2caster.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import com.homeinfra.airplay2caster.control.MiniJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class AppUpdateInfo(
    val versionName: String,
    val tagName: String,
    val releaseNotes: String,
    val apkName: String,
    val apkUrl: String,
    val sizeBytes: Long
)

sealed interface InstallLaunchResult {
    data object InstallerOpened : InstallLaunchResult
    data object PermissionSettingsOpened : InstallLaunchResult
}

object AppUpdater {
    const val RELEASES_LATEST_API =
        "https://api.github.com/repos/anonyplus/lithe-v2-android-app/releases/latest"

    fun currentVersionName(context: Context): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: "1.4.1"

    fun normalizeVersionParts(raw: String): List<Int> {
        val cleaned = raw.trim().removePrefix("v").removePrefix("V")
        val core = cleaned.substringBefore('-').substringBefore('+')
        if (core.isBlank()) return emptyList()
        return core.split('.').mapNotNull { seg ->
            seg.takeWhile { it in '0'..'9' }.toIntOrNull()
        }
    }

    fun isNewerVersion(remote: String, current: String): Boolean {
        val r = normalizeVersionParts(remote)
        val c = normalizeVersionParts(current)
        if (r.isEmpty() || c.isEmpty()) return false
        val maxLen = maxOf(r.size, c.size)
        for (i in 0 until maxLen) {
            val rv = r.getOrElse(i) { 0 }
            val cv = c.getOrElse(i) { 0 }
            if (rv != cv) return rv > cv
        }
        return false
    }

    @Suppress("UNCHECKED_CAST")
    fun parseLatestRelease(json: String, currentVersion: String): AppUpdateInfo? {
        val obj = MiniJson.parseObject(json)
        if (obj.isEmpty()) return null
        if (obj["draft"] == true || obj["prerelease"] == true) return null
        val tagName = (obj["tag_name"] as? String)?.trim().orEmpty()
        if (tagName.isEmpty() || !isNewerVersion(tagName, currentVersion)) return null
        val assets = obj["assets"] as? List<*> ?: return null
        val apkAsset = assets.asSequence()
            .mapNotNull { it as? Map<String, Any?> }
            .firstOrNull { asset ->
                val name = (asset["name"] as? String)?.trim().orEmpty()
                val dl = (asset["browser_download_url"] as? String)?.trim().orEmpty()
                name.endsWith(".apk", ignoreCase = true) && dl.startsWith("https://", ignoreCase = true)
            } ?: return null

        val apkName = ((apkAsset["name"] as? String)?.trim().orEmpty())
            .substringAfterLast('/')
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .ifBlank { "lithe-v2-android-app-update.apk" }
        val apkUrl = (apkAsset["browser_download_url"] as? String)?.trim().orEmpty()
        val sizeBytes = (apkAsset["size"] as? Number)?.toLong() ?: -1L
        val notes = (obj["body"] as? String)?.trim().orEmpty()
        val cleanVer = tagName.removePrefix("v").removePrefix("V")

        return AppUpdateInfo(
            versionName = cleanVer,
            tagName = tagName,
            releaseNotes = notes,
            apkName = apkName,
            apkUrl = apkUrl,
            sizeBytes = sizeBytes
        )
    }

    suspend fun checkForUpdate(currentVersion: String): AppUpdateInfo? = withContext(Dispatchers.IO) {
        val conn = (URL(RELEASES_LATEST_API).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 10_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "lithe-v2-android-app/$currentVersion")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("GitHub release check returned HTTP $code")
            }
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            parseLatestRelease(body, currentVersion)
        } finally {
            conn.disconnect()
        }
    }

    suspend fun downloadApk(
        context: Context,
        info: AppUpdateInfo,
        onProgress: (Int) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        updatesDir.listFiles()?.forEach { stale ->
            if (stale.isFile && stale.name != info.apkName) stale.delete()
        }
        val destFile = File(updatesDir, info.apkName)
        val tmpFile = File(updatesDir, "${info.apkName}.part")

        var urlStr = info.apkUrl
        var conn: HttpURLConnection? = null
        try {
            var redirects = 0
            while (true) {
                require(urlStr.startsWith("https://", ignoreCase = true)) {
                    "Refusing non-HTTPS APK download URL"
                }
                conn?.disconnect()
                conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    setRequestProperty("User-Agent", "lithe-v2-android-app")
                }
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location")?.trim().orEmpty()
                    require(loc.isNotEmpty() && redirects++ < 5) { "Too many redirects downloading update" }
                    urlStr = URL(URL(urlStr), loc).toString()
                    continue
                }
                if (code !in 200..299) {
                    throw IllegalStateException("APK download failed (HTTP $code)")
                }
                val expectedLen = conn.contentLengthLong.takeIf { it > 0 } ?: info.sizeBytes
                conn.inputStream.use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        val buf = ByteArray(16 * 1024)
                        var copied = 0L
                        var lastPct = -1
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            copied += n
                            if (expectedLen > 0) {
                                val pct = ((copied * 100L) / expectedLen).toInt().coerceIn(0, 99)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    onProgress(pct)
                                }
                            }
                        }
                        output.fd.sync()
                    }
                }
                break
            }
            if (destFile.exists()) destFile.delete()
            check(tmpFile.renameTo(destFile)) { "Failed to finalize downloaded APK" }
            onProgress(100)
            destFile
        } catch (t: Throwable) {
            tmpFile.delete()
            throw t
        } finally {
            conn?.disconnect()
        }
    }

    fun installApk(context: Context, apkFile: File): InstallLaunchResult {
        if (!context.packageManager.canRequestPackageInstalls()) {
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(settingsIntent)
            return InstallLaunchResult.PermissionSettingsOpened
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(installIntent)
        return InstallLaunchResult.InstallerOpened
    }
}
