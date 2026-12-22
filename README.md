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

**Latest release: [v1.3.21](https://github.com/shawnrodis/Toolbox/releases/tag/v1.3.21)** (same-version patch detection in the updater, with checksum-verified downloads on Android and the web; patched in place to require the exact-version release asset, to record a web download only after it verifies, and to add the Settings > Diagnostics local log in both editions; patched in place again with the new unified app icon — Android launcher icon, web favicon, and the icon above; patched in place again so the Android adaptive icon sits in the safe zone and the launcher mask rounds its edges like other apps, with matching legacy/round icons and a rounded web favicon; patched in place again with more icon padding — the artwork is inset further on the charcoal background so it no longer crowds the launcher mask edges, with matching legacy/round icons, web favicon, and Apple touch icon; patched in place again with the new modern flat icon — blue-to-purple toolbox and wrench on dark charcoal across the Android launcher (with a monochrome themed-icon layer), web favicon and Apple touch icon, and the icon above). Older notes are on the [Releases page](https://github.com/shawnrodis/Toolbox/releases).

- **Android:** download `Toolbox_v1.3.21.apk` from the release, open it, and allow installs from your browser or file manager if Android asks. Needs Android 8.0 or newer.
- **Web:** download [Toolbox_v1.3.21.html](https://github.com/shawnrodis/Toolbox/releases/download/v1.3.21/Toolbox_v1.3.21.html) and open it in any modern browser, or just use it at [shawnrodis.github.io/Toolbox](https://shawnrodis.github.io/Toolbox/). No install, no build step. The same file lives in this repo at `web/Toolbox.html`.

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

Settings > Diagnostics keeps a small local log (startup, update checks, sync results, and errors — no keys, tokens, or contents of your data) that you can copy when reporting a problem. It is on by default, never sent anywhere, and never synced; Reset Everything erases it.

Toolbox checks for updates when it opens, by asking this repo's GitHub Releases. Nothing about you is sent. You can also check manually in Settings > App updates. If a build is re-uploaded under the same version, Toolbox notices and offers that patched build too; dismissing it quiets that exact build only. On Android, an update downloads the new APK, verifies it against the release checksum when GitHub provides one, and opens the installer for you to confirm. On the web, you save the new HTML file and open it; your data stays in your browser.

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
