package app.locationsimulator

internal enum class RepeatMode(val label: String) {
    ONCE("单次"), LOOP("循环"), ROUND_TRIP("往返")
}

internal data class RouteOptions(
    val mode: RepeatMode = RepeatMode.ONCE,
    val repeats: Int = 1,
    val restoreLocation: Boolean = false
) {
    init { require(repeats in 1..20) }

    val legs: Int get() = when (mode) {
        RepeatMode.ONCE -> 1
        RepeatMode.LOOP -> repeats
        RepeatMode.ROUND_TRIP -> repeats * 2
    }
}

internal data class RouteStop(val distance: Double, val seconds: Int)

internal data class RoutePosition(
    val leg: Int = 0,
    val distance: Double = 0.0,
    val nextStop: Int = 0,
    val dwellMillis: Double = 0.0,
    val paused: Boolean = false,
    val complete: Boolean = false
)

internal class RoutePlayback(
    private val route: Route,
    private val options: RouteOptions = RouteOptions(),
    private val stops: List<RouteStop> = emptyList(),
    var position: RoutePosition = RoutePosition()
) {
    val complete get() = position.complete
    val canPause get() = route.length > 0 && !complete
    val restoreLocation get() = options.restoreLocation
    val point get() = route.at(position.distance)
    val legCount get() = options.legs
    val stationary get() = route.length == 0.0
    private val backward get() = options.mode == RepeatMode.ROUND_TRIP && position.leg % 2 == 1
    val nextPoint: Point? get() = if (canPause && !position.paused && position.dwellMillis <= 0) {
        route.at(position.distance + if (backward) -2.0 else 2.0)
    } else null
    val percent: Int get() = if (stationary) 0 else {
        val legDistance = if (backward) route.length - position.distance else position.distance
        ((position.leg + legDistance / route.length) * 100 / legCount).toInt().coerceIn(0, 100)
    }

    fun advance(milliseconds: Long, metersPerSecond: Double) {
        if (!canPause || position.paused || metersPerSecond <= 0) return
        var remaining = milliseconds.coerceAtLeast(0).toDouble()
        while (remaining > 0 && !complete) {
            if (position.dwellMillis > 0) {
                val step = minOf(remaining, position.dwellMillis)
                position = position.copy(dwellMillis = position.dwellMillis - step)
                remaining -= step
                continue
            }
            val stopIndex = if (backward) stops.lastIndex - position.nextStop else position.nextStop
            val stop = stops.getOrNull(stopIndex)
            val target = stop?.distance ?: if (backward) 0.0 else route.length
            val travelMillis = kotlin.math.abs(target - position.distance) * 1000 / metersPerSecond
            if (travelMillis > remaining) {
                val moved = remaining * metersPerSecond / 1000
                position = position.copy(distance = position.distance + if (backward) -moved else moved)
                break
            }
            remaining -= travelMillis
            position = position.copy(distance = target)
            if (stop != null) {
                position = position.copy(nextStop = position.nextStop + 1, dwellMillis = stop.seconds * 1000.0)
            } else if (position.leg + 1 >= legCount) {
                position = position.copy(complete = true)
            } else if (options.mode == RepeatMode.ROUND_TRIP) {
                val revisitsEnd = stops.isNotEmpty() && (if (backward) stops.first() else stops.last()).distance == target
                position = RoutePosition(position.leg + 1, target, if (revisitsEnd) 1 else 0)
            } else {
                position = RoutePosition(position.leg + 1)
            }
        }
    }
}
