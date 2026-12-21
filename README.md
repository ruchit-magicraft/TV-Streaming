# TV Web Shell

An Android TV / Google TV / Fire TV app that shows a web app full screen and makes it usable with a TV remote. It also runs on phones and tablets.

Developers and coding agents: start with [AGENTS.md](AGENTS.md) and [docs/HANDOVER.md](docs/HANDOVER.md).

## Build and install

```bash
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

To install on a real TV or Fire TV stick:

1. Turn on Developer options and network/ADB debugging on the TV.
2. Connect and install:

```bash
adb connect <tv-ip>:5555
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The app appears in the TV launcher as **TV Web Shell**.

## Start screen

The app opens on a start screen. It shows a card for each **starred** site, plus two more cards:

- **Add site**: enter a name and URL. **★ Show on start screen** is ticked by default.
- **All sites**: lists every saved site, starred or not.

Using the start screen:

- Move between cards with the D-pad and press **OK** to open a site.
- **Hold OK** on a site card to open its options.
- On a site, pressing **BACK** on the first page returns to the start screen. Pressing BACK twice on the start screen quits the app.

A card shows a coloured letter until you've visited the site. After that it shows the site's own icon.

### Options for each site

Open them by holding OK on a card, or from **All sites**:

- **Open**
- **Star** or **Unstar**, which shows or hides the site's card on the start screen.
- **Edit name / URL**
- **Opens in**: choose the mode this site always opens in (Selection, Cursor or Pass-through).
- **Site version**: choose whether this site always uses the mobile or the desktop site.
- **Move earlier / Move later** to change the card order, or **Delete**.

On a site, the menu (hold BACK) also has **Save this site**, **Star** or **Options** for the site you're viewing.

Sites and their icons are stored on the device and kept when the app restarts.

### Opening a URL from your computer

```bash
adb shell am start -n com.magicraft.tvshell/.MainActivity -d "https://your-app.example"
```

Local dev servers work too, because cleartext HTTP is allowed. For example: `http://192.168.1.20:3000`.

## Ad blocker

The ad blocker is on by default. It works in three ways:

- **Blocks requests to ad servers.** Requests to known ad domains are cancelled before they load. The app downloads Peter Lowe's ad-server list (pgl.yoyo.org), refreshes it weekly, and uses a small built-in list until the first download finishes.
- **Blocks pop-ups.** Pop-ups a page opens on its own are blocked. A pop-up you trigger yourself opens in the same view, unless it goes to an ad server.
- **Blocks ad redirects.** Redirects that try to send the whole page to an ad server are stopped.

To manage it, hold BACK and choose **Ad blocker**. There you can pick a protection level (**Off**, **Lite**, **Standard**, **Strict**), toggle **Allow pop-ups** or **Hide blank ad boxes**, view and allow blocked domains on the current page, update the filter list, and allow ads on the current saved site.

If a site breaks with the blocker on, open its options (hold OK on its card) and choose **Ads: allowed on this site**.

The blocker only cancels network requests. It does not hide page elements, so an empty space can remain where an ad would have been.

## Remote controls

| Key | Selection mode (default) | Cursor mode | Pass-through mode |
|---|---|---|---|
| D-pad | Jumps a highlight between links, buttons and clickable cards | Moves the pointer. Hold it to speed up. At the screen edge, it scrolls. | Sent to the page as arrow keys |
| OK | Activates the highlighted item | Taps under the pointer. Double-press OK to grab and drag with the D-pad; press OK (or BACK) to drop. | Sent to the page as Enter |
| Hold OK | Switches to Cursor mode | Switches to Selection mode | — |
| BACK | Exits fullscreen, then goes back a page. On the first page, returns to the start screen. | same | same |
| MENU / hold BACK | Opens the shell menu | same | same |
| Play/Pause, FF/RW | Toggles the page's video, seeks ±10 s | same | same |

- **Selection mode** suits most websites. The first item is highlighted when a page loads.
- **Built-in Video Player (Media3/ExoPlayer):** as a page (or embedded player) loads playable streams (`.m3u8`, `.mpd`, `.mp4`, etc.), you can open the stream in the app's own full-screen TV video player from **MENU → 📺 Open in Video Player**, from the **📺 Video Player** button in **Player controls**, or by clicking the bottom-right **📺 Video Player** pill. When an HLS master playlist is present, it automatically loads all video qualities, audio tracks, and subtitles together (accessible via **🎧 Tracks**). Use D-pad/OK/media keys to play, pause, seek, switch tracks or streams, and **BACK** to return to the webpage.
- **Player controls overlay:** when a top-level `<video>` is playing, a **▶ Player controls** pill appears in the bottom-right corner. Click it in Cursor mode (or on touch), or press **MENU** / hold **BACK** and choose **▶ Player controls**, to open a TV-remote control bar with Play/Pause, a seek bar, **−10s / +10s**, **Exit Full** (when fullscreen), **Video Player** (when a stream is detected), and **Pointer** (to switch to the cursor for site-specific controls).
- **Video players:** `<video>` and embedded `<iframe>` players are highlighted in red too. Pressing **OK** on an embedded player switches to the pointer on top of it, so you can reach its controls (quality, subtitles, settings). In fullscreen video, **UP or DOWN** opens the player controls overlay (or brings up the pointer for embedded iframe players). Left and right still seek, and OK plays or pauses. The app returns to Selection mode when you leave fullscreen or the page, or when you hold OK.
- **Cursor mode** is the fallback for anything Selection mode can't reach, such as controls inside embedded players. It works there because it sends real touch and mouse events.
- **Pass-through mode** is for web apps built for TV that handle arrow keys themselves, for example with a spatial navigation library.
- **Speak to type (Voice input):** Whenever a webpage text field is focused, a **🎤 Speak** pill appears at bottom-left, or you can press the remote's **Search / Mic** key or **MENU → Speak to type** to dictate text directly into the field (including React/SPA search boxes). Native **Open URL** and **Add/Edit site** dialogs also have a **🎤** mic button next to each text field.

The menu also has these options: Start screen, All sites, Add a site, Open URL, Reload, Forward, Zoom, Request desktop site, Clear cache & cookies, and Exit.

## Debugging the page

Debug builds turn on WebView remote debugging. Open `chrome://inspect` in desktop Chrome while the TV or emulator is connected over adb.

## Project layout

```
app/src/main/
  java/com/magicraft/tvshell/
    MainActivity.kt       WebView setup, key handling, modes, menu, fullscreen video
    LauncherView.kt       start screen with the starred-site cards
    PlayerControlsView.kt TV-remote player control overlay for HTML5 videos
    NativePlayerView.kt   built-in Media3/ExoPlayer view for detected page streams
    StreamSniffer.kt      media stream detector (.m3u8, .mpd, .mp4)
    SiteStore.kt          saved sites and cached icons
    SitesUi.kt        dialogs for All sites, add/edit and per-site options
    AdBlocker.kt      ad-domain list (download, cache, matching)
    CursorView.kt     on-screen pointer for Cursor mode
  assets/
    tvnav.js          injected for Selection mode and the media keys
  res/drawable/       TV banner and app icon
```

## Known limits

- The media keys control a `<video>` in the top-level page. If the video is inside a cross-origin iframe, the shell sends Space or arrow keys to the page instead.
- Selection mode cannot move between the controls inside an embedded player. It hands over to the pointer instead, as described above.
- To publish on Google Play for TV, you need a release signing config and the TV app quality checklist. The content you show must also be properly licensed.
