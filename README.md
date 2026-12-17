<p align="center">
  <img src="assets/icon.png" alt="Toolbox app icon" width="120">
</p>

# Toolbox

Toolbox is a personal utility suite that brings a collection of everyday tools together in one place: converters, trackers, calculators, document tools, a photo tool, and a customizable home screen with an optional Desktop Mode. It comes in two editions of the same app — a native Android app and a single-file web app — so the same Toolbox can be used on a phone or on a desktop or laptop computer.

The **web edition is a web app that can be used on Windows, Mac, and Linux**: it is one HTML file (`web/Toolbox.html`) that runs in any modern browser, with no install and no build step. It works opened directly from disk (`file://`) or hosted on any static web host. The **Android edition** is a true native app built with Kotlin and Jetpack Compose.

## Screenshots

<p align="center">
  <img src="assets/screenshot-home.jpg" alt="Toolbox home screen on Android: the tool grid in the Black theme" width="300">
  <br><em>The home screen (Android edition, Black theme) — every tool one tap away, pins on top.</em>
</p>

<p align="center">
  <img src="assets/screenshot-desktop.jpg" alt="Toolbox Desktop Mode: tools as windows over a desktop with a taskbar" width="680">
  <br><em>Desktop Mode — the same tools as windows, with a taskbar, on a wide screen.</em>
</p>

<p align="center">
  <img src="assets/screenshot-settings.jpg" alt="Toolbox Settings: accent colour themes, home screen style, UI scale, theme, sounds and haptics" width="300">
  <br><em>Settings — accent colours, home-screen styles, UI scale, themes, sounds & haptics, and optional sync.</em>
</p>

## Tools

| Tool | What it does |
|---|---|
| Currency Converter | Convert any world currency with live and offline rates. |
| Time Converter | Convert 12/24-hour time across world time zones. |
| Shopping Assistant | Compare prices and unit costs across product options, and check off your shopping list. |
| Unit Converter | Convert weight, temperature, length, volume, and area units. |
| PTO Tracker | Track paid leave balances, carryover, and logged days. |
| Split Gas & Parking | Share trip gas and parking costs evenly. |
| Tip Calculator | Calculate tips and split restaurant bills fast. |
| Tally Tool | Keep tally counts, manage lists, and export them. |
| Notes | Bullet-point notes, newest modified first. |
| Flight Tracker | Track live flights with Aviationstack telemetry. |
| SpongeBob Meme Generator | Convert text to aLtErNaTiNg SpOnGeBoB mEmE case. |
| PDF Tools | Merge, split, rotate, convert, and OCR PDF documents (offline PaddleOCR, or Gemini cloud OCR with your key). |
| Square Pic | Square any photo with a blur, color, or gradient fill, with lossless PNG export. |
| Settings | Customize the theme and custom accent color, home-screen style, Desktop Mode, UI scale, sounds, API keys, and optional sync. |

Most tools can share their results or export them as JPG or PDF from the Share, JPG, and PDF buttons in the bottom bar (Desktop Mode windows keep them in the tool's header).

## What's new in 1.3.16

- **Flight Tracker: recents are capped at 3, and the row can't overflow anymore.** The recents row used to hold up to 5 codes in a fixed row, so with 4 codes the last chip got squeezed into a tall strip and the Clear button was pushed off-screen. Now only the 3 most recent searches are kept (both editions, and old longer histories trim down on load), and the Android row scrolls sideways if it ever needs to — so Clear is always reachable.

## What's new in 1.3.15

- **Flight Tracker: the card now shows estimated AND scheduled arrival.** It used to show only the estimated arrival, so when Aviationstack reported no estimate, the card showed "--" while the progress bar kept moving — with no visible endpoint to measure it against. The arrival block now shows the scheduled time underneath the estimated time whenever one exists, in both editions. (Note: an earlier 1.3.15 build with a different change was reverted before release and never shipped, so this is the first published 1.3.15.)

## What's new in 1.3.14

- **Flight Tracker: when several flights share one number, pick the right one.** A ticket can say AA5812 while the flight is really operated by Piedmont as PT5812, and Aviationstack doesn't carry codeshare info at all — so the 1.3.13 codeshare fix couldn't work, and searching the ticket code still came back empty. Now, when the ticket-code search returns nothing, Toolbox searches by flight number alone and shows every flight with that number today — operating code, airline, route, and scheduled departure — and you tap the right leg. Nothing is guessed: with one match it loads directly, with none it still says so. Both editions.
- **Flight Tracker: this is also the first release-signed build.** CI builds now sign with one dedicated key instead of a fresh debug key per runner, so future updates install over each other. This release still needs one uninstall to get off the debug-signed 1.3.13 — after that, no more uninstalls for updates.

## What's new in 1.3.13

- **Flight Tracker: codeshare flights now load.** A ticket can say AA5812 while the flight is really operated by Piedmont as PT5812, and Aviationstack only knows the operating code — so searching the ticket code used to come back empty. When a search returns no records, Toolbox now retries by flight number alone and takes the record whose codeshare matches the code you typed (a bare number match is never accepted, since another airline can reuse the same number). The card then shows the operating flight, so a later refresh hits it directly. Both editions.
- **Flight Tracker: no more stray blue dot at the end of the progress bar.** Material's progress bar draws a stop dot at the far end of the track by default, which looked like a bit of blue at 0% on a scheduled flight. It's off now, in the card and in saved rows (Android only — the web bar never had it).

## What's new in 1.3.12

- **Flight Tracker: the progress bar is finally real.** It used to be a fixed 55% for every active flight, which is why it never looked right. Now it's computed from the flight's own times against the current time: departure (actual if reported, otherwise scheduled) to arrival (actual if landed, otherwise estimated, otherwise scheduled), clamped 0–100, with landed at 100% and cancelled at 0%. The times are converted properly first — departure is in the departure airport's local time and arrival in the arrival airport's local time, and Aviationstack serves those local wall-clock digits with a +00:00 offset, so the bar uses each airport's timezone instead of trusting the offset or subtracting the clock times directly. And it moves live: a local tick every 5 seconds creeps the bar forward with no re-fetch, and a refresh only changes it if the times it brings back are different. Both editions, Android and web.

## What's new in 1.3.11

- **Flight Tracker: swipe down to refresh.** Pulling down on the tracker now refreshes live data with the standard pull indicator: the displayed flight when one is shown (and its saved copy, if it has one), otherwise the whole saved list — the same refresh the Refresh button does, which stays as the tap path. With nothing tracked or saved yet, it just says so.

## What's new in 1.3.10

- **Bottom-bar spacing, evened out.** The chrome group and the export trio were sitting flush against each other (0dp seam) while every other gap was 7dp, so the bar looked uneven. All bar buttons now sit on uniform 7dp gaps. The home button is untouched.
- **The web edition now publishes itself.** A workflow syncs the Pages site from `main` on every push that touches the web file, so shawnrodis.github.io/Toolbox/ always serves the latest version with no manual refresh step.

## What's new in 1.3.9

- **The Share / JPG / PDF trio moves to the bottom bar too, in both editions.** The ten tools that have the trio (Currency, Flight Tracker, Notes, PTO, Split, Tip, Tally, Shopping, Time, Unit Converter) now show it as three icon-only buttons in their source colours (green share, blue JPG, red PDF) between the chrome buttons and home, with the same tap behaviour. Tools without the trio keep today's bar unchanged. Desktop Mode windows keep the trio in the tool's header, since there's no bottom bar there — and the web edition follows the same design language 1:1: its top header and floating home button are retired in favour of an identical bottom bar (chrome, trio, home), with the in-tab trio buttons reappearing inside desktop windows.

## What's new in 1.3.8

- **Bottom bar, tightened at the bottom too.** The bar's bottom padding is now 0dp, so its bottom edge sits flush with the home circle's bottom — only the system navigation area remains below it. (Top padding stays 4dp above the circle.)

## What's new in 1.3.7

- **The top bar is gone — the app's chrome now lives in a bottom bar.** The old header (brand, tool name, "Toolbox Utility") and the floating home button are retired: content starts right under the status bar, and a single bar across the bottom holds the fullscreen, desktop-mode, settings, and sound buttons on the left with the home button at the far right. Tap goes home, long-press still opens the quick switcher, and the bar is tight — just 4dp of padding above the home circle. Content is padded above the bar, so nothing ever slides underneath it. Desktop Mode is untouched. Note: the web edition keeps its top header for now — say the word if you want it moved down there too.

## What's new in 1.3.6

- **Time Converter is a conversion tool now, with saved conversions.** The two rows fill each other in like the currency converter's base/target fields: enter a time in Time 1 and Time 2 fills itself with the converted time; edit Time 2 and Time 1 follows back. Changing a row's zone or tapping its Current button refills the other row too. Clearing a row clears the other one; half-typed input leaves it alone until it's valid. Tap Save conversion to keep the pair in a saved list (each entry shows both directions, the day-shift note, and the zone offset, and can be deleted). Tracked Times keep their live view, with the converted toggle unchanged.

## What's new in 1.3.5

- **Time Converter: two times side by side, with a Compare button.** The tool now has two input rows (Time 1 and Time 2), each with its own time and zone, and each still converting between 12-hour and 24-hour. Tap Compare times and it saves the pair and shows each entered time converted into the other row's zone — including a "(previous day)" / "(next day)" note when the conversion crosses midnight — plus how far apart the zones are ("Qatar is 7 hours ahead of New York"). The tracked list keeps its live/converted toggle; converted mode now converts from Time 1, and each row has its own Current and Track zone buttons.

## What's new in 1.3.4

- **Time Converter: a "Show converted time" toggle for tracked zones.** Tracked zones used to show only live clocks, so an entered time was never converted anywhere. Flip the toggle and each tracked row shows the entered time converted from the selected region into that zone (real zone rules, so daylight time is handled); flip it back for live clocks. The choice persists.

## What's new in 1.3.3

- **Flight Tracker times are now airport-local, like Google.** The card used to convert every time to your phone's timezone, so QR929 showed 07:50 PM / 11:49 PM while Google showed the real 11:50 PM Manila departure / 4:03 AM Doha arrival. Times now render in the offset the feed carries — the airport-local digits. Flights tracked since v1.3.1 pick this up immediately; older saved flights show their stored string until you re-track or Refresh them once.

## What's new in 1.3.2

- **Fixed: the in-app updater's download.** Tapping "Download & install" always failed with "Download failed" even though the release and the file were fine — the download ran its network call on Android's main thread, which Android refuses outright. The download now runs on a background thread, like the update check always did. (This one still needs a manual install from the link below, since the broken updater is what's on your phone now — after that, in-app updates work again.)

## What's new in 1.3.1

- **Flight Tracker times are now 24-hour by default, with a toggle.** A "24-hour time" switch inside the Flight Tracker (not a global setting) flips the departure and arrival times, saved-flight rows, and share text between 24-hour and 12-hour format. It remembers your choice, and it defaults to 24-hour.
- **Copy buttons on the flight card's times.** Each time (Scheduled departure, Estimated arrival) has a Copy button next to it that copies the time exactly as shown, ready to paste into a time-conversion tool.

## What's new in 1.3.0

- **PDF Tools' local OCR engine is now PaddleOCR in both editions.** The "Local Engine" option in Make Searchable PDF used to be Tesseract.js in the web edition and ML Kit on Android — two different engines with two different ideas of your document. Both editions now run the same engine: **PaddleOCR (PP-OCRv6, tiny tier) over ONNX Runtime**, with the same model files on both sides. The Android app bundles the models (~6 MB) and runs them on-device; the web edition loads them in-browser on first use. Recognition is line-based, noticeably stronger than the old engines on ordinary documents, and still fully offline once the web edition has its models cached. The Gemini "AI Vision OCR" option is unchanged.
- The selector is renamed to match: **Local Engine · PaddleOCR (Offline)**.
- Under the hood on Android, ML Kit's text-recognition library is gone, replaced by ONNX Runtime (native libraries ship for arm64-v8a and armeabi-v7a only).

## Download and install

### Android

1. Open this repository's **Releases** page.
2. Download the `Toolbox_vX.Y.Z.apk` file from the latest release.
3. Open the downloaded APK on your Android device.
4. If Android asks, allow installs from that source (your browser or file manager), then install.

The Android app requires Android 8.0 (API 26) or newer.

### Web (Windows, Mac, and Linux)

1. **Download [Toolbox_v1.3.16.html](https://github.com/shawnrodis/Toolbox/releases/download/v1.3.16/Toolbox_v1.3.16.html)** — the direct download from the latest release. (The same file also lives in this repository at `web/Toolbox.html`.)
2. Open `Toolbox.html` in any modern browser — double-clicking the file works.

That's all: the web app is a single self-contained HTML file with no install and no build step. It can also be placed on any static hosting service.

## Versioning

The Android app and the web app are two editions of the same app and **share one version number**: a release bumps both together, so `Toolbox_v1.3.16.apk` and `Toolbox_v1.3.16.html` are the same version of Toolbox on each platform. The web edition shows its version at the bottom of its **Settings** page (and in a `version` meta tag in the file); the Android edition shows "Android Edition · Version …" at the bottom of its **Settings** page too, as well as in Android's **Settings → Apps → Toolbox**.

## Updates

Both editions check for new versions themselves. On launch — at most once a day — the app asks this repository's GitHub Releases for the latest version (a single unauthenticated request to `api.github.com`; nothing about you or your data is sent, and there is no analytics). You can also check any time in **Settings → App updates**, where the current and latest versions are shown.

- **Android:** when an update exists, tap **Download & install** — the app downloads the new APK itself and opens Android's installer for you to confirm (Android does not allow sideloaded apps to install silently). Your data carries over, as with any reinstall-over.
- **Web:** when an update exists, the home tab shows a small notice and Settings offers **Download the new version** — a web page can't replace the file it came from, so save the new file and open it; your saved data stays in your browser.

## Add your own API keys

Most of Toolbox works with no keys at all. Two features use a free third-party API key that **you** supply — no keys are built into either edition.

### Flight Tracker — Aviationstack key

1. Sign up for a free API key at [aviationstack.com](https://aviationstack.com/).
2. Open Toolbox and go to **Settings → API Keys**.
3. Paste your key into the **Aviationstack** field and save.

### PDF Tools cloud OCR — Google Gemini keys

1. Get a free API key from [Google AI Studio](https://aistudio.google.com/apikey).
2. Open Toolbox and go to **Settings → API Keys**.
3. Paste the key into **Gemini API Key 1**. If you have a second key, add it under **Gemini API Key 2** — cloud OCR tries Key 1 first and automatically falls over to Key 2.

PDF Tools' offline OCR needs **no key**: both editions run **PaddleOCR** (PP-OCRv6) entirely locally — the Android edition with the models bundled in the app over ONNX Runtime, the web edition in-browser over ONNX Runtime Web (its ~6 MB of models download once, on first OCR use, and are cached by the browser after that). Your keys are kept in the app's local storage on your device (or in your browser's local storage for the web edition); they are never built into the app. If you choose to enable Sync, Toolbox can also carry your saved key settings to *your own* sync server — see the privacy notes below.

## Sync across devices (optional)

Toolbox can optionally keep its settings and tool data in step between your devices, with the newest change winning. Pick whichever backend suits you in **Settings → Sync Across Devices**:

- **Own server** — a small sync server that **you** run yourself: you enter your own server address and a sync token that you choose. No sync server is provided with Toolbox and no server address is built into the app. The complete how-to, including a ready-to-run reference server, is in [SYNC_SERVER.md](SYNC_SERVER.md).
- **Firebase** — no server to run: create a free Firebase project, paste its config into Toolbox, and sign in with an email + password. Your data lives in your own project, readable only by your account. Step-by-step setup is in [FIREBASE_SYNC.md](FIREBASE_SYNC.md).

## Building from source

### Android

You need JDK 17 and the Android SDK (Android Studio provides both):

```sh
./gradlew assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

### Web

Nothing to build — open `web/Toolbox.html` in a browser.

Development history and internal build notes live in [DEV_NOTES.md](DEV_NOTES.md).

## Privacy notes

- Toolbox stores its data locally: on-device storage for the Android app, and your browser's local storage for the web app.
- Toolbox has no hosted backend and no built-in sync address.
- The only network calls Toolbox makes are to services implied by the features you use: currency-rate lookups, Aviationstack (with your key) for flight lookups, Google Gemini (with your key) for cloud OCR — and your own sync backend (your server, or your Firebase project), only if you set one up.
- API keys you enter are not built into the app. Note that if you enable Sync, the synced settings include your saved API-key fields, sent only to the sync backend you configured — so run your sync server somewhere you trust, and protect it as described in [SYNC_SERVER.md](SYNC_SERVER.md), or use your own Firebase project as described in [FIREBASE_SYNC.md](FIREBASE_SYNC.md).

## Credits

- **PaddleOCR** (PP-OCRv6 models) — Copyright (c) PaddlePaddle, Apache License 2.0. The ONNX conversions bundled with the Android app and loaded by the web edition come from the [ppu-paddle-ocr-models](https://github.com/PT-Perkasa-Pilar-Utama/ppu-paddle-ocr-models) repository; the web edition runs them through the MIT-licensed [ppu-paddle-ocr](https://www.npmjs.com/package/ppu-paddle-ocr) library, whose pipeline the Android port mirrors. See `app/src/main/assets/ocr/NOTICE` in this repository.
- **ONNX Runtime** — Copyright (c) Microsoft Corporation, MIT License.

## Donations

Toolbox is free and open source, and it will stay that way.
If it helped you and you'd like to say thanks, donations are
completely optional — any amount is good, and no amount is expected.

- **Venmo:** [@Shawn-Rodis](https://venmo.com/u/Shawn-Rodis)
- **Cash App:** [$ShawnRodis](https://cash.app/$ShawnRodis)

## License

Copyright (C) 2026 Shawn Rodis

Toolbox is free software: you can redistribute it and/or modify it under the terms of the **GNU General Public License v3.0** as published by the Free Software Foundation (see the [LICENSE](LICENSE) file in this repository). It is distributed in the hope that it will be useful, but **without any warranty**. Under the GPL, anyone who distributes a modified version of Toolbox must share their changes under the same license — so Toolbox and everything built on it stay open.
