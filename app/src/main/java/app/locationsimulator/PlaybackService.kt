package app.locationsimulator

import android.app.*
import android.content.*
import android.content.res.Configuration
import android.content.pm.ServiceInfo
import android.location.*
import android.os.*
import android.provider.Settings
import android.util.AtomicFile
import android.widget.Toast
import java.io.File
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
    val googleLocation: Location? = null,
    val canPause: Boolean = false,
    val paused: Boolean = false,
    val stickSpeed: TravelSpeed? = null,
    val routeSpeedKmh: Double? = null,
    val historyId: Long = 0
)

class PlaybackService : Service() {
    companion object {
        @Volatile internal var state = Playback("待开始")
            private set

        internal fun start(context: Context, points: List<Point>, metersPerSecond: Double, joystick: Boolean = false) {
            val coordinates = points.flatMap { listOf(it.lat, it.lon) }.toDoubleArray()
            context.startForegroundService(Intent(context, PlaybackService::class.java)
                .setAction("start").putExtra("points", coordinates).putExtra("speed", metersPerSecond)
                .putExtra("joystick", joystick))
        }

        internal fun showFloating(context: Context) {
            context.startService(Intent(context, PlaybackService::class.java).setAction("show_floating"))
        }

        internal fun startSaved(context: Context, routeId: Long) {
            context.startForegroundService(Intent(context, PlaybackService::class.java)
                .setAction("start").putExtra("route_id", routeId))
        }

        internal fun changeSpeed(context: Context, kmh: Double) {
            context.startService(Intent(context, PlaybackService::class.java).setAction("speed").putExtra("kmh", kmh))
        }
    }

    private val thread = HandlerThread("LocationPlayback").apply { start() }
    private val handler = Handler(thread.looper)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val installed = mutableSetOf<String>()
    private val owned = mutableSetOf<String>()
    private val lastSentNanos = mutableMapOf<String, Long>()
    private val manager by lazy { getSystemService(LocationManager::class.java) }
    private val power by lazy { getSystemService(PowerManager::class.java) }
    private val checkpoint by lazy { getSharedPreferences("playback_session", MODE_PRIVATE) }
    private val definition by lazy { AtomicFile(File(filesDir, "playback-route.json")) }
    private val library by lazy { RouteLibrary.open(this) }
    private val diagnostics by lazy { PlaybackDiagnostics(this) }
    private var playback: RoutePlayback? = null
    private var speed = 0.0
    private var historyId = 0L
    private var started = 0L
    private var historyDone = false
    private var lastTick = 0L
    private var lastSaved = 0L
    private var lastDiagnostic = -5000L
    private var failures = 0
    private var recovered = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var googleMock: GoogleMockPublisher? = null
    private var manualPoint: Point? = null
    private var stickDirection: StickDirection? = null
    private var stickSpeed = TravelSpeed.WALK
    @Volatile private var floating: FloatingPlaybackControls? = null
    private var destroyed = false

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
                if (playback != null) return@post
                try {
                    if (action == "start") {
                        val command = requireNotNull(intent)
                        val routeId = command.getLongExtra("route_id", 0)
                        val profile = if (routeId == 0L) null else requireNotNull(library.load(routeId))
                        val joystick = command.getBooleanExtra("joystick", false)
                        val points = profile?.geometry ?: requireNotNull(command.getDoubleArrayExtra("points")).let { raw ->
                            require(raw.size % 2 == 0 && raw.size / 2 <= MAX_TRACK_POINTS)
                            List(raw.size / 2) { Point(raw[it * 2], raw[it * 2 + 1]) }
                        }
                        begin(points, profile?.kmh?.div(3.6) ?: command.getDoubleExtra("speed", 0.0),
                            if (joystick) TravelSpeed.WALK else null, profile)
                        if (joystick) mainHandler.post { openFloating() }
                    } else {
                        val data = JSONObject(requireNotNull(saved))
                        val savedAt = data.getLong("elapsed")
                        require(savedAt <= SystemClock.elapsedRealtime())
                        recovered = true
                        historyId = data.optLong("historyId")
                        historyDone = data.optBoolean("historyDone")
                        started = data.optLong("started", savedAt)
                        val preset = data.optString("stickSpeed").takeIf { it.isNotEmpty() }?.let { TravelSpeed.valueOf(it) }
                        val geometry = data.optJSONArray("points")?.let(::decodePoints)
                        val savedDefinition = if (geometry == null) JSONObject(String(definition.readFully(), Charsets.UTF_8)) else null
                        val profile = savedDefinition?.optJSONObject("route")?.let { SavedRoute.decode("路线", it) }
                        val points = geometry ?: profile?.geometry ?: decodePoints(requireNotNull(savedDefinition).getJSONArray("points"))
                        val manual = data.optJSONArray("manual")?.let(::decodePoints)?.single()
                        begin(if (preset != null && manual != null) listOf(manual) else points,
                            data.getDouble("speed"), preset, if (preset == null) profile else null, RoutePosition(data.optInt("leg"),
                                data.getDouble("distance"), data.optInt("nextStop"), data.optDouble("dwell", 0.0),
                                data.getBoolean("paused"), data.optBoolean("complete")))
                    }
                } catch (_: Exception) {
                    finish("无法恢复模拟，请检查系统定位和开发者选项")
                }
            }
        } else {
            handler.post {
                when (action) {
                    "pause" -> setPaused(true)
                    "resume" -> setPaused(false)
                    "speed" -> if (playback != null) changeRouteSpeed(intent.getDoubleExtra("kmh", 0.0)) else stopSelf(startId)
                    "show_floating" -> if (playback != null) mainHandler.post { openFloating() } else stopSelf(startId)
                    "mark_rebound" -> if (playback != null) {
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

    private fun begin(
        points: List<Point>, rate: Double, preset: TravelSpeed?, profile: SavedRoute?,
        position: RoutePosition = RoutePosition()
    ) {
        require(points.size in 1..MAX_TRACK_POINTS && rate.isFinite() && rate >= 0)
        val line = Route(points)
        val options = profile?.options ?: RouteOptions()
        val stops = profile?.stops(line, points).orEmpty()
        playback = RoutePlayback(line, options, stops, position)
        speed = rate
        if (preset != null) {
            manualPoint = points.single()
            stickSpeed = preset
        }
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LocationSimulator:Playback")
            .apply { acquire() }
        googleMock = GoogleMockPublisher.open(this, handler)
        lastTick = SystemClock.elapsedRealtime()
        if (!recovered) {
            diagnostics.startSession()
            started = lastTick
            if (preset == null) historyId = library.start(profile?.id ?: 0, profile?.name ?: if (line.length > 0) "临时路线" else "定点模拟",
                System.currentTimeMillis())
        }
        writeDefinition(points, profile)
        save()
        tick.run()
    }

    private fun travelTo(now: Long) {
        val current = playback ?: return
        val elapsed = now - lastTick
        val point = manualPoint
        val direction = stickDirection
        if (point != null) {
            if (direction != null && power.isInteractive) {
                val meters = elapsed.coerceAtMost(1500L) * stickSpeed.kmh / 3600 * direction.strength
                if (meters > 0) manualPoint = point.move(direction.bearing, meters)
            } else if (direction != null) {
                stickDirection = null
            }
        } else {
            current.advance(elapsed, speed)
        }
        lastTick = now
    }

    private fun setPaused(value: Boolean) {
        val current = playback ?: return
        if (!current.canPause || current.position.paused == value) return
        travelTo(SystemClock.elapsedRealtime())
        if (current.canPause) current.position = current.position.copy(paused = value)
        save()
        tick.run()
    }

    private fun changeRouteSpeed(kmh: Double) {
        if (playback?.canPause != true || kmh !in 0.1..350.0) return
        travelTo(SystemClock.elapsedRealtime())
        speed = kmh / 3.6
        save()
        tick.run()
    }

    private fun switchToJoystick() {
        val current = playback ?: return
        if (manualPoint != null) return
        travelTo(SystemClock.elapsedRealtime())
        val point = current.point
        finishHistory(if (current.complete) "完成" else "切换摇杆")
        manualPoint = point
        playback = RoutePlayback(Route(listOf(point)))
        speed = 0.0
        save()
        tick.run()
    }

    private fun setDirection(direction: StickDirection?) {
        if (manualPoint == null || direction == stickDirection) return
        travelTo(SystemClock.elapsedRealtime())
        stickDirection = direction
        if (direction == null) save()
    }

    private fun changeStickSpeed() {
        if (manualPoint == null) return
        travelTo(SystemClock.elapsedRealtime())
        stickSpeed = when (stickSpeed) {
            TravelSpeed.WALK -> TravelSpeed.RUN
            TravelSpeed.RUN -> TravelSpeed.BICYCLE
            else -> TravelSpeed.WALK
        }
        save()
        tick.run()
    }

    private val tick = object : Runnable {
        override fun run() {
            handler.removeCallbacks(this)
            val current = playback ?: return
            val now = SystemClock.elapsedRealtime()
            if (Build.VERSION.SDK_INT >= 28 && !manager.isLocationEnabled) {
                finish("系统定位已关闭，模拟已停止")
                return
            }
            travelTo(now)
            val manual = manualPoint
            val end = current.complete
            val position = current.position
            val point = manual ?: current.point
            val next = if (manual == null) current.nextPoint else null
            val fix = location(point, next, stickDirection)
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
            val phase = when {
                published.isEmpty() -> "定位通道恢复中"
                manual != null -> if (stickDirection == null) "摇杆待移动" else "摇杆移动中"
                current.stationary -> "定点模拟中"
                end -> "已到达终点"
                position.paused -> "已暂停"
                position.dwellMillis > 0 -> "途经点停留 · ${kotlin.math.ceil(position.dwellMillis / 1000).toInt()} 秒"
                else -> "路径播放中"
            }
            val label = if (current.legCount > 1 && !end && published.isNotEmpty()) {
                "$phase · ${position.leg + 1}/${current.legCount} 程"
            } else phase
            state = Playback(label, point, current.percent,
                published, if (published.isNotEmpty()) now else state.lastPublished, recovered,
                google != null, google?.lastReading, canPause = current.canPause,
                paused = position.paused, stickSpeed = if (manual != null) stickSpeed else null,
                routeSpeedKmh = if (current.canPause) speed * 3.6 else null, historyId = if (historyDone) 0 else historyId)
            if (end && published.isNotEmpty()) {
                if (!historyDone) {
                    finishHistory("完成")
                    save()
                }
                if (current.restoreLocation) {
                    finish("路线已完成，已停止模拟")
                    return
                }
            }
            updateFloating()
            if (now - lastDiagnostic >= 5000) {
                recordDiagnostic(if (recovered && lastDiagnostic < 0) "模拟服务已恢复" else state.label)
                lastDiagnostic = now
            }
            if (now - lastSaved >= 10000) save()
            handler.postDelayed(this, 1000)
        }
    }

    private fun location(point: Point, next: Point?, direction: StickDirection?) = Location("fused").apply {
        latitude = point.lat
        longitude = point.lon
        accuracy = 5f
        speed = when {
            direction != null -> (stickSpeed.kmh / 3.6 * direction.strength).toFloat()
            next != null -> this@PlaybackService.speed.toFloat()
            else -> 0f
        }
        time = System.currentTimeMillis()
        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        if (direction != null) {
            bearing = direction.bearing.toFloat()
        } else if (next != null) {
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

    private fun writeDefinition(points: List<Point>, profile: SavedRoute?) {
        val data = if (profile == null) JSONObject().put("points", encodePoints(points))
            else JSONObject().put("route", profile.encode())
        val file = definition.startWrite()
        try {
            file.write(data.toString().toByteArray(Charsets.UTF_8))
            definition.finishWrite(file)
        } catch (error: Exception) {
            definition.failWrite(file)
            throw error
        }
    }

    private fun save() {
        val position = playback?.position ?: return
        lastSaved = SystemClock.elapsedRealtime()
        val point = manualPoint
        val snapshot = JSONObject()
            .put("speed", speed).put("elapsed", lastSaved)
            .put("distance", position.distance).put("paused", position.paused).put("leg", position.leg)
            .put("nextStop", position.nextStop).put("dwell", position.dwellMillis).put("complete", position.complete)
            .put("historyId", historyId).put("historyDone", historyDone).put("started", started)
        if (point != null) snapshot.put("stickSpeed", stickSpeed.name).put("manual", encodePoints(listOf(point)))
        checkpoint.edit().putString("active", snapshot.toString()).apply()
    }

    private fun finishHistory(result: String) {
        if (historyDone) return
        if (historyId != 0L) runCatching {
            library.finish(historyId, (SystemClock.elapsedRealtime() - started).coerceAtLeast(0) / 1000, result)
        }
        historyDone = true
    }

    private fun openFloating() {
        if (destroyed || floating != null || state.point == null) return
        try {
            check(Settings.canDrawOverlays(this))
            floating = FloatingPlaybackControls(this,
                onPauseToggle = { paused -> handler.post { setPaused(!paused) } },
                onManual = { handler.post { switchToJoystick() } },
                onSpeed = { handler.post { changeStickSpeed() } },
                onStop = { handler.post { finish("已主动停止模拟") } },
                onClose = ::hideFloating,
                onDirection = { direction -> handler.post { setDirection(direction) } }
            ).also { it.show(state) }
        } catch (_: RuntimeException) {
            Toast.makeText(this, "无法显示悬浮窗，请检查系统悬浮窗权限", Toast.LENGTH_LONG).show()
        }
    }

    private fun updateFloating() {
        if (floating == null) return
        mainHandler.post {
            if (Settings.canDrawOverlays(this)) floating?.render(state) else hideFloating()
        }
    }

    private fun hideFloating() {
        val window = floating
        floating = null
        window?.close()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        floating?.fitToScreen()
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
        playback = null
        manualPoint = null
        stickDirection = null
    }

    private fun finish(message: String) {
        recordDiagnostic(message)
        finishHistory(if (playback?.complete == true) "完成" else if (message == "已主动停止模拟") "手动停止" else "中断")
        checkpoint.edit().remove("active").apply()
        definition.delete()
        cleanup()
        state = Playback(message)
        mainHandler.post { hideFloating() }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        destroyed = true
        mainHandler.removeCallbacksAndMessages(null)
        hideFloating()
        handler.post {
            if (playback != null) {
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
