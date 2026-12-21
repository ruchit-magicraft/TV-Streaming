package com.magicraft.tvshell

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks GitHub Releases for newer APK versions and installs them via the system package installer.
 */
object AppUpdater {

    data class Release(val tag: String, val notes: String, val apkUrl: String)

    private const val REPO_LATEST_URL = "https://api.github.com/repos/ruchit-magicraft/TV-Streaming/releases/latest"
    private const val KEY_LAST_CHECK = "last_update_check"
    private const val DAY_MS = 24L * 60 * 60 * 1000

    fun check(activity: Activity, manual: Boolean, onToast: (String) -> Unit) {
        val prefs = activity.getSharedPreferences("shell", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!manual && now - prefs.getLong(KEY_LAST_CHECK, 0L) < DAY_MS) return
        prefs.edit().putLong(KEY_LAST_CHECK, now).apply()

        if (manual) onToast("Checking for updates…")
        Thread {
            val release = fetchLatestRelease()
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                when {
                    release == null -> if (manual) onToast("Couldn't check for updates")
                    isNewer(release.tag, BuildConfig.VERSION_NAME) -> showUpdateDialog(activity, release, onToast)
                    manual -> onToast("You're on the latest version (v${BuildConfig.VERSION_NAME})")
                }
            }
        }.start()
    }

    private fun fetchLatestRelease(): Release? = runCatching {
        val conn = (URL(REPO_LATEST_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 8_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "TV-Web-Shell/${BuildConfig.VERSION_NAME}")
        }
        try {
            if (conn.responseCode !in 200..299) return null
            val obj = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val tag = obj.optString("tag_name").trim()
            val notes = obj.optString("body").trim()
            val assets = obj.optJSONArray("assets") ?: return null
            var apkUrl = ""
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                val name = a.optString("name")
                if (name.endsWith(".apk", ignoreCase = true)) {
                    apkUrl = a.optString("browser_download_url")
                    break
                }
            }
            if (tag.isBlank() || apkUrl.isBlank()) null else Release(tag, notes, apkUrl)
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    fun isNewer(remoteTag: String, currentVersion: String): Boolean {
        val r = parseParts(remoteTag)
        val c = parseParts(currentVersion)
        for (i in 0 until maxOf(r.size, c.size)) {
            val rv = r.getOrElse(i) { 0 }
            val cv = c.getOrElse(i) { 0 }
            if (rv != cv) return rv > cv
        }
        return false
    }

    private fun parseParts(v: String): List<Int> =
        v.trim().removePrefix("v").removePrefix("V")
            .substringBefore('-')
            .split('.')
            .map { it.toIntOrNull() ?: 0 }

    private fun showUpdateDialog(activity: Activity, release: Release, onToast: (String) -> Unit) {
        val dp = { v: Int -> GlassDialog.dp(activity, v) }
        val (panel, dlg) = GlassDialog.panel(
            activity,
            "Update available: ${release.tag}",
            "Current version: v${BuildConfig.VERSION_NAME}"
        )

        val notesView = TextView(activity).apply {
            text = release.notes.ifBlank { "A new version of TV Web Shell is ready to install." }.take(400)
            setTextColor(0xCCFFFFFF.toInt())
            textSize = 13.5f
            setPadding(0, 0, 0, dp(14))
        }
        panel.addView(notesView)

        val statusText = TextView(activity).apply {
            setTextColor(0xAAFFFFFF.toInt())
            textSize = 13f
            visibility = View.GONE
            setPadding(0, 0, 0, dp(8))
        }
        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(0xFFE50914.toInt())
            visibility = View.GONE
        }
        panel.addView(statusText)
        panel.addView(progressBar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(6)
        ).apply { bottomMargin = dp(12) })

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        lateinit var updateBtn: TextView
        val laterBtn = GlassDialog.pillButton(activity, "Later") { dlg.dismiss() }
        updateBtn = GlassDialog.pillButton(activity, "Update now", primary = true) {
            updateBtn.isEnabled = false
            updateBtn.alpha = 0.5f
            statusText.visibility = View.VISIBLE
            statusText.text = "Downloading ${release.tag}…"
            progressBar.visibility = View.VISIBLE
            progressBar.isIndeterminate = true

            downloadAndInstall(
                activity = activity,
                apkUrl = release.apkUrl,
                onProgress = { pct ->
                    activity.runOnUiThread {
                        if (pct >= 0) {
                            progressBar.isIndeterminate = false
                            progressBar.progress = pct
                            statusText.text = "Downloading… $pct%"
                        }
                    }
                },
                onReady = {
                    activity.runOnUiThread {
                        dlg.dismiss()
                        launchInstaller(activity, onToast)
                    }
                },
                onError = { msg ->
                    activity.runOnUiThread {
                        updateBtn.isEnabled = true
                        updateBtn.alpha = 1f
                        progressBar.visibility = View.GONE
                        statusText.text = msg
                    }
                }
            )
        }

        btnRow.addView(laterBtn)
        btnRow.addView(updateBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = dp(10) })
        panel.addView(btnRow)

        dlg.show()
        updateBtn.post { updateBtn.requestFocus() }
    }

    private fun downloadAndInstall(
        activity: Activity,
        apkUrl: String,
        onProgress: (Int) -> Unit,
        onReady: () -> Unit,
        onError: (String) -> Unit
    ) {
        Thread {
            runCatching {
                val dir = File(activity.cacheDir, "updates").apply { mkdirs() }
                val outFile = File(dir, "update.apk")
                val conn = (URL(apkUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    instanceFollowRedirects = true
                }
                try {
                    require(conn.responseCode in 200..299) { "HTTP ${conn.responseCode}" }
                    val total = conn.contentLengthLong
                    conn.inputStream.use { input ->
                        outFile.outputStream().use { output ->
                            val buf = ByteArray(16 * 1024)
                            var downloaded = 0L
                            var lastPct = -1
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                output.write(buf, 0, n)
                                downloaded += n
                                if (total > 0) {
                                    val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                                    if (pct != lastPct) {
                                        lastPct = pct
                                        onProgress(pct)
                                    }
                                }
                            }
                        }
                    }
                } finally {
                    conn.disconnect()
                }
                onReady()
            }.onFailure {
                onError("Download failed: ${it.message ?: "network error"}")
            }
        }.start()
    }

    private fun launchInstaller(activity: Activity, onToast: (String) -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
            onToast("Allow \"Install unknown apps\" for TV Web Shell, then tap Update again")
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${activity.packageName}")
            )
            runCatching { activity.startActivity(permIntent) }
            return
        }
        val uri = ApkFileProvider.apkUri(activity.packageName)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION
        }
        runCatching { activity.startActivity(intent) }
            .onFailure { onToast("Couldn't open installer: ${it.message}") }
    }
}
