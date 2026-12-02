// SPDX-License-Identifier: AGPL-3.0-only
package dev.peleng.app.map

import android.content.Context
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point

/** Builds the offline style and keeps the dynamic layers (self, destination, route). */
object PelengMap {
    const val SELF_SRC = "peleng-self-src"
    const val DEST_SRC = "peleng-dest-src"
    const val ROUTE_SRC = "peleng-route-src"
    const val METRO_SRC = "peleng-metro-src"

    fun styleJson(ctx: Context, pmtilesPath: String?): String {
        if (pmtilesPath == null) {
            // No package installed: a valid minimal style beats a broken one.
            return "{\"version\":8,\"layers\":[{\"id\":\"bg\",\"type\":\"background\",\"paint\":{\"background-color\":\"#000000\"}}]}"
        }
        val raw = ctx.assets.open("style.json").readBytes().decodeToString()
        return raw.replace("%%PMTILES%%", "file://$pmtilesPath")
    }

    fun install(map: MapLibreMap, metroJson: String? = null) {
        val style = map.style ?: return
        if (style.getSource(SELF_SRC) != null) return
        val empty = FeatureCollection.fromFeatures(arrayOf<Feature>())
        style.addSource(GeoJsonSource(SELF_SRC, empty))
        style.addSource(GeoJsonSource(DEST_SRC, empty))
        style.addSource(GeoJsonSource(ROUTE_SRC, empty))

        style.addLayer(
            LineLayer("peleng-route-casing", ROUTE_SRC).withProperties(
                PropertyFactory.lineColor("#000000"),
                PropertyFactory.lineWidth(7f),
                PropertyFactory.lineCap(org.maplibre.android.style.layers.Property.LINE_CAP_BUTT),
            )
        )
        style.addLayer(
            LineLayer("peleng-route", ROUTE_SRC).withProperties(
                PropertyFactory.lineColor("#00ABF0"),
                PropertyFactory.lineWidth(5f),
                PropertyFactory.lineCap(org.maplibre.android.style.layers.Property.LINE_CAP_BUTT),
                PropertyFactory.lineJoin(org.maplibre.android.style.layers.Property.LINE_JOIN_MITER),
            )
        )
        style.addLayer(
            CircleLayer("peleng-dest", DEST_SRC).withProperties(
                PropertyFactory.circleRadius(7f),
                PropertyFactory.circleColor("#F5F5F5"),
                PropertyFactory.circleStrokeWidth(2f),
                PropertyFactory.circleStrokeColor("#00ABF0"),
            )
        )
        style.addLayer(
            CircleLayer("peleng-self", SELF_SRC).withProperties(
                PropertyFactory.circleRadius(8f),
                PropertyFactory.circleColor("#C6FF00"),
                PropertyFactory.circleStrokeWidth(2f),
                PropertyFactory.circleStrokeColor("#000000"),
            )
        )
        if (metroJson != null && style.getSource(METRO_SRC) == null) {
            try {
                style.addSource(GeoJsonSource(METRO_SRC, metroJson))
                val casing = LineLayer("peleng-metro-casing", METRO_SRC).withProperties(
                    PropertyFactory.lineColor("#000000"),
                    PropertyFactory.lineWidth(5f),
                    PropertyFactory.lineOpacity(0.85f),
                    PropertyFactory.lineCap(org.maplibre.android.style.layers.Property.LINE_CAP_ROUND),
                    PropertyFactory.lineJoin(org.maplibre.android.style.layers.Property.LINE_JOIN_ROUND),
                )
                val line = LineLayer("peleng-metro", METRO_SRC).withProperties(
                    PropertyFactory.lineColor(Expression.get("colour")),
                    PropertyFactory.lineWidth(3f),
                    PropertyFactory.lineOpacity(0.95f),
                    PropertyFactory.lineCap(org.maplibre.android.style.layers.Property.LINE_CAP_ROUND),
                    PropertyFactory.lineJoin(org.maplibre.android.style.layers.Property.LINE_JOIN_ROUND),
                )
                val station = CircleLayer("peleng-metro-station", METRO_SRC).withProperties(
                    PropertyFactory.circleRadius(3f),
                    PropertyFactory.circleColor("#F5F5F5"),
                    PropertyFactory.circleStrokeWidth(1.5f),
                    PropertyFactory.circleStrokeColor("#000000"),
                )
                station.setFilter(Expression.eq(Expression.get("kind"), "station"))
                style.addLayerBelow(casing, "road-label")
                style.addLayerBelow(line, "road-label")
                style.addLayerBelow(station, "road-label")
            } catch (e: Exception) {
                android.util.Log.e("Peleng", "metro layer failed", e)
            }
        }
    }

    fun updateSelf(map: MapLibreMap, lat: Double, lon: Double, color: String) {
        val style = map.style ?: return
        val src = style.getSource(SELF_SRC) as? GeoJsonSource ?: return
        src.setGeoJson(
            FeatureCollection.fromFeatures(
                arrayOf(Feature.fromGeometry(Point.fromLngLat(lon, lat)))
            )
        )
        (style.getLayer("peleng-self") as? CircleLayer)?.setProperties(
            PropertyFactory.circleColor(color)
        )
    }

    fun updateDestination(map: MapLibreMap, lat: Double?, lon: Double?) {
        val style = map.style ?: return
        val src = style.getSource(DEST_SRC) as? GeoJsonSource ?: return
        if (lat == null || lon == null) {
            src.setGeoJson(FeatureCollection.fromFeatures(arrayOf<Feature>()))
            return
        }
        src.setGeoJson(
            FeatureCollection.fromFeatures(
                arrayOf(Feature.fromGeometry(Point.fromLngLat(lon, lat)))
            )
        )
    }

    fun updateRoute(map: MapLibreMap, points: List<Pair<Double, Double>>) {
        val style = map.style ?: return
        val src = style.getSource(ROUTE_SRC) as? GeoJsonSource ?: return
        if (points.isEmpty()) {
            src.setGeoJson(FeatureCollection.fromFeatures(arrayOf<Feature>()))
            return
        }
        val line = LineString.fromLngLats(points.map { (lat, lon) -> Point.fromLngLat(lon, lat) })
        src.setGeoJson(FeatureCollection.fromFeatures(arrayOf(Feature.fromGeometry(line))))
    }
}
