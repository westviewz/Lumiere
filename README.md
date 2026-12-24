<p align="center">
  <img src="art/lumiere.svg" width="88" alt="Lumiere logo" />
</p>

<h1 align="center">Lumiere</h1>

<p align="center">
  Stream and watch videos directly from your Telegram chats on Android (phones, tablets, Android TV, Fire TV), even while they are still downloading.
</p>

<p align="center">
  <a href="https://github.com/westviewz/Lumiere/releases/download/v1.5.0/Lumiere-1.5.0-universal.apk">
    <img src="art/download-android.png" width="260" alt="Download Lumiere 1.5.0 for Android (universal APK)" />
  </a>
  <br />
  <sub>v1.5.0 · Phones, tablets, Android TV and Fire TV · <a href="https://github.com/westviewz/Lumiere/releases/latest">Latest release</a></sub>
</p>

<p align="center">
  <sub>Unofficial Telegram media player built with Kotlin Multiplatform, Compose, TDLib, and Media3 / FFmpeg (Android) and libmpv (desktop source target). Forked from TMPlayer.</sub>
</p>

---

## Overview

Lumiere connects directly to your Telegram account through TDLib (`com.lumiere.app`) with no backend server and no external proxy. Pick any chat, channel, or group and browse only its playable video library (including `.mkv`, `.mp4`, `.avi`, `.ts`, and videos sent as documents).

### Highlights

- **Instant offset-based streaming:** Playback begins while files are still downloading, and seeking jumps directly to the requested byte offset without waiting for earlier parts of the file.
- **Centered Home experience:** Phone Home opens with a centered featured hero carousel showing adjacent preview cards, pagination dots, quick-jump pills, Continue watching rows, Favourites, and Saved items.
- **Fluid chat browsing & organization:** Tap to open a chat, long-press (or hold) for the favourite/manage menu, and drag chats to save your own persistent custom order.
- **Wide format playback & speed presets:** Powered on Android by Media3 ExoPlayer with Lumiere's patched NextLib FFmpeg extension (`1.11.1-0.16.0-tm4`, extended LGPL FFmpeg decoders + light video mode + `FfmpegDemuxNative`), discrete playback speed presets (`0.5x`, `0.75x`, `1x`, `1.25x`, `1.5x`, `1.75x`, `2x`, `2.5x`, `3x`), Picture-in-Picture, custom subtitle styling, and casting support.
- **Designed for Touch & TV:** Adaptive touch interface for phones and tablets plus a dedicated two-column D-pad experience for Android TV, Google TV, and Fire TV (Page/Channel jumping, quick 10s seek, and `CC` subtitle toggle).
- **Security & local storage hardening (v1.4.1 - v1.4.5):** Per-profile TDLib database key encryption using `AndroidKeyStore` AES-GCM (with provider-generated 12-byte IVs and atomic key replacement) on Android and DPAPI / owner-only storage protection on desktop, encrypted credential persistence, strict HTTPS updater verification, and Android backup exclusions.
- **Privacy & offline library:** Downloads queue, Watch later, cross-session resume positions, PIN and biometric profile lock, and optional TMDB, OMDb, and OpenSubtitles integrations.

## Platforms & Current Distribution

- **Android 6.0+ (`:app`):** Universal APK (`com.lumiere.app`, `arm64-v8a` & `armeabi-v7a`) published on [GitHub Releases](https://github.com/westviewz/Lumiere/releases) for phones, tablets, Android TV, and Fire TV.
  - Default GitHub builds enable standard Cast / SMS consent (`src/cast`); passing `-PtmFdroid=true` produces an F-Droid-compatible build without proprietary Google Play Services or the APK self-updater (`src/nocast`, `src/fdroid`). See **Known Licensing Notice** below.
- **Windows desktop source target (`:desktop`):** Source code and Gradle build tasks (`:desktop:run`, `:desktop:packageMsi`) for Windows 10/11 x64 (`libmpv` via `mediamp`) remain in the repository. **No prebuilt Windows MSI installer is currently published on GitHub Releases.**
- **Shared Modules:** `:core` (TDLib, storage, settings, streaming engine) and `:ui` (Compose Multiplatform UI, theming, offline legal texts).
- **Discontinued upstream targets:** Linux, macOS, iOS/iPadOS, and Web (`webapp/`) targets from upstream TMPlayer are not included or supported in Lumiere.

## Download & Corresponding Source

Release builds and their matching Corresponding Source archives are published on [GitHub Releases](https://github.com/westviewz/Lumiere/releases):

- **Android / Android TV:** `Lumiere-<version>-universal.apk`
- **Corresponding Source archives (attached per release):**
  - `nextlib-corresponding-source-1.11.1-0.16.0-tm4.tar.gz` (NextLib commit `2dc77cd2d9352bc308aa26782f9c77a320df510b`, Lumiere/TMPlayer `-tm4` patch, standalone rebuild script `lumiere/rebuild-standalone.sh`, FFmpeg `9.0.1`, dav1d `1.5.4`, Mbed TLS `3.6.7`, and `SHA256SUMS`; reproducible via `scripts/build-nextlib-source.sh`)
  - `tdlib-openssl-corresponding-source-1.8.67-3.5.10.tar.gz` (OpenSSL `3.5.10`, TDLib `1.8.67`, `tdl-coroutines 15.0.0`, and `SHA256SUMS`; reproducible via `scripts/build-tdlib-openssl-source.sh`)
  - `desugar-jdk-libs-corresponding-source-2.1.5.tar.gz` (`google/desugar_jdk_libs` commit `73170c345e6a762fc6a1f0301bb15218850023ef`, `VERSION_JDK11_NIO.txt = 2.1.5`, and `SHA256SUMS`; reproducible via `scripts/build-desugar-source.sh`)
  - Lumiere application source at the corresponding release Git tag (`https://github.com/westviewz/Lumiere/releases/tag/v<version>`).

### Releasing via GitHub Actions

1. In GitHub **Settings -> Secrets and variables -> Actions**, configure your Telegram API credentials from [my.telegram.org](https://my.telegram.org) and required release signing secret:
   - `TG_API_ID`, `TG_API_HASH`
   - Required for release APKs: `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD` (release builds fail if `KEYSTORE_BASE64` is missing; temporary keys are permitted only for manual non-release test builds)
   - Optional integrations: `TMDB_API_KEY`, `OMDB_API_KEY`, `OPENSUBTITLES_API_KEY`, `SENTRY_DSN`
2. Push a release tag (`vX.Y.Z`) or run the **Release** workflow manually from the Actions tab. The workflow rebuilds TDLib for both ARM ABIs against OpenSSL 3.5.10, verifies the APK contains exactly those libraries, and builds `nextlib-media3ext` `-tm4` from source via `scripts/build-media3ext.sh`, enforces `-PtmRequireMedia3ext=true`, verifies JNI symbols and 16 KB page alignment (`scripts/check-16kb.sh`), and generates the Corresponding Source tarballs.

## Building from Source

### Prerequisites

- **JDK 21**
- **Android SDK** (`compileSdk` 37, configured via `ANDROID_HOME` or `sdk.dir` in `local.properties`)
- For full `-tm4` native decoder builds (`scripts/build-media3ext.sh`): Linux/macOS host with **NDK `25.2.9519653`**, **CMake `3.22.1`**, `curl`, `patch`, `make`, `meson`, `ninja`, `nasm`, and `pkg-config`
- Telegram API credentials from [my.telegram.org](https://my.telegram.org) in `local.properties` (see [.env.example](.env.example) for optional keys):

```properties
sdk.dir=C:\\Users\\<you>\\AppData\\Local\\Android\\Sdk
TG_API_ID=1234567
TG_API_HASH=your_api_hash
```

### Commands (Windows PowerShell)

```powershell
# Build Android release APKs (with prebuilt -tm4 AAR required)
.\gradlew.bat :app:assembleRelease -PtmRequireMedia3ext=true

# Build F-Droid / FOSS variant (excludes proprietary Play Services & self-updater)
.\gradlew.bat :app:assembleRelease -PtmFdroid=true

# Build Android debug APK
.\gradlew.bat :app:assembleDebug

# Run the Windows desktop app locally from source
.\gradlew.bat :desktop:run

# Run unit tests
.\gradlew.bat :core:jvmTest :ui:jvmTest :app:testDebugUnitTest :desktop:test
```

## Legal, Attribution & License

Lumiere is an unofficial Telegram client. Not affiliated with, endorsed by, or connected to Telegram FZ-LLC. It connects directly to Telegram using the official TDLib API with your own account.

### Upstream Attribution & Modification Notice

- **Forked from TMPlayer:** Lumiere is a modified derivative work of [TMPlayer](https://github.com/dracu-lah/TMPlayer), originally licensed under **GNU GPL-3.0-or-later &copy; 2026 dracu-lah**.
- **Modifications:** Modified for **Lumiere** beginning **December 2026** (commit `2adb9967e` on `2026-12-06` and subsequent releases `v1.4.0` - `v1.4.5` in **December 2026**), including Lumiere rebranding (`com.lumiere.app`), Home carousel and browsing UI updates, Android/Windows scope narrowing, and at-rest credential/TDLib database encryption hardening.
- **SessionInstaller Attribution:** Android self-update session handling in [`SelfInstaller.kt`](app/src/main/java/com/lumiere/app/data/SelfInstaller.kt) and [`SelfInstallRules.kt`](app/src/main/java/com/lumiere/app/data/SelfInstallRules.kt) follows `SessionInstaller` from [Morphe Manager](https://github.com/MorpheApp/morphe-manager) (GPL-3.0).
- **Icon Artwork:** Lumiere's application icon and vector mark ([`art/lumiere.svg`](art/lumiere.svg), `ic_logo.xml`, `AppLogo.kt`) are original Lumiere artwork created by the project owner, replacing upstream TMPlayer's icon.

### Software Licence

- Licensed under the [**GNU General Public License, version 3 or later**](LICENSE) (`GPL-3.0-or-later`).
- Upstream TMPlayer granted an additional permission under GPL-3.0 Section 7 for combining TMPlayer with OpenSSL in [`LICENSE-OPENSSL-EXCEPTION.md`](LICENSE-OPENSSL-EXCEPTION.md) (preserved verbatim; extension covering Lumiere-specific contributions is pending copyright-holder/legal review).
- Complete dependency, asset, online service, and corresponding-source details are in [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md).

### Known Licensing Notice (Google Play Services)

Standard non-F-Droid Android builds (`!fdroidBuild`) include proprietary `com.google.android.gms:play-services-cast-framework` and `play-services-auth-api-phone` alongside GPL-3.0 components (`NextLib`, `Morphe`, `TMPlayer`/`Lumiere`). Because neither Lumiere nor upstream TMPlayer can grant a Section 7 exception on behalf of third-party GPL-3.0 copyright holders (`NextLib`, `Morphe`), this combination remains an **unresolved licensing issue** in default builds. The `-PtmFdroid=true` build configuration omits proprietary Google Play Services cleanly.
