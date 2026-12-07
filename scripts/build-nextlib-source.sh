#!/usr/bin/env bash
# Builds nextlib-corresponding-source-1.11.1-0.16.0-tm4.tar.gz: the complete Corresponding Source
# of the patched FFmpeg extension that Lumiere's Android release bundles through nextlib-media3ext
# 1.11.1-0.16.0 (io.github.anilbeesetti, by Anil Kumar Beesetti, GPL-3.0).
#
# Adapts upstream TMPlayer's build-nextlib-source.sh (dracu-lah/TMPlayer) for Lumiere
# (westviewz/Lumiere). The "-tm4" suffix matches TM_REVISION in scripts/build-media3ext.sh.
#
# The output archive is standalone: unpacking nextlib-corresponding-source-1.11.1-0.16.0-tm4.tar.gz
# and running `lumiere/rebuild-standalone.sh` rebuilds nextlib-media3ext-1.11.1-0.16.0-tm4.aar
# directly from the bundled upstream tarballs and patch without requiring a Lumiere checkout.
#
# Usage: scripts/build-nextlib-source.sh [output dir]   (default: build/nextlib-source)
set -euo pipefail

VERSION="1.11.1-0.16.0"
COMMIT="2dc77cd2d9352bc308aa26782f9c77a320df510b"
REVISION="$(sed -n 's/^TM_REVISION="\(.*\)"$/\1/p' "$(dirname -- "$0")/build-media3ext.sh" | tr -d '\r')"
[ -n "$REVISION" ] || { echo "no TM_REVISION in scripts/build-media3ext.sh" >&2; exit 1; }
NAME="nextlib-corresponding-source-$VERSION-$REVISION"
TREE="nextlib-$VERSION"

root=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
out="${1:-$root/build/nextlib-source}"
mkdir -p "$out"
out=$(cd "$out" && pwd)
cache="$out/downloads"
stage="$out/$NAME"

# Refuse version drift between libs.versions.toml and this archive script.
used="$(sed -n 's/^nextlib = "\(.*\)"$/\1/p' "$root/gradle/libs.versions.toml" | tr -d '\r')"
if [ "$used" != "$VERSION" ]; then
  echo "nextlib is $used in gradle/libs.versions.toml, but this script covers $VERSION" >&2
  exit 1
fi

github="https://github.com"

manifest() {
  cat <<EOF
e80b3c90a3a72611f6ef62edc91255343da9eca0dbd7283049ebd751f88cc1b9 nextlib-${COMMIT:0:8}.tar.gz $github/anilbeesetti/nextlib/archive/$COMMIT.tar.gz
657dbf258cce6c0681714b6e40b8ca69e988c67ecfc2f7aab47574e6ebaceb38 ffmpeg-9.0.1.tar.gz https://ffmpeg.org/releases/ffmpeg-9.0.1.tar.gz
a1d5b63d2d38ec9bd03acf643caa51fa22edd1e89c5a109c4807717216bbec07 dav1d-1.5.4.tar.gz $github/videolan/dav1d/archive/refs/tags/1.5.4.tar.gz
a7e8bcbec0e6f761b4af24f25677626b35f762f68eef79c08677a363212d11f6 mbedtls-3.6.7.tar.bz2 $github/Mbed-TLS/mbedtls/releases/download/mbedtls-3.6.7/mbedtls-3.6.7.tar.bz2
EOF
}

mkdir -p "$cache"
while read -r sum file url; do
  [ -n "$sum" ] || continue
  if [ ! -f "$cache/$file" ] || ! echo "$sum  $cache/$file" | sha256sum --check --status; then
    echo "fetching $file"
    curl --fail --silent --show-error --location --retry 3 --max-time 1800 -o "$cache/$file.part" "$url"
    mv "$cache/$file.part" "$cache/$file"
  fi
  if ! echo "$sum  $cache/$file" | sha256sum --check --status; then
    echo "SHA-256 mismatch for $file from $url" >&2
    exit 1
  fi
done < <(manifest)

rm -rf "$stage"
mkdir -p "$stage"
tar -xzf "$cache/nextlib-${COMMIT:0:8}.tar.gz" -C "$stage"
mv "$stage/nextlib-$COMMIT" "$stage/$TREE"
test "$(sed -n 's/^FFMPEG_VERSION=//p' "$stage/$TREE/ffmpeg/setup.sh")" = "9.0.1"
test "$(sed -n 's/^DAV1D_VERSION=//p' "$stage/$TREE/ffmpeg/setup.sh")" = "1.5.4"
test "$(sed -n 's/^MBEDTLS_VERSION=//p' "$stage/$TREE/ffmpeg/setup.sh")" = "3.6.7"

# Verify the -tm4 patch still applies cleanly to this exact upstream tree.
norm_patch="$stage/check.patch"
sed 's/\r$//' "$root/scripts/media3ext/tmplayer-decoders.patch" > "$norm_patch"
patch -d "$stage/$TREE" -p1 --dry-run --silent < "$norm_patch"
rm -f "$norm_patch"

# Lumiere's patch, repo helper script, and standalone rebuild script (with LF endings).
mkdir -p "$stage/$TREE/lumiere"
sed 's/\r$//' "$root/scripts/media3ext/tmplayer-decoders.patch" > "$stage/$TREE/lumiere/tmplayer-decoders.patch"
sed 's/\r$//' "$root/scripts/build-media3ext.sh" > "$stage/$TREE/lumiere/build-media3ext.sh"

cat > "$stage/$TREE/lumiere/rebuild-standalone.sh" <<'EOF'
#!/usr/bin/env bash
# Standalone rebuild script for Lumiere's patched nextlib-media3ext AAR directly from this unpacked
# corresponding-source directory (no Lumiere checkout or upstream network fetch required).
#
# Requirements: JDK 17+, Android SDK ($ANDROID_HOME) with NDK 25.2.9519653 and CMake 3.22.1,
# curl/tar/patch/make/meson/ninja/nasm/pkg-config, and sha256sum.
#
# Usage: ANDROID_HOME=/path/to/Android/Sdk ./lumiere/rebuild-standalone.sh
set -euo pipefail

tree=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
upstream="$tree/upstream-sources"

if [ -z "${ANDROID_HOME:-}" ] && [ -f "$tree/local.properties" ]; then
  ANDROID_HOME="$(sed -n 's/^sdk\.dir=//p' "$tree/local.properties" | tr -d '\r')"
fi
: "${ANDROID_HOME:?Set ANDROID_HOME or create local.properties with sdk.dir=...}"
export ANDROID_HOME

(cd "$upstream" && sha256sum -c SHA256SUMS)

mkdir -p "$tree/ffmpeg/sources"
[ -d "$tree/ffmpeg/sources/ffmpeg-9.0.1" ] || tar -xzf "$upstream/ffmpeg-9.0.1.tar.gz" -C "$tree/ffmpeg/sources"
[ -d "$tree/ffmpeg/sources/dav1d-1.5.4" ] || tar -xzf "$upstream/dav1d-1.5.4.tar.gz" -C "$tree/ffmpeg/sources"
[ -d "$tree/ffmpeg/sources/mbedtls-3.6.7" ] || tar -xjf "$upstream/mbedtls-3.6.7.tar.bz2" -C "$tree/ffmpeg/sources"

if [ ! -f "$tree/media3ext/src/main/cpp/ffdemux.cpp" ]; then
  patch -d "$tree" -p1 --forward --silent < "$tree/lumiere/tmplayer-decoders.patch"
fi

grep -q 'wmapro wmalossless' "$tree/ffmpeg/setup.sh" || { echo "patch verification failed (setup.sh)" >&2; exit 1; }
[ -f "$tree/media3ext/src/main/cpp/ffdemux.cpp" ] || { echo "patch verification failed (ffdemux.cpp)" >&2; exit 1; }

printf 'sdk.dir=%s\n' "$ANDROID_HOME" > "$tree/local.properties"
chmod +x "$tree/gradlew" "$tree/ffmpeg/setup.sh"
"$tree/gradlew" -p "$tree" --no-daemon --max-workers="${JOBS:-4}" :media3ext:assembleRelease

out_aar="$tree/nextlib-media3ext-1.11.1-0.16.0-tm4.aar"
cp "$tree/media3ext/build/outputs/aar/media3ext-release.aar" "$out_aar"
echo "wrote $out_aar ($(du -h "$out_aar" | cut -f1))"
EOF
chmod +x "$stage/$TREE/lumiere/build-media3ext.sh" "$stage/$TREE/lumiere/rebuild-standalone.sh"

upstream="$stage/$TREE/upstream-sources"
mkdir -p "$upstream"
manifest | tail -n +2 | while read -r sum file url; do
  ln -f "$cache/$file" "$upstream/$file" 2>/dev/null || cp "$cache/$file" "$upstream/$file"
done
manifest | tail -n +2 | awk '{ print $1 "  " $2 }' > "$upstream/SHA256SUMS"

cat > "$upstream/README.md" <<EOF
# Corresponding source for the FFmpeg extension in Lumiere's Android build

Lumiere (<https://github.com/westviewz/Lumiere>, forked from TMPlayer <https://github.com/dracu-lah/TMPlayer>,
GNU GPL-3.0-or-later) bundles \`nextlib-media3ext\` $VERSION (\`io.github.anilbeesetti\`, by Anil Kumar
Beesetti, GPL-3.0) patched with \`../lumiere/tmplayer-decoders.patch\` (revision \`$REVISION\`).

The parent directory (\`../\`) holds the unmodified NextLib source tree at tag \`v$VERSION\` (commit \`$COMMIT\`).

## Standalone Rebuild (Without Lumiere Repository)

Requires Linux/macOS with JDK 17+, Android SDK (\`ndk;25.2.9519653\`, \`cmake;3.22.1\`), \`tar\`, \`patch\`,
\`make\`, \`meson\`, \`ninja\`, \`nasm\`, \`pkg-config\`, and \`sha256sum\`.

From the unpacked \`$TREE/\` directory:

\`\`\`bash
ANDROID_HOME=/path/to/Android/Sdk ./lumiere/rebuild-standalone.sh
\`\`\`

That script verifies \`upstream-sources/SHA256SUMS\`, extracts FFmpeg/dav1d/Mbed TLS into
\`ffmpeg/sources/\` (offline), applies \`lumiere/tmplayer-decoders.patch\`, and runs NextLib's bundled
\`./gradlew :media3ext:assembleRelease\` to produce \`nextlib-media3ext-$VERSION-$REVISION.aar\`.

## What the \`$REVISION\` Patch Adds

- Additional LGPL FFmpeg decoders (MPEG-4 Part 2, MS MPEG-4, VC-1, MJPEG, MPEG-1, WMV, H.263, FLV,
  Theora, DV, SVQ1/3, VP6, RealVideo, Cinepak, ProRes, FFV1, Huffyuv, Ut Video, WMA/MP1/MP2/Cook/RA/etc.)
- JNI container reader (\`com.lumiere.app.player.demux.FfmpegDemuxNative\` / \`ffdemux.cpp\`) over \`libavformat\`
- Light video mode (\`fflight.h\`, dav1d frame threads, film grain option, YV12 frames)

## Bundled Upstream Archives (\`SHA256SUMS\`)

| Component | Version | Licence | File |
|---|---|---|---|
| FFmpeg (\`libavcodec\`, \`libavutil\`, \`libswresample\`, \`libswscale\`, \`libavformat\`) | 9.0.1 | LGPL-3.0-or-later (\`--enable-version3\`, no \`--enable-gpl\`, no non-free) | \`ffmpeg-9.0.1.tar.gz\` |
| dav1d (static inside \`libavcodec\`) | 1.5.4, commit \`54706fc6\` | BSD-2-Clause | \`dav1d-1.5.4.tar.gz\` |
| Mbed TLS (FFmpeg TLS protocol) | 3.6.7 | Apache-2.0 or GPL-2.0-or-later | \`mbedtls-3.6.7.tar.bz2\` |

Check \`SHA256SUMS\` with \`sha256sum -c SHA256SUMS\`. Lumiere's application source is hosted at
<https://github.com/westviewz/Lumiere>, and upstream TMPlayer's source is at <https://github.com/dracu-lah/TMPlayer>.
EOF

tar -C "$stage" --owner=0 --group=0 --numeric-owner --sort=name --mtime='2026-09-13 00:00Z' \
  -cf - "$TREE" | gzip -n > "$out/$NAME.tar.gz"
(cd "$out" && sha256sum "$NAME.tar.gz" > "$NAME.tar.gz.sha256")
echo "wrote $out/$NAME.tar.gz ($(du -h "$out/$NAME.tar.gz" | cut -f1))"
cat "$out/$NAME.tar.gz.sha256"
