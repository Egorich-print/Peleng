// SPDX-License-Identifier: AGPL-3.0-only
package dev.peleng.app.core

/** JNI facade for the native pedestrian router. */
object RouteBridge {
    init {
        System.loadLibrary("peleng_core")
    }

    external fun openGraph(path: String): Long
    external fun closeGraph(handle: Long)
    external fun nodeCount(handle: Long): Int

    /** 2 for PLGR0002 packages; 1 for the old PLGR0001 (no edge flags). */
    external fun graphVersion(handle: Long): Int

    external fun route(
        handle: Long,
        aLat: Double,
        aLon: Double,
        bLat: Double,
        bLon: Double,
    ): DoubleArray?

    /**
     * Profile-aware route: [length_m, time_s, stairs_m, crossings, point_count, lat, lon, ...].
     * profile: 0 fastest, 1 shortest, 2 comfortable.
     */
    external fun route2(
        handle: Long,
        aLat: Double,
        aLon: Double,
        bLat: Double,
        bLon: Double,
        profile: Int,
        avoidStairs: Boolean,
    ): DoubleArray?

    external fun nearest(handle: Long, lat: Double, lon: Double): DoubleArray?
}
