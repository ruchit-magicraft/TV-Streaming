package com.magicraft.tvshell

import android.content.Context
import android.net.Uri
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Domain- and rule-based ad blocker with user-facing levels (Lite, Standard, Strict, Off)
 * and granular controls (pop-ups, cosmetic hiding, per-host allowlist).
 *
 * [isBlocked] and [isUrlBlocked] are called from WebView's network thread, so state is volatile/concurrent.
 */
class AdBlocker(context: Context) {

    enum class Level(val label: String, val summary: String) {
        OFF("Off", "No ad blocking"),
        LITE("Lite", "Block ad domains only"),
        STANDARD("Standard", "Block ads, pop-ups & hide blank boxes"),
        STRICT("Strict", "Also block all pop-ups & ad URL patterns")
    }

    private val prefs = context.getSharedPreferences("adblock", Context.MODE_PRIVATE)
    private val cacheFile = File(context.filesDir, "adblock-domains.txt")

    @Volatile var level: Level = run {
        val saved = prefs.getString(KEY_LEVEL, null)
        if (saved != null) runCatching { Level.valueOf(saved) }.getOrNull() ?: Level.STANDARD
        else if (prefs.getBoolean(KEY_ENABLED, true)) Level.STANDARD else Level.OFF
    }
        set(value) {
            field = value
            prefs.edit().putString(KEY_LEVEL, value.name).putBoolean(KEY_ENABLED, value != Level.OFF).apply()
            when (value) {
                Level.LITE -> { blockPopups = false; hideAdBoxes = false }
                Level.STANDARD, Level.STRICT -> { blockPopups = true; hideAdBoxes = true }
                Level.OFF -> {}
            }
        }

    var enabled: Boolean
        get() = level != Level.OFF
        set(value) { level = if (value) Level.STANDARD else Level.OFF }

    @Volatile var blockPopups: Boolean = prefs.getBoolean(KEY_BLOCK_POPUPS, true)
        set(value) { field = value; prefs.edit().putBoolean(KEY_BLOCK_POPUPS, value).apply() }

    @Volatile var hideAdBoxes: Boolean = prefs.getBoolean(KEY_HIDE_AD_BOXES, true)
        set(value) { field = value; prefs.edit().putBoolean(KEY_HIDE_AD_BOXES, value).apply() }

    @Volatile private var domains: Set<String> = BUILTIN
    @Volatile private var allowedHosts: Set<String> = prefs.getStringSet(KEY_ALLOWED_HOSTS, emptySet())?.toSet() ?: emptySet()
    @Volatile private var customBlockedHosts: Set<String> = prefs.getStringSet(KEY_BLOCKED_HOSTS, emptySet())?.toSet() ?: emptySet()

    /** Requests blocked since the current page started loading. */
    val blockedOnPage = AtomicInteger(0)
    private val blockedHostsSet = ConcurrentHashMap.newKeySet<String>()
    private val seenThirdPartyHosts = ConcurrentHashMap.newKeySet<String>()

    val domainCount get() = domains.size + customBlockedHosts.size
    val lastUpdated get() = prefs.getLong(KEY_UPDATED, 0L)

    fun resetPageStats() {
        blockedOnPage.set(0)
        blockedHostsSet.clear()
        seenThirdPartyHosts.clear()
    }

    fun recordBlocked(host: String?) {
        blockedOnPage.incrementAndGet()
        host?.lowercase()?.trimEnd('.')?.takeIf { it.isNotBlank() }?.let { blockedHostsSet.add(it) }
    }

    fun recordSeenHost(host: String?, pageHost: String?) {
        val h = host?.lowercase()?.trimEnd('.')?.takeIf { it.isNotBlank() } ?: return
        val p = pageHost?.lowercase()?.trimEnd('.')
        if (p != null && (h == p || h.endsWith(".$p") || p.endsWith(".$h"))) return
        seenThirdPartyHosts.add(h)
    }

    fun blockedHostsOnPage(): List<String> = blockedHostsSet.toList().sorted()

    fun thirdPartyHostsOnPage(): List<String> =
        seenThirdPartyHosts.filterNot { it in blockedHostsSet || isBlocked(it) }.sorted()

    fun blockHost(host: String) {
        val clean = host.lowercase().trimEnd('.')
        val next = customBlockedHosts + clean
        customBlockedHosts = next
        prefs.edit().putStringSet(KEY_BLOCKED_HOSTS, next).apply()
    }

    fun removeBlockedHost(host: String) {
        val clean = host.lowercase().trimEnd('.')
        val next = customBlockedHosts - clean
        customBlockedHosts = next
        prefs.edit().putStringSet(KEY_BLOCKED_HOSTS, next).apply()
    }

    fun customBlockedHosts(): List<String> = customBlockedHosts.toList().sorted()

    fun allowHost(host: String) {
        val clean = host.lowercase().trimEnd('.')
        val next = allowedHosts + clean
        allowedHosts = next
        prefs.edit().putStringSet(KEY_ALLOWED_HOSTS, next).apply()
    }

    fun removeAllowedHost(host: String) {
        val clean = host.lowercase().trimEnd('.')
        val next = allowedHosts - clean
        allowedHosts = next
        prefs.edit().putStringSet(KEY_ALLOWED_HOSTS, next).apply()
    }

    fun customAllowedHosts(): List<String> = allowedHosts.toList().sorted()

    /** Loads the cached list (off the main thread) and refreshes it if it is over a week old. */
    fun init() {
        Thread {
            if (cacheFile.exists()) {
                runCatching { domains = BUILTIN + parse(cacheFile.readText()) }
            }
            if (System.currentTimeMillis() - lastUpdated > WEEK_MS) update(null)
        }.start()
    }

    /** Downloads the filter lists (Peter Lowe + HaGeZi Light). [onDone] gets the new domain count, or null on failure. */
    fun update(onDone: ((Int?) -> Unit)?) {
        Thread {
            val result = runCatching {
                val combined = HashSet<String>()
                for (url in LIST_URLS) {
                    runCatching {
                        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                            connectTimeout = 10_000; readTimeout = 25_000
                        }
                        try {
                            if (conn.responseCode in 200..299) {
                                combined += parse(conn.inputStream.bufferedReader().use { it.readText() })
                            }
                        } finally {
                            conn.disconnect()
                        }
                    }
                }
                require(combined.size > 100) { "list looks empty" }
                cacheFile.writeText(combined.joinToString("\n"))
                domains = BUILTIN + combined
                prefs.edit().putLong(KEY_UPDATED, System.currentTimeMillis()).apply()
                domains.size
            }.getOrNull()
            onDone?.invoke(result)
        }.start()
    }

    private fun isAllowed(host: String?): Boolean {
        var h = host?.lowercase()?.trimEnd('.') ?: return false
        val allowed = allowedHosts
        if (allowed.isEmpty()) return false
        while (true) {
            if (h in allowed) return true
            val dot = h.indexOf('.')
            if (dot < 0 || dot == h.length - 1) return false
            h = h.substring(dot + 1)
        }
    }

    fun isBlocked(host: String?): Boolean {
        if (isAllowed(host)) return false
        var h = host?.lowercase()?.trimEnd('.') ?: return false
        val set = domains
        val custom = customBlockedHosts
        while (true) {
            if (h in custom || h in set) return true
            val dot = h.indexOf('.')
            if (dot < 0 || dot == h.length - 1) return false
            h = h.substring(dot + 1)
        }
    }

    fun isUrlBlocked(uri: Uri?): Boolean {
        if (uri == null || level == Level.OFF) return false
        val host = uri.host
        if (isAllowed(host)) return false
        if (isBlocked(host)) return true
        if (level != Level.STRICT) return false

        val path = uri.path?.lowercase().orEmpty()
        if (MEDIA_SAFE_EXT.any { path.endsWith(it) }) return false
        val full = uri.toString().lowercase()
        return STRICT_URL_TOKENS.any { full.contains(it) }
    }

    /** Empty response returned in place of a blocked request. */
    fun emptyResponse() = WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))

    companion object {
        private const val KEY_ENABLED = "enabled"
        private const val KEY_LEVEL = "level"
        private const val KEY_BLOCK_POPUPS = "block_popups"
        private const val KEY_HIDE_AD_BOXES = "hide_ad_boxes"
        private const val KEY_ALLOWED_HOSTS = "allowed_hosts"
        private const val KEY_BLOCKED_HOSTS = "blocked_hosts"
        private const val KEY_UPDATED = "updated"
        private const val WEEK_MS = 7L * 24 * 60 * 60 * 1000

        /** Peter Lowe's list + HaGeZi Light (~50k+ ad/tracker/pop-up domains). */
        private val LIST_URLS = listOf(
            "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=nohtml&showintro=0&mimetype=plaintext",
            "https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@latest/domains/light.txt"
        )

        private val MEDIA_SAFE_EXT = listOf(".m3u8", ".mpd", ".mp4", ".webm", ".mkv", ".ts", ".m4s", ".vtt", ".srt")
        private val STRICT_URL_TOKENS = listOf(
            "/ads/", "/adserver", "/pagead/", "/popunder", "/pop-under",
            "/vast?", "/vast.xml", "/vmap", "prebid", "googlesyndication"
        )

        /** Generic cosmetic CSS to collapse empty ad containers after network blocking. */
        const val COSMETIC_CSS =
            "ins.adsbygoogle,[id^='div-gpt-ad'],[id^='google_ads_iframe']," +
            ".adsbygoogle,.ad-banner,.ad-slot,.ad-container,.ad-wrapper," +
            "iframe[src*='doubleclick.net'],iframe[src*='googlesyndication.com']" +
            "{display:none!important;height:0!important;min-height:0!important;}"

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
