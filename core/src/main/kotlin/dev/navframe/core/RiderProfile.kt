package dev.navframe.core

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlin.math.abs
import kotlin.math.min

/**
 * Router speed bands (km/h) that stand in for the road type: streets, urban roads, local roads,
 * main roads and fast roads. The router's own speed is used because it needs no extra request.
 */
object PaceBands {
    private val upperKmh = doubleArrayOf(20.0, 30.0, 45.0, 70.0)
    const val COUNT = 5
    fun of(kmh: Double): Int = upperKmh.indexOfFirst { kmh < it }.let { if (it < 0) COUNT - 1 else it }
}

enum class DayPart {
    NIGHT, MORNING_RUSH, DAY, EVENING_RUSH;
    companion object {
        fun of(hour: Int): DayPart = when (hour) {
            in 7..9 -> MORNING_RUSH
            in 10..16 -> DAY
            in 17..20 -> EVENING_RUSH
            else -> NIGHT
        }
    }
}

/** A finished trip that followed one calculated route without recalculation. */
data class TripRecord(
    val start: GeoPoint,
    val end: GeoPoint,
    val distanceMeters: Int,
    val routerSeconds: Int,
    val actualSeconds: Int,
    val dayPart: DayPart,
)

/** Personal travel time for one route: a multiplier per [PaceBands] band on the router's time. */
class RouteEstimate(factors: DoubleArray, val seconds: Int) {
    private val factors = factors.copyOf()
    init { require(factors.size == PaceBands.COUNT && factors.all { it.isFinite() && it > 0 } && seconds >= 0) }
    fun factor(band: Int): Double = factors[band]
    companion object { val NEUTRAL = RouteEstimate(DoubleArray(PaceBands.COUNT) { 1.0 }, 0) }
}

/**
 * What the rider's own riding says about the router's times, kept only on the phone: router
 * seconds and real seconds per day part and speed band, and the last trips for repeated routes.
 * No positions are kept other than the start and end of each recorded trip.
 */
class RiderProfile {
    private val expected = Array(DayPart.entries.size) { DoubleArray(PaceBands.COUNT) }
    private val actual = Array(DayPart.entries.size) { DoubleArray(PaceBands.COUNT) }
    private val trips = ArrayList<TripRecord>()

    val tripCount: Int get() = trips.size
    /** Router seconds of riding learned so far. */
    val learnedSeconds: Double get() = expected.sumOf { it.sum() }

    /** Add one trip's riding: router seconds and real seconds per band. */
    fun learn(dayPart: DayPart, routerSeconds: DoubleArray, actualSeconds: DoubleArray) {
        require(routerSeconds.size == PaceBands.COUNT && actualSeconds.size == PaceBands.COUNT)
        val e = expected[dayPart.ordinal]; val a = actual[dayPart.ordinal]
        for (band in 0 until PaceBands.COUNT) {
            val r = routerSeconds[band]; val s = actualSeconds[band]
            if (!r.isFinite() || !s.isFinite() || r < 0 || s < 0) continue
            e[band] += r; a[band] += s
            // Old riding fades once a cell holds enough: the newest hours always count.
            if (e[band] > MAX_CELL_SECONDS) { val k = MAX_CELL_SECONDS / e[band]; e[band] *= k; a[band] *= k }
        }
    }

    fun record(trip: TripRecord) {
        if (trip.routerSeconds <= 0 || trip.actualSeconds <= 0 || trip.distanceMeters <= 0) return
        trips += trip
        while (trips.size > MAX_TRIPS) trips.removeAt(0)
    }

    /** Multiplier on router time for a band at a day part, pulled towards broader data while it is thin. */
    fun factor(band: Int, dayPart: DayPart): Double {
        val totalE = expected.sumOf { it.sum() }; val totalA = actual.sumOf { it.sum() }
        val global = (totalA + PRIOR_SECONDS) / (totalE + PRIOR_SECONDS)
        val bandE = expected.sumOf { it[band] }; val bandA = actual.sumOf { it[band] }
        val bandRatio = (bandA + PRIOR_SECONDS * global) / (bandE + PRIOR_SECONDS)
        val cellE = expected[dayPart.ordinal][band]; val cellA = actual[dayPart.ordinal][band]
        return ((cellA + PRIOR_SECONDS * bandRatio) / (cellE + PRIOR_SECONDS)).coerceIn(MIN_FACTOR, MAX_FACTOR)
    }

    /** Personal estimate for [route] started at [dayPart], including earlier trips between the same places. */
    fun estimate(route: RouteResult, dayPart: DayPart): RouteEstimate {
        val factors = DoubleArray(PaceBands.COUNT) { factor(it, dayPart) }
        if (route.durationSeconds <= 0 || route.geometry.size < 2) return RouteEstimate(factors, route.durationSeconds.coerceAtLeast(0))
        var routerTimed = 0.0; var personalTimed = 0.0
        for (m in route.maneuvers) {
            if (m.durationSeconds <= 0 || m.distanceMeters <= 0) continue
            routerTimed += m.durationSeconds
            personalTimed += m.durationSeconds * factors[PaceBands.of(m.distanceMeters / m.durationSeconds.toDouble() * 3.6)]
        }
        val average = route.distanceMeters.takeIf { it > 0 }?.let { factors[PaceBands.of(it / route.durationSeconds.toDouble() * 3.6)] } ?: 1.0
        val modelRatio = if (routerTimed > 0) personalTimed / routerTimed else average
        val similar = trips.filter { trip ->
            earthDistance(trip.start, route.geometry.first()) <= SAME_PLACE_METERS &&
                earthDistance(trip.end, route.geometry.last()) <= SAME_PLACE_METERS &&
                abs(trip.distanceMeters - route.distanceMeters) <= route.distanceMeters * SAME_LENGTH_SHARE
        }
        var adjust = 1.0
        if (similar.isNotEmpty()) {
            val ratios = similar.map { it.actualSeconds.toDouble() / it.routerSeconds }.sorted()
            val median = ratios[ratios.size / 2].takeIf { ratios.size % 2 == 1 } ?: ((ratios[ratios.size / 2 - 1] + ratios[ratios.size / 2]) / 2)
            val weight = similar.size / (similar.size + 2.0)
            adjust = 1.0 + weight * ((median / modelRatio).coerceIn(MIN_FACTOR, MAX_FACTOR) - 1.0)
        }
        for (band in factors.indices) factors[band] = (factors[band] * adjust).coerceIn(MIN_FACTOR, MAX_FACTOR)
        return RouteEstimate(factors, (route.durationSeconds * modelRatio * adjust).toInt())
    }

    fun toJson(): String {
        val root = JsonObject()
        root.addProperty("version", 1)
        root.add("expected", JsonArray().apply { expected.forEach { row -> add(JsonArray().apply { row.forEach { add(it) } }) } })
        root.add("actual", JsonArray().apply { actual.forEach { row -> add(JsonArray().apply { row.forEach { add(it) } }) } })
        root.add("trips", JsonArray().apply {
            trips.forEach { t ->
                add(JsonObject().apply {
                    addProperty("startLat", t.start.latitude); addProperty("startLon", t.start.longitude)
                    addProperty("endLat", t.end.latitude); addProperty("endLon", t.end.longitude)
                    addProperty("meters", t.distanceMeters); addProperty("router", t.routerSeconds)
                    addProperty("actual", t.actualSeconds); addProperty("dayPart", t.dayPart.name)
                })
            }
        })
        return root.toString()
    }

    companion object {
        const val PRIOR_SECONDS = 600.0
        const val MAX_CELL_SECONDS = 4 * 3600.0
        const val MAX_TRIPS = 100
        const val SAME_PLACE_METERS = 400.0
        const val SAME_LENGTH_SHARE = 0.2
        const val MIN_FACTOR = 0.4
        const val MAX_FACTOR = 1.6

        /** A damaged or unknown file gives an empty profile rather than an error. */
        fun fromJson(json: String): RiderProfile {
            val profile = RiderProfile()
            try {
                val root = JsonParser.parseString(json).asJsonObject
                if (root.get("version")?.asInt != 1) return profile
                fun table(name: String, into: Array<DoubleArray>) {
                    val rows = root.getAsJsonArray(name)
                    for (p in 0 until min(rows.size(), into.size)) {
                        val row = rows[p].asJsonArray
                        for (b in 0 until min(row.size(), PaceBands.COUNT)) {
                            val v = row[b].asDouble
                            if (v.isFinite() && v >= 0) into[p][b] = min(v, MAX_CELL_SECONDS * MAX_FACTOR)
                        }
                    }
                }
                table("expected", profile.expected); table("actual", profile.actual)
                root.getAsJsonArray("trips")?.forEach { item ->
                    val t = item.asJsonObject
                    val start = GeoPoint(t["startLat"].asDouble, t["startLon"].asDouble)
                    val end = GeoPoint(t["endLat"].asDouble, t["endLon"].asDouble)
                    if (!validPoint(start) || !validPoint(end)) return@forEach
                    val dayPart = DayPart.entries.firstOrNull { it.name == t["dayPart"].asString } ?: return@forEach
                    profile.record(TripRecord(start, end, t["meters"].asInt, t["router"].asInt, t["actual"].asInt, dayPart))
                }
            } catch (_: RuntimeException) {
                return RiderProfile()
            }
            return profile
        }
    }
}
