package com.autocast.player.core

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

/**
 * Lightweight LRU store for remembering playback positions of long-form videos
 * (local files, YouTube videos, VODs) so playback automatically resumes where you left off.
 */
object PlaybackPositionStore {

    private const val PREFS_NAME = "autocast_resume_positions"
    private const val KEY_ENTRIES = "entries_json"
    private const val MAX_ENTRIES = 30
    private const val MIN_DURATION_TO_SAVE_MS = 120_000L // 2 minutes
    private const val MIN_POSITION_TO_SAVE_MS = 15_000L  // ignore first 15s
    private const val END_THRESHOLD_MS = 30_000L         // clear if < 30s remaining

    private var prefs: SharedPreferences? = null
    private val cache = LinkedHashMap<String, Long>()

    fun init(context: Context) {
        if (prefs != null) return
        val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = sp
        loadFromPrefs(sp)
    }

    @Synchronized
    fun getSavedPositionMs(key: String?): Long {
        if (key.isNullOrBlank()) return 0L
        return cache[key] ?: 0L
    }

    @Synchronized
    fun updatePosition(key: String?, positionMs: Long, durationMs: Long) {
        if (key.isNullOrBlank()) return
        if (durationMs < MIN_DURATION_TO_SAVE_MS) return

        val remainingMs = durationMs - positionMs
        if (positionMs < MIN_POSITION_TO_SAVE_MS || remainingMs <= END_THRESHOLD_MS) {
            if (cache.remove(key) != null) {
                persistLocked()
            }
            return
        }

        // Refresh LRU order
        cache.remove(key)
        cache[key] = positionMs
        while (cache.size > MAX_ENTRIES) {
            val oldestKey = cache.entries.firstOrNull()?.key ?: break
            cache.remove(oldestKey)
        }
        persistLocked()
    }

    @Synchronized
    fun clearPosition(key: String?) {
        if (key.isNullOrBlank()) return
        if (cache.remove(key) != null) {
            persistLocked()
        }
    }

    fun formatResumeTime(positionMs: Long): String {
        val totalSec = (positionMs / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return if (hours > 0L) {
            String.format("%d:%02d:%02d", hours, mins, secs)
        } else {
            String.format("%d:%02d", mins, secs)
        }
    }

    private fun loadFromPrefs(sp: SharedPreferences) {
        val raw = sp.getString(KEY_ENTRIES, null) ?: return
        runCatching {
            val json = JSONObject(raw)
            val keys = json.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = json.optLong(k, 0L)
                if (v > 0L) cache[k] = v
            }
        }
    }

    private fun persistLocked() {
        val json = JSONObject()
        cache.forEach { (k, v) -> json.put(k, v) }
        prefs?.edit()?.putString(KEY_ENTRIES, json.toString())?.apply()
    }
}
