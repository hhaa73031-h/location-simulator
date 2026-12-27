package app.locationsimulator

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.location.*
import android.os.*
import org.json.JSONArray
import org.json.JSONObject

internal data class Playback(
    val label: String,
    val point: Point? = null,
    val progress: Int = 0,
    val channels: List<String> = emptyList(),
    val lastPublished: Long = 0,
    val recovered: Boolean = false,
    val googleAvailable: Boolean = false,
    val googleLocation: Location? = null
)

class PlaybackService : Service() {
    companion object {
        @Volatile internal var state = Playback("待开始")
            private set

        internal fun start(context: Context, points: List<Point>, metersPerSecond: Double) {
            val coordinates = points.flatMap { listOf(it.lat, it.lon) }.toDoubleArray()
            context.startForegroundService(Intent(context, PlaybackService::class.java)
                .setAction("start").putExtra("points", coordinates).putExtra("speed", metersPerSecond))
        }
    }

    private val thread = HandlerThread("LocationPlayback").apply { start() }
    private val handler = Handler(thread.looper)
    private val installed = mutableSetOf<String>()
    private val owned = mutableSetOf<String>()
    private val lastSentNanos = mutableMapOf<String, Long>()
    private val manager by lazy { getSystemService(LocationManager::class.java) }
    private val checkpoint by lazy { getSharedPreferences("playback_session", MODE_PRIVATE) }
    private val diagnostics by lazy { PlaybackDiagnostics(this) }
    private var coordinates = doubleArrayOf()
    private var route: Route? = null
    private var speed = 0.0
    private var traveled = 0.0
    private var lastTick = 0L
    private var lastSaved = 0L
    private var lastDiagnostic = -5000L
    private var failures = 0
    private var paused = false
    private var recovered = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var googleMock: GoogleMockPublisher? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == null || action == "start") {
            val saved = if (action == null) checkpoint.getString("active", null) else null
            if (action == null && saved == null) {
                stopSelf(startId)
                return START_NOT_STICKY
            }
            try {
                enterForeground()
            } catch (_: RuntimeException) {
                handler.post { finish("模拟服务无法启动，请检查定位权限和系统定位") }
                return START_NOT_STICKY
            }
            handler.post {
                if (route != null) return@post
                try {
                    if (action == "start") {
                        val command = requireNotNull(intent)
                        begin(requireNotNull(command.getDoubleArrayExtra("points")), command.getDoubleExtra("speed", 0.0))
                    } else {
                        val data = JSONObject(requireNotNull(saved))
                        val values = data.getJSONArray("points")
                        val savedAt = data.getLong("elapsed")
                        require(savedAt <= SystemClock.elapsedRealtime())
                        recovered = true
                        paused = data.getBoolean("paused")
                        traveled = data.getDouble("distance")
                        begin(DoubleArray(values.length()) { values.getDouble(it) }, data.getDouble("speed"))
                    }
                } catch (_: RuntimeException) {
                    finish("无法恢复模拟，请检查系统定位和开发者选项")
                }
            }
        } else {
            handler.post {
                when (action) {
                    "pause" -> if (route != null && !paused) {
                        travelTo(SystemClock.elapsedRealtime())
                        paused = true
                        save()
                        tick.run()
                    }
                    "resume" -> if (route != null && paused) {
                        paused = false
                        lastTick = SystemClock.elapsedRealtime()
                        save()
                        tick.run()
                    }
                    "mark_rebound" -> if (route != null) {
                        recordDiagnostic("已标记回跳 · ${state.label}", mark = true)
                    } else {
                        stopSelf(startId)
                    }
                    "stop" -> finish("已主动停止模拟")
                }
            }
        }
        return START_STICKY
    }

    private fun enterForeground() {
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel("playback", "定位模拟", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 1, Intent(this, javaClass).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val mark = PendingIntent.getService(this, 3, Intent(this, javaClass).setAction("mark_rebound"), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, "playback").setSmallIcon(R.drawable.pin)
            .setContentTitle("定位模拟正在运行").setContentText("如果地图定位回跳，可在这里标记发生时间")
            .setContentIntent(open).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "标记回跳", mark).build())
            .addAction(Notification.Action.Builder(null, "停止", stop).build()).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        else startForeground(1, notification)
    }

    private fun begin(raw: DoubleArray, rate: Double) {
        require(raw.size >= 2 && raw.size % 2 == 0 && rate.isFinite() && rate >= 0)
        coordinates = raw
        route = Route(raw.asList().chunked(2).map { Point(it[0], it[1]) })
        speed = rate
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LocationSimulator:Playback")
            .apply { acquire() }
        googleMock = GoogleMockPublisher.open(this, handler)
        lastTick = SystemClock.elapsedRealtime()
        if (!recovered) diagnostics.startSession()
        save()
        tick.run()
    }

    private fun travelTo(now: Long) {
        val current = route ?: return
        if (!paused) traveled = (traveled + (now - lastTick) * speed / 1000).coerceAtMost(current.length)
        lastTick = now
    }

    private val tick = object : Runnable {
        override fun run() {
            handler.removeCallbacks(this)
            val current = route ?: return
            val now = SystemClock.elapsedRealtime()
            if (Build.VERSION.SDK_INT >= 28 && !manager.isLocationEnabled) {
                finish("系统定位已关闭，模拟已停止")
                return
            }
            travelTo(now)
            val end = current.length > 0 && traveled >= current.length
            val point = current.at(traveled)
            val moving = !paused && !end && current.length > 0
            val next = if (moving) current.at(traveled + 2) else null
            val fix = location(point, next)
            val channels = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER).toMutableList()
            if ("fused" in manager.allProviders) channels += "fused"
            val published = publishAcross(channels, { publish(it, fix) }, { installed.remove(it) }).toMutableList()
            val google = googleMock
            google?.publish(fix)
            if (google?.recentlyDelivered(now) == true) published += "Google 融合"
            failures = if (published.isEmpty()) failures + 1 else 0
            if (failures >= 5) {
                finish("系统拒绝模拟位置，请核对开发者选项和定位权限")
                return
            }
            state = Playback(when {
                published.isEmpty() -> "定位通道恢复中"
                current.length == 0.0 -> "定点模拟中"
                end -> "已到达终点"
                paused -> "已暂停"
                else -> "路径播放中"
            }, point, if (current.length == 0.0) 0 else (100 * traveled / current.length).toInt(),
                published, if (published.isNotEmpty()) now else state.lastPublished, recovered,
                google != null, google?.lastReading)
            if (now - lastDiagnostic >= 5000) {
                recordDiagnostic(if (recovered && lastDiagnostic < 0) "模拟服务已恢复" else state.label)
                lastDiagnostic = now
            }
            if (now - lastSaved >= 10000) save()
            handler.postDelayed(this, 1000)
        }
    }

    private fun location(point: Point, next: Point?) = Location("fused").apply {
        latitude = point.lat
        longitude = point.lon
        accuracy = 5f
        speed = if (next != null) this@PlaybackService.speed.toFloat() else 0f
        time = System.currentTimeMillis()
        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        if (next != null) {
            val ahead = Location(provider).apply { latitude = next.lat; longitude = next.lon }
            bearing = (bearingTo(ahead) + 360) % 360
        }
    }

    private fun hasNewRealFix(name: String): Boolean {
        val lastSent = lastSentNanos[name] ?: return false
        val observed = runCatching { manager.getLastKnownLocation(name) }.getOrNull() ?: return false
        return observed.elapsedRealtimeNanos > lastSent && !observed.isSimulated()
    }

    @Suppress("DEPRECATION")
    private fun publish(name: String, fix: Location): Boolean {
        return try {
            if (name !in installed || hasNewRealFix(name)) {
                manager.addTestProvider(name, name == LocationManager.NETWORK_PROVIDER,
                    name == LocationManager.GPS_PROVIDER, false, false, true, true, false, 1, 1)
                installed.add(name)
                owned.add(name)
                manager.setTestProviderEnabled(name, true)
            } else if (!manager.isProviderEnabled(name)) {
                manager.setTestProviderEnabled(name, true)
            }
            manager.setTestProviderLocation(name, Location(fix).apply { provider = name })
            lastSentNanos[name] = fix.elapsedRealtimeNanos
            true
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun save() {
        if (route == null) return
        lastSaved = SystemClock.elapsedRealtime()
        val snapshot = JSONObject()
            .put("points", JSONArray(coordinates.toList())).put("speed", speed)
            .put("distance", traveled).put("paused", paused).put("elapsed", lastSaved)
        checkpoint.edit().putString("active", snapshot.toString()).apply()
    }

    private fun recordDiagnostic(status: String, mark: Boolean = false) {
        val info = state
        val readings = readSystemLocations(manager, info, SystemClock.elapsedRealtime())
        diagnostics.record(status, info.channels, readings, mark)
    }

    private fun cleanup() {
        handler.removeCallbacks(tick)
        googleMock?.close()
        googleMock = null
        for (provider in owned) runCatching { manager.removeTestProvider(provider) }
        installed.clear()
        owned.clear()
        lastSentNanos.clear()
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        route = null
    }

    private fun finish(message: String) {
        recordDiagnostic(message)
        checkpoint.edit().remove("active").apply()
        cleanup()
        state = Playback(message)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        handler.post {
            if (route != null) {
                recordDiagnostic("模拟服务退出，等待系统恢复")
                save()
                cleanup()
                state = Playback("模拟服务已离开，等待系统恢复")
            }
            thread.quitSafely()
        }
        super.onDestroy()
    }
}
