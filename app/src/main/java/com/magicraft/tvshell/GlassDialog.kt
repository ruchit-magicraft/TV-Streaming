package com.magicraft.tvshell

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Shared glassmorphic TV dialog builder used across menus, pickers, and settings.
 */
object GlassDialog {

    private const val ACCENT = 0xFFE50914.toInt()

    data class Option(
        val title: String,
        val subtitle: String = "",
        val badge: String = "",
        val active: Boolean = false,
        val accentBadge: Boolean = active
    )

    fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

    fun panel(ctx: Context, title: String, subtitle: String = ""): Pair<LinearLayout, AlertDialog> {
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 24), dp(ctx, 22), dp(ctx, 24), dp(ctx, 20))
            background = GradientDrawable().apply {
                cornerRadius = dp(ctx, 22).toFloat()
                setColor(0xEE13161F.toInt())
                setStroke(dp(ctx, 1), 0x33FFFFFF)
            }
        }
        root.addView(TextView(ctx).apply {
            text = title
            setTextColor(Color.WHITE)
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
        })
        if (subtitle.isNotEmpty()) {
            root.addView(TextView(ctx).apply {
                text = subtitle
                setTextColor(0x99FFFFFF.toInt())
                textSize = 13f
                setPadding(0, dp(ctx, 3), 0, dp(ctx, 14))
            })
        } else {
            root.addView(View(ctx), LinearLayout.LayoutParams(1, dp(ctx, 14)))
        }
        val dlg = AlertDialog.Builder(ctx, R.style.DialogTheme).setView(root).create()
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        return root to dlg
    }

    fun pillButton(ctx: Context, textLabel: String, primary: Boolean = false, onClick: () -> Unit): TextView =
        TextView(ctx).apply {
            text = textLabel
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            isFocusable = true
            isClickable = true
            setPadding(dp(ctx, 22), dp(ctx, 10), dp(ctx, 22), dp(ctx, 10))
            fun applyStyle(focused: Boolean) {
                setTextColor(if (focused) 0xFF111111.toInt() else Color.WHITE)
                background = GradientDrawable().apply {
                    cornerRadius = dp(ctx, 22).toFloat()
                    setColor(when {
                        focused -> Color.WHITE
                        primary -> ACCENT
                        else -> 0x22FFFFFF
                    })
                }
            }
            applyStyle(false)
            setOnClickListener { onClick() }
            setOnFocusChangeListener { _, has -> applyStyle(has) }
        }

    fun cappedScroll(ctx: Context, content: View): ScrollView {
        val maxH = (ctx.resources.displayMetrics.heightPixels * 0.55f).toInt()
        return object : ScrollView(ctx) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                super.onMeasure(
                    widthMeasureSpec,
                    MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST)
                )
            }
        }.apply {
            isVerticalScrollBarEnabled = false
            clipChildren = true
            clipToPadding = true
            addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    fun choice(
        ctx: Context,
        title: String,
        subtitle: String = "",
        options: List<Option>,
        negativeLabel: String = "Close",
        onSelect: (Int) -> Unit,
        onNegative: (() -> Unit)? = null
    ) {
        val (panel, dlg) = panel(ctx, title, subtitle)

        val listBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(ctx, 6), dp(ctx, 4), dp(ctx, 6), dp(ctx, 4))
        }

        var initialFocus: View? = null
        options.forEachIndexed { idx, opt ->
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isFocusable = true
                isClickable = true
                setPadding(dp(ctx, 16), dp(ctx, 12), dp(ctx, 16), dp(ctx, 12))
            }
            val textCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            textCol.addView(TextView(ctx).apply {
                text = opt.title
                setTextColor(Color.WHITE)
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
            })
            if (opt.subtitle.isNotEmpty()) {
                textCol.addView(TextView(ctx).apply {
                    text = opt.subtitle
                    setTextColor(0x99FFFFFF.toInt())
                    textSize = 12f
                })
            }
            row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            if (opt.badge.isNotEmpty()) {
                row.addView(TextView(ctx).apply {
                    text = opt.badge
                    setTextColor(Color.WHITE)
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(dp(ctx, 12), dp(ctx, 4), dp(ctx, 12), dp(ctx, 4))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(ctx, 14).toFloat()
                        setColor(if (opt.accentBadge) ACCENT else 0x26FFFFFF)
                    }
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    leftMargin = dp(ctx, 12)
                })
            }

            fun applyBg(focused: Boolean) {
                row.background = GradientDrawable().apply {
                    cornerRadius = dp(ctx, 14).toFloat()
                    setColor(if (focused) 0x29FFFFFF else 0x12FFFFFF)
                    if (focused) setStroke(dp(ctx, 2), ACCENT)
                    else setStroke(dp(ctx, 1), if (opt.active) 0x44E50914 else 0x1FFFFFFF)
                }
            }
            applyBg(false)
            row.setOnClickListener { dlg.dismiss(); onSelect(idx) }
            row.setOnFocusChangeListener { v, has ->
                applyBg(has)
                v.animate().scaleX(if (has) 1.02f else 1f).scaleY(if (has) 1.02f else 1f).setDuration(100).start()
            }
            if (opt.active && initialFocus == null) initialFocus = row
            if (initialFocus == null && idx == 0) initialFocus = row
            listBox.addView(row, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { if (idx > 0) topMargin = dp(ctx, 8) })
        }

        panel.addView(cappedScroll(ctx, listBox), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        val closeBtn = pillButton(ctx, negativeLabel) { dlg.dismiss(); onNegative?.invoke() }
        panel.addView(closeBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { gravity = Gravity.END; topMargin = dp(ctx, 16) })

        dlg.show()
        initialFocus?.post { initialFocus?.requestFocus() }
    }
}
