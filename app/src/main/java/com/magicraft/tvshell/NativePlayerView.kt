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
    private val onToast: (String) -> Unit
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
    private val langBtn: PlayerUiHelper.ActionPill
    private val qualityBtn: PlayerUiHelper.ActionPill
    private val subtitleBtn: PlayerUiHelper.ActionPill
    private val settingsBtn: PlayerUiHelper.ActionPill
    private val streamsBtn: PlayerUiHelper.ActionPill

    private var player: ExoPlayer? = null
    private var availableStreams: List<StreamSniffer.Stream> = emptyList()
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
        controlsOverlay = FrameLayout(context)

        // Top bar (gradient or solid)
        topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = PlayerUiHelper.topScrim()
            setPadding(dp(48), dp(28), dp(48), dp(48))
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
        }
        rwBtn = PlayerUiHelper.ActionPill(context, R.drawable.ic_replay_10, "") { seekBy(-10_000) }
        playPauseBtn = PlayerUiHelper.ActionPill(context, R.drawable.ic_pause, "", primary = true) { togglePlayPause() }
        ffBtn = PlayerUiHelper.ActionPill(context, R.drawable.ic_forward_10, "") { seekBy(10_000) }

        langBtn = PlayerUiHelper.ActionPill(context, R.drawable.ic_lang, "") {
            showTrackGroupPicker(C.TRACK_TYPE_AUDIO, "Audio language")
        }.apply { visibility = View.GONE }
        qualityBtn = PlayerUiHelper.ActionPill(context, R.drawable.ic_quality, "") {
            showVideoQualityPicker()
        }.apply { visibility = View.GONE }
        subtitleBtn = PlayerUiHelper.ActionPill(context, R.drawable.ic_subtitles, "") {
            showTrackGroupPicker(C.TRACK_TYPE_TEXT, "Subtitles")
        }.apply { visibility = View.GONE }
        settingsBtn = PlayerUiHelper.ActionPill(context, R.drawable.ic_settings, "") {
            showSettingsDialog()
        }
        streamsBtn = PlayerUiHelper.ActionPill(context, R.drawable.ic_streams, "") { showStreamPicker() }

        val gap = dp(10)
        listOf(rwBtn, playPauseBtn, ffBtn).forEachIndexed { i, b ->
            actionRow.addView(b, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { if (i > 0) leftMargin = gap })
        }
        actionRow.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        listOf(langBtn, qualityBtn, subtitleBtn, settingsBtn, streamsBtn).forEachIndexed { i, b ->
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
        listOf(rwBtn, playPauseBtn, ffBtn, langBtn, qualityBtn, subtitleBtn, settingsBtn, streamsBtn).forEach { btn ->
            btn.scaleX = s
            btn.scaleY = s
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
        currentStream = stream
        currentPageUrl = pageUrl
        lastSavedAtMs = 0L
        pendingStartPositionMs = startPositionMs
        appliedDefaultsForStream = false
        currentTitle = pageTitle.ifBlank { stream.label }
        currentSubtitle = pageSubtitle
        streamsBtn.visibility = if (allStreams.size > 1) View.VISIBLE else View.GONE
        langBtn.visibility = View.GONE
        qualityBtn.visibility = View.GONE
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
        langBtn.visibility = if (hasAudio) View.VISIBLE else View.GONE
        qualityBtn.visibility = if (hasMultiVideo) View.VISIBLE else View.GONE
        subtitleBtn.visibility = if (hasText) View.VISIBLE else View.GONE
    }

    private fun showSettingsDialog() {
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
        val sleepName = sleepRemainingMinutes()?.let { "${it}m" } ?: "Off"

        val (glassPanel, dlg) = GlassDialog.panel(
            context,
            "Player Settings",
            "Defaults: $langName · $qName  |  Bar: $bgName  |  Sleep: $sleepName"
        )
        glassPanel.addView(container)
        val extraRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(24), dp(10), dp(24), 0)
        }
        extraRow.addView(GlassDialog.pillButton(context, "Bar: $bgName") {
            solidControlBg = !solidControlBg
            shellPrefs.edit().putBoolean(PREF_PLAYER_SOLID_BG, solidControlBg).apply()
            applyChromeStyle()
            dlg.dismiss()
            showSettingsDialog()
        })
        extraRow.addView(
            GlassDialog.pillButton(context, "Sleep: $sleepName") {
                dlg.dismiss()
                showSleepTimerDialog { showSettingsDialog() }
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(10) }
        )
        extraRow.addView(
            GlassDialog.pillButton(context, "Subtitles Style") {
                dlg.dismiss()
                showSubtitleStyleDialog { showSettingsDialog() }
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(10) }
        )
        glassPanel.addView(extraRow)

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(16), 0, 0)
        }
        btnRow.addView(GlassDialog.pillButton(context, "Defaults") {
            dlg.dismiss()
            showDefaultsDialog { showSettingsDialog() }
        })
        btnRow.addView(
            GlassDialog.pillButton(context, "Done", primary = true) { dlg.dismiss() },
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

    private fun showVideoQualityPicker() {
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
            negativeLabel = "Cancel",
            onSelect = { which -> actions[which]() }
        )
    }

    private fun showStreamPicker() {
        if (availableStreams.isEmpty()) return
        val selected = availableStreams.indexOfFirst { it.url == currentStream?.url }.coerceAtLeast(0)
        GlassDialog.choice(
            ctx = context,
            title = "Select video stream",
            options = availableStreams.mapIndexed { idx, s ->
                GlassDialog.Option(s.label, badge = if (idx == selected) "Active" else "", active = idx == selected)
            },
            negativeLabel = "Cancel",
            onSelect = { which ->
                play(
                    availableStreams[which],
                    availableStreams,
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
