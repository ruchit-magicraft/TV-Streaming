# Agent instructions: TV Web Shell

Read this file before making any change. Full project state, history and the test record are in [docs/HANDOVER.md](docs/HANDOVER.md). The user-facing feature guide is [README.md](README.md).

## What this project is

TV Web Shell is a native Android TV app, written in Kotlin with no third-party dependencies. It shows websites full screen in a WebView and makes them usable with a TV remote. Its features:

- A start screen with cards for starred sites
- Three remote modes: Selection, Cursor and Pass-through
- Per-site settings
- A built-in ad blocker

It targets Google TV / Android TV and also runs on phones.

## Ground rules

1. **Keep it a general-purpose shell.** Don't add code written for one particular website, such as scraping, stream-URL extraction, DRM or paywall bypass, or workarounds tuned to a single site. Features must work for any site the user chooses to open. The user's content must be licensed; the app itself stays neutral.
2. **No new dependencies without asking.** The app uses only the Android SDK and Kotlin stdlib: no AndroidX, Compose or Leanback. UI is built from plain Views in code, and dialogs use `android.app.AlertDialog` with `R.style.DialogTheme`.
3. **Remote first.** Every new screen or dialog must work with only D-pad, OK, BACK and the media keys. A TV has no touchscreen or mouse.
4. **Respect the key-routing order** in `MainActivity.dispatchKeyEvent` (see the table in docs/HANDOVER.md). Shell-wide keys come first, then the start screen, then OK long-press, then the active mode.
5. **Test on the real TV before saying something works.** Use adb screenshots as evidence (commands below). If something can't be tested, say so.
6. **Update README.md and docs/HANDOVER.md** when you change behaviour.

## Build, install, test

```bash
./gradlew assembleDebug                      # build
export ANDROID_SERIAL=10.73.200.237:<port>   # the TV, see "Device" in docs/HANDOVER.md
./gradlew installDebug                       # install on the TV
adb shell am force-stop com.magicraft.tvshell
adb shell am start -n com.magicraft.tvshell/.MainActivity                  # start screen
adb shell am start -n com.magicraft.tvshell/.MainActivity -d "https://…"   # open a URL directly
adb exec-out screencap -p > /tmp/shot.png    # screenshot to inspect
adb shell input keyevent KEYCODE_DPAD_DOWN   # simulate the remote
adb shell input keyevent --longpress KEYCODE_DPAD_CENTER   # hold OK
adb shell input keyevent --longpress KEYCODE_BACK          # hold BACK = menu
adb shell pm clear com.magicraft.tvshell     # reset all app data (sites, settings)
```

To debug page JavaScript in debug builds, connect over adb and open `chrome://inspect` in desktop Chrome.

## Code map

| File | Responsibility |
|---|---|
| `app/src/main/java/com/magicraft/tvshell/MainActivity.kt` | WebView setup, all key handling, modes, menu, fullscreen video, start-screen show/hide, ad-blocker wiring |
| `LauncherView.kt` | Start screen: grid of starred-site cards, plus Add site and All sites |
| `SiteStore.kt` | Saved sites (JSON in SharedPreferences) and cached site icons |
| `SitesUi.kt` | Dialogs: All sites, add/edit, per-site options |
| `AdBlocker.kt` | Ad-domain list: built-in list plus a downloaded list, weekly refresh, host matching |
| `CursorView.kt` | Pointer overlay for Cursor mode |
| `app/src/main/assets/tvnav.js` | Injected JS for Selection mode: spatial navigation, activation, media control |
