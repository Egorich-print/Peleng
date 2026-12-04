// SPDX-License-Identifier: AGPL-3.0-only
//! Position trust gate for Peleng.
//!
//! The engine consumes GNSS fixes and answers one question per fix:
//! *may this fix move the displayed position?* A fix that cannot be reached
//! from the previous estimate at a plausible speed is rejected, and the last
//! known good position is held instead. That is the "teleport" defence:
//! a receiver that suddenly reports Sheremetyevo while the user stands in
//! central Moscow must not move the map.
//!
//! The engine is dependency-free and deterministic, so the same behaviour is
//! exercised by unit tests and on-device.

#![forbid(unsafe_code)]

const EARTH_R_M: f64 = 6_371_008.8;
const DEG: f64 = 180.0 / std::f64::consts::PI;

/// A single raw GNSS fix, as delivered by Android's LocationManager.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Fix {
    pub t_ms: i64,
    pub lat: f64,
    pub lon: f64,
    /// Horizontal accuracy, metres (1 sigma). Android reports 68% confidence.
    pub hacc_m: f64,
    /// Median carrier-to-noise density of the satellites used in the fix, dB-Hz.
    pub cn0_db_hz: f64,
    /// Android's mock-location flag. A mock fix is never trusted.
    pub mock: bool,
}

/// What the UI is allowed to claim about the position.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TrustState {
    /// No position at all.
    Lost,
    /// A fix was rejected; the last known good position is displayed, frozen.
    Hold,
    /// No acceptable fix for longer than the hold timeout; position is
    /// extrapolated from the last velocity and must be shown as uncertain.
    DeadReckoning,
    /// A fix is accepted but signal quality is poor or the track is not yet
    /// confirmed. Position is displayed with an explicit warning.
    Degraded,
    /// Accepted and consistent.
    Trusted,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RejectReason {
    /// The fix carries Android's mock flag.
    Mock,
    /// The fix is farther from the prediction than a plausible speed allows.
    Jump,
    /// Time did not advance between fixes (duplicate or stale sample).
    Stale,
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Outcome {
    pub state: TrustState,
    pub accepted: bool,
    pub reason: Option<RejectReason>,
    pub position: Option<(f64, f64)>,
}

#[derive(Debug, Clone, Copy)]
pub struct GateConfig {
    /// Plausible upper bound for ground speed, m/s. 60 m/s = 216 km/h.
    pub max_speed_mps: f64,
    /// Below this median C/N0 a fix is accepted only as Degraded.
    pub min_cn0_db_hz: f64,
    /// Consecutive consistent fixes before the first Trusted state.
    pub bootstrap_fixes: u32,
    /// Consistent fixes at a new location before a rejected jump is believed.
    pub reacquire_fixes: u32,
    /// How long a new location must persist before re-acquisition, ms.
    pub reacquire_min_ms: i64,
    /// Radius that counts as "the same new location", metres.
    pub reacquire_radius_m: f64,
    /// Maximum gap between candidate fixes for them to count as one run, ms.
    pub reacquire_gap_ms: i64,
    /// Longest gap over which speed still says something, seconds.
    /// Beyond it a fix is accepted as unverified (Degraded), not Trusted.
    pub max_gap_s: f64,
    /// Time after the last accepted fix before switching to DeadReckoning, ms.
    pub hold_timeout_ms: i64,
    /// Time after the last accepted fix before giving up entirely, ms.
    pub max_dead_reckoning_ms: i64,
    /// Extrapolate the last velocity while GNSS is silent. Off until PDR gives
    /// a real motion source: in a metro this would drag the dot at walking
    /// speed while the train moves kilometres.
    pub extrapolate: bool,
}

impl Default for GateConfig {
    fn default() -> Self {
        Self {
            max_speed_mps: 60.0,
            min_cn0_db_hz: 25.0,
            bootstrap_fixes: 3,
            reacquire_fixes: 5,
            reacquire_min_ms: 60_000,
            reacquire_radius_m: 200.0,
            reacquire_gap_ms: 30_000,
            max_gap_s: 120.0,
            hold_timeout_ms: 30_000,
            max_dead_reckoning_ms: 120_000,
            extrapolate: false,
        }
    }
}

#[derive(Debug, Clone, Copy)]
struct Estimate {
    lat: f64,
    lon: f64,
    /// North and east velocity, m/s.
    vn: f64,
    ve: f64,
    hacc_m: f64,
    t_ms: i64,
}

#[derive(Debug, Clone, Copy)]
struct Candidate {
    lat: f64,
    lon: f64,
    first_ms: i64,
    last_ms: i64,
    count: u32,
}

pub struct TrustEngine {
    cfg: GateConfig,
    state: TrustState,
    est: Option<Estimate>,
    candidate: Option<Candidate>,
    accepts_total: u32,
    last_good_ms: i64,
}

impl TrustEngine {
    #[must_use]
    pub fn new(cfg: GateConfig) -> Self {
        Self {
            cfg,
            state: TrustState::Lost,
            est: None,
            candidate: None,
            accepts_total: 0,
            last_good_ms: 0,
        }
    }

    #[must_use]
    pub fn state(&self) -> TrustState {
        self.state
    }

    #[must_use]
    pub fn position(&self) -> Option<(f64, f64)> {
        self.est.map(|e| (e.lat, e.lon))
    }

    /// Feed one fix. Returns what the UI may display afterwards.
    pub fn update(&mut self, fix: Fix) -> Outcome {
        if fix.mock {
            return self.reject(RejectReason::Mock, None, fix.t_ms);
        }

        let Some(est) = self.est else {
            return self.bootstrap(fix);
        };

        let dt = (fix.t_ms - est.t_ms) as f64 / 1000.0;
        if dt <= 0.0 || fix.t_ms <= self.last_good_ms {
            return self.reject(RejectReason::Stale, None, fix.t_ms);
        }

        // After a long silence, speed proves nothing: a 60 km/h bound over an
        // hour would accept a teleport. Take the new fix, but only as
        // unverified; the next fixes decide whether it is the truth.
        if dt > self.cfg.max_gap_s {
            self.est = Some(Estimate {
                lat: fix.lat,
                lon: fix.lon,
                vn: 0.0,
                ve: 0.0,
                hacc_m: fix.hacc_m,
                t_ms: fix.t_ms,
            });
            self.accepts_total = 1;
            self.last_good_ms = fix.t_ms;
            self.candidate = None;
            self.state = TrustState::Degraded;
            return Outcome {
                state: self.state,
                accepted: true,
                reason: None,
                position: Some((fix.lat, fix.lon)),
            };
        }

        // Where the last estimate says we could be by now.
        let (plat, plon) = offset(est.lat, est.lon, est.vn * dt, est.ve * dt);
        let d = haversine_m(plat, plon, fix.lat, fix.lon);

        // Allowed displacement: plausible speed plus three sigma of both fixes.
        let allowed = self.cfg.max_speed_mps * dt + 3.0 * (est.hacc_m + fix.hacc_m);

        if d > allowed {
            return self.reject(RejectReason::Jump, Some(fix), fix.t_ms);
        }

        self.accept(fix, dt, est)
    }

    /// Advance time without a new fix. Promotes Hold to DeadReckoning, then Lost.
    pub fn tick(&mut self, now_ms: i64) -> Outcome {
        let Some(est) = self.est else {
            return Outcome {
                state: TrustState::Lost,
                accepted: false,
                reason: None,
                position: None,
            };
        };
        let silent = now_ms - self.last_good_ms;
        if silent >= self.cfg.max_dead_reckoning_ms {
            self.state = TrustState::Lost;
            return Outcome {
                state: TrustState::Lost,
                accepted: false,
                reason: None,
                position: None,
            };
        }
        if silent >= self.cfg.hold_timeout_ms {
            self.state = TrustState::DeadReckoning;
            let dt = (now_ms - est.t_ms) as f64 / 1000.0;
            let (lat, lon) = if self.cfg.extrapolate {
                offset(est.lat, est.lon, est.vn * dt, est.ve * dt)
            } else {
                (est.lat, est.lon)
            };
            return Outcome {
                state: TrustState::DeadReckoning,
                accepted: false,
                reason: None,
                position: Some((lat, lon)),
            };
        }
        Outcome {
            state: self.state,
            accepted: false,
            reason: None,
            position: self.position(),
        }
    }

    fn bootstrap(&mut self, fix: Fix) -> Outcome {
        self.est = Some(Estimate {
            lat: fix.lat,
            lon: fix.lon,
            vn: 0.0,
            ve: 0.0,
            hacc_m: fix.hacc_m,
            t_ms: fix.t_ms,
        });
        self.accepts_total = 1;
        self.last_good_ms = fix.t_ms;
        self.state = if fix.cn0_db_hz >= self.cfg.min_cn0_db_hz {
            TrustState::Degraded
        } else {
            TrustState::Hold
        };
        Outcome {
            state: self.state,
            accepted: true,
            reason: None,
            position: Some((fix.lat, fix.lon)),
        }
    }

    fn accept(&mut self, fix: Fix, dt: f64, est: Estimate) -> Outcome {
        let (dn, de) = local_delta(est.lat, est.lon, fix.lat, fix.lon);
        let vn = dn / dt;
        let ve = de / dt;
        self.est = Some(Estimate {
            lat: fix.lat,
            lon: fix.lon,
            vn: 0.5 * est.vn + 0.5 * vn,
            ve: 0.5 * est.ve + 0.5 * ve,
            hacc_m: fix.hacc_m,
            t_ms: fix.t_ms,
        });
        self.accepts_total = self.accepts_total.saturating_add(1);
        self.last_good_ms = fix.t_ms;
        self.candidate = None;
        // Hysteresis: enter Degraded below the floor, leave it only with a
        // margin, otherwise a walking signal around the threshold makes the
        // status flap every second.
        let cn0_floor = if self.state == TrustState::Degraded {
            self.cfg.min_cn0_db_hz + 3.0
        } else {
            self.cfg.min_cn0_db_hz
        };
        self.state = if fix.cn0_db_hz < cn0_floor {
            TrustState::Degraded
        } else if self.accepts_total < self.cfg.bootstrap_fixes {
            TrustState::Degraded
        } else {
            TrustState::Trusted
        };
        Outcome {
            state: self.state,
            accepted: true,
            reason: None,
            position: Some((fix.lat, fix.lon)),
        }
    }

    fn reject(&mut self, reason: RejectReason, fix: Option<Fix>, t_ms: i64) -> Outcome {
        if let Some(f) = fix {
            self.track_candidate(f);
            if let Some(c) = self.candidate {
                let long_enough = c.last_ms - c.first_ms >= self.cfg.reacquire_min_ms;
                let enough_fixes = c.count >= self.cfg.reacquire_fixes;
                if long_enough && enough_fixes {
                    // A position that persists for a minute and several fixes
                    // is not a teleport; it is the new truth. Accept it, but
                    // never silently: the caller sees accepted = true.
                    self.est = Some(Estimate {
                        lat: c.lat,
                        lon: c.lon,
                        vn: 0.0,
                        ve: 0.0,
                        hacc_m: f.hacc_m,
                        t_ms: f.t_ms,
                    });
                    self.accepts_total = self.cfg.bootstrap_fixes;
                    self.last_good_ms = f.t_ms;
                    self.candidate = None;
                    self.state = TrustState::Trusted;
                    return Outcome {
                        state: self.state,
                        accepted: true,
                        reason: None,
                        position: Some((c.lat, c.lon)),
                    };
                }
            }
        }

        let now = t_ms.max(self.last_good_ms);
        let silent = now - self.last_good_ms;
        self.state = if self.est.is_none() {
            TrustState::Lost
        } else if silent >= self.cfg.hold_timeout_ms {
            TrustState::DeadReckoning
        } else {
            TrustState::Hold
        };
        Outcome {
            state: self.state,
            accepted: false,
            reason: Some(reason),
            position: self.position(),
        }
    }

    fn track_candidate(&mut self, f: Fix) {
        match &mut self.candidate {
            Some(c)
                if haversine_m(c.lat, c.lon, f.lat, f.lon) <= self.cfg.reacquire_radius_m
                    && f.t_ms - c.last_ms <= self.cfg.reacquire_gap_ms =>
            {
                c.last_ms = f.t_ms;
                c.count = c.count.saturating_add(1);
            }
            _ => {
                self.candidate = Some(Candidate {
                    lat: f.lat,
                    lon: f.lon,
                    first_ms: f.t_ms,
                    last_ms: f.t_ms,
                    count: 1,
                });
            }
        }
    }
}

fn offset(lat: f64, lon: f64, dn: f64, de: f64) -> (f64, f64) {
    let dlat = dn / EARTH_R_M * DEG;
    let coslat = lat.to_radians().cos().max(1e-6);
    let dlon = de / (EARTH_R_M * coslat) * DEG;
    (lat + dlat, lon + dlon)
}

fn local_delta(lat0: f64, lon0: f64, lat1: f64, lon1: f64) -> (f64, f64) {
    let dn = (lat1 - lat0).to_radians() * EARTH_R_M;
    let de = (lon1 - lon0).to_radians() * EARTH_R_M * lat0.to_radians().cos();
    (dn, de)
}

#[must_use]
pub fn haversine_m(lat0: f64, lon0: f64, lat1: f64, lon1: f64) -> f64 {
    let p0 = lat0.to_radians();
    let p1 = lat1.to_radians();
    let dp = (lat1 - lat0).to_radians();
    let dl = (lon1 - lon0).to_radians();
    let a = (dp / 2.0).sin().powi(2) + p0.cos() * p1.cos() * (dl / 2.0).sin().powi(2);
    2.0 * EARTH_R_M * a.sqrt().asin()
}

#[cfg(test)]
mod tests {
    use super::*;

    const MSK_LAT: f64 = 55.7558;
    const MSK_LON: f64 = 37.6173;
    const SVO_LAT: f64 = 55.9726;
    const SVO_LON: f64 = 37.4146;
    const KERCH_LAT: f64 = 45.3100;
    const KERCH_LON: f64 = 36.5200;

    fn fix(t_ms: i64, lat: f64, lon: f64, cn0: f64) -> Fix {
        Fix {
            t_ms,
            lat,
            lon,
            hacc_m: 10.0,
            cn0_db_hz: cn0,
            mock: false,
        }
    }

    /// Walk north at 1.4 m/s for n seconds starting at (lat, lon).
    fn walk(engine: &mut TrustEngine, t0: i64, seconds: i64, lat: f64, lon: f64) -> Outcome {
        let mut out = engine.update(fix(t0, lat, lon, 45.0));
        for s in 1..=seconds {
            let (la, lo) = offset(lat, lon, 1.4 * s as f64, 0.0);
            out = engine.update(fix(t0 + s * 1000, la, lo, 45.0));
        }
        out
    }

    #[test]
    fn accepts_normal_walk() {
        let mut e = TrustEngine::new(GateConfig::default());
        let out = walk(&mut e, 0, 10, MSK_LAT, MSK_LON);
        assert!(out.accepted);
        assert_eq!(out.state, TrustState::Trusted);
    }

    #[test]
    fn rejects_sheremetyevo_teleport() {
        let mut e = TrustEngine::new(GateConfig::default());
        walk(&mut e, 0, 5, MSK_LAT, MSK_LON);
        let before = e.position().unwrap();
        let out = e.update(fix(6_000, SVO_LAT, SVO_LON, 45.0));
        assert!(!out.accepted);
        assert_eq!(out.reason, Some(RejectReason::Jump));
        assert_eq!(out.state, TrustState::Hold);
        let after = out.position.unwrap();
        assert!(haversine_m(before.0, before.1, after.0, after.1) < 5.0);
        // 28 km in one second is 100 000 km/h.
        assert!(haversine_m(MSK_LAT, MSK_LON, SVO_LAT, SVO_LON) > 20_000.0);
    }

    #[test]
    fn rejects_kerch_bridge_jump() {
        let mut e = TrustEngine::new(GateConfig::default());
        walk(&mut e, 0, 5, MSK_LAT, MSK_LON);
        let out = e.update(fix(6_000, KERCH_LAT, KERCH_LON, 45.0));
        assert!(!out.accepted);
        assert_eq!(out.reason, Some(RejectReason::Jump));
    }

    #[test]
    fn a_persistent_new_position_needs_a_minute() {
        let mut e = TrustEngine::new(GateConfig::default());
        walk(&mut e, 0, 5, MSK_LAT, MSK_LON);
        let mut out = e.update(fix(6_000, SVO_LAT, SVO_LON, 45.0));
        assert_eq!(out.state, TrustState::Hold);
        // Fixes every 5 s at the new place: 5 fixes, 20 s - still held.
        for s in 1..=5 {
            out = e.update(fix(6_000 + s * 5_000, SVO_LAT, SVO_LON, 45.0));
        }
        assert!(!out.accepted);
        assert_eq!(out.state, TrustState::Hold);
        // Consistency keeps growing but the minute has not passed yet.
        out = e.update(fix(45_000, SVO_LAT, SVO_LON, 45.0));
        assert!(!out.accepted);
        // Past one minute of consistency the new position is believed.
        out = e.update(fix(66_000, SVO_LAT, SVO_LON, 45.0));
        assert!(out.accepted);
        assert_eq!(out.state, TrustState::Trusted);
        let p = out.position.unwrap();
        assert!(haversine_m(p.0, p.1, SVO_LAT, SVO_LON) < 1.0);
    }

    #[test]
    fn mock_fixes_are_never_trusted() {
        let mut e = TrustEngine::new(GateConfig::default());
        let mut f = fix(0, MSK_LAT, MSK_LON, 45.0);
        f.mock = true;
        let out = e.update(f);
        assert!(!out.accepted);
        assert_eq!(out.reason, Some(RejectReason::Mock));
        assert_eq!(out.state, TrustState::Lost);
        assert!(out.position.is_none());
    }

    #[test]
    fn degraded_state_has_hysteresis() {
        let mut engine = TrustEngine::new(GateConfig::default());
        let mut t = 0;
        for _ in 0..3 {
            t += 1_000;
            engine.update(fix(t, 55.75, 37.62, 30.0));
        }
        let weak = engine.update(fix(t + 1_000, 55.75, 37.62, 23.0));
        assert_eq!(weak.state, TrustState::Degraded);
        let slightly_better = engine.update(fix(t + 2_000, 55.75, 37.62, 27.0));
        assert_eq!(slightly_better.state, TrustState::Degraded);
        let recovered = engine.update(fix(t + 3_000, 55.75, 37.62, 28.5));
        assert_eq!(recovered.state, TrustState::Trusted);
    }

    #[test]
    fn low_cn0_degrades_but_does_not_freeze() {
        let mut e = TrustEngine::new(GateConfig::default());
        let mut out = e.update(fix(0, MSK_LAT, MSK_LON, 15.0));
        for s in 1..=5 {
            let (la, lo) = offset(MSK_LAT, MSK_LON, 1.4 * s as f64, 0.0);
            out = e.update(fix(s * 1000, la, lo, 15.0));
        }
        assert!(out.accepted);
        assert_eq!(out.state, TrustState::Degraded);
    }

    #[test]
    fn dead_reckoning_without_imu_freezes_the_dot() {
        let mut e = TrustEngine::new(GateConfig::default());
        walk(&mut e, 0, 5, MSK_LAT, MSK_LON);
        let last = e.position().unwrap();
        let out = e.tick(40_000);
        assert_eq!(out.state, TrustState::DeadReckoning);
        let p = out.position.unwrap();
        assert!(haversine_m(p.0, p.1, last.0, last.1) < 1.0, "dot moved while frozen");
    }

    #[test]
    fn extrapolation_is_opt_in() {
        let mut cfg = GateConfig::default();
        cfg.extrapolate = true;
        let mut e = TrustEngine::new(cfg);
        walk(&mut e, 0, 5, MSK_LAT, MSK_LON);
        let last = e.position().unwrap();
        let out = e.tick(40_000);
        let p = out.position.unwrap();
        assert!(
            haversine_m(p.0, p.1, last.0, last.1) > 5.0,
            "extrapolation did not move the dot"
        );
    }

    #[test]
    fn silence_goes_to_dead_reckoning_then_lost() {
        let mut e = TrustEngine::new(GateConfig::default());
        walk(&mut e, 0, 5, MSK_LAT, MSK_LON);
        let out = e.tick(40_000);
        assert_eq!(out.state, TrustState::DeadReckoning);
        assert!(out.position.is_some());
        let out = e.tick(400_000);
        assert_eq!(out.state, TrustState::Lost);
        assert!(out.position.is_none());
    }

    #[test]
    fn duplicate_timestamp_is_stale() {
        let mut e = TrustEngine::new(GateConfig::default());
        walk(&mut e, 0, 5, MSK_LAT, MSK_LON);
        let out = e.update(fix(5_000, MSK_LAT, MSK_LON, 45.0));
        assert!(!out.accepted);
        assert_eq!(out.reason, Some(RejectReason::Stale));
    }

    #[test]
    fn long_gap_is_unverified_not_trusted() {
        let mut e = TrustEngine::new(GateConfig::default());
        walk(&mut e, 0, 5, MSK_LAT, MSK_LON);
        // One hour later the phone reports Sheremetyevo. Speed proves nothing;
        // the fix is accepted, but only as Degraded.
        let out = e.update(fix(3_600_000, SVO_LAT, SVO_LON, 45.0));
        assert!(out.accepted);
        assert_eq!(out.state, TrustState::Degraded);
    }

    #[test]
    fn a_real_drive_is_not_rejected() {
        let mut e = TrustEngine::new(GateConfig::default());
        e.update(fix(0, MSK_LAT, MSK_LON, 45.0));
        // 3.3 km in two minutes: 100 km/h.
        let (la, lo) = offset(MSK_LAT, MSK_LON, 3_300.0, 0.0);
        let out = e.update(fix(120_000, la, lo, 45.0));
        assert!(out.accepted);
    }
}
