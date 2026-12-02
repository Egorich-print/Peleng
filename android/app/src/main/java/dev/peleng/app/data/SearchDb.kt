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
        val match = tokens.joinToString(" AND ") { "\"" + it.replace("\"", "\"\"") + "\"*" }
        val sql = "SELECT name, kind, lat, lon FROM places WHERE places MATCH ? ORDER BY rank LIMIT ?"
        val out = ArrayList<Place>()
        try {
            open()?.rawQuery(sql, arrayOf(match, limit.toString()))?.use { c ->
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
        return out
    }

    fun close() {
        db?.close()
        db = null
    }
}
