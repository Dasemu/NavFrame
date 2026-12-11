package dev.navframe.core

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime

class FuelStationsTest {
    // 2026-12-14 is a Monday.
    private fun at(day: Int, hour: Int, minute: Int = 0) = LocalDateTime.of(2026, 12, 14 + day, hour, minute)

    @Test fun `ministry schedule handles 24H, day ranges, split shifts and closed days`() {
        val always = parseMinistrySchedule("L-D: 24H")!!
        assertTrue(always.alwaysOpen)
        assertEquals(OpenState.OPEN to null, always.stateAt(at(6, 3)))

        val week = parseMinistrySchedule("L-V: 07:00-22:00; S: 08:00-14:00")!!
        assertEquals(OpenState.OPEN to 22 * 60, week.stateAt(at(0, 7)))
        assertEquals(OpenState.CLOSED to null, week.stateAt(at(0, 22)))
        assertEquals(OpenState.OPEN to 14 * 60, week.stateAt(at(5, 13, 59)))
        assertEquals(OpenState.CLOSED, week.stateAt(at(6, 10)).first)

        val split = parseMinistrySchedule("L-S: 07:00-14:00 y 16:00-21:30")!!
        assertEquals(OpenState.CLOSED, split.stateAt(at(2, 15)).first)
        assertEquals(OpenState.OPEN to (21 * 60 + 30), split.stateAt(at(2, 16)))
    }

    @Test fun `overnight opening spills into the next day`() {
        val night = parseMinistrySchedule("V-S: 18:00-02:00")!!
        assertEquals(OpenState.OPEN to 2 * 60, night.stateAt(at(4, 23)))
        assertEquals(OpenState.OPEN to 2 * 60, night.stateAt(at(5, 1)))
        assertEquals(OpenState.OPEN to 2 * 60, night.stateAt(at(6, 1)))
        assertEquals(OpenState.CLOSED, night.stateAt(at(6, 3)).first)
    }

    @Test fun `unknown schedule formats are not guessed`() {
        assertNull(parseMinistrySchedule(""))
        assertNull(parseMinistrySchedule("Consultar"))
        assertNull(parseMinistrySchedule("L-D: mañanas"))
        assertNull(parseOsmOpeningHours("Mo-Fr sunrise-sunset"))
        assertNull(parseOsmOpeningHours("by appointment"))
    }

    @Test fun `osm opening hours subset`() {
        assertTrue(parseOsmOpeningHours("24/7")!!.alwaysOpen)
        val hours = parseOsmOpeningHours("Mo-Fr 06:00-22:00; Sa,Su 08:00-14:00; PH off")!!
        assertEquals(OpenState.OPEN, hours.stateAt(at(1, 6)).first)
        assertEquals(OpenState.CLOSED, hours.stateAt(at(6, 15)).first)
        val sundayOff = parseOsmOpeningHours("Mo-Su 07:00-21:00; Su off")!!
        assertEquals(OpenState.CLOSED, sundayOff.stateAt(at(6, 10)).first)
        assertEquals(OpenState.OPEN, parseOsmOpeningHours("06:00-23:00")!!.stateAt(at(3, 22)).first)
    }

    private val ministryJson = """
        {"Fecha":"11/12/2026 4:02:10","ListaEESSPrecio":[
          {"C.P.":"33010","Dirección":"CALLE ASTURIAS, 5","Horario":"L-D: 24H","Latitud":"43,362917","Localidad":"OVIEDO","Longitud (WGS84)":"-5,849389","Margen":"D","Municipio":"Oviedo","PrecioProducto":"1,459","Provincia":"ASTURIAS","Rótulo":"PLENOIL","Tipo Venta":"P","IDEESS":"1001","IDMunicipio":"1","IDProvincia":"33","IDCCAA":"03"},
          {"Dirección":"CTRA N-634 KM 3","Horario":"L-V: 07:00-22:00","Latitud":"43,370000","Localidad":"OVIEDO","Longitud (WGS84)":"-5,840000","PrecioProducto":"1,599","Rótulo":"REPSOL","Tipo Venta":"P","IDEESS":"1002"},
          {"Dirección":"COOPERATIVA","Horario":"L-D: 24H","Latitud":"43,36","Longitud (WGS84)":"-5,85","PrecioProducto":"1,299","Rótulo":"COOP","Tipo Venta":"R","IDEESS":"1003"},
          {"Dirección":"SIN PRECIO","Horario":"L-D: 24H","Latitud":"43,36","Longitud (WGS84)":"-5,85","PrecioProducto":"","Rótulo":"BP","Tipo Venta":"P","IDEESS":"1004"},
          {"Dirección":"SIN COORDENADAS","Horario":"L-D: 24H","Latitud":"","Longitud (WGS84)":"","PrecioProducto":"1,4","Rótulo":"BP","Tipo Venta":"P","IDEESS":"1005"}
        ],"Nota":"...","ResultadoConsulta":"OK"}
    """.trimIndent()

    @Test fun `ministry parser keeps priced public stations with coordinates`() {
        val stations = parseMinistryStations(ministryJson)
        assertEquals(listOf("es/1001", "es/1002"), stations.map { it.id })
        val first = stations[0]
        assertEquals("Plenoil", first.name)
        assertEquals(1.459, first.price!!, 1e-9)
        assertEquals(43.362917, first.position.latitude, 1e-9)
        assertEquals(-5.849389, first.position.longitude, 1e-9)
        assertEquals("Calle Asturias, 5, Oviedo", first.address)
        assertTrue(first.lowCost)
        assertFalse(stations[1].lowCost)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `ministry error result is rejected`() {
        parseMinistryStations("""{"ListaEESSPrecio":[],"ResultadoConsulta":"ERROR"}""")
    }

    @Test fun `selection filters closed stations and sorts by price or distance`() {
        val stations = parseMinistryStations(ministryJson)
        val center = GeoPoint(43.3625, -5.8490)
        val saturday = at(5, 10)
        val openOnly = selectFuelStations(stations, center, 10_000.0, saturday, openOnly = true, sort = FuelSort.CHEAPEST)
        assertEquals(listOf("es/1001"), openOnly.map { it.station.id })
        val monday = at(0, 10)
        val cheapest = selectFuelStations(stations + stations[1].copy(id = "es/9", price = 1.30, position = GeoPoint(43.40, -5.85)), center, 10_000.0, monday, true, FuelSort.CHEAPEST)
        assertEquals(listOf("es/9", "es/1001", "es/1002"), cheapest.map { it.station.id })
        val nearest = selectFuelStations(stations, center, 10_000.0, monday, true, FuelSort.NEAREST)
        assertEquals("es/1001", nearest.first().station.id)
        assertTrue(selectFuelStations(stations, GeoPoint(40.4, -3.7), 10_000.0, monday, false, FuelSort.NEAREST).isEmpty())
    }

    @Test fun `unknown hours stay listed after open stations`() {
        val open = FuelStation("a", "A", GeoPoint(43.0, -5.0), price = 1.6, hours = "L-D: 24H", source = FuelSource.SPAIN)
        val unknown = FuelStation("b", "B", GeoPoint(43.0, -5.0), price = 1.2, hours = null, source = FuelSource.SPAIN)
        val result = selectFuelStations(listOf(unknown, open), GeoPoint(43.0, -5.0), 1_000.0, at(0, 12), true, FuelSort.CHEAPEST)
        assertEquals(listOf("a", "b"), result.map { it.station.id })
        assertEquals(OpenState.UNKNOWN, result[1].openState)
    }

    @Test fun `overpass parser reads nodes and ways and drops stations without the fuel`() {
        val json = """{"elements":[
            {"type":"node","id":1,"lat":48.85,"lon":2.35,"tags":{"amenity":"fuel","name":"Total","opening_hours":"24/7","addr:street":"Rue X","addr:housenumber":"3","addr:city":"Paris"}},
            {"type":"way","id":2,"center":{"lat":48.86,"lon":2.36},"tags":{"amenity":"fuel","brand":"Carrefour"}},
            {"type":"node","id":3,"lat":48.87,"lon":2.37,"tags":{"amenity":"fuel","fuel:octane_95":"no"}},
            {"type":"node","id":4,"lat":48.87,"lon":2.37,"tags":{"amenity":"fuel","access":"private"}}
        ]}"""
        val stations = parseOverpassFuelStations(json, FuelType.GASOLINE_95)
        assertEquals(listOf("osm/n/1", "osm/w/2"), stations.map { it.id })
        assertEquals("Rue X 3, Paris", stations[0].address)
        assertTrue(stations[0].schedule!!.alwaysOpen)
        assertTrue(stations[1].lowCost)
        assertNull(stations[1].price)
    }

    @Test fun `spain coverage and overpass query`() {
        assertTrue(FuelSource.SPAIN.covers(GeoPoint(43.36, -5.85)))
        assertTrue(FuelSource.SPAIN.covers(GeoPoint(28.1, -15.4)))
        assertFalse(FuelSource.SPAIN.covers(GeoPoint(48.85, 2.35)))
        assertTrue(FuelSource.FRANCE.covers(GeoPoint(48.85, 2.35)))
        assertTrue(FuelSource.GERMANY.covers(GeoPoint(52.52, 13.40)))
        assertTrue(FuelSource.AUSTRIA.covers(GeoPoint(48.21, 16.37)))
        assertFalse(FuelSource.OSM.covers(GeoPoint(0.3, 32.6)))
        assertEquals("[out:json][timeout:20];nwr[\"amenity\"=\"fuel\"](around:10000,43.36,-5.85);out center tags 200;", overpassFuelQuery(GeoPoint(43.36, -5.85), 10_000))
    }

    @Test fun `france records keep priced stations and 24h automats`() {
        val json = """{"total_count":2,"results":[
            {"id":"75001001","adresse":"12 RUE DE RIVOLI","cp":"75001","ville":"PARIS","geom":{"lon":2.35,"lat":48.86},"sp95_prix":null,"e10_prix":1.789,"gazole_prix":1.699,"horaires_automate_24_24":"Oui"},
            {"id":"75001002","adresse":"1 QUAI X","cp":"75001","ville":"PARIS","geom":{"lon":2.34,"lat":48.85},"gazole_prix":1.65,"horaires_automate_24_24":"Non"}
        ]}"""
        val petrol = parseFranceStations(json, FuelType.GASOLINE_95)
        assertEquals(listOf("fr/75001001"), petrol.map { it.id })
        assertEquals(1.789, petrol[0].price!!, 1e-9)
        assertEquals("12 rue de Rivoli", petrol[0].name)
        assertTrue(petrol[0].schedule!!.alwaysOpen)
        val diesel = parseFranceStations(json, FuelType.DIESEL)
        assertEquals(2, diesel.size)
        assertNull(diesel[1].schedule)
    }

    @Test fun `austria and germany report live open state`() {
        val austria = parseAustriaStations("""[
            {"id":123,"name":"Turmöl","location":{"address":"Hauptstraße 1","postalCode":"1010","city":"Wien","latitude":48.21,"longitude":16.37},"open":true,"prices":[{"fuelType":"SUP","amount":1.559}]},
            {"id":124,"name":"Leer","location":{"latitude":48.2,"longitude":16.3},"open":true,"prices":[]}
        ]""")
        assertEquals(listOf("at/123"), austria.map { it.id })
        assertEquals("Hauptstraße 1, 1010 Wien", austria[0].address)
        assertEquals(true, austria[0].openNow)
        val germany = parseTankerkoenigStations("""{"ok":true,"stations":[
            {"id":"a-1","name":"ARAL Station","brand":"ARAL","street":"Unter den Linden","houseNumber":"5","postCode":10117,"place":"Berlin","lat":52.51,"lng":13.39,"e5":1.799,"e10":1.739,"diesel":1.659,"isOpen":false},
            {"id":"a-2","name":"X","brand":"","lat":52.5,"lng":13.4,"e5":false,"diesel":1.6,"isOpen":true}
        ]}""", FuelType.GASOLINE_95)
        assertEquals(listOf("de/a-1"), germany.map { it.id })
        assertEquals("Aral".uppercase(), germany[0].name)
        assertEquals("Unter den Linden 5, 10117 Berlin", germany[0].address)
        val results = selectFuelStations(germany, GeoPoint(52.51, 13.39), 5_000.0, at(0, 12), openOnly = true, sort = FuelSort.CHEAPEST)
        assertTrue(results.isEmpty())
    }
}
