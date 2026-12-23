package com.magicraft.tvshell

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/**
 * Built-in Media3/ExoPlayer view with a modern Google-TV-style controls overlay.
 */
@OptIn(UnstableApi::class)
class NativePlayerView(
    context: Context,
    private val onCloseRequested: () -> Unit,
    private val onToast: (String) -> Unit,
    private val onSwitchServerOnPage: () -> Unit = {}
) : FrameLayout(context) {

    private fun dp(v: Int) = PlayerUiHelper.dp(context, v)

    private val handler = Handler(Looper.getMainLooper())
    private val playerView: PlayerView
    private val loadingBar: ProgressBar
    private val quickSeekPill: TextView
    private val controlsOverlay: FrameLayout
    private val topBar: LinearLayout
    private val bottomBar: LinearLayout
    private val titleLabel: TextView
    private val subtitleLabel: TextView
    private val metaBadge: TextView
    private val timeText: TextView
    private val durationText: TextView
    private val seekBar: SeekBar
    private val rwBtn: PlayerUiHelper.ActionPill
    private val playPauseBtn: PlayerUiHelper.ActionPill
    private val ffBtn: PlayerUiHelper.ActionPill
    private val subtitleBtn: PlayerUiHelper.ActionPill
    private val settingsBtn: PlayerUiHelper.ActionPill

    private var player: ExoPlayer? = null
    private var availableStreams: List<StreamSniffer.Stream> = emptyList()
    private val failedStreamUrls = mutableSetOf<String>()
    private val readyStreamUrls = mutableSetOf<String>()
    private var currentStream: StreamSniffer.Stream? = null
    private var currentPageUrl: String = ""
    private var pendingStartPositionMs = 0L
    private var controlsVisible = true
    private var userDragging = false
    private var playbackSpeed = 1.0f
    private var fitMode = FIT_MODE_FIT
    private var uiScale = 1.0f
    private var solidControlBg = false
    private var subSizePct = 100
    private var subColorHex = Color.WHITE
    private var subBgMode = SUB_BG_SHADOW
    private var subBottomPct = 0
    private var sleepEndTimeMs = 0L
    private var lastSavedAtMs = 0L
    private var appliedDefaultsForStream = false

    private val shellPrefs by lazy { context.getSharedPreferences("shell", Context.MODE_PRIVATE) }
    private val historyStore by lazy { PlaybackHistoryStore(context) }

    private val hideControlsRunnable = Runnable { setControlsVisible(false) }
    private val hideQuickSeekRunnable = Runnable { quickSeekPill.visibility = View.GONE }
    private val sleepTimerRunnable = Runnable {
        sleepEndTimeMs = 0L
        player?.pause()
        updatePlayPauseLabel()
        updateMetaBadge()
        setControlsVisible(true)
        onToast("Sleep timer ended — playback paused")
    }
    private val progressRunnable = object : Runnable {
        override fun run() {
            updateProgress()
            maybeSaveProgress()
            if (player != null) handler.postDelayed(this, 500L)
        }
    }

    init {
        setBackgroundColor(Color.BLACK)
        isFocusable = true
        isClickable = true

        playerView = PlayerView(context).apply {
            useController = false
            keepScreenOn = true
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        addView(playerView, LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))

        loadingBar = ProgressBar(context).apply {
            isIndeterminate = true
            visibility = View.GONE
        }
        addView(loadingBar, LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER
        ))

        quickSeekPill = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(22), dp(12), dp(22), dp(12))
            background = GradientDrawable().apply {
                setColor(0xCC111111.toInt())
                cornerRadius = dp(28).toFloat()
            }
            visibility = View.GONE
        }
        addView(quickSeekPill, LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL
        ))

        // Full-screen scrim overlay
        controlsOverlay = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
        }

        // Top bar (gradient or solid)
        topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = PlayerUiHelper.topScrim()
            setPadding(dp(48), dp(28), dp(48), dp(48))
            clipChildren = false
            clipToPadding = false
        }
        val titleBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        titleLabel = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            setShadowLayer(4f, 0f, 1f, Color.BLACK)
        }
        subtitleLabel = TextView(context).apply {
            setTextColor(0xFFCCCCCC.toInt())
            textSize = 14f
            setShadowLayer(4f, 0f, 1f, Color.BLACK)
            visibility = View.GONE
        }
        titleBox.addView(titleLabel)
        titleBox.addView(subtitleLabel)
        metaBadge = TextView(context).apply {
            setTextColor(0xFFCCCCCC.toInt())
            textSize = 14f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.END
        }
        topBar.addView(titleBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        topBar.addView(metaBadge, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        controlsOverlay.addView(topBar, LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP
        ))

        // Bottom bar (gradient or solid)
        bottomBar = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = PlayerUiHelper.bottomScrim()
            setPadding(dp(48), dp(56), dp(48), dp(32))
            clipChildren = false
            clipToPadding = false
        }

        val seekRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        timeText = timeLabel("0:00")
        durationText = timeLabel("0:00")
        seekBar = SeekBar(context).apply {
            max = 1000
            isFocusable = true
            PlayerUiHelper.styleSeekBar(this, context)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    val dur = player?.duration ?: 0L
                    if (fromUser && dur > 0) timeText.text = PlayerUiHelper.formatTime((progress / 1000.0) * dur)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {
                    userDragging = true
                    handler.removeCallbacks(hideControlsRunnable)
                }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    userDragging = false
                    val p = player ?: return
                    if (p.duration > 0) p.seekTo(((progress / 1000.0) * p.duration).toLong())
                    scheduleAutoHide()
                }
            })
            setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN) {
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> { seekBy(-scrubStepMs(event.repeatCount)); true }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> { seekBy(scrubStepMs(event.repeatCount)); true }
                        KeyEvent.KEYCODE_DPAD_UP -> { setControlsVisible(false); true }
                        else -> false
                    }
                } else false
            }
        }
        seekRow.addView(timeText)
        seekRow.addView(seekBar, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = dp(16); rightMargin = dp(16)
        })
        seekRow.addView(durationText)
        bottomBar.addView(seekRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(18) })

        // Split row: Transport on left, Utility actions on right
        val actionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        rwBtn = PlayerUiHelper.ActionPill(context, R.drawable.ic_replay_10, "") { seekBy(-10_000) }
        playPauseBtn = PlayerUiHelper.ActionPill(context, R.drawable.ic_pause, "", primary = true) { togglePlayPause() }
        ffBtn = PlayerUiHelper.ActionPill(context, R.drawable.ic_forward_10, "") { seekBy(10_000) }

        subtitleBtn = PlayerUiHelper.ActionPill(context, R.drawable.ic_subtitles, "") {
            showAudioSubtitlesPanel()
        }.apply { visibility = View.GONE }
        settingsBtn = PlayerUiHelper.ActionPill(context, R.drawable.ic_settings, "") {
            showSettingsDialog()
        }

        val gap = dp(10)
        listOf(rwBtn, playPauseBtn, ffBtn).forEachIndexed { i, b ->
            actionRow.addView(b, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { if (i > 0) leftMargin = gap })
        }
        actionRow.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        listOf(subtitleBtn, settingsBtn).forEachIndexed { i, b ->
            actionRow.addView(b, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { if (i > 0) leftMargin = gap })
        }

        bottomBar.addView(actionRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        controlsOverlay.addView(bottomBar, LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM
        ))

        addView(controlsOverlay, LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))

        loadPlayerPrefs()
        applyChromeStyle()
        applyFitMode()
        applySubtitleStyle()
    }

    private fun loadPlayerPrefs() {
        fitMode = shellPrefs.getInt(PREF_PLAYER_FIT, FIT_MODE_FIT)
        uiScale = shellPrefs.getFloat(PREF_PLAYER_UI_SCALE, 1.0f).coerceIn(0.85f, 1.5f)
        solidControlBg = shellPrefs.getBoolean(PREF_PLAYER_SOLID_BG, false)
        subSizePct = shellPrefs.getInt(PREF_SUB_SIZE, 100).coerceIn(75, 200)
        subColorHex = shellPrefs.getInt(PREF_SUB_COLOR, Color.WHITE)
        subBgMode = shellPrefs.getInt(PREF_SUB_BG, SUB_BG_SHADOW)
        subBottomPct = shellPrefs.getInt(PREF_SUB_POS, 0).coerceIn(0, 25)
    }

    private fun applyChromeStyle() {
        val s = uiScale
        topBar.background = if (solidControlBg) PlayerUiHelper.solidTopBar() else PlayerUiHelper.topScrim()
        bottomBar.background = if (solidControlBg) PlayerUiHelper.solidBottomBar() else PlayerUiHelper.bottomScrim()
        val topBottomPad = if (solidControlBg) dp((18 * s).toInt()) else dp((48 * s).toInt())
        val botTopPad = if (solidControlBg) dp((18 * s).toInt()) else dp((56 * s).toInt())
        topBar.setPadding(dp((48 * s).toInt()), dp((24 * s).toInt()), dp((48 * s).toInt()), topBottomPad)
        bottomBar.setPadding(dp((48 * s).toInt()), botTopPad, dp((48 * s).toInt()), dp((28 * s).toInt()))
        titleLabel.textSize = 19f * s
        subtitleLabel.textSize = 14f * s
        metaBadge.textSize = 14f * s
        timeText.textSize = 14f * s
        durationText.textSize = 14f * s
        listOf(rwBtn, playPauseBtn, ffBtn, subtitleBtn, settingsBtn).forEach { btn ->
            btn.setScale(s)
        }
    }

    private fun applyFitMode() {
        playerView.resizeMode = when (fitMode) {
            FIT_MODE_FILL -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            FIT_MODE_STRETCH -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
    }

    private fun applySubtitleStyle() {
        val sv = playerView.subtitleView ?: return
        sv.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * (subSizePct / 100f))
        sv.setBottomPaddingFraction(0.08f + (subBottomPct / 100f))
        val (bgColor, edgeType, edgeColor) = when (subBgMode) {
            SUB_BG_BOX -> Triple(0xCC000000.toInt(), CaptionStyleCompat.EDGE_TYPE_NONE, Color.TRANSPARENT)
            SUB_BG_OUTLINE -> Triple(Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK)
            else -> Triple(Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW, Color.BLACK)
        }
        sv.setStyle(CaptionStyleCompat(
            subColorHex,
            bgColor,
            Color.TRANSPARENT,
            edgeType,
            edgeColor,
            Typeface.DEFAULT_BOLD
        ))
    }

    private fun historyKey(): String = currentPageUrl.ifBlank { currentStream?.url.orEmpty() }

    fun savedPositionMs(pageUrl: String, streamUrl: String): Long {
        val byPage = if (pageUrl.isNotBlank()) historyStore.getPositionMs(pageUrl) else 0L
        return if (byPage > 0L) byPage else historyStore.getPositionMs(streamUrl)
    }

    private fun maybeSaveProgress(force: Boolean = false) {
        val p = player ?: return
        val key = historyKey()
        if (key.isBlank()) return
        val now = System.currentTimeMillis()
        if (!force && (!p.isPlaying || now - lastSavedAtMs < 5_000L)) return
        lastSavedAtMs = now
        historyStore.savePosition(key, p.currentPosition.coerceAtLeast(0L), p.duration.coerceAtLeast(0L))
    }

    private var currentTitle: String = ""
    private var currentSubtitle: String = ""

    fun play(
        stream: StreamSniffer.Stream,
        allStreams: List<StreamSniffer.Stream>,
        startPositionMs: Long = 0L,
        recentUrls: List<String> = emptyList(),
        pageTitle: String = "",
        pageSubtitle: String = "",
        pageUrl: String = ""
    ) {
        availableStreams = allStreams
        if (currentStream == null || allStreams.none { it.url == currentStream?.url }) {
            failedStreamUrls.clear()
            readyStreamUrls.clear()
        }
        currentStream = stream
        currentPageUrl = pageUrl
        lastSavedAtMs = 0L
        pendingStartPositionMs = startPositionMs
        appliedDefaultsForStream = false
        currentTitle = pageTitle.ifBlank { stream.label }
        currentSubtitle = pageSubtitle
        subtitleBtn.visibility = View.GONE
        titleLabel.text = currentTitle
        subtitleLabel.text = currentSubtitle
        subtitleLabel.visibility = if (currentSubtitle.isNotBlank()) View.VISIBLE else View.GONE

        releasePlayer()

        val headers = stream.headers.toMutableMap()
        runCatching { CookieManager.getInstance().getCookie(stream.url) }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?.let { headers["Cookie"] = it }

        val userAgent = headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value
            ?: "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120.0.0.0 Safari/537.36"

        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(userAgent)
            .setAllowCrossProtocolRedirects(true)
            .setDefaultRequestProperties(headers)

        val exo = ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
            .build()

        exo.setPlaybackSpeed(playbackSpeed)
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                loadingBar.visibility = if (playbackState == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
                if (playbackState == Player.STATE_READY) {
                    currentStream?.url?.let {
                        readyStreamUrls.add(it)
                        failedStreamUrls.remove(it)
                    }
                }
                if (playbackState == Player.STATE_READY && pendingStartPositionMs > 0L) {
                    val target = pendingStartPositionMs
                    pendingStartPositionMs = 0L
                    if (exo.currentPosition < 1000L && (exo.duration <= 0L || target < exo.duration - 500L)) {
                        exo.seekTo(target)
                    }
                }
                if (playbackState == Player.STATE_ENDED) {
                    historyStore.remove(historyKey())
                }
                updatePlayPauseLabel()
                updateProgress()
                scheduleAutoHide()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!isPlaying) maybeSaveProgress(force = true)
                updatePlayPauseLabel()
                scheduleAutoHide()
            }

            override fun onTracksChanged(tracks: Tracks) {
                updateTracksButton(tracks)
                applyPreferredDefaults(tracks)
            }

            override fun onPlayerError(error: PlaybackException) {
                loadingBar.visibility = View.GONE
                val failed = currentStream
                val resumePos = player?.currentPosition?.coerceAtLeast(0L) ?: 0L
                if (failed != null) {
                    failedStreamUrls.add(failed.url)
                    readyStreamUrls.remove(failed.url)
                    val fallback = availableStreams.firstOrNull { it.url !in failedStreamUrls }
                    if (fallback != null) {
                        onToast("Stream failed — switching source…")
                        play(
                            fallback,
                            availableStreams,
                            startPositionMs = resumePos,
                            pageTitle = currentTitle,
                            pageSubtitle = currentSubtitle,
                            pageUrl = currentPageUrl
                        )
                        return
                    }
                }
                setControlsVisible(true)
                onToast("Playback error: ${error.errorCodeName}")
            }
        })

        player = exo
        playerView.player = exo
        exo.setMediaItem(MediaItem.fromUri(stream.url), startPositionMs)
        exo.prepare()
        exo.playWhenReady = true

        setControlsVisible(true)
        handler.removeCallbacks(progressRunnable)
        handler.post(progressRunnable)

        if (startPositionMs <= 0L && stream.isManifest && recentUrls.isNotEmpty()) {
            resolveHlsPositionAsync(stream, headers, recentUrls)
        }
    }

    private fun resolveHlsPositionAsync(
        stream: StreamSniffer.Stream,
        headers: Map<String, String>,
        recentUrls: List<String>
    ) {
        Thread {
            val resolvedMs = resolveHlsStartMs(stream.url, headers, recentUrls)
            android.util.Log.d("TVShell", "HLS resume resolvedMs=$resolvedMs for ${stream.url} (recent=${recentUrls.size})")
            if (resolvedMs <= 1000L) return@Thread
            handler.post {
                val p = player ?: return@post
                if (currentStream?.url != stream.url) return@post
                if (p.playbackState == Player.STATE_READY) {
                    if (resolvedMs > p.currentPosition + 3000L && (p.duration <= 0L || resolvedMs < p.duration - 500L)) {
                        p.seekTo(resolvedMs)
                    }
                } else {
                    pendingStartPositionMs = resolvedMs
                }
            }
        }.start()
    }

    private fun resolveHlsStartMs(manifestUrl: String, headers: Map<String, String>, recentUrls: List<String>): Long {
        val text = fetchText(manifestUrl, headers) ?: return 0L
        if (text.contains("#EXT-X-STREAM-INF")) {
            val variants = text.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .mapNotNull { runCatching { URI(manifestUrl).resolve(it).toString() }.getOrNull() }
                .toList()
            for (v in variants) {
                val vText = fetchText(v, headers) ?: continue
                val ms = matchSegmentTimeMs(v, vText, recentUrls)
                if (ms > 0L) return ms
            }
            return 0L
        }
        return matchSegmentTimeMs(manifestUrl, text, recentUrls)
    }

    private fun matchSegmentTimeMs(playlistUrl: String, text: String, recentUrls: List<String>): Long {
        val segments = mutableListOf<Pair<String, Double>>()
        var elapsedSec = 0.0
        var nextDur = 0.0
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXTINF:", ignoreCase = true)) {
                nextDur = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                continue
            }
            if (line.startsWith("#")) continue
            val resolved = runCatching { URI(playlistUrl).resolve(line).toString() }.getOrNull() ?: line
            segments.add(resolved to elapsedSec)
            elapsedSec += nextDur
            nextDur = 0.0
        }
        if (segments.isEmpty()) return 0L

        for (recent in recentUrls.asReversed()) {
            val exact = segments.firstOrNull { it.first == recent }
            if (exact != null) return ((exact.second - 2.0).coerceAtLeast(0.0) * 1000.0).toLong()
        }
        for (recent in recentUrls.asReversed()) {
            val targetPath = recent.substringBefore('?')
            val targetFile = targetPath.substringAfterLast('/')
            for ((resolved, segStartSec) in segments) {
                val segPath = resolved.substringBefore('?')
                val segFile = segPath.substringAfterLast('/')
                if (segPath == targetPath || (targetFile.length > 3 && segFile == targetFile)) {
                    return ((segStartSec - 2.0).coerceAtLeast(0.0) * 1000.0).toLong()
                }
            }
        }
        return 0L
    }

    private fun fetchText(url: String, headers: Map<String, String>): String? = runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5000
            readTimeout = 5000
            instanceFollowRedirects = true
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
            if (headers.keys.none { it.equals("Cookie", true) }) {
                runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?.let { setRequestProperty("Cookie", it) }
            }
        }
        try {
            val code = conn.responseCode
            if (code in 200..299) conn.inputStream.bufferedReader().use { it.readText() }
            else {
                android.util.Log.w("TVShell", "fetchText HTTP $code for $url")
                null
            }
        } finally {
            conn.disconnect()
        }
    }.onFailure {
        android.util.Log.w("TVShell", "fetchText failed for $url: ${it.message}")
    }.getOrNull()

    fun currentPositionSeconds(): Double {
        val pos = player?.currentPosition ?: 0L
        return if (pos > 0L) pos / 1000.0 else 0.0
    }

    fun release() {
        maybeSaveProgress(force = true)
        handler.removeCallbacks(hideControlsRunnable)
        handler.removeCallbacks(hideQuickSeekRunnable)
        handler.removeCallbacks(progressRunnable)
        handler.removeCallbacks(sleepTimerRunnable)
        sleepEndTimeMs = 0L
        releasePlayer()
    }

    private fun releasePlayer() {
        playerView.player = null
        player?.release()
        player = null
    }

    fun handleKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        val code = event.keyCode
        when (code) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE -> {
                togglePlayPause(); setControlsVisible(true); return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                player?.play(); setControlsVisible(true); return true
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                player?.pause(); setControlsVisible(true); return true
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                val step = scrubStepMs(event.repeatCount)
                seekBy(step)
                if (!controlsVisible) showQuickSeek(forward = true, stepMs = step)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                val step = scrubStepMs(event.repeatCount)
                seekBy(-step)
                if (!controlsVisible) showQuickSeek(forward = false, stepMs = step)
                return true
            }
        }

        if (!controlsVisible) {
            when (code) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    togglePlayPause(); setControlsVisible(true); return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    val step = scrubStepMs(event.repeatCount)
                    seekBy(-step)
                    showQuickSeek(forward = false, stepMs = step)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    val step = scrubStepMs(event.repeatCount)
                    seekBy(step)
                    showQuickSeek(forward = true, stepMs = step)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    setControlsVisible(true); return true
                }
            }
        } else {
            scheduleAutoHide()
        }
        return false
    }

    private fun scrubStepMs(repeatCount: Int): Long = when {
        repeatCount >= 10 -> 60_000L
        repeatCount >= 4 -> 30_000L
        else -> 10_000L
    }

    private fun showQuickSeek(forward: Boolean, stepMs: Long) {
        val sec = (stepMs / 1000L).toInt()
        quickSeekPill.text = if (forward) "+${sec}s ↻" else "↺ −${sec}s"
        val lp = quickSeekPill.layoutParams as LayoutParams
        lp.gravity = Gravity.CENTER_VERTICAL or if (forward) Gravity.END else Gravity.START
        lp.leftMargin = if (forward) 0 else dp(56)
        lp.rightMargin = if (forward) dp(56) else 0
        quickSeekPill.layoutParams = lp
        quickSeekPill.visibility = View.VISIBLE
        handler.removeCallbacks(hideQuickSeekRunnable)
        handler.postDelayed(hideQuickSeekRunnable, 900L)
    }

    private fun setControlsVisible(visible: Boolean) {
        controlsVisible = visible
        controlsOverlay.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) {
            quickSeekPill.visibility = View.GONE
            playPauseBtn.post { playPauseBtn.requestFocus() }
            scheduleAutoHide()
        } else {
            handler.removeCallbacks(hideControlsRunnable)
            requestFocus()
        }
    }

    private fun scheduleAutoHide() {
        handler.removeCallbacks(hideControlsRunnable)
        if (controlsVisible && player?.isPlaying == true) {
            handler.postDelayed(hideControlsRunnable, 4000L)
        }
    }

    private fun togglePlayPause() {
        val p = player ?: return
        if (p.isPlaying) p.pause() else p.play()
        updatePlayPauseLabel()
        scheduleAutoHide()
    }

    private fun seekBy(deltaMs: Long) {
        val p = player ?: return
        val dur = p.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
        p.seekTo((p.currentPosition + deltaMs).coerceIn(0L, dur))
        updateProgress()
        if (controlsVisible) scheduleAutoHide()
    }

    private fun applyPreferredDefaults(tracks: Tracks) {
        if (appliedDefaultsForStream || tracks.groups.isEmpty()) return
        val p = player ?: return
        appliedDefaultsForStream = true

        val prefLang = shellPrefs.getString(PREF_AUDIO_LANG, "hi") ?: "hi"
        val prefHeight = shellPrefs.getInt(PREF_VIDEO_QUALITY, 1080)
        val builder = p.trackSelectionParameters.buildUpon()
        val applied = mutableListOf<String>()

        if (prefLang.isNotBlank()) {
            val langTokens = when (prefLang.lowercase()) {
                "hi" -> listOf("hi", "hin", "hindi")
                "en" -> listOf("en", "eng", "english")
                else -> listOf(prefLang.lowercase())
            }
            outer@ for (group in tracks.groups) {
                if (group.type != C.TRACK_TYPE_AUDIO) continue
                for (i in 0 until group.length) {
                    val fmt = group.getTrackFormat(i)
                    val code = fmt.language?.lowercase().orEmpty()
                    val label = fmt.label?.lowercase().orEmpty()
                    if (langTokens.any { code == it || code.startsWith("$it-") || label.contains(it) }) {
                        if (!group.isTrackSelected(i)) {
                            builder.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                        }
                        applied += fmt.label?.takeIf { it.isNotBlank() } ?: if (prefLang == "hi") "Hindi" else prefLang.uppercase()
                        break@outer
                    }
                }
            }
        }

        if (prefHeight > 0) {
            outerQ@ for (group in tracks.groups) {
                if (group.type != C.TRACK_TYPE_VIDEO) continue
                for (i in 0 until group.length) {
                    val fmt = group.getTrackFormat(i)
                    if (fmt.height == prefHeight) {
                        builder.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                        applied += "${prefHeight}p"
                        break@outerQ
                    }
                }
            }
        }

        if (applied.isNotEmpty()) {
            p.trackSelectionParameters = builder.build()
            onToast("Applied defaults: ${applied.joinToString(" · ")}")
        }
    }

    private fun updateTracksButton(tracks: Tracks) {
        val hasAudio = tracks.groups.count { it.type == C.TRACK_TYPE_AUDIO } > 1
        val hasMultiVideo = tracks.groups.any { it.type == C.TRACK_TYPE_VIDEO && it.length > 1 }
        val hasText = tracks.groups.any { it.type == C.TRACK_TYPE_TEXT }
        subtitleBtn.visibility = if (hasText || hasAudio || hasMultiVideo) View.VISIBLE else View.GONE
    }

    private fun activeQualityLabel(): String {
        val p = player ?: return "Auto"
        val override = p.trackSelectionParameters.overrides.values.firstOrNull { it.type == C.TRACK_TYPE_VIDEO }
        if (override != null) {
            val idx = override.trackIndices.firstOrNull() ?: 0
            val h = runCatching { override.mediaTrackGroup.getFormat(idx).height }.getOrDefault(0)
            return if (h > 0) "${h}p" else "Custom"
        }
        return "Auto"
    }

    private fun activeTrackLabel(trackType: Int, fallback: String): String {
        val p = player ?: return fallback
        if (trackType == C.TRACK_TYPE_TEXT && p.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)) {
            return "Off"
        }
        val override = p.trackSelectionParameters.overrides.values.firstOrNull { it.type == trackType }
        if (override != null) {
            val idx = override.trackIndices.firstOrNull() ?: 0
            val fmt = runCatching { override.mediaTrackGroup.getFormat(idx) }.getOrNull()
            if (fmt != null) {
                return listOfNotNull(
                    fmt.label?.takeIf { it.isNotBlank() },
                    fmt.language?.takeIf { it.isNotBlank() && it != "und" }?.uppercase()
                ).distinct().joinToString(" · ").ifEmpty { fallback }
            }
        }
        for (g in p.currentTracks.groups) {
            if (g.type != trackType) continue
            for (i in 0 until g.length) {
                if (g.isTrackSelected(i)) {
                    val fmt = g.getTrackFormat(i)
                    return listOfNotNull(
                        fmt.label?.takeIf { it.isNotBlank() },
                        fmt.language?.takeIf { it.isNotBlank() && it != "und" }?.uppercase()
                    ).distinct().joinToString(" · ").ifEmpty { fallback }
                }
            }
        }
        return fallback
    }

    private fun hasTrackType(trackType: Int): Boolean =
        player?.currentTracks?.groups?.any { it.type == trackType } == true

    private fun subtitlesEnabled(): Boolean {
        val p = player ?: return false
        if (!hasTrackType(C.TRACK_TYPE_TEXT) ||
            p.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
        ) return false
        return activeTrackLabel(C.TRACK_TYPE_TEXT, "Off") != "Off"
    }

    private fun streamHost(stream: StreamSniffer.Stream): String {
        val host = runCatching { android.net.Uri.parse(stream.url).host.orEmpty() }.getOrDefault("")
        return host.removePrefix("www.").ifBlank { "Default" }
    }

    private fun serverGroups(): List<Pair<String, List<StreamSniffer.Stream>>> {
        if (availableStreams.isEmpty()) return emptyList()
        return availableStreams.groupBy { streamHost(it) }.entries.map { it.key to it.value }
    }

    private fun activeServerName(): String =
        currentStream?.let { streamHost(it) } ?: "Default"

    private fun activeSourceLabel(): String =
        currentStream?.label?.take(24) ?: "Default"

    /** Mirrors a modern 2x2 Settings Hub: Quality, Server, Subtitles, Audio + quick rows below. */
    private fun showSettingsDialog() {
        val p = player
        val hasMultiVideo = p?.currentTracks?.groups?.any { it.type == C.TRACK_TYPE_VIDEO && it.length > 1 } == true
        val hasAudio = p?.currentTracks?.groups?.count { it.type == C.TRACK_TYPE_AUDIO }?.let { it > 1 } == true
        val hasText = hasTrackType(C.TRACK_TYPE_TEXT)
        val servers = serverGroups()
        val hasMultiServers = servers.size > 1
        val sleepName = sleepRemainingMinutes()?.let { "${it}m" } ?: "Off"
        val subsOn = subtitlesEnabled()

        val (glassPanel, dlg) = GlassDialog.panel(context, "Settings", activeSourceLabel())

        fun tile(label: String, value: String, enabled: Boolean, onClick: () -> Unit): LinearLayout {
            return LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(9), dp(16), dp(9))
                isFocusable = enabled
                isClickable = enabled
                alpha = if (enabled) 1f else 0.45f
                val titleTv = TextView(context).apply {
                    text = label
                    textSize = 12f
                    setTextColor(0xFFAAAAAA.toInt())
                }
                val valTv = TextView(context).apply {
                    text = value
                    textSize = 15f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.WHITE)
                    maxLines = 1
                }
                addView(titleTv)
                addView(valTv, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(2) })
                fun applyVisual(focused: Boolean) {
                    titleTv.setTextColor(if (focused) 0xFF444444.toInt() else 0xFFAAAAAA.toInt())
                    valTv.setTextColor(if (focused) 0xFF111111.toInt() else Color.WHITE)
                    background = GradientDrawable().apply {
                        cornerRadius = dp(12).toFloat()
                        setColor(if (focused) Color.WHITE else 0x26FFFFFF)
                    }
                }
                applyVisual(false)
                setOnFocusChangeListener { _, f -> applyVisual(f) }
                if (enabled) setOnClickListener { dlg.dismiss(); onClick() }
            }
        }

        val row1 = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        row1.addView(tile("Quality", activeQualityLabel(), hasMultiVideo) {
            showAudioSubtitlesPanel(onBack = { showSettingsDialog() })
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
        val serverTileValue = if (hasMultiServers) {
            activeServerName().substringBefore('.')
        } else {
            "${activeServerName().substringBefore('.')} · Switch"
        }
        row1.addView(tile("Server", serverTileValue, true) {
            if (hasMultiServers) {
                showServerPicker(onBack = { showSettingsDialog() })
            } else {
                maybeSaveProgress(force = true)
                onSwitchServerOnPage()
            }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val row2 = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        row2.addView(tile("Subtitles", if (hasText) activeTrackLabel(C.TRACK_TYPE_TEXT, "Off") else "None", hasText) {
            showAudioSubtitlesPanel(onBack = { showSettingsDialog() })
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
        row2.addView(tile("Audio", activeTrackLabel(C.TRACK_TYPE_AUDIO, "Default"), hasAudio) {
            showAudioSubtitlesPanel(onBack = { showSettingsDialog() })
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        glassPanel.addView(row1, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(4) })
        glassPanel.addView(row2, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6); bottomMargin = dp(6) })

        fun menuRow(label: String, value: String, onClick: () -> Unit): LinearLayout {
            return LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(8), dp(14), dp(8))
                isFocusable = true
                isClickable = true
                val lblTv = TextView(context).apply {
                    text = label
                    textSize = 14.5f
                    setTextColor(Color.WHITE)
                }
                val valTv = TextView(context).apply {
                    text = value
                    textSize = 13.5f
                    setTextColor(0xFFBBBBBB.toInt())
                }
                addView(lblTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(valTv)
                fun applyVisual(focused: Boolean) {
                    lblTv.setTextColor(if (focused) 0xFF111111.toInt() else Color.WHITE)
                    valTv.setTextColor(if (focused) 0xFF333333.toInt() else 0xFFBBBBBB.toInt())
                    background = GradientDrawable().apply {
                        cornerRadius = dp(10).toFloat()
                        setColor(if (focused) Color.WHITE else Color.TRANSPARENT)
                    }
                }
                applyVisual(false)
                setOnFocusChangeListener { _, f -> applyVisual(f) }
                setOnClickListener { onClick() }
            }
        }

        val speedTxt = "${playbackSpeed}x".replace(".0x", "x")
        val fitTxt = when (fitMode) { FIT_MODE_FILL -> "Fill"; FIT_MODE_STRETCH -> "Stretch"; else -> "Fit" }
        glassPanel.addView(menuRow("Source", "${activeSourceLabel()}  ›") {
            dlg.dismiss(); showStreamPicker(onBack = { showSettingsDialog() })
        })
        glassPanel.addView(menuRow("Playback", "$speedTxt · $fitTxt  ›") {
            dlg.dismiss(); showPlaybackSettingsDialog(onBack = { showSettingsDialog() })
        })
        glassPanel.addView(menuRow("Sleep timer", "$sleepName  ›") {
            dlg.dismiss(); showSleepTimerDialog(onBack = { showSettingsDialog() })
        })
        if (hasText) {
            glassPanel.addView(menuRow("Show subtitles", if (subsOn) "On" else "Off") {
                val nextDisabled = subsOn
                p?.trackSelectionParameters = p?.trackSelectionParameters?.buildUpon()
                    ?.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, nextDisabled)
                    ?.build() ?: return@menuRow
                dlg.dismiss()
                showSettingsDialog()
            })
        }
        glassPanel.addView(menuRow("Subtitle style", "${subSizePct}%  ›") {
            dlg.dismiss(); showSubtitleStyleDialog(onBack = { showSettingsDialog() })
        })

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(8), 0, 0)
        }
        btnRow.addView(GlassDialog.pillButton(context, "Done", primary = true) { dlg.dismiss() })
        glassPanel.addView(btnRow)
        dlg.show()
    }

    /** Combined 3-column Audio | Quality | Subtitles panel with Style shortcut. */
    private fun showAudioSubtitlesPanel(onBack: (() -> Unit)? = null) {
        val p = player ?: return
        val (glassPanel, dlg) = GlassDialog.panel(context, "Audio & Quality & Subtitles", "")

        data class ColEntry(val tv: TextView, val rawLabel: String, val isActive: () -> Boolean)
        val audioEntries = mutableListOf<ColEntry>()
        val qualityEntries = mutableListOf<ColEntry>()
        val subEntries = mutableListOf<ColEntry>()

        fun paintEntry(entry: ColEntry, focused: Boolean) {
            val active = entry.isActive()
            entry.tv.text = if (active) "✓  ${entry.rawLabel}" else entry.rawLabel
            entry.tv.typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            entry.tv.setTextColor(when {
                focused -> 0xFF111111.toInt()
                active -> PlayerUiHelper.ACCENT
                else -> Color.WHITE
            })
            entry.tv.background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(if (focused) Color.WHITE else Color.TRANSPARENT)
            }
        }

        fun refreshEntries(entries: List<ColEntry>) {
            entries.forEach { paintEntry(it, it.tv.hasFocus()) }
        }

        fun colItem(
            label: String,
            entries: MutableList<ColEntry>,
            isActive: () -> Boolean,
            onClick: () -> Unit
        ): TextView {
            val tv = TextView(context).apply {
                textSize = 13.5f
                setPadding(dp(10), dp(8), dp(10), dp(8))
                isFocusable = true
                isClickable = true
                maxLines = 1
            }
            val entry = ColEntry(tv, label, isActive)
            entries += entry
            paintEntry(entry, false)
            tv.setOnFocusChangeListener { _, f -> paintEntry(entry, f) }
            tv.setOnClickListener {
                onClick()
                refreshEntries(entries)
            }
            return tv
        }

        fun colHeader(text: String) = TextView(context).apply {
            this.text = text
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xFFAAAAAA.toInt())
            setPadding(dp(10), 0, 0, dp(6))
        }

        val headersRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(2), 0, dp(4))
        }
        headersRow.addView(colHeader("Audio"), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6) })
        headersRow.addView(View(context), LinearLayout.LayoutParams(dp(1), 1))
        headersRow.addView(colHeader("Quality"), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(6); rightMargin = dp(6) })
        headersRow.addView(View(context), LinearLayout.LayoutParams(dp(1), 1))
        headersRow.addView(colHeader("Subtitle"), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(6) })
        glassPanel.addView(headersRow)

        val cols = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(2), 0, dp(4))
        }

        val audioCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val audioGroups = p.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        if (audioGroups.isEmpty()) {
            audioCol.addView(TextView(context).apply {
                text = "Default"
                textSize = 13.5f
                setTextColor(0xFF777777.toInt())
                setPadding(dp(10), dp(8), dp(10), dp(8))
            })
        } else {
            audioGroups.forEach { group ->
                for (i in 0 until group.length) {
                    val fmt = group.getTrackFormat(i)
                    val label = listOfNotNull(
                        fmt.label?.takeIf { it.isNotBlank() },
                        fmt.language?.takeIf { it.isNotBlank() && it != "und" }?.uppercase()
                    ).distinct().joinToString(" · ").ifEmpty { "Audio ${i + 1}" }
                    audioCol.addView(colItem(label, audioEntries, isActive = {
                        val ov = p.trackSelectionParameters.overrides.values.firstOrNull { it.type == C.TRACK_TYPE_AUDIO }
                        if (ov != null) ov.mediaTrackGroup == group.mediaTrackGroup && i in ov.trackIndices
                        else group.isTrackSelected(i)
                    }) {
                        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                            .build()
                    })
                }
            }
        }

        val qualityCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        qualityCol.addView(colItem("Auto", qualityEntries, isActive = {
            p.trackSelectionParameters.overrides.values.none { it.type == C.TRACK_TYPE_VIDEO }
        }) {
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                .build()
        })
        val videoGroup = p.currentTracks.groups.firstOrNull { it.type == C.TRACK_TYPE_VIDEO && it.length > 1 }
        if (videoGroup != null) {
            // Deduplicate identical heights, keeping the highest bitrate rendition per height.
            val bestByHeight = linkedMapOf<Int, Int>()
            for (i in 0 until videoGroup.length) {
                val fmt = videoGroup.getTrackFormat(i)
                val key = if (fmt.height > 0) fmt.height else -(i + 1)
                val prevIdx = bestByHeight[key]
                if (prevIdx == null || fmt.bitrate > videoGroup.getTrackFormat(prevIdx).bitrate) {
                    bestByHeight[key] = i
                }
            }
            bestByHeight.entries.sortedByDescending { it.key }.forEach { (height, i) ->
                val label = if (height > 0) "${height}p" else "Q${i + 1}"
                qualityCol.addView(colItem(label, qualityEntries, isActive = {
                    val ov = p.trackSelectionParameters.overrides.values.firstOrNull { it.type == C.TRACK_TYPE_VIDEO }
                    ov != null && ov.mediaTrackGroup == videoGroup.mediaTrackGroup && i in ov.trackIndices
                }) {
                    p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                        .setOverrideForType(TrackSelectionOverride(videoGroup.mediaTrackGroup, i))
                        .build()
                })
            }
        }

        val subCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val textGroups = p.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        subCol.addView(colItem("Off", subEntries, isActive = {
            p.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT) || textGroups.isEmpty()
        }) {
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
        })
        textGroups.forEach { group ->
            for (i in 0 until group.length) {
                val fmt = group.getTrackFormat(i)
                val label = listOfNotNull(
                    fmt.label?.takeIf { it.isNotBlank() },
                    fmt.language?.takeIf { it.isNotBlank() && it != "und" }?.uppercase()
                ).distinct().joinToString(" · ").ifEmpty { "Subtitle ${i + 1}" }
                subCol.addView(colItem(label, subEntries, isActive = {
                    val disabled = p.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
                    if (disabled) return@colItem false
                    val ov = p.trackSelectionParameters.overrides.values.firstOrNull { it.type == C.TRACK_TYPE_TEXT }
                    if (ov != null) ov.mediaTrackGroup == group.mediaTrackGroup && i in ov.trackIndices
                    else group.isTrackSelected(i)
                }) {
                    p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                        .build()
                })
            }
        }

        fun scrollableCol(child: View) = android.widget.ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            isFillViewport = false
            addView(child, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        fun divider() = View(context).apply { setBackgroundColor(0x22FFFFFF) }
        val maxColHeight = (resources.displayMetrics.heightPixels * 0.56f).toInt()
        cols.addView(scrollableCol(audioCol), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { rightMargin = dp(6) })
        cols.addView(divider(), LinearLayout.LayoutParams(dp(1), ViewGroup.LayoutParams.MATCH_PARENT))
        cols.addView(scrollableCol(qualityCol), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { leftMargin = dp(6); rightMargin = dp(6) })
        cols.addView(divider(), LinearLayout.LayoutParams(dp(1), ViewGroup.LayoutParams.MATCH_PARENT))
        cols.addView(scrollableCol(subCol), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { leftMargin = dp(6) })
        glassPanel.addView(cols, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxColHeight))

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(10), 0, 0)
        }
        btnRow.addView(GlassDialog.pillButton(context, "Style ›") {
            dlg.dismiss()
            showSubtitleStyleDialog(onBack = { showAudioSubtitlesPanel(onBack) })
        })
        btnRow.addView(
            GlassDialog.pillButton(context, if (onBack != null) "Back" else "Done", primary = true) {
                dlg.dismiss(); onBack?.invoke()
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(10) }
        )
        glassPanel.addView(btnRow)
        dlg.show()
    }

    private fun showPlaybackSettingsDialog(onBack: (() -> Unit)? = null) {
        val speeds = floatArrayOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        val speedLabels = arrayOf("0.5x", "0.75x", "1x", "1.25x", "1.5x", "2x")
        val initialSpeedIdx = speeds.indices.minByOrNull { kotlin.math.abs(speeds[it] - playbackSpeed) } ?: 2

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(12), dp(24), dp(8))
        }

        val speedTitle = TextView(context).apply {
            text = "Speed: ${speedLabels[initialSpeedIdx]}"
            setTextColor(Color.WHITE)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
        }
        val speedSeek = SeekBar(context).apply {
            max = speeds.lastIndex
            progress = initialSpeedIdx
            isFocusable = true
            PlayerUiHelper.styleSeekBar(this, context)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    val idx = progress.coerceIn(0, speeds.lastIndex)
                    playbackSpeed = speeds[idx]
                    player?.setPlaybackSpeed(playbackSpeed)
                    speedTitle.text = "Speed: ${speedLabels[idx]}"
                    updateMetaBadge()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        val speedTicks = tickRow(speedLabels)

        val aspectLabels = arrayOf("Fit", "Fill", "Stretch")
        val aspectTitle = TextView(context).apply {
            text = "Picture Fit: ${aspectLabels[fitMode.coerceIn(0, 2)]}"
            setTextColor(Color.WHITE)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(16), 0, 0)
        }
        val aspectSeek = SeekBar(context).apply {
            max = aspectLabels.lastIndex
            progress = fitMode.coerceIn(0, 2)
            isFocusable = true
            PlayerUiHelper.styleSeekBar(this, context)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    fitMode = progress.coerceIn(0, 2)
                    shellPrefs.edit().putInt(PREF_PLAYER_FIT, fitMode).apply()
                    applyFitMode()
                    aspectTitle.text = "Picture Fit: ${aspectLabels[fitMode]}"
                    updateMetaBadge()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        val aspectTicks = tickRow(aspectLabels)

        val scales = floatArrayOf(0.85f, 1.0f, 1.25f, 1.5f)
        val scaleLabels = arrayOf("0.85x", "1x", "1.25x", "1.5x TV")
        val initScaleIdx = scales.indices.minByOrNull { kotlin.math.abs(scales[it] - uiScale) } ?: 1
        val scaleTitle = TextView(context).apply {
            text = "Control Size: ${scaleLabels[initScaleIdx]}"
            setTextColor(Color.WHITE)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(16), 0, 0)
        }
        val scaleSeek = SeekBar(context).apply {
            max = scales.lastIndex
            progress = initScaleIdx
            isFocusable = true
            PlayerUiHelper.styleSeekBar(this, context)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    val idx = progress.coerceIn(0, scales.lastIndex)
                    uiScale = scales[idx]
                    shellPrefs.edit().putFloat(PREF_PLAYER_UI_SCALE, uiScale).apply()
                    applyChromeStyle()
                    scaleTitle.text = "Control Size: ${scaleLabels[idx]}"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        val scaleTicks = tickRow(scaleLabels)

        container.addView(speedTitle)
        container.addView(speedSeek, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) })
        container.addView(speedTicks)

        container.addView(aspectTitle)
        container.addView(aspectSeek, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) })
        container.addView(aspectTicks)

        container.addView(scaleTitle)
        container.addView(scaleSeek, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) })
        container.addView(scaleTicks)

        val prefLang = shellPrefs.getString(PREF_AUDIO_LANG, "hi") ?: "hi"
        val prefQuality = shellPrefs.getInt(PREF_VIDEO_QUALITY, 1080)
        val langName = when (prefLang) { "hi" -> "Hindi"; "en" -> "English"; "" -> "Auto"; else -> prefLang.uppercase() }
        val qName = if (prefQuality > 0) "${prefQuality}p" else "Auto"
        val bgName = if (solidControlBg) "Solid" else "Gradient"

        val (glassPanel, dlg) = GlassDialog.panel(
            context,
            "Playback & Display",
            "Defaults: $langName · $qName  |  Bar: $bgName"
        )
        glassPanel.addView(container)

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(16), 0, 0)
        }
        btnRow.addView(GlassDialog.pillButton(context, "Bar: $bgName") {
            solidControlBg = !solidControlBg
            shellPrefs.edit().putBoolean(PREF_PLAYER_SOLID_BG, solidControlBg).apply()
            applyChromeStyle()
            dlg.dismiss()
            showPlaybackSettingsDialog(onBack)
        })
        btnRow.addView(
            GlassDialog.pillButton(context, "Defaults") {
                dlg.dismiss()
                showDefaultsDialog { showPlaybackSettingsDialog(onBack) }
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(10) }
        )
        btnRow.addView(
            GlassDialog.pillButton(context, if (onBack != null) "Back" else "Done", primary = true) {
                dlg.dismiss(); onBack?.invoke()
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(10) }
        )
        glassPanel.addView(btnRow)
        dlg.show()
    }

    private fun sleepRemainingMinutes(): Int? {
        if (sleepEndTimeMs <= 0L) return null
        val remMs = sleepEndTimeMs - System.currentTimeMillis()
        if (remMs <= 0L) return null
        return ((remMs + 59_999L) / 60_000L).toInt()
    }

    private fun showSleepTimerDialog(onBack: (() -> Unit)? = null) {
        val options = listOf(0, 15, 30, 45, 60, 90, 120)
        val activeMin = sleepRemainingMinutes()
        GlassDialog.choice(
            ctx = context,
            title = "Sleep Timer",
            options = options.map { min ->
                val label = if (min == 0) "Off" else "$min minutes"
                val isActive = if (min == 0) activeMin == null else false
                GlassDialog.Option(label, badge = if (isActive) "Active" else "", active = isActive)
            },
            negativeLabel = if (onBack != null) "Back" else "Cancel",
            onSelect = { which ->
                val min = options[which]
                handler.removeCallbacks(sleepTimerRunnable)
                if (min == 0) {
                    sleepEndTimeMs = 0L
                    onToast("Sleep timer off")
                } else {
                    val delayMs = min * 60_000L
                    sleepEndTimeMs = System.currentTimeMillis() + delayMs
                    handler.postDelayed(sleepTimerRunnable, delayMs)
                    onToast("Sleep timer set for $min min")
                }
                updateMetaBadge()
                onBack?.invoke()
            }
        )
    }

    private fun showSubtitleStyleDialog(onBack: (() -> Unit)? = null) {
        val sizes = listOf("75%" to 75, "100%" to 100, "125%" to 125, "150%" to 150, "200%" to 200)
        val colors = listOf(
            "White" to Color.WHITE,
            "Yellow" to 0xFFFFD54F.toInt(),
            "Cyan" to 0xFF4DD0E1.toInt(),
            "Green" to 0xFF81C784.toInt()
        )
        val bgs = listOf("Shadow" to SUB_BG_SHADOW, "Box" to SUB_BG_BOX, "Outline" to SUB_BG_OUTLINE)
        val positions = listOf("Default" to 0, "+10%" to 10, "+20%" to 20)

        var selSize = subSizePct
        var selColor = subColorHex
        var selBg = subBgMode
        var selPos = subBottomPct

        val (glassPanel, dlg) = GlassDialog.panel(context, "Subtitle Style", "Applies immediately")
        val rootBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }

        fun buildRow(titleText: String, items: List<Pair<String, Int>>, isSelected: (Int) -> Boolean, onPick: (Int) -> Unit) {
            rootBox.addView(TextView(context).apply {
                text = titleText
                setTextColor(Color.WHITE)
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(0, dp(10), 0, dp(6))
            })
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            val pills = mutableListOf<TextView>()
            fun refresh() {
                pills.forEachIndexed { idx, tv ->
                    val active = isSelected(items[idx].second)
                    val focused = tv.hasFocus()
                    tv.setTextColor(if (focused) 0xFF111111.toInt() else Color.WHITE)
                    tv.background = GradientDrawable().apply {
                        cornerRadius = dp(18).toFloat()
                        setColor(when {
                            focused -> Color.WHITE
                            active -> PlayerUiHelper.ACCENT
                            else -> 0x29FFFFFF
                        })
                    }
                }
            }
            items.forEachIndexed { idx, (label, value) ->
                val pill = TextView(context).apply {
                    text = label
                    textSize = 13f
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    isFocusable = true
                    isClickable = true
                    setPadding(dp(14), dp(8), dp(14), dp(8))
                    setOnClickListener {
                        onPick(value)
                        refresh()
                    }
                    setOnFocusChangeListener { _, _ -> refresh() }
                }
                pills += pill
                row.addView(pill, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { if (idx > 0) leftMargin = dp(8) })
            }
            refresh()
            rootBox.addView(row)
        }

        buildRow("Size", sizes, { it == selSize }) { selSize = it; subSizePct = it; applySubtitleStyle() }
        buildRow("Color", colors, { it == selColor }) { selColor = it; subColorHex = it; applySubtitleStyle() }
        buildRow("Background", bgs, { it == selBg }) { selBg = it; subBgMode = it; applySubtitleStyle() }
        buildRow("Raise Position", positions, { it == selPos }) { selPos = it; subBottomPct = it; applySubtitleStyle() }

        glassPanel.addView(rootBox)
        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(18), 0, 0)
        }
        btnRow.addView(GlassDialog.pillButton(context, if (onBack != null) "Back" else "Cancel") {
            loadPlayerPrefs()
            applySubtitleStyle()
            dlg.dismiss()
            onBack?.invoke()
        })
        btnRow.addView(
            GlassDialog.pillButton(context, "Save", primary = true) {
                shellPrefs.edit()
                    .putInt(PREF_SUB_SIZE, selSize)
                    .putInt(PREF_SUB_COLOR, selColor)
                    .putInt(PREF_SUB_BG, selBg)
                    .putInt(PREF_SUB_POS, selPos)
                    .apply()
                subSizePct = selSize; subColorHex = selColor; subBgMode = selBg; subBottomPct = selPos
                applySubtitleStyle()
                dlg.dismiss()
                onToast("Subtitle style saved")
                onBack?.invoke()
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(10) }
        )
        glassPanel.addView(btnRow)
        dlg.show()
    }

    fun showDefaultsDialog(onBack: (() -> Unit)? = null) {
        val langs = listOf("Auto" to "", "Hindi" to "hi", "English" to "en")
        val qualities = listOf("Auto" to 0, "1080p" to 1080, "720p" to 720)
        var selLang = shellPrefs.getString(PREF_AUDIO_LANG, "hi") ?: "hi"
        var selQuality = shellPrefs.getInt(PREF_VIDEO_QUALITY, 1080)

        val (glassPanel, dlg) = GlassDialog.panel(context, "Player Defaults", "Auto-selected when available")
        val rootBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }

        fun buildOptionRow(
            titleText: String,
            items: List<Pair<String, Any>>,
            isSelected: (Any) -> Boolean,
            onPick: (Any) -> Unit
        ) {
            rootBox.addView(TextView(context).apply {
                text = titleText
                setTextColor(Color.WHITE)
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(0, dp(10), 0, dp(8))
            })
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val pills = mutableListOf<TextView>()
            fun refreshRow() {
                pills.forEachIndexed { idx, tv ->
                    val active = isSelected(items[idx].second)
                    val focused = tv.hasFocus()
                    tv.setTextColor(if (focused) 0xFF111111.toInt() else Color.WHITE)
                    tv.background = android.graphics.drawable.GradientDrawable().apply {
                        cornerRadius = dp(20).toFloat()
                        setColor(when {
                            focused -> Color.WHITE
                            active -> PlayerUiHelper.ACCENT
                            else -> 0x29FFFFFF
                        })
                    }
                }
            }
            items.forEachIndexed { idx, (label, value) ->
                val pill = TextView(context).apply {
                    text = label
                    textSize = 14f
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    isFocusable = true
                    isClickable = true
                    setPadding(dp(18), dp(9), dp(18), dp(9))
                    setOnClickListener {
                        onPick(value)
                        refreshRow()
                    }
                    setOnFocusChangeListener { _, _ -> refreshRow() }
                }
                pills += pill
                row.addView(pill, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { if (idx > 0) leftMargin = dp(10) })
            }
            refreshRow()
            rootBox.addView(row)
        }

        buildOptionRow(
            "Language",
            langs,
            isSelected = { it == selLang },
            onPick = { selLang = it as String }
        )
        buildOptionRow(
            "Quality",
            qualities,
            isSelected = { it == selQuality },
            onPick = { selQuality = it as Int }
        )

        glassPanel.addView(rootBox)
        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(20), 0, 0)
        }
        btnRow.addView(GlassDialog.pillButton(context, if (onBack != null) "Back" else "Cancel") {
            dlg.dismiss(); onBack?.invoke()
        })
        btnRow.addView(
            GlassDialog.pillButton(context, "Save", primary = true) {
                dlg.dismiss()
                shellPrefs.edit()
                    .putString(PREF_AUDIO_LANG, selLang)
                    .putInt(PREF_VIDEO_QUALITY, selQuality)
                    .apply()
                val lName = langs.firstOrNull { it.second == selLang }?.first ?: selLang
                val qName = qualities.firstOrNull { it.second == selQuality }?.first ?: "${selQuality}p"
                onToast("Defaults saved: $lName · $qName")
                onBack?.invoke()
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(10) }
        )
        glassPanel.addView(btnRow)
        dlg.show()
    }

    private fun tickRow(labels: Array<String>): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(dp(4), dp(2), dp(4), 0)
        labels.forEachIndexed { i, label ->
            addView(TextView(context).apply {
                text = label
                setTextColor(0xFFAAAAAA.toInt())
                textSize = 12f
                gravity = when (i) {
                    0 -> Gravity.START
                    labels.lastIndex -> Gravity.END
                    else -> Gravity.CENTER
                }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    private fun showTrackGroupPicker(trackType: Int, title: String) {
        val p = player ?: return
        val groups = p.currentTracks.groups.filter { it.type == trackType }
        if (groups.isEmpty()) return

        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        var checked = 0

        if (trackType == C.TRACK_TYPE_TEXT) {
            labels += "Off"
            val disabled = p.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
            if (disabled) checked = 0
            actions += {
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .build()
            }
        }

        groups.forEach { group ->
            for (i in 0 until group.length) {
                val fmt = group.getTrackFormat(i)
                val label = listOfNotNull(
                    fmt.label?.takeIf { it.isNotBlank() },
                    fmt.language?.takeIf { it.isNotBlank() && it != "und" }?.uppercase()
                ).distinct().joinToString(" · ").ifEmpty { "Track ${labels.size + 1}" }
                if (group.isTrackSelected(i)) checked = labels.size
                labels += label
                actions += {
                    p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(trackType, false)
                        .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                        .build()
                }
            }
        }

        GlassDialog.choice(
            ctx = context,
            title = title,
            options = labels.mapIndexed { idx, label ->
                GlassDialog.Option(label, badge = if (idx == checked) "Active" else "", active = idx == checked)
            },
            negativeLabel = "Cancel",
            onSelect = { which -> actions[which]() }
        )
    }

    private fun showVideoQualityPicker(onBack: (() -> Unit)? = null) {
        val p = player ?: return
        val group = p.currentTracks.groups.firstOrNull { it.type == C.TRACK_TYPE_VIDEO && it.length > 1 } ?: return
        val labels = mutableListOf("Auto")
        val actions = mutableListOf<() -> Unit>({
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                .build()
        })
        var checked = if (p.trackSelectionParameters.overrides.values.none { it.type == C.TRACK_TYPE_VIDEO }) 0 else -1

        for (i in 0 until group.length) {
            val fmt = group.getTrackFormat(i)
            val label = if (fmt.height > 0) "${fmt.height}p" else "Quality ${i + 1}"
            if (checked != 0 && group.isTrackSelected(i)) checked = labels.size
            labels += label
            actions += {
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                    .build()
            }
        }

        GlassDialog.choice(
            ctx = context,
            title = "Video quality",
            options = labels.mapIndexed { idx, label ->
                val active = idx == checked.coerceAtLeast(0)
                GlassDialog.Option(label, badge = if (active) "Active" else "", active = active)
            },
            negativeLabel = if (onBack != null) "Back" else "Cancel",
            onSelect = { which -> actions[which](); onBack?.invoke() }
        )
    }

    private fun showServerPicker(onBack: (() -> Unit)? = null) {
        val groups = serverGroups()
        if (groups.isEmpty()) return
        val activeHost = activeServerName()
        GlassDialog.choice(
            ctx = context,
            title = "Select server",
            options = groups.map { (host, list) ->
                val isCurrent = host == activeHost
                val allFailed = list.all { it.url in failedStreamUrls }
                val badge = when {
                    isCurrent -> "Active"
                    allFailed -> "Failed"
                    list.any { it.url in readyStreamUrls } -> "Ready"
                    else -> "${list.size}"
                }
                GlassDialog.Option(host, badge = badge, active = isCurrent)
            },
            negativeLabel = if (onBack != null) "Back" else "Cancel",
            onSelect = { which ->
                val (_, list) = groups[which]
                val target = list.firstOrNull { it.url !in failedStreamUrls } ?: list.first()
                val resumePos = player?.currentPosition?.coerceAtLeast(0L) ?: 0L
                play(
                    target,
                    availableStreams,
                    startPositionMs = resumePos,
                    pageTitle = currentTitle,
                    pageSubtitle = currentSubtitle,
                    pageUrl = currentPageUrl
                )
            }
        )
    }

    private fun showStreamPicker(onBack: (() -> Unit)? = null) {
        if (availableStreams.isEmpty()) return
        val selected = availableStreams.indexOfFirst { it.url == currentStream?.url }.coerceAtLeast(0)
        GlassDialog.choice(
            ctx = context,
            title = "Select video source",
            options = availableStreams.mapIndexed { idx, s ->
                val badge = when {
                    idx == selected -> "Active"
                    s.url in failedStreamUrls -> "Failed"
                    s.url in readyStreamUrls -> "Ready"
                    else -> ""
                }
                GlassDialog.Option(s.label, badge = badge, active = idx == selected)
            },
            negativeLabel = if (onBack != null) "Back" else "Cancel",
            onSelect = { which ->
                val resumePos = player?.currentPosition?.coerceAtLeast(0L) ?: 0L
                play(
                    availableStreams[which],
                    availableStreams,
                    startPositionMs = resumePos,
                    pageTitle = currentTitle,
                    pageSubtitle = currentSubtitle,
                    pageUrl = currentPageUrl
                )
            }
        )
    }

    private fun updatePlayPauseLabel() {
        val playing = player?.isPlaying == true
        playPauseBtn.update(
            if (playing) R.drawable.ic_pause else R.drawable.ic_play,
            ""
        )
    }

    private fun updateMetaBadge() {
        val p = player
        val parts = mutableListOf<String>()
        if (playbackSpeed != 1.0f) parts += "${playbackSpeed}x".replace(".0x", "x")
        if (fitMode == FIT_MODE_FILL) parts += "Fill"
        else if (fitMode == FIT_MODE_STRETCH) parts += "Stretch"
        sleepRemainingMinutes()?.let { parts += "Sleep ${it}m" }
        val dur = p?.duration?.takeIf { it > 0 } ?: 0L
        val pos = p?.currentPosition?.coerceAtLeast(0L) ?: 0L
        if (dur > pos) parts += "-${PlayerUiHelper.formatTime((dur - pos).toDouble())}"
        metaBadge.text = parts.joinToString("  ·  ")
    }

    private fun updateProgress() {
        val p = player ?: return
        val dur = p.duration.takeIf { it > 0 } ?: 0L
        val pos = p.currentPosition.coerceAtLeast(0L)
        val buf = p.bufferedPosition.coerceAtLeast(pos)
        durationText.text = if (dur > 0) PlayerUiHelper.formatTime(dur.toDouble()) else "--:--"
        if (!userDragging) {
            timeText.text = PlayerUiHelper.formatTime(pos.toDouble())
            seekBar.isEnabled = dur > 0
            seekBar.progress = if (dur > 0) ((pos * 1000L) / dur).toInt().coerceIn(0, 1000) else 0
            seekBar.secondaryProgress = if (dur > 0) ((buf * 1000L) / dur).toInt().coerceIn(0, 1000) else 0
        }
        updateMetaBadge()
    }

    private fun timeLabel(initial: String) = TextView(context).apply {
        text = initial
        setTextColor(0xFFE0E0E0.toInt())
        textSize = 14f
        typeface = Typeface.MONOSPACE
    }

    companion object {
        private const val PREF_AUDIO_LANG = "pref_audio_lang"
        private const val PREF_VIDEO_QUALITY = "pref_video_quality"
        private const val PREF_PLAYER_FIT = "pref_player_fit"
        private const val PREF_PLAYER_UI_SCALE = "pref_player_ui_scale"
        private const val PREF_PLAYER_SOLID_BG = "pref_player_solid_bg"
        private const val PREF_SUB_SIZE = "pref_sub_size"
        private const val PREF_SUB_COLOR = "pref_sub_color"
        private const val PREF_SUB_BG = "pref_sub_bg"
        private const val PREF_SUB_POS = "pref_sub_pos"

        private const val FIT_MODE_FIT = 0
        private const val FIT_MODE_FILL = 1
        private const val FIT_MODE_STRETCH = 2

        private const val SUB_BG_SHADOW = 0
        private const val SUB_BG_BOX = 1
        private const val SUB_BG_OUTLINE = 2
    }
}
