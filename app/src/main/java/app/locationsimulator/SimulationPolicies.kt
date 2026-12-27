package app.locationsimulator

internal fun publishAcross(
    providers: List<String>, send: (String) -> Boolean, reset: (String) -> Unit
): List<String> =
    providers.filter { name ->
        send(name) || run {
            reset(name)
            send(name)
        }
    }

internal fun useTencentMap(
    mainland: Boolean, wide: Boolean, consent: Boolean, available: Boolean
): Boolean = mainland && !wide && consent && available

internal fun wideRouteView(pathMode: Boolean, zoom: Double): Boolean = pathMode && zoom <= 8.0

