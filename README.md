<p align="center">
  <img src="art/lumiere.svg" width="88" alt="Lumiere logo" />
</p>

<h1 align="center">Lumiere</h1>

<p align="center">
  Stream and watch videos directly from your Telegram chats on Android (phones, tablets, Android TV, Fire TV) and Windows, even while they are still downloading.
</p>

<p align="center">
  <sub>Unofficial Telegram media player built with Kotlin Multiplatform, Compose, TDLib, and Media3 / libmpv.</sub>
</p>

---

## Overview

Lumiere connects directly to your Telegram account through TDLib (`com.lumiere.app`) with no backend server and no external proxy. Pick any chat, channel, or group and browse only its playable video library (including `.mkv`, `.mp4`, `.avi`, `.ts`, and videos sent as documents).

### Highlights (v1.4.0)

- **Instant offset-based streaming:** Playback begins while files are still downloading, and seeking jumps directly to the requested byte offset without waiting for earlier parts of the file.
- **Centered Home experience:** Phone Home opens with a centered featured hero carousel showing adjacent preview cards, pagination dots, quick-jump pills, Continue watching rows, Favourites, and Saved items.
- **Fluid chat browsing & organization:** Tap to open a chat, long-press (or hold) for the favourite/manage menu, and drag chats to save your own persistent custom order.
- **Wide format playback & speed presets:** Powered on Android by Media3 ExoPlayer with NextLib FFmpeg fallback, discrete playback speed presets (`0.5x`, `0.75x`, `1x`, `1.25x`, `1.5x`, `1.75x`, `2x`, `2.5x`, `3x`) remembered per video/series/chat, Picture-in-Picture, custom subtitle styling, and Google Cast / DLNA support.
- **Designed for Touch & TV:** Adaptive touch interface for phones and tablets plus a dedicated two-column D-pad experience for Android TV, Google TV, and Fire TV (Page/Channel jumping, quick 10s seek, and `CC` subtitle toggle).
- **Windows desktop client (`:desktop`):** Compose Desktop player powered by `libmpv` (`mediamp`), supporting hardware/software decoding, ASS/PGS/VobSub subtitles, and keyboard shortcuts.
- **Privacy & offline library:** Downloads queue, Watch later, cross-session resume positions, PIN and biometric profile lock, and optional TMDB, OMDb, and OpenSubtitles integrations.

## Platforms Included

- **Android 6.0+ (`:app`):** Universal APK (`com.lumiere.app`) for phones, tablets, Android TV, and Fire TV (`arm64-v8a` & `armeabi-v7a`).
- **Windows 10 / 11 x64 (`:desktop`):** Desktop player and MSI installer.
- **Shared Modules:** `:core` (TDLib, storage, settings, streaming engine) and `:ui` (Compose Multiplatform UI, theming, icons).

## Download & Releases

Release builds are published on [GitHub Releases](https://github.com/westviewz/tm-player/releases):

- **Android / Android TV:** `Lumiere-<version>-universal.apk`

### Releasing via GitHub Actions

1. In GitHub **Settings -> Secrets and variables -> Actions**, configure your Telegram API credentials from [my.telegram.org](https://my.telegram.org):
   - `TG_API_ID`
   - `TG_API_HASH`
   - Optional signing & integrations: `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`, `TMDB_API_KEY`, `OMDB_API_KEY`, `OPENSUBTITLES_API_KEY`, `SENTRY_DSN`
2. Push a release tag (for example `v1.4.0`) or run the **Release** workflow manually from the Actions tab.

## Building from Source

### Prerequisites

- **JDK 21**
- **Android SDK** (`compileSdk` 37, configured via `ANDROID_HOME` or `sdk.dir` in `local.properties`)
- Telegram API credentials from [my.telegram.org](https://my.telegram.org) in `local.properties` (see [.env.example](.env.example) for optional keys):

```properties
sdk.dir=C:\\Users\\<you>\\AppData\\Local\\Android\\Sdk
TG_API_ID=1234567
TG_API_HASH=your_api_hash
```

### Commands (Windows PowerShell)

```powershell
# Build Android release APKs (universal + per-ABI)
.\gradlew.bat :app:assembleRelease

# Build Android debug APK
.\gradlew.bat :app:assembleDebug

# Run the Windows desktop app
.\gradlew.bat :desktop:run

# Run unit tests
.\gradlew.bat :core:jvmTest :ui:jvmTest :app:testDebugUnitTest :desktop:test
```

## Legal & License

Lumiere is an unofficial Telegram client. Not affiliated with, endorsed by, or connected to Telegram FZ-LLC. It connects directly to Telegram using the official TDLib API with your own account.

Licensed under [GNU GPL-3.0-or-later](LICENSE), with an [additional permission for OpenSSL](LICENSE-OPENSSL-EXCEPTION.md). Third-party attributions are listed in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
