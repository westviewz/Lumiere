#!/usr/bin/env bash
# Builds desugar-jdk-libs-corresponding-source-2.1.5.tar.gz: pinned upstream source for
# com.android.tools:desugar_jdk_libs_nio:2.1.5 (GPL-2.0 WITH Classpath-exception-2.0) at
# google/desugar_jdk_libs commit 73170c345e6a762fc6a1f0301bb15218850023ef.
#
# Usage: scripts/build-desugar-source.sh [output dir]   (default: build/desugar-source)
set -euo pipefail

VERSION="2.1.5"
COMMIT="73170c345e6a762fc6a1f0301bb15218850023ef"
SHA256="4cd2faa88ecb2450522fd4f0dcd11d6df878d7197b2276fb35532c50267f7a64"
ARCHIVE="desugar_jdk_libs-${COMMIT:0:8}.tar.gz"
URL="https://github.com/google/desugar_jdk_libs/archive/$COMMIT.tar.gz"
NAME="desugar-jdk-libs-corresponding-source-$VERSION"

root=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
out="${1:-$root/build/desugar-source}"
mkdir -p "$out"
out=$(cd "$out" && pwd)
cache="$out/downloads"
stage="$out/$NAME"

used="$(sed -n 's/^desugarJdkLibs = "\(.*\)"$/\1/p' "$root/gradle/libs.versions.toml" | tr -d '\r')"
if [ "$used" != "$VERSION" ]; then
  echo "desugarJdkLibs is $used in gradle/libs.versions.toml, but this script covers $VERSION" >&2
  exit 1
fi

mkdir -p "$cache"
if [ ! -f "$cache/$ARCHIVE" ] || ! echo "$SHA256  $cache/$ARCHIVE" | sha256sum --check --status; then
  echo "fetching $ARCHIVE"
  curl --fail --silent --show-error --location --retry 3 --max-time 1800 -o "$cache/$ARCHIVE.part" "$URL"
  mv "$cache/$ARCHIVE.part" "$cache/$ARCHIVE"
fi
if ! echo "$SHA256  $cache/$ARCHIVE" | sha256sum --check --status; then
  echo "SHA-256 mismatch for $ARCHIVE from $URL" >&2
  exit 1
fi

rm -rf "$stage"
mkdir -p "$stage"
tar -xzf "$cache/$ARCHIVE" -C "$stage"
TREE="$stage/desugar_jdk_libs-$COMMIT"
ver="$(sed -n 's/^[0-9]/&/p' "$TREE/VERSION_JDK11_NIO.txt" | head -n 1 | tr -d '\r')"
if [ "$ver" != "$VERSION" ]; then
  echo "VERSION_JDK11_NIO.txt is '$ver', expected '$VERSION'" >&2
  exit 1
fi

cp "$TREE/LICENSE" "$stage/LICENSE"
cp "$TREE/ADDITIONAL_LICENSE_INFO" "$stage/ADDITIONAL_LICENSE_INFO"
rm -rf "$TREE"
ln -f "$cache/$ARCHIVE" "$stage/$ARCHIVE" 2>/dev/null || cp "$cache/$ARCHIVE" "$stage/$ARCHIVE"
echo "$SHA256  $ARCHIVE" > "$stage/SHA256SUMS"

cat > "$stage/README.md" <<EOF
# Corresponding source for desugar_jdk_libs_nio $VERSION

Lumiere's Android APK desugars Java APIs via \`com.android.tools:desugar_jdk_libs_nio:$VERSION\`
(\`GNU General Public License, version 2, with the Classpath Exception\`).

- Repository: <https://github.com/google/desugar_jdk_libs>
- Pinned commit: \`$COMMIT\` (\`VERSION_JDK11_NIO.txt\` = \`$VERSION\`)
- Source archive: \`$ARCHIVE\` (SHA-256 \`$SHA256\`)

Verify archive integrity with \`sha256sum -c SHA256SUMS\`. See \`LICENSE\` and \`ADDITIONAL_LICENSE_INFO\`.
EOF

tar -C "$out" --owner=0 --group=0 --numeric-owner --sort=name --mtime='2025-02-14 08:44Z' \
  -cf - "$NAME" | gzip -n > "$out/$NAME.tar.gz"
(cd "$out" && sha256sum "$NAME.tar.gz" > "$NAME.tar.gz.sha256")
echo "wrote $out/$NAME.tar.gz ($(du -h "$out/$NAME.tar.gz" | cut -f1))"
cat "$out/$NAME.tar.gz.sha256"
