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

To manage it, hold BACK and choose **Ad blocker**. There you can see how many requests were blocked on the current page, turn the blocker on or off, update the filter list, and allow ads on the current saved site.

If a site breaks with the blocker on, open its options (hold OK on its card) and choose **Ads: allowed on this site**.

The blocker only cancels network requests. It does not hide page elements, so an empty space can remain where an ad would have been.

## Remote controls

| Key | Selection mode (default) | Cursor mode | Pass-through mode |
|---|---|---|---|
| D-pad | Jumps a highlight between links, buttons and clickable cards | Moves the pointer. Hold it to speed up. At the screen edge, it scrolls. | Sent to the page as arrow keys |
| OK | Activates the highlighted item | Taps under the pointer | Sent to the page as Enter |
| Hold OK | Switches to Cursor mode | Switches to Selection mode | — |
| BACK | Exits fullscreen, then goes back a page. On the first page, returns to the start screen. | same | same |
| MENU / hold BACK | Opens the shell menu | same | same |
| Play/Pause, FF/RW | Toggles the page's video, seeks ±10 s | same | same |

- **Selection mode** suits most websites. The first item is highlighted when a page loads.
- **Video players:** embedded players (iframes) can be highlighted too. Pressing **OK** on one switches to the pointer on top of it, so you can reach its controls (quality, subtitles, settings). In fullscreen video, **UP or DOWN** brings up the pointer. Left and right still seek, and OK plays or pauses. The app returns to Selection mode when you leave fullscreen or the page, or when you hold OK.
- **Cursor mode** is the fallback for anything Selection mode can't reach, such as controls inside embedded players. It works there because it sends real touch and mouse events.
- **Pass-through mode** is for web apps built for TV that handle arrow keys themselves, for example with a spatial navigation library.

The menu also has these options: Start screen, All sites, Add a site, Open URL, Reload, Forward, Zoom, Request desktop site, Clear cache & cookies, and Exit.

## Debugging the page

Debug builds turn on WebView remote debugging. Open `chrome://inspect` in desktop Chrome while the TV or emulator is connected over adb.

## Project layout

```
app/src/main/
  java/com/magicraft/tvshell/
    MainActivity.kt   WebView setup, key handling, modes, menu, fullscreen video
    LauncherView.kt   start screen with the starred-site cards
    SiteStore.kt      saved sites and cached icons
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
