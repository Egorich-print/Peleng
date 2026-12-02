// SPDX-License-Identifier: AGPL-3.0-only
package dev.peleng.app.core

/** JNI facade for the Rust position trust gate. */
object TrustBridge {
    init {
        System.loadLibrary("peleng_core")
    }

    const val LOST = 0
    const val HOLD = 1
    const val DEAD_RECKONING = 2
    const val DEGRADED = 3
    const val TRUSTED = 4

    const val REJECT_NONE = 0
    const val REJECT_MOCK = 1
    const val REJECT_JUMP = 2
    const val REJECT_STALE = 3

    external fun create(): Long
    external fun destroy(handle: Long)

    /** Returns packed state | accepted<<8 | reason<<16. */
    external fun update(
        handle: Long,
        tMs: Long,
        lat: Double,
        lon: Double,
        haccM: Double,
        cn0DbHz: Double,
        mock: Boolean,
    ): Int

    external fun tick(handle: Long, nowMs: Long): Int
    external fun lat(handle: Long): Double
    external fun lon(handle: Long): Double
}
