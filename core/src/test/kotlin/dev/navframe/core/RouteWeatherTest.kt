package dev.navframe.core

import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneId

class RouteWeatherTest {
    // North along a meridian: 0.01 degrees of latitude is about 1112 m, so this is ~33 km in 40 min.
    private val route = RouteResult((0..300).map { GeoPoint(43.3712 + it * 0.001, -5.8437) }, emptyList(), 33_000, 2_400)
    private val departure = 1_765_440_000_000L // 2025-12-11T08:00:00Z

    @Test fun `samples skip the route ends, snap to the grid and follow travel time`() {
        val samples = weatherSamples(route, departure)
        assertEquals(3, samples.size)
        samples.forEach { sample ->
            assertEquals(0.0, Math.round(sample.point.latitude * 100) % 5.0, 0.0)
            assertEquals(-5.85, sample.point.longitude, 0.0)
        }
        assertNotEquals(snapToWeatherGrid(route.geometry.first()), samples.first().point.takeIf { samples.first().alongMeters < 1_000 })
        assertTrue(samples.first().alongMeters > 4_000)
        assertTrue(samples.last().alongMeters < route.geometry.size * 111.0 - 4_000)
        assertEquals((departure + 400_000).toDouble(), samples.first().etaEpochMs.toDouble(), 5_000.0)
        assertEquals((departure + 2_000_000).toDouble(), samples.last().etaEpochMs.toDouble(), 5_000.0)
    }

    @Test fun `short routes send nothing and long routes are capped`() {
        assertTrue(weatherSamples(route.copy(geometry = route.geometry.take(5)), departure).isEmpty())
        val long = RouteResult((0..4000).map { GeoPoint(40.0 + it * 0.001, -4.0) }, emptyList(), 444_000, 18_000)
        assertEquals(WEATHER_MAX_SAMPLES, weatherSamples(long, departure).size)
    }

    @Test fun `samples in one grid cell are sent once and imported traces assume a speed`() {
        val wiggle = RouteResult((0..20).map { GeoPoint(43.36, -5.84 + (it % 2) * 0.01) }, emptyList(), 0, 0, imported = true)
        val samples = weatherSamples(wiggle, departure)
        assertEquals(samples.size, samples.map { it.point }.toSet().size)
        assertTrue(samples.all { it.etaEpochMs > departure })
    }

    @Test fun `url carries rounded coordinates and only the hours the ride needs`() {
        val url = buildOpenMeteoUrl(weatherSamples(route, departure), departure)
        assertTrue(url.startsWith("https://api.open-meteo.com/v1/forecast?latitude="))
        assertTrue(Regex("latitude=([0-9.]+,?)+&").containsMatchIn(url))
        assertFalse(Regex("\\d\\.\\d{3}").containsMatchIn(url))
        assertTrue(url.contains("longitude=-5.85,-5.85,-5.85"))
        assertTrue(url.contains("forecast_hours=3"))
        assertTrue(url.contains("timeformat=unixtime"))
    }

    private val hourOne = departure / 1_000
    private fun forecast(times: List<Long>, codes: String, rain: String = "0,0", visibility: String = "20000,20000", temp: String = "12,12") = """
        {"latitude":43.4,"longitude":-5.85,"hourly":{"time":[${times.joinToString(",")}],"weather_code":[$codes],
        "precipitation":[$rain],"precipitation_probability":[90,90],"visibility":[$visibility],"wind_gusts_10m":[20,null],"temperature_2m":[$temp]}}
    """.trimIndent()

    @Test fun `parses one or many locations and tolerates missing values`() {
        val one = forecast(listOf(hourOne, hourOne + 3_600), "3,61", rain = "0,1.2")
        val parsed = parseOpenMeteoForecast(one, 1)
        assertEquals(2, parsed.single().size)
        assertNull(parsed.single()[1].gustsKmh)
        assertEquals(1.2, parsed.single()[1].precipitationMm!!, 0.0)
        assertEquals(2, parseOpenMeteoForecast("[$one,$one]", 2).size)
        assertThrows(WeatherForecastException::class.java) { parseOpenMeteoForecast("[$one]", 2) }
        assertThrows(WeatherForecastException::class.java) { parseOpenMeteoForecast("not json", 1) }
        assertThrows(WeatherForecastException::class.java) { parseOpenMeteoForecast("""{"error":true,"reason":"x"}""", 1) }
    }

    @Test fun `hazards follow WMO codes and motorcycle thresholds`() {
        fun hazards(code: Int? = 0, rain: Double = 0.0, probability: Int? = 90, visibility: Double? = 20_000.0, gusts: Double? = 10.0, temp: Double? = 12.0) =
            weatherHazards(HourlyWeather(0, code, rain, probability, visibility, gusts, temp))
        assertTrue(hazards().isEmpty())
        assertEquals(setOf(WeatherHazard.FOG), hazards(code = 45))
        assertEquals(setOf(WeatherHazard.FOG), hazards(visibility = 600.0))
        assertEquals(setOf(WeatherHazard.RAIN), hazards(code = 61))
        assertTrue(hazards(code = 61, probability = 20).isEmpty())
        assertEquals(setOf(WeatherHazard.HEAVY_RAIN), hazards(code = 63, rain = 5.0))
        assertTrue(WeatherHazard.STORM in hazards(code = 95, rain = 2.0))
        assertEquals(setOf(WeatherHazard.SNOW), hazards(code = 73, temp = 0.0))
        assertEquals(setOf(WeatherHazard.WIND), hazards(gusts = 70.0))
        assertEquals(setOf(WeatherHazard.COLD), hazards(temp = 2.0))
    }

    @Test fun `alerts report the first place and hour of each hazard and ignore hours outside the ride`() {
        val samples = weatherSamples(route, departure)
        val dry = forecast(listOf(hourOne, hourOne + 3_600), "0,0")
        val rainLater = forecast(listOf(hourOne, hourOne + 3_600), "0,63", rain = "0,1.5")
        val fogNow = forecast(listOf(hourOne, hourOne + 3_600), "45,0")
        val farFuture = forecast(listOf(hourOne + 10 * 3_600, hourOne + 11 * 3_600), "95,95")
        val forecasts = listOf(dry, rainLater, fogNow).map { parseOpenMeteoForecast(it, 1).single() }
        val alerts = routeWeatherAlerts(samples, forecasts, departure)
        assertEquals(listOf(WeatherHazard.FOG), alerts.map { it.hazard })
        assertEquals(samples[2].alongMeters, alerts.single().alongMeters, 0.0)
        val withLate = routeWeatherAlerts(samples.take(1), listOf(parseOpenMeteoForecast(farFuture, 1).single()), departure)
        assertTrue(withLate.isEmpty())

        val longer = samples.map { it.copy(etaEpochMs = departure + 5_400_000) }
        val rain = routeWeatherAlerts(longer, listOf(dry, rainLater, fogNow).map { parseOpenMeteoForecast(it, 1).single() }, departure)
        assertEquals(listOf(WeatherHazard.RAIN, WeatherHazard.FOG), rain.map { it.hazard })
        assertEquals(hourOne + 3_600, rain.first().epochSeconds)
    }

    @Test fun `summary is short Spanish text with km and local time`() {
        val zone = ZoneId.of("Europe/Madrid")
        assertEquals("Tiempo en la ruta: sin avisos de lluvia, niebla, viento ni frío.", routeWeatherSummary(emptyList(), departure, zone))
        val text = routeWeatherSummary(listOf(
            RouteWeatherAlert(WeatherHazard.RAIN, 12_400.0, hourOne + 3_600),
            RouteWeatherAlert(WeatherHazard.FOG, 300.0, hourOne),
        ), departure, zone)
        assertEquals("⚠ Tiempo en la ruta: lluvia hacia el km 12 (desde las 10:00) · niebla hacia el km 1 (ahora).", text)
    }
}
