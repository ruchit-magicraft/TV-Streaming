package com.magicraft.tvshell

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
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
    private var launcherVisible = false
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

    /** True while the current page belongs to a saved site that allows ads (read on WebView's network thread). */
    @Volatile private var adsAllowedOnPage = false
    private val sitesUi by lazy {
        SitesUi(this, siteStore, object : SitesUi.Host {
            override fun currentUrl() = currentPageUrl()
            override fun currentTitle() = webView.title?.takeIf { it.isNotBlank() && currentPageUrl() != null }
            override fun openSite(site: Site) = this@MainActivity.openSite(site)
            override fun normalizeUrl(input: String) = this@MainActivity.normalizeUrl(input)
            override fun toast(text: String) = showHud(text)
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
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.dataString?.let { openUrl(it) }
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
        webView.resumeTimers()
    }

    override fun onPause() {
        webView.onPause()
        webView.pauseTimers()
        stopCursorMotion()
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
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
        }).apply { visibility = View.GONE }
        root.addView(launcher, FrameLayout.LayoutParams(match))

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
                adBlocker.blockedOnPage.set(0)
                leaveTempCursor()
                adsAllowedOnPage = siteStore.findByHost(url)?.allowAds == true
            }

            // Runs on WebView's network thread: cancel requests to ad servers.
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): android.webkit.WebResourceResponse? {
                if (request.isForMainFrame || !blockingAds()) return null
                if (!adBlocker.isBlocked(request.url.host)) return null
                adBlocker.blockedOnPage.incrementAndGet()
                return adBlocker.emptyResponse()
            }

            override fun onPageFinished(view: WebView, url: String?) {
                progress.visibility = View.GONE
                // Opened from the start screen: BACK on this first page returns to the start screen.
                if (clearHistoryOnLoad && url != null && url != "about:blank") {
                    clearHistoryOnLoad = false
                    view.clearHistory()
                }
                if (launcherVisible) return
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
                if (!isUserGesture) { showHud("Blocked pop-up"); return false }
                // Catch the pop-up's URL with a throwaway WebView, then open it here (one window on TV).
                val temp = WebView(this@MainActivity)
                var handled = false
                fun take(url: String?) {
                    if (handled || url.isNullOrEmpty() || url == "about:blank") return
                    handled = true
                    val host = android.net.Uri.parse(url).host
                    if (blockingAds() && adBlocker.isBlocked(host)) {
                        adBlocker.blockedOnPage.incrementAndGet(); showHud("Blocked pop-up ad")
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

        // OK: act on release so a long press can switch modes instead.
        if (isSelect(code) && mode != Mode.PASSTHROUGH) {
            if (down) {
                if (event.repeatCount == 0) { okDownAt = event.eventTime; okLongHandled = false }
                else if (!okLongHandled && (event.isLongPress || event.eventTime - okDownAt >= LONG_PRESS_MS)) {
                    okLongHandled = true
                    toggleCursorSelection()
                }
            } else if (up && !okLongHandled) {
                if (mode == Mode.CURSOR) cursorClick() else selectionActivate()
            }
            return true
        }

        return when (mode) {
            Mode.CURSOR -> handleCursorKey(event) || super.dispatchKeyEvent(event)
            Mode.FOCUS -> handleFocusKey(event) || super.dispatchKeyEvent(event)
            Mode.PASSTHROUGH -> super.dispatchKeyEvent(event)
        }
    }

    private fun handleBack() {
        when {
            launcherVisible -> {
                if (SystemClock.uptimeMillis() - lastBackExitPrompt < 2500) finish()
                else { lastBackExitPrompt = SystemClock.uptimeMillis(); showHud("Press BACK again to exit") }
            }
            customView != null -> exitFullscreen()
            webView.canGoBack() && previousPageUrl() != "about:blank" -> webView.goBack()
            else -> showLauncher()
        }
    }

    private fun blockingAds() = adBlocker.enabled && !adsAllowedOnPage

    private fun showAdBlockMenu() {
        val site = currentPageUrl()?.let { siteStore.findByHost(it) }
        val items = mutableListOf<Pair<String, () -> Unit>>()
        items += (if (adBlocker.enabled) "Turn ad blocker OFF" else "Turn ad blocker ON") to {
            adBlocker.enabled = !adBlocker.enabled
            showHud("Ad blocker ${if (adBlocker.enabled) "on" else "off"}")
            if (!launcherVisible) webView.reload()
        }
        if (site != null) {
            items += (if (site.allowAds) "Block ads on ${site.name}" else "Allow ads on ${site.name}") to {
                site.allowAds = !site.allowAds
                siteStore.update(site)
                showHud(if (site.allowAds) "Ads allowed on ${site.name}" else "Ads blocked on ${site.name}")
                webView.reload()
            }
        }
        val updated = adBlocker.lastUpdated.takeIf { it > 0 }
            ?.let { android.text.format.DateUtils.getRelativeTimeSpanString(it).toString().lowercase() } ?: "not downloaded yet"
        items += "Update filter list   (${adBlocker.domainCount} domains, updated $updated)" to {
            showHud("Updating filter list…")
            adBlocker.update { n -> runOnUiThread { showHud(if (n != null) "Filter list updated: $n domains" else "Update failed. Check the connection.") } }
        }
        val status = when {
            !adBlocker.enabled -> "Off"
            adsAllowedOnPage && !launcherVisible -> "Ads allowed on this site"
            launcherVisible -> "On"
            else -> "On · ${adBlocker.blockedOnPage.get()} blocked on this page"
        }
        AlertDialog.Builder(this, R.style.DialogTheme)
            .setTitle("Ad blocker: $status")
            .setItems(items.map { it.first }.toTypedArray()) { _, w -> items[w].second() }
            .show()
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

    private fun cursorClick() {
        showCursor()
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
            sendHover(cursor.cursorX, cursor.cursorY)
            if (ox != 0f || oy != 0f) {
                // Pointer pushed against an edge: scroll whatever is under it.
                val unit = 48f * density
                scrollAt(cursor.cursorX, cursor.cursorY, h = ox / unit, v = -oy / unit)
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
        if (mode != Mode.CURSOR || launcherVisible) return
        cursor.visibility = View.VISIBLE
        cursor.bringToFront()
        hud.bringToFront()
        handler.removeCallbacks(hideCursorRunnable)
        handler.postDelayed(hideCursorRunnable, CURSOR_HIDE_MS)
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
                    if (event.repeatCount == 0) enterTempCursor(null, null)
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
                "tap" -> tapAt(x, y)
                // Embedded player (iframe): its controls are only reachable with the pointer.
                "player" -> enterTempCursor(x, y)
            }
        }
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

    // ---------------------------------------------------------------- modes & settings

    private fun applyMode(announce: Boolean = true) {
        stopCursorMotion()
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
    }

    // ---------------------------------------------------------------- menu & dialogs

    private fun showMenu() {
        stopCursorMotion()
        val items = mutableListOf<Pair<String, () -> Unit>>()
        val onPage = !launcherVisible

        if (onPage) {
            items += "Start screen (starred sites)" to { showLauncher() }
            items += (if (mode == Mode.CURSOR) "Switch to Selection mode" else "Switch to Cursor mode") to { toggleCursorSelection() }
            val saved = currentPageUrl()?.let { siteStore.findByUrl(it) ?: siteStore.findByHost(it) }
            when {
                saved == null && currentPageUrl() != null -> items += "☆  Save this site" to { sitesUi.saveCurrentPage() }
                saved != null && !saved.starred -> items += "☆  Star \"${saved.name}\"" to {
                    saved.starred = true; siteStore.update(saved); showHud("Starred")
                }
                saved != null -> items += "Options for \"${saved.name}\"" to { sitesUi.showSiteActions(saved.id, returnToList = false) }
            }
        }
        items += "All sites…" to { sitesUi.showList() }
        items += "Add a site…" to { sitesUi.showAdd() }
        items += "Open URL…" to { promptUrl() }
        if (onPage) {
            items += "Reload" to { webView.reload() }
            if (webView.canGoForward()) items += "Forward" to { webView.goForward() }
            items += "Zoom in" to { webView.zoomIn() }
            items += "Zoom out" to { webView.zoomOut() }
            items += (if (isDesktop()) "Use mobile site" else "Request desktop site") to {
                prefs.edit().putBoolean(KEY_DESKTOP, !isDesktop()).apply()
                applyUserAgent(); webView.reload()
            }
        }
        if (!onPage) {
            items += (if (mode == Mode.CURSOR) "Remote on sites: Cursor (switch to Selection)"
            else "Remote on sites: ${mode.label} (switch to Cursor)") to { toggleCursorSelection() }
        }
        items += (if (mode == Mode.PASSTHROUGH) "Exit Pass-through mode" else "Switch to Pass-through mode") to {
            setMode(if (mode == Mode.PASSTHROUGH) Mode.FOCUS else Mode.PASSTHROUGH)
        }
        items += (if (!adBlocker.enabled) "Ad blocker: off"
            else if (onPage && !adsAllowedOnPage) "Ad blocker: on · ${adBlocker.blockedOnPage.get()} blocked here"
            else if (onPage) "Ad blocker: ads allowed on this site" else "Ad blocker: on") to { showAdBlockMenu() }
        items += "Clear cache & cookies" to {
            webView.clearCache(true)
            CookieManager.getInstance().removeAllCookies(null)
            WebStorage.getInstance().deleteAllData()
            showHud("Cleared")
        }
        items += "Exit" to { finish() }

        AlertDialog.Builder(this, R.style.DialogTheme)
            .setTitle("${getString(R.string.app_name)} · ${mode.label} mode")
            .setItems(items.map { it.first }.toTypedArray()) { _, which -> items[which].second() }
            .show()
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
        val container = FrameLayout(this).apply {
            val pad = (20 * density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        val dialog = AlertDialog.Builder(this, R.style.DialogTheme)
            .setTitle("Open URL")
            .setView(container)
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

    private val hideHud = Runnable { hud.visibility = View.GONE }

    private fun showHud(text: String) {
        hud.text = text
        hud.visibility = View.VISIBLE
        hud.bringToFront()
        handler.removeCallbacks(hideHud)
        handler.postDelayed(hideHud, 2000)
    }

    companion object {
        private const val KEY_MODE = "mode"
        private const val KEY_DESKTOP = "desktop"
        private const val ASSET_PREFIX = "file:///android_asset/"
        private const val LONG_PRESS_MS = 500L
        private const val CURSOR_HIDE_MS = 5000L
        private val ACCENT = 0xFFE50914.toInt()
    }
}
