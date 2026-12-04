// SPDX-License-Identifier: AGPL-3.0-only
//! Builds the Peleng offline package for one region.
//!
//! Input: an OpenStreetMap .osm.pbf extract (ODbL 1.0 data).
//! Output:
//! * places.db — SQLite FTS4 index of names, streets and addresses (schema 2);
//! * walk.bin  — compact pedestrian graph with per-edge flags (PLGR0002).
//!
//! Every record is filtered to the requested bounding box, so a larger
//! Geofabrik extract can be used without clipping it first.

#![forbid(unsafe_code)]

use std::collections::{HashMap, HashSet};
use std::fs::File;
use std::io::{BufWriter, Write};
use std::path::PathBuf;

use osmpbf::{Element, ElementReader};
use rusqlite::{params, Connection};

const EARTH_R_M: f64 = 6_371_008.8;
const GRID_CELL_DEG: f64 = 0.0025;
const BUILDING_CELL_DEG: f64 = 0.001;
const GRAPH_MAGIC: &[u8; 8] = b"PLGR0002";
const SCHEMA_VERSION: i64 = 2;

// Edge flag bits (must match core/src/graph.rs).
const F_STAIRS: u8 = 1 << 0;
const F_UNPAVED: u8 = 1 << 3;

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
    flags: u8,
}

struct AddrWay {
    refs: Vec<i64>,
    street: String,
    house: String,
    city: String,
}

struct NamedWay {
    refs: Vec<i64>,
    name: String,
    kind: String,
}

struct PlaceRow {
    text: String,
    name: String,
    kind: String,
    prio: i64,
    lat: f64,
    lon: f64,
    street: String,
    house: String,
    city: String,
}

struct EntranceRow {
    label: String,
    lat: f64,
    lon: f64,
    street: String,
    house: String,
}

struct City {
    name: String,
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
    let mut addr_ways: Vec<AddrWay> = Vec::new();
    let mut named_ways: Vec<NamedWay> = Vec::new();
    let mut node_addresses: Vec<PlaceRow> = Vec::new();
    let mut node_places: Vec<PlaceRow> = Vec::new();
    let mut cities: Vec<City> = Vec::new();
    let mut entrances_raw: Vec<(f64, f64, String, Option<String>, Option<String>)> = Vec::new();
    let mut crossings: HashMap<i64, u8> = HashMap::new();
    let mut needed: HashSet<i64> = HashSet::new();

    // Pass 1: ways, nodes, crossing and entrance tags.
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
            let mut addr_city: Option<&str> = None;
            let mut amenity: Option<&str> = None;
            let mut shop: Option<&str> = None;
            let mut tourism: Option<&str> = None;
            let mut leisure: Option<&str> = None;
            let mut place: Option<&str> = None;
            let mut building: Option<&str> = None;
            let mut surface: Option<&str> = None;
            let mut foot_ok = true;
            let mut access_ok = true;
            let mut is_area = false;
            let mut step_count: u8 = 0;
            for (k, v) in way.tags() {
                match k {
                    "highway" => highway = Some(v),
                    "name" => name = Some(v),
                    "addr:street" => addr_street = Some(v),
                    "addr:housenumber" => addr_house = Some(v),
                    "addr:city" => addr_city = Some(v),
                    "amenity" => amenity = Some(v),
                    "shop" => shop = Some(v),
                    "tourism" => tourism = Some(v),
                    "leisure" => leisure = Some(v),
                    "place" => place = Some(v),
                    "building" => building = Some(v),
                    "surface" => surface = Some(v),
                    "step_count" => step_count = v.parse::<u8>().unwrap_or(0).min(15),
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
            let is_walk = walkable && foot_ok && access_ok && !is_area;
            let has_address = addr_house.is_some();
            let named_feature = name.is_some()
                && (highway.is_some()
                    || amenity.is_some()
                    || shop.is_some()
                    || tourism.is_some()
                    || leisure.is_some()
                    || place.is_some()
                    || building.is_some());
            if !is_walk && !has_address && !named_feature {
                return;
            }
            let refs: Vec<i64> = way.refs().collect();
            if refs.len() < 2 {
                return;
            }

            if is_walk {
                let mut flags: u8 = 0;
                if highway == Some("steps") {
                    flags |= F_STAIRS;
                }
                if !is_hard_surface(surface) {
                    flags |= F_UNPAVED;
                }
                flags |= step_count << 4;
                needed.extend(refs.iter().copied());
                walk_ways.push(WalkWay {
                    refs: refs.clone(),
                    flags,
                });
            }

            // Address extraction no longer depends on the building having a name.
            if let (Some(street), Some(house)) = (addr_street, addr_house) {
                needed.extend(refs.iter().copied());
                addr_ways.push(AddrWay {
                    refs: refs.clone(),
                    street: street.to_string(),
                    house: house.to_string(),
                    city: addr_city.unwrap_or_default().to_string(),
                });
            } else if has_address {
                // Polygon is still useful for attaching entrances.
                needed.extend(refs.iter().copied());
            }

            if let Some(n) = name {
                let kind = highway
                    .or(amenity)
                    .or(shop)
                    .or(tourism)
                    .or(leisure)
                    .or(place)
                    .or(building)
                    .unwrap_or("place");
                needed.extend(refs.iter().copied());
                named_ways.push(NamedWay {
                    refs,
                    name: n.to_string(),
                    kind: kind.to_string(),
                });
            }
        }
        Element::Node(node) => {
            let lat = node.lat();
            let lon = node.lon();
            if !args.bounds.contains(lat, lon) {
                return;
            }
            collect_node(
                &mut node_addresses,
                &mut node_places,
                &mut cities,
                &mut crossings,
                &mut entrances_raw,
                node.tags(),
                lat,
                lon,
                Some(node.id()),
            );
        }
        Element::DenseNode(node) => {
            let lat = node.lat();
            let lon = node.lon();
            if !args.bounds.contains(lat, lon) {
                return;
            }
            collect_node(
                &mut node_addresses,
                &mut node_places,
                &mut cities,
                &mut crossings,
                &mut entrances_raw,
                node.tags(),
                lat,
                lon,
                Some(node.id()),
            );
        }
        Element::Relation(_) => {}
    })?;
    eprintln!(
        "pass1 done: {} walk ways, {} address ways, {} named ways, {} node addresses, {} places, {} entrances, {} crossings",
        walk_ways.len(),
        addr_ways.len(),
        named_ways.len(),
        node_addresses.len(),
        node_places.len(),
        entrances_raw.len(),
        crossings.len()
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

    // Address rows: building polygons first, then standalone nodes (deduplicated).
    let mut rows: Vec<PlaceRow> = Vec::new();
    let mut seen_address: HashSet<(String, i64, i64)> = HashSet::new();
    let mut street_stats: HashMap<String, (f64, f64, usize, usize)> = HashMap::new();
    let mut street_display: HashMap<String, String> = HashMap::new();

    for w in &addr_ways {
        let Some((lat, lon)) = centroid(&w.refs, &coords) else {
            continue;
        };
        if !args.bounds.contains(lat, lon) {
            continue;
        }
        let (display, canon, spaced) = canonical_house(&w.house);
        // Only an explicit addr:city is trusted: the nearest-place heuristic
        // produced villages (Беседы, Нагорное) for Moscow addresses.
        let city = w.city.clone();
        let name = format!("{}, {}", w.street, display);
        let key = (name.to_lowercase(), (lat * 1e6).round() as i64, (lon * 1e6).round() as i64);
        if !seen_address.insert(key) {
            continue;
        }
        let mut text = expand_words(&w.street);
        text.push(' ');
        text.push_str(&canon);
        text.push(' ');
        text.push_str(&spaced);
        if let Some(sfx) = suffix_token(&canon) {
            text.push(' ');
            text.push_str(&sfx);
        }
        if !city.is_empty() {
            text.push(' ');
            text.push_str(&normalize(&city));
        }
        rows.push(PlaceRow {
            text,
            name,
            kind: "address".into(),
            prio: 1,
            lat,
            lon,
            street: w.street.clone(),
            house: display,
            city: city.clone(),
        });
        street_display
            .entry(w.street.to_lowercase())
            .or_insert_with(|| w.street.clone());
        let e = street_stats
            .entry(w.street.to_lowercase())
            .or_insert((0.0, 0.0, 0, 0));
        e.0 += lat;
        e.1 += lon;
        e.2 += 1;
        e.3 += 1;
    }
    for p in &node_addresses {
        let key = (
            p.name.to_lowercase(),
            (p.lat * 1e6).round() as i64,
            (p.lon * 1e6).round() as i64,
        );
        if !seen_address.insert(key) {
            continue;
        }
        street_display
            .entry(p.street.to_lowercase())
            .or_insert_with(|| p.street.clone());
        let e = street_stats
            .entry(p.street.to_lowercase())
            .or_insert((0.0, 0.0, 0, 0));
        e.0 += p.lat;
        e.1 += p.lon;
        e.2 += 1;
        e.3 += 1;
        rows.push(PlaceRow {
            text: p.text.clone(),
            name: p.name.clone(),
            kind: p.kind.clone(),
            prio: p.prio,
            lat: p.lat,
            lon: p.lon,
            street: p.street.clone(),
            house: p.house.clone(),
            city: p.city.clone(),
        });
    }

    // Named ways: streets, POIs and named buildings.
    for w in &named_ways {
        let Some((lat, lon)) = centroid(&w.refs, &coords) else {
            continue;
        };
        if !args.bounds.contains(lat, lon) {
            continue;
        }
        let city = String::new();
        let is_street = is_street_kind(&w.kind);
        let text = expand_words(&w.name);
        rows.push(PlaceRow {
            text,
            name: w.name.clone(),
            kind: w.kind.clone(),
            prio: if is_street { 2 } else { 3 },
            lat,
            lon,
            street: String::new(),
            house: String::new(),
            city,
        });
        if is_street {
            street_display
                .entry(w.name.to_lowercase())
                .or_insert_with(|| w.name.clone());
            let e = street_stats
                .entry(w.name.to_lowercase())
                .or_insert((0.0, 0.0, 0, 0));
            e.0 += lat;
            e.1 += lon;
            e.2 += 1;
        }
    }

    // Nodes: metro, POIs, named places.
    for p in &node_places {
        rows.push(PlaceRow {
            text: p.text.clone(),
            name: p.name.clone(),
            kind: p.kind.clone(),
            prio: p.prio,
            lat: p.lat,
            lon: p.lon,
            street: String::new(),
            house: String::new(),
            city: p.city.clone(),
        });
    }

    // Entrances: attach to the building polygon that contains them.
    let buildings: Vec<(usize, Vec<(f64, f64)>)> = addr_ways
        .iter()
        .enumerate()
        .filter_map(|(i, w)| polygon(&w.refs, &coords).map(|p| (i, p)))
        .collect();
    let mut grid: HashMap<(i32, i32), Vec<usize>> = HashMap::new();
    for (bi, (_, poly)) in buildings.iter().enumerate() {
        let (min_lat, min_lon, max_lat, max_lon) = bbox(poly);
        for y in cell_index(min_lat)..=cell_index(max_lat) {
            for x in cell_index(min_lon)..=cell_index(max_lon) {
                grid.entry((x, y)).or_default().push(bi);
            }
        }
    }
    let mut entrances: Vec<EntranceRow> = Vec::new();
    for (lat, lon, label, street, house) in &entrances_raw {
        let mut resolved: Option<(String, String)> = None;
        if let (Some(s), Some(h)) = (street, house) {
            let (display, _, _) = canonical_house(h);
            resolved = Some((s.clone(), display));
        } else {
            let cell = (cell_index(*lon), cell_index(*lat));
            if let Some(cands) = grid.get(&cell) {
                for bi in cands {
                    let (wi, poly) = &buildings[*bi];
                    if point_in_polygon(*lat, *lon, poly) {
                        let w = &addr_ways[*wi];
                        let (display, _, _) = canonical_house(&w.house);
                        resolved = Some((w.street.clone(), display));
                        break;
                    }
                }
            }
        }
        let Some((street, house)) = resolved else {
            continue;
        };
        entrances.push(EntranceRow {
            label: label.clone(),
            lat: *lat,
            lon: *lon,
            street,
            house,
        });
    }

    // Write places.db.
    let db_path = args.out_dir.join("places.db");
    let mut conn = Connection::open(&db_path)?;
    conn.execute_batch(
        "PRAGMA journal_mode=OFF; PRAGMA synchronous=OFF;
         DROP TABLE IF EXISTS places;
         DROP TABLE IF EXISTS meta;
         DROP TABLE IF EXISTS streets;
         DROP TABLE IF EXISTS aliases;
         DROP TABLE IF EXISTS entrances;
         CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT);
         CREATE VIRTUAL TABLE places USING fts4(
            text, name, kind, prio, lat, lon, street, house, city,
            tokenize='unicode61',
            notindexed=kind, notindexed=prio, notindexed=lat, notindexed=lon,
            notindexed=street, notindexed=house, notindexed=city
         );
         CREATE TABLE streets(norm TEXT PRIMARY KEY, name TEXT, city TEXT,
                              lat REAL, lon REAL, houses INTEGER);
         CREATE TABLE aliases(norm TEXT PRIMARY KEY, name TEXT, kind TEXT,
                              lat REAL, lon REAL);
         CREATE TABLE entrances(id INTEGER PRIMARY KEY, label TEXT, lat REAL, lon REAL,
                                street TEXT, house TEXT);",
    )?;
    {
        let tx = conn.transaction()?;
        {
            let mut ins = tx.prepare(
                "INSERT INTO places(text, name, kind, prio, lat, lon, street, house, city)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)",
            )?;
            for p in &rows {
                ins.execute(params![
                    p.text, p.name, p.kind, p.prio, p.lat, p.lon, p.street, p.house, p.city
                ])?;
            }
        }
        {
            let mut ins = tx.prepare(
                "INSERT OR REPLACE INTO streets(norm, name, city, lat, lon, houses)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
            )?;
            for (key, (slat, slon, count, houses)) in &street_stats {
                if *count == 0 {
                    continue;
                }
                let n = *count as f64;
                let display = street_display.get(key).cloned().unwrap_or_else(|| key.clone());
                ins.execute(params![
                    key,
                    display,
                    "",
                    slat / n,
                    slon / n,
                    *houses as i64
                ])?;
            }
        }
        {
            let mut ins = tx.prepare(
                "INSERT OR REPLACE INTO aliases(norm, name, kind, lat, lon)
                 VALUES (?1, ?2, ?3, ?4, ?5)",
            )?;
            for p in rows.iter().filter(|p| p.kind == "metro") {
                ins.execute(params![normalize(&p.name), p.name, "metro", p.lat, p.lon])?;
            }
            for c in &cities {
                ins.execute(params![normalize(&c.name), c.name, "city", c.lat, c.lon])?;
            }
        }
        {
            let mut ins = tx.prepare(
                "INSERT INTO entrances(label, lat, lon, street, house)
                 VALUES (?1, ?2, ?3, ?4, ?5)",
            )?;
            for e in &entrances {
                ins.execute(params![e.label, e.lat, e.lon, e.street, e.house])?;
            }
        }
        tx.commit()?;
    }
    let place_count: i64 = conn.query_row("SELECT count(*) FROM places", [], |r| r.get(0))?;
    let street_count: i64 = conn.query_row("SELECT count(*) FROM streets", [], |r| r.get(0))?;
    let entrance_count: i64 = conn.query_row("SELECT count(*) FROM entrances", [], |r| r.get(0))?;
    conn.execute(
        "INSERT INTO meta(key,value) VALUES ('places', ?1)",
        params![place_count.to_string()],
    )?;
    conn.execute(
        "INSERT INTO meta(key,value) VALUES ('streets', ?1)",
        params![street_count.to_string()],
    )?;
    conn.execute(
        "INSERT INTO meta(key,value) VALUES ('entrances', ?1)",
        params![entrance_count.to_string()],
    )?;
    conn.execute(
        "INSERT INTO meta(key,value) VALUES ('schema', ?1)",
        params![SCHEMA_VERSION.to_string()],
    )?;
    conn.execute(
        "INSERT INTO meta(key,value) VALUES ('source','OpenStreetMap ODbL 1.0')",
        [],
    )?;
    drop(conn);
    eprintln!(
        "places.db: {place_count} rows, {street_count} streets, {entrance_count} entrances"
    );

    // Graph.
    let graph_path = args.out_dir.join("walk.bin");
    let (node_count, edge_count) = build_graph(
        &walk_ways,
        &coords,
        &args.bounds,
        &crossings,
        &graph_path,
    )?;
    eprintln!("walk.bin: {node_count} nodes, {edge_count} edges");
    Ok(())
}

#[allow(clippy::too_many_arguments)]
fn collect_node<'a, I>(
    addresses: &mut Vec<PlaceRow>,
    places: &mut Vec<PlaceRow>,
    cities: &mut Vec<City>,
    crossings: &mut HashMap<i64, u8>,
    entrances: &mut Vec<(f64, f64, String, Option<String>, Option<String>)>,
    tags: I,
    lat: f64,
    lon: f64,
    id: Option<i64>,
) where
    I: Iterator<Item = (&'a str, &'a str)>,
{
    let mut name: Option<&str> = None;
    let mut kind: Option<&str> = None;
    let mut addr_street: Option<&str> = None;
    let mut addr_house: Option<&str> = None;
    let mut addr_city: Option<&str> = None;
    let mut station: Option<&str> = None;
    let mut entrance: Option<&str> = None;
    let mut entrance_ref: Option<&str> = None;
    let mut crossing: Option<&str> = None;
    let mut place: Option<&str> = None;
    for (k, v) in tags {
        match k {
            "name" => name = Some(v),
            "amenity" => kind = Some(v),
            "shop" => kind = kind.or(Some(v)),
            "tourism" => kind = kind.or(Some(v)),
            "leisure" => kind = kind.or(Some(v)),
            "place" => {
                place = Some(v);
                kind = kind.or(Some(v));
            }
            "addr:street" => addr_street = Some(v),
            "addr:housenumber" => addr_house = Some(v),
            "addr:city" => addr_city = Some(v),
            "station" => station = Some(v),
            "entrance" => entrance = Some(v),
            "ref" => entrance_ref = Some(v),
            "highway" if v == "crossing" => crossing = Some(v),
            "crossing" => crossing = Some(v),
            _ => {}
        }
    }

    if let Some(c) = crossing {
        let t = match c {
            "traffic_signals" => 1u8,
            "marked" | "zebra" => 2,
            "unmarked" => 3,
            _ => 2,
        };
        if let Some(node_id) = id {
            crossings.insert(node_id, t);
        }
    }

    if entrance.is_some() {
        let label = match entrance_ref {
            Some(r) if !r.is_empty() => format!("подъезд {}", r),
            _ => "подъезд".to_string(),
        };
        entrances.push((
            lat,
            lon,
            label,
            addr_street.map(|s| s.to_string()),
            addr_house.map(|h| h.to_string()),
        ));
    }

    if let Some(st) = station {
        if (st == "subway" || st == "light_rail") && name.is_some() {
            places.push(PlaceRow {
                text: normalize(&format!("метро {}", name.unwrap())),
                name: name.unwrap().to_string(),
                kind: "metro".into(),
                prio: 0,
                lat,
                lon,
                street: String::new(),
                house: String::new(),
                city: String::new(),
            });
            return;
        }
    }

    if let Some(street) = addr_street {
        if let Some(house) = addr_house {
            let (display, canon, spaced) = canonical_house(house);
            let city = addr_city.unwrap_or_default().to_string();
            let mut text = expand_words(street);
            text.push(' ');
            text.push_str(&canon);
            text.push(' ');
            text.push_str(&spaced);
            if let Some(sfx) = suffix_token(&canon) {
                text.push(' ');
                text.push_str(&sfx);
            }
            if !city.is_empty() {
                text.push(' ');
                text.push_str(&normalize(&city));
            }
            addresses.push(PlaceRow {
                text,
                name: format!("{}, {}", street, display),
                kind: "address".into(),
                prio: 1,
                lat,
                lon,
                street: street.to_string(),
                house: display,
                city,
            });
        }
    }

    if let Some(pl) = place {
        if matches!(pl, "city" | "town" | "village" | "hamlet") {
            if let Some(n) = name {
                cities.push(City {
                    name: n.to_string(),
                    lat,
                    lon,
                });
            }
        }
    }

    if let Some(n) = name {
        places.push(PlaceRow {
            text: normalize(n),
            name: n.to_string(),
            kind: kind.unwrap_or("place").to_string(),
            prio: 3,
            lat,
            lon,
            street: String::new(),
            house: String::new(),
            city: addr_city.unwrap_or_default().to_string(),
        });
    }
}

fn is_street_kind(kind: &str) -> bool {
    matches!(
        kind,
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
            | "trunk"
            | "trunk_link"
            | "primary_link"
            | "secondary_link"
            | "tertiary_link"
            | "road"
    )
}

fn is_hard_surface(surface: Option<&str>) -> bool {
    matches!(
        surface,
        Some("asphalt") | Some("paved") | Some("concrete") | Some("paving_stones") | Some("sett")
    )
}

/// Canonical house number: "14 к. 2" -> ("14 к 2", "14к2", "14 к 2").
fn canonical_house(raw: &str) -> (String, String, String) {
    // OSM mixes Latin c/k with Cyrillic с/к in house numbers ("58/3c5");
    // fold the homoglyphs so a Cyrillic query finds the record.
    let cleaned: String = raw
        .chars()
        .map(|ch| match ch {
            '.' | ',' => ' ',
            'ё' => 'е',
            'Ё' => 'Е',
            'c' | 'C' => 'с',
            'k' | 'K' => 'к',
            other => other,
        })
        .collect();
    let tokens: Vec<String> = cleaned
        .split_whitespace()
        .map(|t| t.to_string())
        .filter(|t| !matches!(t.to_lowercase().as_str(), "д" | "дом" | "владение"))
        .collect();
    if tokens.is_empty() {
        return (raw.trim().to_string(), String::new(), String::new());
    }
    let mut base = tokens[0].clone();
    let mut suffix = String::new();
    let mut i = 1;
    while i < tokens.len() {
        let t = tokens[i].to_lowercase();
        let is_korpus = t == "к" || t.starts_with("корп");
        let is_stroenie = t == "с" || t.starts_with("стр");
        if is_korpus || is_stroenie {
            let next = tokens.get(i + 1).cloned().unwrap_or_default();
            let num = if !next.is_empty() && next.chars().all(|c| c.is_ascii_digit()) {
                i += 2;
                next
            } else {
                let rest = if is_korpus {
                    t.strip_prefix("корпус")
                        .or_else(|| t.strip_prefix("корп"))
                        .unwrap_or("")
                } else {
                    t.strip_prefix("строение")
                        .or_else(|| t.strip_prefix("стр"))
                        .unwrap_or("")
                };
                if rest.is_empty() {
                    i += 1;
                    continue;
                }
                i += 1;
                rest.to_string()
            };
            suffix.push(if is_korpus { 'к' } else { 'с' });
            suffix.push_str(&num);
            continue;
        }
        if let Some(rest) = t.strip_prefix('к') {
            if !rest.is_empty() && rest.chars().all(|c| c.is_ascii_digit()) {
                suffix.push('к');
                suffix.push_str(rest);
                i += 1;
                continue;
            }
        }
        if let Some(rest) = t.strip_prefix('с') {
            if !rest.is_empty() && rest.chars().all(|c| c.is_ascii_digit()) {
                suffix.push('с');
                suffix.push_str(rest);
                i += 1;
                continue;
            }
        }
        if base.ends_with('/') {
            base.push_str(&tokens[i]);
        } else {
            base.push('/');
            base.push_str(&tokens[i]);
        }
        i += 1;
    }
    let canon = format!("{}{}", base, suffix);
    let display = format_house_display(&canon);
    let spaced = space_markers(&canon);
    (display, canon, spaced)
}

fn suffix_token(canon: &str) -> Option<String> {
    let chars: Vec<char> = canon.chars().collect();
    let mut end = chars.len();
    while end > 0 && chars[end - 1].is_ascii_digit() {
        end -= 1;
    }
    let mut start = end;
    while start > 0 && (chars[start - 1] == 'к' || chars[start - 1] == 'с') {
        start -= 1;
    }
    if start < end && end < chars.len() {
        Some(chars[start..].iter().collect())
    } else {
        None
    }
}

fn format_house_display(canon: &str) -> String {
    if let Some(pos) = canon.find(['к', 'с']) {
        let (b, rest) = canon.split_at(pos);
        let marker = rest.chars().next().unwrap_or(' ');
        let num = &rest[marker.len_utf8()..];
        if !num.is_empty() {
            return format!("{} {}{}", b, marker, num);
        }
    }
    canon.to_string()
}

fn space_markers(canon: &str) -> String {
    let mut out = String::with_capacity(canon.len() + 4);
    for ch in canon.chars() {
        if ch == 'к' || ch == 'с' {
            out.push(' ');
            out.push(ch);
            out.push(' ');
        } else {
            out.push(ch);
        }
    }
    out.split_whitespace().collect::<Vec<_>>().join(" ")
}

fn normalize(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut space = false;
    for ch in s.chars() {
        let c = match ch {
            'ё' | 'Ё' => 'е',
            _ => ch.to_lowercase().next().unwrap_or(ch),
        };
        if c.is_alphanumeric() {
            out.push(c);
            space = false;
        } else if !space {
            out.push(' ');
            space = true;
        }
    }
    out.trim().to_string()
}

/// Expands street-type abbreviations so "б-р" and "бульвар" index the same.
fn expand_words(s: &str) -> String {
    s.split_whitespace()
        .map(|w| {
            let lowered = w.trim_matches(|c: char| !c.is_alphanumeric() && c != '-').to_lowercase();
            let lowered = lowered.replace('ё', "е");
            normalize(&expand_one(&lowered))
        })
        .filter(|w| !w.is_empty())
        .collect::<Vec<_>>()
        .join(" ")
}

fn expand_one(word: &str) -> String {
    match word {
        "ул" => "улица".to_string(),
        "пр" | "пр-т" | "пркт" | "пр-кт" => "проспект".to_string(),
        "б-р" | "бр" => "бульвар".to_string(),
        "наб" => "набережная".to_string(),
        "ш" => "шоссе".to_string(),
        "пер" => "переулок".to_string(),
        "пл" => "площадь".to_string(),
        "пр-д" | "прд" => "проезд".to_string(),
        "туп" => "тупик".to_string(),
        "мкр" => "микрорайон".to_string(),
        other => other.to_string(),
    }
}

fn centroid(refs: &[i64], coords: &HashMap<i64, (f64, f64)>) -> Option<(f64, f64)> {
    let mut lat = 0.0;
    let mut lon = 0.0;
    let mut n = 0usize;
    for id in refs {
        if let Some((la, lo)) = coords.get(id) {
            lat += la;
            lon += lo;
            n += 1;
        }
    }
    if n == 0 {
        None
    } else {
        Some((lat / n as f64, lon / n as f64))
    }
}

fn polygon(refs: &[i64], coords: &HashMap<i64, (f64, f64)>) -> Option<Vec<(f64, f64)>> {
    let mut pts = Vec::with_capacity(refs.len());
    for id in refs {
        let (lat, lon) = coords.get(id)?;
        pts.push((*lat, *lon));
    }
    if pts.len() < 3 {
        None
    } else {
        Some(pts)
    }
}

fn bbox(poly: &[(f64, f64)]) -> (f64, f64, f64, f64) {
    let mut min_lat = f64::MAX;
    let mut min_lon = f64::MAX;
    let mut max_lat = f64::MIN;
    let mut max_lon = f64::MIN;
    for (lat, lon) in poly {
        min_lat = min_lat.min(*lat);
        min_lon = min_lon.min(*lon);
        max_lat = max_lat.max(*lat);
        max_lon = max_lon.max(*lon);
    }
    (min_lat, min_lon, max_lat, max_lon)
}

fn cell_index(v: f64) -> i32 {
    (v / BUILDING_CELL_DEG).floor() as i32
}

fn point_in_polygon(lat: f64, lon: f64, poly: &[(f64, f64)]) -> bool {
    let mut inside = false;
    let mut j = poly.len() - 1;
    for i in 0..poly.len() {
        let (yi, xi) = poly[i];
        let (yj, xj) = poly[j];
        if ((yi > lat) != (yj > lat))
            && (lon < (xj - xi) * (lat - yi) / (yj - yi + f64::EPSILON) + xi)
        {
            inside = !inside;
        }
        j = i;
    }
    inside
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
                let v = it
                    .next()
                    .ok_or("--bbox needs min_lat,min_lon,max_lat,max_lon")?;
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
    crossings: &HashMap<i64, u8>,
    path: &std::path::Path,
) -> Result<(usize, usize), Box<dyn std::error::Error>> {
    let mut index: HashMap<i64, u32> = HashMap::new();
    let mut lat_e7: Vec<i32> = Vec::new();
    let mut lon_e7: Vec<i32> = Vec::new();
    let mut edges: Vec<(u32, u32, u32, u8)> = Vec::new();

    for way in ways {
        let mut prev: Option<u32> = None;
        let mut prev_id: Option<i64> = None;
        for id in &way.refs {
            let Some(&(lat, lon)) = coords.get(id) else {
                prev = None;
                prev_id = None;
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
                        let mut flags = way.flags & !0b110;
                        let mut cross_type = 0u8;
                        if let Some(t) = prev_id.and_then(|pid| crossings.get(&pid)) {
                            cross_type = cross_type.max(*t);
                        }
                        if let Some(t) = crossings.get(id) {
                            cross_type = cross_type.max(*t);
                        }
                        if cross_type > 0 {
                            flags |= (cross_type & 0b11) << 1;
                        }
                        edges.push((p, idx, cm, flags));
                        edges.push((idx, p, cm, flags));
                    }
                }
            }
            prev = Some(idx);
            prev_id = Some(*id);
        }
    }

    let n = lat_e7.len();
    let m = edges.len();
    let mut counts = vec![0u32; n + 1];
    for &(from, _, _, _) in &edges {
        counts[from as usize + 1] += 1;
    }
    for i in 0..n {
        counts[i + 1] += counts[i];
    }
    let mut edge_to = vec![0u32; m];
    let mut edge_len = vec![0u32; m];
    let mut edge_flags = vec![0u8; m];
    let mut cursor = counts.clone();
    for &(from, to, cm, flags) in &edges {
        let slot = cursor[from as usize] as usize;
        edge_to[slot] = to;
        edge_len[slot] = cm;
        edge_flags[slot] = flags;
        cursor[from as usize] += 1;
    }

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
    w.write_all(GRAPH_MAGIC)?;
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
    w.write_all(&edge_flags)?;
    w.flush()?;
    Ok((n, m))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn house_numbers_are_canonical() {
        assert_eq!(canonical_house("14 к 2").1, "14к2");
        assert_eq!(canonical_house("14к2").1, "14к2");
        assert_eq!(canonical_house("14 корп. 2").1, "14к2");
        assert_eq!(canonical_house("27 к. 1").1, "27к1");
        assert_eq!(canonical_house("32/1 с1").1, "32/1с1");
        assert_eq!(canonical_house("21/1").1, "21/1");
        assert_eq!(canonical_house("д. 5").1, "5");
        assert_eq!(canonical_house("14 к 2").0, "14 к2");
        assert_eq!(canonical_house("58/3c5").1, "58/3с5");
        assert_eq!(canonical_house("14 k 2").1, "14к2");
    }

    #[test]
    fn suffix_tokens_are_extracted() {
        assert_eq!(suffix_token("14к2").as_deref(), Some("к2"));
        assert_eq!(suffix_token("32/1с1").as_deref(), Some("с1"));
        assert_eq!(suffix_token("21/1"), None);
        assert_eq!(suffix_token("14"), None);
    }

    #[test]
    fn abbreviations_expand() {
        assert_eq!(expand_one("б-р"), "бульвар");
        assert_eq!(expand_one("ул"), "улица");
        assert_eq!(expand_one("пр-т"), "проспект");
        assert_eq!(expand_words("Перервинский б-р"), "перервинский бульвар");
    }
}
