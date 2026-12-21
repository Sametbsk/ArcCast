package com.autocast.player.core

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

object UpdateChecker {

    const val GITHUB_OWNER = "Sametbsk"
    const val GITHUB_REPO = "ArcCast"
    const val LATEST_RELEASE_API = "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/latest"
    const val RELEASES_LIST_API = "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases?per_page=15"
    const val RELEASES_PAGE_URL = "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/releases"

    data class VersionNotes(
        val tagName: String,
        val rawBody: String
    )

    data class ReleaseInfo(
        val tagName: String,
        val versionName: String,
        val releaseNotes: String,
        val versionNotesList: List<VersionNotes> = emptyList(),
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
                conn = (URL(RELEASES_LIST_API).openConnection() as HttpURLConnection).apply {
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
                val releasesArray = JSONArray(body)

                val validReleases = mutableListOf<Pair<String, JSONObject>>()
                for (i in 0 until releasesArray.length()) {
                    val obj = releasesArray.optJSONObject(i) ?: continue
                    if (obj.optBoolean("draft", false) || obj.optBoolean("prerelease", false)) continue
                    val tag = obj.optString("tag_name").trim()
                    if (tag.isEmpty()) continue
                    validReleases.add(tag to obj)
                }

                if (validReleases.isEmpty()) {
                    return@withContext CheckResult.NoReleaseYet(currentVersion)
                }

                val newerReleases = validReleases
                    .filter { (tag, _) ->
                        val v = tag.removePrefix("v").removePrefix("V")
                        isNewerVersion(v, currentVersion)
                    }
                    .sortedWith { (tagA, _), (tagB, _) ->
                        val vA = tagA.removePrefix("v").removePrefix("V")
                        val vB = tagB.removePrefix("v").removePrefix("V")
                        when {
                            isNewerVersion(vB, vA) -> 1
                            isNewerVersion(vA, vB) -> -1
                            else -> 0
                        }
                    }

                if (newerReleases.isEmpty()) {
                    return@withContext CheckResult.UpToDate(currentVersion)
                }

                val (tagName, latestJson) = newerReleases.first()
                val remoteVersion = tagName.removePrefix("v").removePrefix("V")
                val releaseNotes = latestJson.optString("body").trim()
                val versionNotesList = newerReleases.map { (tag, obj) ->
                    VersionNotes(
                        tagName = tag,
                        rawBody = obj.optString("body").trim()
                    )
                }
                val htmlUrl = latestJson.optString("html_url").ifBlank { RELEASES_PAGE_URL }

                var chosenUrl: String? = null
                var chosenName = "$GITHUB_REPO-$tagName.apk"
                var chosenSize = 0L

                val assets = latestJson.optJSONArray("assets")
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
                        versionNotesList = versionNotesList,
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

    data class DownloadedApk(
        val uri: Uri,
        val fileName: String,
        val displayPath: String,
        val alreadyExisted: Boolean
    )

    fun findExistingDownloadedApk(context: Context, release: ReleaseInfo): DownloadedApk? {
        val safeName = sanitizeApkFileName(release.apkFileName)
        val resolver = context.contentResolver
        val projection = arrayOf(
            MediaStore.Downloads._ID,
            MediaStore.Downloads.DISPLAY_NAME,
            MediaStore.Downloads.SIZE,
            MediaStore.Downloads.IS_PENDING
        )
        val selection = "${MediaStore.Downloads.DISPLAY_NAME} = ? AND ${MediaStore.Downloads.IS_PENDING} = 0"
        return runCatching {
            resolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                arrayOf(safeName),
                "${MediaStore.Downloads.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val id = cursor.getLong(0)
                val size = cursor.getLong(2)
                if (size <= 0L) return@use null
                if (release.apkSizeBytes > 0L && size != release.apkSizeBytes) return@use null
                val uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                DownloadedApk(
                    uri = uri,
                    fileName = safeName,
                    displayPath = "Downloads/$safeName",
                    alreadyExisted = true
                )
            }
        }.getOrNull()
    }

    suspend fun downloadApkToDownloads(
        context: Context,
        release: ReleaseInfo,
        onProgress: (Int) -> Unit
    ): DownloadedApk = withContext(Dispatchers.IO) {
        val downloadUrl = requireNotNull(release.apkDownloadUrl) { "No APK asset URL" }
        findExistingDownloadedApk(context, release)?.let { existing ->
            withContext(Dispatchers.Main) { onProgress(100) }
            return@withContext existing
        }

        val safeName = sanitizeApkFileName(release.apkFileName)
        val resolver = context.contentResolver

        // Remove any stale or partial previous download with the same name owned by this app.
        runCatching {
            resolver.delete(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                "${MediaStore.Downloads.DISPLAY_NAME} = ?",
                arrayOf(safeName)
            )
        }

        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, safeName)
            put(MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Could not create file in Downloads")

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
                (resolver.openOutputStream(itemUri)
                    ?: throw IllegalStateException("Could not open Downloads stream")).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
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

            val readyValues = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            resolver.update(itemUri, readyValues, null, null)

            DownloadedApk(
                uri = itemUri,
                fileName = safeName,
                displayPath = "Downloads/$safeName",
                alreadyExisted = false
            )
        } catch (e: Throwable) {
            runCatching { resolver.delete(itemUri, null, null) }
            if (e is CancellationException) throw e
            throw e
        } finally {
            conn?.disconnect()
        }
    }

    private fun sanitizeApkFileName(rawName: String): String =
        rawName.replace(Regex("[^a-zA-Z0-9._-]"), "_")

    enum class InstallLaunchMethod {
        UNKNOWN_AUTO,
        SYSTEM_INSTALLER
    }

    fun launchApkInstaller(
        context: Context,
        apkUri: Uri,
        preferUnknownAuto: Boolean = true
    ): InstallLaunchMethod {
        if (preferUnknownAuto && UnknownAutoHelper.launchWithUnknownAuto(context, apkUri)) {
            return InstallLaunchMethod.UNKNOWN_AUTO
        }
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(installIntent)
        return InstallLaunchMethod.SYSTEM_INSTALLER
    }

    fun launchApkInstaller(
        context: Context,
        apkFile: File,
        preferUnknownAuto: Boolean = true
    ): InstallLaunchMethod {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        return launchApkInstaller(context, uri, preferUnknownAuto)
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
