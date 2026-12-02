#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Installs the APK and the Moscow package on a connected phone.
# The app must create its external files dir itself, otherwise Android's FUSE
# layer hides a directory created by the shell.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APK="${APK:-$ROOT/dist/peleng-0.1.0-arm64-v8a.apk}"
PKG="${PKG:-dev.peleng.app}"
SRC="${SRC:-$ROOT/data/pkg}"
DEST="/sdcard/Android/data/$PKG/files/pkg"

if ! adb get-state >/dev/null 2>&1; then
  echo "нет подключённого устройства: adb devices" >&2
  exit 1
fi

if [ -f "$APK" ]; then
  adb install -r "$APK"
fi

echo "== первый запуск: приложение создаёт каталог пакета"
adb shell am start -n "$PKG/.MainActivity" >/dev/null 2>&1 || true
sleep 4
adb shell am force-stop "$PKG" >/dev/null 2>&1 || true

adb shell mkdir -p "$DEST"
echo "== копирование пакета"
adb push "$SRC/." "$DEST/"

echo "== запуск"
adb shell am start -n "$PKG/.MainActivity" >/dev/null
adb shell ls -l "$DEST"
