package app.locationsimulator

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

internal const val MAX_TRACK_POINTS = 10_000

internal data class Waypoint(val point: Point, val pauseSeconds: Int = 0)

internal data class SavedRoute(
    val name: String,
    val waypoints: List<Waypoint>,
    val track: List<Point> = emptyList(),
    val kmh: Double = TravelSpeed.WALK.kmh,
    val options: RouteOptions = RouteOptions(),
    val imported: Boolean = false,
    val id: Long = 0
) {
    init {
        require(name.isNotBlank() && name.length <= 80)
        require(waypoints.size in 1..25 && track.size <= MAX_TRACK_POINTS)
        require(track.isEmpty() || track.size >= 2)
        require(kmh in 0.1..350.0 && waypoints.all { it.pauseSeconds in 0..3600 })
    }

    val geometry get() = track.ifEmpty { waypoints.map(Waypoint::point) }

    fun stops(route: Route, geometry: List<Point>): List<RouteStop> {
        var previous = 0
        return waypoints.mapIndexedNotNull { index, waypoint ->
            val vertex = when {
                track.isEmpty() -> index
                index == 0 -> 0
                index == waypoints.lastIndex -> geometry.lastIndex
                else -> (previous..geometry.lastIndex).minBy { distance(geometry[it], waypoint.point) }
            }
            previous = vertex
            if (waypoint.pauseSeconds == 0) null else RouteStop(route.distanceAt(vertex), waypoint.pauseSeconds)
        }.groupBy(RouteStop::distance).map { (meters, stops) -> RouteStop(meters, stops.sumOf(RouteStop::seconds)) }
    }

    fun estimatedSeconds(): Double {
        val pauses = waypoints.sumOf(Waypoint::pauseSeconds)
        val turnPauses = if (options.mode == RepeatMode.ROUND_TRIP) {
            options.repeats * waypoints.last().pauseSeconds + (options.repeats - 1) * waypoints.first().pauseSeconds
        } else 0
        return (Route(geometry).length * 3.6 / kmh + pauses) * options.legs - turnPauses
    }

    fun encode() = JSONObject()
        .put("waypoints", JSONArray().apply { waypoints.forEach { waypoint ->
            put(JSONArray().put(waypoint.point.lat).put(waypoint.point.lon).put(waypoint.pauseSeconds))
        } })
        .put("track", encodePoints(track)).put("kmh", kmh).put("mode", options.mode.name)
        .put("repeats", options.repeats).put("restore", options.restoreLocation).put("imported", imported)

    companion object {
        fun decode(name: String, data: JSONObject, id: Long = 0): SavedRoute {
            val stops = data.getJSONArray("waypoints")
            return SavedRoute(name, List(stops.length()) { index ->
                val value = stops.getJSONArray(index)
                Waypoint(Point(value.getDouble(0), value.getDouble(1)), value.getInt(2))
            }, decodePoints(data.getJSONArray("track")), data.getDouble("kmh"),
                RouteOptions(RepeatMode.valueOf(data.getString("mode")), data.getInt("repeats"), data.getBoolean("restore")),
                data.optBoolean("imported"), id)
        }
    }
}

internal fun encodePoints(points: List<Point>) = JSONArray().apply {
    for (point in points) put(point.lat).put(point.lon)
}

internal fun decodePoints(values: JSONArray): List<Point> {
    require(values.length() % 2 == 0 && values.length() / 2 <= MAX_TRACK_POINTS)
    return List(values.length() / 2) { Point(values.getDouble(it * 2), values.getDouble(it * 2 + 1)) }
}

internal data class RouteListing(val id: Long, val name: String, val favorite: Boolean, val recent: Long)
internal data class PlayRecord(val id: Long, val name: String, val started: Long, val seconds: Long, val result: String)

internal class RouteLibrary private constructor(context: Context) : SQLiteOpenHelper(context, "routes.db", null, 1) {
    companion object {
        private var instance: RouteLibrary? = null
        @Synchronized fun open(context: Context) = instance ?: RouteLibrary(context.applicationContext).also { instance = it }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE routes (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, payload TEXT NOT NULL, favorite INTEGER NOT NULL DEFAULT 0, recent INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE TABLE history (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, started INTEGER NOT NULL, seconds INTEGER NOT NULL DEFAULT 0, result TEXT NOT NULL DEFAULT '中断')")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun listings(): List<RouteListing> = readableDatabase.rawQuery(
        "SELECT id, name, favorite, recent FROM routes ORDER BY favorite DESC, recent DESC, id DESC", null
    ).read { RouteListing(getLong(0), getString(1), getInt(2) != 0, getLong(3)) }

    fun load(id: Long): SavedRoute? = readableDatabase.rawQuery(
        "SELECT name, payload FROM routes WHERE id = ?", arrayOf(id.toString())
    ).use { if (it.moveToFirst()) SavedRoute.decode(it.getString(0), JSONObject(it.getString(1)), id) else null }

    fun save(route: SavedRoute): Long {
        val values = ContentValues().apply {
            put("name", route.name)
            put("payload", route.encode().toString())
        }
        if (route.id == 0L) return writableDatabase.insertOrThrow("routes", null, values)
        check(writableDatabase.update("routes", values, "id = ?", arrayOf(route.id.toString())) == 1)
        return route.id
    }

    fun favorite(id: Long, favorite: Boolean) {
        writableDatabase.update("routes", ContentValues().apply { put("favorite", favorite) }, "id = ?", arrayOf(id.toString()))
    }

    fun delete(id: Long) {
        writableDatabase.delete("routes", "id = ?", arrayOf(id.toString()))
    }

    fun start(routeId: Long, name: String, now: Long): Long {
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (routeId != 0L) db.update("routes", ContentValues().apply { put("recent", now) }, "id = ?", arrayOf(routeId.toString()))
            val id = db.insertOrThrow("history", null, ContentValues().apply {
                put("name", name)
                put("started", now)
            })
            db.setTransactionSuccessful()
            return id
        } finally {
            db.endTransaction()
        }
    }

    fun finish(id: Long, seconds: Long, result: String) {
        writableDatabase.update("history", ContentValues().apply {
            put("seconds", seconds)
            put("result", result)
        }, "id = ?", arrayOf(id.toString()))
    }

    fun history(): List<PlayRecord> = readableDatabase.rawQuery(
        "SELECT id, name, started, seconds, result FROM history ORDER BY id DESC LIMIT 100", null
    ).read { PlayRecord(getLong(0), getString(1), getLong(2), getLong(3), getString(4)) }

    fun eraseHistory() { writableDatabase.delete("history", null, null) }

    private fun <T> Cursor.read(readRow: Cursor.() -> T): List<T> = use { cursor ->
        buildList { while (cursor.moveToNext()) add(cursor.readRow()) }
    }
}
