package com.magicraft.tvshell

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * A saved site. Starred sites appear as cards on the start screen.
 * [mode] / [desktop] are optional per-site preferences applied when the site is opened;
 * null means "keep whatever is currently active".
 */
data class Site(
    val id: String = UUID.randomUUID().toString(),
    var name: String,
    var url: String,
    var mode: String? = null,
    var desktop: Boolean? = null,
    var starred: Boolean = true,
    var allowAds: Boolean = false,
)

/** Persists the user's saved sites as a JSON array in SharedPreferences. */
class SiteStore(private val context: Context) {

    private val prefs = context.getSharedPreferences("sites", Context.MODE_PRIVATE)

    init {
        if (!prefs.getBoolean(KEY_SEEDED, false)) {
            prefs.edit().putBoolean(KEY_SEEDED, true).apply()
            if (!prefs.contains(KEY)) {
                saveAll(DEFAULT_SITES.map { it.copy() })
            }
        }
    }

    fun all(): MutableList<Site> {
        val raw = prefs.getString(KEY, null) ?: return mutableListOf()
        return runCatching {
            val arr = JSONArray(raw)
            MutableList(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                Site(
                    id = o.getString("id"),
                    name = o.getString("name"),
                    url = o.getString("url"),
                    mode = o.optString("mode").takeIf { it.isNotEmpty() },
                    desktop = if (o.has("desktop")) o.getBoolean("desktop") else null,
                    starred = o.optBoolean("starred", true),
                    allowAds = o.optBoolean("allowAds", false),
                )
            }
        }.getOrDefault(mutableListOf())
    }

    private fun saveAll(list: List<Site>) {
        val arr = JSONArray()
        list.forEach { s ->
            arr.put(JSONObject().apply {
                put("id", s.id)
                put("name", s.name)
                put("url", s.url)
                s.mode?.let { put("mode", it) }
                s.desktop?.let { put("desktop", it) }
                put("starred", s.starred)
                if (s.allowAds) put("allowAds", true)
            })
        }
        prefs.edit().putString(KEY, arr.toString()).apply()
    }

    fun get(id: String): Site? = all().firstOrNull { it.id == id }

    fun add(name: String, url: String, starred: Boolean = true): Site {
        val site = Site(name = name, url = url, starred = starred)
        saveAll(all().apply { add(site) })
        return site
    }

    fun update(site: Site) {
        saveAll(all().map { if (it.id == site.id) site else it })
    }

    fun delete(id: String) {
        saveAll(all().filterNot { it.id == id })
        iconFile(id).delete()
    }

    /** Moves a site up (delta = -1) or down (delta = +1) in the list. */
    fun move(id: String, delta: Int) {
        val list = all()
        val i = list.indexOfFirst { it.id == id }
        val j = i + delta
        if (i < 0 || j !in list.indices) return
        list.add(j, list.removeAt(i))
        saveAll(list)
    }

    fun findByUrl(url: String?): Site? {
        if (url == null) return null
        val key = normalize(url)
        return all().firstOrNull { normalize(it.url) == key }
    }

    /** Saved site whose host matches [url]'s host (ignoring a leading "www."). */
    fun findByHost(url: String?): Site? {
        val h = hostKey(url) ?: return null
        return all().firstOrNull { hostKey(it.url) == h }
    }

    // ------------------------------------------------------------ site icons (cached favicons)

    private fun iconFile(id: String) = File(File(context.filesDir, "icons").apply { mkdirs() }, "$id.png")

    fun icon(id: String): Bitmap? = iconFile(id).takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path) }

    /** Saves [bmp] as the site's icon unless a larger one is already stored. */
    fun saveIcon(id: String, bmp: Bitmap) {
        val f = iconFile(id)
        if (f.exists()) {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(f.path, o)
            if (o.outWidth >= bmp.width) return
        }
        runCatching { f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) } }
    }

    companion object {
        private const val KEY = "sites"
        private const val KEY_SEEDED = "seeded"
        private val DEFAULT_SITES = listOf(
            Site(name = "7Movies", url = "https://7movies.mn", starred = true)
        )
        fun hostKey(url: String?) =
            url?.let { runCatching { Uri.parse(it).host }.getOrNull() }?.lowercase()?.removePrefix("www.")
        fun normalize(url: String) = url.trim().trimEnd('/').lowercase()
    }
}
