package dev.navframe.app

import dev.navframe.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class FuelStationFinderTest {
    @get:Rule val folder = TemporaryFolder()

    private val ministry = """{"ListaEESSPrecio":[{"Dirección":"CALLE A","Horario":"L-D: 24H","Latitud":"43,36","Longitud (WGS84)":"-5,85","PrecioProducto":"1,459","Rótulo":"PLENOIL","Tipo Venta":"P","IDEESS":"1"}],"ResultadoConsulta":"OK"}"""
    private val overpass = """{"elements":[{"type":"node","id":7,"lat":0.31,"lon":32.58,"tags":{"amenity":"fuel","name":"Shell"}}]}"""

    @Test fun `spain uses the ministry list and caches it for half an hour`() = runBlocking {
        val calls = mutableListOf<String>()
        var now = 1_000_000L
        val finder = FuelStationFinder(folder.root, fetch = { url, _ -> calls += url; ministry.toByteArray() }, clockMs = { now })
        val first = finder.find(GeoPoint(43.36, -5.85), FuelType.GASOLINE_95)
        assertEquals(FuelSource.SPAIN, first.source)
        assertEquals(listOf("es/1"), first.stations.map { it.id })
        assertTrue(calls.single().endsWith("/EstacionesTerrestres/FiltroProducto/1"))
        now += 10 * 60_000
        finder.find(GeoPoint(43.36, -5.85), FuelType.GASOLINE_95)
        assertEquals(1, calls.size)
    }

    @Test fun `falls back to the second ministry host and then to a stale list`() = runBlocking {
        var now = 1_000_000L
        var online = true
        val calls = mutableListOf<String>()
        val finder = FuelStationFinder(folder.root, ministryEndpoints = listOf("https://a.example", "https://b.example"), fetch = { url, _ ->
            calls += url
            if (!online || url.startsWith("https://a.example")) throw IOException("down") else ministry.toByteArray()
        }, clockMs = { now })
        assertEquals(FuelSource.SPAIN, finder.find(GeoPoint(43.36, -5.85), FuelType.DIESEL).source)
        assertEquals(2, calls.size)
        online = false; now += 2 * 3_600_000
        val stale = finder.find(GeoPoint(43.36, -5.85), FuelType.DIESEL)
        assertEquals(FuelSource.SPAIN, stale.source)
        assertTrue(stale.note!!.contains("hace 2 h"))
    }

    @Test fun `outside official coverage uses overpass without prices`() = runBlocking {
        val calls = mutableListOf<String>()
        val finder = FuelStationFinder(folder.root, fetch = { url, _ -> calls += url; overpass.toByteArray() })
        val result = finder.find(GeoPoint(0.31, 32.58), FuelType.GASOLINE_95)
        assertEquals(FuelSource.OSM, result.source)
        assertEquals("osm/n/7", result.stations.single().id)
        assertTrue(calls.single().startsWith(FuelStationFinder.OVERPASS_ENDPOINT + "?data="))
    }

    @Test fun `germany without a key asks for one and shows OSM stations`() = runBlocking {
        val calls = mutableListOf<String>()
        val finder = FuelStationFinder(folder.root, fetch = { url, _ -> calls += url; overpass.replace("0.31", "52.52").replace("32.58", "13.40").toByteArray() })
        val result = finder.find(GeoPoint(52.52, 13.40), FuelType.GASOLINE_95)
        assertEquals(FuelSource.OSM, result.source)
        assertTrue(result.note!!.contains("Tankerkönig"))
        assertTrue(calls.none { it.contains("tankerkoenig") })
    }

    @Test fun `germany with a key queries tankerkoenig`() = runBlocking {
        val calls = mutableListOf<String>()
        val body = """{"ok":true,"stations":[{"id":"x","brand":"JET","lat":52.52,"lng":13.40,"e5":1.75,"diesel":1.6,"isOpen":true}]}"""
        val finder = FuelStationFinder(folder.root, { "00000000-0000-0000-0000-000000000000" }, fetch = { url, _ -> calls += url; body.toByteArray() })
        val result = finder.find(GeoPoint(52.52, 13.40), FuelType.GASOLINE_95)
        assertEquals(FuelSource.GERMANY, result.source)
        assertEquals(1.75, result.stations.single().price!!, 1e-9)
        assertTrue(calls.single().startsWith(FuelStationFinder.TANKERKOENIG_ENDPOINT))
    }
}
