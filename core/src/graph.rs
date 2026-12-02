// SPDX-License-Identifier: AGPL-3.0-only
//! Compact pedestrian graph and A* routing.
//!
//! The file format is documented in `tools/peleng-data` (writer) and parsed
//! here (reader). It is intentionally little-endian and column-oriented so
//! that the whole city graph fits in a few tens of megabytes.

use std::cmp::Ordering;
use std::collections::BinaryHeap;

const MAGIC: &[u8; 8] = b"PLGR0001";
const WALK_SPEED_MPS: f64 = 1.35;
const EARTH_R_M: f64 = 6_371_008.8;

#[derive(Debug)]
pub struct Graph {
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
}

impl Graph {
    pub fn from_bytes(data: &[u8]) -> Result<Self, String> {
        if data.len() < 64 || &data[0..8] != MAGIC {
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
        let _flags = data
            .get(off..off + edge_count)
            .ok_or_else(|| "graph flags truncated".to_string())?;

        Ok(Self {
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
        })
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
            // Sparse edge of the bbox: fall back to a linear scan.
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

    /// A* route between two coordinates. Returns metres and the polyline.
    pub fn route(
        &self,
        from: (f64, f64),
        to: (f64, f64),
    ) -> Option<(f64, Vec<(f64, f64)>)> {
        let start = self.nearest(from.0, from.1)?;
        let goal = self.nearest(to.0, to.1)?;
        let n = self.node_count;

        let mut g = vec![f64::INFINITY; n];
        let mut parent = vec![u32::MAX; n];
        let mut closed = vec![false; n];
        let mut heap: BinaryHeap<QState> = BinaryHeap::new();

        let (glat, glon) = self.node_ll(goal);
        g[start] = 0.0;
        heap.push(QState {
            f: haversine_m(from.0, from.1, glat, glon) / WALK_SPEED_MPS,
            node: start as u32,
        });

        let mut found = false;
        while let Some(QState { f: _, node }) = heap.pop() {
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
                let len_m = self.edge_len_cm[e] as f64 / 100.0;
                let cand = g[u] + len_m;
                if cand < g[v] {
                    g[v] = cand;
                    parent[v] = u as u32;
                    let (vlat, vlon) = self.node_ll(v);
                    let h = haversine_m(vlat, vlon, glat, glon) / WALK_SPEED_MPS;
                    heap.push(QState {
                        f: cand + h,
                        node: v as u32,
                    });
                }
            }
        }

        if !found {
            return None;
        }

        let mut path = Vec::new();
        let mut cur = goal as u32;
        while cur != u32::MAX {
            path.push(self.node_ll(cur as usize));
            if cur as usize == start {
                break;
            }
            cur = parent[cur as usize];
        }
        path.reverse();
        if path.first().is_none_or(|p| p.0 != from.0) {
            path.insert(0, from);
        }
        path.push(to);

        let mut total = 0.0;
        for w in path.windows(2) {
            total += haversine_m(w[0].0, w[0].1, w[1].0, w[1].1);
        }
        Some((total, path))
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
        // Min-heap on f.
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
        let (len, pts) = g
            .route((55.7539, 37.6208), (55.7765, 37.5816))
            .expect("route Red Square -> Belorussky");
        assert!(len > 2_500.0 && len < 9_000.0, "len={len}");
        assert!(pts.len() > 10, "points={}", pts.len());
    }

    #[test]
    fn haversine_is_sane() {
        // Red Square to Belorussky station is roughly 3.2 km.
        let d = haversine_m(55.7539, 37.6208, 55.7765, 37.5816);
        assert!((d - 3_500.0).abs() < 700.0, "d={d}");
    }
}
