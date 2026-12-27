package app.locationsimulator

import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.Build
import java.text.DateFormat
import java.util.Date

internal data class LocationReading(val text: String, val matchesCurrent: Boolean = false)

@Suppress("DEPRECATION")
internal fun Location.isSimulated(): Boolean = if (Build.VERSION.SDK_INT >= 31) isMock else isFromMockProvider

internal fun describeLocation(provider: String, fix: Location?, expected: Point?, now: Long): LocationReading {
    if (fix == null) return LocationReading("$provider 未读取")
    val age = (now - fix.elapsedRealtimeNanos / 1_000_000).coerceAtLeast(0)
    val mock = fix.isSimulated()
    val matches = mock && expected?.let { distance(it, Point(fix.latitude, fix.longitude)) < 100 } == true
    val kind = when {
        matches -> "模拟点匹配"
        mock -> "其他模拟点"
        else -> "非模拟"
    }
    return LocationReading("$provider $kind · ${age / 1000} 秒前", matches && age < 5000)
}

internal fun readSystemLocations(manager: LocationManager, info: Playback, now: Long): List<LocationReading> {
    val available = runCatching { manager.allProviders }.getOrDefault(emptyList())
    val readings = listOf("gps", "network", "fused").filter { it in available || it in info.channels }.map { provider ->
        val fix = runCatching { manager.getLastKnownLocation(provider) }.getOrNull()
        describeLocation(provider, fix, info.point, now)
    }
    return if (info.googleAvailable) readings + describeLocation("Google 融合", info.googleLocation, info.point, now) else readings
}

internal class PlaybackDiagnostics(context: Context) {
    private val preferences = context.getSharedPreferences("playback_diagnostics", Context.MODE_PRIVATE)

    val recent: List<String>
        get() = preferences.getString("recent", null)?.lines().orEmpty()

    val marked: String
        get() = preferences.getString("marked", "").orEmpty()

    fun startSession() {
        preferences.edit().remove("recent").apply()
    }

    fun record(status: String, channels: List<String>, readings: List<LocationReading>, mark: Boolean = false) {
        val time = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date())
        val entry = "$time · $status · 发布 ${channels.joinToString(",").ifEmpty { "无" }} · " +
            readings.joinToString(" / ") { it.text }.ifEmpty { "无系统读数" }
        val history = (recent + entry).takeLast(30)
        val edit = preferences.edit().putString("recent", history.joinToString("\n"))
        if (mark) edit.putString("marked", history.takeLast(7).joinToString("\n"))
        edit.apply()
    }
}
