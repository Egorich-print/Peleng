// SPDX-License-Identifier: AGPL-3.0-only
package dev.peleng.app.nav

import android.content.Context
import dev.peleng.app.data.PackageStore
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.cos

data class MetroLeg(
    val line: String,
    val colour: String,
    val from: String,
    val to: String,
    val stops: Int,
)

data class MetroItinerary(
    val minutes: Int,
    val transfers: Int,
    val legs: List<MetroLeg>,
    val accessM: Int,
    val egressM: Int,
)

/**
 * Offline metro planner built from ordered OSM route relations.
 *
 * It has no timetable: ride time is estimated from station spacing at an
 * average metro speed. That is enough to answer "is the metro faster than
 * walking, which lines and where to change", and nothing more is claimed.
 */
object MetroRouter {
    private const val WALK_M_PER_MIN = 80.0
    private const val RIDE_M_PER_MIN = 700.0
    private const val DWELL_MIN = 0.4
    private const val TRANSFER_MIN = 3.0
    private const val MAX_ACCESS_M = 2500.0

    private data class Station(val name: String, val lat: Double, val lon: Double)
    private data class Edge(val to: String, val minutes: Double, val line: Int, val stops: Int)

    private var loaded = false
    private var stations: Map<String, Station> = emptyMap()
    private var adjacency: Map<String, List<Edge>> = emptyMap()
    private var lineNames: List<String> = emptyList()
    private var lineColours: List<String> = emptyList()

    fun route(ctx: Context, fromLat: Double, fromLon: Double, toLat: Double, toLon: Double): MetroItinerary? {
        if (!load(ctx)) return null
        val startWalk = access(fromLat, fromLon)
        val endWalk = access(toLat, toLon)
        if (startWalk.isEmpty() || endWalk.isEmpty()) return null

        val dist = HashMap<String, Double>()
        val prev = HashMap<String, Pair<String, Int>>() // station -> (previous, line)
        val queue = java.util.PriorityQueue<Pair<Double, String>>(compareBy { it.first })
        for ((name, m) in startWalk) {
            val minutes = m / WALK_M_PER_MIN
            if (minutes < (dist[name] ?: Double.MAX_VALUE)) {
                dist[name] = minutes
                queue.add(minutes to name)
            }
        }
        while (queue.isNotEmpty()) {
            val (d, u) = queue.poll()
            if (d > (dist[u] ?: Double.MAX_VALUE) + 1e-9) continue
            for (e in adjacency[u] ?: continue) {
                val nd = d + e.minutes
                if (nd < (dist[e.to] ?: Double.MAX_VALUE) - 1e-9) {
                    dist[e.to] = nd
                    prev[e.to] = u to e.line
                    queue.add(nd to e.to)
                }
            }
        }

        var bestEnd: String? = null
        var bestTotal = Double.MAX_VALUE
        var bestEgress = 0.0
        var bestAccess = 0.0
        for ((name, m) in endWalk) {
            val d = dist[name] ?: continue
            val total = d + m / WALK_M_PER_MIN
            if (total < bestTotal) {
                bestTotal = total
                bestEnd = name
                bestEgress = m
            }
        }
        val end = bestEnd ?: return null
        for ((name, m) in startWalk) {
            val d = dist[name] ?: continue
            if (abs(d - m / WALK_M_PER_MIN) < 1e-6) {
                bestAccess = m
                break
            }
        }

        // Reconstruct legs, merging consecutive edges of the same line.
        val chain = ArrayList<Pair<String, Int>>()
        var cur = end
        while (true) {
            val p = prev[cur] ?: break
            chain.add(cur to p.second)
            cur = p.first
        }
        chain.reverse()
        if (chain.isEmpty()) return null
        val legs = ArrayList<MetroLeg>()
        var legStart = cur
        var legLine = chain.first().second
        var legStops = 0
        for ((station, line) in chain) {
            if (line != legLine) {
                legs.add(
                    MetroLeg(
                        line = lineNames.getOrElse(legLine) { "?" },
                        colour = lineColours.getOrElse(legLine) { "#00ABF0" },
                        from = legStart,
                        to = stations[station]?.name ?: station,
                        stops = legStops,
                    )
                )
                legStart = station
                legLine = line
                legStops = 0
            }
            legStops++
        }
        legs.add(
            MetroLeg(
                line = lineNames.getOrElse(legLine) { "?" },
                colour = lineColours.getOrElse(legLine) { "#00ABF0" },
                from = legStart,
                to = stations[end]?.name ?: end,
                stops = legStops,
            )
        )
        val transfers = (legs.size - 1).coerceAtLeast(0)
        val minutes = bestTotal + transfers * TRANSFER_MIN
        return MetroItinerary(
            minutes = Math.round(minutes).toInt(),
            transfers = transfers,
            legs = legs,
            accessM = bestAccess.toInt(),
            egressM = bestEgress.toInt(),
        )
    }

    private fun access(lat: Double, lon: Double): List<Pair<String, Double>> {
        val out = ArrayList<Pair<String, Double>>()
        for (s in stations.values) {
            val d = distanceM(lat, lon, s.lat, s.lon) * 1.3
            if (d <= MAX_ACCESS_M) out.add(s.name to d)
        }
        return out.sortedBy { it.second }.take(12)
    }

    @Synchronized
    private fun load(ctx: Context): Boolean {
        if (loaded) return stations.isNotEmpty()
        loaded = true
        val file = PackageStore.metroLines(ctx) ?: return false
        return try {
            val root = JSONObject(file.readText())
            val arr = root.optJSONArray("lines") ?: return false
            val stationMap = HashMap<String, Station>()
            val adj = HashMap<String, MutableList<Edge>>()
            val names = ArrayList<String>()
            val colours = ArrayList<String>()
            for (i in 0 until arr.length()) {
                val line = arr.getJSONObject(i)
                val name = line.optString("name")
                val colour = line.optString("colour", "#00ABF0")
                val list = line.optJSONArray("stations") ?: continue
                val seq = ArrayList<Pair<String, Double>>()
                for (j in 0 until list.length()) {
                    val s = list.getJSONObject(j)
                    val nm = s.optString("name")
                    if (nm.isEmpty()) continue
                    val la = s.optDouble("lat", Double.NaN)
                    val lo = s.optDouble("lon", Double.NaN)
                    if (la.isNaN() || lo.isNaN()) continue
                    stationMap.putIfAbsent(nm, Station(nm, la, lo))
                    seq.add(nm to (s.optDouble("m", 0.0)))
                }
                if (seq.size < 2) continue
                val idx = names.size
                names.add(name)
                colours.add(colour)
                for (k in 0 until seq.size - 1) {
                    val a = seq[k].first
                    val b = seq[k + 1].first
                    val sa = stationMap[a] ?: continue
                    val sb = stationMap[b] ?: continue
                    val dm = distanceM(sa.lat, sa.lon, sb.lat, sb.lon)
                    val minutes = maxOf(1.0, dm / RIDE_M_PER_MIN + DWELL_MIN)
                    adj.getOrPut(a) { ArrayList() }.add(Edge(b, minutes, idx, 1))
                    adj.getOrPut(b) { ArrayList() }.add(Edge(a, minutes, idx, 1))
                }
            }
            // Walking transfers between differently named stations nearby.
            val list = stationMap.values.toList()
            for (i in list.indices) {
                for (j in i + 1 until list.size) {
                    val a = list[i]
                    val b = list[j]
                    if (a.name == b.name) continue
                    val d = distanceM(a.lat, a.lon, b.lat, b.lon)
                    if (d in 1.0..350.0) {
                        val minutes = d / WALK_M_PER_MIN + 1.0
                        adj.getOrPut(a.name) { ArrayList() }.add(Edge(b.name, minutes, -1, 0))
                        adj.getOrPut(b.name) { ArrayList() }.add(Edge(a.name, minutes, -1, 0))
                    }
                }
            }
            stations = stationMap
            adjacency = adj
            lineNames = names
            lineColours = colours
            stations.isNotEmpty()
        } catch (_: Exception) {
            false
        }
    }

    private fun distanceM(lat0: Double, lon0: Double, lat1: Double, lon1: Double): Double {
        val dlat = Math.toRadians(lat1 - lat0)
        val dlon = Math.toRadians(lon1 - lon0)
        val a = Math.sin(dlat / 2) * Math.sin(dlat / 2) +
            Math.cos(Math.toRadians(lat0)) * Math.cos(Math.toRadians(lat1)) *
            Math.sin(dlon / 2) * Math.sin(dlon / 2)
        return 2.0 * 6_371_008.8 * Math.asin(Math.sqrt(a))
    }
}
