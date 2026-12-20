package com.autocast.player.core

import android.net.Uri
import android.util.Log
import androidx.media3.common.MimeTypes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlin.random.Random

/**
 * Lightweight native HLS stream extractor for Twitch (live & VOD) and Kick (live & VOD).
 * Adds zero external dependencies and falls back cleanly to WebView + WebStreamSniffer
 * whenever a channel is offline, VOD-gated, or behind browser-only session checks.
 */
object LivePlatformExtractor {

    private const val TAG = "LivePlatformExtractor"
    private const val TIMEOUT_MS = 10_000L
    private const val HTTP_CONNECT_TIMEOUT_MS = 8_000
    private const val HTTP_READ_TIMEOUT_MS = 8_000

    private const val TWITCH_GQL_URL = "https://gql.twitch.tv/gql"
    private const val TWITCH_WEB_CLIENT_ID = "kimne78kx3ncx6brgo4mv6wki5h1ko"
    private const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val TWITCH_RESERVED_SLUGS = setOf(
        "directory",
        "downloads",
        "jobs",
        "turbo",
        "p",
        "settings",
        "subscriptions",
        "inventory",
        "drops",
        "wallet",
        "search",
        "following",
        "browse",
        "login",
        "signup",
        "videos",
        "popout",
        "embed"
    )

    private val KICK_RESERVED_SLUGS = setOf(
        "browse",
        "categories",
        "following",
        "search",
        "login",
        "signup",
        "terms",
        "privacy",
        "community-guidelines",
        "dmca",
        "help",
        "about",
        "dashboard",
        "transactions",
        "subscriptions",
        "video"
    )

    data class ExtractedLiveStream(
        val platform: String,
        val originalUrl: String,
        val streamUrl: String,
        val title: String,
        val isLive: Boolean,
        val headers: Map<String, String>,
        val mimeType: String = MimeTypes.APPLICATION_M3U8
    )

    fun isSupportedUrl(url: String): Boolean {
        return CastIntentHelper.isTwitchUrl(url) || CastIntentHelper.isKickUrl(url)
    }

    suspend fun extract(rawUrl: String): ExtractedLiveStream? {
        return withContext(Dispatchers.IO) {
            withTimeoutOrNull(TIMEOUT_MS) {
                try {
                    when {
                        CastIntentHelper.isTwitchUrl(rawUrl) -> extractTwitch(rawUrl)
                        CastIntentHelper.isKickUrl(rawUrl) -> extractKick(rawUrl)
                        else -> null
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "Extraction failed for $rawUrl: ${t.javaClass.simpleName}: ${t.message}")
                    null
                }
            }
        }
    }

    private fun extractTwitch(rawUrl: String): ExtractedLiveStream? {
        val uri = runCatching { Uri.parse(rawUrl) }.getOrNull() ?: return null
        val segments = uri.pathSegments.filter { it.isNotBlank() }
        if (segments.isEmpty()) return null

        val first = segments[0].lowercase(Locale.US)
        if (first == "videos" && segments.size >= 2) {
            val vodId = segments[1].filter { it.isDigit() }
            if (vodId.isBlank()) return null
            return extractTwitchVod(rawUrl, vodId)
        }

        // Handle /popout/<channel>/... or /<channel>
        val channel = if (first == "popout" && segments.size >= 2) {
            segments[1].lowercase(Locale.US)
        } else {
            first
        }
        if (channel.isBlank() || channel in TWITCH_RESERVED_SLUGS) return null
        // Skip clip URLs like /<channel>/clip/<slug> so WebView handles clips normally
        if (segments.getOrNull(1)?.equals("clip", ignoreCase = true) == true) return null

        return extractTwitchLive(rawUrl, channel)
    }

    private fun extractTwitchLive(rawUrl: String, channel: String): ExtractedLiveStream? {
        val query = """
            query {
              streamPlaybackAccessToken(
                channelName: "$channel",
                params: {
                  platform: "web",
                  playerBackend: "mediaplayer",
                  playerType: "site"
                }
              ) {
                value
                signature
              }
              user(login: "$channel") {
                displayName
                stream {
                  title
                }
              }
            }
        """.trimIndent()

        val payload = JSONObject().put("query", query).toString()
        val responseBody = httpPostJson(
            url = TWITCH_GQL_URL,
            jsonBody = payload,
            headers = mapOf(
                "Client-ID" to TWITCH_WEB_CLIENT_ID,
                "Origin" to "https://www.twitch.tv",
                "Referer" to "https://www.twitch.tv/",
                "User-Agent" to BROWSER_UA
            )
        ) ?: return null

        val data = JSONObject(responseBody).optJSONObject("data") ?: return null
        val user = data.optJSONObject("user")
        val streamObj = user?.optJSONObject("stream")
        if (streamObj == null) {
            Log.i(TAG, "Twitch channel '$channel' appears offline; falling back to WebView")
            return null
        }

        val tokenObj = data.optJSONObject("streamPlaybackAccessToken") ?: return null
        val token = tokenObj.optString("value").takeIf { it.isNotBlank() } ?: return null
        val sig = tokenObj.optString("signature").takeIf { it.isNotBlank() } ?: return null

        val displayName = user.optString("displayName").takeIf { it.isNotBlank() } ?: channel
        val streamTitle = streamObj.optString("title").trim()
        val title = if (streamTitle.isNotBlank()) "$displayName — $streamTitle" else displayName

        val encodedToken = URLEncoder.encode(token, "UTF-8")
        val encodedSig = URLEncoder.encode(sig, "UTF-8")
        val p = Random.nextInt(100_000, 9_999_999)
        val hlsUrl = "https://usher.ttvnw.net/api/channel/hls/${Uri.encode(channel)}.m3u8" +
            "?allow_source=true" +
            "&allow_audio_only=false" +
            "&fast_bread=true" +
            "&p=$p" +
            "&player_backend=mediaplayer" +
            "&playlist_include_framerate=true" +
            "&reassignments_supported=true" +
            "&sig=$encodedSig" +
            "&supported_codecs=avc1" +
            "&token=$encodedToken"

        Log.i(TAG, "Extracted Twitch live HLS for '$channel' ($title)")
        return ExtractedLiveStream(
            platform = "Twitch",
            originalUrl = rawUrl,
            streamUrl = hlsUrl,
            title = title,
            isLive = true,
            headers = mapOf(
                "Referer" to "https://www.twitch.tv/",
                "Origin" to "https://www.twitch.tv",
                "User-Agent" to BROWSER_UA
            )
        )
    }

    private fun extractTwitchVod(rawUrl: String, vodId: String): ExtractedLiveStream? {
        val query = """
            query {
              videoPlaybackAccessToken(
                id: "$vodId",
                params: {
                  platform: "web",
                  playerBackend: "mediaplayer",
                  playerType: "site"
                }
              ) {
                value
                signature
              }
              video(id: "$vodId") {
                title
                owner {
                  displayName
                }
              }
            }
        """.trimIndent()

        val payload = JSONObject().put("query", query).toString()
        val responseBody = httpPostJson(
            url = TWITCH_GQL_URL,
            jsonBody = payload,
            headers = mapOf(
                "Client-ID" to TWITCH_WEB_CLIENT_ID,
                "Origin" to "https://www.twitch.tv",
                "Referer" to "https://www.twitch.tv/",
                "User-Agent" to BROWSER_UA
            )
        ) ?: return null

        val data = JSONObject(responseBody).optJSONObject("data") ?: return null
        val tokenObj = data.optJSONObject("videoPlaybackAccessToken") ?: return null
        val token = tokenObj.optString("value").takeIf { it.isNotBlank() } ?: return null
        val sig = tokenObj.optString("signature").takeIf { it.isNotBlank() } ?: return null

        val videoObj = data.optJSONObject("video")
        val owner = videoObj?.optJSONObject("owner")?.optString("displayName").orEmpty()
        val vodTitle = videoObj?.optString("title").orEmpty().trim()
        val title = when {
            owner.isNotBlank() && vodTitle.isNotBlank() -> "$owner — $vodTitle"
            vodTitle.isNotBlank() -> vodTitle
            owner.isNotBlank() -> owner
            else -> "Twitch VOD $vodId"
        }

        val encodedToken = URLEncoder.encode(token, "UTF-8")
        val encodedSig = URLEncoder.encode(sig, "UTF-8")
        val p = Random.nextInt(100_000, 9_999_999)
        val hlsUrl = "https://usher.ttvnw.net/vod/${Uri.encode(vodId)}.m3u8" +
            "?allow_source=true" +
            "&allow_audio_only=false" +
            "&nauth=$encodedToken" +
            "&nauthsig=$encodedSig" +
            "&p=$p" +
            "&player_backend=mediaplayer" +
            "&playlist_include_framerate=true" +
            "&reassignments_supported=true" +
            "&supported_codecs=avc1"

        Log.i(TAG, "Extracted Twitch VOD HLS for id=$vodId ($title)")
        return ExtractedLiveStream(
            platform = "Twitch",
            originalUrl = rawUrl,
            streamUrl = hlsUrl,
            title = title,
            isLive = false,
            headers = mapOf(
                "Referer" to "https://www.twitch.tv/",
                "Origin" to "https://www.twitch.tv",
                "User-Agent" to BROWSER_UA
            )
        )
    }

    private fun extractKick(rawUrl: String): ExtractedLiveStream? {
        val uri = runCatching { Uri.parse(rawUrl) }.getOrNull() ?: return null
        val segments = uri.pathSegments.filter { it.isNotBlank() }
        if (segments.isEmpty()) return null

        // Handle /video/<uuid> or /<channel>/videos/<uuid>
        val firstLower = segments[0].lowercase(Locale.US)
        if (firstLower == "video" && segments.size >= 2) {
            return extractKickVod(rawUrl, segments[1])
        }
        if (segments.size >= 3 && segments[1].equals("videos", ignoreCase = true)) {
            return extractKickVod(rawUrl, segments[2])
        }

        if (firstLower in KICK_RESERVED_SLUGS) return null
        val slug = segments[0].trim()
        if (slug.isBlank()) return null

        val apiUrl = "https://kick.com/api/v2/channels/${Uri.encode(slug)}"
        val body = httpGetJson(
            url = apiUrl,
            headers = mapOf(
                "Accept" to "application/json, text/plain, */*",
                "Referer" to "https://kick.com/",
                "Origin" to "https://kick.com",
                "User-Agent" to BROWSER_UA
            )
        ) ?: return null

        val json = JSONObject(body)
        val playbackUrl = json.optString("playback_url").trim()
        val livestream = json.optJSONObject("livestream")
        if (playbackUrl.isBlank() || livestream == null || !livestream.optBoolean("is_live", true)) {
            Log.i(TAG, "Kick channel '$slug' offline or no playback_url; falling back to WebView")
            return null
        }

        val username = json.optJSONObject("user")?.optString("username")?.takeIf { it.isNotBlank() } ?: slug
        val sessionTitle = livestream.optString("session_title").trim()
        val title = if (sessionTitle.isNotBlank()) "$username — $sessionTitle" else username

        Log.i(TAG, "Extracted Kick live HLS for '$slug' ($title)")
        return ExtractedLiveStream(
            platform = "Kick",
            originalUrl = rawUrl,
            streamUrl = playbackUrl,
            title = title,
            isLive = true,
            headers = mapOf(
                "Referer" to "https://kick.com/",
                "Origin" to "https://kick.com",
                "User-Agent" to BROWSER_UA
            )
        )
    }

    private fun extractKickVod(rawUrl: String, uuid: String): ExtractedLiveStream? {
        val apiUrl = "https://kick.com/api/v1/video/${Uri.encode(uuid)}"
        val body = httpGetJson(
            url = apiUrl,
            headers = mapOf(
                "Accept" to "application/json, text/plain, */*",
                "Referer" to "https://kick.com/",
                "Origin" to "https://kick.com",
                "User-Agent" to BROWSER_UA
            )
        ) ?: return null

        val json = JSONObject(body)
        val sourceUrl = json.optString("source").trim()
        if (sourceUrl.isBlank()) return null

        val livestream = json.optJSONObject("livestream")
        val channelName = livestream?.optJSONObject("channel")
            ?.optJSONObject("user")
            ?.optString("username")
            .orEmpty()
        val sessionTitle = livestream?.optString("session_title").orEmpty().trim()
        val title = when {
            channelName.isNotBlank() && sessionTitle.isNotBlank() -> "$channelName — $sessionTitle"
            sessionTitle.isNotBlank() -> sessionTitle
            channelName.isNotBlank() -> channelName
            else -> "Kick Video"
        }

        Log.i(TAG, "Extracted Kick VOD HLS for uuid=$uuid ($title)")
        return ExtractedLiveStream(
            platform = "Kick",
            originalUrl = rawUrl,
            streamUrl = sourceUrl,
            title = title,
            isLive = false,
            headers = mapOf(
                "Referer" to "https://kick.com/",
                "Origin" to "https://kick.com",
                "User-Agent" to BROWSER_UA
            )
        )
    }

    private fun httpGetJson(url: String, headers: Map<String, String>): String? {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = HTTP_CONNECT_TIMEOUT_MS
            readTimeout = HTTP_READ_TIMEOUT_MS
            instanceFollowRedirects = true
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) {
                Log.d(TAG, "GET $url returned HTTP $code")
                return null
            }
            conn.inputStream.use { readUtf8(it) }
        } finally {
            conn.disconnect()
        }
    }

    private fun httpPostJson(url: String, jsonBody: String, headers: Map<String, String>): String? {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = HTTP_CONNECT_TIMEOUT_MS
            readTimeout = HTTP_READ_TIMEOUT_MS
            instanceFollowRedirects = true
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        return try {
            conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code !in 200..299) {
                Log.d(TAG, "POST $url returned HTTP $code")
                return null
            }
            conn.inputStream.use { readUtf8(it) }
        } finally {
            conn.disconnect()
        }
    }

    private fun readUtf8(input: java.io.InputStream): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val read = input.read(buf)
            if (read == -1) break
            out.write(buf, 0, read)
        }
        return out.toString(Charsets.UTF_8.name())
    }
}
