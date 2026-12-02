#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Builds the native core and the debug APK.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
NDK_VERSION="${NDK_VERSION:-27.2.12479018}"
export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/$NDK_VERSION}"
if [ -d "/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home" ]; then
  export JAVA_HOME="${JAVA_HOME:-/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home}"
fi

cd "$ROOT"
cargo ndk -t arm64-v8a --platform 26 -o android/app/src/main/jniLibs build --release -p peleng-core

cd "$ROOT/android"
./gradlew :app:assembleDebug

mkdir -p "$ROOT/dist"
cp app/build/outputs/apk/debug/app-debug.apk "$ROOT/dist/peleng-debug.apk"
ls -lh "$ROOT/dist/peleng-debug.apk"
