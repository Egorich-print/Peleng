// SPDX-License-Identifier: AGPL-3.0-only
package dev.peleng.app.data

import android.database.sqlite.SQLiteDatabase
import dev.peleng.app.log.PelengLog
import dev.peleng.app.nav.Geo
import java.io.File

data class Place(
    val name: String,
    val kind: String,
    val lat: Double,
    val lon: Double,
    val street: String = "",
    val house: String = "",
    val city: String = "",
    val prio: Int = 3,
)

/** Items plus the typo correction that produced them, if any. */
data class SearchResult(
    val items: List<Place> = emptyList(),
    val corrected: String? = null,
)

/**
 * Read-only FTS4 search over the offline package. Never touches the network.
 *
 * Schema 2 adds street/house/city columns, a street vocabulary for typo
 * correction and a prio-driven ranking. A v1 package keeps working through
 * the legacy query, so an old data package does not silence the search.
 */
class SearchDb(private val file: File) {
    private var db: SQLiteDatabase? = null
    private var schema = 1
    private var vocab: List<String>? = null
    private var vocabSet: HashSet<String>? = null

    private data class Hit(val place: Place, val exact: Boolean)

    private fun open(): SQLiteDatabase? {
        db?.let { return it }
        if (!file.isFile) return null
        val opened = try {
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)
        } catch (_: Exception) {
            return null
        }
        schema = try {
            opened.rawQuery("SELECT value FROM meta WHERE key='schema'", null).use { c ->
                if (c.moveToFirst()) c.getString(0)?.toIntOrNull() ?: 1 else 1
            }
        } catch (_: Exception) {
            1
        }
        db = opened
        return opened
    }

    fun isModern(): Boolean = open() != null && schema >= 2

    /** Builds the typo vocabulary ahead of the first misspelled query. */
    fun warm() {
        vocabulary()
    }

    fun search(
        input: String,
        nearLat: Double? = null,
        nearLon: Double? = null,
        limit: Int = 8,
    ): SearchResult {
        val started = System.nanoTime()
        var groups = QueryNorm.tokenGroups(input)
        if (groups.isEmpty()) return SearchResult()

        var corrected: String? = null
        var rows = runFts(groups)
        if (rows.isEmpty()) {
            val fix = fuzzyFix(groups)
            if (fix != null) {
                groups = fix.first
                corrected = fix.second
                rows = runFts(groups)
            }
        }

        var n = groups.size - 1
        while (rows.isEmpty() && n >= 1) {
            rows = runFts(groups.take(n))
            n -= 1
        }

        val ranked = rows
            .map { hit ->
                hit.place to QueryNorm.score(
                    prio = hit.place.prio,
                    matchedTokens = groups.size,
                    exact = hit.exact,
                    distanceM = distance(nearLat, nearLon, hit.place),
                )
            }
            .sortedByDescending { it.second }
            .map { it.first }
            .distinctBy {
                if (it.kind == "metro") it.name else it.name + "|" + (it.lat * 1e6).toLong()
            }
            .take(limit)
        val out = SearchResult(ranked, corrected)
        val elapsed = (System.nanoTime() - started) / 1_000_000
        PelengLog.log(
            "SEARCH",
            "q=" + input + " ms=" + elapsed + " hits=" + out.items.size +
                (if (corrected != null) " fix=" + corrected else "") +
                " top=" + out.items.take(3).joinToString(";") { it.name + "/" + it.kind },
        )
        return out
    }

    private fun distance(lat: Double?, lon: Double?, p: Place): Double? {
        if (lat == null || lon == null) return null
        return Geo.distanceM(lat, lon, p.lat, p.lon)
    }

    private fun runFts(groups: List<List<String>>): List<Hit> {
        if (groups.isEmpty()) return emptyList()
        var token = ""
        for (g in groups) {
            for (alt in g) {
                if (alt.length > token.length) token = alt
            }
        }
        if (token.isEmpty()) return emptyList()
        val columns = if (schema >= 2) {
            "name, kind, prio, lat, lon, text, street, house, city"
        } else {
            "name, kind, prio, lat, lon, text, '', '', ''"
        }
        val rows = ArrayList<Hit>(96)
        val seen = HashSet<String>(128)

        fun exec(sql: String) {
            try {
                open()?.rawQuery(sql, arrayOf(token + "*"))?.use { c ->
                    while (c.moveToNext()) {
                        val text = c.getString(5) ?: ""
                        val words = words(text)
                        var matchedAll = true
                        var exact = true
                        for (g in groups) {
                            var prefixHit = false
                            var exactHit = false
                            for (w in words) {
                                for (alt in g) {
                                    if (w.startsWith(alt)) {
                                        prefixHit = true
                                        if (w == alt) exactHit = true
                                    }
                                }
                            }
                            if (!prefixHit) {
                                matchedAll = false
                                break
                            }
                            if (!exactHit) exact = false
                        }
                        if (!matchedAll) continue
                        val name = c.getString(0) ?: continue
                        val lat = c.getDouble(3)
                        val lon = c.getDouble(4)
                        val key = name + "|" + (lat * 1e6).toLong() + "|" + (lon * 1e6).toLong()
                        if (!seen.add(key)) continue
                        rows.add(
                            Hit(
                                Place(
                                    name = name,
                                    kind = c.getString(1) ?: "",
                                    lat = lat,
                                    lon = lon,
                                    street = c.getString(6) ?: "",
                                    house = c.getString(7) ?: "",
                                    city = c.getString(8) ?: "",
                                    prio = c.getInt(2),
                                ),
                                exact,
                            )
                        )
                    }
                }
            } catch (_: Exception) {
            }
        }

        // A common prefix ("авиамоторная") matches hundreds of rows; metro and
        // addresses sit at the end of the table and would be cut by LIMIT.
        exec("SELECT " + columns + " FROM places WHERE places MATCH ? AND prio <= 1 LIMIT 300")
        exec("SELECT " + columns + " FROM places WHERE places MATCH ? LIMIT 300")
        return rows
    }

    private fun words(text: String): List<String> {
        val out = ArrayList<String>(8)
        val sb = StringBuilder(16)
        for (ch in text) {
            if (ch.isLetterOrDigit()) {
                sb.append(ch)
            } else if (sb.isNotEmpty()) {
                out.add(sb.toString())
                sb.setLength(0)
            }
        }
        if (sb.isNotEmpty()) out.add(sb.toString())
        return out
    }

    /** One substitution from the street/metro vocabulary; runs only on empty results. */
    private fun fuzzyFix(groups: List<List<String>>): Pair<List<List<String>>, String>? {
        val words = vocabulary() ?: return null
        val valid = vocabSet ?: HashSet(words)
        var bestDistance = Int.MAX_VALUE
        var bestIndex = -1
        var bestWord: String? = null
        for ((index, alts) in groups.withIndex()) {
            val token = alts.firstOrNull() ?: continue
            if (token.length < 4) continue
            if (token in valid) continue
            val cap = if (token.length < 8) 1 else 2
            val first = token[0]
            for (candidate in words) {
                if (candidate.isEmpty() || candidate[0] != first) continue
                if (Math.abs(candidate.length - token.length) > 2) continue
                val d = QueryNorm.distance(token, candidate, cap)
                if (d == 0 || d > cap) continue
                if (d < bestDistance) {
                    bestDistance = d
                    bestIndex = index
                    bestWord = candidate
                }
            }
        }
        val correctedWord = bestWord ?: return null
        if (bestIndex < 0) return null
        val correctedGroups = groups.toMutableList()
        correctedGroups[bestIndex] = listOf(correctedWord)
        return correctedGroups to correctedWord.replaceFirstChar { it.uppercase() }
    }

    private fun vocabulary(): List<String>? {
        vocab?.let { return it }
        val database = open() ?: return null
        if (schema < 2) return null
        val out = LinkedHashSet<String>(32_000)
        try {
            database.rawQuery("SELECT norm FROM streets", null).use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(0) ?: continue
                    for (w in words(name)) if (w.length >= 3) out.add(w)
                }
            }
            database.rawQuery("SELECT norm FROM aliases", null).use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(0) ?: continue
                    for (w in words(name)) if (w.length >= 3) out.add(w)
                }
            }
        } catch (_: Exception) {
            return null
        }
        vocab = out.toList()
        vocabSet = HashSet(out)
        return vocab
    }

    fun close() {
        db?.close()
        db = null
        vocab = null
        vocabSet = null
    }
}
