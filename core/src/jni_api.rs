// SPDX-License-Identifier: AGPL-3.0-only
//! JNI surface consumed by `dev.peleng.app.core.TrustBridge` and
//! `dev.peleng.app.core.RouteBridge`.

use std::sync::{Arc, Mutex};

use jni::JNIEnv;
use jni::objects::{JClass, JObject, JString};
use jni::sys::{jboolean, jdouble, jdoubleArray, jint, jlong, jstring};
use peleng_trust::{Fix, GateConfig, TrustEngine, TrustState};

use crate::graph::{Graph, Profile};

pub struct GateHandle {
    engine: Mutex<TrustEngine>,
}

pub struct GraphHandle {
    graph: Graph,
}

fn state_code(state: TrustState) -> jint {
    match state {
        TrustState::Lost => 0,
        TrustState::Hold => 1,
        TrustState::DeadReckoning => 2,
        TrustState::Degraded => 3,
        TrustState::Trusted => 4,
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_peleng_app_core_TrustBridge_create(
    _env: JNIEnv,
    _this: JObject,
) -> jlong {
    let handle = Box::new(GateHandle {
        engine: Mutex::new(TrustEngine::new(GateConfig::default())),
    });
    Box::into_raw(handle) as jlong
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_peleng_app_core_TrustBridge_destroy(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) {
    if handle != 0 {
        unsafe {
            drop(Box::from_raw(handle as *mut GateHandle));
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_peleng_app_core_TrustBridge_update(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
    t_ms: jlong,
    lat: jdouble,
    lon: jdouble,
    hacc_m: jdouble,
    cn0_db_hz: jdouble,
    mock: jboolean,
) -> jint {
    let Some(h) = (unsafe { (handle as *mut GateHandle).as_ref() }) else {
        return state_code(TrustState::Lost);
    };
    let fix = Fix {
        t_ms,
        lat,
        lon,
        hacc_m,
        cn0_db_hz,
        mock: mock != 0,
    };
    let mut engine = match h.engine.lock() {
        Ok(g) => g,
        Err(p) => p.into_inner(),
    };
    let outcome = engine.update(fix);
    encode(outcome.state, outcome.accepted, outcome.reason.map(|r| r as jint))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_peleng_app_core_TrustBridge_tick(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
    now_ms: jlong,
) -> jint {
    let Some(h) = (unsafe { (handle as *mut GateHandle).as_ref() }) else {
        return state_code(TrustState::Lost);
    };
    let mut engine = match h.engine.lock() {
        Ok(g) => g,
        Err(p) => p.into_inner(),
    };
    let outcome = engine.tick(now_ms);
    encode(outcome.state, outcome.accepted, outcome.reason.map(|r| r as jint))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_peleng_app_core_TrustBridge_lat(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) -> jdouble {
    position(handle).map(|(lat, _)| lat).unwrap_or(f64::NAN)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_peleng_app_core_TrustBridge_lon(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) -> jdouble {
    position(handle).map(|(_, lon)| lon).unwrap_or(f64::NAN)
}

fn position(handle: jlong) -> Option<(f64, f64)> {
    let h = unsafe { (handle as *mut GateHandle).as_ref() }?;
    let engine = match h.engine.lock() {
        Ok(g) => g,
        Err(p) => p.into_inner(),
    };
    engine.position()
}

fn encode(state: TrustState, accepted: bool, reason: Option<jint>) -> jint {
    state_code(state) | ((accepted as jint) << 8) | (reason.unwrap_or(0) << 16)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_peleng_app_core_RouteBridge_openGraph(
    mut env: JNIEnv,
    _this: JObject,
    path: JString,
) -> jlong {
    let Ok(path) = env.get_string(&path) else {
        return 0;
    };
    let Ok(path) = path.to_str().map(str::to_owned) else {
        return 0;
    };
    let Ok(bytes) = std::fs::read(&path) else {
        return 0;
    };
    let Ok(graph) = Graph::from_bytes(&bytes) else {
        return 0;
    };
    Box::into_raw(Box::new(GraphHandle { graph })) as jlong
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_peleng_app_core_RouteBridge_closeGraph(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) {
    if handle != 0 {
        unsafe {
            drop(Box::from_raw(handle as *mut GraphHandle));
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_peleng_app_core_RouteBridge_nodeCount(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) -> jint {
    let Some(h) = (unsafe { (handle as *mut GraphHandle).as_ref() }) else {
        return 0;
    };
    h.graph.node_count() as jint
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_peleng_app_core_RouteBridge_route(
    mut env: JNIEnv,
    _this: JObject,
    handle: jlong,
    a_lat: jdouble,
    a_lon: jdouble,
    b_lat: jdouble,
    b_lon: jdouble,
) -> jdoubleArray {
    let Some(h) = (unsafe { (handle as *mut GraphHandle).as_ref() }) else {
        return std::ptr::null_mut();
    };
    let Some(out) = h
        .graph
        .route((a_lat, a_lon), (b_lat, b_lon), Profile::Fastest, false)
    else {
        return std::ptr::null_mut();
    };
    let (length, path) = (out.length_m, out.path);
    let mut flat: Vec<f64> = Vec::with_capacity(1 + path.len() * 2);
    flat.push(length);
    for (lat, lon) in path {
        flat.push(lat);
        flat.push(lon);
    }
    let Ok(arr) = env.new_double_array(flat.len() as i32) else {
        return std::ptr::null_mut();
    };
    if env.set_double_array_region(&arr, 0, &flat).is_err() {
        return std::ptr::null_mut();
    }
    arr.into_raw()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_peleng_app_core_RouteBridge_graphVersion(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) -> jint {
    let Some(h) = (unsafe { (handle as *mut GraphHandle).as_ref() }) else {
        return 0;
    };
    h.graph.version() as jint
}

/// Profile-aware route: [length_m, time_s, stairs_m, crossings, point_count, lat, lon, ...].
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_peleng_app_core_RouteBridge_route2(
    mut env: JNIEnv,
    _this: JObject,
    handle: jlong,
    a_lat: jdouble,
    a_lon: jdouble,
    b_lat: jdouble,
    b_lon: jdouble,
    profile: jint,
    avoid_stairs: jboolean,
) -> jdoubleArray {
    let Some(h) = (unsafe { (handle as *mut GraphHandle).as_ref() }) else {
        return std::ptr::null_mut();
    };
    let Some(out) = h.graph.route(
        (a_lat, a_lon),
        (b_lat, b_lon),
        Profile::from_i32(profile),
        avoid_stairs != 0,
    ) else {
        return std::ptr::null_mut();
    };
    let mut flat: Vec<f64> = Vec::with_capacity(5 + out.path.len() * 2);
    flat.push(out.length_m);
    flat.push(out.time_s);
    flat.push(out.stairs_m);
    flat.push(out.crossings as f64);
    flat.push(out.path.len() as f64);
    for (lat, lon) in out.path {
        flat.push(lat);
        flat.push(lon);
    }
    let Ok(arr) = env.new_double_array(flat.len() as i32) else {
        return std::ptr::null_mut();
    };
    if env.set_double_array_region(&arr, 0, &flat).is_err() {
        return std::ptr::null_mut();
    }
    arr.into_raw()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_peleng_app_core_RouteBridge_nearest(
    mut env: JNIEnv,
    _this: JObject,
    handle: jlong,
    lat: jdouble,
    lon: jdouble,
) -> jdoubleArray {
    let Some(h) = (unsafe { (handle as *mut GraphHandle).as_ref() }) else {
        return std::ptr::null_mut();
    };
    let Some(id) = h.graph.nearest(lat, lon) else {
        return std::ptr::null_mut();
    };
    let (nlat, nlon) = h.graph.node_ll(id);
    let flat = [nlat, nlon];
    let Ok(arr) = env.new_double_array(2) else {
        return std::ptr::null_mut();
    };
    if env.set_double_array_region(&arr, 0, &flat).is_err() {
        return std::ptr::null_mut();
    }
    arr.into_raw()
}

#[allow(dead_code)]
fn _assert_send_sync() {
    fn assert_send_sync<T: Send + Sync>() {}
    assert_send_sync::<Arc<Mutex<TrustEngine>>>();
}
