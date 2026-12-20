package com.autocast.player.core

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.IntentCompat
import com.autocast.player.R
import java.util.Locale

object CastIntentHelper {

    data class CastDispatchResult(
        val success: Boolean,
        val message: String,
        val normalizedUrl: String? = null
    )

    private val URL_REGEX = Regex("https?://[^\\s<>\"']+")
    private val DIRECT_VIDEO_EXTENSIONS = listOf(
        ".mp4", ".m3u8", ".mpd", ".mkv", ".webm", ".mov", ".ts", ".flv", ".m4v", ".avi", ".3gp"
    )
    private val XTREAM_STREAM_REGEX = Regex(
        "^/(?:live|movie|series)/[^/]+/[^/]+/\\d+(?:\\.[a-z0-9]+)?$",
        RegexOption.IGNORE_CASE
    )
    private val TRAILING_URL_CHARS = charArrayOf('.', ',', ')', '>', ']', '"', '\'', '!', '?')

    fun dispatchUrl(
        context: Context,
        rawUrl: String,
        initialTitle: String? = null,
        enqueue: Boolean = false
    ): CastDispatchResult {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            return CastDispatchResult(false, context.getString(R.string.toast_enter_valid_url))
        }

        val normalizedInput = if (
            trimmed.startsWith("http://") ||
            trimmed.startsWith("https://") ||
            trimmed.startsWith("content://")
        ) {
            trimmed
        } else {
            "https://$trimmed"
        }

        val parsed = Uri.parse(normalizedInput)
        val rawPath = parsed.path.orEmpty()
        val pathLower = rawPath.lowercase(Locale.US)
        val isXtreamStream = XTREAM_STREAM_REGEX.matches(rawPath)
        val isDirectMedia = DIRECT_VIDEO_EXTENSIONS.any { pathLower.endsWith(it) } ||
            isXtreamStream ||
            normalizedInput.startsWith("content://")

        return if (isDirectMedia) {
            val title = initialTitle?.takeIf { it.isNotBlank() }
                ?: parsed.lastPathSegment?.takeIf { it.isNotBlank() }
                ?: normalizedInput
            if (enqueue) {
                val queued = CarCastController.enqueueVideo(parsed, title)
                val msg = if (queued) context.getString(R.string.toast_added_to_queue) else context.getString(R.string.toast_video_sent)
                CastDispatchResult(true, msg, normalizedInput)
            } else {
                CarCastController.playVideo(parsed, title)
                CastDispatchResult(true, context.getString(R.string.toast_video_sent), normalizedInput)
            }
        } else {
            val (normalizedUrl, startSec) = normalizeSharedWebUrl(normalizedInput)
            if (enqueue) {
                val queued = CarCastController.enqueueUrl(normalizedUrl, startSec, initialTitle)
                val msg = if (queued) context.getString(R.string.toast_added_to_queue) else context.getString(R.string.toast_sent_to_car)
                CastDispatchResult(true, msg, normalizedUrl)
            } else {
                CarCastController.castWeb(normalizedUrl, startSec, initialTitle)
                CastDispatchResult(true, context.getString(R.string.toast_sent_to_car), normalizedUrl)
            }
        }
    }

    fun dispatchSharedIntent(
        context: Context,
        intent: Intent?,
        enqueue: Boolean = false
    ): CastDispatchResult {
        if (intent?.action != Intent.ACTION_SEND) {
            return CastDispatchResult(false, context.getString(R.string.toast_no_valid_share_link))
        }
        val mime = intent.type ?: return CastDispatchResult(false, context.getString(R.string.toast_no_valid_share_link))

        if (mime.startsWith("video/")) {
            val uri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                ?: return CastDispatchResult(false, context.getString(R.string.toast_shared_video_missing))
            runCatching {
                context.grantUriPermission(
                    context.packageName,
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            ShareShortcutHelper.reportShareUsed(context)
            val title = queryDisplayName(context, uri) ?: context.getString(R.string.title_shared_video)
            return if (enqueue) {
                val queued = CarCastController.enqueueVideo(uri, title)
                val msg = if (queued) context.getString(R.string.toast_added_to_queue) else context.getString(R.string.toast_video_sent)
                CastDispatchResult(true, msg)
            } else {
                CarCastController.playVideo(uri, title)
                CastDispatchResult(true, context.getString(R.string.toast_video_sent))
            }
        }

        if (mime.startsWith("text/")) {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            val match = URL_REGEX.find(sharedText)
                ?: return CastDispatchResult(false, context.getString(R.string.toast_no_valid_share_link))
            ShareShortcutHelper.reportShareUsed(context)
            val extractedUrl = match.value.trimEnd(*TRAILING_URL_CHARS)
            val subjectTitle = intent.getStringExtra(Intent.EXTRA_SUBJECT)?.trim()
            val prefixTitle = sharedText.substring(0, match.range.first)
                .trim()
                .trimEnd('-', '–', ':', '|', ' ')
                .takeIf { it.isNotBlank() }
            return dispatchUrl(
                context = context,
                rawUrl = extractedUrl,
                initialTitle = subjectTitle?.takeIf { it.isNotBlank() } ?: prefixTitle,
                enqueue = enqueue
            )
        }

        return CastDispatchResult(false, context.getString(R.string.toast_no_valid_share_link))
    }

    fun dispatchFromClipboard(context: Context, enqueue: Boolean = false): CastDispatchResult {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clipText = clipboard?.primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)
            ?.coerceToText(context)
            ?.toString()
            .orEmpty()
        val match = URL_REGEX.find(clipText)
            ?: return CastDispatchResult(false, context.getString(R.string.toast_no_clipboard_link))
        val url = match.value.trimEnd(*TRAILING_URL_CHARS)
        val prefixTitle = clipText.substring(0, match.range.first)
            .trim()
            .trimEnd('-', '–', ':', '|', ' ')
            .takeIf { it.isNotBlank() }
        return dispatchUrl(context, url, prefixTitle, enqueue = enqueue)
    }

    fun isYouTubeUrl(url: String): Boolean {
        val host = runCatching { Uri.parse(url).host.orEmpty().lowercase(Locale.US) }.getOrDefault("")
        return host == "youtu.be" ||
            host.endsWith(".youtu.be") ||
            host == "youtube.com" ||
            host.endsWith(".youtube.com") ||
            url.contains("youtube.com", ignoreCase = true) ||
            url.contains("youtu.be", ignoreCase = true)
    }

    fun isTwitchUrl(url: String): Boolean {
        val host = runCatching { Uri.parse(url).host.orEmpty().lowercase(Locale.US) }.getOrDefault("")
        return host == "twitch.tv" || host.endsWith(".twitch.tv")
    }

    fun isKickUrl(url: String): Boolean {
        val host = runCatching { Uri.parse(url).host.orEmpty().lowercase(Locale.US) }.getOrDefault("")
        return host == "kick.com" || host.endsWith(".kick.com")
    }

    fun detectSourceLabel(url: String): String {
        val rawHost = runCatching { Uri.parse(url).host.orEmpty().lowercase(Locale.US) }.getOrDefault("")
        val host = rawHost.removePrefix("www.").removePrefix("m.").removePrefix("mobile.")
        return when {
            host == "youtube.com" || host == "youtu.be" || host.endsWith(".youtube.com") -> "YouTube"
            host == "instagram.com" || host.endsWith(".instagram.com") -> "Instagram"
            host == "tiktok.com" || host.endsWith(".tiktok.com") -> "TikTok"
            host == "x.com" || host == "twitter.com" || host.endsWith(".twitter.com") -> "X"
            host == "facebook.com" || host == "fb.watch" || host.endsWith(".facebook.com") -> "Facebook"
            host == "twitch.tv" || host.endsWith(".twitch.tv") -> "Twitch"
            host == "vimeo.com" || host.endsWith(".vimeo.com") -> "Vimeo"
            host == "dailymotion.com" || host == "dai.ly" || host.endsWith(".dailymotion.com") -> "Dailymotion"
            host == "reddit.com" || host == "redd.it" || host.endsWith(".reddit.com") -> "Reddit"
            host == "kick.com" || host.endsWith(".kick.com") -> "Kick"
            host.isNotBlank() -> host
            else -> "Web"
        }
    }

    fun queryDisplayName(context: Context, uri: Uri): String? {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        } catch (_: Exception) {
            null
        }
    }

    private fun normalizeSharedWebUrl(rawUrl: String): Pair<String, Double> {
        val uri = Uri.parse(rawUrl)
        val host = uri.host.orEmpty().lowercase(Locale.US)
        val segments = uri.pathSegments
        val startSec = parseStartSeconds(uri.getQueryParameter("t"))

        val normalized = when {
            host == "youtu.be" || host == "www.youtu.be" -> {
                val videoId = segments.firstOrNull().orEmpty()
                if (videoId.isNotBlank()) {
                    "https://m.youtube.com/watch?v=${Uri.encode(videoId)}"
                } else {
                    rawUrl
                }
            }
            (host == "youtube.com" || host == "www.youtube.com" || host == "m.youtube.com" || host == "music.youtube.com") &&
                (segments.firstOrNull() == "shorts" || segments.firstOrNull() == "live") -> {
                val videoId = segments.getOrNull(1).orEmpty()
                if (videoId.isNotBlank()) {
                    "https://m.youtube.com/watch?v=${Uri.encode(videoId)}"
                } else {
                    rawUrl
                }
            }
            (host == "www.youtube.com" || host == "youtube.com" || host == "music.youtube.com") &&
                uri.path == "/watch" -> {
                uri.buildUpon().authority("m.youtube.com").build().toString()
            }
            host == "instagram.com" || host == "www.instagram.com" || host == "m.instagram.com" -> {
                val first = segments.firstOrNull()?.lowercase(Locale.US)
                val second = segments.getOrNull(1)
                when {
                    first == "reels" && !second.isNullOrBlank() ->
                        "https://www.instagram.com/reel/${Uri.encode(second)}/"
                    (first == "reel" || first == "p" || first == "tv") && !second.isNullOrBlank() ->
                        "https://www.instagram.com/$first/${Uri.encode(second)}/"
                    else -> rawUrl
                }
            }
            host == "mobile.twitter.com" || host == "mobile.x.com" -> {
                uri.buildUpon().authority("x.com").build().toString()
            }
            else -> rawUrl
        }
        return normalized to startSec
    }

    private fun parseStartSeconds(raw: String?): Double {
        if (raw.isNullOrBlank()) return 0.0
        val trimmed = raw.trim().lowercase(Locale.US)
        trimmed.toDoubleOrNull()?.let { return it.coerceAtLeast(0.0) }
        val hms = Regex("^(?:(\\d+)h)?(?:(\\d+)m)?(?:(\\d+)s)?$").matchEntire(trimmed)
        if (hms != null) {
            val h = hms.groupValues[1].toLongOrNull() ?: 0L
            val m = hms.groupValues[2].toLongOrNull() ?: 0L
            val s = hms.groupValues[3].toLongOrNull() ?: 0L
            return (h * 3600L + m * 60L + s).toDouble()
        }
        return 0.0
    }
}
