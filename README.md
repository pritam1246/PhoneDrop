# PhoneDrop

Share files, links and text between a Mac and an Android phone over your local network — an AirDrop-style bridge with no cloud and no accounts.

- **Mac → phone:** drop files on the Mac page, or send text / your Mac clipboard.
- **Phone → Mac:** text and links land directly on the Mac clipboard (with a notification); files are saved to `~/Downloads/PhoneDrop`.
- Everything stays on your Wi‑Fi (or your phone's hotspot). No internet needed.

## Requirements

- macOS with Python 3 (no extra packages)
- An Android phone with Chrome, on the same network as the Mac

## Start

Double-click **Start PhoneDrop.command** in Finder, or run:

```bash
./"Start PhoneDrop.command"
```

The Mac page opens at <http://localhost:8765>. Scan its QR code with the phone (works offline: the QR is drawn with macOS's built-in CoreImage), then in Chrome tap ⋮ → **Add to Home screen**.

The first time, allow incoming connections if macOS asks.

## Send from Terminal

```bash
./sendtophone photo.jpg report.pdf
./sendtophone -t "https://example.com"
```

## How it works

- `server.py` — a small HTTP server on port 8765 (`PHONEDROP_PORT` to change). Requests from the Mac itself are trusted; the phone needs the access key from the QR code, stored afterwards in a cookie.
- `index.html` — one page for both devices; it adapts to whether it's opened on the Mac or the phone.
- The Mac advertises itself over Bonjour (`_phonedrop._tcp`) and shows a 6-digit pairing code (`POST /api/pair`), which the Android app uses to find and pair with the Mac.
- Private state (access key, shared-items list, files offered to the phone) lives in `data/`, which is not committed.

## Limits

- The Mac must be running PhoneDrop while you share.
- Office, hotel and guest Wi‑Fi often block devices from reaching each other; home Wi‑Fi or a phone hotspot work.
- Chrome blocks clipboard reading on local pages, so on the phone you may need to long-press → Paste before sending.

## Android app

The `android/` folder holds a small native app (no Gradle, no Android Studio needed to build) that:

- **Finds the Mac by itself** on any Wi‑Fi or hotspot (Bonjour, plus a quick scan of the local network), so there's no QR code to scan.
- **Pairs once:** enter the 6-digit code shown on the Mac page.
- Adds **Send to Mac** to Android's Share menu, for links, text, photos and files from any app.
- Shows the same PhoneDrop page, with clipboard access and downloads saved to `Downloads/PhoneDrop`.

Build it (needs Java 17 and the Android SDK with `platforms;android-35` and `build-tools;35.0.0`):

```bash
./android/build.sh
```

Then send `android/PhoneDrop.apk` to the phone (for example with `./sendtophone android/PhoneDrop.apk`), open it, and allow installing apps from your browser or Files app when Android asks.
