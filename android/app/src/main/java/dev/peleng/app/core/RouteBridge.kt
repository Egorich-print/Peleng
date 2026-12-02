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
    external fun route(
        handle: Long,
        aLat: Double,
        aLon: Double,
        bLat: Double,
        bLon: Double,
    ): DoubleArray?

    external fun nearest(handle: Long, lat: Double, lon: Double): DoubleArray?
}
