package app.locationsimulator

import kotlin.math.*

data class Point(val lat: Double, val lon: Double) {
    init {
        require(lat in -90.0..90.0 && lon in -180.0..180.0)
    }
}

internal fun longitudeDelta(value: Double) = (value + 540) % 360 - 180

internal fun distance(a: Point, b: Point): Double {
    val lat = Math.toRadians(b.lat - a.lat)
    val lon = Math.toRadians(longitudeDelta(b.lon - a.lon))
    val h = sin(lat / 2).pow(2) + cos(Math.toRadians(a.lat)) *
        cos(Math.toRadians(b.lat)) * sin(lon / 2).pow(2)
    return 12_742_000 * asin(sqrt(h.coerceIn(0.0, 1.0)))
}

internal class Route(private val points: List<Point>) {
    private val distances = DoubleArray(points.size)
    init {
        require(points.isNotEmpty())
        for (i in 1 until points.size) {
            distances[i] = distances[i - 1] + distance(points[i - 1], points[i])
        }
    }

    val length get() = distances.last()

    fun at(meters: Double): Point {
        if (meters <= 0) return points.first()
        if (meters >= length) return points.last()
        val match = distances.binarySearch(meters)
        if (match >= 0) return points[match]
        val i = -match - 1
        val a = points[i - 1]
        val b = points[i]
        val fraction = (meters - distances[i - 1]) / (distances[i] - distances[i - 1])
        return Point(a.lat + (b.lat - a.lat) * fraction,
            longitudeDelta(a.lon + longitudeDelta(b.lon - a.lon) * fraction))
    }
}
