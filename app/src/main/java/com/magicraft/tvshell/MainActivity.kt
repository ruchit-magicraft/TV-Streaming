package com.magicraft.tvshell

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import org.json.JSONObject
import org.json.JSONTokener
import kotlin.math.min

class MainActivity : Activity() {

    enum class Mode(val label: String) { CURSOR("Cursor"), FOCUS("Selection"), PASSTHROUGH("Pass-through") }

    private lateinit var root: FrameLayout
    private lateinit var webView: WebView
    private lateinit var cursor: CursorView
    private lateinit var hud: TextView
    private lateinit var progress: ProgressBar
    private lateinit var launcher: LauncherView
    private lateinit var playerPill: TextView
    private lateinit var voicePill: TextView
    private lateinit var playerControls: PlayerControlsView
    private lateinit var nativePlayer: NativePlayerView
    private var launcherVisible = false
    private var playerControlsVisible = false
    private var nativePlayerVisible = false
    private var awaitingNewStreamSwitch = false
    private var streamUrlsBeforeSwitch: Set<String> = emptySet()
    private var streamRetryCount = 0
    private val streamRetryRunnable = object : Runnable {
        override fun run() {
            if (launcherVisible || nativePlayerVisible || streamSniffer.hasStreams()) {
                streamRetryCount = 0
                return
            }
            if (streamRetryCount < MAX_STREAM_RETRIES) {
                streamRetryCount++
                pollVideoState()
                if (!streamSniffer.hasStreams() && streamRetryCount < MAX_STREAM_RETRIES) {
                    handler.postDelayed(this, STREAM_RETRY_DELAY_MS)
                }
            }
        }
    }
    private var hasVideoOnPage = false
    private var lastVideoPositionSec = 0.0
    private var lastPageBaseUrl: String? = null
    private var clearHistoryOnLoad = false

    private val prefs by lazy { getSharedPreferences("shell", Context.MODE_PRIVATE) }
    private val handler = Handler(Looper.getMainLooper())
    private val navJs by lazy { assets.open("tvnav.js").bufferedReader().use { it.readText() } }
    private val density by lazy { resources.displayMetrics.density }

    private var mode = Mode.FOCUS

    /** Cursor mode switched on automatically for a video player; undone when leaving fullscreen or the page. */
    private var tempCursor = false

    private val siteStore by lazy { SiteStore(this) }
    private val adBlocker by lazy { AdBlocker(this) }
    private val streamSniffer = StreamSniffer()
    @Volatile private var currentUserAgent: String? = null

    /** True while the current page belongs to a saved site that allows ads (read on WebView's network thread). */
    @Volatile private var adsAllowedOnPage = false
    @Volatile private var currentPageHost: String? = null
    private var pendingVoiceCallback: ((String) -> Unit)? = null

    private val sitesUi by lazy {
        SitesUi(this, siteStore, object : SitesUi.Host {
            override fun currentUrl() = currentPageUrl()
            override fun currentTitle() = webView.title?.takeIf { it.isNotBlank() && currentPageUrl() != null }
            override fun openSite(site: Site) = this@MainActivity.openSite(site)
            override fun normalizeUrl(input: String) = this@MainActivity.normalizeUrl(input)
            override fun toast(text: String) = showHud(text)
            override fun speakInto(field: EditText, prompt: String) {
                startVoiceInput(prompt) { spoken ->
                    field.setText(spoken)
                    field.setSelection(spoken.length)
                }
            }
            override fun onSitesChanged() { if (launcherVisible) { renderLauncher(); launcher.focusFirst() } }
        })
    }

    // Fullscreen (HTML5 video) state
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    // Cursor movement state
    private val heldDirs = LinkedHashSet<Int>()
    private var moveStartedAt = 0L
    private var lastFocusMoveAt = 0L
    private var cursorDragging = false
    private var dragDownTime = 0L
    private var pendingCursorClick = false
    private val cursorClickRunnable = Runnable { pendingCursorClick = false; cursorClick() }

    // BACK key: short press = back, long press = menu
    private var backDownAt = 0L
    private var backLongHandled = false

    // OK key: short press = click/activate, long press = switch Cursor <-> Selection
    private var okDownAt = 0L
    private var okLongHandled = false
    private var lastBackExitPrompt = 0L

    // ---------------------------------------------------------------- lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        mode = runCatching { Mode.valueOf(prefs.getString(KEY_MODE, Mode.FOCUS.name)!!) }.getOrDefault(Mode.FOCUS)

        adBlocker.init()
        buildLayout()
        configureWebView()
        handler.postDelayed({ AppUpdater.check(this, manual = false) { showHud(it) } }, 2000L)

        if (android.os.Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT
            ) { handleBack() }
        }

        migrateOldHome()
        applyMode(announce = false)
        val launchUrl = intent?.dataString
        if (launchUrl != null) openUrl(launchUrl) else showLauncher()
    }

    /** Earlier versions had a single "Home" URL; turn it into a starred site. */
    private fun migrateOldHome() {
        val old = prefs.getString("home_url", null) ?: return
        val site = siteStore.findByUrl(old)
        if (site != null) { site.starred = true; siteStore.update(site) }
        else if (!old.startsWith(ASSET_PREFIX)) siteStore.add(SiteStore.hostKey(old) ?: old, old, starred = true)
        prefs.edit().remove("home_url").apply()
    }

    /** Opens a saved site, applying its own mode / desktop preferences first. */
    private fun openSite(site: Site) {
        site.mode?.let { m -> runCatching { Mode.valueOf(m) }.getOrNull()?.let { if (it != mode) setMode(it) } }
        site.desktop?.let { d ->
            if (d != isDesktop()) { prefs.edit().putBoolean(KEY_DESKTOP, d).apply(); applyUserAgent() }
        }
        openUrl(site.url)
    }

    // ---------------------------------------------------------------- start screen

    private fun renderLauncher() {
        val all = siteStore.all()
        launcher.render(all.filter { it.starred }, all.size) { siteStore.icon(it.id) }
    }

    /** Shows the start screen and stops the current page (and any audio/video). */
    private fun showLauncher() {
        cancelCursorDrag()
        hidePlayerControls()
        stopVideoPoll()
        hasVideoOnPage = false
        awaitingNewStreamSwitch = false
        streamUrlsBeforeSwitch = emptySet()
        cancelStreamRetries()
        playerPill.visibility = View.GONE
        if (customView != null) exitFullscreen()
        stopCursorMotion()
        cursor.visibility = View.INVISIBLE
        webView.loadUrl("about:blank")
        renderLauncher()
        launcher.visibility = View.VISIBLE
        launcherVisible = true
        launcher.bringToFront(); progress.bringToFront(); hud.bringToFront()
        launcher.focusFirst()
    }

    private fun hideLauncher() {
        if (!launcherVisible) return
        launcherVisible = false
        launcher.visibility = View.GONE
        webView.requestFocus()
        if (mode == Mode.CURSOR) showCursor()
        startVideoPoll()
    }

    override fun onNewIntent(intent: Intent) {
        if (launcherVisible) {
            voicePill.visibility = View.GONE
        }
        super.onNewIntent(intent)
        intent.dataString?.let { openUrl(it) }
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
        webView.resumeTimers()
        if (!launcherVisible) startVideoPoll()
    }

    override fun onPause() {
        cancelCursorDrag()
        stopVideoPoll()
        webView.onPause()
        webView.pauseTimers()
        stopCursorMotion()
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        nativePlayer.release()
        webView.destroy()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterImmersive()
        else stopCursorMotion()
    }

    @Suppress("DEPRECATION")
    private fun enterImmersive() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            or View.SYSTEM_UI_FLAG_FULLSCREEN
            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
    }

    // ---------------------------------------------------------------- layout

    private fun buildLayout() {
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val match = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

        webView = WebView(this)
        root.addView(webView, match)

        cursor = CursorView(this)
        root.addView(cursor, FrameLayout.LayoutParams(match))

        launcher = LauncherView(this, object : LauncherView.Listener {
            override fun onOpen(site: Site) = openSite(site)
            override fun onSiteOptions(site: Site) = sitesUi.showSiteActions(site.id, returnToList = false)
            override fun onAddSite() = sitesUi.showAdd()
            override fun onAllSites() = sitesUi.showList()
            override fun onSettings() = showAppSettings()
            override fun onDebugTest() {
                if (BuildConfig.DEBUG) openUrl("https://vidrift.net/")
            }
        }).apply { visibility = View.GONE }
        root.addView(launcher, FrameLayout.LayoutParams(match))

        playerPill = TextView(this).apply {
            text = "▶  Player controls"
            setTextColor(Color.WHITE)
            textSize = 14f
            val hPad = (16 * density).toInt()
            val vPad = (9 * density).toInt()
            setPadding(hPad, vPad, hPad, vPad)
            background = GradientDrawable().apply {
                setColor(0xDD181818.toInt())
                cornerRadius = 20 * density
                setStroke((1.5f * density).toInt(), ACCENT)
            }
            visibility = View.GONE
            isClickable = true
            isFocusable = false
            setOnClickListener {
                if (!hasVideoOnPage && customView == null && streamSniffer.hasStreams()) openNativePlayer()
                else showPlayerControls()
            }
        }
        root.addView(playerPill, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END
        ).apply { rightMargin = (24 * density).toInt(); topMargin = (20 * density).toInt() })

        voicePill = TextView(this).apply {
            text = "🎤  Speak"
            setTextColor(Color.WHITE)
            textSize = 14f
            val hPad = (16 * density).toInt()
            val vPad = (9 * density).toInt()
            setPadding(hPad, vPad, hPad, vPad)
            background = GradientDrawable().apply {
                setColor(0xDD181818.toInt())
                cornerRadius = 20 * density
                setStroke((1.5f * density).toInt(), ACCENT)
            }
            visibility = View.GONE
            isClickable = true
            isFocusable = false
            setOnClickListener { speakIntoPage() }
        }
        root.addView(voicePill, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.START
        ).apply { leftMargin = (24 * density).toInt(); bottomMargin = (20 * density).toInt() })

        playerControls = PlayerControlsView(this, object : PlayerControlsView.Listener {
            override fun onPlayPause() { media("toggle", KeyEvent.KEYCODE_SPACE); pollVideoState() }
            override fun onRewind() { media("rw", KeyEvent.KEYCODE_DPAD_LEFT); pollVideoState() }
            override fun onForward() { media("ff", KeyEvent.KEYCODE_DPAD_RIGHT); pollVideoState() }
            override fun onSeekTo(seconds: Double) {
                runNav("__tvnav.seekTo($seconds)") { pollVideoState() }
            }
            override fun onToggleFullscreen() {
                if (customView != null) exitFullscreen() else runNav("__tvnav.toggleFullscreen()", null)
                handler.postDelayed({ pollVideoState() }, 250)
            }
            override fun onPointer() {
                hidePlayerControls()
                enterTempCursor(null, null)
            }
            override fun onOpenNativePlayer() = openNativePlayer()
            override fun onClose() = hidePlayerControls()
        }).apply { visibility = View.GONE }
        root.addView(playerControls, FrameLayout.LayoutParams(match))

        nativePlayer = NativePlayerView(
            this,
            onCloseRequested = { closeNativePlayer() },
            onToast = { msg -> showHud(msg) },
            onSwitchServerOnPage = { switchServerOnPage() }
        ).apply { visibility = View.GONE }
        root.addView(nativePlayer, FrameLayout.LayoutParams(match))

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = android.content.res.ColorStateList.valueOf(ACCENT)
            visibility = View.GONE
        }
        root.addView(progress, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (4 * density).toInt(), Gravity.TOP))

        hud = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 18f
            val pad = (14 * density).toInt()
            setPadding(pad * 2, pad, pad * 2, pad)
            background = GradientDrawable().apply { setColor(0xE0202020.toInt()); cornerRadius = 12 * density }
            visibility = View.GONE
        }
        root.addView(hud, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ).apply { topMargin = (24 * density).toInt() })

        setContentView(root)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG) // chrome://inspect while developing

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            loadWithOverviewMode = true
            useWideViewPort = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            allowFileAccess = false
            allowContentAccess = false
            // Pop-ups: scripts may not open windows by themselves; user-initiated ones are
            // handled in onCreateWindow (opened in this view, or blocked if they go to an ad server).
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = false
        }
        applyUserAgent()
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        webView.isFocusable = true
        webView.isFocusableInTouchMode = true
        webView.requestFocus()

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                // Ad redirects that try to take over the page.
                if (request.isForMainFrame && blockingAds() && adBlocker.isBlocked(request.url.host)) {
                    adBlocker.blockedOnPage.incrementAndGet()
                    showHud("Blocked ad redirect")
                    return true
                }
                val scheme = request.url.scheme?.lowercase() ?: return false
                if (scheme in setOf("http", "https", "about", "data", "javascript", "blob")) return false
                if (request.url.toString().startsWith(ASSET_PREFIX)) return false
                showHud("Blocked link: $scheme://")
                return true
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                progress.visibility = View.VISIBLE
                adBlocker.resetPageStats()
                cancelCursorDrag()
                hidePlayerControls()
                hasVideoOnPage = false
                lastVideoPositionSec = 0.0
                lastPageBaseUrl = url?.substringBefore('#')
                currentPageHost = url?.let { runCatching { android.net.Uri.parse(it).host }.getOrNull() }
                streamSniffer.clear()
                cancelStreamRetries()
                playerPill.visibility = View.GONE
                leaveTempCursor()
                adsAllowedOnPage = siteStore.findByHost(url)?.allowAds == true
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                val base = url?.substringBefore('#') ?: return
                if (!isReload && base != lastPageBaseUrl) {
                    val prevUri = lastPageBaseUrl?.let { runCatching { android.net.Uri.parse(it) }.getOrNull() }
                    val nextUri = runCatching { android.net.Uri.parse(base) }.getOrNull()
                    val samePagePath = prevUri != null && nextUri != null &&
                        prevUri.host == nextUri.host && prevUri.path == nextUri.path
                    lastPageBaseUrl = base
                    currentPageHost = nextUri?.host
                    if (!samePagePath) {
                        hasVideoOnPage = false
                        lastVideoPositionSec = 0.0
                        streamSniffer.clear()
                    }
                    pollVideoState()
                }
            }

            // Runs on WebView's network thread: cancel requests to ad servers and detect playable media streams.
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): android.webkit.WebResourceResponse? {
                if (!request.isForMainFrame && blockingAds() && adBlocker.isUrlBlocked(request.url)) {
                    adBlocker.recordBlocked(request.url.host)
                    return adBlocker.emptyResponse()
                }
                if (!request.isForMainFrame) {
                    adBlocker.recordSeenHost(request.url.host, currentPageHost)
                }
                if (streamSniffer.inspectRequest(request, currentUserAgent)) {
                    val detectedUrl = request.url.toString()
                    handler.post {
                        cancelStreamRetries()
                        if (awaitingNewStreamSwitch && detectedUrl !in streamUrlsBeforeSwitch) {
                            awaitingNewStreamSwitch = false
                            showHud("New source ready — tap Video Player")
                        }
                        pollVideoState()
                    }
                }
                return null
            }

            override fun onPageFinished(view: WebView, url: String?) {
                progress.visibility = View.GONE
                // Opened from the start screen: BACK on this first page returns to the start screen.
                if (clearHistoryOnLoad && url != null && url != "about:blank") {
                    clearHistoryOnLoad = false
                    view.clearHistory()
                }
                if (launcherVisible) return
                if (blockingAds() && adBlocker.hideAdBoxes) {
                    val css = JSONObject.quote(AdBlocker.COSMETIC_CSS)
                    view.evaluateJavascript(
                        "(function(){if(document.getElementById('__tvshell-cosmetic'))return;" +
                        "var s=document.createElement('style');s.id='__tvshell-cosmetic';" +
                        "s.textContent=$css;(document.head||document.documentElement).appendChild(s);})();",
                        null
                    )
                }
                startVideoPoll()
                scheduleStreamRetries()
                // Highlight the first item so the user immediately sees where they are.
                if (mode == Mode.FOCUS) {
                    handler.postDelayed({ if (mode == Mode.FOCUS) runNav("__tvnav.init()", null) }, 400)
                }
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) showHud("Couldn't load page: ${error.description}")
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                progress.progress = newProgress
                progress.visibility = if (newProgress < 100) View.VISIBLE else View.GONE
            }

            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                if (customView != null) { callback.onCustomViewHidden(); return }
                customView = view
                customViewCallback = callback
                root.addView(view, 1, FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                ))
                webView.visibility = View.INVISIBLE
                enterImmersive()
                pollVideoState()
            }

            override fun onHideCustomView() {
                val v = customView ?: return
                root.removeView(v)
                customView = null
                customViewCallback = null
                webView.visibility = View.VISIBLE
                webView.requestFocus()
                leaveTempCursor()
            }

            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message): Boolean {
                val filterPopups = blockingAds() && adBlocker.blockPopups
                if (filterPopups && !isUserGesture) { showHud("Blocked pop-up"); return false }
                if (filterPopups && adBlocker.level == AdBlocker.Level.STRICT) {
                    adBlocker.blockedOnPage.incrementAndGet()
                    showHud("Blocked pop-up (Strict)")
                    return false
                }
                // Catch the pop-up's URL with a throwaway WebView, then open it here (one window on TV).
                val temp = WebView(this@MainActivity)
                var handled = false
                fun take(url: String?) {
                    if (handled || url.isNullOrEmpty() || url == "about:blank") return
                    handled = true
                    val uri = android.net.Uri.parse(url)
                    if (filterPopups && adBlocker.isUrlBlocked(uri)) {
                        adBlocker.recordBlocked(uri.host); showHud("Blocked pop-up ad")
                    } else {
                        webView.loadUrl(url)
                    }
                    handler.post { temp.destroy() }
                }
                temp.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean { take(r.url.toString()); return true }
                    override fun onPageStarted(v: WebView, url: String?, favicon: Bitmap?) { take(url); v.stopLoading() }
                }
                (resultMsg.obj as WebView.WebViewTransport).webView = temp
                resultMsg.sendToTarget()
                return true
            }

            // Remember site icons for the start-screen cards.
            override fun onReceivedIcon(view: WebView, icon: Bitmap) {
                siteStore.findByHost(view.url)?.let { siteStore.saveIcon(it.id, icon) }
            }

            override fun onReceivedTouchIconUrl(view: WebView, url: String, precomposed: Boolean) {
                val site = siteStore.findByHost(view.url) ?: return
                Thread {
                    runCatching {
                        val conn = java.net.URL(url).openConnection().apply { connectTimeout = 5000; readTimeout = 5000 }
                        conn.getInputStream().use { android.graphics.BitmapFactory.decodeStream(it) }
                    }.getOrNull()?.let { siteStore.saveIcon(site.id, it) }
                }.start()
            }

            // Removes the grey "play" placeholder WebView shows before a video starts.
            override fun getDefaultVideoPoster(): Bitmap =
                Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        }
    }

    // ---------------------------------------------------------------- navigation helpers

    /** Opens a URL in the page view, leaving the start screen if it is showing. */
    private fun openUrl(raw: String) {
        if (launcherVisible) { clearHistoryOnLoad = true; hideLauncher() }
        webView.loadUrl(normalizeUrl(raw))
    }

    private fun normalizeUrl(input: String): String {
        val s = input.trim()
        return when {
            s.contains("://") || s.startsWith("about:") -> s
            s.startsWith("localhost") || Regex("^\\d{1,3}(\\.\\d{1,3}){3}(:\\d+)?(/.*)?$").matches(s) -> "http://$s"
            s.contains('.') && !s.contains(' ') -> "https://$s"
            else -> "https://duckduckgo.com/?q=" + Uri.encode(s)
        }
    }

    private fun currentPageUrl(): String? =
        webView.url?.takeUnless { launcherVisible || it.startsWith(ASSET_PREFIX) || it == "about:blank" }

    // ---------------------------------------------------------------- key handling

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        val down = event.action == KeyEvent.ACTION_DOWN
        val up = event.action == KeyEvent.ACTION_UP

        // Shell-wide keys (all modes)
        when (code) {
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                if (down) {
                    if (event.repeatCount == 0) { backDownAt = event.eventTime; backLongHandled = false }
                    else if (!backLongHandled && (event.isLongPress || event.eventTime - backDownAt >= LONG_PRESS_MS)) {
                        backLongHandled = true
                        showMenu()
                    }
                } else if (up && !backLongHandled) {
                    handleBack()
                }
                return true
            }
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS, KeyEvent.KEYCODE_GUIDE, KeyEvent.KEYCODE_INFO -> {
                if (down && event.repeatCount == 0) showMenu()
                return true
            }
            KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.KEYCODE_SEARCH, KeyEvent.KEYCODE_ASSIST -> {
                if (down && event.repeatCount == 0 && !launcherVisible && !nativePlayerVisible) {
                    speakIntoPage()
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> {
                if (down && event.repeatCount == 0) media("toggle", KeyEvent.KEYCODE_SPACE)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { if (down && event.repeatCount == 0) media("play", KeyEvent.KEYCODE_SPACE); return true }
            KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP -> { if (down && event.repeatCount == 0) media("pause", KeyEvent.KEYCODE_SPACE); return true }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_NEXT -> { if (down) media("ff", KeyEvent.KEYCODE_DPAD_RIGHT); return true }
            KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { if (down) media("rw", KeyEvent.KEYCODE_DPAD_LEFT); return true }
        }

        // Start screen: normal Android focus navigation between cards (hold OK = card options).
        if (launcherVisible) return super.dispatchKeyEvent(event)

        // Built-in native video player: route media/D-pad keys to player and controls.
        if (nativePlayerVisible) return nativePlayer.handleKeyEvent(event) || super.dispatchKeyEvent(event)

        // Player controls overlay: normal Android focus navigation between control buttons.
        if (playerControlsVisible) return super.dispatchKeyEvent(event)

        // OK: act on release so a long press can switch modes instead.
        if (isSelect(code) && mode != Mode.PASSTHROUGH) {
            if (down) {
                if (event.repeatCount == 0) { okDownAt = event.eventTime; okLongHandled = false }
                else if (!okLongHandled && (event.isLongPress || event.eventTime - okDownAt >= LONG_PRESS_MS)) {
                    okLongHandled = true
                    cancelPendingCursorClick()
                    toggleCursorSelection()
                }
            } else if (up && !okLongHandled) {
                if (mode == Mode.CURSOR) handleCursorOk() else selectionActivate()
            }
            return true
        }

        return when (mode) {
            Mode.CURSOR -> handleCursorKey(event) || super.dispatchKeyEvent(event)
            Mode.FOCUS -> handleFocusKey(event) || super.dispatchKeyEvent(event)
            Mode.PASSTHROUGH -> super.dispatchKeyEvent(event)
        }
    }

    @Suppress("DEPRECATION")
    @Deprecated("Handled via dispatchKeyEvent and OnBackInvokedDispatcher")
    override fun onBackPressed() {
        handleBack()
    }

    private fun handleBack() {
        when {
            launcherVisible -> {
                if (SystemClock.uptimeMillis() - lastBackExitPrompt < 2500) finish()
                else { lastBackExitPrompt = SystemClock.uptimeMillis(); showHud("Press BACK again to exit") }
            }
            cursorDragging -> endCursorDrag()
            nativePlayerVisible -> closeNativePlayer()
            playerControlsVisible -> hidePlayerControls()
            customView != null -> exitFullscreen()
            webView.canGoBack() && previousPageUrl() != "about:blank" -> webView.goBack()
            else -> showLauncher()
        }
    }

    private fun blockingAds() = adBlocker.enabled && !adsAllowedOnPage

    private fun showAppSettings(onBack: (() -> Unit)? = null) {
        val shellPrefs = getSharedPreferences("shell", Context.MODE_PRIVATE)
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(22), dp(24), dp(20))
            background = GradientDrawable().apply {
                cornerRadius = dp(22).toFloat()
                setColor(0xEE13161F.toInt())
                setStroke(dp(1), 0x33FFFFFF)
            }
        }

        panel.addView(TextView(this).apply {
            text = "App Settings"
            setTextColor(Color.WHITE)
            textSize = 21f
            typeface = Typeface.DEFAULT_BOLD
        })
        panel.addView(TextView(this).apply {
            text = "Remote, ad blocker, and player preferences"
            setTextColor(0x99FFFFFF.toInt())
            textSize = 13f
            setPadding(0, dp(3), 0, dp(16))
        })

        val dlg = AlertDialog.Builder(this, R.style.DialogTheme).setView(panel).create()
        dlg.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))

        fun settingRow(
            iconRes: Int,
            titleText: String,
            descText: String,
            badgeText: String,
            accentBadge: Boolean = false,
            onClick: () -> Unit
        ): View {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isFocusable = true
                isClickable = true
                setPadding(dp(14), dp(12), dp(14), dp(12))
            }

            val iconBox = FrameLayout(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0x22FFFFFF)
                }
                addView(ImageView(this@MainActivity).apply {
                    setImageResource(iconRes)
                    imageTintList = ColorStateList.valueOf(Color.WHITE)
                }, FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
            }
            row.addView(iconBox, LinearLayout.LayoutParams(dp(36), dp(36)).apply { rightMargin = dp(14) })

            val textCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            textCol.addView(TextView(this).apply {
                text = titleText
                setTextColor(Color.WHITE)
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
            })
            textCol.addView(TextView(this).apply {
                text = descText
                setTextColor(0x99FFFFFF.toInt())
                textSize = 12f
            })
            row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            if (badgeText.isNotEmpty()) {
                row.addView(TextView(this).apply {
                    text = badgeText
                    setTextColor(Color.WHITE)
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(dp(12), dp(5), dp(12), dp(5))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(14).toFloat()
                        setColor(if (accentBadge) ACCENT else 0x26FFFFFF)
                    }
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    leftMargin = dp(12)
                })
            }

            fun applyRowBg(focused: Boolean) {
                row.background = GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(if (focused) 0x29FFFFFF else 0x12FFFFFF)
                    if (focused) setStroke(dp(2), ACCENT) else setStroke(dp(1), 0x1FFFFFFF)
                }
            }
            applyRowBg(false)
            row.setOnClickListener { onClick() }
            row.setOnFocusChangeListener { v, has ->
                applyRowBg(has)
                v.animate().scaleX(if (has) 1.02f else 1f).scaleY(if (has) 1.02f else 1f).setDuration(100).start()
            }
            return row
        }

        val desktopOn = isDesktop()
        val prefLang = shellPrefs.getString("pref_audio_lang", "hi") ?: "hi"
        val prefQuality = shellPrefs.getInt("pref_video_quality", 1080)
        val langLabel = when (prefLang) { "hi" -> "Hindi"; "en" -> "English"; "" -> "Auto"; else -> prefLang.uppercase() }
        val qLabel = if (prefQuality > 0) "${prefQuality}p" else "Auto"

        val rows = listOf(
            settingRow(R.drawable.ic_pointer, "Remote mode", "D-pad behavior on websites", mode.label) {
                dlg.dismiss()
                val modes = Mode.entries
                val descs = mapOf(
                    Mode.CURSOR to "Move on-screen pointer with D-pad",
                    Mode.FOCUS to "Highlight and jump between links & buttons",
                    Mode.PASSTHROUGH to "Send D-pad keys directly to the webpage"
                )
                showGlassChoiceDialog(
                    title = "Default remote mode",
                    subtitle = "Choose how the remote controls websites",
                    options = modes.map { Triple(it.label, descs[it].orEmpty(), it == mode) },
                    onSelect = { w -> setMode(modes[w], persist = true); showAppSettings(onBack) },
                    onBack = { showAppSettings(onBack) }
                )
            },
            settingRow(
                R.drawable.ic_settings, "Ad blocker", "Filter level, pop-ups & allowlist",
                adBlocker.level.label, accentBadge = adBlocker.enabled
            ) {
                dlg.dismiss(); showAdBlockMenu(onBack = { showAppSettings(onBack) })
            },
            settingRow(R.drawable.ic_tv_player, "Video player defaults", "Auto-selected audio & quality", "$langLabel · $qLabel") {
                dlg.dismiss(); nativePlayer.showDefaultsDialog(onBack = { showAppSettings(onBack) })
            },
            settingRow(
                R.drawable.ic_aspect, "Site version", "Default browser user-agent",
                if (desktopOn) "Desktop" else "Mobile"
            ) {
                prefs.edit().putBoolean(KEY_DESKTOP, !desktopOn).apply()
                applyUserAgent()
                dlg.dismiss()
                showHud("Default: ${if (!desktopOn) "Desktop" else "Mobile"} site")
                showAppSettings(onBack)
            },
            settingRow(R.drawable.ic_close, "Clear cache & cookies", "Remove saved web data", "Clear") {
                webView.clearCache(true)
                CookieManager.getInstance().removeAllCookies(null)
                dlg.dismiss()
                showHud("Cache & cookies cleared")
                showAppSettings(onBack)
            },
            settingRow(R.drawable.ic_tv_player, "Check for updates", "GitHub Releases · v${BuildConfig.VERSION_NAME}", "Check") {
                dlg.dismiss()
                AppUpdater.check(this, manual = true) { showHud(it) }
            }
        )

        val listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(6), dp(4), dp(6), dp(4))
        }
        rows.forEachIndexed { idx, r ->
            listBox.addView(r, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { if (idx > 0) topMargin = dp(8) })
        }

        panel.addView(GlassDialog.cappedScroll(this, listBox), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        val closeBtn = TextView(this).apply {
            text = if (onBack != null) "Back" else "Close"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            isFocusable = true
            isClickable = true
            setPadding(dp(24), dp(10), dp(24), dp(10))
            fun applyClose(focused: Boolean) {
                setTextColor(if (focused) 0xFF111111.toInt() else Color.WHITE)
                background = GradientDrawable().apply {
                    cornerRadius = dp(22).toFloat()
                    setColor(if (focused) Color.WHITE else 0x22FFFFFF)
                }
            }
            applyClose(false)
            setOnClickListener { dlg.dismiss(); onBack?.invoke() }
            setOnFocusChangeListener { _, has -> applyClose(has) }
        }
        panel.addView(closeBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { gravity = Gravity.END; topMargin = dp(16) })

        dlg.show()
        rows.firstOrNull()?.post { rows.first().requestFocus() }
    }

    private fun showAdBlockMenu(onBack: (() -> Unit)? = null) {
        val site = currentPageUrl()?.let { siteStore.findByHost(it) }
        val options = mutableListOf<GlassDialog.Option>()
        val actions = mutableListOf<() -> Unit>()

        options += GlassDialog.Option(
            title = "Protection level",
            subtitle = adBlocker.level.summary,
            badge = adBlocker.level.label,
            accentBadge = adBlocker.enabled
        )
        actions += { showAdBlockLevelPicker(onBack) }

        if (adBlocker.enabled) {
            val allowPopups = !adBlocker.blockPopups
            options += GlassDialog.Option(
                title = "Allow pop-ups",
                subtitle = if (allowPopups) "Pop-up windows and new tabs are allowed" else "Unwanted pop-ups are blocked",
                badge = if (allowPopups) "ON" else "OFF",
                accentBadge = allowPopups
            )
            actions += {
                adBlocker.blockPopups = !adBlocker.blockPopups
                showHud(if (adBlocker.blockPopups) "Pop-ups blocked" else "Pop-ups allowed")
                showAdBlockMenu(onBack)
            }

            options += GlassDialog.Option(
                title = "Hide blank ad boxes",
                subtitle = "Collapse empty ad containers on the page",
                badge = if (adBlocker.hideAdBoxes) "ON" else "OFF",
                accentBadge = adBlocker.hideAdBoxes
            )
            actions += {
                adBlocker.hideAdBoxes = !adBlocker.hideAdBoxes
                showHud(if (adBlocker.hideAdBoxes) "Hiding blank ad boxes" else "Blank ad boxes visible")
                if (!launcherVisible) webView.reload()
                showAdBlockMenu(onBack)
            }
        }

        if (site != null) {
            options += GlassDialog.Option(
                title = "Ads on ${site.name}",
                subtitle = if (site.allowAds) "Tap to block ads on this site" else "Tap to allow ads on this site",
                badge = if (site.allowAds) "Allowed" else "Blocked",
                accentBadge = !site.allowAds
            )
            actions += {
                site.allowAds = !site.allowAds
                siteStore.update(site)
                showHud(if (site.allowAds) "Ads allowed on ${site.name}" else "Ads blocked on ${site.name}")
                webView.reload()
                showAdBlockMenu(onBack)
            }
        }

        val blockedHosts = adBlocker.blockedHostsOnPage()
        if (!launcherVisible && blockedHosts.isNotEmpty()) {
            options += GlassDialog.Option(
                title = "Blocked on this page",
                subtitle = "Tap any blocked domain to allow it",
                badge = "${blockedHosts.size}"
            )
            actions += { showBlockedHostsDialog(blockedHosts, onBack) }
        }

        val thirdParty = adBlocker.thirdPartyHostsOnPage()
        if (!launcherVisible && thirdParty.isNotEmpty()) {
            options += GlassDialog.Option(
                title = "Block a host on this page",
                subtitle = "Pick a third-party domain to block",
                badge = "${thirdParty.size}"
            )
            actions += { showBlockHostDialog(thirdParty, onBack) }
        }

        val customBlocked = adBlocker.customBlockedHosts()
        if (customBlocked.isNotEmpty()) {
            options += GlassDialog.Option(
                title = "Custom blocked domains",
                subtitle = "Manage your manually blocked hosts",
                badge = "${customBlocked.size}"
            )
            actions += { showCustomBlockedDialog(customBlocked, onBack) }
        }

        val allowed = adBlocker.customAllowedHosts()
        if (allowed.isNotEmpty()) {
            options += GlassDialog.Option(
                title = "Allowed domains",
                subtitle = "Manage whitelisted domains",
                badge = "${allowed.size}"
            )
            actions += { showAllowedHostsDialog(allowed, onBack) }
        }

        val updated = adBlocker.lastUpdated.takeIf { it > 0 }
            ?.let { android.text.format.DateUtils.getRelativeTimeSpanString(it).toString().lowercase() } ?: "not downloaded yet"
        options += GlassDialog.Option(
            title = "Update filter list",
            subtitle = "Updated $updated",
            badge = "${adBlocker.domainCount}"
        )
        actions += {
            showHud("Updating filter list…")
            adBlocker.update { n ->
                runOnUiThread {
                    showHud(if (n != null) "Filter list updated: $n domains" else "Update failed. Check the connection.")
                    showAdBlockMenu(onBack)
                }
            }
        }

        val status = when {
            !adBlocker.enabled -> "Off"
            adsAllowedOnPage && !launcherVisible -> "Ads allowed on this site"
            launcherVisible -> adBlocker.level.label
            else -> "${adBlocker.level.label} · ${adBlocker.blockedOnPage.get()} blocked"
        }
        GlassDialog.choice(
            ctx = this,
            title = "Ad blocker",
            subtitle = status,
            options = options,
            negativeLabel = if (onBack != null) "Back" else "Close",
            onSelect = { w -> actions[w]() },
            onNegative = onBack
        )
    }

    private fun showGlassChoiceDialog(
        title: String,
        subtitle: String,
        options: List<Triple<String, String, Boolean>>,
        onSelect: (Int) -> Unit,
        onBack: (() -> Unit)? = null
    ) {
        GlassDialog.choice(
            ctx = this,
            title = title,
            subtitle = subtitle,
            options = options.map { (t, s, active) ->
                GlassDialog.Option(t, s, badge = if (active) "Active" else "", active = active)
            },
            negativeLabel = if (onBack != null) "Back" else "Close",
            onSelect = onSelect,
            onNegative = onBack
        )
    }

    private fun showAdBlockLevelPicker(parentBack: (() -> Unit)? = null) {
        val levels = AdBlocker.Level.entries
        showGlassChoiceDialog(
            title = "Ad blocker level",
            subtitle = "Choose how aggressively ads and pop-ups are filtered",
            options = levels.map { Triple(it.label, it.summary, it == adBlocker.level) },
            onSelect = { which ->
                adBlocker.level = levels[which]
                showHud("Ad blocker: ${adBlocker.level.label}")
                if (!launcherVisible) webView.reload()
                showAdBlockMenu(parentBack)
            },
            onBack = { showAdBlockMenu(parentBack) }
        )
    }

    private fun showBlockedHostsDialog(hosts: List<String>, parentBack: (() -> Unit)? = null) {
        GlassDialog.choice(
            ctx = this,
            title = "Blocked on this page",
            subtitle = "Tap a domain to allow it",
            options = hosts.map { GlassDialog.Option(it, badge = "Allow") },
            negativeLabel = "Back",
            onSelect = { which ->
                val host = hosts[which]
                adBlocker.allowHost(host)
                showHud("Allowed $host")
                if (!launcherVisible) webView.reload()
                showAdBlockMenu(parentBack)
            },
            onNegative = { showAdBlockMenu(parentBack) }
        )
    }

    private fun showAllowedHostsDialog(hosts: List<String>, parentBack: (() -> Unit)? = null) {
        GlassDialog.choice(
            ctx = this,
            title = "Allowed domains",
            subtitle = "Tap a domain to block again",
            options = hosts.map { GlassDialog.Option(it, badge = "Remove") },
            negativeLabel = "Back",
            onSelect = { which ->
                val host = hosts[which]
                adBlocker.removeAllowedHost(host)
                showHud("Removed $host from allowlist")
                if (!launcherVisible) webView.reload()
                showAdBlockMenu(parentBack)
            },
            onNegative = { showAdBlockMenu(parentBack) }
        )
    }

    private fun showBlockHostDialog(hosts: List<String>, parentBack: (() -> Unit)? = null) {
        GlassDialog.choice(
            ctx = this,
            title = "Block a host on this page",
            subtitle = "Tap a third-party host to permanently block it",
            options = hosts.map { GlassDialog.Option(it, badge = "Block") },
            negativeLabel = "Back",
            onSelect = { which ->
                val host = hosts[which]
                adBlocker.blockHost(host)
                showHud("Blocked $host")
                if (!launcherVisible) webView.reload()
                showAdBlockMenu(parentBack)
            },
            onNegative = { showAdBlockMenu(parentBack) }
        )
    }

    private fun showCustomBlockedDialog(hosts: List<String>, parentBack: (() -> Unit)? = null) {
        GlassDialog.choice(
            ctx = this,
            title = "Custom blocked domains",
            subtitle = "Tap a domain to unblock it",
            options = hosts.map { GlassDialog.Option(it, badge = "Unblock") },
            negativeLabel = "Back",
            onSelect = { which ->
                val host = hosts[which]
                adBlocker.removeBlockedHost(host)
                showHud("Unblocked $host")
                if (!launcherVisible) webView.reload()
                showAdBlockMenu(parentBack)
            },
            onNegative = { showAdBlockMenu(parentBack) }
        )
    }

    private fun previousPageUrl(): String? {
        val list = webView.copyBackForwardList()
        return list.getItemAtIndex(list.currentIndex - 1)?.url
    }

    private fun exitFullscreen() {
        webView.evaluateJavascript("document.exitFullscreen && document.fullscreenElement && document.exitFullscreen()", null)
        customViewCallback?.onCustomViewHidden()
        // Some pages never call back; make sure we restore the UI anyway.
        handler.postDelayed({ if (customView != null) webView.webChromeClient?.onHideCustomView() }, 300)
    }

    private fun isDirection(code: Int) = code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN ||
        code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT

    private fun isSelect(code: Int) = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER ||
        code == KeyEvent.KEYCODE_NUMPAD_ENTER || code == KeyEvent.KEYCODE_BUTTON_A

    // ---- Cursor mode

    private fun handleCursorKey(event: KeyEvent): Boolean {
        val code = event.keyCode
        val down = event.action == KeyEvent.ACTION_DOWN
        if (isDirection(code)) {
            if (down) {
                if (event.repeatCount == 0) {
                    if (heldDirs.isEmpty()) moveStartedAt = SystemClock.uptimeMillis()
                    heldDirs.add(code)
                    showCursor()
                    handler.removeCallbacks(cursorTicker)
                    cursorTicker.run()
                }
            } else {
                heldDirs.remove(code)
                if (heldDirs.isEmpty()) stopCursorMotion()
            }
            return true
        }
        return false
    }

    private fun handleCursorOk() {
        if (cursorDragging) { endCursorDrag(); return }
        if (pendingCursorClick) {
            cancelPendingCursorClick()
            startCursorDrag()
            return
        }
        pendingCursorClick = true
        handler.postDelayed(cursorClickRunnable, DOUBLE_TAP_MS)
    }

    private fun cancelPendingCursorClick() {
        if (!pendingCursorClick) return
        pendingCursorClick = false
        handler.removeCallbacks(cursorClickRunnable)
    }

    private fun startCursorDrag() {
        if (cursorDragging) return
        cursorDragging = true
        cursor.dragging = true
        dragDownTime = SystemClock.uptimeMillis()
        showCursor()
        dispatchTouch(MotionEvent.ACTION_DOWN, cursor.cursorX, cursor.cursorY)
        showHud("Dragging  ·  OK to drop")
    }

    private fun endCursorDrag() {
        if (!cursorDragging) return
        cursorDragging = false
        cursor.dragging = false
        dispatchTouch(MotionEvent.ACTION_UP, cursor.cursorX, cursor.cursorY)
        showCursor()
    }

    private fun cancelCursorDrag() {
        cancelPendingCursorClick()
        if (!cursorDragging) return
        cursorDragging = false
        cursor.dragging = false
        dispatchTouch(MotionEvent.ACTION_CANCEL, cursor.cursorX, cursor.cursorY)
    }

    private fun dispatchTouch(action: Int, x: Float, y: Float) {
        val ev = MotionEvent.obtain(dragDownTime, SystemClock.uptimeMillis(), action, x, y, 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }
        pointerTarget().dispatchTouchEvent(ev)
        ev.recycle()
    }

    private fun cursorClick() {
        showCursor()
        if (playerPill.visibility == View.VISIBLE &&
            cursor.cursorX >= playerPill.left && cursor.cursorX <= playerPill.right &&
            cursor.cursorY >= playerPill.top && cursor.cursorY <= playerPill.bottom) {
            if (!hasVideoOnPage && customView == null && streamSniffer.hasStreams()) openNativePlayer()
            else showPlayerControls()
            return
        }
        if (voicePill.visibility == View.VISIBLE &&
            cursor.cursorX >= voicePill.left && cursor.cursorX <= voicePill.right &&
            cursor.cursorY >= voicePill.top && cursor.cursorY <= voicePill.bottom) {
            speakIntoPage()
            return
        }
        tapAt(cursor.cursorX, cursor.cursorY)
    }

    private val cursorTicker = object : Runnable {
        override fun run() {
            if (heldDirs.isEmpty()) return
            val elapsed = SystemClock.uptimeMillis() - moveStartedAt
            // Starts precise, accelerates the longer the key is held.
            val speed = (3f + min(elapsed / 1000f, 1.5f) * 16f) * density
            var dx = 0f
            var dy = 0f
            for (k in heldDirs) when (k) {
                KeyEvent.KEYCODE_DPAD_LEFT -> dx -= speed
                KeyEvent.KEYCODE_DPAD_RIGHT -> dx += speed
                KeyEvent.KEYCODE_DPAD_UP -> dy -= speed
                KeyEvent.KEYCODE_DPAD_DOWN -> dy += speed
            }
            val (ox, oy) = cursor.moveBy(dx, dy)
            if (cursorDragging) {
                dispatchTouch(MotionEvent.ACTION_MOVE, cursor.cursorX, cursor.cursorY)
            } else {
                sendHover(cursor.cursorX, cursor.cursorY)
                if (ox != 0f || oy != 0f) {
                    // Pointer pushed against an edge: scroll whatever is under it.
                    val unit = 48f * density
                    scrollAt(cursor.cursorX, cursor.cursorY, h = ox / unit, v = -oy / unit)
                }
            }
            showCursor()
            handler.postDelayed(this, 16)
        }
    }

    private fun stopCursorMotion() {
        heldDirs.clear()
        handler.removeCallbacks(cursorTicker)
    }

    private val hideCursorRunnable = Runnable { cursor.visibility = View.INVISIBLE }

    private fun showCursor() {
        if (mode != Mode.CURSOR || launcherVisible || playerControlsVisible) return
        cursor.visibility = View.VISIBLE
        cursor.bringToFront()
        hud.bringToFront()
        handler.removeCallbacks(hideCursorRunnable)
        if (!cursorDragging) handler.postDelayed(hideCursorRunnable, CURSOR_HIDE_MS)
    }

    /** The view that currently receives pointer input: the fullscreen video view, or the page. */
    private fun pointerTarget(): View = customView ?: webView

    private fun tapAt(x: Float, y: Float) {
        val target = pointerTarget()
        val t = SystemClock.uptimeMillis()
        val downEv = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
        val upEv = MotionEvent.obtain(t, t + 40, MotionEvent.ACTION_UP, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
        target.dispatchTouchEvent(downEv)
        target.dispatchTouchEvent(upEv)
        downEv.recycle()
        upEv.recycle()
    }

    private fun pointerEvent(action: Int, x: Float, y: Float, h: Float = 0f, v: Float = 0f): MotionEvent {
        val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE })
        val coords = arrayOf(MotionEvent.PointerCoords().apply {
            this.x = x; this.y = y
            setAxisValue(MotionEvent.AXIS_HSCROLL, h)
            setAxisValue(MotionEvent.AXIS_VSCROLL, v)
        })
        val t = SystemClock.uptimeMillis()
        return MotionEvent.obtain(t, t, action, 1, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
    }

    private fun sendHover(x: Float, y: Float) {
        val ev = pointerEvent(MotionEvent.ACTION_HOVER_MOVE, x, y)
        pointerTarget().dispatchGenericMotionEvent(ev)
        ev.recycle()
    }

    private fun scrollAt(x: Float, y: Float, h: Float, v: Float) {
        val ev = pointerEvent(MotionEvent.ACTION_SCROLL, x, y, h, v)
        val handled = pointerTarget().dispatchGenericMotionEvent(ev)
        ev.recycle()
        if (!handled && customView == null) {
            val unit = 48f * density
            webView.scrollBy((h * unit).toInt(), (-v * unit).toInt())
        }
    }

    // ---- Focus mode

    private fun handleFocusKey(event: KeyEvent): Boolean {
        val code = event.keyCode
        val down = event.action == KeyEvent.ACTION_DOWN

        // In fullscreen video, arrows seek and OK toggles playback.
        if (customView != null) {
            if (!down) return isDirection(code)
            when (code) {
                KeyEvent.KEYCODE_DPAD_LEFT -> { media("rw", code); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { media("ff", code); return true }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (event.repeatCount == 0) {
                        if (hasVideoOnPage) showPlayerControls() else enterTempCursor(null, null)
                    }
                    return true
                }
            }
            return false
        }

        if (isDirection(code)) {
            if (down) {
                val now = SystemClock.uptimeMillis()
                if (event.repeatCount > 0 && now - lastFocusMoveAt < 120) return true
                lastFocusMoveAt = now
                val dir = when (code) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> "left"
                    KeyEvent.KEYCODE_DPAD_RIGHT -> "right"
                    KeyEvent.KEYCODE_DPAD_UP -> "up"
                    else -> "down"
                }
                runNav("__tvnav.move('$dir')", null)
            }
            return true
        }
        return false
    }

    private fun selectionActivate() {
        // In fullscreen video, OK toggles playback.
        if (customView != null) { media("toggle", KeyEvent.KEYCODE_SPACE); return }
        runNav("__tvnav.activate()") { result ->
            val json = parseJsString(result) ?: return@runNav
            val obj = runCatching { JSONObject(json) }.getOrNull() ?: return@runNav
            val x = (obj.optDouble("x") * webView.width).toFloat()
            val y = (obj.optDouble("y") * webView.height).toFloat()
            when (obj.optString("type")) {
                "tap" -> showTextInputChooser(x, y)
                // Embedded player (iframe): its controls are only reachable with the pointer.
                "player" -> enterTempCursor(x, y)
            }
        }
    }

    private fun showTextInputChooser(x: Float, y: Float) {
        GlassDialog.choice(
            ctx = this,
            title = "Text input",
            subtitle = "Choose how to enter text",
            options = listOf(
                GlassDialog.Option("Speak to type", "Use voice dictation", badge = "🎤", accentBadge = true),
                GlassDialog.Option("On-screen keyboard", "Type with D-pad", badge = "⌨")
            ),
            negativeLabel = "Cancel",
            onSelect = { which ->
                if (which == 0) speakIntoPage() else tapAt(x, y)
            }
        )
    }

    private fun toggleCursorSelection() {
        if (tempCursor) { leaveTempCursor(); return }
        setMode(if (mode == Mode.CURSOR) Mode.FOCUS else Mode.CURSOR)
    }

    /** Switches to the pointer for player controls without changing the saved mode. */
    private fun enterTempCursor(x: Float?, y: Float?) {
        if (mode == Mode.CURSOR) return
        tempCursor = true
        setMode(Mode.CURSOR, persist = false)
        if (x != null && y != null) cursor.moveTo(x, y)
        showCursor()
        showHud("Pointer on for player controls  ·  hold OK to go back")
    }

    private fun leaveTempCursor() {
        if (!tempCursor) return
        tempCursor = false
        val saved = runCatching { Mode.valueOf(prefs.getString(KEY_MODE, Mode.FOCUS.name)!!) }.getOrDefault(Mode.FOCUS)
        setMode(saved, persist = false)
    }

    private fun runNav(call: String, callback: ((String?) -> Unit)?) {
        webView.evaluateJavascript("$navJs\n;$call", callback)
    }

    private fun parseJsString(result: String?): String? =
        if (result == null || result == "null") null else runCatching { JSONTokener(result).nextValue() as? String }.getOrNull()

    // ---- Media keys

    /** Controls the page's <video> via JS; if none is reachable (e.g. cross-origin iframe), sends [fallbackKey] to the page. */
    private fun media(action: String, fallbackKey: Int) {
        runNav("__tvnav.media('$action')") { result ->
            if (result != "true") sendKeyToPage(fallbackKey)
        }
        when (action) {
            "ff" -> showHud("+10 s")
            "rw" -> showHud("−10 s")
        }
    }

    private fun sendKeyToPage(code: Int) {
        val target = pointerTarget()
        val t = SystemClock.uptimeMillis()
        target.dispatchKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
        target.dispatchKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0))
    }

    // ---- Player controls overlay & floating pill

    private val videoPollRunnable = object : Runnable {
        override fun run() {
            if (launcherVisible) return
            pollVideoState()
            handler.postDelayed(this, if (playerControlsVisible) 500L else 1500L)
        }
    }

    private fun startVideoPoll() {
        handler.removeCallbacks(videoPollRunnable)
        handler.postDelayed(videoPollRunnable, 500L)
    }

    private fun scheduleStreamRetries() {
        cancelStreamRetries()
        if (launcherVisible || streamSniffer.hasStreams()) return
        streamRetryCount = 0
        handler.postDelayed(streamRetryRunnable, STREAM_RETRY_DELAY_MS)
    }

    private fun cancelStreamRetries() {
        handler.removeCallbacks(streamRetryRunnable)
        streamRetryCount = 0
    }

    private fun stopVideoPoll() {
        handler.removeCallbacks(videoPollRunnable)
    }

    private fun pollVideoState() {
        if (launcherVisible) return
        runNav("__tvnav.videoState()") { result ->
            val json = parseJsString(result) ?: return@runNav
            val obj = runCatching { JSONObject(json) }.getOrNull() ?: return@runNav
            val hasVideo = obj.optBoolean("hasVideo", false)
            val playing = obj.optBoolean("playing", false)
            val currentSec = obj.optDouble("currentTime", 0.0)
            if (hasVideo && currentSec > 0.0) lastVideoPositionSec = currentSec
            val src = obj.optString("src", "")
            if (src.isNotBlank()) streamSniffer.addDomSource(src, currentPageUrl(), currentUserAgent)
            val hasStream = streamSniffer.hasStreams()
            hasVideoOnPage = hasVideo
            if (playerControlsVisible) {
                playerControls.updateState(
                    paused = obj.optBoolean("paused", true),
                    currentSec = currentSec,
                    durationSec = obj.optDouble("duration", 0.0),
                    isFullscreen = customView != null || obj.optBoolean("fullscreen", false),
                    hasStream = hasStream
                )
            }
            val showPill = !launcherVisible && !playerControlsVisible && !nativePlayerVisible &&
                (playing || customView != null || hasStream)
            if (showPill) {
                playerPill.text = when {
                    awaitingNewStreamSwitch -> "🔎  Pick server…"
                    streamUrlsBeforeSwitch.isNotEmpty() && streamSniffer.list().any { it.url !in streamUrlsBeforeSwitch } ->
                        "📺  New source ready"
                    playing || customView != null -> "▶  Player controls"
                    else -> "📺  Video Player"
                }
            }
            playerPill.visibility = if (showPill) View.VISIBLE else View.GONE
            val showVoice = !launcherVisible && !playerControlsVisible && !nativePlayerVisible &&
                obj.optBoolean("inputFocused", false)
            voicePill.visibility = if (showVoice) View.VISIBLE else View.GONE
            if (showPill) {
                playerPill.bringToFront()
                hud.bringToFront()
            }
            if (showVoice) {
                voicePill.bringToFront()
                hud.bringToFront()
            }
        }
    }

    private fun openNativePlayer() {
        val stream = streamSniffer.bestStream() ?: run {
            showHud("No playable video stream detected yet")
            return
        }
        awaitingNewStreamSwitch = false
        streamUrlsBeforeSwitch = emptySet()
        val pageUrl = webView.url.orEmpty()
        hidePlayerControls()
        stopCursorMotion()
        cursor.visibility = View.INVISIBLE
        playerPill.visibility = View.GONE
        runNav("__tvnav.videoState()") { result ->
            val obj = parseJsString(result)?.let { runCatching { JSONObject(it) }.getOrNull() }
            val hasVid = obj?.optBoolean("hasVideo", false) == true
            val currentSec = if (hasVid) obj?.optDouble("currentTime", 0.0) ?: 0.0 else lastVideoPositionSec
            val durationSec = if (hasVid) obj?.optDouble("duration", 0.0) ?: 0.0 else 0.0
            val pageTitle = obj?.optString("title", "").orEmpty()
            val pageSubtitle = obj?.optString("subtitle", "").orEmpty()
            val pageResumeMs = if (currentSec > 0.5 && (durationSec <= 0.0 || currentSec < durationSec - 0.5)) {
                (currentSec * 1000.0).toLong()
            } else 0L
            val savedResumeMs = if (pageResumeMs <= 0L) nativePlayer.savedPositionMs(pageUrl, stream.url) else 0L
            val resumeMs = if (pageResumeMs > 0L) pageResumeMs else savedResumeMs

            runNav("__tvnav.pauseAll()", null)
            webView.onPause()
            nativePlayerVisible = true
            nativePlayer.visibility = View.VISIBLE
            nativePlayer.bringToFront()
            hud.bringToFront()
            nativePlayer.play(
                stream,
                streamSniffer.list(),
                resumeMs,
                streamSniffer.recentRequestUrls(),
                pageTitle,
                pageSubtitle,
                pageUrl
            )
            if (savedResumeMs > 0L) {
                showHud("Resumed from ${PlayerUiHelper.formatTime(savedResumeMs.toDouble())}")
            }
            enterImmersive()
        }
    }

    private fun switchServerOnPage() {
        streamUrlsBeforeSwitch = streamSniffer.list().map { it.url }.toSet()
        awaitingNewStreamSwitch = true
        closeNativePlayer()
        enterTempCursor(webView.width / 2f, webView.height / 2f)
        showHud("Pick another server on page — new source will be captured")
        pollVideoState()
    }

    private fun closeNativePlayer() {
        if (!nativePlayerVisible) return
        val posSec = nativePlayer.currentPositionSeconds()
        nativePlayerVisible = false
        nativePlayer.release()
        nativePlayer.visibility = View.GONE
        webView.onResume()
        if (posSec > 0.5) runNav("__tvnav.seekTo($posSec)", null)
        runNav("__tvnav.pauseAll()", null)
        pointerTarget().requestFocus()
        if (mode == Mode.CURSOR) showCursor()
        pollVideoState()
    }

    private fun showPlayerControls() {
        if (launcherVisible || playerControlsVisible) return
        stopCursorMotion()
        cursor.visibility = View.INVISIBLE
        playerPill.visibility = View.GONE
        playerControlsVisible = true
        playerControls.visibility = View.VISIBLE
        playerControls.bringToFront()
        hud.bringToFront()
        playerControls.focusDefault()
        pollVideoState()
        startVideoPoll()
    }

    private fun hidePlayerControls() {
        if (!playerControlsVisible) return
        playerControlsVisible = false
        playerControls.visibility = View.GONE
        pointerTarget().requestFocus()
        if (mode == Mode.CURSOR) showCursor()
        pollVideoState()
    }

    // ---------------------------------------------------------------- modes & settings

    private fun applyMode(announce: Boolean = true) {
        stopCursorMotion()
        if (mode != Mode.CURSOR) cancelCursorDrag()
        if (mode != Mode.FOCUS) webView.evaluateJavascript("window.__tvnav && __tvnav.clear()", null)
        if (mode == Mode.CURSOR) showCursor() else cursor.visibility = View.INVISIBLE
        // Re-requesting focus when the page already has it makes WebView jump to its first link.
        if (!launcherVisible && !webView.hasFocus()) webView.requestFocus()
        if (mode == Mode.FOCUS) runNav("__tvnav.init()", null)
        if (announce) showHud("${mode.label} mode  ·  hold OK to switch")
    }

    private fun setMode(m: Mode, persist: Boolean = true) {
        if (persist) tempCursor = false
        mode = m
        if (persist) prefs.edit().putString(KEY_MODE, m.name).apply()
        applyMode()
    }

    private fun isDesktop() = prefs.getBoolean(KEY_DESKTOP, false)

    private fun applyUserAgent() {
        val s = webView.settings
        if (isDesktop()) {
            val chrome = Regex("Chrome/([\\d.]+)").find(WebSettings.getDefaultUserAgent(this))?.groupValues?.get(1) ?: "120.0.0.0"
            s.userAgentString = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$chrome Safari/537.36"
        } else {
            s.userAgentString = null
        }
        currentUserAgent = s.userAgentString
    }

    // ---------------------------------------------------------------- menu & dialogs

    private fun showDebugStreamLog(onBack: (() -> Unit)? = null) {
        val detected = streamSniffer.list().map {
            GlassDialog.Option(it.label, it.url.take(96), badge = "STREAM", accentBadge = true)
        }
        val recent = streamSniffer.recentRequestUrls().asReversed().take(20).map { url ->
            val short = url.substringBefore('?').takeLast(52)
            GlassDialog.Option(short, url.take(96), badge = "REQ")
        }
        val all = detected + recent
        if (all.isEmpty()) {
            showHud("No recent requests captured")
            onBack?.invoke()
            return
        }
        GlassDialog.choice(
            ctx = this,
            title = "Stream log (Debug)",
            options = all,
            negativeLabel = "Back",
            onSelect = { idx ->
                val url = if (idx < detected.size) streamSniffer.list()[idx].url
                else streamSniffer.recentRequestUrls().asReversed()[idx - detected.size]
                showHud(url.take(90))
                android.util.Log.d("TVShell", "StreamLog picked: $url")
            },
            onNegative = { onBack?.invoke() }
        )
    }

    private fun showMenu() {
        cancelCursorDrag()
        stopCursorMotion()
        val options = mutableListOf<GlassDialog.Option>()
        val actions = mutableListOf<() -> Unit>()
        val onPage = !launcherVisible

        fun addItem(title: String, subtitle: String = "", badge: String = "", accent: Boolean = false, action: () -> Unit) {
            options += GlassDialog.Option(title, subtitle, badge, accentBadge = accent)
            actions += action
        }

        val adBadge = when {
            !adBlocker.enabled -> "Off"
            onPage && adsAllowedOnPage -> "Allowed"
            onPage -> "${adBlocker.blockedOnPage.get()} blocked"
            else -> adBlocker.level.label
        }

        if (onPage) {
            if (streamSniffer.hasStreams()) {
                addItem("Open in Video Player", "Play detected stream in native player", badge = "Player", accent = true) { openNativePlayer() }
            }
            if (BuildConfig.DEBUG) {
                addItem("Stream log (Debug)", "${streamSniffer.list().size} detected · ${streamSniffer.recentRequestUrls().size} recent", badge = "DBG") {
                    showDebugStreamLog(onBack = { showMenu() })
                }
            }
            if (hasVideoOnPage || customView != null) {
                addItem("Player controls", "Remote bar for page video") { showPlayerControls() }
            }
            addItem(
                if (mode == Mode.CURSOR) "Switch to Selection mode" else "Switch to Cursor mode",
                badge = mode.label
            ) { toggleCursorSelection() }
            addItem("Ad blocker", "Filter level, pop-ups & allowlist", badge = adBadge, accent = adBlocker.enabled) { showAdBlockMenu(onBack = { showMenu() }) }
            addItem("Reload") { webView.reload() }
            addItem("Start screen", "Return to starred sites") { showLauncher() }
            addItem("Speak to type", "Voice input for active text field", badge = "🎤") { speakIntoPage() }
            addItem("App Settings", "Remote, defaults & cache") { showAppSettings(onBack = { showMenu() }) }

            val saved = currentPageUrl()?.let { siteStore.findByUrl(it) ?: siteStore.findByHost(it) }
            when {
                saved == null && currentPageUrl() != null -> addItem("Save this site", "Add to saved sites") { sitesUi.saveCurrentPage() }
                saved != null && !saved.starred -> addItem("Star \"${saved.name}\"", "Show on start screen") {
                    saved.starred = true; siteStore.update(saved); showHud("Starred")
                }
                saved != null -> addItem("Options for \"${saved.name}\"", "Per-site settings & actions") {
                    sitesUi.showSiteActions(saved.id, returnToList = false)
                }
            }
            addItem("All sites", "Browse & manage saved sites") { sitesUi.showList() }
            addItem("Open URL", "Enter a web address") { promptUrl() }
            if (webView.canGoForward()) addItem("Forward") { webView.goForward() }
            addItem(
                if (isDesktop()) "Use mobile site" else "Request desktop site",
                badge = if (isDesktop()) "Desktop" else "Mobile"
            ) {
                prefs.edit().putBoolean(KEY_DESKTOP, !isDesktop()).apply()
                applyUserAgent(); webView.reload()
            }
            addItem("Zoom in") { webView.zoomIn() }
            addItem("Zoom out") { webView.zoomOut() }
            addItem(
                if (mode == Mode.PASSTHROUGH) "Exit Pass-through mode" else "Pass-through mode",
                badge = if (mode == Mode.PASSTHROUGH) "ON" else "",
                accent = mode == Mode.PASSTHROUGH
            ) {
                setMode(if (mode == Mode.PASSTHROUGH) Mode.FOCUS else Mode.PASSTHROUGH)
            }
        } else {
            addItem("All sites", "Browse & manage saved sites") { sitesUi.showList() }
            addItem("Add a site", "Save a new bookmark") { sitesUi.showAdd() }
            addItem("Open URL", "Enter a web address") { promptUrl() }
            addItem("App Settings", "Remote, defaults & cache") { showAppSettings(onBack = { showMenu() }) }
            addItem("Ad blocker", "Filter level, pop-ups & allowlist", badge = adBadge, accent = adBlocker.enabled) { showAdBlockMenu(onBack = { showMenu() }) }
        }
        addItem("Exit", "Close TV Web Shell") { finish() }

        GlassDialog.choice(
            ctx = this,
            title = getString(R.string.app_name),
            subtitle = "${mode.label} mode",
            options = options,
            onSelect = { which -> actions[which]() }
        )
    }

    private fun promptUrl() {
        val input = EditText(this).apply {
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            hint = "https://your-web-app.example"
            setText(currentPageUrl() ?: "")
            selectAll()
        }
        val mic = ImageView(this).apply {
            setImageResource(R.drawable.ic_mic)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            isFocusable = true
            isClickable = true
            val p = (8 * density).toInt()
            setPadding(p, p, p, p)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x29FFFFFF) }
            setOnClickListener {
                startVoiceInput("Speak website address") { spoken ->
                    input.setText(spoken.replace(" ", ""))
                    input.setSelection(input.text.length)
                }
            }
            setOnFocusChangeListener { v, has ->
                v.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (has) ACCENT else 0x29FFFFFF)
                }
            }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val pad = (20 * density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val sz = (38 * density).toInt()
            addView(mic, LinearLayout.LayoutParams(sz, sz).apply { leftMargin = (8 * density).toInt() })
        }
        val dialog = AlertDialog.Builder(this, R.style.DialogTheme)
            .setTitle("Open URL")
            .setView(row)
            .setPositiveButton("Open") { _, _ -> input.text.toString().takeIf { it.isNotBlank() }?.let { openUrl(it) } }
            .setNegativeButton("Cancel", null)
            .create()
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); true
            } else false
        }
        dialog.setOnShowListener {
            input.requestFocus()
            input.postDelayed({
                (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                    .showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
            }, 150)
        }
        dialog.show()
    }

    private fun speakIntoPage() {
        startVoiceInput("Speak to type") { spoken ->
            val q = JSONObject.quote(spoken)
            runNav("__tvnav.setText($q)") { res ->
                if (res != "true") showHud("Select a text field first")
            }
        }
    }

    private fun startVoiceInput(prompt: String, onResult: (String) -> Unit) {
        pendingVoiceCallback = onResult
        val intent = Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, prompt)
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_VOICE_INPUT)
        } catch (_: android.content.ActivityNotFoundException) {
            pendingVoiceCallback = null
            showHud("Voice input not available on this device")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VOICE_INPUT) {
            val cb = pendingVoiceCallback
            pendingVoiceCallback = null
            if (resultCode == RESULT_OK) {
                val spoken = data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)
                    ?.firstOrNull()?.trim()
                if (!spoken.isNullOrEmpty()) cb?.invoke(spoken)
            }
        }
    }

    private val hideHud = Runnable { hud.visibility = View.GONE }

    private fun showHud(text: String) {
        hud.text = text
        hud.visibility = View.VISIBLE
        hud.bringToFront()
        handler.removeCallbacks(hideHud)
        handler.postDelayed(hideHud, 2000)
    }

    companion object {
        private const val STREAM_RETRY_DELAY_MS = 5_000L
        private const val MAX_STREAM_RETRIES = 3
        private const val KEY_MODE = "mode"
        private const val KEY_DESKTOP = "desktop"
        private const val REQ_VOICE_INPUT = 4001
        private const val ASSET_PREFIX = "file:///android_asset/"
        private const val LONG_PRESS_MS = 500L
        private const val DOUBLE_TAP_MS = 350L
        private const val CURSOR_HIDE_MS = 5000L
        private val ACCENT = 0xFFE50914.toInt()
    }
}
