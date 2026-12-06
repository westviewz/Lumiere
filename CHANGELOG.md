# Changelog

All notable changes to Lumiere are documented in this file.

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
