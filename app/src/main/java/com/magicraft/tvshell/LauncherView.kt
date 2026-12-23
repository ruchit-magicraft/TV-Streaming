package com.magicraft.tvshell

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.max

/** Start screen: glassmorphic grid of starred-site cards, plus Add site, All sites, and Settings. */
class LauncherView(context: Context, private val listener: Listener) : FrameLayout(context) {

    interface Listener {
        fun onOpen(site: Site)
        fun onSiteOptions(site: Site)
        fun onAddSite()
        fun onAllSites()
        fun onSettings()
        fun onDebugTest() {}
    }

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = (v * density).toInt()
    private fun dp(v: Int) = dp(v.toFloat())

    private val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = false
        clipToPadding = false
        setPadding(dp(48), dp(36), dp(48), dp(36))
    }

    private var firstCard: View? = null
    private var lastFocusedId: String? = null

    init {
        background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xFF1A0D12.toInt(), 0xFF0E1017.toInt(), 0xFF0B0E18.toInt())
        )
        isFocusable = false
        val scroll = ScrollView(context).apply {
            isFillViewport = true
            clipChildren = false
            isVerticalScrollBarEnabled = false
            addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun render(starred: List<Site>, totalSites: Int, iconFor: (Site) -> Bitmap?) {
        content.removeAllViews()
        firstCard = null
        var restore: View? = null

        // Header row: title + subtitle on left, glass Settings pill on right
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        val titleCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(TextView(context).apply {
            val title = "TV Web Shell"
            text = SpannableString(title).apply {
                setSpan(ForegroundColorSpan(ACCENT), 3, title.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            setTextColor(Color.WHITE)
            textSize = 30f
            typeface = Typeface.DEFAULT_BOLD
        })
        titleCol.addView(TextView(context).apply {
            text = if (starred.isEmpty()) "No starred sites yet. Add a site, or star one from All sites."
            else "Starred sites"
            setTextColor(0xB3FFFFFF.toInt())
            textSize = 15f
            setPadding(0, dp(4), 0, 0)
        })
        val pill = headerPill(R.drawable.ic_settings, "Settings") { listener.onSettings() }
            .apply { id = View.generateViewId() }
        headerRow.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (BuildConfig.DEBUG) {
            val testPill = headerPill(R.drawable.ic_play, "Test") { listener.onDebugTest() }
                .apply { id = View.generateViewId() }
            headerRow.addView(testPill, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(10) })
        }
        headerRow.addView(pill, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        content.addView(headerRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(24) })

        // Cards grid
        val widthPx = resources.displayMetrics.widthPixels
        val gap = dp(20)
        val usable = widthPx - content.paddingLeft - content.paddingRight
        val cols = max(2, ((usable / density) / 190f).toInt()).coerceAtMost(6)
        val cardW = (usable - gap * (cols - 1)) / cols
        val cardH = dp(156)

        val cards = mutableListOf<View>()
        starred.forEach { site ->
            val card = siteCard(site, iconFor(site))
            if (site.id == lastFocusedId) restore = card
            cards += card
        }
        cards += actionCard(R.drawable.ic_add, "Add site", "Save a new site") { listener.onAddSite() }
        cards += actionCard(R.drawable.ic_streams, "All sites", "$totalSites saved · manage") { listener.onAllSites() }

        var row: LinearLayout? = null
        cards.forEachIndexed { i, card ->
            if (i % cols == 0) {
                row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    clipChildren = false
                    clipToPadding = false
                }
                content.addView(row, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = gap })
            }
            if (i < cols) card.nextFocusUpId = pill.id
            row!!.addView(card, LinearLayout.LayoutParams(cardW, cardH).apply {
                if (i % cols != 0) leftMargin = gap
            })
        }
        firstCard = restore ?: cards.firstOrNull()

        // Footer hint
        content.addView(TextView(context).apply {
            text = "OK: open   ·   Hold OK on a card: options   ·   Hold BACK: menu"
            setTextColor(0x66FFFFFF)
            textSize = 13.5f
            setPadding(0, dp(10), 0, 0)
        })

        // Bottom credit
        content.addView(View(context), LinearLayout.LayoutParams(1, 0, 1f))
        content.addView(TextView(context).apply {
            text = "Made with ❤️ by Magicraft Solutions"
            setTextColor(0x66FFFFFF)
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, 0)
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
    }

    fun focusFirst() {
        firstCard?.post { firstCard?.requestFocus() }
    }

    // ------------------------------------------------------------ header pill & cards

    private fun headerPill(iconRes: Int, labelText: String, onClick: () -> Unit): View = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isFocusable = true
        isClickable = true
        setPadding(dp(16), dp(10), dp(18), dp(10))
        val icon = ImageView(context).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
        }
        val text = TextView(context).apply {
            text = labelText
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(dp(8), 0, 0, 0)
        }
        addView(icon, LinearLayout.LayoutParams(dp(18), dp(18)))
        addView(text)

        fun applyPill(focused: Boolean) {
            val fg = if (focused) 0xFF111111.toInt() else Color.WHITE
            icon.imageTintList = ColorStateList.valueOf(fg)
            text.setTextColor(fg)
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(if (focused) Color.WHITE else 0x1AFFFFFF)
                if (!focused) setStroke(dp(1), 0x33FFFFFF)
            }
        }
        applyPill(false)
        setOnClickListener { onClick() }
        setOnFocusChangeListener { v, has ->
            applyPill(has)
            v.animate().scaleX(if (has) 1.06f else 1f).scaleY(if (has) 1.06f else 1f).setDuration(110).start()
        }
    }

    private fun baseCard(onClick: () -> Unit): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        isFocusable = true
        isClickable = true
        setPadding(dp(16), dp(16), dp(16), dp(16))
        background = cardBg(false)
        setOnClickListener { onClick() }
        setOnFocusChangeListener { v, has ->
            v.background = cardBg(has)
            v.animate().scaleX(if (has) 1.07f else 1f).scaleY(if (has) 1.07f else 1f).setDuration(120).start()
            v.elevation = if (has) dp(12).toFloat() else 0f
        }
    }

    private fun cardBg(focused: Boolean) = GradientDrawable().apply {
        cornerRadius = dp(18).toFloat()
        setColor(if (focused) 0x30FFFFFF else 0x16FFFFFF)
        if (focused) setStroke(dp(2.5f), ACCENT)
        else setStroke(dp(1), 0x28FFFFFF)
    }

    private fun siteCard(site: Site, icon: Bitmap?): View = baseCard { listener.onOpen(site) }.apply {
        setOnLongClickListener { listener.onSiteOptions(site); true }
        setOnFocusChangeListener { v, has ->
            if (has) lastFocusedId = site.id
            v.background = cardBg(has)
            v.animate().scaleX(if (has) 1.07f else 1f).scaleY(if (has) 1.07f else 1f).setDuration(120).start()
            v.elevation = if (has) dp(12).toFloat() else 0f
        }
        addView(iconView(site, icon), LinearLayout.LayoutParams(dp(56), dp(56)).apply { bottomMargin = dp(12) })
        addView(label(site.name, 17f, Color.WHITE, bold = true))
        val host = runCatching { Uri.parse(site.url).host }.getOrNull() ?: site.url
        if (!host.equals(site.name, ignoreCase = true)) addView(label(host, 13f, 0x99FFFFFF.toInt()))
    }

    private fun actionCard(iconRes: Int, title: String, sub: String, onClick: () -> Unit): View =
        baseCard(onClick).apply {
            val badge = FrameLayout(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0x26FFFFFF)
                    setStroke(dp(1), 0x33FFFFFF)
                }
                addView(ImageView(context).apply {
                    setImageResource(iconRes)
                    imageTintList = ColorStateList.valueOf(Color.WHITE)
                }, LayoutParams(dp(26), dp(26), Gravity.CENTER))
            }
            addView(badge, LinearLayout.LayoutParams(dp(56), dp(56)).apply { bottomMargin = dp(12) })
            addView(label(title, 17f, Color.WHITE, bold = true))
            addView(label(sub, 13f, 0x99FFFFFF.toInt()))
        }

    private fun iconView(site: Site, icon: Bitmap?): View {
        if (icon != null) {
            return ImageView(context).apply {
                setImageBitmap(icon)
                scaleType = ImageView.ScaleType.FIT_CENTER
                val pad = if (icon.width < 64) dp(10) else dp(4)
                setPadding(pad, pad, pad, pad)
                background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(Color.WHITE) }
                clipToOutline = true
            }
        }
        val letter = site.name.trim().firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "•"
        return TextView(context).apply {
            text = letter
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(TILE_COLORS[abs(site.url.hashCode()) % TILE_COLORS.size])
            }
        }
    }

    private fun label(text: String, size: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
        this.text = text
        textSize = size
        setTextColor(color)
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    companion object {
        private const val ACCENT = 0xFFE50914.toInt()
        private val TILE_COLORS = intArrayOf(
            0xFFE50914.toInt(), 0xFF1E88E5.toInt(), 0xFF43A047.toInt(), 0xFFFB8C00.toInt(),
            0xFF8E24AA.toInt(), 0xFF00897B.toInt(), 0xFF5E35B1.toInt(), 0xFFD81B60.toInt(),
        )
    }
}
