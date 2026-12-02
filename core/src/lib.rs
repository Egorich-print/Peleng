// SPDX-License-Identifier: AGPL-3.0-only
//! Peleng native core.
//!
//! Two responsibilities, both deliberately free of Android APIs:
//! * the position trust gate (delegated to `peleng-trust`);
//! * the offline pedestrian router over a compact graph file produced by
//!   `tools/peleng-data`.
//!
//! The Android side reaches this code through JNI; see `jni_api.rs`.

// FFI requires unsafe; the JNI module is the only place that uses it.
#![deny(unsafe_op_in_unsafe_fn)]

pub mod graph;
pub mod jni_api;

pub use peleng_trust::{Fix, GateConfig, Outcome, RejectReason, TrustEngine, TrustState};
