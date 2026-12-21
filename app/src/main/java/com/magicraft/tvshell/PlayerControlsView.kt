package com.magicraft.tvshell

import android.content.Context
import android.graphics.Typeface
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

/**
 * TV-remote-friendly player control overlay that sits over WebView / fullscreen video
 * and drives the active HTML5 <video> via callbacks.
 */
class PlayerControlsView(context: Context, private val listener: Listener) : FrameLayout(context) {

    interface Listener {
        fun onPlayPause()
        fun onRewind()
        fun onForward()
        fun onSeekTo(seconds: Double)
        fun onToggleFullscreen()
        fun onPointer()
        fun onOpenNativePlayer()
        fun onClose()
    }

    private fun dp(v: Int) = PlayerUiHelper.dp(context, v)

    private val timeText: TextView
    private val durationText: TextView
    private val seekBar: SeekBar
    private val playPauseBtn: PlayerUiHelper.ActionPill
    private val fullscreenBtn: PlayerUiHelper.ActionPill
    private val nativePlayerBtn: PlayerUiHelper.ActionPill

    private var durationSec = 0.0
    private var userDragging = false

    init {
        setBackgroundColor(0x44000000)
        isClickable = true
        isFocusable = false
        setOnClickListener { listener.onClose() }

        val bottomBar = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = PlayerUiHelper.bottomScrim()
            setPadding(dp(48), dp(56), dp(48), dp(32))
            isClickable = true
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
                    if (fromUser && durationSec > 0) {
                        timeText.text = PlayerUiHelper.formatTime((progress / 1000.0) * durationSec * 1000.0)
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) { userDragging = true }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    userDragging = false
                    if (durationSec > 0) listener.onSeekTo((progress / 1000.0) * durationSec)
                }
            })
            setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN) {
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> { listener.onRewind(); true }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> { listener.onForward(); true }
                        KeyEvent.KEYCODE_DPAD_UP -> { listener.onClose(); true }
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

        val actionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val rwBtn = PlayerUiHelper.ActionPill(context, R.drawable.ic_replay_10, "10s") { listener.onRewind() }
        playPauseBtn = PlayerUiHelper.ActionPill(context, R.drawable.ic_pause, "Pause", primary = true) { listener.onPlayPause() }
        val ffBtn = PlayerUiHelper.ActionPill(context, R.drawable.ic_forward_10, "10s") { listener.onForward() }

        fullscreenBtn = PlayerUiHelper.ActionPill(context, R.drawable.ic_fullscreen, "Exit Full") { listener.onToggleFullscreen() }
        nativePlayerBtn = PlayerUiHelper.ActionPill(context, R.drawable.ic_tv_player, "Video Player") {
            listener.onOpenNativePlayer()
        }.apply { visibility = View.GONE }
        val ptrBtn = PlayerUiHelper.ActionPill(context, R.drawable.ic_pointer, "Pointer") { listener.onPointer() }
        val closeBtn = PlayerUiHelper.ActionPill(context, R.drawable.ic_close, "Close") { listener.onClose() }

        val gap = dp(10)
        listOf(rwBtn, playPauseBtn, ffBtn).forEachIndexed { i, b ->
            actionRow.addView(b, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { if (i > 0) leftMargin = gap })
        }
        actionRow.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        listOf(fullscreenBtn, nativePlayerBtn, ptrBtn, closeBtn).forEachIndexed { i, b ->
            actionRow.addView(b, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { if (i > 0) leftMargin = gap })
        }
        bottomBar.addView(actionRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        addView(bottomBar, LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM
        ))
    }

    fun focusDefault() {
        playPauseBtn.post { playPauseBtn.requestFocus() }
    }

    fun updateState(paused: Boolean, currentSec: Double, durationSec: Double, isFullscreen: Boolean, hasStream: Boolean = false) {
        this.durationSec = durationSec
        playPauseBtn.update(
            if (paused) R.drawable.ic_play else R.drawable.ic_pause,
            if (paused) "Play" else "Pause"
        )
        fullscreenBtn.visibility = if (isFullscreen) View.VISIBLE else View.GONE
        nativePlayerBtn.visibility = if (hasStream) View.VISIBLE else View.GONE
        durationText.text = if (durationSec > 0) PlayerUiHelper.formatTime(durationSec * 1000.0) else "--:--"
        if (!userDragging) {
            timeText.text = PlayerUiHelper.formatTime(currentSec * 1000.0)
            seekBar.isEnabled = durationSec > 0
            seekBar.progress = if (durationSec > 0) ((currentSec / durationSec) * 1000).toInt().coerceIn(0, 1000) else 0
        }
    }

    private fun timeLabel(initial: String) = TextView(context).apply {
        text = initial
        setTextColor(0xFFE0E0E0.toInt())
        textSize = 14f
        typeface = Typeface.MONOSPACE
    }
}
