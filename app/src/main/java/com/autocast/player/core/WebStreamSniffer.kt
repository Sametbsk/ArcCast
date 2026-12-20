package com.autocast.player.core

import android.net.Uri
import androidx.media3.common.MimeTypes
import java.util.Locale

object WebStreamSniffer {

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
        "googlevideo.com"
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

        if (path.endsWith(".m3u8") || path.contains(".m3u8/") || query.contains("m3u8") ||
            path.endsWith(".m3u") || path.contains("chunklist")
        ) {
            return MimeTypes.APPLICATION_M3U8
        }
        if (path.endsWith(".mpd") || path.contains(".mpd/")) {
            return MimeTypes.APPLICATION_MPD
        }
        if (path.endsWith(".mkv") || path.endsWith(".flv")) {
            if (DECORATIVE_VIDEO_TOKENS.any { lowerFull.contains(it) }) return null
            return if (path.endsWith(".mkv")) MimeTypes.VIDEO_MATROSKA else MimeTypes.VIDEO_FLV
        }

        return null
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
