package com.autocast.player.core

import android.net.Uri
import android.util.Log
import androidx.media3.common.MimeTypes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

object WebStreamSniffer {

    private const val TAG = "WebStreamSniffer"
    private const val PROBE_CONNECT_TIMEOUT_MS = 2_500
    private const val PROBE_READ_TIMEOUT_MS = 2_500
    private const val PROBE_MAX_BYTES = 512

    data class SniffedStream(
        val streamUrl: String,
        val pageUrl: String,
        val pageTitle: String,
        val headers: Map<String, String>,
        val mimeType: String?
    )

    private val BLOCKED_HOST_TOKENS = listOf(
        "doubleclick",
        "googlesyndication",
        "googleadservices",
        "imasdk",
        "adsystem",
        "adservice",
        "adnxs",
        "taboola",
        "outbrain",
        "analytics",
        "telemetry",
        "pixel",
        "beacon",
        "youtube.com",
        "youtu.be",
        "googlevideo.com",
        "fonts.googleapis.com",
        "fonts.gstatic.com"
    )

    private val BLOCKED_PATH_TOKENS = listOf(
        "/ads/",
        "/ad/",
        "vast",
        "vmap",
        "analytics",
        "telemetry",
        "pixel",
        "beacon"
    )

    private val SEGMENT_EXTENSIONS = listOf(
        ".ts",
        ".m4s",
        ".cmfv",
        ".cmfa",
        ".aac",
        ".key"
    )

    private val STATIC_ASSET_EXTENSIONS = listOf(
        ".js",
        ".mjs",
        ".css",
        ".html",
        ".htm",
        ".json",
        ".png",
        ".jpg",
        ".jpeg",
        ".webp",
        ".gif",
        ".svg",
        ".ico",
        ".woff",
        ".woff2",
        ".ttf",
        ".otf",
        ".eot",
        ".vtt",
        ".srt",
        ".ass",
        ".mp4",
        ".webm",
        ".mp3",
        ".ogg",
        ".wav",
        ".pdf",
        ".zip"
    )

    private val DECORATIVE_VIDEO_TOKENS = listOf(
        "preview",
        "thumb",
        "poster",
        "avatar",
        "sprite",
        "emoji",
        "sticker",
        "icon",
        "logo",
        "banner",
        "intro",
        "bumper",
        "promo",
        "teaser",
        "loading",
        "spinner",
        "background",
        "hover"
    )

    private val PROBE_PATH_OR_QUERY_TOKENS = listOf(
        "hls",
        "dash",
        "m3u",
        "mpd",
        "manifest",
        "playlist",
        "master",
        "chunklist",
        "playback",
        "/stream",
        "/live/",
        "/edge/",
        "/play/",
        "/video/",
        "/media/",
        ".txt"
    )

    private val HLS_QUERY_HINTS = listOf(
        "m3u8",
        "format=hls",
        "type=hls",
        "output=hls",
        "protocol=hls"
    )

    private val DASH_QUERY_HINTS = listOf(
        "format=dash",
        "type=dash",
        "type=mpd",
        "output=dash",
        "protocol=dash"
    )

    private val XTREAM_STREAM_REGEX = Regex(
        "^/(?:live|movie|series)/[^/]+/[^/]+/\\d+(?:\\.[a-z0-9]+)?$",
        RegexOption.IGNORE_CASE
    )

    fun detectMimeType(streamUrl: String, pageUrl: String): String? {
        if (streamUrl.isBlank()) return null
        if (CastIntentHelper.isYouTubeUrl(pageUrl)) return null

        val uri = runCatching { Uri.parse(streamUrl) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return null
        if (scheme != "http" && scheme != "https") return null

        val host = uri.host.orEmpty().lowercase(Locale.US)
        if (BLOCKED_HOST_TOKENS.any { host.contains(it) }) return null

        val rawPath = uri.path.orEmpty()
        val path = rawPath.lowercase(Locale.US)
        val query = uri.encodedQuery.orEmpty().lowercase(Locale.US)
        val lowerFull = streamUrl.lowercase(Locale.US)

        if (BLOCKED_PATH_TOKENS.any { path.contains(it) || query.contains(it) }) return null

        // Recognize Xtream Codes live/VOD stream URLs before filtering out generic .ts segments
        if (XTREAM_STREAM_REGEX.matches(rawPath)) {
            return when {
                path.endsWith(".m3u8") -> MimeTypes.APPLICATION_M3U8
                path.endsWith(".mpd") -> MimeTypes.APPLICATION_MPD
                path.endsWith(".mkv") -> MimeTypes.VIDEO_MATROSKA
                path.endsWith(".mp4") || path.endsWith(".m4v") || path.endsWith(".mov") -> MimeTypes.VIDEO_MP4
                path.endsWith(".flv") -> MimeTypes.VIDEO_FLV
                path.endsWith(".webm") -> MimeTypes.VIDEO_WEBM
                path.endsWith(".ts") || path.startsWith("/live/") -> MimeTypes.VIDEO_MP2T
                else -> null
            }
        }

        if (SEGMENT_EXTENSIONS.any { path.endsWith(it) }) return null

        if (path.endsWith(".m3u8") ||
            path.contains(".m3u8/") ||
            path.endsWith(".m3u") ||
            path.contains("chunklist") ||
            HLS_QUERY_HINTS.any { query.contains(it) } ||
            (host.contains("usher.ttvnw.net") && path.contains("/hls/")) ||
            (host.contains("playback.live-video.net") && path.contains("master"))
        ) {
            return MimeTypes.APPLICATION_M3U8
        }
        if (path.endsWith(".mpd") ||
            path.contains(".mpd/") ||
            DASH_QUERY_HINTS.any { query.contains(it) }
        ) {
            return MimeTypes.APPLICATION_MPD
        }
        if (path.endsWith(".mkv") || path.endsWith(".flv")) {
            if (DECORATIVE_VIDEO_TOKENS.any { lowerFull.contains(it) }) return null
            return if (path.endsWith(".mkv")) MimeTypes.VIDEO_MATROSKA else MimeTypes.VIDEO_FLV
        }

        return null
    }

    /**
     * Fast non-blocking check for URLs that might be obfuscated or extensionless HLS/DASH manifests
     * (e.g., `.txt` playlists or token-only `/stream/abc123` URLs used by web video players).
     */
    fun isProbeCandidate(
        streamUrl: String,
        pageUrl: String,
        requestHeaders: Map<String, String>?
    ): Boolean {
        if (streamUrl.isBlank()) return false
        if (CastIntentHelper.isYouTubeUrl(pageUrl)) return false

        val uri = runCatching { Uri.parse(streamUrl) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return false
        if (scheme != "http" && scheme != "https") return false

        val host = uri.host.orEmpty().lowercase(Locale.US)
        if (BLOCKED_HOST_TOKENS.any { host.contains(it) }) return false

        val path = uri.path.orEmpty().lowercase(Locale.US)
        val query = uri.encodedQuery.orEmpty().lowercase(Locale.US)
        if (BLOCKED_PATH_TOKENS.any { path.contains(it) || query.contains(it) }) return false
        if (SEGMENT_EXTENSIONS.any { path.endsWith(it) }) return false
        if (STATIC_ASSET_EXTENSIONS.any { path.endsWith(it) }) return false

        val acceptHeader = requestHeaders?.entries
            ?.firstOrNull { it.key.equals("Accept", ignoreCase = true) }
            ?.value
            ?.lowercase(Locale.US)
            .orEmpty()
        if (acceptHeader.contains("mpegurl") || acceptHeader.contains("dash+xml")) {
            return true
        }

        val combined = "$path?$query"
        return PROBE_PATH_OR_QUERY_TOKENS.any { combined.contains(it) }
    }

    /**
     * Performs a tiny 512-byte HTTP Range GET to verify whether an obfuscated/extensionless URL
     * is actually an HLS (#EXTM3U) or MPEG-DASH (<MPD) manifest.
     */
    suspend fun probeManifestMimeType(
        streamUrl: String,
        headers: Map<String, String>
    ): String? = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(streamUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = PROBE_CONNECT_TIMEOUT_MS
                readTimeout = PROBE_READ_TIMEOUT_MS
                instanceFollowRedirects = true
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
                setRequestProperty("Range", "bytes=0-${PROBE_MAX_BYTES - 1}")
            }

            val code = conn.responseCode
            if (code !in 200..299 && code != 206) {
                return@withContext null
            }

            val contentType = conn.contentType.orEmpty().lowercase(Locale.US)
            when {
                contentType.contains("mpegurl") -> return@withContext MimeTypes.APPLICATION_M3U8
                contentType.contains("dash+xml") -> return@withContext MimeTypes.APPLICATION_MPD
                contentType.startsWith("image/") ||
                    contentType.startsWith("font/") ||
                    contentType.contains("javascript") ||
                    contentType.contains("text/html") ||
                    contentType.contains("text/css") -> return@withContext null
            }

            val head = conn.inputStream.use { input ->
                val buf = ByteArray(PROBE_MAX_BYTES)
                var total = 0
                while (total < buf.size) {
                    val read = input.read(buf, total, buf.size - total)
                    if (read <= 0) break
                    total += read
                }
                String(buf, 0, total, Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
            }

            if (head.startsWith("#EXTM3U") &&
                (head.contains("#EXT-X-STREAM-INF") ||
                    head.contains("#EXT-X-TARGETDURATION") ||
                    head.contains("#EXT-X-VERSION") ||
                    head.contains("#EXTINF"))
            ) {
                Log.i(TAG, "Probed obfuscated HLS manifest via #EXTM3U: $streamUrl")
                return@withContext MimeTypes.APPLICATION_M3U8
            }

            if (head.contains("<MPD", ignoreCase = true) &&
                (head.contains("mpeg:dash", ignoreCase = true) ||
                    head.contains("mediaPresentationDuration", ignoreCase = true) ||
                    head.contains("<Period", ignoreCase = true))
            ) {
                Log.i(TAG, "Probed obfuscated DASH manifest via <MPD: $streamUrl")
                return@withContext MimeTypes.APPLICATION_MPD
            }

            null
        } catch (_: Throwable) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    fun buildHeaders(
        requestHeaders: Map<String, String>?,
        streamUrl: String,
        pageUrl: String,
        fallbackUserAgent: String,
        cookie: String?
    ): Map<String, String> {
        val result = linkedMapOf<String, String>()

        fun findHeader(targetName: String): String? {
            if (requestHeaders == null) return null
            return requestHeaders.entries
                .firstOrNull { it.key.equals(targetName, ignoreCase = true) }
                ?.value
                ?.takeIf { it.isNotBlank() }
        }

        val referer = findHeader("Referer") ?: pageUrl.takeIf {
            it.startsWith("http://") || it.startsWith("https://")
        }
        if (!referer.isNullOrBlank()) {
            result["Referer"] = referer
        }

        findHeader("Origin")?.let { result["Origin"] = it }

        val ua = findHeader("User-Agent") ?: fallbackUserAgent
        if (ua.isNotBlank()) {
            result["User-Agent"] = ua
        }

        findHeader("Accept")?.let { result["Accept"] = it }

        if (!cookie.isNullOrBlank()) {
            result["Cookie"] = cookie
        }

        return result
    }
}
