#!/usr/bin/env bash
# Rebuild TDLib's existing JSON/JNI interface against OpenSSL 3.5 LTS for one Android ABI.
set -euo pipefail

abi=${1:?Usage: scripts/build-tdlib-android.sh <arm64-v8a|armeabi-v7a> [output directory]}
case "$abi" in
  arm64-v8a) ssl_target=android-arm64 ;;
  armeabi-v7a) ssl_target=android-arm ;;
  *) echo "Unsupported Android ABI: $abi" >&2; exit 1 ;;
esac

root=$(cd "$(dirname "$0")/.." && pwd)
out=${2:-"$root/build/tdlib-android"}
mkdir -p "$out"
out=$(cd "$out" && pwd)
work="$out/work-$abi"
mkdir -p "$work/downloads"
ndk=${ANDROID_NDK_ROOT:?Set ANDROID_NDK_ROOT to Android NDK r28c}
ndk=$(cd "$ndk" && pwd)
jobs=${JOBS:-2}
ssl_version=3.5.10
td_commit=bc9c263e2bfee06aaab41e82db51a103376030bc
ssl_sha=809c73022dfbda5dc7c6c6908cb838d59cbbace61c02f4e6b5cbf0b3c456ca03
td_sha=b4eb7ed255cbdce826211c9b8f84b05982dce0f02879b833e50020c3bff49576

download() {
  local file=$1 url=$2 sha=$3
  if ! echo "$sha  $file" | sha256sum --check --status; then
    curl --fail --silent --show-error --location --retry 3 -o "$file.part" "$url"
    echo "$sha  $file.part" | sha256sum --check
    mv "$file.part" "$file"
  fi
}

ssl_archive="$work/downloads/openssl-$ssl_version.tar.gz"
td_archive="$work/downloads/td-bc9c263e.tar.gz"
download "$ssl_archive" "https://github.com/openssl/openssl/releases/download/openssl-$ssl_version/openssl-$ssl_version.tar.gz" "$ssl_sha"
download "$td_archive" "https://github.com/tdlib/td/archive/$td_commit.tar.gz" "$td_sha"

ssl_src="$work/openssl-$ssl_version"
td_src="$work/td-$td_commit"
ssl_install="$work/openssl-install"
if [ ! -d "$ssl_src" ]; then tar -xzf "$ssl_archive" -C "$work"; fi
if [ ! -d "$td_src" ]; then tar -xzf "$td_archive" -C "$work"; fi

if [ ! -f "$ssl_install/lib/libcrypto.a" ]; then
  (
    cd "$ssl_src"
    export ANDROID_NDK_ROOT="$ndk" ANDROID_NDK_HOME="$ndk"
    export PATH="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin:$PATH"
    ./Configure "$ssl_target" -D__ANDROID_API__=23 no-shared no-tests \
      -fPIC -ffunction-sections -fdata-sections --prefix="$ssl_install" --libdir=lib
    make -j"$jobs" build_sw
    make install_sw
  )
fi

# First build the code generator on the host, then cross-compile the matching JSON JNI bridge.
export JAVA_HOME=${JAVA_HOME:?Set JAVA_HOME to a JDK}
cmake -S "$td_src/example/android" -B "$work/generate" -GNinja \
  -DTD_ANDROID_JSON_JAVA=ON -DTD_GENERATE_SOURCE_FILES=ON
cmake --build "$work/generate" --parallel "$jobs"
cmake -S "$td_src/example/android" -B "$work/build" -GNinja \
  -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
  -DOPENSSL_ROOT_DIR="$ssl_install" -DOPENSSL_USE_STATIC_LIBS=TRUE \
  -DCMAKE_BUILD_TYPE=RelWithDebInfo -DCMAKE_CXX_FLAGS_RELWITHDEBINFO="-O2 -DNDEBUG -g0" \
  -DANDROID_ABI="$abi" -DANDROID_STL=c++_static -DANDROID_PLATFORM=android-23 \
  -DTD_ANDROID_JSON_JAVA=ON
cmake --build "$work/build" --target tdjni --parallel "$jobs"
native="$work/build/libtdjsonjava.so"
test -s "$native"
tools="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
"$tools/llvm-nm" -D --defined-only "$native" > "$work/exports.txt"
grep -q 'JNI_OnLoad' "$work/exports.txt"
"$tools/llvm-readelf" -d "$native" > "$work/dynamic.txt"
if grep -E 'NEEDED.*lib(crypto|ssl)\.so' "$work/dynamic.txt"; then
  echo "OpenSSL must be statically linked" >&2; exit 1
fi
strings "$native" > "$work/strings.txt"
grep -Fq "OpenSSL $ssl_version" "$work/strings.txt"
grep -Fq 'org/drinkless/tdlib/JsonClient' "$work/strings.txt"
if grep -Fq 'OpenSSL 1.1.1' "$work/strings.txt"; then
  echo "Old OpenSSL version found in TDLib" >&2; exit 1
fi
mkdir -p "$out/libs/$abi"
cp "$native" "$out/libs/$abi/libtdjsonjava.so"
sha256sum "$out/libs/$abi/libtdjsonjava.so"
