package app.locationsimulator

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream

private const val MAX_GPX_BYTES = 4 * 1024 * 1024
private const val GPX_NAMESPACE = "http://www.topografix.com/GPX/1/1"

internal fun readGpx(input: InputStream): List<List<Point>> {
    val bounded = object : FilterInputStream(input) {
        private var bytes = 0
        private fun count(value: Int) { bytes += value; require(bytes <= MAX_GPX_BYTES) }
        override fun read(): Int = super.read().also { if (it >= 0) count(1) }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            super.read(buffer, offset, length).also { if (it > 0) count(it) }
    }
    val parser = Xml.newPullParser()
    parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
    parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
    parser.setInput(bounded, null)
    val sections = mutableListOf<List<Point>>()
    var root = false
    var track = false
    var segment: MutableList<Point>? = null
    var route: MutableList<Point>? = null
    var points = 0

    fun readPoint(): Point {
        require(++points <= MAX_TRACK_POINTS)
        return Point(requireNotNull(parser.getAttributeValue(null, "lat")).toDouble(),
            requireNotNull(parser.getAttributeValue(null, "lon")).toDouble())
    }

    fun add(section: List<Point>) {
        if (section.isNotEmpty()) sections += section
        require(sections.size <= 100)
    }

    while (true) {
        when (parser.nextToken()) {
            XmlPullParser.END_DOCUMENT -> break
            XmlPullParser.DOCDECL -> error("GPX 文件含有 DTD")
            XmlPullParser.START_TAG -> {
                require(parser.depth <= 64)
                when (parser.depth) {
                    1 -> { require(!root && parser.name == "gpx"); root = true }
                    2 -> when (parser.name) {
                        "trk" -> track = true
                        "rte" -> route = mutableListOf()
                        "wpt" -> add(listOf(readPoint()))
                    }
                    3 -> when {
                        track && parser.name == "trkseg" -> segment = mutableListOf()
                        route != null && parser.name == "rtept" -> route.add(readPoint())
                    }
                    4 -> if (segment != null && parser.name == "trkpt") segment.add(readPoint())
                }
            }
            XmlPullParser.END_TAG -> when (parser.depth) {
                2 -> when (parser.name) {
                    "trk" -> track = false
                    "rte" -> { route?.let(::add); route = null }
                }
                3 -> if (parser.name == "trkseg") { segment?.let(::add); segment = null }
            }
        }
    }
    require(root && sections.isNotEmpty())
    return sections
}

internal fun writeGpx(route: SavedRoute, output: OutputStream) {
    val xml = Xml.newSerializer()
    xml.setOutput(output, "UTF-8")
    xml.startDocument("UTF-8", true)
    xml.setPrefix("", GPX_NAMESPACE)
    xml.startTag(GPX_NAMESPACE, "gpx").attribute(null, "version", "1.1").attribute(null, "creator", "定位模拟")

    fun point(tag: String, point: Point) {
        xml.startTag(GPX_NAMESPACE, tag)
            .attribute(null, "lat", point.lat.toString()).attribute(null, "lon", point.lon.toString())
        if (tag == "wpt") xml.startTag(GPX_NAMESPACE, "name").text(route.name).endTag(GPX_NAMESPACE, "name")
        xml.endTag(GPX_NAMESPACE, tag)
    }

    val geometry = route.geometry
    if (geometry.size == 1) {
        point("wpt", geometry.single())
    } else {
        xml.startTag(GPX_NAMESPACE, "trk")
        xml.startTag(GPX_NAMESPACE, "name").text(route.name).endTag(GPX_NAMESPACE, "name")
        xml.startTag(GPX_NAMESPACE, "trkseg")
        geometry.forEach { point("trkpt", it) }
        xml.endTag(GPX_NAMESPACE, "trkseg").endTag(GPX_NAMESPACE, "trk")
    }
    xml.endTag(GPX_NAMESPACE, "gpx")
    xml.endDocument()
}
