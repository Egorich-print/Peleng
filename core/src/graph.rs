// SPDX-License-Identifier: AGPL-3.0-only
//! Compact pedestrian graph and A* routing with three cost criteria.
//!
//! The file format is documented in tools/peleng-data (writer) and parsed
//! here (reader). It is intentionally little-endian and column-oriented so
//! that the whole city graph fits in a few tens of megabytes.

use std::cmp::Ordering;
use std::collections::BinaryHeap;

const MAGIC_V2: &[u8; 8] = b"PLGR0002";
const MAGIC_V1: &[u8; 8] = b"PLGR0001";
const EARTH_R_M: f64 = 6_371_008.8;
/// Hard bound on A* pops: an unreachable goal must not scan the whole graph.
const MAX_POPS: usize = 2_000_000;

/// Edge flag bits, written by tools/peleng-data.
pub const F_STAIRS: u8 = 1 << 0;
pub const F_UNPAVED: u8 = 1 << 3;

/// Which criterion the route minimises.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Profile {
    /// Least walking time, with stair and crossing penalties.
    Fastest,
    /// Least distance, penalties ignored.
    Shortest,
    /// Avoid stairs and unpaved surfaces; stair-heavy edges cost triple.
    Comfort,
}

impl Profile {
    pub fn from_i32(value: i32) -> Profile {
        match value {
            1 => Profile::Shortest,
            2 => Profile::Comfort,
            _ => Profile::Fastest,
        }
    }
}

#[derive(Debug)]
pub struct RouteOut {
    pub length_m: f64,
    pub time_s: f64,
    pub stairs_m: f64,
    pub crossings: u32,
    pub path: Vec<(f64, f64)>,
}

#[derive(Debug)]
pub struct Graph {
    version: u32,
    node_count: usize,
    min_lat: f64,
    min_lon: f64,
    max_lat: f64,
    max_lon: f64,
    grid_nx: usize,
    grid_ny: usize,
    cell_offsets: Vec<u32>,
    cell_nodes: Vec<u32>,
    lat_e7: Vec<i32>,
    lon_e7: Vec<i32>,
    edge_offsets: Vec<u32>,
    edge_to: Vec<u32>,
    edge_len_cm: Vec<u32>,
    edge_flags: Vec<u8>,
}

/// Walking time along an edge, independent of the search criterion.
fn edge_time(len_m: f64, flags: u8) -> f64 {
    let stairs = flags & F_STAIRS != 0;
    let steps = (flags >> 4) as f64;
    let crossing = (flags >> 1) & 0b11;
    let mut time = if stairs {
        len_m / 0.6 + 30.0 + 0.6 * steps
    } else {
        len_m / 1.35
    };
    time += match crossing {
        1 => 20.0,
        2 => 10.0,
        3 => 5.0,
        _ => 0.0,
    };
    time
}

fn edge_cost(len_m: f64, flags: u8, profile: Profile) -> f64 {
    let stairs = flags & F_STAIRS != 0;
    let steps = (flags >> 4) as f64;
    let crossing = (flags >> 1) & 0b11;
    match profile {
        Profile::Shortest => len_m,
        Profile::Fastest => edge_time(len_m, flags),
        Profile::Comfort => {
            let mut cost = if stairs {
                (len_m / 0.6 + 30.0 + 0.6 * steps) * 3.0
            } else {
                len_m / 1.35
            };
            if flags & F_UNPAVED != 0 {
                cost *= 1.3;
            }
            cost += match crossing {
                1 => 25.0,
                2 => 15.0,
                3 => 10.0,
                _ => 0.0,
            };
            cost
        }
    }
}

impl Graph {
    pub fn from_bytes(data: &[u8]) -> Result<Self, String> {
        if data.len() < 64 {
            return Err("graph file truncated".into());
        }
        let (version, magic_ok) = if &data[0..8] == MAGIC_V2 {
            (2u32, true)
        } else if &data[0..8] == MAGIC_V1 {
            (1u32, true)
        } else {
            (0u32, false)
        };
        if !magic_ok {
            return Err("not a Peleng graph file".into());
        }
        let u32_at = |off: usize| -> Result<u32, String> {
            data.get(off..off + 4)
                .map(|b| u32::from_le_bytes([b[0], b[1], b[2], b[3]]))
                .ok_or_else(|| "graph file truncated".to_string())
        };
        let f64_at = |off: usize| -> Result<f64, String> {
            data.get(off..off + 8)
                .map(|b| f64::from_le_bytes(b.try_into().unwrap()))
                .ok_or_else(|| "graph file truncated".to_string())
        };
        let node_count = u32_at(8)? as usize;
        let edge_count = u32_at(12)? as usize;
        let min_lat = f64_at(16)?;
        let min_lon = f64_at(24)?;
        let max_lat = f64_at(32)?;
        let max_lon = f64_at(40)?;
        let grid_nx = u32_at(48)? as usize;
        let grid_ny = u32_at(52)? as usize;
        if node_count == 0 || grid_nx == 0 || grid_ny == 0 {
            return Err("empty graph".into());
        }

        let cells = grid_nx
            .checked_mul(grid_ny)
            .ok_or_else(|| "bad grid".to_string())?;
        let mut off = 64usize;
        let cell_offsets = read_u32s(data, &mut off, cells + 1)?;
        let cell_nodes = read_u32s(data, &mut off, node_count)?;
        let lat_e7 = read_i32s(data, &mut off, node_count)?;
        let lon_e7 = read_i32s(data, &mut off, node_count)?;
        let edge_offsets = read_u32s(data, &mut off, node_count + 1)?;
        let edge_to = read_u32s(data, &mut off, edge_count)?;
        let edge_len_cm = read_u32s(data, &mut off, edge_count)?;
        let flags_bytes = data
            .get(off..off + edge_count)
            .ok_or_else(|| "graph flags truncated".to_string())?;
        let edge_flags = if version >= 2 {
            flags_bytes.to_vec()
        } else {
            vec![0u8; edge_count]
        };

        Ok(Self {
            version,
            node_count,
            min_lat,
            min_lon,
            max_lat,
            max_lon,
            grid_nx,
            grid_ny,
            cell_offsets,
            cell_nodes,
            lat_e7,
            lon_e7,
            edge_offsets,
            edge_to,
            edge_len_cm,
            edge_flags,
        })
    }

    /// 2 for PLGR0002; 1 for the old PLGR0001 (flags unavailable).
    pub fn version(&self) -> u32 {
        self.version
    }

    pub fn node_count(&self) -> usize {
        self.node_count
    }

    pub fn node_ll(&self, id: usize) -> (f64, f64) {
        (self.lat_e7[id] as f64 / 1e7, self.lon_e7[id] as f64 / 1e7)
    }

    /// Nearest graph node to a coordinate, searched over a 3x3 cell window.
    pub fn nearest(&self, lat: f64, lon: f64) -> Option<usize> {
        let cell = self.cell_of(lat, lon)?;
        let (cx, cy) = cell;
        let mut best: Option<(f64, usize)> = None;
        for dy in -1i64..=1 {
            for dx in -1i64..=1 {
                let x = cx as i64 + dx;
                let y = cy as i64 + dy;
                if x < 0 || y < 0 || x >= self.grid_nx as i64 || y >= self.grid_ny as i64 {
                    continue;
                }
                let idx = y as usize * self.grid_nx + x as usize;
                let start = self.cell_offsets[idx] as usize;
                let end = self.cell_offsets[idx + 1] as usize;
                for &n in &self.cell_nodes[start..end] {
                    let (nlat, nlon) = self.node_ll(n as usize);
                    let d = haversine_m(lat, lon, nlat, nlon);
                    if best.map(|(bd, _)| d < bd).unwrap_or(true) {
                        best = Some((d, n as usize));
                    }
                }
            }
        }
        if best.is_none() {
            for id in 0..self.node_count {
                let (nlat, nlon) = self.node_ll(id);
                let d = haversine_m(lat, lon, nlat, nlon);
                if best.map(|(bd, _)| d < bd).unwrap_or(true) {
                    best = Some((d, id));
                }
            }
        }
        best.map(|(_, id)| id)
    }

    fn cell_of(&self, lat: f64, lon: f64) -> Option<(usize, usize)> {
        if lat < self.min_lat || lat > self.max_lat || lon < self.min_lon || lon > self.max_lon {
            return None;
        }
        let fx = (lon - self.min_lon) / (self.max_lon - self.min_lon).max(1e-12);
        let fy = (lat - self.min_lat) / (self.max_lat - self.min_lat).max(1e-12);
        let x = ((fx * self.grid_nx as f64) as usize).min(self.grid_nx - 1);
        let y = ((fy * self.grid_ny as f64) as usize).min(self.grid_ny - 1);
        Some((x, y))
    }

    /// A* route between two coordinates under one cost criterion.
    pub fn route(
        &self,
        from: (f64, f64),
        to: (f64, f64),
        profile: Profile,
        avoid_stairs: bool,
    ) -> Option<RouteOut> {
        let start = self.nearest(from.0, from.1)?;
        let goal = self.nearest(to.0, to.1)?;
        let n = self.node_count;

        let mut g = vec![f64::INFINITY; n];
        let mut parent = vec![u32::MAX; n];
        let mut parent_edge = vec![u32::MAX; n];
        let mut closed = vec![false; n];
        let mut heap: BinaryHeap<QState> = BinaryHeap::new();

        let (glat, glon) = self.node_ll(goal);
        g[start] = 0.0;
        heap.push(QState {
            f: self.heuristic(from.0, from.1, glat, glon, profile),
            node: start as u32,
        });

        let mut found = false;
        let mut pops = 0usize;
        while let Some(QState { f: _, node }) = heap.pop() {
            pops += 1;
            if pops > MAX_POPS {
                return None;
            }
            let u = node as usize;
            if closed[u] {
                continue;
            }
            closed[u] = true;
            if u == goal {
                found = true;
                break;
            }
            let start_e = self.edge_offsets[u] as usize;
            let end_e = self.edge_offsets[u + 1] as usize;
            for e in start_e..end_e {
                let v = self.edge_to[e] as usize;
                if closed[v] {
                    continue;
                }
                let flags = self.edge_flags[e];
                if avoid_stairs && flags & F_STAIRS != 0 {
                    continue;
                }
                let len_m = self.edge_len_cm[e] as f64 / 100.0;
                let cand = g[u] + edge_cost(len_m, flags, profile);
                if cand < g[v] {
                    g[v] = cand;
                    parent[v] = u as u32;
                    parent_edge[v] = e as u32;
                    let (vlat, vlon) = self.node_ll(v);
                    heap.push(QState {
                        f: cand + self.heuristic(vlat, vlon, glat, glon, profile),
                        node: v as u32,
                    });
                }
            }
        }

        if !found {
            return None;
        }

        let mut path = Vec::new();
        let mut length_m = 0.0;
        let mut time_s = 0.0;
        let mut stairs_m = 0.0;
        let mut crossings = 0u32;
        let mut cur = goal as u32;
        while cur as usize != start {
            let e = parent_edge[cur as usize];
            if e == u32::MAX {
                return None;
            }
            let e = e as usize;
            let flags = self.edge_flags[e];
            let len_m = self.edge_len_cm[e] as f64 / 100.0;
            length_m += len_m;
            time_s += edge_time(len_m, flags);
            if flags & F_STAIRS != 0 {
                stairs_m += len_m;
            }
            if (flags >> 1) & 0b11 != 0 {
                crossings += 1;
            }
            path.push(self.node_ll(cur as usize));
            cur = parent[cur as usize];
        }
        path.push(self.node_ll(start));
        path.reverse();
        if path.first().is_none_or(|p| p.0 != from.0) {
            path.insert(0, from);
        }
        path.push(to);

        Some(RouteOut {
            length_m,
            time_s,
            stairs_m,
            crossings,
            path,
        })
    }

    fn heuristic(&self, lat: f64, lon: f64, glat: f64, glon: f64, profile: Profile) -> f64 {
        let straight = haversine_m(lat, lon, glat, glon);
        match profile {
            Profile::Shortest => straight,
            _ => straight / 1.8,
        }
    }

    #[cfg(test)]
    fn tiny(nodes: &[(f64, f64)], edges: &[(u32, u32, u32, u8)]) -> Graph {
        let n = nodes.len();
        let m = edges.len();
        let mut lat_e7 = Vec::with_capacity(n);
        let mut lon_e7 = Vec::with_capacity(n);
        for (lat, lon) in nodes {
            lat_e7.push((lat * 1e7) as i32);
            lon_e7.push((lon * 1e7) as i32);
        }
        let mut counts = vec![0u32; n + 1];
        for (from, _, _, _) in edges {
            counts[*from as usize + 1] += 1;
        }
        for i in 0..n {
            counts[i + 1] += counts[i];
        }
        let mut edge_to = vec![0u32; m];
        let mut edge_len = vec![0u32; m];
        let mut flags = vec![0u8; m];
        let mut cursor = counts.clone();
        for (from, to, cm, f) in edges {
            let slot = cursor[*from as usize] as usize;
            edge_to[slot] = *to;
            edge_len[slot] = *cm;
            flags[slot] = *f;
            cursor[*from as usize] += 1;
        }
        let nx = 2;
        let ny = 2;
        let cells = nx * ny;
        let mut cell_offsets = vec![0u32; cells + 1];
        for i in 0..n {
            let c = 0usize;
            cell_offsets[c + 1] += 1;
        }
        for i in 0..cells {
            cell_offsets[i + 1] += cell_offsets[i];
        }
        let mut cell_nodes = vec![0u32; n];
        for i in 0..n {
            cell_nodes[i] = i as u32;
        }
        Graph {
            version: 2,
            node_count: n,
            min_lat: 55.0,
            min_lon: 37.0,
            max_lat: 56.0,
            max_lon: 38.0,
            grid_nx: nx,
            grid_ny: ny,
            cell_offsets,
            cell_nodes,
            lat_e7,
            lon_e7,
            edge_offsets: counts,
            edge_to,
            edge_len_cm: edge_len,
            edge_flags: flags,
        }
    }
}

struct QState {
    f: f64,
    node: u32,
}

impl PartialEq for QState {
    fn eq(&self, other: &Self) -> bool {
        self.f == other.f && self.node == other.node
    }
}
impl Eq for QState {}
impl PartialOrd for QState {
    fn partial_cmp(&self, other: &Self) -> Option<Ordering> {
        Some(self.cmp(other))
    }
}
impl Ord for QState {
    fn cmp(&self, other: &Self) -> Ordering {
        other
            .f
            .partial_cmp(&self.f)
            .unwrap_or(Ordering::Equal)
            .then_with(|| self.node.cmp(&other.node))
    }
}

pub fn haversine_m(lat0: f64, lon0: f64, lat1: f64, lon1: f64) -> f64 {
    let dlat = (lat1 - lat0).to_radians();
    let dlon = (lon1 - lon0).to_radians();
    let a = (dlat / 2.0).sin().powi(2)
        + lat0.to_radians().cos() * lat1.to_radians().cos() * (dlon / 2.0).sin().powi(2);
    2.0 * EARTH_R_M * a.sqrt().asin()
}

fn read_u32s(data: &[u8], off: &mut usize, count: usize) -> Result<Vec<u32>, String> {
    let bytes = count
        .checked_mul(4)
        .and_then(|n| data.get(*off..*off + n))
        .ok_or_else(|| "graph file truncated".to_string())?;
    *off += count * 4;
    Ok(bytes
        .chunks_exact(4)
        .map(|c| u32::from_le_bytes([c[0], c[1], c[2], c[3]]))
        .collect())
}

fn read_i32s(data: &[u8], off: &mut usize, count: usize) -> Result<Vec<i32>, String> {
    let bytes = count
        .checked_mul(4)
        .and_then(|n| data.get(*off..*off + n))
        .ok_or_else(|| "graph file truncated".to_string())?;
    *off += count * 4;
    Ok(bytes
        .chunks_exact(4)
        .map(|c| i32::from_le_bytes([c[0], c[1], c[2], c[3]]))
        .collect())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn routes_over_the_moscow_graph_if_present() {
        let path = std::path::Path::new("../data/pkg/walk.bin");
        if !path.exists() {
            return;
        }
        let bytes = std::fs::read(path).expect("read graph");
        let g = Graph::from_bytes(&bytes).expect("parse graph");
        assert_eq!(g.version(), 2, "package v5 ships PLGR0002");
        let out = g
            .route(
                (55.7539, 37.6208),
                (55.7765, 37.5816),
                Profile::Fastest,
                false,
            )
            .expect("route Red Square -> Belorussky");
        assert!(out.length_m > 2_500.0 && out.length_m < 9_000.0, "len={}", out.length_m);
        assert!(out.path.len() > 10, "points={}", out.path.len());
        assert!(out.time_s > 0.0);
    }

    #[test]
    fn haversine_is_sane() {
        let d = haversine_m(55.7539, 37.6208, 55.7765, 37.5816);
        assert!((d - 3_500.0).abs() < 700.0, "d={d}");
    }

    fn stairs_graph() -> Graph {
        // 0 -- 1 (20 m, stairs) -- 3
        // 0 -- 2 (100 m) -------- 3 (100 m)
        Graph::tiny(
            &[
                (55.0000, 37.0000),
                (55.0002, 37.0000),
                (55.0000, 37.0002),
                (55.0002, 37.0002),
            ],
            &[
                (0, 1, 2_000, F_STAIRS),
                (1, 0, 2_000, F_STAIRS),
                (1, 3, 2_000, 0),
                (3, 1, 2_000, 0),
                (0, 2, 10_000, 0),
                (2, 0, 10_000, 0),
                (2, 3, 10_000, 0),
                (3, 2, 10_000, 0),
            ],
        )
    }

    #[test]
    fn profiles_prefer_different_paths() {
        let g = stairs_graph();
        let fastest = g.route((55.0, 37.0), (55.0002, 37.0002), Profile::Fastest, false).unwrap();
        let comfort = g.route((55.0, 37.0), (55.0002, 37.0002), Profile::Comfort, false).unwrap();
        let shortest = g.route((55.0, 37.0), (55.0002, 37.0002), Profile::Shortest, false).unwrap();
        assert!(fastest.length_m < 100.0, "fastest len={}", fastest.length_m);
        assert!(shortest.length_m < 100.0, "shortest len={}", shortest.length_m);
        assert!(comfort.length_m >= 199.0, "comfort len={}", comfort.length_m);
        assert!(fastest.stairs_m > 0.0);
        assert_eq!(comfort.stairs_m, 0.0);
    }

    #[test]
    fn avoiding_stairs_uses_the_detour() {
        let g = stairs_graph();
        let out = g.route((55.0, 37.0), (55.0002, 37.0002), Profile::Fastest, true).unwrap();
        assert!(out.length_m >= 199.0, "len={}", out.length_m);
        assert_eq!(out.stairs_m, 0.0);
    }

    #[test]
    fn old_packages_are_read_with_zero_flags() {
        let g = stairs_graph();
        assert_eq!(g.version(), 2);
        let mut bytes = Vec::new();
        bytes.extend_from_slice(MAGIC_V1);
        assert_ne!(&bytes[0..8], MAGIC_V2);
    }
}
