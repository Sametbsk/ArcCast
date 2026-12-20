package com.autocast.player.core

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

object UpdateChecker {

    const val GITHUB_OWNER = "Sametbsk"
    const val GITHUB_REPO = "ArcCast"
    const val LATEST_RELEASE_API = "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/latest"
    const val RELEASES_PAGE_URL = "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/releases"

    data class ReleaseInfo(
        val tagName: String,
        val versionName: String,
        val releaseNotes: String,
        val apkDownloadUrl: String?,
        val apkFileName: String,
        val apkSizeBytes: Long,
        val htmlUrl: String
    )

    sealed interface CheckResult {
        data class UpdateAvailable(val release: ReleaseInfo) : CheckResult
        data class UpToDate(val currentVersion: String) : CheckResult
        data class NoReleaseYet(val currentVersion: String) : CheckResult
        data class Error(val message: String) : CheckResult
    }

    suspend fun checkLatestRelease(currentVersion: String): CheckResult =
        withContext(Dispatchers.IO) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10_000
                    readTimeout = 10_000
                    requestMethod = "GET"
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "$GITHUB_REPO/$currentVersion")
                }
                val code = conn.responseCode
                if (code == HttpURLConnection.HTTP_NOT_FOUND) {
                    return@withContext CheckResult.NoReleaseYet(currentVersion)
                }
                if (code !in 200..299) {
                    return@withContext CheckResult.Error("HTTP $code")
                }

                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val json = JSONObject(body)
                val tagName = json.optString("tag_name").trim()
                if (tagName.isEmpty()) {
                    return@withContext CheckResult.NoReleaseYet(currentVersion)
                }

                val remoteVersion = tagName.removePrefix("v").removePrefix("V")
                if (!isNewerVersion(remoteVersion, currentVersion)) {
                    return@withContext CheckResult.UpToDate(currentVersion)
                }

                val releaseNotes = json.optString("body").trim()
                val htmlUrl = json.optString("html_url").ifBlank { RELEASES_PAGE_URL }

                var chosenUrl: String? = null
                var chosenName = "$GITHUB_REPO-$tagName.apk"
                var chosenSize = 0L

                val assets = json.optJSONArray("assets")
                if (assets != null) {
                    var fallbackUrl: String? = null
                    var fallbackName = chosenName
                    var fallbackSize = 0L
                    for (i in 0 until assets.length()) {
                        val asset = assets.optJSONObject(i) ?: continue
                        val name = asset.optString("name")
                        if (!name.endsWith(".apk", ignoreCase = true)) continue
                        val url = asset.optString("browser_download_url").takeIf { it.isNotBlank() }
                            ?: continue
                        val size = asset.optLong("size", 0L)
                        if (!name.contains("unsigned", ignoreCase = true)) {
                            chosenUrl = url
                            chosenName = name
                            chosenSize = size
                            break
                        } else if (fallbackUrl == null) {
                            fallbackUrl = url
                            fallbackName = name
                            fallbackSize = size
                        }
                    }
                    if (chosenUrl == null && fallbackUrl != null) {
                        chosenUrl = fallbackUrl
                        chosenName = fallbackName
                        chosenSize = fallbackSize
                    }
                }

                CheckResult.UpdateAvailable(
                    ReleaseInfo(
                        tagName = tagName,
                        versionName = remoteVersion,
                        releaseNotes = releaseNotes,
                        apkDownloadUrl = chosenUrl,
                        apkFileName = chosenName,
                        apkSizeBytes = chosenSize,
                        htmlUrl = htmlUrl
                    )
                )
            } catch (e: Exception) {
                CheckResult.Error(e.message ?: "Network error")
            } finally {
                conn?.disconnect()
            }
        }

    suspend fun downloadApk(
        context: Context,
        release: ReleaseInfo,
        onProgress: (Int) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val downloadUrl = requireNotNull(release.apkDownloadUrl) { "No APK asset URL" }
        val updatesDir = File(context.cacheDir, "updates").apply {
            if (exists()) {
                listFiles()?.forEach { old ->
                    if (old.isFile && (old.name.endsWith(".apk") || old.name.endsWith(".part"))) {
                        old.delete()
                    }
                }
            } else {
                mkdirs()
            }
        }

        val safeName = release.apkFileName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val partFile = File(updatesDir, "$safeName.part")
        val targetFile = File(updatesDir, safeName)

        var conn: HttpURLConnection? = null
        try {
            conn = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "$GITHUB_REPO/Updater")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code")
            }

            val total = if (conn.contentLengthLong > 0L) conn.contentLengthLong else release.apkSizeBytes
            var downloaded = 0L
            var lastReported = -1
            conn.inputStream.use { input ->
                FileOutputStream(partFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        if (total > 0L) {
                            val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                            if (pct != lastReported) {
                                lastReported = pct
                                withContext(Dispatchers.Main) { onProgress(pct) }
                            }
                        } else if (lastReported != -1) {
                            lastReported = -1
                            withContext(Dispatchers.Main) { onProgress(-1) }
                        }
                    }
                    output.flush()
                }
            }

            if (targetFile.exists()) targetFile.delete()
            if (!partFile.renameTo(targetFile)) {
                partFile.copyTo(targetFile, overwrite = true)
                partFile.delete()
            }
            targetFile
        } finally {
            conn?.disconnect()
        }
    }

    enum class InstallLaunchMethod {
        UNKNOWN_AUTO,
        SYSTEM_INSTALLER
    }

    fun launchApkInstaller(
        context: Context,
        apkFile: File,
        preferUnknownAuto: Boolean = true
    ): InstallLaunchMethod {
        if (preferUnknownAuto && UnknownAutoHelper.launchWithUnknownAuto(context, apkFile)) {
            return InstallLaunchMethod.UNKNOWN_AUTO
        }
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(installIntent)
        return InstallLaunchMethod.SYSTEM_INSTALLER
    }

    fun isNewerVersion(remote: String, current: String): Boolean {
        val rParts = parseVersionParts(remote)
        val cParts = parseVersionParts(current)
        val maxLen = maxOf(rParts.size, cParts.size)
        for (i in 0 until maxLen) {
            val r = rParts.getOrElse(i) { 0 }
            val c = cParts.getOrElse(i) { 0 }
            if (r != c) return r > c
        }
        return false
    }

    private fun parseVersionParts(raw: String): List<Int> {
        val cleaned = raw.trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore('-')
            .substringBefore('+')
        return cleaned.split('.').map { part ->
            part.filter { it.isDigit() }.toIntOrNull() ?: 0
        }
    }
}
