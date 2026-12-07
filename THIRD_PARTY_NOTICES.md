# Third-party notices

**Lumiere** is a modified fork of [TMPlayer](https://github.com/dracu-lah/TMPlayer) (GNU GPL-3.0-or-later, Copyright (c) 2026 dracu-lah; modified for Lumiere in December 2026). Lumiere is distributed under the GNU General Public License, version 3 or any later version (GPL-3.0-or-later; see [`LICENSE`](LICENSE)). Upstream TMPlayer included an additional permission under GPL-3.0 Section 7 for OpenSSL in [`LICENSE-OPENSSL-EXCEPTION.md`](LICENSE-OPENSSL-EXCEPTION.md) (preserved verbatim; extension to Lumiere's own contributions is pending copyright-holder/legal review).

Lumiere also contains or depends on the third-party components below. Their copyrights remain with their respective authors, and their licence terms continue to apply.

The active project targets are **Android** (phones, tablets, Android TV, and Fire TV; published via GitHub Releases) and the **Windows x64 desktop** source target (`:desktop`; no prebuilt Windows installer is currently published on GitHub Releases). Libraries shared across targets are listed under "Shared".

## Android

### NextLib Media3 Extensions 1.11.1-0.16.0 (patched `-tm4`)

- Author: Anil Kumar Beesetti and contributors
- Licence: GNU General Public License version 3 (GPL-3.0)
- Source: <https://github.com/anilbeesetti/nextlib/tree/v1.11.1-0.16.0>
- Exact commit: `2dc77cd2d9352bc308aa26782f9c77a320df510b`

Release builds of the Android APK compile NextLib from source using `scripts/build-media3ext.sh` with Lumiere/TMPlayer's patch `scripts/media3ext/tmplayer-decoders.patch` applied (`-PtmRequireMedia3ext=true`, output `nextlib-media3ext-1.11.1-0.16.0-tm4.aar`). The patch enables additional LGPL FFmpeg decoders (`mpeg4`, `msmpeg4v2`, `msmpeg4v3`, `vc1`, `mjpeg`, `mpeg1video`, `wmv1`-`wmv3`, `h263`/`h263p`, `flv`, `theora`, `dvvideo`, `svq1`/`svq3`, `vp6`, `rv10`-`rv40`, `cinepak`, `prores`, `ffv1`, `huffyuv`, `utvideo`, WMA family, MP1/MP2, Cook, RealAudio, QCELP, GSM, SIPR, G.723.1, Siren, ATRAC3, Speex, WavPack, TTA, Monkey's Audio, Nellymoser, and LGPL PCM/ADPCM families), adds the JNI container reader `com.lumiere.app.player.demux.FfmpegDemuxNative` over `libavformat`, and adds the light video mode (`dav1d` frame threads, film grain omission, YV12 frame output).

- FFmpeg 9.0.1 (`libavcodec`, `libavutil`, `libswresample`, `libswscale`, and `libavformat` linked into `libmedia3ext.so`): LGPL-3.0-or-later (`--enable-version3`, without `--enable-gpl` or non-free components): <https://ffmpeg.org/releases/ffmpeg-9.0.1.tar.gz>
- dav1d 1.5.4 (AV1 decoder linked statically into `libavcodec`): BSD-2-Clause: <https://github.com/videolan/dav1d/tree/1.5.4>. Copyright (c) 2018-2025 VideoLAN and dav1d authors. Redistribution and use in source and binary forms, with or without modification, are permitted provided that the following conditions are met: (1) Redistributions of source code must retain the above copyright notice, this list of conditions and the following disclaimer; (2) Redistributions in binary form must reproduce the above copyright notice, this list of conditions and the following disclaimer in the documentation and/or other materials provided with the distribution. THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED.
- Mbed TLS 3.6.7: Apache-2.0 or GPL-2.0-or-later (Apache-2.0 selected): <https://github.com/Mbed-TLS/mbedtls/tree/mbedtls-3.6.7>. Built by NextLib's `ffmpeg/setup.sh`; source archive is bundled with the build inputs.

**Corresponding source archive:** `nextlib-corresponding-source-1.11.1-0.16.0-tm4.tar.gz` (attached to each Lumiere GitHub release and reproducible via `scripts/build-nextlib-source.sh`). It contains NextLib commit `2dc77cd2d9352bc308aa26782f9c77a320df510b`, `lumiere/tmplayer-decoders.patch`, standalone rebuild script `lumiere/rebuild-standalone.sh`, FFmpeg 9.0.1, dav1d 1.5.4, Mbed TLS 3.6.7, and verified `SHA256SUMS`.

### TDLib 1.8.67 with OpenSSL 1.1.1w

`tdl-coroutines` 15.0.0 bundles prebuilt Android TDLib 1.8.67 native libraries (`libtdjsonjava.so`), which statically link OpenSSL 1.1.1w.

- OpenSSL 1.1.1w: OpenSSL License and the original SSLeay License (dual licence): <https://www.openssl.org/source/old/1.1.1/openssl-1.1.1w.tar.gz>

As required by the OpenSSL License: This product includes software developed by the OpenSSL Project for use in the OpenSSL Toolkit (<https://www.openssl.org/>). This product includes cryptographic software written by Eric Young (eay@cryptsoft.com).

Because the OpenSSL License is considered incompatible with GPL-3.0, upstream TMPlayer provided [`LICENSE-OPENSSL-EXCEPTION.md`](LICENSE-OPENSSL-EXCEPTION.md), whose terms condition binary distribution on providing Corresponding Source for the parts of OpenSSL used as well as the covered work. Extension of that Section 7 exception to Lumiere's own contributions remains pending copyright-holder/legal review.

**Corresponding source archive:** `tdlib-openssl-corresponding-source-1.8.67-1.1.1w.tar.gz` (attached to each Lumiere GitHub release and reproducible via `scripts/build-tdlib-openssl-source.sh`). It contains OpenSSL 1.1.1w, TDLib 1.8.67 (`bc9c263e2bfee06aaab41e82db51a103376030bc`), `tdl-coroutines` 15.0.0 (`1e21103b4204a9dae060b8f203a4fcc1388cdb3d`), `LICENSE-OPENSSL-EXCEPTION.md`, and verified `SHA256SUMS`.

### Morphe Manager (SessionInstaller adaptation)

- Author: MorpheApp contributors (`https://github.com/MorpheApp/morphe-manager`)
- Licence: GNU General Public License version 3 (GPL-3.0)
- Files: `app/src/main/java/com/lumiere/app/data/SelfInstaller.kt`, `SelfInstallRules.kt`

The PackageInstaller self-update session handling (used only in non-F-Droid builds) adapts Morphe's `SessionInstaller` under GPL-3.0.

### libVLC for Android 3.7.7 (only when built with `-PtmVlc=true`)

An optional second playback engine disabled in standard, CI release, and F-Droid builds.

- Author: VideoLAN and the VLC authors
- Artifact: `org.videolan.android:libvlc-all:3.7.7` (`libVLC 3.0.25`, `libvlc.so`, `libvlcjni.so`, `libc++_shared.so`)
- Licence: GPL-2.0-or-later as distributed (binding LGPL-2.1-or-later; bundled GPL modules include x264, libdvdnav, libdvdread)
- Source: <https://code.videolan.org/videolan/libvlcjni/-/tree/3.7.7> and <https://code.videolan.org/videolan/vlc/-/tree/3.0.25>

### Android libraries

- AndroidX Core, Activity, Compose, TV Material, Lifecycle, Media3 1.11.1, MediaRouter 1.8.1, Leanback, Fragment, Biometric, DataStore, and Annotation: Apache License 2.0: <https://github.com/androidx/androidx>
- Error Prone Annotations: Apache License 2.0: <https://github.com/google/error-prone>
- Sentry Android SDK (`sentry-android-core`) 8.61.0 (off unless enabled in Settings): MIT License, Copyright (c) 2020 Sentry (<https://github.com/getsentry/sentry-java>). Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files, to deal in the Software without restriction, subject to the above copyright notice and this permission notice being included in all copies or substantial portions of the Software, provided "AS IS" without warranty.
- Android desugared library (`desugar_jdk_libs_nio`) 2.1.5: GNU General Public License version 2 with the Classpath Exception: <https://github.com/google/desugar_jdk_libs/tree/73170c345e6a762fc6a1f0301bb15218850023ef> (exact commit `73170c345e6a762fc6a1f0301bb15218850023ef`, `VERSION_JDK11_NIO.txt` = `2.1.5`, source SHA-256 `4cd2faa88ecb2450522fd4f0dcd11d6df878d7197b2276fb35532c50267f7a64`; packaged as `desugar-jdk-libs-corresponding-source-2.1.5.tar.gz` via `scripts/build-desugar-source.sh`; accompanying `desugar_jdk_libs_configuration_nio` 2.1.5 D8 configuration rules are BSD-3-Clause at <https://r8.googlesource.com/r8>).
- Google Play services Cast framework 22.3.1 (`com.google.android.gms:play-services-cast-framework`) and Auth API Phone 18.1.0 (`com.google.android.gms:play-services-auth-api-phone`), included only in non-F-Droid builds (`!fdroidBuild`, omitted when `-PtmFdroid=true`): Proprietary, governed by Google APIs Terms of Service (<https://developers.google.com/terms>) and the Android Software Development Kit License (<https://developer.android.com/studio/terms>). Note: Including proprietary Google Play Services SDKs alongside GPL-3.0 components (`NextLib`, `Morphe`, `TMPlayer`/Lumiere) without Section 7 exceptions from all GPL-3.0 copyright holders is an unresolved licensing issue in default non-F-Droid builds.

### Android font

- Noto Sans Malayalam Regular (`app/src/main/assets/fonts/NotoSansMalayalam-Regular.ttf`): SIL Open Font License 1.1, Copyright 2022 The Noto Project Authors (<https://github.com/notofonts/malayalam>). Full text and copyright lines travel in `assets/fonts/OFL.txt`.

## Desktop (Windows x64 source target)

`:desktop` builds and tests a Windows x64 Compose Desktop target (`mediamp-mpv-runtime-windows-x64` and TDLib `windows/x64/`). **No Windows MSI installer is currently published on Lumiere's GitHub Releases.** If a Windows package is built locally or distributed later, the components below apply and matching Corresponding Source must accompany any distribution.

### mediamp 0.5.2 and Windows x64 mpv runtime

- Author: Open Ani and contributors (`org.openani.mediamp`)
- Licence: Apache License 2.0 (Kotlin libraries): <https://github.com/open-ani/mediamp/tree/v0.5.2>

`mediamp-mpv-runtime-windows-x64` 0.5.2 bundles MSYS2 UCRT64 / built native DLLs (`mpv-natives-windows-x64.txt`):

| Component | Windows x64 | Licence |
|---|---|---|
| mpv (libmpv) | 0.41.0 (`libmpv-2.dll`) | LGPL-2.1-or-later |
| FFmpeg | 8.0.1 (`avcodec-62.dll`, `avformat-62.dll`, `avfilter-11.dll`, `avdevice-62.dll`, `avutil-60.dll`, `swresample-6.dll`, `swscale-9.dll`) | LGPL-2.1-or-later |
| dav1d (static in FFmpeg) | 1.5.4 | BSD-2-Clause |
| libass | 0.17.5 (`libass-9.dll`) | ISC |
| libplacebo | 7.360.1 (`libplacebo-360.dll`) | LGPL-2.1-or-later |
| Little CMS | 2.19.1 (`liblcms2-2.dll`) | MIT |
| FreeType | 2.15.0 (`libfreetype-6.dll`) | FTL or GPL-2.0-or-later |
| FriBidi | 1.0.17 (`libfribidi-0.dll`) | LGPL-2.1-or-later |
| HarfBuzz | 14.6.0 (`libharfbuzz-0.dll`) | MIT |
| Graphite2 | 1.3.15 (`libgraphite2.dll`) | LGPL-2.1-or-later |
| libunibreak | 7.0 (`libunibreak-7.dll`) | Zlib |
| libpng | 1.6.59 (`libpng16-16.dll`) | libpng-2.0 |
| zlib | 1.3.2 (`zlib1.dll`) | Zlib |
| bzip2 | 1.0.8 (`libbz2-1.dll`) | bzip2-1.0.6 |
| Brotli | 1.2.0 (`libbrotlicommon.dll`, `libbrotlidec.dll`) | MIT |
| GLib | 2.90.1 (`libglib-2.0-0.dll`) | LGPL-2.1-or-later |
| PCRE2 | 10.49 (`libpcre2-8-0.dll`) | BSD-3-Clause |
| OpenSSL | 3.6.5 (`libcrypto-3-x64.dll`, `libssl-3-x64.dll`) | Apache-2.0 |
| shaderc (with glslang 16.3.0 & SPIRV-Tools 1.4.363.0) | 2026.4 (`libshaderc_shared.dll`) | Apache-2.0; glslang BSD-3-Clause and others |
| SPIRV-Cross | 1.4.363.0 (`libspirv-cross-c-shared.dll`) | Apache-2.0 |
| Vulkan loader | 1.4.363.0 (`vulkan-1.dll`) | Apache-2.0 |
| libdovi | 3.4.0 (`libdovi.dll`) | MIT |
| Fontconfig | 2.18.3 (`libfontconfig-1.dll`) | HPND-style Fontconfig licence |
| Expat | 2.9.0 (`libexpat-1.dll`) | MIT |
| GNU libintl (gettext) | 1.0 (`libintl-8.dll`) | LGPL-2.1-or-later |
| GNU libiconv | 1.19 (`libiconv-2.dll`) | LGPL-2.1-or-later |
| GCC runtime (`libgcc_s_seh-1.dll`, `libstdc++-6.dll`) | 16.2.0 | GPL-3.0-or-later WITH GCC-exception-3.1 |
| winpthreads | 14.0.0 (`libwinpthread-1.dll`) | MIT and BSD-3-Clause-Clear |

### TDLib and Java runtime (Windows x64)

- TDLib 1.8.67 Windows x64 (`tdl-coroutines`) ships OpenSSL 3.x (Apache-2.0, <https://github.com/openssl/openssl>) and zlib (Zlib).
- Trimmed Eclipse Temurin 21 OpenJDK runtime (`jpackage` Windows MSI target): GNU General Public License version 2 with the Classpath Exception (<https://adoptium.net/>, <https://github.com/adoptium/jdk21u>).

### Desktop libraries

- Compose Multiplatform 1.12.2 and Material 3: Apache License 2.0: <https://github.com/JetBrains/compose-multiplatform>
- Skiko (Skia for Kotlin): Apache License 2.0 (Skiko) and BSD-3-Clause (Skia): <https://github.com/JetBrains/skiko>
- JNA 5.19.1 and JNA Platform: Apache License 2.0 (dual LGPL-2.1 or Apache-2.0): <https://github.com/java-native-access/jna>
- FileKit 0.16.0: MIT: <https://github.com/vinceglb/FileKit> (transitively references `dbus-java` 5.2.0, MIT: <https://github.com/hypfvieh/dbus-java>)
- AppDirs 1.4.0: Apache License 2.0: <https://github.com/harawata/appdirs>
- SLF4J 2.0.20 (`slf4j-nop`): MIT: <https://github.com/qos-ch/slf4j>
- Sentry Java SDK (`sentry`) 8.61.0: MIT: <https://github.com/getsentry/sentry-java>
- jcefmaven 146.0.10 (loader only; Apache-2.0, <https://github.com/jcefmaven/jcefmaven>), JCEF API (BSD-3-Clause), Apache Commons (`Compress`, `IO`, `Codec`, `Lang`: Apache-2.0), Gson (Apache-2.0). JCEF/Chromium native binaries (`me.friwi:jcef-natives-*`, BSD-3-Clause) are **not** bundled and are downloaded only after explicit user consent.

### Desktop UI and subtitle fonts

- Desktop UI fallback subsets (`ui/src/jvmMain/resources/fonts/`): Noto Sans SC, TC, JP, KR (Copyright 2014-2021 Adobe, with Reserved Font Name `'Source'`; family names remain `'Noto Sans ...'`), Noto Sans Devanagari, Bengali, Malayalam, Arabic UI (Copyright The Noto Project Authors): SIL Open Font License 1.1 (`OFL.txt` / `OFL-Noto.txt`).
- Desktop subtitle fonts (`desktop/src/main/resources/subfonts/`): Noto Sans subsets for Tamil, Telugu, Kannada, Sinhala, Gujarati, Gurmukhi, Oriya, Thai, Lao, Myanmar, Khmer, Ethiopic, Georgian, Armenian, and Hebrew: SIL Open Font License 1.1 (`OFL.txt`).

## Shared

- `tdl-coroutines` 15.0.0: Apache License 2.0: <https://github.com/g000sha256/tdl-coroutines/tree/15.0.0> (exact commit `1e21103b4204a9dae060b8f203a4fcc1388cdb3d`)
- TDLib 1.8.67: Boost Software License 1.0: <https://github.com/tdlib/td/tree/bc9c263e2bfee06aaab41e82db51a103376030bc>
- Kotlin standard library, `kotlinx.coroutines`, `kotlinx.serialization`: Apache License 2.0: <https://github.com/JetBrains/kotlin>
- ZXing Core 3.5.4: Apache License 2.0: <https://github.com/zxing/zxing/tree/zxing-3.5.4>
- JetBrains annotations: Apache License 2.0: <https://github.com/JetBrains/java-annotations>
- Gradle Wrapper: Apache License 2.0. Test-only dependencies are not packaged in release binaries.

## Data from online services

Nothing below is bundled in builds; metadata is requested only when online features are enabled and cached locally:

- TMDB (<https://www.themoviedb.org>): This product uses the TMDB API but is not endorsed or certified by TMDB.
- TVmaze (<https://www.tvmaze.com>): CC BY-SA 4.0.
- AniList (<https://anilist.co>): metadata and scores.
- OMDb (<https://www.omdbapi.com>): OMDb data is licensed under **CC BY-NC 4.0** (<https://creativecommons.org/licenses/by-nc/4.0/>), which restricts usage to non-commercial purposes only. Any commercial or monetized distribution requires excluding OMDb or obtaining commercial permission.
- Wikidata (<https://www.wikidata.org>): Wikidata Query Service responses, CC0 1.0 (<https://creativecommons.org/publicdomain/zero/1.0/>).

## Visual assets

- Application logo mark (`art/lumiere.svg`, `desktop/packaging/icons/lumiere.svg`, `ic_logo.xml`, `tv_banner.xml`, `AppLogo.kt`): Original Lumiere artwork created by the project owner, replacing upstream TMPlayer's icon.
- Hugeicons free icons (`@hugeicons/core-free-icons`, Stroke Rounded), MIT License, Copyright (c) 2025 Hugeicons (<https://hugeicons.com>, <https://www.npmjs.com/package/@hugeicons/core-free-icons>): every icon in `TmIcons.kt` and `ic_*.xml` vectors. Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files (the "Software"), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so, subject to the following conditions: The above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software. THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
- TMDB mark (`TmdbLogo.kt`, `Service.kt`): TMDB's official brand logo (<https://www.themoviedb.org/about/logos-attribution>), displayed alongside the required non-endorsement notice.
- Rating badges (`ScoreLogos.kt`): Third-party service marks (IMDb, Rotten Tomatoes, Metacritic, AniList) inherited from upstream TMPlayer (Wikimedia Commons / external mark paths; subject to their owners' respective trademark rules).
- Promo build fixtures (`app/src/promo/`, never included in release builds):
  - `promo_bbb_*.webp`: (c) Blender Foundation, peach.blender.org, CC BY 3.0 (<https://creativecommons.org/licenses/by/3.0/>), via Wikimedia Commons.
  - Unsplash demo photography (`promo_*`): Unsplash License (<https://unsplash.com/license>); photographers and URLs documented in [`docs/promo-art/CREDITS.md`](docs/promo-art/CREDITS.md).

## Licence texts

- GPL-3.0: <https://www.gnu.org/licenses/gpl-3.0.html> (bundled offline in the app and desktop image, and at [`LICENSE`](LICENSE))
- GPL-2.0: <https://www.gnu.org/licenses/old-licenses/gpl-2.0.html>
- LGPL-3.0: <https://www.gnu.org/licenses/lgpl-3.0.html>
- LGPL-2.1: <https://www.gnu.org/licenses/old-licenses/lgpl-2.1.html>
- GCC Runtime Library Exception 3.1: <https://www.gnu.org/licenses/gcc-exception-3.1.html>
- Classpath Exception: <https://openjdk.org/legal/gplv2+ce.html>
- Apache-2.0: <https://www.apache.org/licenses/LICENSE-2.0>
- MIT: <https://opensource.org/license/mit>
- BSD-2-Clause and BSD-3-Clause: <https://opensource.org/license/bsd-2-clause> and <https://opensource.org/license/bsd-3-clause>
- ISC: <https://opensource.org/license/isc-license-txt>
- Zlib: <https://opensource.org/license/zlib>
- FreeType Project License: <https://gitlab.freedesktop.org/freetype/freetype/-/blob/master/docs/FTL.TXT>
- libpng: <http://www.libpng.org/pub/png/src/libpng-LICENSE.txt>
- OpenSSL 1.1.1 (OpenSSL and SSLeay): <https://www.openssl.org/source/license-openssl-ssleay.txt>
- Boost-1.0: <https://www.boost.org/LICENSE_1_0.txt>
- CC BY 3.0 / CC BY 4.0 / CC BY-NC 4.0 / CC BY-SA 4.0: <https://creativecommons.org/licenses/>
- SIL OFL-1.1: <https://openfontlicense.org>
