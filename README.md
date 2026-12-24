<p align="center">
  <img src="assets/icon-readme.png?v=2" alt="Toolbox app icon" width="120">
</p>

# Toolbox

Fourteen everyday utilities in one app: converters, trackers, calculators, PDF tools, and a few small things I kept needing. There's a native Android version (Kotlin and Jetpack Compose) and a single-file web version for Windows, Mac, and Linux, with a customizable home screen and an optional Desktop Mode that puts tools in windows on wide screens.

I built this because I was tired of hunting through separate apps and websites for jobs that take ten seconds.

<p align="center">
  <img src="assets/screenshot-home.jpg" alt="Toolbox home screen on Android" width="300">
  <img src="assets/screenshot-desktop.jpg" alt="Toolbox Desktop Mode with tools as windows" width="520">
</p>

## Download

**Latest release: [v1.3.22](https://github.com/shawnrodis/Toolbox/releases/tag/v1.3.22)** (automatic updates by default in both editions — check on opening and every few hours while open, background download and checksum verification, then install/apply with no button press; manual update buttons remain). Older notes are on the [Releases page](https://github.com/shawnrodis/Toolbox/releases).

- **Android:** download `Toolbox_v1.3.22.apk` from the release, open it, and allow installs from your browser or file manager if Android asks. Needs Android 8.0 or newer. Most phones are arm64 — `Toolbox_v1.3.22_arm64-v8a.apk` is the smaller download (about 42 MB instead of 62 MB); the plain `.apk` works on everything, and existing installs update through it normally before switching to the smaller build on arm64.
- **Web:** download [Toolbox_v1.3.22.html](https://github.com/shawnrodis/Toolbox/releases/download/v1.3.22/Toolbox_v1.3.22.html) and open it in any modern browser, or just use it at [shawnrodis.github.io/Toolbox](https://shawnrodis.github.io/Toolbox/). No install, no build step. The same file lives in this repo at `web/Toolbox.html`.

Both editions share one version number, so the APK and HTML with the same version are the same Toolbox.

## The tools

- **Currency Converter** with live and offline rates, and a **Unit Converter** for weight, temperature, length, volume, and area
- **Time Converter** for 12/24-hour time across time zones, with saved conversions
- **Shopping Assistant** for comparing prices and unit costs, plus a checklist
- **PTO Tracker** for leave balances, carryover, and logged days
- **Split Gas & Parking** and a **Tip Calculator** for splitting costs and bills
- **Tally Tool** for counts and lists you can export, and **Notes** for quick bullet points
- **Flight Tracker** with live flight data
- **PDF Tools** to merge, split, rotate, convert, and OCR documents
- **Square Pic** to square a photo with a blur, color, or gradient fill
- **SpongeBob Meme Generator** for aLtErNaTiNg case
- **Settings** for themes, accent color, home-screen style, Desktop Mode, UI scale, sounds, API keys, sync, and a diagnostics log

Most tools can share results or export them as JPG or PDF.

## Updates

**Patched (2026-12-24):** v1.3.22 re-uploaded again. Updating is now visible on every screen, not just Home: a banner shows download progress and any waiting/deferred state inside tools too. Diagnostics carries the fleet update line.

**Patched (2026-12-24):** v1.3.22 re-uploaded again. On Android, Square Pic and the PDF Tools image preview now decode photos sampled near the size they actually use instead of full size — a 50 MP photo is held at about 50 MB for Square Pic's 2048×2048 export (export size and PNG unchanged, EXIF rotation preserved) and about 12 MB for a PDF Tools preview, instead of about 200 MB either way. Returning to Toolbox after it sat in the background now rechecks for updates when the last check is over an hour old, in both editions, instead of waiting out the few-hours cadence. The arm64 Android build also no longer offers itself a same-version universal APK that Android would refuse to install over the split build, which could otherwise re-download in a loop.

**Patched (2026-12-24):** v1.3.22 re-uploaded again with the restart deferral removed in both editions — a detected update now downloads, verifies, and presents/reloads right away. The only remaining prompt/reload deferral is fullscreen (the silent download still proceeds during a game). Note: a build installed before this patch still applies its old deferral to this one update — use Settings > App updates to install it immediately, after which no deferral applies.

**Patched (2026-12-24):** v1.3.22 re-uploaded with the staged-rollout wait removed in both editions — updates now download and verify as soon as they are detected. The fullscreen deferral stays: the install prompt / reload still waits out fullscreen, while the silent download proceeds in the background. Manual update buttons unchanged.

**Patched (2026-12-24):** v1.3.22 re-uploaded again after an auto-install audit. Android now fails closed like the web edition: a release asset with no SHA-256 digest is never installed. A failed automatic download retries in about 30 minutes instead of waiting for the next periodic check, and leaving fullscreen presents a waiting verified build right away.

**Patched (2026-12-24):** v1.3.22 re-uploaded again with a smaller arm64 Android download and coalesced settings writes. The arm64 APK drops the 32-bit ONNX Runtime libraries (about 42 MB instead of 62 MB; the universal APK is still published for everything else). Rapid writes — typing in Notes, dragging the UI-scale slider, editing API-key fields — now land as one storage transaction per burst instead of one per keystroke, flushed when the app leaves the foreground; sync and updater bookkeeping still writes through immediately. Android only; the web edition is unchanged.

Settings > Diagnostics keeps a small local log (startup, update checks, sync results, and errors — no keys, tokens, or contents of your data) that you can copy when reporting a problem. It is on by default, never sent anywhere, and never synced; Reset Everything erases it.

Updates are automatic by default, with no toggle. Toolbox checks this repo's GitHub Releases when it opens and every few hours while it stays open (nothing about you is sent), then downloads the new build in the background and verifies it against the release checksum as soon as it is detected — there is no staged-rollout wait. Same-version patched builds are noticed too. The manual buttons in Settings > App updates always work right away.

On Android, the verified APK is handed to the system installer with no button press — Android still asks you to confirm the install, which is the one step a sideloaded app cannot do silently. The download waits for Wi-Fi and enough battery, but not for fullscreen or any schedule: downloading and verifying are silent and steal no focus, so they happen in the background even during a fullscreen game. Only the install prompt — the focus-stealing step — waits until you are out of fullscreen. The web edition works the same way: it downloads and verifies during fullscreen, and only the reload/save waits for fullscreen to end. Dismissing the prompt or the Home notice postpones that exact build instead of nagging. A download that fails verification is thrown away and the current version keeps running. Before installing, the current build is stashed: if a patched build crash-loops on first launch it is rolled back automatically, but Android will not install an older version over a newer one, so a bad version upgrade cannot roll back in place — that limit is logged and shown rather than wiping data to force it.

On the web, the hosted page reloads into the verified new version, keeping your data and your place. A downloaded HTML file cannot replace itself in the browser, so there the verified new file is saved automatically for you to open; your data stays in your browser either way. After an automatic update, a dismissible note shows what changed. Settings > Diagnostics shows the version and the last update check and its result. v1.3.22 also cuts idle work: sync no longer polls while it is off, and updater bookkeeping writes in one batched transaction instead of many small ones.

## Your own API keys and sync

Most of Toolbox needs no keys. Two features use free keys you supply yourself, and no keys are built into the app:

- **Flight Tracker** uses an [Aviationstack](https://aviationstack.com/) key.
- **PDF cloud OCR** uses a [Google Gemini](https://aistudio.google.com/apikey) key (a second key can be added as a fallback). Offline OCR needs no key; it runs PaddleOCR locally in both editions.

Add keys in Settings > API Keys. They stay in local storage on your device or browser.

Sync is optional and also yours to run. In Settings > Sync Across Devices you can point Toolbox at a small server you host ([SYNC_SERVER.md](SYNC_SERVER.md)) or at your own Firebase project ([FIREBASE_SYNC.md](FIREBASE_SYNC.md)). There is no Toolbox backend and no built-in sync address. Data otherwise stays local, and the only network calls are the ones the features you use imply: currency rates, Aviationstack and Gemini with your keys, and your sync backend if you set one up. Note that synced settings include your saved API-key fields, sent only to the backend you configured, so run it somewhere you trust.

## Building

Android needs JDK 17 and the Android SDK: `./gradlew assembleDebug`. The web edition needs nothing; open `web/Toolbox.html`. Development notes are in [DEV_NOTES.md](DEV_NOTES.md).

Offline OCR uses PaddleOCR (PP-OCRv6) models from PaddlePaddle (Apache 2.0) running on ONNX Runtime (MIT). See `app/src/main/assets/ocr/NOTICE`.

## Donations

Free, and staying that way. If it helped and you feel like saying thanks: [Venmo @Shawn-Rodis](https://venmo.com/u/Shawn-Rodis) or [Cash App $ShawnRodis](https://cash.app/$ShawnRodis). Entirely optional.

## License

Copyright (C) 2026 Shawn Rodis. Licensed under the **GNU General Public License v3.0**; see [LICENSE](LICENSE). No warranty.
