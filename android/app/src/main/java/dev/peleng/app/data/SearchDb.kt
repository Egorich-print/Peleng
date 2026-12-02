// SPDX-License-Identifier: AGPL-3.0-only
package dev.peleng.app.data

import android.database.sqlite.SQLiteDatabase
import dev.peleng.app.nav.Geo
import java.io.File

data class Place(
    val name: String,
    val kind: String,
    val lat: Double,
    val lon: Double,
)

/** Read-only FTS4 search over the offline package. Never touches the network. */
class SearchDb(private val file: File) {
    private var db: SQLiteDatabase? = null

    private fun open(): SQLiteDatabase? {
        db?.let { return it }
        if (!file.isFile) return null
        val opened = try {
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)
        } catch (_: Exception) {
            return null
        }
        db = opened
        return opened
    }

    fun search(
        input: String,
        nearLat: Double? = null,
        nearLon: Double? = null,
        limit: Int = 8,
    ): List<Place> {
        val cleaned = input
            .lowercase()
            .replace('ё', 'е')
            .split(Regex("\\s+"))
            .mapNotNull { token ->
                token.filter { it.isLetterOrDigit() }.takeIf { it.isNotBlank() }
            }
        if (cleaned.isEmpty()) return emptyList()

        fun containsAll(text: String, parts: List<String>): Boolean {
            val words = text.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotBlank() }
            return parts.all { t -> words.any { w -> w.startsWith(t) } }
        }

        // A multi-token MATCH returned nothing on the test phone, while the
        // shipped database answers "метро* AND люблино*" with 19 rows on the
        // host (SQLite 3.54.1): FTS4 supports AND, and the exact cause of the
        // discrepancy is not established. Keep the single-token strategy as a
        // robustness and result-size measure, not as a platform workaround.
        fun runSearch(parts: List<String>): List<Place> {
            if (parts.isEmpty()) return emptyList()
            val ftsToken = parts.maxByOrNull { it.length } ?: return emptyList()
            val sql = "SELECT name, kind, lat, lon, text FROM places WHERE places MATCH ? LIMIT 500"
            val rows = ArrayList<Pair<Place, String>>()
            try {
                open()?.rawQuery(sql, arrayOf(ftsToken + "*"))?.use { c ->
                    while (c.moveToNext()) {
                        val name = c.getString(0) ?: continue
                        rows.add(
                            Place(
                                name = name,
                                kind = c.getString(1) ?: "",
                                lat = c.getDouble(2),
                                lon = c.getDouble(3),
                            ) to (c.getString(4) ?: "")
                        )
                    }
                }
            } catch (_: Exception) {
                return emptyList()
            }
            return rows.filter { containsAll(it.second, parts) }.map { it.first }
        }

        // If the full query finds nothing, retry without the trailing tokens:
        // "Перервинский бульвар 14к2" falls back to the street when OSM has
        // no such house number.
        var out = runSearch(cleaned)
        var n = cleaned.size - 1
        while (out.isEmpty() && n >= 1) {
            out = runSearch(cleaned.take(n))
            n -= 1
        }

        if (nearLat == null || nearLon == null) {
            return out.distinctBy { it.name }.take(limit)
        }
        val best = HashMap<String, Pair<Place, Double>>()
        for (p in out) {
            val d = Geo.distanceM(nearLat, nearLon, p.lat, p.lon)
            val current = best[p.name]
            if (current == null || d < current.second) {
                best[p.name] = p to d
            }
        }
        return best.values
            .sortedBy { it.second }
            .map { it.first }
            .take(limit)
    }

    fun close() {
        db?.close()
        db = null
    }
}
