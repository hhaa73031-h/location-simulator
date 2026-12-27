package app.locationsimulator

import android.content.Context
import android.graphics.Color
import android.os.Bundle
import com.tencent.tencentmap.mapsdk.maps.CameraUpdateFactory
import com.tencent.tencentmap.mapsdk.maps.TencentMap
import com.tencent.tencentmap.mapsdk.maps.TencentMapInitializer
import com.tencent.tencentmap.mapsdk.maps.TencentMapOptions
import com.tencent.tencentmap.mapsdk.maps.TextureMapView
import com.tencent.tencentmap.mapsdk.maps.model.CameraPosition
import com.tencent.tencentmap.mapsdk.maps.model.LatLng
import com.tencent.tencentmap.mapsdk.maps.model.Marker
import com.tencent.tencentmap.mapsdk.maps.model.MarkerOptions
import com.tencent.tencentmap.mapsdk.maps.model.PolylineOptions
import com.tencent.tencentmap.mapsdk.maps.utils.TencentMapUtils

internal class TencentMapPreview(
    context: Context,
    onStatus: (String?) -> Unit,
    onPick: (Point) -> Unit,
    onZoomIdle: (Double) -> Unit
) : MapPreview {
    override val view: TextureMapView
    private val map: TencentMap
    private var currentMarker: Marker? = null

    init {
        val app = context.applicationContext
        if (!sdkStarted) {
            TencentMapInitializer.setAgreePrivacy(app, true)
            TencentMapInitializer.start(app)
            sdkStarted = true
        }
        val options = TencentMapOptions().setForceHttps(true)
            .setOnAuthCallback(object : TencentMap.OnAuthResultCallback {
                override fun onAuthFail(code: Int, detail: String?) {
                    onStatus("腾讯地图鉴权失败（$code）")
                }
                override fun onAuthSuccess() = Unit
            })
            .setOnMapLoadedCallback { onStatus(null) }
        view = TextureMapView(context, options)
        try {
            map = checkNotNull(view.map)
            val frameReported = java.util.concurrent.atomic.AtomicBoolean()
            map.setOnMapFrameFinished(object : TencentMap.OnMapFrameFinishCallback {
                override fun onMapFrameStart() = Unit
                override fun onMapFrameFinished() {
                    if (frameReported.compareAndSet(false, true)) onStatus(null)
                }
            })
            // Tencent tap coordinates provide an approximate point until the WGS-84 picker is used.
            var lastTap = -500L
            fun requestPick(p: LatLng) {
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastTap < 350L) return
                val lon = ((p.longitude + 180) % 360 + 360) % 360 - 180
                if (p.latitude.isFinite() && lon.isFinite()) {
                    lastTap = now
                    onPick(Point(p.latitude.coerceIn(-90.0, 90.0), lon))
                }
            }
            map.setOnMapClickListener(::requestPick)
            map.setOnMapPoiClickListener { poi -> poi.position?.let(::requestPick) }
            map.setOnCameraChangeListener(object : TencentMap.OnCameraChangeListener {
                override fun onCameraChange(position: CameraPosition?) = Unit
                override fun onCameraChangeFinished(position: CameraPosition?) {
                    position?.zoom?.toDouble()?.let(onZoomIdle)
                }
            })
        } catch (failure: Throwable) {
            runCatching { view.onDestroy() }
            throw failure
        }
    }

    override fun start() = view.onStart()
    override fun resume() = view.onResume()
    override fun pause() = view.onPause()
    override fun stop() = view.onStop()
    override fun lowMemory() = Unit
    override fun save(out: Bundle) = Unit
    override fun close() = view.onDestroy()

    override fun zoomBy(delta: Int) {
        map.moveCamera(CameraUpdateFactory.zoomBy(delta.toFloat()))
    }

    override fun focus(point: Point, zoom: Double?) {
        project(listOf(point)).firstOrNull()?.let {
            map.moveCamera(CameraUpdateFactory.newLatLngZoom(it, zoom?.toFloat() ?: map.cameraPosition?.zoom?.coerceAtLeast(12f) ?: 12f))
        }
    }

    override fun draw(points: List<Point>, path: List<Point>) {
        map.clearAllOverlays()
        currentMarker = null
        mapRouteSegments(path.ifEmpty { points }).forEach { segment ->
            val line = project(segment)
            if (line.size > 1) {
                map.addPolyline(PolylineOptions().addAll(line).color(Color.rgb(18, 107, 88)).width(7f))
            }
        }
        project(points).forEachIndexed { index, point ->
            map.addMarker(MarkerOptions().position(point).title("路线点 ${index + 1}"))
        }
    }

    override fun updateCurrent(point: Point?) {
        val coordinate = point?.let { project(listOf(it)).firstOrNull() }
        if (coordinate == null) {
            currentMarker?.remove()
            currentMarker = null
        } else if (currentMarker == null) {
            currentMarker = map.addMarker(MarkerOptions().position(coordinate).title("模拟位置"))
        } else {
            currentMarker?.position = coordinate
        }
    }

    private fun project(points: List<Point>): List<LatLng> {
        if (points.isEmpty()) return emptyList()
        return runCatching {
            TencentMapUtils.convertCoordinates(points.map { LatLng(it.lat, it.lon) },
                TencentMapUtils.COORD_TYPE_GPS).orEmpty()
        }.getOrDefault(emptyList())
    }

    private companion object {
        var sdkStarted = false
    }
}
