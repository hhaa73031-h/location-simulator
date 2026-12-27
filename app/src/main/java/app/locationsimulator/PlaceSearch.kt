package app.locationsimulator

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

internal data class Place(val title: String, val address: String, val point: Point)

internal fun searchPlaces(query: String): List<Place> {
    val encoded = URLEncoder.encode(query, "UTF-8")
    val connection = URL("https://photon.komoot.io/api/?q=$encoded&limit=8")
        .openConnection() as HttpURLConnection
    try {
        connection.connectTimeout = 5500
        connection.readTimeout = 9000
        connection.instanceFollowRedirects = false
        connection.setRequestProperty("User-Agent", "LocationSimulator-Android/0.3.0 (app.locationsimulator)")
        connection.setRequestProperty("Accept-Language", Locale.getDefault().toLanguageTag())
        if (connection.responseCode !in 200..299) throw IOException("Search unavailable")
        val payload = connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
            val body = StringBuilder()
            val buffer = CharArray(4096)
            while (true) {
                val size = reader.read(buffer)
                if (size < 0) break
                body.append(buffer, 0, size)
                require(body.length <= 400_000)
            }
            body.toString()
        }
        return parsePlaces(payload)
    } finally {
        connection.disconnect()
    }
}

internal fun parsePlaces(payload: String): List<Place> {
    val features = JSONObject(payload).getJSONArray("features")
    return List(features.length()) { i ->
        val feature = features.optJSONObject(i) ?: return@List null
        val properties = feature.optJSONObject("properties") ?: return@List null
        val coordinates = feature.optJSONObject("geometry")?.optJSONArray("coordinates") ?: return@List null
        val point = runCatching { Point(coordinates.getDouble(1), coordinates.getDouble(0)) }.getOrNull()
            ?: return@List null
        fun text(key: String) = properties.optString(key).trim().takeUnless { it == "null" }.orEmpty()
        val street = listOf(text("street"), text("housenumber")).filter { it.isNotEmpty() }.joinToString(" ")
        val parts = listOf(street, text("district"), text("city"), text("county"), text("state"), text("country"))
            .filter { it.isNotEmpty() }.distinct()
        val title = text("name").ifEmpty { street.ifEmpty { parts.firstOrNull().orEmpty() } }
        if (title.isEmpty()) return@List null
        Place(title, parts.filter { it != title }.joinToString(" · "), point)
    }.filterNotNull().distinctBy { it.title to it.point }
}
