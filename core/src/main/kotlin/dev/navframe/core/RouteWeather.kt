package dev.navframe.core

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.Strictness
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToLong

/**
 * Pre-ride weather check along a route. Only a few points leave the phone, each snapped to a
 * [WEATHER_GRID_DEGREES] grid (~5 km), never the exact origin or destination, and only in one
 * request when a route is prepared. Nothing is stored.
 */
const val WEATHER_GRID_DEGREES = 0.05
const val WEATHER_MAX_SAMPLES = 6
const val OPEN_METEO_ENDPOINT = "https://api.open-meteo.com/v1/forecast"
private const val SAMPLE_SPACING_METERS = 15_000.0
/** Imported traces have no travel time; assume a relaxed 50 km/h. */
private const val FALLBACK_SPEED_MPS = 13.9
private const val MAX_WEATHER_RESPONSE_CHARS = 512 * 1024
private val weatherJson = GsonBuilder().setStrictness(Strictness.STRICT).create()

/** A grid-snapped point on the route, how far along it lies and when the router expects the rider there. */
data class WeatherSample(val point: GeoPoint, val alongMeters: Double, val etaEpochMs: Long)

data class HourlyWeather(
    val epochSeconds: Long,
    val weatherCode: Int? = null,
    val precipitationMm: Double? = null,
    val precipitationProbability: Int? = null,
    val visibilityMeters: Double? = null,
    val gustsKmh: Double? = null,
    val temperatureC: Double? = null,
)

/** Ordered by how much they matter on a motorcycle. */
enum class WeatherHazard(val label: String) {
    STORM("tormenta"), SNOW("nieve o hielo"), HEAVY_RAIN("lluvia fuerte"), RAIN("lluvia"),
    FOG("niebla"), WIND("rachas fuertes"), COLD("frío, posible hielo"),
}

data class RouteWeatherAlert(val hazard: WeatherHazard, val alongMeters: Double, val epochSeconds: Long)

/**
 * Evenly spaced points that skip both ends of the route: one per ~15 km, at most
 * [maxSamples]. Points falling in the same grid cell are sent once.
 */
fun weatherSamples(route: RouteResult, departureEpochMs: Long, maxSamples: Int = WEATHER_MAX_SAMPLES): List<WeatherSample> {
    val points = route.geometry
    if (points.size < 2) return emptyList()
    val cumulative = DoubleArray(points.size)
    for (i in 1 until points.size) cumulative[i] = cumulative[i - 1] + earthDistance(points[i - 1], points[i])
    val total = cumulative.last()
    if (!total.isFinite() || total < 1_000) return emptyList()
    val durationSeconds = if (route.durationSeconds > 0) route.durationSeconds.toDouble() else total / FALLBACK_SPEED_MPS
    val count = ceil(total / SAMPLE_SPACING_METERS).toInt().coerceIn(1, maxSamples.coerceAtLeast(1))
    val samples = ArrayList<WeatherSample>(count)
    var segment = 1
    for (i in 0 until count) {
        val along = total * (i + 0.5) / count
        while (segment < points.lastIndex && cumulative[segment] < along) segment++
        val start = cumulative[segment - 1]; val length = cumulative[segment] - start
        val t = if (length > 0) ((along - start) / length).coerceIn(0.0, 1.0) else 0.0
        val a = points[segment - 1]; val b = points[segment]
        val point = snapToWeatherGrid(GeoPoint(a.latitude + (b.latitude - a.latitude) * t, a.longitude + (b.longitude - a.longitude) * t))
        if (samples.any { it.point == point }) continue
        samples += WeatherSample(point, along, departureEpochMs + (durationSeconds * 1_000 * along / total).roundToLong())
    }
    return samples
}

fun snapToWeatherGrid(point: GeoPoint): GeoPoint {
    fun snap(value: Double) = Math.round(Math.round(value / WEATHER_GRID_DEGREES) * WEATHER_GRID_DEGREES * 100) / 100.0
    return GeoPoint(snap(point.latitude), snap(point.longitude))
}

/** One GET for every sample; hourly values in UTC epoch seconds, only as many hours as the ride needs. */
fun buildOpenMeteoUrl(samples: List<WeatherSample>, nowEpochMs: Long, endpoint: String = OPEN_METEO_ENDPOINT): String {
    require(samples.isNotEmpty()) { "No weather samples" }
    fun coordinates(value: (GeoPoint) -> Double) = samples.joinToString(",") { "%.2f".format(Locale.ROOT, value(it.point)) }
    val lastEta = samples.maxOf { it.etaEpochMs }
    val hours = (ceil((lastEta - nowEpochMs) / 3_600_000.0).toInt() + 2).coerceIn(2, 48)
    return endpoint + "?latitude=" + coordinates { it.latitude } + "&longitude=" + coordinates { it.longitude } +
        "&hourly=weather_code,precipitation,precipitation_probability,visibility,wind_gusts_10m,temperature_2m" +
        "&timeformat=unixtime&timezone=GMT&past_hours=1&forecast_hours=$hours"
}

class WeatherForecastException(message: String) : IllegalArgumentException(message)

/** One hourly series per requested location, in request order. Errors omit response contents. */
fun parseOpenMeteoForecast(json: String, expectedLocations: Int): List<List<HourlyWeather>> {
    if (json.length > MAX_WEATHER_RESPONSE_CHARS) throw WeatherForecastException("Weather response too large")
    val root = try { weatherJson.fromJson(json, JsonElement::class.java) } catch (_: Exception) { null }
        ?: throw WeatherForecastException("Invalid weather response")
    val locations = when {
        root.isJsonArray -> root.asJsonArray.toList()
        root.isJsonObject -> listOf(root)
        else -> emptyList()
    }
    if (locations.size != expectedLocations) throw WeatherForecastException("Unexpected weather location count")
    return locations.map { location ->
        val hourly = (location as? JsonObject)?.get("hourly") as? JsonObject ?: throw WeatherForecastException("Weather response without hourly data")
        val times = hourly.get("time") as? JsonArray ?: throw WeatherForecastException("Weather response without times")
        fun series(name: String) = hourly.get(name) as? JsonArray
        val codes = series("weather_code"); val rain = series("precipitation"); val probability = series("precipitation_probability")
        val visibility = series("visibility"); val gusts = series("wind_gusts_10m"); val temperature = series("temperature_2m")
        times.mapIndexed { i, time ->
            HourlyWeather(
                epochSeconds = time.number()?.toLong() ?: throw WeatherForecastException("Invalid weather time"),
                weatherCode = codes.at(i)?.toInt(),
                precipitationMm = rain.at(i)?.toDouble(),
                precipitationProbability = probability.at(i)?.toInt(),
                visibilityMeters = visibility.at(i)?.toDouble(),
                gustsKmh = gusts.at(i)?.toDouble(),
                temperatureC = temperature.at(i)?.toDouble(),
            )
        }
    }
}
private fun JsonElement?.number(): Number? = this?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asNumber?.takeIf { it.toDouble().isFinite() }
private fun JsonArray?.at(index: Int): Number? = this?.takeIf { index < it.size() }?.get(index).number()

/** WMO weather codes plus thresholds that matter on two wheels. */
fun weatherHazards(hour: HourlyWeather): Set<WeatherHazard> {
    val code = hour.weatherCode
    val rainMm = hour.precipitationMm ?: 0.0
    val likely = (hour.precipitationProbability ?: 100) >= 50
    val result = mutableSetOf<WeatherHazard>()
    if (code != null && code in 95..99) result += WeatherHazard.STORM
    if (code != null && (code in 71..77 || code in 85..86 || code in listOf(56, 57, 66, 67))) result += WeatherHazard.SNOW
    val rainCode = code != null && (code in 51..67 || code in 80..82)
    if (rainMm >= 4.0 || (code != null && code in listOf(65, 82) && likely)) result += WeatherHazard.HEAVY_RAIN
    else if (rainMm >= 0.3 || (rainCode && likely)) result += WeatherHazard.RAIN
    if (code == 45 || code == 48 || hour.visibilityMeters?.let { it < 1_000 } == true) result += WeatherHazard.FOG
    if (hour.gustsKmh?.let { it >= 60 } == true) result += WeatherHazard.WIND
    if (hour.temperatureC?.let { it <= 3.0 } == true && WeatherHazard.SNOW !in result) result += WeatherHazard.COLD
    return result
}

/**
 * The first place along the route where each hazard shows up. Router times run long, so each
 * point is checked from a little after departure until half an hour after its expected passage.
 */
fun routeWeatherAlerts(samples: List<WeatherSample>, forecasts: List<List<HourlyWeather>>, departureEpochMs: Long): List<RouteWeatherAlert> {
    require(samples.size == forecasts.size) { "Forecast count mismatch" }
    val found = LinkedHashMap<WeatherHazard, RouteWeatherAlert>()
    samples.zip(forecasts).sortedBy { it.first.alongMeters }.forEach { (sample, hours) ->
        val from = departureEpochMs + (sample.etaEpochMs - departureEpochMs) * 2 / 5 - 1_800_000
        val to = sample.etaEpochMs + 1_800_000
        hours.filter { (it.epochSeconds + 3_600) * 1_000 > from && it.epochSeconds * 1_000 <= to }.sortedBy { it.epochSeconds }.forEach { hour ->
            weatherHazards(hour).forEach { hazard -> found.putIfAbsent(hazard, RouteWeatherAlert(hazard, sample.alongMeters, hour.epochSeconds)) }
        }
    }
    if (WeatherHazard.HEAVY_RAIN in found) found.remove(WeatherHazard.RAIN)
    return found.values.sortedBy { it.hazard.ordinal }
}

/** "⚠ Tiempo en la ruta: lluvia hacia el km 12 (desde las 11:00) · niebla hacia el km 5 (ahora)." 24-hour clock. */
fun routeWeatherSummary(alerts: List<RouteWeatherAlert>, nowEpochMs: Long, zone: ZoneId = ZoneId.systemDefault()): String {
    if (alerts.isEmpty()) return "Tiempo en la ruta: sin avisos de lluvia, niebla, viento ni frío."
    val items = alerts.joinToString(" · ") { alert ->
        val km = Math.round(alert.alongMeters / 1_000).coerceAtLeast(1)
        val time = if (alert.epochSeconds * 1_000 <= nowEpochMs) "ahora"
            else "desde las " + Instant.ofEpochSecond(alert.epochSeconds).atZone(zone).let { "%02d:%02d".format(it.hour, it.minute) }
        "${alert.hazard.label} hacia el km $km ($time)"
    }
    return "⚠ Tiempo en la ruta: $items."
}
