package com.magicraft.tvshell

import android.content.Context
import org.json.JSONObject

/**
 * Lightweight SharedPreferences-backed store for per-URL playback resume positions.
 * Keeps up to [MAX_ENTRIES] most recently updated items and drops entries once finished.
 */
class PlaybackHistoryStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun normalizeKey(rawUrl: String): String =
        rawUrl.substringBefore('#').trim()

    fun getPositionMs(rawUrl: String): Long {
        if (rawUrl.isBlank()) return 0L
        val key = normalizeKey(rawUrl)
        val obj = loadAll().optJSONObject(key) ?: return 0L
        val posMs = obj.optLong("posMs", 0L)
        val durMs = obj.optLong("durMs", 0L)
        if (posMs < MIN_RESUME_MS) return 0L
        if (durMs > 0L && (durMs - posMs < FINISH_REMAINING_MS || posMs.toDouble() / durMs >= FINISH_RATIO)) {
            return 0L
        }
        return posMs
    }

    fun savePosition(rawUrl: String, posMs: Long, durMs: Long) {
        if (rawUrl.isBlank()) return
        val key = normalizeKey(rawUrl)
        val all = loadAll()
        val finished = durMs > 0L && (durMs - posMs < FINISH_REMAINING_MS || posMs.toDouble() / durMs >= FINISH_RATIO)
        if (finished || posMs < MIN_RESUME_MS) {
            if (all.has(key)) {
                all.remove(key)
                persist(all)
            }
            return
        }
        all.put(key, JSONObject().apply {
            put("posMs", posMs)
            put("durMs", durMs)
            put("updatedAt", System.currentTimeMillis())
        })
        pruneIfNeeded(all)
        persist(all)
    }

    fun remove(rawUrl: String) {
        if (rawUrl.isBlank()) return
        val key = normalizeKey(rawUrl)
        val all = loadAll()
        if (all.has(key)) {
            all.remove(key)
            persist(all)
        }
    }

    private fun loadAll(): JSONObject {
        val raw = prefs.getString(KEY_HISTORY, null) ?: return JSONObject()
        return runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
    }

    private fun pruneIfNeeded(all: JSONObject) {
        if (all.length() <= MAX_ENTRIES) return
        val keys = mutableListOf<Pair<String, Long>>()
        val iter = all.keys()
        while (iter.hasNext()) {
            val k = iter.next()
            val ts = all.optJSONObject(k)?.optLong("updatedAt", 0L) ?: 0L
            keys += k to ts
        }
        keys.sortBy { it.second }
        val toRemove = keys.size - MAX_ENTRIES
        for (i in 0 until toRemove) {
            all.remove(keys[i].first)
        }
    }

    private fun persist(all: JSONObject) {
        prefs.edit().putString(KEY_HISTORY, all.toString()).apply()
    }

    companion object {
        private const val PREFS_NAME = "playback_history"
        private const val KEY_HISTORY = "entries"
        private const val MAX_ENTRIES = 100
        private const val MIN_RESUME_MS = 5_000L
        private const val FINISH_REMAINING_MS = 15_000L
        private const val FINISH_RATIO = 0.95
    }
}
