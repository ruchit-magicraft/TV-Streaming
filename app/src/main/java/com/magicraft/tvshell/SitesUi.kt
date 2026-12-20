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
        val labels = sites.map { s ->
            val h = hostOf(s.url)
            (if (s.starred) "★  " else "☆  ") + s.name + (if (s.name.equals(h, ignoreCase = true)) "" else "   ·  $h")
        }.toMutableList()
        labels += "＋  Add a site…"
        val canSaveCurrent = host.currentUrl()?.let { store.findByUrl(it) == null } == true
        if (canSaveCurrent) labels += "＋  Save current page"

        builder()
            .setTitle(if (sites.isEmpty()) "All sites — none saved yet" else "All sites (${sites.size})   ★ = on start screen")
            .setItems(labels.toTypedArray()) { _, which ->
                when {
                    which < sites.size -> showSiteActions(sites[which].id)
                    which == sites.size -> showAdd()
                    else -> saveCurrentPage()
                }
            }
            .setNegativeButton("Close", null)
            .show()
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

        val items = mutableListOf<Pair<String, () -> Unit>>()
        items += "Open" to { host.openSite(site) }
        items += (if (site.starred) "★  Unstar (remove from start screen)" else "☆  Star (show on start screen)") to {
            site.starred = !site.starred
            store.update(site); changed()
            host.toast(if (site.starred) "Starred" else "Unstarred")
            again()
        }
        items += "Edit name / URL" to { showEditor(site, site.url, site.name, returnToList) }
        items += "Opens in: ${modeLabel(site.mode)}" to { chooseMode(site, again) }
        items += "Site version: ${desktopLabel(site.desktop)}" to { chooseDesktop(site, again) }
        items += (if (site.allowAds) "Ads: allowed on this site (tap to block)" else "Ads: blocked on this site (tap to allow)") to {
            site.allowAds = !site.allowAds
            store.update(site); changed()
            host.toast(if (site.allowAds) "Ads allowed on ${site.name}" else "Ads blocked on ${site.name}")
            again()
        }
        if (index > 0) items += "Move earlier" to { store.move(id, -1); changed(); again() }
        if (index in 0 until all.size - 1) items += "Move later" to { store.move(id, +1); changed(); again() }
        items += "Delete" to { confirmDelete(site, again, returnToList) }

        builder()
            .setTitle((if (site.starred) "★ " else "") + site.name)
            .setItems(items.map { it.first }.toTypedArray()) { _, w -> items[w].second() }
            .setNegativeButton("Back") { _, _ -> if (returnToList) showList() }
            .show()
    }

    private val modeOptions = listOf<Pair<String?, String>>(
        null to "Keep current mode",
        MainActivity.Mode.FOCUS.name to "Selection mode",
        MainActivity.Mode.CURSOR.name to "Cursor mode",
        MainActivity.Mode.PASSTHROUGH.name to "Pass-through mode",
    )

    private fun modeLabel(mode: String?) = modeOptions.firstOrNull { it.first == mode }?.second ?: "Keep current mode"

    private fun chooseMode(site: Site, back: () -> Unit) {
        val checked = modeOptions.indexOfFirst { it.first == site.mode }.coerceAtLeast(0)
        builder()
            .setTitle("${site.name} opens in")
            .setSingleChoiceItems(modeOptions.map { it.second }.toTypedArray(), checked) { d, w ->
                site.mode = modeOptions[w].first
                store.update(site); changed()
                d.dismiss(); back()
            }
            .setNegativeButton("Back") { _, _ -> back() }
            .show()
    }

    private val desktopOptions = listOf<Pair<Boolean?, String>>(
        null to "Keep current",
        false to "Mobile site",
        true to "Desktop site",
    )

    private fun desktopLabel(v: Boolean?) = desktopOptions.first { it.first == v }.second

    private fun chooseDesktop(site: Site, back: () -> Unit) {
        val checked = desktopOptions.indexOfFirst { it.first == site.desktop }.coerceAtLeast(0)
        builder()
            .setTitle("${site.name}: site version")
            .setSingleChoiceItems(desktopOptions.map { it.second }.toTypedArray(), checked) { d, w ->
                site.desktop = desktopOptions[w].first
                store.update(site); changed()
                d.dismiss(); back()
            }
            .setNegativeButton("Back") { _, _ -> back() }
            .show()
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
            addView(label("Name")); addView(nameInput)
            addView(label("URL")); addView(urlInput)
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

    private fun label(text: String) = TextView(activity).apply {
        this.text = text
        textSize = 13f
        alpha = 0.7f
        setPadding(0, (10 * density).toInt(), 0, 0)
    }
}
