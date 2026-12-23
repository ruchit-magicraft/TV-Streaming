package com.magicraft.tvshell

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

/**
 * Shared Google-TV-style player UI helpers (gradient scrims, buffered SeekBar, high-contrast focus pills).
 */
object PlayerUiHelper {
    const val ACCENT = 0xFFE50914.toInt()

    fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

    fun topScrim(): GradientDrawable = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(0xCC000000.toInt(), 0x55000000, 0x00000000)
    )

    fun bottomScrim(): GradientDrawable = GradientDrawable(
        GradientDrawable.Orientation.BOTTOM_TOP,
        intArrayOf(0xE6000000.toInt(), 0x99000000.toInt(), 0x00000000)
    )

    fun solidTopBar(): GradientDrawable = GradientDrawable().apply {
        setColor(0xD9000000.toInt())
    }

    fun solidBottomBar(): GradientDrawable = GradientDrawable().apply {
        setColor(0xD9000000.toInt())
    }

    fun styleSeekBar(sb: SeekBar, ctx: Context) {
        val trackH = dp(ctx, 5)
        val bg = GradientDrawable().apply { setColor(0x44FFFFFF); cornerRadius = trackH / 2f; setSize(-1, trackH) }
        val buf = ClipDrawable(
            GradientDrawable().apply { setColor(0x77FFFFFF); cornerRadius = trackH / 2f; setSize(-1, trackH) },
            Gravity.START, ClipDrawable.HORIZONTAL
        )
        val prog = ClipDrawable(
            GradientDrawable().apply { setColor(ACCENT); cornerRadius = trackH / 2f; setSize(-1, trackH) },
            Gravity.START, ClipDrawable.HORIZONTAL
        )
        val layers = LayerDrawable(arrayOf(bg, buf, prog)).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.secondaryProgress)
            setId(2, android.R.id.progress)
        }
        sb.progressDrawable = layers
        sb.splitTrack = false
        sb.thumb = thumbDrawable(ctx, focused = false)
        sb.setOnFocusChangeListener { _, hasFocus ->
            sb.thumb = thumbDrawable(ctx, focused = hasFocus)
        }
    }

    private fun thumbDrawable(ctx: Context, focused: Boolean): GradientDrawable {
        val size = dp(ctx, if (focused) 20 else 14)
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setSize(size, size)
            setColor(Color.WHITE)
            if (focused) setStroke(dp(ctx, 3), ACCENT)
        }
    }

    class ActionPill(
        ctx: Context,
        iconRes: Int,
        labelText: String,
        private val primary: Boolean = false,
        onClick: () -> Unit
    ) : LinearLayout(ctx) {
        val icon: ImageView
        val label: TextView

        private var uiScale = 1.0f
        private var currentFocused = false

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isClickable = true
            val iconSize = dp(ctx, if (primary) 20 else 18)
            icon = ImageView(ctx).apply {
                setImageResource(iconRes)
                imageTintList = ColorStateList.valueOf(Color.WHITE)
            }
            addView(icon, LayoutParams(iconSize, iconSize))

            label = TextView(ctx).apply {
                text = labelText
                textSize = if (primary) 15f else 13.5f
                if (primary) typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                setPadding(dp(ctx, 7), 0, 0, 0)
                visibility = if (labelText.isEmpty()) GONE else VISIBLE
            }
            addView(label, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            applySizing(labelText.isEmpty())
            applyVisual(false)
            setOnClickListener { onClick() }
            setOnFocusChangeListener { _, hasFocus ->
                currentFocused = hasFocus
                applyVisual(hasFocus)
                animate().scaleX(if (hasFocus) 1.07f else 1f).scaleY(if (hasFocus) 1.07f else 1f)
                    .setDuration(100).start()
            }
        }

        fun setScale(scale: Float) {
            uiScale = scale.coerceIn(0.85f, 1.5f)
            scaleX = if (currentFocused) 1.07f else 1f
            scaleY = if (currentFocused) 1.07f else 1f
            applySizing(label.text.isNullOrEmpty())
            applyVisual(currentFocused)
            requestLayout()
        }

        private fun applySizing(iconOnly: Boolean) {
            val hPad = dp(context, (when {
                primary && iconOnly -> 18
                primary -> 20
                iconOnly -> 13
                else -> 14
            } * uiScale).toInt())
            val vPad = dp(context, ((if (primary) 12 else 10) * uiScale).toInt())
            setPadding(hPad, vPad, hPad, vPad)

            val iconSize = dp(context, ((if (primary) 20 else 18) * uiScale).toInt())
            icon.layoutParams = (icon.layoutParams as? LayoutParams)?.apply {
                width = iconSize
                height = iconSize
            } ?: LayoutParams(iconSize, iconSize)
            label.textSize = (if (primary) 15f else 13.5f) * uiScale
        }

        fun update(iconRes: Int, labelText: String) {
            icon.setImageResource(iconRes)
            label.text = labelText
            label.visibility = if (labelText.isEmpty()) GONE else VISIBLE
            applySizing(labelText.isEmpty())
        }

        private fun applyVisual(focused: Boolean) {
            val fg = if (focused) 0xFF111111.toInt() else Color.WHITE
            icon.imageTintList = ColorStateList.valueOf(fg)
            label.setTextColor(fg)
            background = GradientDrawable().apply {
                cornerRadius = dp(context, (24 * uiScale).toInt()).toFloat()
                setColor(when {
                    focused -> Color.WHITE
                    primary -> ACCENT
                    else -> 0x29FFFFFF
                })
            }
        }
    }

    fun formatTime(ms: Double): String {
        val total = (ms / 1000.0).toLong().coerceAtLeast(0L)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }
}
