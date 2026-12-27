package app.locationsimulator

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/** Offline map-provider routing. The bundled outlines are not drawn on either map. */
internal class MainlandMapRegion(json: String) {
    private val outlines = JSONObject(json)
    private val mainland = polygons("CHN")
    private val exceptions = listOf("HKG", "MAC", "TWN").flatMap(::polygons)

    fun contains(point: Point): Boolean {
        if (point.lon !in 73.0..135.2 || point.lat !in 17.6..54.1) return false
        return mainland.any { it.contains(point) } && exceptions.none { it.contains(point) }
    }

    private fun polygons(name: String): List<Polygon> {
        val input = outlines.getJSONArray(name)
        return List(input.length()) { i ->
            val rings = input.getJSONArray(i)
            Polygon(List(rings.length()) { Ring(rings.getJSONArray(it)) })
        }
    }

    private class Polygon(private val rings: List<Ring>) {
        fun contains(p: Point): Boolean = rings.first().contains(p) && rings.drop(1).none { it.contains(p) }
    }

    private class Ring(array: JSONArray) {
        private val x = DoubleArray(array.length()) { array.getJSONArray(it).getDouble(0) }
        private val y = DoubleArray(array.length()) { array.getJSONArray(it).getDouble(1) }
        private val west = x.min()
        private val east = x.max()
        private val south = y.min()
        private val north = y.max()

        fun contains(p: Point): Boolean {
            if (p.lon !in west..east || p.lat !in south..north) return false
            var inside = false
            var j = x.lastIndex - 1
            for (i in 0 until x.lastIndex) {
                val dx = x[i] - x[j]
                val dy = y[i] - y[j]
                if ((dx != 0.0 || dy != 0.0) && p.lon in minOf(x[i], x[j])..maxOf(x[i], x[j]) &&
                    p.lat in minOf(y[i], y[j])..maxOf(y[i], y[j]) &&
                    abs((p.lon - x[j]) * dy - (p.lat - y[j]) * dx) < 1e-11) return true
                if ((y[i] > p.lat) != (y[j] > p.lat) && p.lon < x[j] + dx * (p.lat - y[j]) / dy) {
                    inside = !inside
                }
                j = i
            }
            return inside
        }
    }
}
