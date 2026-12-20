# Handover prompt for Antigravity

Paste everything between the lines into the Antigravity agent as your first message. Run it with this project folder open as the workspace.

---

You're taking over development of **TV Web Shell**, an Android TV app in Kotlin. It's in the current workspace. The previous developer was Claude Code.

**Before changing any code:**

1. Read these files in order:
   - `AGENTS.md`: ground rules, build and test commands, code map.
   - `docs/HANDOVER.md`: architecture, key-routing order, persistence, feature status (what is and isn't tested), known issues, device setup, next steps.
   - `README.md`: user-facing behaviour.
2. Skim the source to confirm the docs match it. Start with `app/src/main/java/com/magicraft/tvshell/MainActivity.kt` (key handling, modes, menu), then `LauncherView.kt`, `SitesUi.kt`, `SiteStore.kt`, `AdBlocker.kt` and `app/src/main/assets/tvnav.js`.
3. Check that the project builds: `./gradlew assembleDebug`.
4. The project is not under version control yet. Ask me before running `git init` and making the first commit.

**Rules to follow throughout** (details in `AGENTS.md`):

- Keep the app a **general-purpose web shell**. Don't add scraping, stream extraction, DRM or paywall bypass, or code tuned to one particular website.
- **No new dependencies** (AndroidX, Compose, Leanback, etc.) without asking me first.
- Everything must work with a **TV remote only**: D-pad, OK, BACK and the media keys.
- Keep the existing **key-routing order** in `MainActivity.dispatchKeyEvent`.
- **Test on the real TV before reporting success**, with adb screenshots as evidence. The TV is at `10.73.200.237`, but its adb connect port changes; find it with `adb mdns services`. If you couldn't test something, say so.
- After changing behaviour, update `README.md` and `docs/HANDOVER.md`, including the feature-status table.

**Then reply with:**

- A 5-line summary of the app as you understand it.
- Anything in the docs that doesn't match the code.
- Your suggested first task from "Suggested next steps" in `docs/HANDOVER.md`.

Wait for my go-ahead before you start the task.

---
