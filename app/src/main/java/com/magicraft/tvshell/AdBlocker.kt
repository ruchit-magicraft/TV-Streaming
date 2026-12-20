package com.magicraft.tvshell

import android.content.Context
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

/**
 * Domain-based ad blocker.
 *
 * - A small built-in list works offline from the first launch.
 * - A public ad-server list is downloaded and cached, then refreshed weekly.
 * - A host is blocked if it or any parent domain is on the list.
 *
 * [isBlocked] is called from WebView's network thread, so state is kept in volatile fields.
 */
class AdBlocker(context: Context) {

    private val prefs = context.getSharedPreferences("adblock", Context.MODE_PRIVATE)
    private val cacheFile = File(context.filesDir, "adblock-domains.txt")

    @Volatile var enabled: Boolean = prefs.getBoolean(KEY_ENABLED, true)
        set(value) { field = value; prefs.edit().putBoolean(KEY_ENABLED, value).apply() }

    @Volatile private var domains: Set<String> = BUILTIN

    /** Requests blocked since the current page started loading. */
    val blockedOnPage = AtomicInteger(0)

    val domainCount get() = domains.size
    val lastUpdated get() = prefs.getLong(KEY_UPDATED, 0L)

    /** Loads the cached list (off the main thread) and refreshes it if it is over a week old. */
    fun init() {
        Thread {
            if (cacheFile.exists()) {
                runCatching { domains = BUILTIN + parse(cacheFile.readText()) }
            }
            if (System.currentTimeMillis() - lastUpdated > WEEK_MS) update(null)
        }.start()
    }

    /** Downloads the list. [onDone] gets the new domain count, or null on failure (called off the main thread). */
    fun update(onDone: ((Int?) -> Unit)?) {
        Thread {
            val result = runCatching {
                val conn = (URL(LIST_URL).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10_000; readTimeout = 20_000
                }
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                val parsed = parse(text)
                require(parsed.size > 100) { "list looks empty" }
                cacheFile.writeText(text)
                domains = BUILTIN + parsed
                prefs.edit().putLong(KEY_UPDATED, System.currentTimeMillis()).apply()
                domains.size
            }.getOrNull()
            onDone?.invoke(result)
        }.start()
    }

    fun isBlocked(host: String?): Boolean {
        var h = host?.lowercase()?.trimEnd('.') ?: return false
        val set = domains
        while (true) {
            if (h in set) return true
            val dot = h.indexOf('.')
            if (dot < 0 || dot == h.length - 1) return false
            h = h.substring(dot + 1)
        }
    }

    /** Empty response returned in place of a blocked request. */
    fun emptyResponse() = WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))

    companion object {
        private const val KEY_ENABLED = "enabled"
        private const val KEY_UPDATED = "updated"
        private const val WEEK_MS = 7L * 24 * 60 * 60 * 1000

        /** Peter Lowe's ad-server list (hosts-file style, plain domains). */
        private const val LIST_URL =
            "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=nohtml&showintro=0&mimetype=plaintext"

        /** Accepts plain-domain lists and hosts files ("0.0.0.0 domain"). */
        fun parse(text: String): Set<String> {
            val out = HashSet<String>()
            text.lineSequence().forEach { raw ->
                val line = raw.substringBefore('#').trim()
                if (line.isEmpty()) return@forEach
                val parts = line.split(Regex("\\s+"))
                val d = (if (parts.size >= 2) parts[1] else parts[0]).lowercase().trimEnd('.')
                if ('.' in d && d != "localhost" && !d.startsWith("0.0.0.0")) out += d
            }
            return out
        }

        /** Common ad / pop-up networks, used before the full list has been downloaded. */
        val BUILTIN: Set<String> = setOf(
            "doubleclick.net", "googlesyndication.com", "googleadservices.com", "adservice.google.com",
            "pagead2.googlesyndication.com", "imasdk.googleapis.com", "amazon-adsystem.com",
            "adnxs.com", "criteo.com", "criteo.net", "rubiconproject.com", "pubmatic.com", "openx.net",
            "casalemedia.com", "taboola.com", "outbrain.com", "revcontent.com", "mgid.com", "zedo.com",
            "moatads.com", "adsrvr.org", "advertising.com", "smartadserver.com", "yieldmo.com",
            "popads.net", "popcash.net", "propellerads.com", "propellerclick.com", "onclickads.net",
            "exoclick.com", "exosrv.com", "juicyads.com", "trafficjunky.net", "trafficstars.com",
            "adsterra.com", "adcash.com", "a-ads.com", "hilltopads.net", "clickadu.com", "admaven.com",
            "yllix.com", "adskeeper.com", "adspyglass.com", "bidvertiser.com", "richpush.co",
            "pushame.com", "onclkds.com", "ad-maven.com", "galaksion.com", "popmyads.com",
        )
    }
}
