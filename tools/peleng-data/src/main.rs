// SPDX-License-Identifier: AGPL-3.0-only
//! Builds the Peleng offline package for one region.
//!
//! Input: an OpenStreetMap `.osm.pbf` extract (ODbL 1.0 data).
//! Output:
//! * `places.db`  — SQLite FTS5 index of names, streets and addresses;
//! * `walk.bin`   — compact pedestrian graph for the native router.
//!
//! Every record is filtered to the requested bounding box, so a larger
//! Geofabrik extract can be used without clipping it first.

#![forbid(unsafe_code)]

use std::collections::{HashMap, HashSet};
use std::fs::File;
use std::io::{BufWriter, Write};
use std::path::PathBuf;

use osmpbf::{Element, ElementReader};
use rusqlite::{Connection, params};

const EARTH_R_M: f64 = 6_371_008.8;
const GRID_CELL_DEG: f64 = 0.0025;
const MAGIC: &[u8; 8] = b"PLGR0001";

#[derive(Default)]
struct Bounds {
    min_lat: f64,
    min_lon: f64,
    max_lat: f64,
    max_lon: f64,
}

impl Bounds {
    fn contains(&self, lat: f64, lon: f64) -> bool {
        lat >= self.min_lat && lat <= self.max_lat && lon >= self.min_lon && lon <= self.max_lon
    }
}

struct WalkWay {
    refs: Vec<i64>,
    steps: bool,
}

struct PlaceWay {
    name: String,
    kind: String,
    refs: Vec<i64>,
}

struct PlaceNode {
    name: String,
    kind: String,
    lat: f64,
    lon: f64,
}

struct Args {
    pbf: PathBuf,
    out_dir: PathBuf,
    bounds: Bounds,
}

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let args = parse_args()?;
    std::fs::create_dir_all(&args.out_dir)?;
    eprintln!(
        "region bbox: {:.4},{:.4} .. {:.4},{:.4}",
        args.bounds.min_lat, args.bounds.min_lon, args.bounds.max_lat, args.bounds.max_lon
    );

    let mut walk_ways: Vec<WalkWay> = Vec::new();
    let mut place_ways: Vec<PlaceWay> = Vec::new();
    let mut place_nodes: Vec<PlaceNode> = Vec::new();
    let mut needed: HashSet<i64> = HashSet::new();

    // Pass 1: ways and standalone nodes.
    let mut ways_seen = 0u64;
    let reader = ElementReader::from_path(&args.pbf)?;
    reader.for_each(|element| match element {
        Element::Way(way) => {
            ways_seen += 1;
            if ways_seen % 1_000_000 == 0 {
                eprintln!("pass1: {ways_seen} ways");
            }
            let mut highway: Option<&str> = None;
            let mut name: Option<&str> = None;
            let mut addr_street: Option<&str> = None;
            let mut addr_house: Option<&str> = None;
            let mut amenity: Option<&str> = None;
            let mut shop: Option<&str> = None;
            let mut tourism: Option<&str> = None;
            let mut leisure: Option<&str> = None;
            let mut place: Option<&str> = None;
            let mut building: Option<&str> = None;
            let mut foot_ok = true;
            let mut access_ok = true;
            let mut is_area = false;
            let mut steps = false;
            for (k, v) in way.tags() {
                match k {
                    "highway" => highway = Some(v),
                    "name" => name = Some(v),
                    "addr:street" => addr_street = Some(v),
                    "addr:housenumber" => addr_house = Some(v),
                    "amenity" => amenity = Some(v),
                    "shop" => shop = Some(v),
                    "tourism" => tourism = Some(v),
                    "leisure" => leisure = Some(v),
                    "place" => place = Some(v),
                    "building" => building = Some(v),
                    "foot" => foot_ok = v != "no" && v != "private",
                    "access" => access_ok = !matches!(v, "private" | "no" | "customers"),
                    "area" => is_area = v == "yes",
                    _ => {}
                }
            }
            let walkable = highway.is_some_and(|h| {
                matches!(
                    h,
                    "footway"
                        | "path"
                        | "pedestrian"
                        | "steps"
                        | "living_street"
                        | "residential"
                        | "unclassified"
                        | "service"
                        | "tertiary"
                        | "secondary"
                        | "primary"
                        | "track"
                        | "cycleway"
                        | "crossing"
                        | "corridor"
                )
            });
            steps = highway == Some("steps");
            let refs: Vec<i64> = if walkable || (name.is_some() && building.is_none()) || addr_house.is_some() {
                way.refs().collect()
            } else {
                Vec::new()
            };
            if walkable && foot_ok && access_ok && !is_area && refs.len() >= 2 {
                needed.extend(refs.iter().copied());
                walk_ways.push(WalkWay { refs: refs.clone(), steps });
            }
            if let Some(n) = name {
                if addr_house.is_some() {
                    let street = addr_street.unwrap_or(n);
                    needed.extend(refs.iter().copied());
                    place_ways.push(PlaceWay {
                        name: format!("{street}, {}", addr_house.unwrap()),
                        kind: "address".into(),
                        refs,
                    });
                } else if let Some(h) = highway {
                    needed.extend(refs.iter().copied());
                    place_ways.push(PlaceWay {
                        name: n.to_string(),
                        kind: h.to_string(),
                        refs,
                    });
                } else if let Some(k) = amenity
                    .or(shop)
                    .or(tourism)
                    .or(leisure)
                    .or(place)
                    .or(building)
                {
                    needed.extend(refs.iter().copied());
                    place_ways.push(PlaceWay {
                        name: n.to_string(),
                        kind: k.to_string(),
                        refs,
                    });
                }
            }
        }
        Element::Node(node) => {
            let lat = node.lat();
            let lon = node.lon();
            if !args.bounds.contains(lat, lon) {
                return;
            }
            collect_node(&mut place_nodes, node.tags(), lat, lon);
        }
        Element::DenseNode(node) => {
            let lat = node.lat();
            let lon = node.lon();
            if !args.bounds.contains(lat, lon) {
                return;
            }
            collect_node(&mut place_nodes, node.tags(), lat, lon);
        }
        Element::Relation(_) => {}
    })?;
    eprintln!(
        "pass1 done: {} walk ways, {} place ways, {} named nodes, {} needed refs",
        walk_ways.len(),
        place_ways.len(),
        place_nodes.len(),
        needed.len()
    );

    // Pass 2: coordinates of referenced nodes.
    let mut coords: HashMap<i64, (f64, f64)> = HashMap::with_capacity(needed.len());
    let reader = ElementReader::from_path(&args.pbf)?;
    let mut seen = 0u64;
    reader.for_each(|element| {
        let (id, lat, lon) = match element {
            Element::Node(n) => (n.id(), n.lat(), n.lon()),
            Element::DenseNode(n) => (n.id(), n.lat(), n.lon()),
            _ => return,
        };
        seen += 1;
        if seen % 2_000_000 == 0 {
            eprintln!("pass2: {seen} nodes");
        }
        if needed.contains(&id) && args.bounds.contains(lat, lon) {
            coords.insert(id, (lat, lon));
        }
    })?;
    eprintln!("pass2 done: {} coordinates", coords.len());

    // Places: nodes first, then way centroids.
    let db_path = args.out_dir.join("places.db");
    let mut conn = Connection::open(&db_path)?;
    conn.execute_batch(
        "PRAGMA journal_mode=OFF; PRAGMA synchronous=OFF;
         DROP TABLE IF EXISTS places;
         DROP TABLE IF EXISTS meta;
         CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT);
         CREATE VIRTUAL TABLE places USING fts4(
            text, name, kind, prio, lat, lon,
            tokenize='unicode61',
            notindexed=kind, notindexed=prio, notindexed=lat, notindexed=lon
         );",
    )?;
    {
        let tx = conn.transaction()?;
        {
            let mut ins = tx.prepare(
                "INSERT INTO places(text, name, kind, prio, lat, lon) VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
            )?;
            for p in &place_nodes {
                let mut text = if p.kind == "metro" {
                    normalize(&format!("метро {}", p.name))
                } else {
                    normalize(&p.name)
                };
                if p.kind == "address" {
                    text.push(' ');
                    text.push_str(&normalize(&p.name.replace(' ', "")));
                }
                ins.execute(params![text, p.name, p.kind, prio(&p.kind), p.lat, p.lon])?;
            }
            for w in &place_ways {
                let mut lat = 0.0;
                let mut lon = 0.0;
                let mut n = 0usize;
                for id in &w.refs {
                    if let Some((la, lo)) = coords.get(id) {
                        lat += la;
                        lon += lo;
                        n += 1;
                    }
                }
                if n == 0 {
                    continue;
                }
                let lat = lat / n as f64;
                let lon = lon / n as f64;
                if !args.bounds.contains(lat, lon) {
                    continue;
                }
                let mut text = normalize(&w.name);
                if w.kind == "address" {
                    text.push(' ');
                    text.push_str(&normalize(&w.name.replace(' ', "")));
                }
                ins.execute(params![text, w.name, w.kind, prio(&w.kind), lat, lon])?;
            }
        }
        tx.commit()?;
    }
    let place_count: i64 = conn.query_row("SELECT count(*) FROM places", [], |r| r.get(0))?;
    conn.execute(
        "INSERT INTO meta(key,value) VALUES ('places', ?1)",
        params![place_count.to_string()],
    )?;
    conn.execute(
        "INSERT INTO meta(key,value) VALUES ('source','OpenStreetMap ODbL 1.0')",
        [],
    )?;
    drop(conn);
    eprintln!("places.db: {place_count} rows");

    // Graph.
    let graph_path = args.out_dir.join("walk.bin");
    let (node_count, edge_count) = build_graph(&walk_ways, &coords, &args.bounds, &graph_path)?;
    eprintln!("walk.bin: {node_count} nodes, {edge_count} edges");
    Ok(())
}

fn collect_node<'a, I>(out: &mut Vec<PlaceNode>, tags: I, lat: f64, lon: f64)
where
    I: Iterator<Item = (&'a str, &'a str)>,
{
    let mut name: Option<&str> = None;
    let mut kind: Option<&str> = None;
    let mut addr_street: Option<&str> = None;
    let mut addr_house: Option<&str> = None;
    let mut station: Option<&str> = None;
    for (k, v) in tags {
        match k {
            "name" => name = Some(v),
            "amenity" => kind = Some(v),
            "shop" => kind = kind.or(Some(v)),
            "tourism" => kind = kind.or(Some(v)),
            "leisure" => kind = kind.or(Some(v)),
            "place" => kind = kind.or(Some(v)),
            "addr:street" => addr_street = Some(v),
            "addr:housenumber" => addr_house = Some(v),
            "station" => station = Some(v),
            _ => {}
        }
    }
    if let Some(st) = station {
        if (st == "subway" || st == "light_rail") && name.is_some() {
            out.push(PlaceNode {
                name: name.unwrap().to_string(),
                kind: "metro".into(),
                lat,
                lon,
            });
            return;
        }
    }
    if let Some(street) = addr_street {
        if let Some(house) = addr_house {
            out.push(PlaceNode {
                name: format!("{street}, {house}"),
                kind: "address".into(),
                lat,
                lon,
            });
        }
    }
    if let Some(n) = name {
        out.push(PlaceNode {
            name: n.to_string(),
            kind: kind.unwrap_or("place").to_string(),
            lat,
            lon,
        });
    }
}

fn parse_args() -> Result<Args, Box<dyn std::error::Error>> {
    let mut pbf = None;
    let mut out_dir = None;
    let mut bbox: Option<(f64, f64, f64, f64)> = None;
    let mut it = std::env::args().skip(1);
    while let Some(a) = it.next() {
        match a.as_str() {
            "--pbf" => pbf = it.next().map(PathBuf::from),
            "--out" => out_dir = it.next().map(PathBuf::from),
            "--bbox" => {
                let v = it.next().ok_or("--bbox needs min_lat,min_lon,max_lat,max_lon")?;
                let p: Vec<f64> = v
                    .split(',')
                    .map(|s| s.parse::<f64>())
                    .collect::<Result<_, _>>()?;
                if p.len() != 4 {
                    return Err("--bbox needs four numbers".into());
                }
                bbox = Some((p[0], p[1], p[2], p[3]));
            }
            other => return Err(format!("unknown argument {other}").into()),
        }
    }
    let (min_lat, min_lon, max_lat, max_lon) = bbox.ok_or("--bbox is required")?;
    Ok(Args {
        pbf: pbf.ok_or("--pbf is required")?,
        out_dir: out_dir.ok_or("--out is required")?,
        bounds: Bounds {
            min_lat,
            min_lon,
            max_lat,
            max_lon,
        },
    })
}

fn prio(kind: &str) -> i64 {
    match kind {
        "footway" | "path" | "pedestrian" | "steps" | "living_street" | "residential"
        | "unclassified" | "service" | "tertiary" | "secondary" | "primary" | "track"
        | "cycleway" | "crossing" | "corridor" => 0,
        "city" | "town" | "village" | "suburb" | "neighbourhood" | "quarter"
        | "locality" => 0,
        "address" => 1,
        "place" => 2,
        _ => 3,
    }
}

fn normalize(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for ch in s.chars() {
        let c = match ch {
            'ё' => 'е',
            'Ё' => 'е',
            _ => ch.to_lowercase().next().unwrap_or(ch),
        };
        out.push(c);
    }
    out
}

fn haversine_m(lat0: f64, lon0: f64, lat1: f64, lon1: f64) -> f64 {
    let dlat = (lat1 - lat0).to_radians();
    let dlon = (lon1 - lon0).to_radians();
    let a = (dlat / 2.0).sin().powi(2)
        + lat0.to_radians().cos() * lat1.to_radians().cos() * (dlon / 2.0).sin().powi(2);
    2.0 * EARTH_R_M * a.sqrt().asin()
}

fn build_graph(
    ways: &[WalkWay],
    coords: &HashMap<i64, (f64, f64)>,
    bounds: &Bounds,
    path: &std::path::Path,
) -> Result<(usize, usize), Box<dyn std::error::Error>> {
    let mut index: HashMap<i64, u32> = HashMap::new();
    let mut lat_e7: Vec<i32> = Vec::new();
    let mut lon_e7: Vec<i32> = Vec::new();
    let mut edges: Vec<(u32, u32, u32)> = Vec::new(); // from, to, cm

    for way in ways {
        let mut prev: Option<u32> = None;
        for id in &way.refs {
            let Some(&(lat, lon)) = coords.get(id) else {
                prev = None;
                continue;
            };
            let idx = *index.entry(*id).or_insert_with(|| {
                let i = lat_e7.len() as u32;
                lat_e7.push((lat * 1e7).round() as i32);
                lon_e7.push((lon * 1e7).round() as i32);
                i
            });
            if let Some(p) = prev {
                if p != idx {
                    let (plat, plon) = (
                        lat_e7[p as usize] as f64 / 1e7,
                        lon_e7[p as usize] as f64 / 1e7,
                    );
                    let cm = (haversine_m(plat, plon, lat, lon) * 100.0).round() as u32;
                    if cm > 0 {
                        edges.push((p, idx, cm));
                        edges.push((idx, p, cm));
                    }
                }
            }
            prev = Some(idx);
        }
    }

    let n = lat_e7.len();
    let m = edges.len();
    let mut counts = vec![0u32; n + 1];
    for &(from, _, _) in &edges {
        counts[from as usize + 1] += 1;
    }
    for i in 0..n {
        counts[i + 1] += counts[i];
    }
    let mut edge_to = vec![0u32; m];
    let mut edge_len = vec![0u32; m];
    let mut cursor = counts.clone();
    for &(from, to, cm) in &edges {
        let slot = cursor[from as usize] as usize;
        edge_to[slot] = to;
        edge_len[slot] = cm;
        cursor[from as usize] += 1;
    }

    // Grid index.
    let nx = (((bounds.max_lon - bounds.min_lon) / GRID_CELL_DEG).ceil() as usize + 1).max(1);
    let ny = (((bounds.max_lat - bounds.min_lat) / GRID_CELL_DEG).ceil() as usize + 1).max(1);
    let cells = nx * ny;
    let mut cell_counts = vec![0u32; cells + 1];
    let mut node_cell = vec![0u32; n];
    for i in 0..n {
        let lat = lat_e7[i] as f64 / 1e7;
        let lon = lon_e7[i] as f64 / 1e7;
        let x = (((lon - bounds.min_lon) / GRID_CELL_DEG) as usize).min(nx - 1);
        let y = (((lat - bounds.min_lat) / GRID_CELL_DEG) as usize).min(ny - 1);
        let c = y * nx + x;
        node_cell[i] = c as u32;
        cell_counts[c + 1] += 1;
    }
    for i in 0..cells {
        cell_counts[i + 1] += cell_counts[i];
    }
    let mut cell_nodes = vec![0u32; n];
    let mut ccursor = cell_counts.clone();
    for i in 0..n {
        let c = node_cell[i] as usize;
        cell_nodes[ccursor[c] as usize] = i as u32;
        ccursor[c] += 1;
    }

    let mut w = BufWriter::new(File::create(path)?);
    w.write_all(MAGIC)?;
    w.write_all(&(n as u32).to_le_bytes())?;
    w.write_all(&(m as u32).to_le_bytes())?;
    w.write_all(&bounds.min_lat.to_le_bytes())?;
    w.write_all(&bounds.min_lon.to_le_bytes())?;
    w.write_all(&bounds.max_lat.to_le_bytes())?;
    w.write_all(&bounds.max_lon.to_le_bytes())?;
    w.write_all(&(nx as u32).to_le_bytes())?;
    w.write_all(&(ny as u32).to_le_bytes())?;
    w.write_all(&0u32.to_le_bytes())?;
    w.write_all(&0u32.to_le_bytes())?;
    for v in &cell_counts {
        w.write_all(&v.to_le_bytes())?;
    }
    for v in &cell_nodes {
        w.write_all(&v.to_le_bytes())?;
    }
    for v in &lat_e7 {
        w.write_all(&v.to_le_bytes())?;
    }
    for v in &lon_e7 {
        w.write_all(&v.to_le_bytes())?;
    }
    for v in &counts {
        w.write_all(&v.to_le_bytes())?;
    }
    for v in &edge_to {
        w.write_all(&v.to_le_bytes())?;
    }
    for v in &edge_len {
        w.write_all(&v.to_le_bytes())?;
    }
    let flags = vec![0u8; m];
    w.write_all(&flags)?;
    w.flush()?;
    Ok((n, m))
}
