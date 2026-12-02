#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Pushes the built package into the app's external files dir. No root needed.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT="${OUT:-$ROOT/data/pkg}"
PKG="${PKG:-dev.peleng.app}"
DEST="/sdcard/Android/data/$PKG/files/pkg"

adb shell mkdir -p "$DEST"
adb push "$OUT/." "$DEST/"
adb shell ls -l "$DEST"
