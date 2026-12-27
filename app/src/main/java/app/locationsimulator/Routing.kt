package app.locationsimulator

import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

internal fun walkingRoute(points: List<Point>): List<Point> {
    val coordinates = points.joinToString(";") { "${it.lon},${it.lat}" }
    val url = URL("https://routing.openstreetmap.de/routed-foot/route/v1/driving/$coordinates?overview=full&geometries=geojson")
    val connection = url.openConnection() as HttpURLConnection
    try {
        connection.connectTimeout = 6500
        connection.readTimeout = 9000
        connection.setRequestProperty("User-Agent", "LocationSimulator-Android/0.1 (app.locationsimulator)")
        val response = connection.inputStream.bufferedReader().use { reader ->
            val body = StringBuilder()
            val buffer = CharArray(8192)
            while (true) {
                val count = reader.read(buffer)
                if (count < 0) break
                body.append(buffer, 0, count)
                require(body.length <= 1_000_000)
            }
            JSONObject(body.toString())
        }
        require(response.getString("code") == "Ok")
        val vertices = response.getJSONArray("routes").getJSONObject(0)
            .getJSONObject("geometry").getJSONArray("coordinates")
        require(vertices.length() in 2..10000)
        return List(vertices.length()) { i ->
            val coordinate = vertices.getJSONArray(i)
            Point(coordinate.getDouble(1), coordinate.getDouble(0))
        }
    } finally {
        connection.disconnect()
    }
}
