#!/usr/bin/env bash
# Builds tdlib-openssl-corresponding-source-1.8.67-3.5.10.tar.gz: the Corresponding Source for
# OpenSSL 3.5.10 (statically linked inside libtdjsonjava.so on Android) alongside the exact TDLib
# 1.8.67 and tdl-coroutines 15.0.0 source revisions shipped in Lumiere's Android APK.
#
# Required by LICENSE-OPENSSL-EXCEPTION.md ("Corresponding Source for a non-source form of such a
# combination shall include the source code for the parts of OpenSSL used as well as that of the
# covered work").
#
# Usage: scripts/build-tdlib-openssl-source.sh [output dir]   (default: build/tdlib-openssl-source)
set -euo pipefail

TDL_VERSION="15.0.0"
TDLIB_VERSION="1.8.67"
OPENSSL_VERSION="3.5.10"
TDL_COMMIT="1e21103b4204a9dae060b8f203a4fcc1388cdb3d"
TD_COMMIT="bc9c263e2bfee06aaab41e82db51a103376030bc"
NAME="tdlib-openssl-corresponding-source-$TDLIB_VERSION-$OPENSSL_VERSION"

root=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
out="${1:-$root/build/tdlib-openssl-source}"
mkdir -p "$out"
out=$(cd "$out" && pwd)
cache="$out/downloads"
stage="$out/$NAME"

used="$(sed -n 's/^tdl = "\(.*\)"$/\1/p' "$root/gradle/libs.versions.toml" | tr -d '\r')"
if [ "$used" != "$TDL_VERSION" ]; then
  echo "tdl is $used in gradle/libs.versions.toml, but this script covers $TDL_VERSION" >&2
  exit 1
fi

manifest() {
  cat <<EOF
809c73022dfbda5dc7c6c6908cb838d59cbbace61c02f4e6b5cbf0b3c456ca03 openssl-3.5.10.tar.gz https://github.com/openssl/openssl/releases/download/openssl-3.5.10/openssl-3.5.10.tar.gz
b4eb7ed255cbdce826211c9b8f84b05982dce0f02879b833e50020c3bff49576 td-bc9c263e.tar.gz https://github.com/tdlib/td/archive/$TD_COMMIT.tar.gz
f632f0b04b2b3ce43a0bfb4721ca076bf0b46366f76f7fb6e7b1d199b034f3a6 tdl-coroutines-15.0.0.tar.gz https://github.com/g000sha256/tdl-coroutines/archive/$TDL_COMMIT.tar.gz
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
manifest | while read -r sum file url; do
  [ -n "$sum" ] || continue
  ln -f "$cache/$file" "$stage/$file" 2>/dev/null || cp "$cache/$file" "$stage/$file"
done
manifest | awk '{ print $1 "  " $2 }' > "$stage/SHA256SUMS"
cp "$root/scripts/build-tdlib-android.sh" "$stage/build-tdlib-android.sh"
cp "$root/scripts/patch-tdlib-android.py" "$stage/patch-tdlib-android.py"
cp "$root/LICENSE" "$stage/LICENSE"
cp "$root/LICENSE-OPENSSL-EXCEPTION.md" "$stage/LICENSE-OPENSSL-EXCEPTION.md"

cat > "$stage/README.md" <<EOF
# Corresponding source for OpenSSL 3.5.10 and TDLib 1.8.67 in Lumiere

Lumiere's Android APK integrates Telegram via \`dev.g000sha256:tdl-coroutines:$TDL_VERSION\` (Apache-2.0),
with locally rebuilt \`libtdjsonjava.so\` binaries compiled from TDLib $TDLIB_VERSION (Boost-1.0)
statically linking OpenSSL $OPENSSL_VERSION (Apache-2.0).

| Component | Version / Commit | Licence | File |
|---|---|---|---|
| OpenSSL | \`$OPENSSL_VERSION\` | Apache-2.0 | \`openssl-3.5.10.tar.gz\` |
| TDLib | \`$TDLIB_VERSION\` (\`$TD_COMMIT\`) | Boost-1.0 | \`td-bc9c263e.tar.gz\` |
| tdl-coroutines | \`$TDL_VERSION\` (\`$TDL_COMMIT\`) | Apache-2.0 | \`tdl-coroutines-15.0.0.tar.gz\` |

See \`LICENSE\` and \`LICENSE-OPENSSL-EXCEPTION.md\`. Verify archives with \`sha256sum -c SHA256SUMS\`.
EOF

tar -C "$out" --owner=0 --group=0 --numeric-owner --sort=name --mtime='2026-09-13 00:00Z' \
  -cf - "$NAME" | gzip -n > "$out/$NAME.tar.gz"
(cd "$out" && sha256sum "$NAME.tar.gz" > "$NAME.tar.gz.sha256")
echo "wrote $out/$NAME.tar.gz ($(du -h "$out/$NAME.tar.gz" | cut -f1))"
cat "$out/$NAME.tar.gz.sha256"
