# Handover: TV Web Shell

State as of 20 December 2026, version 0.1.0 (versionCode 1). Built with Claude Code; development continues in Antigravity.

## 1. Product summary

TV Web Shell is an Android TV app that opens websites full screen and makes them usable with a TV remote. The user saves sites, stars favourites to show them as cards on the start screen, and opens them with OK. The app adds:

- **Three remote modes:** Selection, Cursor and Pass-through.
- **Video handling:** fullscreen HTML5 video and media keys.
- **A pointer handover for embedded players**, so their controls can be reached.
- **A domain-based ad blocker.**

**Scope boundary.** The app is a general-purpose web shell. Features (including generic media-stream detection and a built-in video player) must stay site-agnostic and never bypass DRM or paywalls. Publishing the app requires that the content shown is licensed.

## 2. Tech stack

| Item | Value |
|---|---|
| Language | Kotlin 2.2.20, JVM target 17 (the machine has JDK 21) |
| Build | Gradle 8.14 (wrapper), Android Gradle Plugin 8.13.0, Kotlin DSL |
| SDK | compileSdk / targetSdk 36, minSdk 23 |
| Package | `com.magicraft.tvshell` |
| Dependencies | Android SDK, Kotlin stdlib, and AndroidX Media3 (`media3-exoplayer`, `media3-exoplayer-hls`, `media3-exoplayer-dash`, `media3-datasource`, `media3-ui` `1.5.1`) |
| UI | Plain Views built in code; `android.app.AlertDialog` with `R.style.DialogTheme` |
| Signing | Debug only. No release signing config yet. |
| Version control | **Not a git repository yet.** Run `git init` first (see Next steps). |

## 3. Architecture

```
MainActivity (single activity, singleTask)
├── root FrameLayout
│   ├── WebView               ← the site
│   ├── (fullscreen video view, added at index 1 while a video is fullscreen)
│   ├── CursorView            ← pointer overlay (Cursor mode)
│   ├── LauncherView          ← start screen (shown on launch and on BACK from a site's first page)
│   ├── PlayerControlsView    ← TV-remote player control overlay (for active HTML5 <video>)
│   ├── NativePlayerView      ← built-in Media3/ExoPlayer view for detected page streams
│   ├── playerPill            ← bottom-right pill ("▶ Player controls" / "📺 Video Player")
│   ├── ProgressBar           ← top loading bar
│   └── HUD TextView          ← short toast-style notices
├── SiteStore      (SharedPreferences "sites" + files/icons/<id>.png)
├── SitesUi        (AlertDialog flows)
├── AdBlocker      (SharedPreferences "adblock" + files/adblock-domains.txt)
├── AppUpdater     (GitHub Releases check + ApkFileProvider + package installer)
├── PlaybackHistoryStore (SharedPreferences "playback_history" for per-URL resume)
└── StreamSniffer  (thread-safe detector for .m3u8 / .mpd / .mp4 streams)
```

### Key routing (`MainActivity.dispatchKeyEvent`), in order

| Step | Keys | Behaviour |
|---|---|---|
| 1 | BACK / ESC | Short press: `handleBack()`. Held for 500 ms: shell menu. |
| 1 | MENU / SETTINGS / GUIDE / INFO | Shell menu |
| 1 | Media keys | `media()`: JS on the top-level `<video>`. Falls back to sending Space or arrow keys to the page. |
| 2 | Any key while the start screen shows | Normal Android focus (cards). Holding OK on a card triggers the View long-click, which opens site options. |
| 2a | Any key while `NativePlayerView` is open | Media keys, D-pad, and OK control playback and the auto-hiding controls overlay. `BACK` closes the player and returns to the page. |
| 2b | Any key while `PlayerControlsView` is open | Normal Android focus between the seek bar and control buttons (`−10s`, `Play/Pause`, `+10s`, `Exit Full`, `Video Player`, `Pointer`, `Close`). `BACK` closes the overlay. |
| 3 | OK (Selection or Cursor mode) | Handled on key **up**. Held for 500 ms (or the system long-press flag): switch between Cursor and Selection. |
| 4 | D-pad and the rest | The active mode's handler: `handleCursorKey`, `handleFocusKey` or pass-through. |

`handleBack()` goes through these in order: on the start screen, a double press exits; otherwise exit fullscreen; then `goBack()`; then show the start screen. When a site is opened from the start screen, its WebView history is cleared once the first page finishes loading (`clearHistoryOnLoad`). That's why BACK on the first page returns to the start screen.

### Modes

- **Selection (`Mode.FOCUS`, the default).** `tvnav.js` is injected on every key press. It's guarded, so it is defined only once per page. It finds candidates (links, buttons, inputs, `[role=…]`, `[onclick]`, elements with `cursor:pointer`, `video`, and iframes of at least 160×90) and picks the next one by edge-to-edge spatial scoring. For `<video>`, `<iframe>`, or containers wrapping them, a fixed-position `#__tvnav-ring` overlay is synced over the clamped viewport rect so `overflow: hidden` wrappers or full-bleed players still show the `#E50914` red highlight. OK runs `activate()`:
  - Text inputs: returns coordinates and the app sends a real tap, so the keyboard opens.
  - Iframes (embedded players): return `type:'player'` and the app calls `enterTempCursor()`.
  - Everything else: `el.click()`.
- **Cursor.** Accelerating pointer movement, a tap via touch `MotionEvent`s, double-press OK to grab and drag (`ACTION_DOWN` → `ACTION_MOVE` → `ACTION_UP`), hover via mouse events, and edge scrolling via `ACTION_SCROLL`. Works inside cross-origin iframes.
- **Pass-through.** Keys go straight to the page.
- **Temporary cursor.** `tempCursor` switches to Cursor mode without saving it as the mode. It's triggered by OK on a player, or by UP/DOWN in fullscreen video in Selection mode. It's undone on page change, on leaving fullscreen, or by holding OK.
- **Voice input (`Speak to type`):** `RecognizerIntent.ACTION_RECOGNIZE_SPEECH` writes dictated text into webpage inputs (via `__tvnav.setText` using native prototype setters + `input`/`change` events) and into native `EditText` dialogs (`Open URL`, `Add/Edit site`). Triggered by remote `SEARCH`/`VOICE_ASSIST` keys, the bottom-left `🎤 Speak` pill, `MENU → Speak to type`, or dialog mic buttons.

### Ad blocker

- **Levels:** `Off`, `Lite` (domains only), `Standard` (domains + pop-ups + generic cosmetic CSS hiding), `Strict` (Standard + blocks all pop-ups + strict ad URL patterns).
- **Granular controls:** `Allow pop-ups`, `Hide blank ad boxes`, per-site `Site.allowAds`, and **Blocked on this page** domain allowlisting (`allowed_hosts` in SharedPreferences).
- **Built-in list:** about 50 common ad and pop-up domains.
- **Downloaded list:** Peter Lowe's list from `pgl.yoyo.org`, cached in `files/adblock-domains.txt` and refreshed when older than 7 days.
- **Matching:** a host is blocked if it or any parent domain is on the list.
- **Hooks:**
  - `shouldInterceptRequest` returns an empty response for blocked subresources. It runs on WebView's network thread, so the state it reads is `@Volatile` or atomic.
  - `shouldOverrideUrlLoading` blocks main-frame redirects to ad hosts.
  - `onCreateWindow`: pop-ups without a user gesture are blocked. Pop-ups from a user gesture are caught with a throwaway WebView, then loaded in the main view unless they go to an ad host.
- **Per-site allow:** `Site.allowAds` is checked in `onPageStarted` (`adsAllowedOnPage`).

### Persistence

| Store | Keys / files |
|---|---|
| Prefs `shell` | `mode` (FOCUS / CURSOR / PASSTHROUGH), `desktop` (Boolean). The old `home_url` key is migrated to a starred site on launch. |
| Prefs `sites` | `sites`: JSON array of `{id, name, url, mode?, desktop?, starred, allowAds?}` |
| Prefs `adblock` | `enabled`, `updated` (epoch ms) |
| Files | `files/icons/<siteId>.png` (from `onReceivedIcon`, or apple-touch-icon downloads; the larger one is kept), `files/adblock-domains.txt` |

## 4. Feature status

| Feature | Status |
|---|---|
| Start screen: starred cards, Add site, All sites, card icons | ✅ Tested on the TV |
| Open a site from a card; BACK from the first page returns to the start screen | ✅ Tested on the TV |
| Hold OK on a card: site options | ✅ Tested on the TV |
| Add site, star/unstar flag, Home migration | ✅ Add tested. ⚠️ Edit, unstar, delete, reorder and the per-site mode/version settings are **not tested on the TV**. |
| Selection mode: highlight, auto-highlight on load, click, text-input tap | ✅ Tested (phone emulator and TV) |
| Cursor mode: pointer, acceleration, click, drag, edge scroll | ✅ Tested on the phone emulator. Click and double-OK drag tested on the TV. |
| Hold OK: switch between Cursor and Selection | ✅ Tested on the TV |
| Embedded player: highlight, OK hands over to the pointer, click plays | ✅ Tested on the TV (local test page with an archive.org embed) |
| UP/DOWN in fullscreen video brings up the pointer | ⚠️ Implemented, **not tested** (couldn't trigger fullscreen from adb) |
| Media keys play/pause | ✅ Tested on the phone emulator with a top-level `<video>` |
| Media keys FF/RW | ✅ Tested on the TV (via `PlayerControlsView` `+10s` / `−10s` and JS `tvnav.js`) |
| Player controls overlay & floating pill | ✅ Tested on the TV (local HTML5 `<video>` test page: pill visibility, menu entry, Play/Pause, `+10s` seek, live progress bar, `BACK` dismiss) |
| Built-in Video Player (Media3 + `StreamSniffer`) | ✅ Tested on `Google_TV_1080p` emulator (MP4 resume, 12-minute HLS `.m3u8` iframe segment-matching resume at `5:59 / 12:00`, menu & pill entry, `BACK` return to page). ⚠️ Not yet tested on physical TV. |
| Ad blocker: network blocking, list download, menu panel | ✅ Tested on the TV (2,078 domains; 4 blocked on speedtest.net) |
| Ad blocker: pop-up and redirect blocking, per-site allow | ⚠️ Implemented, **not tested** |
| Pass-through mode | ⚠️ Not tested |
| Exiting fullscreen with BACK | ⚠️ Not tested |

## 5. Known issues and limitations

- **Ad spaces can stay visible.** The ad blocker works at the network level only, with no element hiding, so blank boxes can remain. Ads served from a site's own domain are not blocked.
- **Media keys can't reach embedded players directly.** They control only a top-level `<video>`. For cross-origin iframe players they fall back to sending keys, which may not work.
- **A stray focus ring can appear.** After leaving Selection mode, WebView's own focus ring sometimes shows on a link (cosmetic).
- **Bigger screens show more columns.** The start-screen grid uses `max(2, usableWidthDp / 190)` columns, capped at 6. On the 1080p TV that's 4 columns.
- **Pop-ups open in the same view.** `onCreateWindow` loads them in the single WebView; there are no tabs.
- **Release builds are not ready.** There's no release signing, no ProGuard rules, and `isMinifyEnabled = false`.

## 6. Device and dev environment

- **Mac:** Android SDK at `~/Library/Android/sdk`; `adb` at `/opt/homebrew/bin/adb`; JDK 21; Android Studio installed.
- **TV:** SPPL4K Google TV, Android 14, model `SPPL4K_GOOGLE_TV`, IP **10.73.200.237**. It's paired for wireless debugging. Pairing is one-time, but the **connect port changes** after a reboot or when debugging is toggled:
  ```bash
  adb mdns services                    # find the _adb-tls-connect port
  adb connect 10.73.200.237:<port>
  ```
  If the IP changes, read it from the TV's **Settings → System → Developer options → Wireless debugging** screen.
- **Emulators:** `Pixel_8` (phone) and a Wear OS one. There's no Android TV emulator yet. Create one in Android Studio Device Manager if needed.
- **Local test pages:** serve them from the Mac with `python3 -m http.server 8765 --bind <mac-ip>`. The TV can reach the Mac on the LAN.

## 7. Suggested next steps

1. `git init`, then commit the current state as the baseline. `.gitignore` already excludes `build/`, `.gradle/` and `local.properties`.
2. Test the ⚠️ items in section 4 on the TV.
3. Element hiding for the ad blocker: generic cosmetic CSS rules injected at document start. Keep the rules generic, not per-site.
4. Release signing config and a release build. Then work through Google's TV app quality checklist if the app will be published, with licensed content only.
5. Optional:
   - Voice search or keyboard shortcuts on the start screen
   - Import/export of the site list
   - A TV emulator for automated UI checks
