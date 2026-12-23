# TV Web Shell

<p align="center">
  <img width="520" src="app/src/main/res/drawable/banner.png" alt="TV Web Shell Banner" />
</p>

**TV Web Shell** is a lightweight, glassmorphic Android TV / Google TV web browser and streaming shell built in Kotlin with zero bloat—featuring a built-in Media3 video player, multi-level ad & pop-up blocker, voice dictation, and TV-remote-first navigation.

<details>
<summary><strong>How it works</strong></summary>

Websites open full screen in a native Android `WebView` enhanced with an injected spatial-navigation script (`tvnav.js`), network-level stream detection (`StreamSniffer`), and a domain/rule-based ad blocker (`AdBlocker`). When a playable stream (`.m3u8`, `.mpd`, `.mp4`) is detected, you can hand it off to the built-in Media3/ExoPlayer (`NativePlayerView`) with full D-pad controls, audio/subtitle switching, and automatic resume.

</details>

## ✨ Features

- **Glassmorphic Start Screen:** Starred-site cards, `Add site`, `All sites`, and top-right `Settings` pill.
- **Built-in Media3 Video Player:** Opens detected `.m3u8` / `.mpd` / `.mp4` streams in a full-screen TV player with:
  - Auto-resume from current playback position (both top-level `<video>` and HLS `<iframe>` segments, plus persistent per-URL resume history)
  - Direct **Audio & Quality & Subtitles** 3-column panel, **Settings** hub (`Quality` / `Server` / `Subtitles` / `Audio` tiles, **Source** switcher with `Active` / `Ready` / `Failed` status + auto-failover & seamless resume, **Playback** `0.5x–2x` & `Fit/Fill/Stretch` & `0.85x–1.5x TV` size & Gradient/Solid bar, **Sleep timer**, **Show subtitles** toggle, **Subtitle style**)
  - Subtitle styling (Size `75%–200%`, Color, Shadow/Box/Outline background, raised vertical position)
  - App-wide defaults (e.g. Hindi audio & `1080p` quality auto-selected)
  - YouTube-style **UP** to hide / **DOWN** to show controls and silent quick-seek (`10s → 30s → 60s`)
- **Controlled Ad Blocker:** **Off / Lite / Standard / Strict** levels, **Allow pop-ups** toggle, **Hide blank ad boxes**, and per-page host allow/block controls powered by Peter Lowe + HaGeZi Light (~50k+ domains).
- **Three Remote Modes:**
  - **Selection (default):** Highlights links, buttons, and video players with D-pad navigation.
  - **Cursor:** Accelerating on-screen pointer with click, drag, hover, and edge scroll.
  - **Pass-through:** Sends D-pad keys straight to TV-native web apps.
- **Speak to Type:** Voice dictation for webpage search boxes and native URL/site dialogs (`Search`/`Mic` remote key, `Text input` chooser, or mic buttons).

## ⬇️ Download

Get the latest APK from [GitHub Releases](https://github.com/ruchit-magicraft/TV-Streaming/releases/latest).

> 💡 Best experienced on a **Google TV / Android TV** device (also works on Android phones).

## ❓ How to Install

1. Download the latest `tv-web-shell-*.apk` from [Releases](https://github.com/ruchit-magicraft/TV-Streaming/releases/latest).
2. Sideload it onto your TV using **Downloader**, a USB drive + file manager, or `adb`:
   ```bash
   adb install -r tv-web-shell-v0.1.0.apk
   ```
3. Open **TV Web Shell** from your TV's Apps row.

## 🎮 Remote Controls

| Key | Selection mode (default) | Cursor mode | Native Video Player |
|---|---|---|---|
| **D-pad** | Jump highlight between items & players | Move pointer (hold to accelerate) | Scrub timeline / navigate controls |
| **UP / DOWN** | Navigate up / down | Move pointer / scroll at edges | **UP** (on seekbar) hides controls; **DOWN** shows |
| **OK** | Activate item / open Text input / enter player pointer | Tap (double-press to drag) | Play / Pause (or select control) |
| **Hold OK** | Switch to Cursor mode | Switch to Selection mode | — |
| **BACK** | Exit fullscreen / go back / start screen | Same | Return to webpage |
| **Hold BACK / MENU** | Open shell menu | Open shell menu | — |

## 🛠️ Development & Releases

- **Build debug APK:** `./gradlew assembleDebug`
- **Install on connected TV/emulator:** `./gradlew installDebug`
- **Architecture & handover notes:** [docs/HANDOVER.md](docs/HANDOVER.md)
- **Publish a new release:** Tag a version and push to trigger `.github/workflows/release.yml`:
  ```bash
  git tag v0.2.0
  git push origin v0.2.0
  ```

## 🤝 Contributing

Contributions are welcome! See [CONTRIBUTING.md](CONTRIBUTING.md) for local setup, emulator instructions, project structure, and guidelines.

## 📄 License & Disclaimer

Licensed under the [MIT License](LICENSE) — Copyright © 2026 Magicraft Solutions.

**Disclaimer:** TV Web Shell is a neutral, general-purpose web browser shell for Android TV. It does not host or provide any media content; users are responsible for ensuring they have the rights to access any websites or streams they open. See [SECURITY.md](SECURITY.md) for details.
