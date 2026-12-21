package com.magicraft.tvshell

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.net.Uri
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/** Remote-friendly dialogs to list, add, edit, star, reorder and delete saved sites. */
class SitesUi(
    private val activity: Activity,
    private val store: SiteStore,
    private val host: Host,
) {
    interface Host {
        fun currentUrl(): String?
        fun currentTitle(): String?
        fun openSite(site: Site)
        fun normalizeUrl(input: String): String
        fun toast(text: String)
        fun speakInto(field: EditText, prompt: String)
        /** Called after any change so the start screen can refresh. */
        fun onSitesChanged()
    }

    private val density = activity.resources.displayMetrics.density

    private fun builder() = AlertDialog.Builder(activity, R.style.DialogTheme)

    private fun hostOf(url: String) = runCatching { Uri.parse(url).host }.getOrNull() ?: url

    private fun changed() = host.onSitesChanged()

    // ------------------------------------------------------------ list

    fun showList() {
        val sites = store.all()
        val options = sites.map { s ->
            val h = hostOf(s.url)
            GlassDialog.Option(
                title = s.name,
                subtitle = if (s.name.equals(h, ignoreCase = true)) "" else h,
                badge = if (s.starred) "★ Starred" else "",
                active = s.starred
            )
        }.toMutableList()
        options += GlassDialog.Option("Add a site", "Save a new bookmark", badge = "＋")
        val canSaveCurrent = host.currentUrl()?.let { store.findByUrl(it) == null } == true
        if (canSaveCurrent) options += GlassDialog.Option("Save current page", "Bookmark this URL", badge = "＋")

        GlassDialog.choice(
            ctx = activity,
            title = if (sites.isEmpty()) "All sites" else "All sites (${sites.size})",
            subtitle = if (sites.isEmpty()) "None saved yet" else "★ = shown on start screen",
            options = options,
            onSelect = { which ->
                when {
                    which < sites.size -> showSiteActions(sites[which].id)
                    which == sites.size -> showAdd()
                    else -> saveCurrentPage()
                }
            }
        )
    }

    fun showAdd() = showEditor(null, prefillUrl = "", prefillName = "")

    /** Saves the page being viewed. */
    fun saveCurrentPage() {
        val url = host.currentUrl() ?: return host.toast("Nothing to save")
        store.findByUrl(url)?.let { return host.toast("Already saved as \"${it.name}\"") }
        showEditor(null, prefillUrl = url, prefillName = host.currentTitle() ?: "")
    }

    // ------------------------------------------------------------ per-site actions

    /** [returnToList]: whether "Back" goes to the All sites list (false when opened from a card). */
    fun showSiteActions(id: String, returnToList: Boolean = true) {
        val site = store.get(id) ?: return
        val all = store.all()
        val index = all.indexOfFirst { it.id == id }
        val again = { showSiteActions(id, returnToList) }

        val options = mutableListOf<GlassDialog.Option>()
        val actions = mutableListOf<() -> Unit>()
        fun add(title: String, sub: String = "", badge: String = "", accent: Boolean = false, fn: () -> Unit) {
            options += GlassDialog.Option(title, sub, badge, accentBadge = accent)
            actions += fn
        }

        add("Open", site.url, badge = "Open", accent = true) { host.openSite(site) }
        add(
            if (site.starred) "Starred on start screen" else "Add to start screen",
            if (site.starred) "Tap to unstar" else "Tap to star",
            badge = if (site.starred) "★" else "☆",
            accent = site.starred
        ) {
            site.starred = !site.starred
            store.update(site); changed()
            host.toast(if (site.starred) "Starred" else "Unstarred")
            again()
        }
        add("Edit name / URL") { showEditor(site, site.url, site.name, returnToList) }
        add("Opens in", "Remote mode for this site", badge = modeLabel(site.mode)) { chooseMode(site, again) }
        add("Site version", "Browser user-agent", badge = desktopLabel(site.desktop)) { chooseDesktop(site, again) }
        add(
            "Ads on this site",
            if (site.allowAds) "Tap to block ads" else "Tap to allow ads",
            badge = if (site.allowAds) "Allowed" else "Blocked",
            accent = !site.allowAds
        ) {
            site.allowAds = !site.allowAds
            store.update(site); changed()
            host.toast(if (site.allowAds) "Ads allowed on ${site.name}" else "Ads blocked on ${site.name}")
            again()
        }
        if (index > 0) add("Move earlier") { store.move(id, -1); changed(); again() }
        if (index in 0 until all.size - 1) add("Move later") { store.move(id, +1); changed(); again() }
        add("Delete", "Remove this site") { confirmDelete(site, again, returnToList) }

        GlassDialog.choice(
            ctx = activity,
            title = (if (site.starred) "★ " else "") + site.name,
            subtitle = hostOf(site.url),
            options = options,
            negativeLabel = if (returnToList) "Back" else "Close",
            onSelect = { w -> actions[w]() },
            onNegative = { if (returnToList) showList() }
        )
    }

    private val modeOptions = listOf<Pair<String?, String>>(
        null to "Keep current mode",
        MainActivity.Mode.FOCUS.name to "Selection mode",
        MainActivity.Mode.CURSOR.name to "Cursor mode",
        MainActivity.Mode.PASSTHROUGH.name to "Pass-through mode",
    )

    private fun modeLabel(mode: String?) = modeOptions.firstOrNull { it.first == mode }?.second ?: "Keep current mode"

    private fun chooseMode(site: Site, back: () -> Unit) {
        GlassDialog.choice(
            ctx = activity,
            title = "${site.name} opens in",
            options = modeOptions.map { (m, label) ->
                val active = m == site.mode
                GlassDialog.Option(label, badge = if (active) "Active" else "", active = active)
            },
            negativeLabel = "Back",
            onSelect = { w ->
                site.mode = modeOptions[w].first
                store.update(site); changed()
                back()
            },
            onNegative = back
        )
    }

    private val desktopOptions = listOf<Pair<Boolean?, String>>(
        null to "Keep current",
        false to "Mobile site",
        true to "Desktop site",
    )

    private fun desktopLabel(v: Boolean?) = desktopOptions.first { it.first == v }.second

    private fun chooseDesktop(site: Site, back: () -> Unit) {
        GlassDialog.choice(
            ctx = activity,
            title = "${site.name}: site version",
            options = desktopOptions.map { (d, label) ->
                val active = d == site.desktop
                GlassDialog.Option(label, badge = if (active) "Active" else "", active = active)
            },
            negativeLabel = "Back",
            onSelect = { w ->
                site.desktop = desktopOptions[w].first
                store.update(site); changed()
                back()
            },
            onNegative = back
        )
    }

    private fun confirmDelete(site: Site, back: () -> Unit, returnToList: Boolean) {
        builder()
            .setTitle("Delete \"${site.name}\"?")
            .setMessage(site.url)
            .setPositiveButton("Delete") { _, _ ->
                store.delete(site.id); changed()
                host.toast("Deleted")
                if (returnToList) showList()
            }
            .setNegativeButton("Cancel") { _, _ -> back() }
            .show()
    }

    // ------------------------------------------------------------ add / edit

    /** [existing] null = add a new site. */
    private fun showEditor(existing: Site?, prefillUrl: String, prefillName: String, returnToList: Boolean = true) {
        val pad = (20 * density).toInt()
        val nameInput = EditText(activity).apply {
            setSingleLine()
            hint = "Name (e.g. My web app)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            imeOptions = EditorInfo.IME_ACTION_NEXT
            setText(prefillName)
        }
        val urlInput = EditText(activity).apply {
            setSingleLine()
            hint = "https://your-site.example"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_DONE
            setText(prefillUrl)
        }
        val starCheck = CheckBox(activity).apply {
            text = "★  Show on start screen"
            isChecked = existing?.starred ?: true
        }
        val form = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(label("Name")); addView(withMic(nameInput, "Speak site name"))
            addView(label("URL")); addView(withMic(urlInput, "Speak website address"))
            addView(starCheck)
        }

        val dialog = builder()
            .setTitle(if (existing == null) "Add site" else "Edit site")
            .setView(form)
            .setPositiveButton("Save", null) // set below so we can validate without closing
            .setNegativeButton("Cancel") { _, _ -> existing?.let { showSiteActions(it.id, returnToList) } }
            .create()

        dialog.setOnShowListener {
            (if (prefillUrl.isBlank()) urlInput else nameInput).let { field ->
                field.requestFocus()
                field.postDelayed({
                    (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                        .showSoftInput(field, InputMethodManager.SHOW_IMPLICIT)
                }, 150)
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val rawUrl = urlInput.text.toString().trim()
                if (rawUrl.isEmpty()) { urlInput.error = "Enter a URL"; return@setOnClickListener }
                val url = host.normalizeUrl(rawUrl)
                val name = nameInput.text.toString().trim().ifEmpty { hostOf(url) }

                val dup = store.findByUrl(url)
                if (dup != null && dup.id != existing?.id) {
                    urlInput.error = "Already saved as \"${dup.name}\""; return@setOnClickListener
                }

                if (existing == null) store.add(name, url, starCheck.isChecked)
                else store.update(existing.apply { this.name = name; this.url = url; starred = starCheck.isChecked })
                changed()
                host.toast(if (existing == null) "Saved \"$name\"" else "Updated")
                dialog.dismiss()
            }
        }
        urlInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) { dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); true } else false
        }
        dialog.show()
    }

    private fun withMic(field: EditText, prompt: String): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = android.view.Gravity.CENTER_VERTICAL
        addView(field, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val mic = android.widget.ImageView(activity).apply {
            setImageResource(R.drawable.ic_mic)
            imageTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.WHITE)
            isFocusable = true
            isClickable = true
            val p = (8 * density).toInt()
            setPadding(p, p, p, p)
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(0x29FFFFFF)
            }
            setOnClickListener { host.speakInto(field, prompt) }
            setOnFocusChangeListener { v, has ->
                v.background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(if (has) 0xFFE50914.toInt() else 0x29FFFFFF)
                }
            }
        }
        val sz = (38 * density).toInt()
        addView(mic, LinearLayout.LayoutParams(sz, sz).apply { leftMargin = (8 * density).toInt() })
    }

    private fun label(text: String) = TextView(activity).apply {
        this.text = text
        textSize = 13f
        alpha = 0.7f
        setPadding(0, (10 * density).toInt(), 0, 0)
    }
}
