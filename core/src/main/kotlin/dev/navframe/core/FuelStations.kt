package dev.navframe.core

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.Reader
import java.io.StringReader
import java.time.DayOfWeek
import java.time.LocalDateTime
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Fuel types a rider can pick. Ministry ids/fields come from the Spanish fuel price REST service
 * (Listados/ProductosPetroliferos); OSM keys follow https://wiki.openstreetmap.org/wiki/Key:fuel.
 */
enum class FuelType(val labelSpanish: String, val ministryProductId: String, val osmKey: String) {
    GASOLINE_95("Gasolina 95", "1", "fuel:octane_95"),
    GASOLINE_98("Gasolina 98", "3", "fuel:octane_98"),
    DIESEL("Diésel", "4", "fuel:diesel"),
}

/**
 * Where a station list comes from. Official sources publish prices; [OSM] covers the rest of the
 * world without prices. [covers] is a rough bounding box: near borders a source may return nothing
 * and the finder then falls back to OSM.
 */
enum class FuelSource(val attribution: String, private val boxes: List<DoubleArray>) {
    SPAIN("Ministerio para la Transición Ecológica · geoportalgasolineras.es", listOf(doubleArrayOf(35.1, -9.5, 43.9, 4.6), doubleArrayOf(27.5, -18.3, 29.5, -13.3))),
    FRANCE("Ministère de l'Économie · prix-carburants.gouv.fr · Licence Ouverte 2.0", listOf(doubleArrayOf(41.3, -5.3, 51.2, 9.7))),
    AUSTRIA("E-Control Spritpreisrechner", listOf(doubleArrayOf(46.3, 9.5, 49.1, 17.2))),
    GERMANY("Tankerkönig · MTS-K · CC BY 4.0", listOf(doubleArrayOf(47.2, 5.8, 55.1, 15.1))),
    OSM("© OpenStreetMap contributors · ODbL", emptyList());

    val hasPrices: Boolean get() = this != OSM
    fun covers(point: GeoPoint): Boolean = boxes.any { point.latitude in it[0]..it[2] && point.longitude in it[1]..it[3] }
}

enum class FuelSort { CHEAPEST, NEAREST }

data class FuelStation(
    val id: String,
    val name: String,
    val position: GeoPoint,
    val address: String? = null,
    /** Euros per litre for the requested fuel; null when the source has no price (OSM). */
    val price: Double? = null,
    /** Raw schedule text exactly as the source gives it. */
    val hours: String? = null,
    val source: FuelSource,
    /** Open/closed as reported live by the source (Austria, Germany); wins over [hours]. */
    val openNow: Boolean? = null,
) {
    val schedule: WeeklySchedule? by lazy { hours?.let { if (source == FuelSource.SPAIN) parseMinistrySchedule(it) else parseOsmOpeningHours(it) } }
    val lowCost: Boolean get() = isLowCostBrand(name)
}

enum class OpenState { OPEN, CLOSED, UNKNOWN }

data class FuelStationResult(
    val station: FuelStation,
    val distanceMeters: Double,
    val openState: OpenState,
    /** Minute of the day (0..1439) when the current open interval ends; null for 24 h or unknown. */
    val closesAtMinute: Int? = null,
)

/**
 * Opening hours per weekday as [start, end) minute intervals. An end beyond 1440 spills into the
 * next day (overnight opening). A day with an empty list is closed.
 */
class WeeklySchedule(private val days: Map<DayOfWeek, List<IntRange>>) {
    val alwaysOpen: Boolean get() = DayOfWeek.entries.all { day -> days[day].orEmpty().any { it.first <= 0 && it.last >= MINUTES_PER_DAY } }

    /** Returns the open state and, when open, when the interval ends (minute of the day). */
    fun stateAt(time: LocalDateTime): Pair<OpenState, Int?> {
        if (alwaysOpen) return OpenState.OPEN to null
        val minute = time.hour * 60 + time.minute
        days[time.dayOfWeek].orEmpty().firstOrNull { minute >= it.first && minute < it.last }?.let { return OpenState.OPEN to (it.last % MINUTES_PER_DAY) }
        days[time.dayOfWeek.minus(1)].orEmpty().firstOrNull { it.last > MINUTES_PER_DAY && minute + MINUTES_PER_DAY < it.last }?.let { return OpenState.OPEN to (it.last - MINUTES_PER_DAY) }
        return OpenState.CLOSED to null
    }

    override fun equals(other: Any?) = other is WeeklySchedule && other.days == days
    override fun hashCode() = days.hashCode()
    override fun toString() = "WeeklySchedule($days)"

    companion object { const val MINUTES_PER_DAY = 1440 }
}

private val MINISTRY_DAYS = mapOf('L' to DayOfWeek.MONDAY, 'M' to DayOfWeek.TUESDAY, 'X' to DayOfWeek.WEDNESDAY, 'J' to DayOfWeek.THURSDAY, 'V' to DayOfWeek.FRIDAY, 'S' to DayOfWeek.SATURDAY, 'D' to DayOfWeek.SUNDAY)
private val OSM_DAYS = mapOf("mo" to DayOfWeek.MONDAY, "tu" to DayOfWeek.TUESDAY, "we" to DayOfWeek.WEDNESDAY, "th" to DayOfWeek.THURSDAY, "fr" to DayOfWeek.FRIDAY, "sa" to DayOfWeek.SATURDAY, "su" to DayOfWeek.SUNDAY)
private val TIME_RANGE = Regex("^(\\d{1,2})[:.h](\\d{2})\\s*-\\s*(\\d{1,2})[:.h](\\d{2})$")

private fun dayRange(first: DayOfWeek, last: DayOfWeek): List<DayOfWeek> {
    val result = mutableListOf(first)
    var day = first
    while (day != last) { day = day.plus(1); result += day }
    return result
}

private fun timeRange(text: String): IntRange? {
    val trimmed = text.trim().lowercase()
    if (trimmed == "24h" || trimmed == "24 h" || trimmed == "00:00-24:00" || trimmed == "00:00-00:00") return 0..WeeklySchedule.MINUTES_PER_DAY
    val match = TIME_RANGE.matchEntire(trimmed) ?: return null
    val (h1, m1, h2, m2) = match.destructured.toList().map { it.toInt() }
    if (h1 > 24 || h2 > 48 || m1 > 59 || m2 > 59) return null
    val start = h1 * 60 + m1
    var end = h2 * 60 + m2
    if (start >= WeeklySchedule.MINUTES_PER_DAY) return null
    if (end <= start) end += WeeklySchedule.MINUTES_PER_DAY
    return start..end
}

private fun timeRanges(text: String): List<IntRange>? {
    val parts = text.split(Regex("\\s+y\\s+|,|/")).map { it.trim() }.filter { it.isNotEmpty() }
    if (parts.isEmpty()) return null
    return parts.map { timeRange(it) ?: return null }
}

/**
 * Parses the Ministry "Horario" field, e.g. "L-D: 24H" or "L-V: 07:00-22:00; S: 08:00-14:00".
 * Days not mentioned are closed. Returns null for anything it does not fully understand, so an
 * unknown format is shown as "horario no disponible" instead of a wrong open/closed claim.
 */
fun parseMinistrySchedule(text: String): WeeklySchedule? {
    val rules = text.trim().split(';').map { it.trim() }.filter { it.isNotEmpty() }
    if (rules.isEmpty()) return null
    val days = mutableMapOf<DayOfWeek, MutableList<IntRange>>()
    for (rule in rules) {
        val colon = rule.indexOf(':')
        if (colon <= 0) return null
        val dayPart = rule.substring(0, colon).trim().uppercase()
        val ranges = timeRanges(rule.substring(colon + 1)) ?: return null
        val selected = dayPart.split(',').flatMap { token ->
            val bounds = token.trim().split('-').map { it.trim() }
            when (bounds.size) {
                1 -> listOf(MINISTRY_DAYS[bounds[0].singleOrNull()] ?: return null)
                2 -> dayRange(MINISTRY_DAYS[bounds[0].singleOrNull()] ?: return null, MINISTRY_DAYS[bounds[1].singleOrNull()] ?: return null)
                else -> return null
            }
        }
        selected.forEach { days.getOrPut(it) { mutableListOf() } += ranges }
    }
    return WeeklySchedule(days)
}

/**
 * Small subset of OSM opening_hours: "24/7", "Mo-Fr 07:00-22:00; Sa,Su 08:00-14:00", "Su off",
 * a bare "06:00-22:00" (every day). Public/school holiday rules are ignored; anything else → null.
 */
fun parseOsmOpeningHours(text: String): WeeklySchedule? {
    val value = text.trim()
    if (value.isEmpty()) return null
    if (value == "24/7") return WeeklySchedule(DayOfWeek.entries.associateWith { listOf(0..WeeklySchedule.MINUTES_PER_DAY) })
    val days = mutableMapOf<DayOfWeek, MutableList<IntRange>>()
    for (raw in value.split(';')) {
        val rule = raw.trim()
        if (rule.isEmpty()) continue
        if (rule.startsWith("PH") || rule.startsWith("SH")) continue
        val firstDigit = rule.indexOfFirst { it.isDigit() }
        val (dayPart, timePart) = when {
            rule.endsWith(" off", ignoreCase = true) || rule.endsWith(" closed", ignoreCase = true) -> rule.substringBeforeLast(' ') to "off"
            firstDigit == 0 -> "" to rule
            firstDigit > 0 -> rule.substring(0, firstDigit).trim() to rule.substring(firstDigit)
            else -> return null
        }
        val selected = if (dayPart.isEmpty()) DayOfWeek.entries else dayPart.split(',').flatMap { token ->
            val bounds = token.trim().lowercase().split('-').map { it.trim() }
            if (bounds.any { it.startsWith("ph") }) return@flatMap emptyList()
            when (bounds.size) {
                1 -> listOf(OSM_DAYS[bounds[0]] ?: return null)
                2 -> dayRange(OSM_DAYS[bounds[0]] ?: return null, OSM_DAYS[bounds[1]] ?: return null)
                else -> return null
            }
        }
        if (timePart == "off") { selected.forEach { days[it] = mutableListOf() }; continue }
        val ranges = if (timePart.trim() == "00:00-24:00") listOf(0..WeeklySchedule.MINUTES_PER_DAY) else timeRanges(timePart) ?: return null
        // OSM: a later rule for the same day replaces earlier ones.
        selected.forEach { days[it] = ranges.toMutableList() }
    }
    return if (days.isEmpty()) null else WeeklySchedule(days)
}

private val LOW_COST_BRANDS = listOf(
    "plenoil", "ballenoil", "petroprix", "easygas", "plenergy", "bonarea", "bon area", "alcampo", "carrefour", "eroski",
    "e.leclerc", "leclerc", "simply", "gasexpress", "esclatoil", "petrolprix", "low cost", "lowcost", "autonet", "fastfuel",
)

/** Brands that market themselves as unattended/hypermarket low-cost stations. Price sort is the real measure. */
fun isLowCostBrand(name: String): Boolean {
    val normalized = normalizePlaceSearch(name)
    return LOW_COST_BRANDS.any { normalized.contains(it) }
}

private fun decimal(text: String?): Double? = text?.trim()?.takeIf { it.isNotEmpty() }?.replace(',', '.')?.toDoubleOrNull()

private fun cleanText(value: String?, max: Int = 160): String? =
    value?.replace(Regex("[\\p{Cc}\\p{Cf}]+"), " ")?.replace(Regex("\\s+"), " ")?.trim()?.take(max)?.takeIf { it.isNotEmpty() }

private fun titleCase(value: String): String =
    if (value.any { it.isLowerCase() }) value else value.lowercase().split(' ').mapIndexed { index, word ->
        if (index > 0 && word in LOWERCASE_WORDS) word else word.replaceFirstChar { it.titlecase() }
    }.joinToString(" ")

private val LOWERCASE_WORDS = setOf("de", "del", "la", "las", "los", "el", "y", "en", "a", "rue", "du", "des", "le", "les", "et")

/**
 * Streams the Ministry response (`EstacionesTerrestres/FiltroProducto/{id}`; a few MB for all of
 * Spain) without building a tree. Only public-sale stations (Tipo Venta "P") with a price and valid
 * coordinates are kept: restricted ones serve only members.
 */
fun parseMinistryStations(reader: Reader, priceField: String = "PrecioProducto"): List<FuelStation> {
    val json = JsonReader(reader)
    val stations = mutableListOf<FuelStation>()
    var result: String? = null
    json.beginObject()
    while (json.hasNext()) {
        when (json.nextName()) {
            "ListaEESSPrecio" -> {
                json.beginArray()
                while (json.hasNext()) {
                    val fields = HashMap<String, String>(32)
                    json.beginObject()
                    while (json.hasNext()) {
                        val name = json.nextName()
                        if (json.peek() == JsonToken.STRING) fields[name] = json.nextString() else json.skipValue()
                    }
                    json.endObject()
                    ministryStation(fields, priceField)?.let(stations::add)
                    require(stations.size <= 30_000) { "Too many fuel stations" }
                }
                json.endArray()
            }
            "ResultadoConsulta" -> result = if (json.peek() == JsonToken.STRING) json.nextString() else { json.skipValue(); null }
            else -> json.skipValue()
        }
    }
    json.endObject()
    require(result == null || result.equals("OK", ignoreCase = true)) { "Fuel price service error: $result" }
    return stations
}

private fun ministryStation(fields: Map<String, String>, priceField: String): FuelStation? {
    if (fields["Tipo Venta"]?.trim()?.equals("P", ignoreCase = true) == false) return null
    val price = decimal(fields[priceField])?.takeIf { it > 0.1 && it < 10.0 } ?: return null
    val latitude = decimal(fields["Latitud"])?.takeIf { it in -90.0..90.0 } ?: return null
    val longitude = decimal(fields["Longitud (WGS84)"] ?: fields["Longitud"])?.takeIf { it in -180.0..180.0 } ?: return null
    if (latitude == 0.0 && longitude == 0.0) return null
    val id = cleanText(fields["IDEESS"], 20) ?: return null
    val brand = cleanText(fields["Rótulo"], 80)?.let(::titleCase) ?: "Gasolinera"
    val street = cleanText(fields["Dirección"], 120)?.let(::titleCase)
    val town = cleanText(fields["Localidad"] ?: fields["Municipio"], 60)?.let(::titleCase)
    return FuelStation("es/$id", brand, GeoPoint(latitude, longitude), listOfNotNull(street, town).joinToString(", ").ifEmpty { null }, price, cleanText(fields["Horario"], 200), FuelSource.SPAIN)
}

/** Overpass `out center tags` response for amenity=fuel. Stations that explicitly lack the fuel are dropped. */
fun parseOverpassFuelStations(json: String, fuel: FuelType): List<FuelStation> {
    val root = JsonParser.parseString(json).asJsonObject
    val elements = root.getAsJsonArray("elements") ?: return emptyList()
    return elements.mapNotNull { element ->
        val item = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
        val tags = item.getAsJsonObject("tags") ?: return@mapNotNull null
        fun tag(key: String) = tags.get(key)?.takeIf { it.isJsonPrimitive }?.asString
        if (tag(fuel.osmKey) == "no") return@mapNotNull null
        if (tag("access") in setOf("private", "no")) return@mapNotNull null
        val point = item.getAsJsonObject("center") ?: item
        val latitude = point.get("lat")?.asDouble?.takeIf { it in -90.0..90.0 } ?: return@mapNotNull null
        val longitude = point.get("lon")?.asDouble?.takeIf { it in -180.0..180.0 } ?: return@mapNotNull null
        val type = item.get("type")?.asString?.firstOrNull() ?: 'n'
        val id = item.get("id")?.asLong ?: return@mapNotNull null
        val name = cleanText(tag("name") ?: tag("brand") ?: tag("operator"), 80) ?: "Gasolinera"
        val address = listOfNotNull(cleanText(listOfNotNull(tag("addr:street"), tag("addr:housenumber")).joinToString(" "), 120), cleanText(tag("addr:city"), 60)).joinToString(", ").ifEmpty { null }
        FuelStation("osm/$type/$id", name, GeoPoint(latitude, longitude), address, null, cleanText(tag("opening_hours"), 200), FuelSource.OSM)
    }
}

fun overpassFuelQuery(center: GeoPoint, radiusMeters: Int): String =
    "[out:json][timeout:20];nwr[\"amenity\"=\"fuel\"](around:$radiusMeters,${center.latitude},${center.longitude});out center tags 200;"

private fun JsonObject.text(key: String): String? = get(key)?.takeIf { it.isJsonPrimitive }?.asString
private fun JsonObject.number(key: String): Double? = get(key)?.takeIf { it.isJsonPrimitive }?.let { value ->
    if (value.asJsonPrimitive.isNumber) value.asDouble else decimal(value.asString)
}
private fun validPrice(value: Double?) = value?.takeIf { it > 0.1 && it < 10.0 }

/**
 * France, Opendatasoft dataset prix-des-carburants-en-france-flux-instantane-v2 (`results` of the
 * records API). It has no brand, so the address is the name. "horaires_automate_24_24" = "Oui"
 * means the card pump serves around the clock; detailed hours are left unknown.
 */
fun parseFranceStations(json: String, fuel: FuelType): List<FuelStation> {
    val results = JsonParser.parseString(json).asJsonObject.getAsJsonArray("results") ?: return emptyList()
    val priceKeys = when (fuel) { FuelType.GASOLINE_95 -> listOf("sp95_prix", "e10_prix"); FuelType.GASOLINE_98 -> listOf("sp98_prix"); FuelType.DIESEL -> listOf("gazole_prix") }
    return results.mapNotNull { element ->
        val item = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
        val geom = item.getAsJsonObject("geom") ?: return@mapNotNull null
        val latitude = geom.number("lat")?.takeIf { it in -90.0..90.0 } ?: return@mapNotNull null
        val longitude = geom.number("lon")?.takeIf { it in -180.0..180.0 } ?: return@mapNotNull null
        val price = priceKeys.firstNotNullOfOrNull { validPrice(item.number(it)) } ?: return@mapNotNull null
        val id = item.text("id") ?: return@mapNotNull null
        val street = cleanText(item.text("adresse"), 120)?.let(::titleCase)
        val town = cleanText(listOfNotNull(item.text("cp"), item.text("ville")).joinToString(" "), 80)?.let(::titleCase)
        val always = item.text("horaires_automate_24_24")?.equals("Oui", ignoreCase = true) == true
        FuelStation("fr/$id", street ?: "Station", GeoPoint(latitude, longitude), town, price, if (always) "24/7" else null, FuelSource.FRANCE)
    }
}

/** Austria, E-Control `search/gas-stations/by-address` (a JSON array; open state is live). */
fun parseAustriaStations(json: String): List<FuelStation> {
    val root = JsonParser.parseString(json)
    if (!root.isJsonArray) return emptyList()
    return root.asJsonArray.mapNotNull { element ->
        val item = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
        val location = item.getAsJsonObject("location") ?: return@mapNotNull null
        val latitude = location.number("latitude")?.takeIf { it in -90.0..90.0 } ?: return@mapNotNull null
        val longitude = location.number("longitude")?.takeIf { it in -180.0..180.0 } ?: return@mapNotNull null
        val prices = item.getAsJsonArray("prices")
        val price = prices?.firstOrNull { it.isJsonObject }?.asJsonObject?.number("amount")?.let(::validPrice) ?: return@mapNotNull null
        val id = item.get("id")?.takeIf { it.isJsonPrimitive }?.asString ?: return@mapNotNull null
        val address = cleanText(listOfNotNull(location.text("address"), listOfNotNull(location.text("postalCode"), location.text("city")).joinToString(" ").ifEmpty { null }).joinToString(", "), 160)
        val open = item.get("open")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean
        FuelStation("at/$id", cleanText(item.text("name"), 80) ?: "Tankstelle", GeoPoint(latitude, longitude), address, price, null, FuelSource.AUSTRIA, open)
    }
}

/** Germany, Tankerkönig `list.php?type=all` (needs the rider's own free API key). */
fun parseTankerkoenigStations(json: String, fuel: FuelType): List<FuelStation> {
    val root = JsonParser.parseString(json).asJsonObject
    if (root.get("ok")?.asBoolean == false) throw IllegalArgumentException("Tankerkönig: " + (root.text("message") ?: "error"))
    val key = when (fuel) { FuelType.GASOLINE_95 -> "e5"; FuelType.GASOLINE_98 -> "e5"; FuelType.DIESEL -> "diesel" }
    return root.getAsJsonArray("stations")?.mapNotNull { element ->
        val item = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
        val latitude = item.number("lat")?.takeIf { it in -90.0..90.0 } ?: return@mapNotNull null
        val longitude = item.number("lng")?.takeIf { it in -180.0..180.0 } ?: return@mapNotNull null
        val price = item.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asDouble?.let(::validPrice) ?: return@mapNotNull null
        val id = item.text("id") ?: return@mapNotNull null
        val name = cleanText(item.text("brand")?.takeIf { it.isNotBlank() } ?: item.text("name"), 80) ?: "Tankstelle"
        val street = cleanText(listOfNotNull(item.text("street"), item.text("houseNumber")).joinToString(" "), 120)
        val town = cleanText(listOfNotNull(item.number("postCode")?.toLong()?.toString()?.padStart(5, '0') ?: item.text("postCode"), item.text("place")).joinToString(" "), 80)
        val open = item.get("isOpen")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean
        FuelStation("de/$id", name, GeoPoint(latitude, longitude), listOfNotNull(street, town).joinToString(", ").ifEmpty { null }, price, null, FuelSource.GERMANY, open)
    } ?: emptyList()
}

fun fuelDistanceMeters(a: GeoPoint, b: GeoPoint): Double {
    val radius = 6_371_000.0
    val dLat = Math.toRadians(b.latitude - a.latitude)
    val dLon = Math.toRadians(b.longitude - a.longitude)
    val h = sin(dLat / 2).let { it * it } + cos(Math.toRadians(a.latitude)) * cos(Math.toRadians(b.latitude)) * sin(dLon / 2).let { it * it }
    return 2 * radius * atan2(sqrt(h), sqrt(1 - h))
}

/**
 * Picks the stations to show: within [radiusMeters], optionally only those not known to be closed,
 * sorted by price (then distance) or by distance. Stations with unknown hours stay in the list,
 * after the open ones, so a missing schedule never hides the only nearby station.
 */
fun selectFuelStations(
    stations: List<FuelStation>,
    center: GeoPoint,
    radiusMeters: Double,
    now: LocalDateTime,
    openOnly: Boolean,
    sort: FuelSort,
    limit: Int = 40,
): List<FuelStationResult> {
    val nearby = stations.asSequence()
        .map { it to fuelDistanceMeters(center, it.position) }
        .filter { it.second <= radiusMeters }
        .map { (station, distance) ->
            val (state, closes) = station.openNow?.let { (if (it) OpenState.OPEN else OpenState.CLOSED) to null }
                ?: station.schedule?.stateAt(now) ?: (OpenState.UNKNOWN to null)
            FuelStationResult(station, distance, state, closes)
        }
        .filter { !openOnly || it.openState != OpenState.CLOSED }
        .distinctBy { it.station.id }
        .toList()
    val openRank = compareBy<FuelStationResult> { when (it.openState) { OpenState.OPEN -> 0; OpenState.UNKNOWN -> 1; OpenState.CLOSED -> 2 } }
    val comparator = when (sort) {
        FuelSort.CHEAPEST -> openRank.thenBy { it.station.price ?: Double.MAX_VALUE }.thenBy { if (it.station.lowCost) 0 else 1 }.thenBy { it.distanceMeters }
        FuelSort.NEAREST -> openRank.thenBy { it.distanceMeters }
    }
    return nearby.sortedWith(comparator).take(limit)
}

/** Convenience for tests and small payloads. */
fun parseMinistryStations(json: String): List<FuelStation> = parseMinistryStations(StringReader(json))
