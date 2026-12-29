package app.locationsimulator

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.AppOpsManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.location.LocationManager
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.*
import java.util.Locale

class MainActivity : Activity() {
    private companion object {
        const val OVERLAY_PERMISSION = 3
    }

    private val green = Color.rgb(18, 107, 88)
    private val ink = Color.rgb(24, 45, 39)
    private val points = mutableListOf<Point>()
    private val approximatePoints = mutableSetOf<Int>()
    private var pathMode = false
    private var distanceMeters = 0.0
    private var planned = emptyList<Point>()
    private var planning = false
    private var editVersion = 0
    private var lastRequest = -2000L
    private lateinit var frame: FrameLayout
    private lateinit var mapStatus: TextView
    private lateinit var mapName: TextView
    private lateinit var precisePick: Button
    private lateinit var speedPreset: Button
    private var preview: MapPreview? = null
    private var tencentVisible = false
    private var tencentUnavailable = false
    private var mapGeneration = 0
    private var pickedName: String? = null
    private val mapPrefs by lazy { getSharedPreferences("map_consents", MODE_PRIVATE) }
    private val playbackPrefs by lazy { getSharedPreferences("playback_preferences", MODE_PRIVATE) }
    private val globalMapAvailable by lazy { GlobalMap.supported(this) }
    private val libraryUiDelegate = lazy {
        RouteLibraryUi(this, { startPlayback(routeId = it) }, ::active,
            { PlaybackService.state.historyId }, ::message)
    }
    private val libraryUi by libraryUiDelegate
    private val mainland by lazy {
        runCatching { assets.open("mainland_map_region.json").bufferedReader().use { MainlandMapRegion(it.readText()) } }
            .getOrNull()
    }
    private val searchDialog by lazy {
        PlaceSearchDialog(this) { place ->
            addPoint(place.point, place.title, focus = true)
        }
    }
    private var displayedPoint: Point? = null
    private var renderedPlayback: Playback? = null
    private lateinit var fixedMode: Button
    private lateinit var routeMode: Button
    private var wideMap = false
    private var lastZoom = 12.0
    private lateinit var speed: EditText
    private lateinit var routeOptions: LinearLayout
    private lateinit var status: TextView
    private lateinit var summary: TextView
    private lateinit var planButton: Button
    private lateinit var start: Button
    private lateinit var pause: Button
    private lateinit var stop: Button
    private lateinit var progress: ProgressBar
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            val playback = PlaybackService.state
            if (renderedPlayback != playback) render(playback)
            handler.postDelayed(this, 350)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingJoystickPermission = savedInstanceState?.getBoolean("joystick_permission") ?: false
        pendingRoutePermission = savedInstanceState?.getLong("route_permission") ?: 0
        askedNotifications = savedInstanceState?.getBoolean("asked_notifications") ?: false
        savedInstanceState?.getLong("gpx_export_id")?.takeIf { it != 0L }?.let { libraryUi.exportId = it }
        savedInstanceState?.getDoubleArray("points")?.asList()?.chunked(2)?.forEach {
            points.add(Point(it[0], it[1]))
        }
        pathMode = savedInstanceState?.getBoolean("path") ?: false
        savedInstanceState?.getIntArray("approximate_points")?.filter { it in points.indices }?.let(approximatePoints::addAll)
        wideMap = savedInstanceState?.getBoolean("wide_map") ?: false
        lastZoom = savedInstanceState?.getDouble("map_zoom", 12.0) ?: 12.0
        pickedName = savedInstanceState?.getString("place_name")
        savedInstanceState?.getDoubleArray("planned")?.asList()?.chunked(2)?.let { coordinates ->
            planned = coordinates.map { Point(it[0], it[1]) }
        }
        window.statusBarColor = 0xfff2f6f3.toInt()
        window.navigationBarColor = 0xfff2f6f3.toInt()
        val scroll = ScrollView(this).apply { isFillViewport = true }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(16))
            setBackgroundColor(0xfff2f6f3.toInt())
        }
        val compact = resources.configuration.screenWidthDp < 360 || resources.configuration.fontScale >= 1.3f
        scroll.addView(content)
        scroll.setOnApplyWindowInsetsListener { view, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            }
            insets
        }
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        setContentView(scroll)
        val heading = row(content).apply { gravity = Gravity.CENTER_VERTICAL }
        heading.addView(label("定位模拟", 28, true), LinearLayout.LayoutParams(0, -2, 1f))
        val tools = Button(this).apply {
            text = "工具"
            isAllCaps = false
            setTextColor(green)
            background = surface(0xffe2eee7.toInt(), 12)
            minimumWidth = dp(64)
            minimumHeight = dp(48)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener { showTools() }
        }
        heading.addView(tools, LinearLayout.LayoutParams(-2, -2))
        status = label("待开始", 15, true).apply {
            background = surface(Color.WHITE, 14)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setOnClickListener { showDiagnostics() }
        }
        content.addView(status, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8); bottomMargin = dp(7) })
        val modes = row(content)
        fixedMode = button(modes, "定点") { changeMode(false) }
        routeMode = button(modes, "路径") { changeMode(true) }

        frame = FrameLayout(this).apply { setBackgroundColor(0xffe6eeea.toInt()) }
        content.addView(frame, LinearLayout.LayoutParams(-1, dp((resources.configuration.screenHeightDp * .41).toInt().coerceIn(220, 288))).apply { topMargin = dp(5) })
        val zoom = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        frame.addView(zoom, FrameLayout.LayoutParams(dp(50), -2, Gravity.TOP or Gravity.END))
        button(zoom, "+") { preview?.zoomBy(1) }
        button(zoom, "−") { preview?.zoomBy(-1) }
        mapName = label("全球街道地图", 12).apply {
            gravity = Gravity.END
            setPadding(dp(4), dp(5), dp(4), dp(3))
            setOnClickListener { retryMap() }
        }
        content.addView(mapName, LinearLayout.LayoutParams(-1, -2))
        mapStatus = label("", 13).apply {
            gravity = Gravity.CENTER
            setBackgroundColor(0xfaf2f6f3.toInt())
            setPadding(dp(12), dp(9), dp(12), dp(9))
            setOnClickListener { retryMap() }
        }
        frame.addView(mapStatus, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        val edits = row(content)
        button(edits, "搜索地点") { if (!active()) searchDialog.show() }
        precisePick = button(edits, "精确选点") { points.lastOrNull()?.let(::openAccuratePicker) }
        button(if (compact) row(content) else edits, "点位管理") { showPointMenu() }

        summary = label("", 15).apply {
            setOnClickListener { if (planned.isNotEmpty()) openUrl("https://routing.openstreetmap.de/about.html") }
        }
        content.addView(summary)
        routeOptions = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(routeOptions)
        val options = row(routeOptions)
        speedPreset = button(options, "步行") { chooseSpeed() }
        val speedField = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        options.addView(speedField, LinearLayout.LayoutParams(0, -2, 1f))
        speed = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            setSingleLine()
            hint = "速度"
            setText(savedInstanceState?.getString("speed") ?: playbackPrefs.getString("recent_speed", "5"))
            textSize = 15f
            minHeight = dp(48)
            contentDescription = "速度，单位公里每小时"
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) { if (::progress.isInitialized) render() }
            })
        }
        speedField.addView(speed, LinearLayout.LayoutParams(0, -2, 1f))
        speedField.addView(label("km/h", 12).apply { setSingleLine() })
        planButton = button(if (compact) row(routeOptions) else options, "步行规划") { plan() }
        val startRow = row(content)
        start = button(startRow, "开始模拟") { startPlayback() }.also { markPrimary(it) }
        val controls = if (compact) row(content) else startRow
        pause = button(controls, "暂停") {
            val action = if (PlaybackService.state.paused) "resume" else "pause"
            startService(Intent(this, PlaybackService::class.java).setAction(action))
        }
        stop = button(controls, "停止") {
            startService(Intent(this, PlaybackService::class.java).setAction("stop"))
        }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        content.addView(progress)
        content.addView(label("首次使用请开启系统定位，并在开发者选项的「选择模拟位置信息应用」中选择定位模拟。", 13))
        refreshMap(viewport = savedInstanceState?.getBundle("global_map"))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        preview?.takeUnless { tencentVisible }?.let { map ->
            val viewport = Bundle()
            map.save(viewport)
            outState.putBundle("global_map", viewport)
        }
        outState.putDoubleArray("points", points.flatMap { listOf(it.lat, it.lon) }.toDoubleArray())
        outState.putDoubleArray("planned", planned.flatMap { listOf(it.lat, it.lon) }.toDoubleArray())
        outState.putBoolean("path", pathMode)
        outState.putIntArray("approximate_points", approximatePoints.toIntArray())
        outState.putBoolean("wide_map", wideMap)
        outState.putDouble("map_zoom", lastZoom)
        outState.putString("place_name", pickedName)
        outState.putString("speed", speed.text.toString())
        outState.putBoolean("joystick_permission", pendingJoystickPermission)
        outState.putLong("route_permission", pendingRoutePermission)
        outState.putBoolean("asked_notifications", askedNotifications)
        if (libraryUiDelegate.isInitialized()) outState.putLong("gpx_export_id", libraryUi.exportId)
    }
    override fun onStart() {
        super.onStart()
        mapVisible = true
        preview?.start()
        handler.post(refresh)
    }
    override fun onStop() {
        handler.removeCallbacks(refresh)
        mapVisible = false
        preview?.stop()
        super.onStop()
    }

    private fun render(info: Playback = PlaybackService.state) {
        renderedPlayback = info
        status.showText(info.point?.let { "${info.label}\n${decimal(it.lat)}, ${decimal(it.lon)}" } ?: info.label)
        if (routeMode.isSelected != pathMode || fixedMode.isSelected == pathMode) {
            markPrimary(fixedMode, !pathMode)
            markPrimary(routeMode, pathMode)
        }
        fixedMode.isEnabled = !active()
        routeMode.isEnabled = !active()
        stop.isEnabled = active()
        pause.isEnabled = info.canPause
        pause.showText(if (info.paused) "继续" else "暂停")
        start.isEnabled = !active() && !planning && points.size >= if (pathMode) 2 else 1
        planButton.isEnabled = pathMode && points.size > 1 && !active() && !planning
        planButton.showText(if (planning) "规划中…" else "步行规划")
        speed.isEnabled = pathMode && !active()
        speedPreset.isEnabled = speed.isEnabled || info.routeSpeedKmh != null
        routeOptions.visibility = if (pathMode) View.VISIBLE else View.GONE
        pause.visibility = if (pathMode || info.canPause) View.VISIBLE else View.GONE
        val kmh = TravelSpeed.parse(speed.text.toString())
        speedPreset.showText(if (info.routeSpeedKmh != null) "实时调速" else TravelSpeed.entries.firstOrNull { it.kmh == kmh }?.label ?: "自定义")
        precisePick.isEnabled = !active() && points.isNotEmpty()
        precisePick.alpha = if (precisePick.isEnabled) 1f else .55f
        progress.progress = info.progress
        if (displayedPoint != info.point) {
            val previous = preview
            syncMap(focus = if (displayedPoint == null) info.point else null)
            if (preview === previous) preview?.updateCurrent(info.point)
            displayedPoint = info.point
        }
        summary.showText(when {
            points.isEmpty() -> if (pathMode) "点按地图添加起点、途经点和终点" else "点按地图设置模拟位置"
            !pathMode -> {
                val caption = pickedName ?: if (approximatePoints.isEmpty()) "定点" else "定点 · 近似位置"
                "$caption\n${decimal(points[0].lat)}, ${decimal(points[0].lon)}"
            }
            points.size == 1 -> if (approximatePoints.isEmpty()) "已选起点，继续添加路线点" else "已选近似起点，继续添加路线点"
            else -> {
                val meters = distanceMeters
                val eta = if (kmh != null)
                    String.format(Locale.ROOT, " · 约 %.1f 分钟", meters / 1000 / kmh * 60) else ""
                val basis = if (planned.isEmpty()) "多点直线" else "步行路线 · OSRM / FOSSGIS"
                val approximation = if (approximatePoints.isEmpty()) "" else "\n含近似点"
                "$basis · ${points.size} 点 · ${String.format(Locale.ROOT, "%.2f", meters / 1000)} 公里$eta$approximation"
            }
        })
        summary.isClickable = planned.isNotEmpty()
    }

    private fun changed(focus: Point? = null) {
        editVersion++
        planned = emptyList()
        refreshMap(focus = focus)
    }
    private fun refreshMap(focus: Point? = null, viewport: Bundle? = null) {
        val geometry = planned.ifEmpty { points }
        distanceMeters = if (geometry.isEmpty()) 0.0 else Route(geometry).length
        val previous = preview
        syncMap(focus = focus, viewport = viewport)
        if (preview === previous) {
            preview?.draw(points, planned)
            preview?.updateCurrent(PlaybackService.state.point)
        }
        render()
    }

    private fun addPoint(point: Point, name: String? = null, focus: Boolean = false, approximate: Boolean = false) {
        if (active()) return
        if (!pathMode) {
            points.clear()
            approximatePoints.clear()
        }
        if (points.size >= 25) return message("最多添加 25 个路线点")
        if (approximate) approximatePoints.add(points.size)
        points.add(point)
        pickedName = name
        changed(point.takeIf { focus })
    }

    private fun coordinateDialog() {
        if (active()) return
        val input = EditText(this).apply {
            hint = "纬度, 经度"
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            setSingleLine()
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        val dialog = AlertDialog.Builder(this).setTitle("输入 WGS‑84 坐标")
            .setMessage("例如 31.2304, 121.4737").setView(input)
            .setNegativeButton("取消", null).setPositiveButton("添加", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val point = runCatching {
                    val values = input.text.toString().trim().split(Regex("[,，\\s]+"))
                    require(values.size == 2)
                    Point(values[0].toDouble(), values[1].toDouble())
                }.getOrNull()
                if (point == null) input.error = "请填写有效的纬度与经度"
                else {
                    addPoint(point, focus = true)
                    dialog.dismiss()
                }
            }
        }
        dialog.show()
    }

    private fun plan() {
        if (SystemClock.elapsedRealtime() - lastRequest < 1500) return
        lastRequest = SystemClock.elapsedRealtime()
        val version = editVersion
        val snapshot = points.toList()
        planning = true
        render()
        Thread {
            val result = runCatching { walkingRoute(snapshot) }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                planning = false
                if (version == editVersion) {
                    result.onSuccess { planned = it }
                        .onFailure { message("步行路线规划失败，请检查网络或调整路线点") }
                }
                refreshMap()
            }
        }.start()
    }

    private fun startPlayback(joystick: Boolean = false, routeId: Long = 0) {
        if (joystick && active()) return openFloatingControls()
        if (active()) return message("请先停止当前模拟")
        val location = getSystemService(LocationManager::class.java)
        val enabled = if (Build.VERSION.SDK_INT >= 28) location.isLocationEnabled
            else location.isProviderEnabled(LocationManager.GPS_PROVIDER) || location.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        if (!enabled) return message("请先开启系统定位")
        val ops = getSystemService(AppOpsManager::class.java)
        @Suppress("DEPRECATION")
        val allowed = ops.checkOpNoThrow(AppOpsManager.OPSTR_MOCK_LOCATION, android.os.Process.myUid(), packageName)
        if (allowed != AppOpsManager.MODE_ALLOWED) return message("请在开发者选项选择「定位模拟」")
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            pendingJoystickPermission = joystick
            pendingRoutePermission = routeId
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 1)
            return
        }
        if (Build.VERSION.SDK_INT >= 33 && !askedNotifications &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            askedNotifications = true
            pendingJoystickPermission = joystick
            pendingRoutePermission = routeId
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
            return
        }
        if (routeId != 0L) {
            runCatching { PlaybackService.startSaved(this, routeId) }
                .onFailure { message("无法打开路线，请重试") }
            return
        }
        val kmh = if (pathMode && !joystick) TravelSpeed.parse(speed.text.toString()) else 0.0
        if (kmh == null) return message("速度范围为 0.1–350 km/h")
        val geometry = if (joystick) points.take(1) else planned.ifEmpty { points }.toList()
        if (geometry.isEmpty()) return
        if (pathMode && !joystick && Route(geometry).length == 0.0) return message("请选择两个不同的路线点")
        syncMap(focus = geometry.first(), anchor = geometry.first())
        runCatching { PlaybackService.start(this, geometry, kmh / 3.6, joystick) }
            .onSuccess { if (pathMode && !joystick) rememberSpeed(speed.text.toString()) }
            .onFailure { message("无法启动定位模拟，请检查系统设置") }
    }

    private var askedNotifications = false
    private var pendingJoystickPermission = false
    private var pendingRoutePermission = 0L
    override fun onRequestPermissionsResult(code: Int, permissions: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code != 1 && code != 2) return
        val joystick = pendingJoystickPermission
        val routeId = pendingRoutePermission
        pendingJoystickPermission = false
        pendingRoutePermission = 0
        if (code == 2 || results.any { it == PackageManager.PERMISSION_GRANTED }) startPlayback(joystick, routeId)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val document = data?.data
        if (resultCode == RESULT_OK && document != null) {
            when (requestCode) {
                RouteLibraryUi.IMPORT -> libraryUi.import(document)
                RouteLibraryUi.EXPORT -> libraryUi.export(document)
            }
        }
        if (requestCode == OVERLAY_PERMISSION) {
            handler.post {
                if (!isFinishing && !isDestroyed) {
                    if (Settings.canDrawOverlays(this)) openFloatingControls()
                    else message("请在系统设置中允许「定位模拟」显示在其他应用上层")
                }
            }
        }
    }

    private fun active() = PlaybackService.state.point != null
    private fun message(text: String) { Toast.makeText(this, text, Toast.LENGTH_LONG).show() }
    private fun showMapStatus(message: String) {
        mapStatus.showText(message)
        mapStatus.visibility = if (message.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun syncMap(
        focus: Point? = null, viewport: Bundle? = null, force: Boolean = false,
        anchor: Point? = PlaybackService.state.point ?: points.lastOrNull(),
        zoom: Double? = null
    ) {
        val mainlandPoint = anchor?.let { mainland?.contains(it) } == true
        val hasConsent = mapPrefs.getBoolean("tencent_map", false)
        val useTencent = useTencentMap(mainlandPoint, wideMap, hasConsent, BuildConfig.HAS_TENCENT_MAP && !tencentUnavailable)
        mapName.showText(when {
            useTencent -> "腾讯地图 · 中国大陆"
            mainlandPoint && !wideMap && !hasConsent && BuildConfig.HAS_TENCENT_MAP -> "启用腾讯地图"
            mainlandPoint && !wideMap && tencentUnavailable -> "腾讯地图不可用 · 点此重试"
            else -> "OpenFreeMap · 全球地图"
        })
        if (!force && preview != null && tencentVisible == useTencent) {
            focus?.let { preview?.focus(it, zoom) }
            return
        }

        if (!useTencent && !globalMapAvailable) {
            if (preview != null) { mapGeneration++; removeMap() }
            showMapStatus("底图不可用，可手动输入坐标或打开路线库")
            return
        }

        val generation = ++mapGeneration
        removeMap()
        tencentVisible = useTencent
        showMapStatus(if (useTencent) "正在加载腾讯地图…" else "正在加载全球底图…")
        val created = runCatching {
            if (useTencent) {
                TencentMapPreview(this, onStatus = { error ->
                    handler.post {
                        if (generation == mapGeneration && !isDestroyed) {
                            if (error == null) showMapStatus("") else fallBackToGlobal(error)
                        }
                    }
                }, onPick = { hint ->
                    if (generation == mapGeneration) addPoint(hint, approximate = true)
                }, onZoomIdle = { value ->
                    handler.post {
                        if (generation == mapGeneration && !isDestroyed) {
                            lastZoom = value
                            if (wideRouteView(pathMode, value) && !wideMap) {
                                wideMap = true
                                syncMap(focus = PlaybackService.state.point ?: points.lastOrNull(), zoom = value)
                            }
                        }
                    }
                })
            } else {
                GlobalMap(this, viewport, onStatus = { label ->
                    if (generation == mapGeneration && !isDestroyed) showMapStatus(label)
                }, onSelect = { point ->
                    if (generation == mapGeneration && !active()) {
                        wideMap = wideRouteView(pathMode, lastZoom)
                        addPoint(point)
                    }
                }, onZoomIdle = { value -> if (generation == mapGeneration) lastZoom = value })
            }
        }.getOrElse {
            if (useTencent) fallBackToGlobal("腾讯地图启动失败") else showMapStatus("底图无法启动，可手动输入坐标或打开路线库")
            return
        }
        preview = created
        frame.addView(created.view, 0, FrameLayout.LayoutParams(-1, -1))
        created.view.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> view.parent?.requestDisallowInterceptTouchEvent(true)
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL ->
                    view.parent?.requestDisallowInterceptTouchEvent(false)
            }
            false
        }
        if (viewport == null) (focus ?: anchor)?.let { created.focus(it, zoom ?: lastZoom) }
        created.draw(points, planned)
        created.updateCurrent(PlaybackService.state.point)
        if (mapVisible) created.start()
        if (mapResumed) created.resume()
        if (useTencent) handler.postDelayed({
            if (generation == mapGeneration && !isDestroyed && mapStatus.text == "正在加载腾讯地图…") {
                showMapStatus("腾讯地图仍在加载，点此重试")
            }
        }, 20000)
    }

    private fun fallBackToGlobal(error: String) {
        tencentUnavailable = true
        message("$error，暂用全球地图")
        syncMap(force = true)
    }

    private fun retryMap() {
        val anchor = PlaybackService.state.point ?: points.lastOrNull()
        val inMainland = anchor?.let { mainland?.contains(it) } == true
        if (inMainland && !wideMap && BuildConfig.HAS_TENCENT_MAP &&
            !mapPrefs.getBoolean("tencent_map", false)) {
            AlertDialog.Builder(this).setTitle("启用腾讯地图")
                .setMessage("腾讯位置服务 SDK 会联网鉴权并加载中国大陆底图。")
                .setNegativeButton("取消", null)
                .setNeutralButton("隐私说明") { _, _ ->
                    openUrl("https://lbs.qq.com/userAgreements/agreements/privacy")
                }
                .setPositiveButton("同意并启用") { _, _ ->
                    mapPrefs.edit().putBoolean("tencent_map", true).apply()
                    syncMap(force = true)
                }.show()
        } else {
            tencentUnavailable = false
            syncMap(force = true)
        }
    }

    private fun removeMap() {
        preview?.let {
            if (mapResumed) it.pause()
            if (mapVisible) it.stop()
            frame.removeView(it.view)
            it.close()
        }
        preview = null
    }

    private fun chooseSpeed() {
        val current = PlaybackService.state.routeSpeedKmh
        val presets = TravelSpeed.entries
        val options = presets.map { it.description } + "自定义速度"
        AlertDialog.Builder(this).setTitle("行进速度").setItems(options.toTypedArray()) { _, index ->
            if (index < presets.size) {
                val value = presets[index].kmh.toInt().toString()
                if (current == null) speed.setText(value) else applyRouteSpeed(value)
            } else if (current != null) {
                val input = EditText(this).apply {
                    inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
                    setText(String.format(Locale.ROOT, "%.2f", current).trimEnd('0').trimEnd('.'))
                }
                val dialog = AlertDialog.Builder(this).setTitle("行进速度（km/h）").setView(input)
                    .setNegativeButton("取消", null).setPositiveButton("应用", null).create()
                dialog.setOnShowListener {
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        if (applyRouteSpeed(input.text.toString())) dialog.dismiss() else input.error = "速度范围为 0.1–350 km/h"
                    }
                }
                dialog.show()
            } else {
                speed.requestFocus()
                speed.selectAll()
                speed.post {
                    getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                        .showSoftInput(speed, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                }
            }
        }.show()
    }

    private fun applyRouteSpeed(value: String): Boolean {
        val kmh = TravelSpeed.parse(value) ?: return false
        if (PlaybackService.state.canPause) {
            runCatching { PlaybackService.changeSpeed(this, kmh) }
                .onSuccess { rememberSpeed(value) }
                .onFailure { message("无法调整当前速度，请重试") }
        }
        return true
    }

    private fun rememberSpeed(value: String) {
        playbackPrefs.edit().putString("recent_speed", value.trim()).apply()
    }

    private var mapVisible = false
    private var mapResumed = false

    override fun onResume() {
        super.onResume()
        mapResumed = true
        preview?.resume()
    }

    override fun onPause() {
        preview?.pause()
        mapResumed = false
        super.onPause()
    }

    override fun onLowMemory() {
        preview?.lowMemory()
        super.onLowMemory()
    }

    override fun onDestroy() {
        if (libraryUiDelegate.isInitialized()) libraryUi.close()
        removeMap()
        super.onDestroy()
    }

    private fun changeMode(toPath: Boolean) {
        if (active() || pathMode == toPath) return
        pathMode = toPath
        if (!pathMode && points.size > 1) {
            val first = points.first()
            points.clear()
            points.add(first)
            approximatePoints.retainAll(setOf(0))
        }
        wideMap = wideRouteView(pathMode, lastZoom)
        pickedName = null
        changed()
    }

    private fun showPointMenu() {
        if (active()) return message("请先停止模拟，再编辑点位")
        showMenu("点位与路线", listOf(
            "输入经纬度" to ::coordinateDialog,
            "撤销最后一个点" to {
                if (points.isNotEmpty()) {
                    approximatePoints.remove(points.lastIndex)
                    points.removeAt(points.lastIndex)
                    pickedName = null
                    changed()
                }
            },
            "清空全部点" to {
                if (points.isNotEmpty()) {
                    points.clear()
                    approximatePoints.clear()
                    pickedName = null
                    changed()
                }
            }
        ))
    }

    private fun showTools() {
        showMenu("工具与设置", buildList {
            add("悬浮控制" to ::openFloatingControls)
            add("本地路线库" to libraryUi::show)
            add("保存当前点位或路线" to ::saveDraft)
            if (PlaybackService.state.routeSpeedKmh != null) add("实时调速" to ::chooseSpeed)
            add("播放记录" to libraryUi::showHistory)
            add("定位诊断" to ::showDiagnostics)
            add("开发者选项" to {
                runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
                    .onFailure { startActivity(Intent(Settings.ACTION_SETTINGS)) }
            })
            add("重新加载底图" to ::retryMap)
        })
    }

    private fun saveDraft() {
        if (points.isEmpty()) return message("请先选定点位或路线")
        val kmh = if (pathMode && points.size > 1) TravelSpeed.parse(speed.text.toString()) else TravelSpeed.WALK.kmh
        if (kmh == null) return message("速度范围为 0.1–350 km/h")
        val name = pickedName?.trim()?.take(80)?.takeIf { it.isNotEmpty() } ?: if (points.size == 1) "常用点位" else "新路线"
        libraryUi.edit(SavedRoute(name, points.map { Waypoint(it) }, planned, kmh))
    }

    @Suppress("DEPRECATION")
    private fun openFloatingControls() {
        if (!active() && points.isEmpty()) return message("请先选一个摇杆起点")
        if (!Settings.canDrawOverlays(this)) {
            val settings = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.fromParts("package", packageName, null))
            runCatching { startActivityForResult(settings, OVERLAY_PERMISSION) }
                .onFailure { message("请在系统设置中允许「定位模拟」显示在其他应用上层") }
            return
        }
        if (active()) {
            runCatching { PlaybackService.showFloating(this) }
                .onFailure { message("无法打开悬浮窗，请重试") }
        } else {
            startPlayback(joystick = true)
        }
    }

    private fun showMenu(title: String, items: List<Pair<String, () -> Unit>>) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(12))
        }
        val menu = ScrollView(this).apply { addView(box) }
        val dialog = AlertDialog.Builder(this).setTitle(title).setView(menu).setNegativeButton("返回", null).create()
        items.forEach { (name, run) ->
            val entry = button(box, name) { dialog.dismiss(); run() }
            entry.gravity = Gravity.CENTER_VERTICAL or Gravity.START
            entry.setPadding(dp(15), 0, dp(15), 0)
        }
        dialog.show()
    }

    private fun showDiagnostics() {
        val info = PlaybackService.state
        val manager = getSystemService(LocationManager::class.java)
        val now = SystemClock.elapsedRealtime()
        val observations = readSystemLocations(manager, info, now)
        val result = when {
            info.point == null -> "本应用当前没有发布模拟位置。"
            observations.isNotEmpty() && observations.all { it.matchesCurrent } ->
                "系统定位通道均在更新当前模拟点。若地图同一时刻仍显示其它位置，差异出现在该地图的定位读取或刷新。"
            observations.any { it.matchesCurrent } -> "部分 Android 定位通道在更新模拟点，请结合回跳时的各通道记录判断。"
            else -> "当前系统读数未匹配到新发布的模拟点。请检查模拟服务、权限和系统定位。"
        }
        val details = listOf(info.label, "已发布通道 · ${info.channels.joinToString().ifEmpty { "无" }}",
            if (info.lastPublished > 0) "最近发布 · ${(now - info.lastPublished).coerceAtLeast(0) / 1000} 秒前" else "",
            if (info.recovered) "本次会话已由系统恢复" else "", *observations.map { it.text }.toTypedArray(), result)
            .filter { it.isNotEmpty() }.joinToString("\n\n")
        val journal = PlaybackDiagnostics(this)
        val marked = journal.marked
        val recent = journal.recent
        val instructions = "回跳时展开定位模拟通知，点「标记回跳」，然后到这里复制报告。通知不可用时，直接回来复制。"
        val latestMark = marked.lineSequence().last().ifEmpty { "还没有标记回跳" }
        AlertDialog.Builder(this).setTitle("定位诊断")
            .setMessage("$details\n\n$instructions\n\n$latestMark")
            .setNegativeButton("复制报告") { _, _ ->
                val report = listOf("定位模拟 ${BuildConfig.VERSION_NAME} · Android ${Build.VERSION.RELEASE}",
                    "当前读数\n$details", "上次回跳标记及之前的记录\n${marked.ifEmpty { "无" }}",
                    "最近模拟记录\n${recent.joinToString("\n").ifEmpty { "无" }}").joinToString("\n\n")
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("定位诊断", report))
                message("已复制定位诊断报告")
            }
            .setPositiveButton("关闭", null).setNeutralButton("刷新") { _, _ -> showDiagnostics() }.show()
    }

    private fun openAccuratePicker(hint: Point) {
        if (active()) return
        val index = points.lastIndex
        val holder = FrameLayout(this)
        val notice = label("点按地图替换所选点", 13).apply {
            setPadding(dp(16), dp(4), dp(16), dp(8))
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(notice)
            addView(holder, LinearLayout.LayoutParams(-1, dp((resources.configuration.screenHeightDp / 2).coerceIn(150, 310))))
        }
        val dialog = AlertDialog.Builder(this).setTitle("地图精确选点").setView(content)
            .setNegativeButton("取消", null).create()
        val picker = runCatching {
            GlobalMap(this, null, { status ->
                notice.showText(status.ifEmpty { "点按地图替换所选点" })
            }, { point ->
                dialog.dismiss()
                if (!active() && index in points.indices) {
                    points[index] = point
                    approximatePoints.remove(index)
                    pickedName = null
                    changed(point)
                }
            })
        }.getOrElse { message("精确选点底图未能启动，可输入经纬度"); return }
        val zoomLevel = if (index in approximatePoints) 15.0 else lastZoom.coerceIn(15.0, 18.0)
        picker.focus(hint, zoomLevel)
        picker.draw(points, planned)
        holder.addView(picker.view, FrameLayout.LayoutParams(-1, -1))
        val zoom = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        holder.addView(zoom, FrameLayout.LayoutParams(dp(50), -2, Gravity.TOP or Gravity.END))
        button(zoom, "+") { picker.zoomBy(1) }
        button(zoom, "−") { picker.zoomBy(-1) }
        dialog.setOnShowListener { picker.start(); picker.resume() }
        dialog.setOnDismissListener { picker.pause(); picker.stop(); picker.close() }
        dialog.show()
    }

    private fun surface(color: Int, corner: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(corner).toFloat()
    }

    private fun markPrimary(button: Button, selected: Boolean = true) {
        button.isSelected = selected
        button.setTextColor(if (selected) Color.WHITE else green)
        button.background = android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(0x2843aa8a),
            surface(if (selected) green else 0xffe2eee7.toInt(), 12), null)
    }

    private fun openUrl(url: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()
    private fun decimal(value: Double) = String.format(Locale.ROOT, "%.5f", value)
    private fun TextView.showText(value: String) {
        if (text.toString() != value) text = value
    }
    private fun label(text: String, size: Int, bold: Boolean = false) = TextView(this).apply {
        this.text = text
        textSize = size.toFloat()
        setTextColor(ink)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(5), 0, dp(5))
    }
    private fun row(target: LinearLayout) = LinearLayout(this).apply { isBaselineAligned = false }
        .also { target.addView(it) }
    private fun button(target: LinearLayout, title: String, click: () -> Unit): Button {
        val vertical = target.orientation == LinearLayout.VERTICAL
        return Button(this).apply {
            text = title
            isAllCaps = false
            setSingleLine(false)
            textSize = 14f
            setTextColor(green)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(7), dp(8), dp(7))
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(48)
            background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x34409b80), GradientDrawable().apply {
                    setColor(Color.WHITE)
                    cornerRadius = dp(10).toFloat()
                }, null)
            setOnClickListener { click() }
            target.addView(this, LinearLayout.LayoutParams(if (vertical) -1 else 0, -2, if (vertical) 0f else 1f)
                .apply { setMargins(dp(2), dp(3), dp(2), dp(3)) })
        }
    }
}
