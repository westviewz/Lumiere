# Changelog

All notable changes to Lumiere are documented in this file.

## [1.5.0] - 2026-12-20

### Music mode
- Switch between the video library and the dedicated Music experience.
- Browse Telegram music sources, songs, albums, artists, playlists, and language, year, mood and genre collections.
- Indexed search designed for large libraries, with improved title and metadata matching.
- Queue, shuffle, repeat, listening history, offline downloads, artwork and synchronized lyrics when available.
- Lyrics follow playback below the artwork and can be opened in an expanded view.
- Optional Gemini API key for music recommendations. Android includes a dedicated recommendations section and resumable library analysis that identifies language, genre, mood, year and soundtrack from song metadata. An analyzed songs view exposes the results.
- Gemini requests use song metadata and listening taste rather than personal account details.
- Android automatically refreshes selected sources and supports optional cross-device sync of sources, playlists and listening history via Telegram Saved Messages.
- Android Music settings show artwork and lyrics cache sizes and require confirmation before clearing.
- Improved playback controls, compact shuffle controls and prevention of incorrect Telegram profile artwork appearing on songs.

### Windows source target
- Dedicated Music mode, library browsing, indexed search, playback queue, offline listening, lyrics and Gemini recommendations through the desktop app.

## [1.4.7] - 2026-12-13

### Fixes
- **Cross-Device Sync File Reads (`ResumeSync` / `SyncFileDownload`):** Fixed subsequent syncs failing with `"File is not inside the cache"` (`"Telegram didn't answer"`) by validating canonicalized local paths inside the upload or TDLib cache directories, reading completed local sync files directly with `MAX_READ_BYTES` enforcement, coordinating `sweep` cleanup against active reads, and waiting for `UpdateFile` completion when a local file is missing.
- **Lumiere Sync File Naming (`ResumeSync`):** Renamed the Telegram sync attachment and hashtag from `tmplayer-sync.json.gz` (`#TMPlayerSyncFile`) to `lumiere-sync.json.gz` (`#LumiereSyncFile`), automatically recognizing and upgrading existing pinned `tmplayer-sync.json.gz` sync messages in place.
- **Player Lock / Unlock Touch Guard (`PlayerActivity` / `PlayerGestures`):** Prevented trailing `ACTION_MOVE` / `ACTION_UP` events from a hold-to-unlock touch from leaking into `PlayerGestures` and triggering an unintended scrub/seek after unlocking mid-touch.

## [1.4.6] - 2026-12-08

### Licensing, Attribution & Release Packaging
- **Upstream Attribution & Notices:** Restored TMPlayer (`dracu-lah/TMPlayer`, GPL-3.0-or-later, &copy; 2026 dracu-lah) provenance and December 2026 modification notices across `README.md`, `THIRD_PARTY_NOTICES.md`, and in-app About screens; added `Morphe` (GPL-3.0), full `dav1d` BSD-2-Clause and `Sentry` MIT notices, pinned `desugar_jdk_libs_nio 2.1.5` (`73170c345e`), corrected Lumiere icon provenance as original project artwork, restored `docs/promo-art/CREDITS.md`, and pruned obsolete non-shipped platform documentation.
- **Offline GPL-3.0 & OpenSSL Licence Access:** Compiled full `LICENSE` and `LICENSE-OPENSSL-EXCEPTION.md` offline into Android (Phone & TV) and Desktop About screens (`LicenseSource.kt`).
- **NextLib `-tm4` & Corresponding Source Releases:** Updated `.github/workflows/release.yml` to build patched `nextlib-media3ext-1.11.1-0.16.0-tm4.aar`, require `-PtmRequireMedia3ext=true`, verify `FfmpegDemuxNative` JNI symbols in both the AAR and APK, enforce production `KEYSTORE_BASE64` on releases, and generate/attach verified Corresponding Source archives (`nextlib-corresponding-source-1.11.1-0.16.0-tm4.tar.gz` with standalone `lumiere/rebuild-standalone.sh`, `tdlib-openssl-corresponding-source-1.8.67-1.1.1w.tar.gz`, and `desugar-jdk-libs-corresponding-source-2.1.5.tar.gz`) with `SHA256SUMS`.

## [1.4.5] - 2026-12-07

### Security
- **Strict AES-GCM IV & Tag Validation (`AesGcmSecretCodec`):** Enforced exact 12-byte IV length on both encryption and decryption alongside explicit 128-bit GCM authentication-tag checks on provider-generated ciphertexts.
- **Safe Atomic & Fallback Key Replacement (`SecretFiles` / `TdDatabaseKey`):** Removed unsafe target deletion prior to replacement, verified temporary file contents with `FileChannel.force(true)` and owner-only permissions before replacement, added verified backup-and-restore fallback for non-atomic moves, and failed closed when upgrading unsealed `.db.key` / `.db.key.pending` files with `requireSealed = true`.
- **Android Keystore Instrumentation Suite (`AndroidSecretCodecInstrumentationTest`):** Added real `AndroidKeyStore` instrumentation tests covering key generation, caller-IV rejection, fresh 12-byte IV generation, tag tampering, truncated ciphertext, invalid IV lengths, legacy key migration, and key invalidation.

## [1.4.4] - 2026-12-07

### Fixes
- **Android Keystore GCM Encryption (`AndroidSecretCodec` / `AesGcmSecretCodec`):** Fixed `InvalidAlgorithmParameterException` on Android devices when sealing TDLib database keys and local credentials by letting `AndroidKeyStore` generate its randomized 12-byte GCM IV internally (`useProviderIv = true`) instead of passing a caller-supplied `GCMParameterSpec`. Automatically upgrades any unsealed `.db.key` left by earlier versions.

## [1.4.3] - 2026-12-07

Updated all in-app update feed, download, changelog, support, and repository URLs to point directly to `westviewz/Lumiere`.

## [1.4.2] - 2026-12-07

Security remediation release addressing all findings from Security Regression Audit Round 2.

### Security
- **Master Key & Credential Preservation:** Prevented corrupted or unreadable `.master.key` files from being overwritten on desktop (`DesktopSecretCodec`), and preserved locked `enc:v1:` API tokens/credentials across unrelated preference updates until explicit user action (`MetadataStore`, `OnlineSubtitlesStore`).
- **Fail-Closed Encryption & Desktop Keyring Support:** Removed silent plaintext fallbacks across `SecretCodec`, `AndroidSecretCodec`, and Windows DPAPI, enforced owner-only NTFS ACLs (`AclFileAttributeView`) alongside restrictive atomic temp-file creation (`SecretFiles`), integrated macOS Keychain and Linux Secret Service where available, and enabled `DesktopSecretCodec` in `DevPlayerMain`.
- **TDLib Encryption Lifecycle & Concurrency:** Separated unreadable `.db.key` / `.db.key.pending` errors from legacy unencrypted databases, made fresh key persistence failures fatal before database creation, improved `.db.key.pending` recovery safety, and synchronized `TdDatabaseKey.migrateIfNeeded` against `Td` profile switches and restarts.
- **Updater Hardening:** Enforced exact GitHub hostname allowlisting (`UpdateFeed.openHttps`), blocked IP literals and URI userinfo across initial URLs and redirects, stripped sensitive cross-origin redirect headers, capped checksum response sizes (`256 KB`), enforced strict SHA-256 hex validation and fail-closed verification in Android `Updates.download`, and tightened filename/Windows reserved-name checks (`requireSafeFilePart`, `ReleaseAsset.name`).

## [1.4.1] - 2026-12-07

Security hardening and Windows desktop / CI cleanup release.

### Security
- **Android 12+ Backup & Device-Transfer Rules:** Added explicit `data_extraction_rules` and `backup_rules` excluding TDLib databases, DataStore preferences, and local credential files from cloud backups and device-to-device transfers.
- **At-Rest Secret & Database Protection:** Added per-profile TDLib database key sealing (`TdDatabaseKey`) using `AndroidKeyStore` on Android and Windows DPAPI / owner-only key protection on desktop, automatically migrating legacy unencrypted databases and sealing stored API tokens in `OnlineSubtitlesStore` and `MetadataStore`.
- **Updater Hardening:** Enforced strict HTTPS-only requests and redirect checks, filename/path sanitization, and `SHA256SUMS` verification fallback across the Android and desktop updaters (`UpdateFeed`, `Updates`, `SelfUpdate`).

### Desktop & CI
- **Windows Branding Cleanups:** Updated desktop window titles, update/platform strings, Windows packaging workflow, and desktop tests from `TMPlayer` to `Lumiere`.

## [1.4.0] - 2026-12-06

Initial public release of **Lumiere** (`com.lumiere.app`).

### Brand & Identity
- Introduced the **Lumiere** name, `com.lumiere.app` application ID, custom rounded adaptive Android launcher icons, vector mark, desktop icons, and Android TV banners.

### Home, Browse & Navigation
- **Phone Home Carousel:** Centered featured hero carousel with adjacent preview cards, pagination pill indicator, quick-jump section chips, Continue watching, Favourites, and Saved views.
- **Chat List Interactions:** Bordered chat cards with type badges, tinted favourite markers, reliable long-press/stationary-hold menu for starring and managing chats, and smooth drag-to-reorder with persistent custom chat ordering.
- **Android TV / Fire TV:** Two-column focusable layout, top account bar, Page/Channel navigation, and Back-to-top remote ergonomics.

### Playback & Controls
- **Discrete Playback Speeds:** Curated speed presets (`0.5x`, `0.75x`, `1x`, `1.25x`, `1.5x`, `1.75x`, `2x`, `2.5x`, `3x`) remembered cleanly per video, series, or chat.
- **Streaming & Codecs:** Offset-based TDLib video streaming, Media3 ExoPlayer with NextLib FFmpeg fallback, Picture-in-Picture, customizable subtitle styling, and Google Cast / DLNA casting.
- **Desktop (`:desktop`):** Windows Compose Desktop client powered by `libmpv` with keyboard shortcut overlay (`?`), download quit guard, and subtitle/decoder controls.

### Security & Library Management
- **App & Profile Lock:** PIN and biometric unlock support with per-profile controls and encrypted backup/restore.
- **Production Release Ready:** Removed temporary offline demo scaffolding, enabled clean GitHub Releases publishing (`Lumiere-1.4.0-universal.apk`), and verified universal/per-ABI release packaging.
