#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Builds the Moscow package: PMTiles + places.db + walk.bin.
#
# The tile schema is local (tools/peleng-tiles/schema.yml) and needs no
# auxiliary downloads: every layer is derived from the OSM extract.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PBF="${PBF:-$ROOT/data/osm/cfo.osm.pbf}"
OUT="${OUT:-$ROOT/data/pkg}"
BBOX="${BBOX:-55.40,36.80,56.10,38.20}"       # min_lat,min_lon,max_lat,max_lon
TILE_BBOX="${TILE_BBOX:-36.80,55.40,38.20,56.10}"  # w,s,e,n
MAXZOOM="${MAXZOOM:-14}"
PKG_VERSION="${PKG_VERSION:-5}"

mkdir -p "$OUT"

echo "== search database and pedestrian graph"
cargo run --release --manifest-path "$ROOT/Cargo.toml" -p peleng-data -- \
  --pbf "$PBF" --out "$OUT" --bbox "$BBOX"

echo "== vector tiles (custom Peleng schema, OSM only)"
java -Xmx6g -jar "$ROOT/data/tools/planetiler.jar" custom \
  --schema="$ROOT/tools/peleng-tiles/schema.yml" \
  --output="$OUT/moscow.pmtiles" \
  --bounds="$TILE_BBOX" \
  --maxzoom="$MAXZOOM" \
  --force

echo "== metro overlay"
cargo run --release --manifest-path "$ROOT/Cargo.toml" -p peleng-transit -- \
  --pbf "$PBF" --out "$OUT/metro.geojson" --lines "$OUT/metro.lines.json"

python3 - "$OUT" "$PKG_VERSION" <<'PY'
import hashlib, json, os, sys, time
out = sys.argv[1]
version = int(sys.argv[2])
files = {}
for name in ("moscow.pmtiles", "places.db", "walk.bin", "metro.geojson", "metro.lines.json"):
    p = os.path.join(out, name)
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    files[name] = {"bytes": os.path.getsize(p), "sha256": h.hexdigest()}
manifest = {
    "package": "moscow",
    "version": version,
    "built": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
    "bbox": [55.40, 36.80, 56.10, 38.20],
    "data": "OpenStreetMap, ODbL 1.0",
    "files": files,
}
with open(os.path.join(out, "manifest.json"), "w") as f:
    json.dump(manifest, f, indent=2)
print(json.dumps(manifest, indent=2))
PY
