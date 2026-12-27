package app.locationsimulator

/** Split at the international date line so rendering uses the same short crossing as playback. */
internal fun mapRouteSegments(points: List<Point>): List<List<Point>> {
    if (points.size < 2) return emptyList()
    val segments = mutableListOf<List<Point>>()
    var current = mutableListOf(points.first())
    for (b in points.drop(1)) {
        val a = current.last()
        val delta = longitudeDelta(b.lon - a.lon)
        if (kotlin.math.abs(b.lon - a.lon) > 180 && delta != 0.0) {
            val boundary = if (delta > 0) 180.0 else -180.0
            val ratio = ((boundary - a.lon) / delta).coerceIn(0.0, 1.0)
            val latitude = a.lat + (b.lat - a.lat) * ratio
            current.add(Point(latitude, boundary))
            segments.add(current)
            current = mutableListOf(Point(latitude, -boundary))
        }
        // +180 and -180 are the same meridian. Keep the side used by this segment.
        current.add(if (delta == 0.0 && kotlin.math.abs(b.lon - current.last().lon) == 360.0)
            Point(b.lat, current.last().lon) else b)
    }
    if (current.size >= 2) segments.add(current)
    return segments
}

