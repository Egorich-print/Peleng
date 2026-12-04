// SPDX-License-Identifier: AGPL-3.0-only
package dev.peleng.app.data

import android.content.Context

/**
 * The last position this app itself accepted, kept only on the device.
 *
 * It exists so the map can open near the user instead of the middle of Moscow
 * when GNSS has no live fix (indoors). The age is always shown in the UI; the
 * value is never presented as a current position.
 */
object LastFixStore {
    private const val PREFS = "peleng"
    private const val KEY_T = "last_fix_ms"
    private const val KEY_LAT = "last_fix_lat"
    private const val KEY_LON = "last_fix_lon"

    /** Older fixes are not used as a map hint at all. */
    const val MAX_AGE_MIN = 180

    data class Fix(val lat: Double, val lon: Double, val ageMin: Int)

    fun save(ctx: Context, lat: Double, lon: Double) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_T, System.currentTimeMillis())
            .putLong(KEY_LAT, java.lang.Double.doubleToRawLongBits(lat))
            .putLong(KEY_LON, java.lang.Double.doubleToRawLongBits(lon))
            .apply()
    }

    fun load(ctx: Context): Fix? {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val t = p.getLong(KEY_T, 0L)
        if (t == 0L) return null
        val ageMin = ((System.currentTimeMillis() - t) / 60_000L).toInt()
        if (ageMin < 0 || ageMin > MAX_AGE_MIN) return null
        val lat = java.lang.Double.longBitsToDouble(p.getLong(KEY_LAT, 0L))
        val lon = java.lang.Double.longBitsToDouble(p.getLong(KEY_LON, 0L))
        if (lat == 0.0 && lon == 0.0) return null
        return Fix(lat, lon, ageMin)
    }
}
