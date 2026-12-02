// SPDX-License-Identifier: AGPL-3.0-only
package dev.peleng.app.data

import android.database.sqlite.SQLiteDatabase
import java.io.File

data class Place(
    val name: String,
    val kind: String,
    val lat: Double,
    val lon: Double,
)

/** Read-only FTS5 search over the offline package. Never touches the network. */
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

    fun search(input: String, limit: Int = 8): List<Place> {
        val tokens = input
            .lowercase()
            .replace('ё', 'е')
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() }
        if (tokens.isEmpty()) return emptyList()
        // FTS4 grammar on Android 14: a prefix is "term*" without quotes.
        val match = tokens.mapNotNull { token ->
            val cleaned = token.filter { it.isLetterOrDigit() }
            if (cleaned.isBlank()) null else "$cleaned*"
        }.joinToString(" AND ")
        if (match.isBlank()) return emptyList()
        val sql = "SELECT name, kind, lat, lon FROM places WHERE places MATCH ? ORDER BY length(name), prio LIMIT ?"
        val out = ArrayList<Place>()
        try {
            open()?.rawQuery(sql, arrayOf(match, (limit * 6).toString()))?.use { c ->
                while (c.moveToNext()) {
                    out.add(
                        Place(
                            name = c.getString(0) ?: continue,
                            kind = c.getString(1) ?: "",
                            lat = c.getDouble(2),
                            lon = c.getDouble(3),
                        )
                    )
                }
            }
        } catch (_: Exception) {
            return emptyList()
        }
        return out.distinctBy { it.name }.take(limit)
    }

    fun close() {
        db?.close()
        db = null
    }
}
