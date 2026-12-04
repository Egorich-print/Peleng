#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Builds the release APK and the region package, then prints the asset table.
#
# Usage: VERSION=0.6.0 VERSION_CODE=9 PKG_VERSION=5 ./scripts/release.sh
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
VERSION="${VERSION:-0.6.0}"
VERSION_CODE="${VERSION_CODE:-9}"
PKG_VERSION="${PKG_VERSION:-5}"
PKG_NAME="${PKG_NAME:-moscow-oblast}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
NDK_VERSION="${NDK_VERSION:-27.2.12479018}"
export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/$NDK_VERSION}"
if [ -d "/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home" ]; then
  export JAVA_HOME="${JAVA_HOME:-/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home}"
fi

cd "$ROOT"
echo "== native core"
cargo ndk -t arm64-v8a --platform 26 -o android/app/src/main/jniLibs build --release -p peleng-core

echo "== release APK $VERSION ($VERSION_CODE)"
cd "$ROOT/android"
./gradlew :app:assembleRelease -PversionCode="$VERSION_CODE" -PversionName="$VERSION"

mkdir -p "$ROOT/dist"
APK="$ROOT/dist/peleng-$VERSION-arm64-v8a.apk"
cp app/build/outputs/apk/release/app-release.apk "$APK"

echo "== region package v$PKG_VERSION"
ZIP="$ROOT/dist/peleng-${PKG_NAME}-v$PKG_VERSION.zip"
python3 - "$ROOT/data/pkg" "$ZIP" "$PKG_NAME" "$PKG_VERSION" <<'PY'
import hashlib, json, os, sys, time, zipfile

src, out, name, version = sys.argv[1], sys.argv[2], sys.argv[3], int(sys.argv[4])
files = ["moscow.pmtiles", "places.db", "walk.bin", "metro.geojson", "metro.lines.json"]
meta = {}
for f in files:
    path = os.path.join(src, f)
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    meta[f] = {"bytes": os.path.getsize(path), "sha256": h.hexdigest()}

manifest = {
    "package": name,
    "version": version,
    "built": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
    "bbox": [55.40, 36.80, 56.10, 38.20],
    "data": "OpenStreetMap, ODbL 1.0",
    "files": meta,
}
with open(os.path.join(src, "manifest.json"), "w") as fh:
    json.dump(manifest, fh, indent=2)

with zipfile.ZipFile(out, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as z:
    z.write(os.path.join(src, "manifest.json"), "manifest.json")
    for f in files:
        z.write(os.path.join(src, f), f)
print("manifest version:", version)
PY

echo "== artifacts"
cd "$ROOT"
for f in "$APK" "$ZIP"; do
  bytes=$(stat -f%z "$f")
  sha=$(shasum -a 256 "$f" | cut -d' ' -f1)
  echo "$(basename "$f")  $bytes  $sha"
done
