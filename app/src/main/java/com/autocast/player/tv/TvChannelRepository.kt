package com.autocast.player.tv

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

object TvChannelRepository {

    private const val PREFS_NAME = "autocast_live_tv"
    private const val KEY_CHANNELS = "channels_json"
    private const val KEY_FAVORITES = "favorites_set"
    const val MAX_M3U_BYTES = 32 * 1024 * 1024 // 32 MB safety limit against OOM/DoS

    private var appContext: Context? = null

    private val _channels = MutableStateFlow<List<TvChannel>>(emptyList())
    val channels: StateFlow<List<TvChannel>> = _channels.asStateFlow()

    private val _favoriteIds = MutableStateFlow<Set<String>>(emptySet())
    val favoriteIds: StateFlow<Set<String>> = _favoriteIds.asStateFlow()

    fun init(context: Context) {
        if (appContext != null) return
        val ctx = context.applicationContext
        appContext = ctx

        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedJson = prefs.getString(KEY_CHANNELS, null)

        _channels.value = if (!savedJson.isNullOrBlank()) {
            decodeChannels(savedJson)
        } else {
            emptyList()
        }
        _favoriteIds.value = prefs.getStringSet(KEY_FAVORITES, emptySet())?.toSet() ?: emptySet()
    }

    fun addChannel(name: String, streamUrl: String, category: String): TvChannel {
        val cleanUrl = streamUrl.trim()
        val cleanName = name.trim().ifBlank { "Live Channel" }
        val cleanCategory = category.trim().ifBlank { "General" }
        val channel = TvChannel(
            id = M3uParser.buildId(cleanUrl),
            name = cleanName,
            streamUrl = cleanUrl,
            category = cleanCategory
        )
        val updated = _channels.value.filterNot { it.streamUrl == cleanUrl } + channel
        _channels.value = updated
        persistChannels(updated)
        return channel
    }

    fun removeChannel(id: String) {
        val updated = _channels.value.filterNot { it.id == id }
        _channels.value = updated
        persistChannels(updated)

        if (_favoriteIds.value.contains(id)) {
            val updatedFavs = _favoriteIds.value - id
            _favoriteIds.value = updatedFavs
            persistFavorites(updatedFavs)
        }
    }

    fun toggleFavorite(id: String) {
        val current = _favoriteIds.value
        val updated = if (current.contains(id)) current - id else current + id
        _favoriteIds.value = updated
        persistFavorites(updated)
    }

    fun importFromM3uText(content: String, replaceExisting: Boolean): Int {
        val parsed = M3uParser.parse(content)
        if (parsed.isEmpty()) return 0

        val merged = if (replaceExisting) {
            parsed
        } else {
            val byUrl = LinkedHashMap<String, TvChannel>()
            _channels.value.forEach { byUrl[it.streamUrl] = it }
            parsed.forEach { byUrl[it.streamUrl] = it }
            byUrl.values.toList()
        }
        _channels.value = merged
        persistChannels(merged)
        return parsed.size
    }

    fun readBoundedUtf8(input: InputStream, maxBytes: Int = MAX_M3U_BYTES): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            total += read
            if (total > maxBytes) {
                throw IllegalStateException("M3U file exceeds ${maxBytes / (1024 * 1024)} MB limit")
            }
            out.write(buffer, 0, read)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    suspend fun importFromM3uUrl(urlString: String, replaceExisting: Boolean): Int =
        withContext(Dispatchers.IO) {
            val normalized = if (
                urlString.startsWith("http://", ignoreCase = true) ||
                urlString.startsWith("https://", ignoreCase = true)
            ) {
                urlString.trim()
            } else {
                "https://${urlString.trim()}"
            }
            val conn = (URL(normalized).openConnection() as HttpURLConnection).apply {
                connectTimeout = 12_000
                readTimeout = 12_000
                requestMethod = "GET"
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "ArcCast/1.1.1")
            }
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("HTTP $code")
                }
                val contentLen = conn.contentLengthLong
                if (contentLen > MAX_M3U_BYTES.toLong()) {
                    throw IllegalStateException("M3U exceeds ${MAX_M3U_BYTES / (1024 * 1024)} MB limit")
                }
                val body = conn.inputStream.use { readBoundedUtf8(it) }
                importFromM3uText(body, replaceExisting)
            } finally {
                conn.disconnect()
            }
        }

    suspend fun importFromXtream(
        serverUrl: String,
        username: String,
        password: String,
        replaceExisting: Boolean
    ): Int = withContext(Dispatchers.IO) {
        val rawBase = serverUrl.trim().trimEnd('/')
        val base = if (
            rawBase.startsWith("http://", ignoreCase = true) ||
            rawBase.startsWith("https://", ignoreCase = true)
        ) {
            rawBase
        } else {
            "http://$rawBase"
        }
        val u = URLEncoder.encode(username.trim(), "UTF-8")
        val p = URLEncoder.encode(password.trim(), "UTF-8")
        val hlsPlaylist = "$base/get.php?username=$u&password=$p&type=m3u_plus&output=m3u8"
        val tsPlaylist = "$base/get.php?username=$u&password=$p&type=m3u_plus&output=ts"

        val hlsResult = runCatching { importFromM3uUrl(hlsPlaylist, replaceExisting) }
        val hlsCount = hlsResult.getOrNull() ?: 0
        if (hlsCount > 0) return@withContext hlsCount

        importFromM3uUrl(tsPlaylist, replaceExisting)
    }

    fun clearAllChannels() {
        _channels.value = emptyList()
        _favoriteIds.value = emptySet()
        appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.edit()
            ?.remove(KEY_CHANNELS)
            ?.remove(KEY_FAVORITES)
            ?.apply()
    }

    private fun persistChannels(list: List<TvChannel>) {
        val prefs = appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) ?: return
        val arr = JSONArray()
        list.forEach { ch ->
            arr.put(
                JSONObject().apply {
                    put("id", ch.id)
                    put("name", ch.name)
                    put("streamUrl", ch.streamUrl)
                    put("category", ch.category)
                }
            )
        }
        prefs.edit().putString(KEY_CHANNELS, arr.toString()).apply()
    }

    private fun persistFavorites(favs: Set<String>) {
        val prefs = appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) ?: return
        prefs.edit().putStringSet(KEY_FAVORITES, favs).apply()
    }

    private fun decodeChannels(raw: String): List<TvChannel> {
        return try {
            val arr = JSONArray(raw)
            val list = ArrayList<TvChannel>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val url = obj.optString("streamUrl").trim()
                if (url.isEmpty()) continue
                list.add(
                    TvChannel(
                        id = obj.optString("id").ifBlank { M3uParser.buildId(url) },
                        name = obj.optString("name").ifBlank { "Live Channel" },
                        streamUrl = url,
                        category = obj.optString("category").ifBlank { "General" }
                    )
                )
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }
}
