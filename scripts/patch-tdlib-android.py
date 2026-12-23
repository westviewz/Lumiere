#!/usr/bin/env python3
"""Patch only the native payload of the pinned tdl-coroutines Android AAR."""
import argparse
import hashlib
import io
import pathlib
import urllib.request
import zipfile

VERSION = "15.0.0"
OPENSSL = b"OpenSSL 3.5.10"
ORIGINAL_SHA = "a93f175925e51b2d49319dd266a7b0f321a196b57a1835722723f5d23a5b488f"
ABIS = ("arm64-v8a", "armeabi-v7a")
ARTIFACT = f"tdl-coroutines-android-{VERSION}.aar"
URL = f"https://repo.maven.apache.org/maven2/dev/g000sha256/tdl-coroutines-android/{VERSION}/{ARTIFACT}"


def digest(data):
    return hashlib.sha256(data).hexdigest()


def verify_native(data, abi):
    # ELF header e_machine is little-endian AArch64 (183) or ARM (40).
    expected = {"arm64-v8a": 183, "armeabi-v7a": 40}[abi]
    if data[:4] != b"\x7fELF" or len(data) < 1024 or int.from_bytes(data[18:20], "little") != expected:
        raise ValueError(f"Wrong or invalid ELF binary for {abi}")
    if OPENSSL not in data or b"OpenSSL 1.1.1" in data:
        raise ValueError(f"Unsupported OpenSSL version in {abi}")
    if b"JNI_OnLoad" not in data or b"org/drinkless/tdlib/JsonClient" not in data:
        raise ValueError(f"Missing TDLib JNI interface in {abi}")


def patch(libs, output, original):
    original_data = original.read_bytes() if original else urllib.request.urlopen(URL, timeout=180).read()
    if digest(original_data) != ORIGINAL_SHA:
        raise ValueError("Upstream tdl-coroutines AAR checksum mismatch")
    replacements = {}
    for abi in ABIS:
        data = (libs / abi / "libtdjsonjava.so").read_bytes()
        verify_native(data, abi)
        replacements[f"jni/{abi}/libtdjsonjava.so"] = data
    output.parent.mkdir(parents=True, exist_ok=True)
    temp = output.with_suffix(".tmp")
    with zipfile.ZipFile(io.BytesIO(original_data)) as source, zipfile.ZipFile(temp, "w") as destination:
        if not replacements.keys() <= set(source.namelist()):
            raise ValueError("Upstream AAR native layout changed")
        for entry in source.infolist():
            # Lumiere ships only ARM devices. Leaving other ABIs here would retain old OpenSSL.
            if entry.filename.startswith("jni/") and entry.filename not in replacements:
                continue
            destination.writestr(entry, replacements[entry.filename] if entry.filename in replacements else source.read(entry))
    with zipfile.ZipFile(temp) as archive:
        for name, data in replacements.items():
            if archive.read(name) != data:
                raise ValueError(f"AAR verification failed for {name}")
    temp.replace(output)
    print(f"Patched {output} ({digest(output.read_bytes())})")


def verify_apk(apk, patched):
    with zipfile.ZipFile(apk) as app, zipfile.ZipFile(patched) as aar:
        found = {name for name in app.namelist() if name.endswith("/libtdjsonjava.so")}
        expected = {f"lib/{abi}/libtdjsonjava.so" for abi in ABIS}
        if found != expected:
            raise ValueError(f"Unexpected packaged TDLib ABIs: {found}")
        for abi in ABIS:
            data = app.read(f"lib/{abi}/libtdjsonjava.so")
            verify_native(data, abi)
            # AGP can strip native libraries again, so verify the version and interface above.
            if digest(data) != digest(aar.read(f"jni/{abi}/libtdjsonjava.so")):
                raise ValueError(f"Packaged TDLib differs from the rebuilt library for {abi}")
            print(f"Verified {abi}: {digest(data)}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    make = sub.add_parser("patch")
    make.add_argument("--libs", type=pathlib.Path, required=True)
    make.add_argument("--output", type=pathlib.Path, required=True)
    make.add_argument("--original", type=pathlib.Path)
    verify = sub.add_parser("verify-apk")
    verify.add_argument("--apk", type=pathlib.Path, required=True)
    verify.add_argument("--patched", type=pathlib.Path, required=True)
    args = parser.parse_args()
    if args.command == "patch":
        patch(args.libs, args.output, args.original)
    else:
        verify_apk(args.apk, args.patched)


if __name__ == "__main__":
    main()
