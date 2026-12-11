package dev.navframe.app

import dev.navframe.core.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder

data class FuelSearchResult(
    /** Stations near the search point (already trimmed to [FuelStationFinder.KEEP_RADIUS_METERS]). */
    val stations: List<FuelStation>,
    val source: FuelSource,
    /** Short note for the rider, e.g. that prices are from an older download. */
    val note: String? = null,
)

/**
 * Finds fuel stations around a point. Official price services are used where they exist and need
 * no account (Spain, France, Austria; Germany with the rider's own Tankerkönig key). Everywhere
 * else, or when those return nothing nearby or fail, Overpass gives OSM amenity=fuel (no prices).
 * Only called from an explicit rider action, never from map movement.
 */
class FuelStationFinder(
    private val cacheDir: File,
    private val tankerkoenigKey: () -> String? = { null },
    private val ministryEndpoints: List<String> = MINISTRY_ENDPOINTS,
    private val overpassEndpoint: String = OVERPASS_ENDPOINT,
    private val fetch: (url: String, maxBytes: Int) -> ByteArray = ::httpGet,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private data class Snapshot(val downloadedMs: Long, val stations: List<FuelStation>)
    private val memory = HashMap<FuelType, Snapshot>()
    private val gate = Mutex()

    suspend fun find(center: GeoPoint, fuel: FuelType): FuelSearchResult {
        val notes = mutableListOf<String>()
        val found = mutableListOf<FuelStation>()
        var source: FuelSource? = null
        for (official in FuelSource.entries.filter { it.hasPrices && it.covers(center) }) {
            if (official == FuelSource.GERMANY && tankerkoenigKey().isNullOrBlank()) { notes += "Alemania: añade tu clave gratuita de Tankerkönig en Ajustes para ver precios"; continue }
            try {
                val stations = official(official, center, fuel, notes).filter { fuelDistanceMeters(center, it.position) <= KEEP_RADIUS_METERS }
                if (stations.isNotEmpty()) { found += stations; if (source == null) source = official }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { notes += "Precios oficiales no disponibles ahora" }
        }
        if (found.isNotEmpty()) return FuelSearchResult(found, source!!, notes.distinct().joinToString(" · ").ifEmpty { null })
        val query = overpassFuelQuery(center, OVERPASS_RADIUS_METERS)
        val body = withContext(Dispatchers.IO) { fetch("$overpassEndpoint?data=" + encode(query), 4_000_000) }
        val stations = withContext(Dispatchers.Default) { parseOverpassFuelStations(body.toString(Charsets.UTF_8), fuel) }
        if (notes.isEmpty()) notes += "Sin precios en esta zona · ordenadas por distancia"
        return FuelSearchResult(stations, FuelSource.OSM, notes.distinct().joinToString(" · "))
    }

    private suspend fun official(source: FuelSource, center: GeoPoint, fuel: FuelType, notes: MutableList<String>): List<FuelStation> {
        val lat = center.latitude; val lon = center.longitude
        suspend fun get(url: String) = withContext(Dispatchers.IO) { fetch(url, 4_000_000).toString(Charsets.UTF_8) }
        return when (source) {
            FuelSource.SPAIN -> {
                val (snapshot, stale) = ministry(fuel)
                if (stale) notes += "Sin conexión con el Ministerio · precios de hace ${ageLabel(snapshot.downloadedMs)}"
                snapshot.stations
            }
            FuelSource.FRANCE -> {
                val where = "within_distance(geom, geom'POINT($lon $lat)', ${OFFICIAL_RADIUS_KM}km)"
                val json = get("$FRANCE_ENDPOINT?where=${encode(where)}&limit=100")
                withContext(Dispatchers.Default) { parseFranceStations(json, fuel) }
            }
            FuelSource.AUSTRIA -> {
                val type = if (fuel == FuelType.DIESEL) "DIE" else "SUP"
                if (fuel == FuelType.GASOLINE_98) notes += "Austria publica solo Super 95"
                val json = get("$AUSTRIA_ENDPOINT?latitude=$lat&longitude=$lon&fuelType=$type&includeClosed=true")
                withContext(Dispatchers.Default) { parseAustriaStations(json) }
            }
            FuelSource.GERMANY -> {
                if (fuel == FuelType.GASOLINE_98) notes += "Alemania publica Super E5 (95)"
                val json = get("$TANKERKOENIG_ENDPOINT?lat=$lat&lng=$lon&rad=$OFFICIAL_RADIUS_KM&sort=dist&type=all&apikey=${encode(tankerkoenigKey().orEmpty().trim())}")
                withContext(Dispatchers.Default) { parseTankerkoenigStations(json, fuel) }
            }
            FuelSource.OSM -> emptyList()
        }
    }

    /** Returns the snapshot and whether it is older than [FRESH_MS] because the download failed. */
    private suspend fun ministry(fuel: FuelType): Pair<Snapshot, Boolean> = gate.withLock {
        val now = clockMs()
        memory[fuel]?.takeIf { now - it.downloadedMs in 0 until FRESH_MS }?.let { return@withLock it to false }
        val file = File(cacheDir, "fuel/ministry-${fuel.ministryProductId}.json")
        if (file.isFile && now - file.lastModified() in 0 until FRESH_MS) {
            readFile(file)?.let { memory[fuel] = it; return@withLock it to false }
        }
        var failure: Exception? = null
        for (endpoint in ministryEndpoints) {
            try {
                val bytes = withContext(Dispatchers.IO) { fetch(endpoint.trimEnd('/') + "/EstacionesTerrestres/FiltroProducto/" + fuel.ministryProductId, 40_000_000) }
                val stations = withContext(Dispatchers.Default) { parseMinistryStations(bytes.inputStream().reader(Charsets.UTF_8)) }
                if (stations.isEmpty()) throw IOException("Empty fuel price list")
                withContext(Dispatchers.IO) {
                    file.parentFile?.mkdirs()
                    val staging = File(file.parentFile, file.name + ".tmp")
                    staging.writeBytes(bytes)
                    if (!staging.renameTo(file)) { file.delete(); staging.renameTo(file) }
                }
                return@withLock Snapshot(now, stations).also { memory[fuel] = it } to false
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { failure = error }
        }
        // A day-old price list still finds the stations and their hours; say how old it is.
        val stale = memory[fuel] ?: file.takeIf { it.isFile && now - it.lastModified() < STALE_LIMIT_MS }?.let { readFile(it) }
        if (stale != null && now - stale.downloadedMs < STALE_LIMIT_MS) return@withLock stale to true
        throw failure ?: IOException("No fuel price endpoint")
    }

    private suspend fun readFile(file: File): Snapshot? = withContext(Dispatchers.IO) {
        try { Snapshot(file.lastModified(), file.reader(Charsets.UTF_8).use { parseMinistryStations(it) }) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { file.delete(); null }
    }

    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")

    private fun ageLabel(downloadedMs: Long): String {
        val minutes = ((clockMs() - downloadedMs) / 60_000).coerceAtLeast(1)
        return if (minutes < 120) "$minutes min" else "${minutes / 60} h"
    }

    companion object {
        /** Current host first; the older sedeaplicaciones host still serves the same API. */
        val MINISTRY_ENDPOINTS = listOf(
            "https://energia.serviciosmin.gob.es/ServiciosRestCarburantes/PreciosCarburantes",
            "https://sedeaplicaciones.minetur.gob.es/ServiciosRESTCarburantes/PreciosCarburantes",
        )
        const val OVERPASS_ENDPOINT = "https://overpass-api.de/api/interpreter"
        const val FRANCE_ENDPOINT = "https://data.economie.gouv.fr/api/explore/v2.1/catalog/datasets/prix-des-carburants-en-france-flux-instantane-v2/records"
        const val AUSTRIA_ENDPOINT = "https://api.e-control.at/sprit/1.0/search/gas-stations/by-address"
        const val TANKERKOENIG_ENDPOINT = "https://creativecommons.tankerkoenig.de/json/list.php"
        const val OFFICIAL_RADIUS_KM = 20
        /** The Ministry updates prices every half hour. */
        const val FRESH_MS = 30 * 60_000L
        const val STALE_LIMIT_MS = 24 * 3_600_000L
        const val KEEP_RADIUS_METERS = 30_000.0
        const val OVERPASS_RADIUS_METERS = 25_000

        fun httpGet(url: String, maxBytes: Int): ByteArray {
            val http = URI(url).toURL().openConnection() as HttpURLConnection
            try {
                http.requestMethod = "GET"
                http.connectTimeout = 10_000; http.readTimeout = 30_000
                http.setRequestProperty("User-Agent", "NavFrame/${BuildConfig.VERSION_NAME} (Android navigation)")
                http.setRequestProperty("Accept", "application/json")
                val status = http.responseCode
                if (status != 200) throw IOException("HTTP $status")
                return http.inputStream.use { input ->
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(16_384)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (output.size() + count > maxBytes) throw IOException("Response too large")
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray()
                }
            } finally { http.disconnect() }
        }
    }
}
