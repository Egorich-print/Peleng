// SPDX-License-Identifier: AGPL-3.0-only
//! Extracts metro (subway / light_rail) route relations from an OSM extract
//! into a compact GeoJSON overlay: one LineString per member way, plus metro
//! station points. Forward/backward route relations are merged by `ref`, and
//! service tracks outside route relations are ignored.

use std::collections::{BTreeMap, HashMap, HashSet};
use std::fs::File;
use std::io::{BufWriter, Write};

use osmpbf::{Element, ElementReader, RelMemberType};

struct Route {
    name: String,
    ref_: String,
    colour: String,
    route: String,
    ways: Vec<i64>,
}

struct Group {
    name: String,
    colour: String,
    route: String,
    ways: HashSet<i64>,
}

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let mut pbf = String::new();
    let mut out = String::new();
    let mut it = std::env::args().skip(1);
    while let Some(a) = it.next() {
        match a.as_str() {
            "--pbf" => pbf = it.next().ok_or("--pbf needs a path")?,
            "--out" => out = it.next().ok_or("--out needs a path")?,
            other => return Err(format!("unknown argument {other}").into()),
        }
    }
    if pbf.is_empty() || out.is_empty() {
        return Err("usage: --pbf <file> --out <metro.geojson>".into());
    }

    // Pass 1: route relations.
    let mut routes: Vec<Route> = Vec::new();
    let mut member_ways: HashSet<i64> = HashSet::new();
    let reader = ElementReader::from_path(&pbf)?;
    reader.for_each(|element| {
        if let Element::Relation(rel) = element {
            let mut typ = None;
            let mut route = None;
            let mut name = String::new();
            let mut ref_ = String::new();
            let mut colour = String::new();
            for (k, v) in rel.tags() {
                match k {
                    "type" => typ = Some(v),
                    "route" => route = Some(v),
                    "name" => name = v.to_string(),
                    "ref" => ref_ = v.to_string(),
                    "colour" | "color" => colour = v.to_string(),
                    _ => {}
                }
            }
            let is_metro =
                typ == Some("route") && matches!(route, Some("subway") | Some("light_rail"));
            if !is_metro {
                return;
            }
            let ways: Vec<i64> = rel
                .members()
                .filter(|m| matches!(m.member_type, RelMemberType::Way))
                .map(|m| m.member_id)
                .collect();
            member_ways.extend(ways.iter().copied());
            let colour_norm = normalize_colour(&colour, &name);
            routes.push(Route {
                name,
                ref_,
                colour: colour_norm,
                route: route.unwrap_or("subway").to_string(),
                ways,
            });
        }
    })?;
    eprintln!("route relations: {}", routes.len());

    // Merge forward/backward relations by ref (or name when ref is empty).
    let mut groups: BTreeMap<String, Group> = BTreeMap::new();
    for r in routes {
        let key = if r.ref_.is_empty() {
            r.name.clone()
        } else {
            r.ref_.clone()
        };
        let g = groups.entry(key).or_insert_with(|| Group {
            name: r.name.clone(),
            colour: r.colour.clone(),
            route: r.route.clone(),
            ways: HashSet::new(),
        });
        g.ways.extend(r.ways);
    }
    eprintln!("line groups: {}", groups.len());
    for (key, g) in &groups {
        eprintln!("  ref={} | {} | {} | {} ways", key, g.name, g.colour, g.ways.len());
    }

    // Pass 2: member ways.
    let mut ways: HashMap<i64, Vec<i64>> = HashMap::new();
    let reader = ElementReader::from_path(&pbf)?;
    reader.for_each(|element| {
        if let Element::Way(way) = element {
            let id = way.id();
            if member_ways.contains(&id) {
                let refs: Vec<i64> = way.refs().collect();
                if refs.len() >= 2 {
                    ways.insert(id, refs);
                }
            }
        }
    })?;
    eprintln!("member ways with geometry: {}", ways.len());

    // Pass 3: coordinates and metro stations.
    let needed: HashSet<i64> = ways.values().flatten().copied().collect();
    let mut coords: HashMap<i64, (f64, f64)> = HashMap::with_capacity(needed.len());
    let mut stations: Vec<(String, f64, f64)> = Vec::new();
    let reader = ElementReader::from_path(&pbf)?;
    reader.for_each(|element| {
        let (id, lat, lon, tags): (i64, f64, f64, Vec<(&str, &str)>) = match element {
            Element::Node(n) => (n.id(), n.lat(), n.lon(), n.tags().collect()),
            Element::DenseNode(n) => (n.id(), n.lat(), n.lon(), n.tags().collect()),
            _ => return,
        };
        if needed.contains(&id) {
            coords.insert(id, (lat, lon));
        }
        let mut name = String::new();
        let mut is_metro_station = false;
        for (k, v) in tags {
            if k == "name" {
                name = v.to_string();
            }
            if k == "station" && (v == "subway" || v == "light_rail") {
                is_metro_station = true;
            }
        }
        if is_metro_station && !name.is_empty() {
            stations.push((name, lat, lon));
        }
    })?;
    eprintln!("coords: {}, metro stations: {}", coords.len(), stations.len());

    // Output.
    let mut w = BufWriter::new(File::create(&out)?);
    write!(w, "{{\"type\":\"FeatureCollection\",\"features\":[")?;
    let mut first = true;
    let mut features = 0usize;
    for (key, group) in &groups {
        let mut wids: Vec<i64> = group.ways.iter().copied().collect();
        wids.sort_unstable();
        for wid in wids {
            let Some(refs) = ways.get(&wid) else { continue };
            let points: Vec<(f64, f64)> = refs
                .iter()
                .filter_map(|id| coords.get(id).map(|(lat, lon)| (*lon, *lat)))
                .collect();
            if points.len() < 2 {
                continue;
            }
            if !first {
                write!(w, ",")?;
            }
            first = false;
            features += 1;
            write!(
                w,
                "{{\"type\":\"Feature\",\"properties\":{{\"kind\":\"line\",\"name\":\"{}\",\"ref\":\"{}\",\"colour\":\"{}\",\"route\":\"{}\"}},\"geometry\":{{\"type\":\"LineString\",\"coordinates\":[",
                esc(&group.name),
                esc(key),
                esc(&group.colour),
                esc(&group.route)
            )?;
            for (i, (lon, lat)) in points.iter().enumerate() {
                if i > 0 {
                    write!(w, ",")?;
                }
                write!(w, "[{lon:.7},{lat:.7}]")?;
            }
            write!(w, "]}}}}")?;
        }
    }
    for (name, lat, lon) in &stations {
        if !first {
            write!(w, ",")?;
        }
        first = false;
        features += 1;
        write!(
            w,
            "{{\"type\":\"Feature\",\"properties\":{{\"kind\":\"station\",\"name\":\"{}\"}},\"geometry\":{{\"type\":\"Point\",\"coordinates\":[{lon:.7},{lat:.7}]}}}}",
            esc(name)
        )?;
    }
    write!(w, "]}}")?;
    w.flush()?;
    eprintln!("features: {features}, written {out}");
    Ok(())
}

fn normalize_colour(raw: &str, name: &str) -> String {
    let v = raw.trim();
    if v.starts_with('#') && (v.len() == 7 || v.len() == 4) {
        return v.to_string();
    }
    let known = match name.to_lowercase().as_str() {
        n if n.contains("сокольническ") => "#E42313",
        n if n.contains("замоскворецк") => "#4FB04F",
        n if n.contains("арбатско-покровск") => "#0072BA",
        n if n.contains("филёвск") || n.contains("филевск") => "#1EBCEF",
        n if n.contains("кольцев") => "#A35539",
        n if n.contains("калужско-рижск") => "#F07E23",
        n if n.contains("таганско-краснопресненск") => "#943E90",
        n if n.contains("калининск") => "#FFCD1C",
        n if n.contains("серпуховско-тимирязевск") => "#ADACAC",
        n if n.contains("люблинско-дмитровск") => "#BED12C",
        n if n.contains("большая кольцевая") => "#78C7C9",
        n if n.contains("бутовск") => "#bac8e8",
        n if n.contains("некрасовск") => "#F088B6",
        n if n.contains("троицк") => "#007763",
        n if n.contains("рублёво-архангельск") || n.contains("рублево-архангельск") => "#474a51",
        _ => "",
    };
    if !known.is_empty() {
        return known.to_string();
    }
    match v.to_lowercase().as_str() {
        "red" => "#E42313".into(),
        "green" => "#4FB04F".into(),
        "blue" => "#0072BA".into(),
        "orange" => "#F07E23".into(),
        "purple" => "#943E90".into(),
        "yellow" => "#FFCD1C".into(),
        "brown" => "#A35539".into(),
        "grey" | "gray" => "#ADACAC".into(),
        "pink" => "#F088B6".into(),
        _ => "#8230A4".into(),
    }
}

fn esc(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for ch in s.chars() {
        match ch {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            c if (c as u32) < 0x20 => out.push_str(&format!("\\u{:04x}", c as u32)),
            c => out.push(c),
        }
    }
    out
}
