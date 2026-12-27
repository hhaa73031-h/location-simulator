package app.locationsimulator

internal enum class TravelSpeed(val label: String, val kmh: Double) {
    WALK("步行", 5.0),
    RUN("跑步", 10.0),
    BICYCLE("骑行", 18.0),
    ELECTRIC_BIKE("电动车", 25.0),
    CAR("汽车", 60.0),
    HIGHWAY("高速", 100.0);

    val description: String get() = "$label · ${kmh.toInt()} km/h"

    companion object {
        fun parse(value: String): Double? {
            return value.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it in 0.1..350.0 }
        }
    }
}
