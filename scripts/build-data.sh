#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Builds the Moscow package: PMTiles (planetiler) + places.db + walk.bin.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PBF="${PBF:-$ROOT/data/osm/cfo.osm.pbf}"
OUT="${OUT:-$ROOT/data/pkg}"
BBOX="${BBOX:-55.50,37.25,55.95,38.05}"       # min_lat,min_lon,max_lat,max_lon
PLANETILER_BOUNDS="${PLANETILER_BOUNDS:-37.25,55.50,38.05,55.95}"  # w,s,e,n
MAXZOOM="${MAXZOOM:-14}"

mkdir -p "$OUT"

echo "== search database and pedestrian graph"
cargo run --release --manifest-path "$ROOT/Cargo.toml" -p peleng-data -- \
  --pbf "$PBF" --out "$OUT" --bbox "$BBOX"

if [ ! -f "$OUT/moscow.pmtiles" ] || [ "${REBUILD_TILES:-0}" = "1" ]; then
  echo "== vector tiles"
  java -Xmx6g -jar "$ROOT/data/tools/planetiler.jar" \
    --osm-path="$PBF" \
    --output="$OUT/moscow.pmtiles" \
    --maxzoom="$MAXZOOM" \
    --bounds="$PLANETILER_BOUNDS" \
    --download \
    --force
fi

python3 - "$OUT" <<'PY'
import hashlib, json, os, sys, time
out = sys.argv[1]
files = {}
for name in ("moscow.pmtiles", "places.db", "walk.bin"):
    p = os.path.join(out, name)
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    files[name] = {"bytes": os.path.getsize(p), "sha256": h.hexdigest()}
manifest = {
    "package": "moscow",
    "version": 1,
    "built": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
    "bbox": [55.50, 37.25, 55.95, 38.05],
    "data": "OpenStreetMap, ODbL 1.0",
    "files": files,
}
with open(os.path.join(out, "manifest.json"), "w") as f:
    json.dump(manifest, f, indent=2)
print(json.dumps(manifest, indent=2))
PY
