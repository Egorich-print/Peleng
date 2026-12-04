// SPDX-License-Identifier: AGPL-3.0-only
package dev.peleng.app.data

/**
 * Query normalization shared by the offline search and its unit tests.
 * Pure Kotlin: no Android imports, so it runs in JVM tests.
 *
 * The same rules are applied at build time by tools/peleng-data, which is why
 * "б-р" and "бульвар", "14 к 2" and "14к2" resolve to the same rows.
 */
object QueryNorm {
    private val HOUSE_KORPUS = Regex("(\\d+)\\s*к(?:орп(?:ус)?)?\\.?\\s*(\\d+)")
    private val HOUSE_STROENIE = Regex("(\\d+)\\s*стр(?:оение)?\\.?\\s*(\\d+)")
    private val SPACES = Regex("\\s+")

    private val ABBREV: Map<String, List<String>> = mapOf(
        "ул" to listOf("улица"),
        "пр" to listOf("проспект", "проезд"),
        "пр-т" to listOf("проспект"),
        "пр-кт" to listOf("проспект"),
        "б-р" to listOf("бульвар"),
        "бр" to listOf("бульвар"),
        "наб" to listOf("набережная"),
        "ш" to listOf("шоссе"),
        "пер" to listOf("переулок"),
        "пл" to listOf("площадь"),
        "пр-д" to listOf("проезд"),
        "туп" to listOf("тупик"),
        "мкр" to listOf("микрорайон"),
    )

    /** Lowercase, ё→е, punctuation to spaces; hyphens stay inside tokens. */
    fun normalize(raw: String): String {
        val out = StringBuilder(raw.length)
        var space = false
        for (ch in raw.lowercase()) {
            val c = if (ch == 'ё') 'е' else ch
            when {
                c.isLetterOrDigit() || c == '-' -> {
                    out.append(c)
                    space = false
                }
                !space && out.isNotEmpty() -> {
                    out.append(' ')
                    space = true
                }
            }
        }
        return out.toString().trim()
    }

    /** "14 к 2" / "14 корп. 2" -> "14к2"; "32/1 с1" -> "32/1с1". */
    fun canonicalHouse(raw: String): String {
        // Fold Latin c/k only inside tokens that look like house numbers.
        val folded = raw.lowercase().replace('ё', 'е')
            .split(Regex("\\s+"))
            .joinToString(" ") { token ->
                if (token.any { it.isDigit() }) token.replace('c', 'с').replace('k', 'к') else token
            }
        var s = folded.replace(".", " ")
        s = HOUSE_KORPUS.replace(s) { m -> m.groupValues[1] + "к" + m.groupValues[2] }
        s = HOUSE_STROENIE.replace(s) { m -> m.groupValues[1] + "с" + m.groupValues[2] }
        return s.replace(SPACES, " ").trim()
    }

    /** Every query token becomes the list of spellings accepted for it. */
    fun tokenGroups(raw: String): List<List<String>> {
        val collapsed = canonicalHouse(raw)
        return normalize(collapsed)
            .split(' ')
            .filter { it.isNotBlank() }
            .map { token -> (ABBREV[token] ?: listOf(token)).distinct() }
    }

    /** Ranking: token coverage dominates, then kind (prio), exactness, distance. */
    fun score(prio: Int, matchedTokens: Int, exact: Boolean, distanceM: Double?): Double {
        val kind = when (prio) {
            0 -> 40.0
            1 -> 30.0
            2 -> 20.0
            else -> 10.0
        }
        val exactBonus = if (exact) 20.0 else 0.0
        val distanceBonus = distanceM?.let { 20.0 * Math.exp(-it / 3000.0) } ?: 0.0
        return 100.0 * matchedTokens + kind + exactBonus + distanceBonus
    }

    /** Damerau-Levenshtein with an early bail-out; used only on empty results. */
    fun distance(a: String, b: String, cap: Int = 2): Int {
        if (a == b) return 0
        if (Math.abs(a.length - b.length) > cap) return cap + 1
        var prev2: IntArray? = null
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            var best = cur[0]
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                var v = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
                if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) {
                    v = minOf(v, (prev2?.get(j - 2) ?: v) + 1)
                }
                cur[j] = v
                if (v < best) best = v
            }
            if (best > cap) return cap + 1
            prev2 = prev
            prev = cur
        }
        return prev[b.length]
    }
}
