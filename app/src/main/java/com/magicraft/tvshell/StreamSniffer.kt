package com.magicraft.tvshell

import android.net.Uri
import android.webkit.WebResourceRequest
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Thread-safe detector for playable media streams observed in WebView network requests
 * or reported from HTML5 <video> elements.
 */
class StreamSniffer {

    data class Stream(
        val url: String,
        val headers: Map<String, String>,
        val label: String,
        val isManifest: Boolean,
        val detectedAtMs: Long = System.currentTimeMillis()
    )

    private val streams = CopyOnWriteArrayList<Stream>()
    private val recentUrls = CopyOnWriteArrayList<String>()

    fun clear() {
        streams.clear()
        recentUrls.clear()
    }

    fun recentRequestUrls(): List<String> = recentUrls.toList()

    fun list(): List<Stream> = streams.toList()

    fun hasStreams(): Boolean = streams.isNotEmpty()

    /** Picks the most likely primary stream, preferring a recent master playlist over its variant tracks. */
    fun bestStream(): Stream? {
        val all = streams.toList()
        val nonAux = all.filterNot { isAuxiliaryUrl(it.url) }
        val pool = nonAux.ifEmpty { all }
        val latest = pool.lastOrNull() ?: return null
        val recentMaster = pool.lastOrNull {
            it.isManifest && looksLikeMaster(it.url) && (latest.detectedAtMs - it.detectedAtMs <= 5_000L)
        }
        return recentMaster ?: pool.lastOrNull { it.isManifest && (latest.detectedAtMs - it.detectedAtMs <= 5_000L) } ?: latest
    }

    private fun isAuxiliaryUrl(url: String): Boolean {
        val file = url.substringBefore('?').substringAfterLast('/').lowercase()
        return file.contains("audio") || file.contains("subtitle") ||
            file.startsWith("sub_") || file.startsWith("subs_") || file.contains("caption")
    }

    private fun looksLikeMaster(url: String): Boolean {
        val file = url.substringBefore('?').substringAfterLast('/').lowercase()
        if (file == "master.m3u8" || file == "index.m3u8" || file == "playlist.m3u8") return true
        return file.contains("master") || file.contains("playlist")
    }

    /** Records a stream from a WebView network request if it looks like playable media. */
    fun inspectRequest(request: WebResourceRequest, defaultUserAgent: String?): Boolean {
        val uri = request.url ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false

        val urlStr = uri.toString()
        val path = uri.path?.lowercase().orEmpty()
        if (!STATIC_ASSET_EXTENSIONS.any { path.endsWith(it) } &&
            !MANIFEST_EXTENSIONS.any { path.endsWith(it) } &&
            !path.contains("init.")) {
            recentUrls.add(urlStr)
            while (recentUrls.size > MAX_RECENT_URLS) recentUrls.removeAt(0)
        }
        if (IGNORED_EXTENSIONS.any { path.endsWith(it) }) return false

        val lowerUrl = urlStr.lowercase()
        val isManifest = MANIFEST_EXTENSIONS.any { path.endsWith(it) } ||
            lowerUrl.contains(".m3u8") ||
            lowerUrl.contains(".mpd") ||
            lowerUrl.contains("format=hls") ||
            lowerUrl.contains("type=m3u8") ||
            lowerUrl.contains("application/vnd.apple.mpegurl") ||
            lowerUrl.contains("application/x-mpegurl") ||
            lowerUrl.contains("application/dash+xml") ||
            (lowerUrl.contains("/hls/") && !path.endsWith(".js") && !path.endsWith(".css"))
        val isVideoFile = VIDEO_EXTENSIONS.any { path.endsWith(it) } ||
            lowerUrl.contains("mime=video/") ||
            lowerUrl.contains("video/mp4") ||
            lowerUrl.contains("video/webm")

        if (!isManifest && !isVideoFile) return false

        val headers = buildMap {
            request.requestHeaders?.forEach { (k, v) ->
                if (k.equals("Referer", true) || k.equals("Origin", true) || k.equals("User-Agent", true)) {
                    put(k, v)
                }
            }
            if (keys.none { it.equals("User-Agent", true) } && !defaultUserAgent.isNullOrBlank()) {
                put("User-Agent", defaultUserAgent)
            }
        }
        return addUnique(urlStr, headers, isManifest, uri)
    }

    /** Records a direct non-blob <video> src URL reported from the page DOM. */
    fun addDomSource(url: String, pageUrl: String?, userAgent: String?): Boolean {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return false
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val path = uri.path?.lowercase().orEmpty()
        val isManifest = MANIFEST_EXTENSIONS.any { path.endsWith(it) } || url.contains(".m3u8", ignoreCase = true)
        val headers = buildMap {
            if (!pageUrl.isNullOrBlank()) put("Referer", pageUrl)
            if (!userAgent.isNullOrBlank()) put("User-Agent", userAgent)
        }
        return addUnique(url, headers, isManifest, uri)
    }

    private fun addUnique(url: String, headers: Map<String, String>, isManifest: Boolean, uri: Uri): Boolean {
        val existed = streams.removeAll { it.url == url }
        val ext = when {
            url.contains(".m3u8", ignoreCase = true) -> "HLS"
            url.contains(".mpd", ignoreCase = true) -> "DASH"
            else -> uri.lastPathSegment?.substringAfterLast('.', "")?.uppercase()?.takeIf { it.length in 2..5 } ?: "VIDEO"
        }
        val name = uri.lastPathSegment?.takeIf { it.isNotBlank() }?.take(36) ?: uri.host.orEmpty()
        streams.add(Stream(url = url, headers = headers, label = "[$ext] $name", isManifest = isManifest))
        while (streams.size > MAX_STREAMS) streams.removeAt(0)
        return !existed
    }

    companion object {
        private const val MAX_STREAMS = 20
        private const val MAX_RECENT_URLS = 25
        private val MANIFEST_EXTENSIONS = listOf(".m3u8", ".mpd")
        private val VIDEO_EXTENSIONS = listOf(".mp4", ".webm", ".mkv", ".mov", ".m4v")
        private val STATIC_ASSET_EXTENSIONS = listOf(".js", ".css", ".json", ".woff", ".woff2", ".svg", ".ico")
        private val IGNORED_EXTENSIONS = listOf(
            ".ts", ".m4s", ".aac", ".vtt", ".srt", ".ass", ".key",
            ".jpg", ".jpeg", ".png", ".webp", ".gif", ".svg",
            ".js", ".css", ".json", ".woff", ".woff2"
        )
    }
}
