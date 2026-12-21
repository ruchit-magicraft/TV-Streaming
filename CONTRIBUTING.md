# Contributing to TV Web Shell

Thank you for helping improve **TV Web Shell**! This guide covers local setup, testing on Android TV, and our contribution guidelines.

## 1. Prerequisites

- **JDK 17+** (Gradle 8.14 wrapper is included)
- **Android SDK** (`compileSdk` / `targetSdk 36`, `minSdk 23`)
- **ADB** (`platform-tools`) and either:
  - A physical **Google TV / Android TV** with Wireless Debugging enabled, or
  - An Android TV emulator (e.g. `tv_1080p` with `system-images;android-34;google-tv;arm64-v8a`)

## 2. Local Setup

```bash
git clone https://github.com/ruchit-magicraft/TV-Streaming.git
cd TV-Streaming
./gradlew assembleDebug
```

### Optional: Create a Google TV Emulator

```bash
sdkmanager "system-images;android-34;google-tv;arm64-v8a"
avdmanager create avd --name "Google_TV_1080p" \
  --package "system-images;android-34;google-tv;arm64-v8a" \
  --device "tv_1080p"
```

*(Tip: set `hw.keyboard=yes` in `~/.android/avd/Google_TV_1080p.avd/config.ini` if you want to type with your host keyboard.)*

### Install & Test

```bash
./gradlew installDebug
adb shell am start -n com.magicraft.tvshell/.MainActivity
```

To debug injected JavaScript (`tvnav.js`), open `chrome://inspect` in desktop Chrome while connected via ADB.

## 3. Project Structure

| File | Responsibility |
|---|---|
| `app/src/main/java/com/magicraft/tvshell/MainActivity.kt` | WebView setup, key routing, remote modes, menus, fullscreen video |
| `app/src/main/java/com/magicraft/tvshell/LauncherView.kt` | Glassmorphic start screen & starred-site cards |
| `app/src/main/java/com/magicraft/tvshell/NativePlayerView.kt` | Built-in Media3/ExoPlayer overlay with TV controls |
| `app/src/main/java/com/magicraft/tvshell/StreamSniffer.kt` | Generic stream detector (`.m3u8`, `.mpd`, `.mp4`) & HLS segment tracking |
| `app/src/main/java/com/magicraft/tvshell/AdBlocker.kt` | Multi-level ad/pop-up blocker & cosmetic hiding |
| `app/src/main/java/com/magicraft/tvshell/GlassDialog.kt` | Shared glassmorphic TV dialog helper |
| `app/src/main/java/com/magicraft/tvshell/SiteStore.kt` & `SitesUi.kt` | Saved sites, icons, and site management dialogs |
| `app/src/main/java/com/magicraft/tvshell/CursorView.kt` | On-screen pointer overlay for Cursor mode |
| `app/src/main/assets/tvnav.js` | Injected JS for Selection mode, player highlighting, and media controls |

Full architecture & key-routing notes are in [docs/HANDOVER.md](docs/HANDOVER.md).

## 4. Contribution Guidelines

1. **Remote-first:** Every new screen, dialog, or control must work cleanly using only D-pad, OK, BACK, and media keys.
2. **Keep it generic:** Features must work generically across any website—do not add site-specific scrapers or DRM/paywall bypasses.
3. **Minimal dependencies:** Avoid adding heavy third-party UI frameworks (the UI uses plain Android `View`s and `GlassDialog`).
4. **Verify before PR:** Build (`./gradlew assembleDebug`), test on a TV or TV emulator, and update `README.md` / `docs/HANDOVER.md` when behavior changes.
