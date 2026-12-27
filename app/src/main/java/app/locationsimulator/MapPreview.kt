package app.locationsimulator

import android.os.Bundle
import android.view.View

internal interface MapPreview {
    val view: View
    fun start()
    fun resume()
    fun pause()
    fun stop()
    fun lowMemory()
    fun save(out: Bundle)
    fun close()
    fun zoomBy(delta: Int)
    fun focus(point: Point, zoom: Double? = null)
    fun draw(points: List<Point>, path: List<Point>)
    fun updateCurrent(point: Point?)
}

