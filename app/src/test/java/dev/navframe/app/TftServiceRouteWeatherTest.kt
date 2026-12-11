package dev.navframe.app

import android.content.Context
import android.os.Looper
import dev.navframe.core.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class TftServiceRouteWeatherTest {
    /** A ~22 km followed trace: two samples, so one request with two rounded coordinates. */
    private val trace = ImportedRoute("Ride", RouteResult((0..200).map { GeoPoint(43.36 + it * 0.001, -5.85) }, emptyList(), 22_000, 0, imported = true), isTrack = true)
    private fun fog(hours: List<Long>) = """{"hourly":{"time":[${hours.joinToString(",")}],"weather_code":[45,45,45],"precipitation":[0,0,0],"precipitation_probability":[0,0,0],"visibility":[300,300,300],"wind_gusts_10m":[10,10,10],"temperature_2m":[9,9,9]}}"""

    @Test fun preparedRouteShowsWeatherWarningFromOneRoundedRequest() {
        val controller = Robolectric.buildService(TftService::class.java).create()
        val service = controller.get()
        val urls = mutableListOf<String>()
        service.weatherFetcher = { url ->
            urls += url
            val hour = System.currentTimeMillis() / 3_600_000 * 3_600
            val series = fog(listOf(hour - 3_600, hour, hour + 3_600))
            "[$series,$series]"
        }
        try {
            service.prepareImportedRoute(trace)
            // Parsing runs on Dispatchers.Default; the result comes back through the main looper.
            val deadline = System.nanoTime() + 5_000_000_000
            while (service.routeWeather.value?.startsWith("Consultando") == true && System.nanoTime() < deadline) {
                Thread.sleep(10); shadowOf(Looper.getMainLooper()).idle()
            }
            assertEquals(1, urls.size)
            assertTrue(urls.single().contains("latitude=43.40,43.50&longitude=-5.85,-5.85"))
            assertTrue(service.routeWeather.value!!.startsWith("⚠ Tiempo en la ruta: niebla hacia el km"))
            service.invalidateRoutePlan()
            assertNull(service.routeWeather.value)
        } finally { controller.destroy() }
    }

    @Test fun switchedOffOrFailingForecastNeverBlocksTheRoute() {
        val controller = Robolectric.buildService(TftService::class.java).create()
        val service = controller.get()
        var requests = 0
        service.weatherFetcher = { requests++; throw java.io.IOException("offline") }
        try {
            service.prepareImportedRoute(trace)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            assertEquals("Tiempo en la ruta: previsión no disponible.", service.routeWeather.value)
            assertTrue(service.hasPreparedRoute())
            service.getSharedPreferences("navigation_alerts", Context.MODE_PRIVATE).edit().putBoolean(TftService.ROUTE_WEATHER_KEY, false).commit()
            service.prepareImportedRoute(trace)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            assertEquals(1, requests)
            assertNull(service.routeWeather.value)
        } finally { controller.destroy() }
    }
}
