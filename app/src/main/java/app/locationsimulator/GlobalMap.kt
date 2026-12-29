package app.locationsimulator

import android.app.ActivityManager
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory.*
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point as GeoPoint

internal class GlobalMap(
    context: Context,
    restored: Bundle?,
    private val onStatus: (String) -> Unit,
    private val onSelect: (Point) -> Unit,
    private val onZoomIdle: (Double) -> Unit = {}
) : MapPreview {
    companion object {
        fun supported(context: Context): Boolean =
            context.getSystemService(ActivityManager::class.java).deviceConfigurationInfo.reqGlEsVersion >= 0x30000

        private const val BASE_STYLE = "https://tiles.openfreemap.org/styles/liberty"
        private const val STOPS = "simulation-stops"
        private const val TRACK = "simulation-track"
        private const val CURRENT = "simulation-current"
        private val green = Color.rgb(18, 107, 88)
    }

    private var map: MapLibreMap? = null
    private var ready = false
    private var frameReadyReported = false
    private var destroyed = false
    private var revision = 0
    private var selected = emptyList<Point>()
    private var route = emptyList<Point>()
    private var current: Point? = null
    private var pendingFocus: Pair<Point, Double?>? = null
    override val view: MapView

    init {
        check(supported(context))
        MapLibre.getInstance(context.applicationContext)
        val options = MapLibreMapOptions.createFromAttributes(context)
            .textureMode(true)
            .camera(org.maplibre.android.camera.CameraPosition.Builder()
                .target(LatLng(31.2304, 121.4737)).zoom(12.0).build())
        view = MapView(context, options)
        view.onCreate(restored)
        view.addOnDidFailLoadingMapListener {
            if (!destroyed) {
                ready = false
                onStatus("底图加载失败，点此重试")
            }
        }
        view.addOnDidFinishRenderingMapListener { fully ->
            if (fully && ready && !destroyed && !frameReadyReported) {
                frameReadyReported = true
                onStatus("")
            }
        }
        view.getMapAsync { active ->
            if (!destroyed) {
                map = active
                pendingFocus?.let { (point, zoom) -> focus(point, zoom) }
                active.addOnCameraIdleListener { onZoomIdle(active.cameraPosition.zoom) }
                active.addOnMapClickListener { position ->
                    if (!ready || !position.latitude.isFinite() || !position.longitude.isFinite()) {
                        false
                    } else {
                        val longitude = ((position.longitude + 180) % 360 + 360) % 360 - 180
                        onSelect(Point(position.latitude.coerceIn(-90.0, 90.0), longitude))
                        true
                    }
                }
                reload()
            }
        }
    }

    fun reload() {
        if (destroyed) return
        ready = false
        frameReadyReported = false
        onStatus("正在加载全球底图…")
        val version = ++revision
        map?.setStyle(Style.Builder().fromUri(BASE_STYLE)) { style ->
            if (!destroyed && version == revision) {
                installOverlays(style)
                ready = true
                drawOverlays()
                drawCurrent()
            }
        }
    }

    override fun start() = view.onStart()
    override fun resume() = view.onResume()
    override fun pause() = view.onPause()
    override fun stop() = view.onStop()
    override fun lowMemory() = view.onLowMemory()
    override fun save(out: Bundle) = view.onSaveInstanceState(out)

    override fun close() {
        destroyed = true
        view.onDestroy()
    }

    override fun zoomBy(delta: Int) {
        map?.animateCamera(CameraUpdateFactory.zoomBy(delta.toDouble()))
    }

    override fun focus(point: Point, zoom: Double?) {
        pendingFocus = if (map == null) point to zoom else null
        map?.moveCamera(CameraUpdateFactory.newLatLngZoom(
            LatLng(point.lat.coerceIn(-85.05, 85.05), point.lon),
            zoom ?: (map?.cameraPosition?.zoom ?: 12.0).coerceAtLeast(11.0)))
    }

    override fun draw(points: List<Point>, path: List<Point>) {
        selected = points.toList()
        route = path.ifEmpty { selected }
        drawOverlays()
    }

    override fun updateCurrent(point: Point?) {
        current = point
        drawCurrent()
    }

    private fun installOverlays(style: Style) {
        style.addSource(GeoJsonSource(TRACK, FeatureCollection.fromFeatures(emptyList<Feature>())))
        style.addSource(GeoJsonSource(STOPS, FeatureCollection.fromFeatures(emptyList<Feature>())))
        style.addSource(GeoJsonSource(CURRENT, FeatureCollection.fromFeatures(emptyList<Feature>())))
        style.addLayer(LineLayer("track-outline", TRACK).withProperties(
            lineColor(Color.WHITE), lineWidth(8f), lineJoin(Property.LINE_JOIN_ROUND),
            lineCap(Property.LINE_CAP_ROUND)))
        style.addLayer(LineLayer("track-line", TRACK).withProperties(
            lineColor(green), lineWidth(4.5f), lineJoin(Property.LINE_JOIN_ROUND),
            lineCap(Property.LINE_CAP_ROUND)))
        style.addLayer(CircleLayer("stop-pin", STOPS).withProperties(
            circleColor(green), circleRadius(11f), circleStrokeWidth(2f), circleStrokeColor(Color.WHITE)))
        style.addLayer(SymbolLayer("stop-label", STOPS).withProperties(
            textField(Expression.get("step")), textSize(12f), textColor(Color.WHITE),
            textFont(arrayOf("Noto Sans Regular")), textAllowOverlap(true), textIgnorePlacement(true)))
        style.addLayer(CircleLayer("current-pin", CURRENT).withProperties(
            circleColor(Color.rgb(34, 110, 229)), circleRadius(7f),
            circleStrokeWidth(2f), circleStrokeColor(Color.WHITE)))
    }

    private fun drawOverlays() {
        val style = map?.style?.takeIf { ready } ?: return
        val flags = selected.mapIndexed { i, p ->
            Feature.fromGeometry(p.geo()).apply { addStringProperty("step", (i + 1).toString()) }
        }
        style.getSourceAs<GeoJsonSource>(STOPS)?.setGeoJson(FeatureCollection.fromFeatures(flags))
        val lines = mapRouteSegments(route).map { Feature.fromGeometry(LineString.fromLngLats(it.map(Point::geo))) }
        style.getSourceAs<GeoJsonSource>(TRACK)?.setGeoJson(FeatureCollection.fromFeatures(lines))
    }

    private fun drawCurrent() {
        val style = map?.style?.takeIf { ready } ?: return
        val marker = current?.let { listOf(Feature.fromGeometry(it.geo())) }.orEmpty()
        style.getSourceAs<GeoJsonSource>(CURRENT)?.setGeoJson(FeatureCollection.fromFeatures(marker))
    }
}

private fun Point.geo() = GeoPoint.fromLngLat(lon, lat)

