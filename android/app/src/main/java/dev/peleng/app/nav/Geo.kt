// SPDX-License-Identifier: AGPL-3.0-only
package dev.peleng.app.nav

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

object Geo {
    private const val R = 6_371_008.8

    fun distanceM(lat0: Double, lon0: Double, lat1: Double, lon1: Double): Double {
        val dLat = Math.toRadians(lat1 - lat0)
        val dLon = Math.toRadians(lon1 - lon0)
        val a = sin(dLat / 2).let { it * it } +
            cos(Math.toRadians(lat0)) * cos(Math.toRadians(lat1)) * sin(dLon / 2).let { it * it }
        return 2 * R * Math.asin(sqrt(a))
    }

    fun bearingDeg(lat0: Double, lon0: Double, lat1: Double, lon1: Double): Double {
        val p1 = Math.toRadians(lat0)
        val p2 = Math.toRadians(lat1)
        val dl = Math.toRadians(lon1 - lon0)
        val y = sin(dl) * cos(p2)
        val x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl)
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }
}
