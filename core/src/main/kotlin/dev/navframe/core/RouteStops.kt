package dev.navframe.core

import kotlin.math.*

/** An intermediate stop chosen by the rider; the final destination is kept separately. */
data class RouteStop(val name: String, val position: GeoPoint)

/** Most intermediate stops in one route; origin and destination bring a request to 12 of 20 locations. */
const val MAX_INTERMEDIATE_STOPS = 10

/** Immutable ordered list of intermediate stops. Invalid operations return the list unchanged. */
data class RouteStops(val items: List<RouteStop> = emptyList()) {
    val isEmpty get() = items.isEmpty()
    val positions: List<GeoPoint> get() = items.map { it.position }
    /** Appends [stop] unless the list is full or it repeats the last stop (double tap, same point twice). */
    fun add(stop: RouteStop): RouteStops =
        if (items.size >= MAX_INTERMEDIATE_STOPS || items.lastOrNull()?.position == stop.position) this else RouteStops(items + stop)
    fun remove(index: Int): RouteStops = if (index in items.indices) RouteStops(items.filterIndexed { i, _ -> i != index }) else this
    /** Moves the stop at [index] by [delta] places (-1 up, +1 down), staying inside the list. */
    fun move(index: Int, delta: Int): RouteStops {
        val target = index + delta
        if (index !in items.indices || target !in items.indices || delta == 0) return this
        val moved = items.toMutableList().apply { add(target, removeAt(index)) }
        return RouteStops(moved)
    }
}

/** A stop within this distance of the rider, or of the progress point on the route, has been reached. */
const val STOP_REACHED_METERS = 60.0

/**
 * Intermediate [stops] still ahead after [progressMeters] along [route] (the route that was routed
 * through them, in order). A stop counts as reached when its projection onto the route lies at or
 * behind the progress, or when [position] is within [STOP_REACHED_METERS] of it. Stops are located
 * in order along the route so a road ridden twice cannot reorder them.
 */
fun remainingStops(route: RouteResult, stops: List<GeoPoint>, progressMeters: Double, position: GeoPoint? = null): List<GeoPoint> {
    val geometry = route.geometry
    if (geometry.size < 2) return stops
    val cumulative = DoubleArray(geometry.size)
    for (i in 1 until geometry.size) cumulative[i] = cumulative[i - 1] + haversine(geometry[i - 1], geometry[i])
    var previous = 0.0
    val located = stops.map { stop ->
        var best = previous
        var bestDistance = Double.POSITIVE_INFINITY
        for (i in 1 until geometry.size) {
            if (cumulative[i] < previous) continue
            val (distance, along) = project(stop, geometry[i - 1], geometry[i], cumulative[i - 1], cumulative[i])
            if (distance < bestDistance - 0.01 && along >= previous) { bestDistance = distance; best = along }
        }
        previous = best
        best
    }
    return stops.filterIndexed { i, stop ->
        located[i] > progressMeters + STOP_REACHED_METERS / 2 && (position == null || haversine(position, stop) > STOP_REACHED_METERS)
    }
}

private fun project(point: GeoPoint, a: GeoPoint, b: GeoPoint, alongA: Double, alongB: Double): Pair<Double, Double> {
    val scale = cos(Math.toRadians((a.latitude + b.latitude) / 2)).coerceAtLeast(0.000001)
    val dx = (b.longitude - a.longitude) * scale
    val dy = b.latitude - a.latitude
    val px = (point.longitude - a.longitude) * scale
    val py = point.latitude - a.latitude
    val norm = dx * dx + dy * dy
    val fraction = if (norm == 0.0) 0.0 else ((px * dx + py * dy) / norm).coerceIn(0.0, 1.0)
    val projected = GeoPoint(a.latitude + dy * fraction, a.longitude + (b.longitude - a.longitude) * fraction)
    return haversine(point, projected) to alongA + (alongB - alongA) * fraction
}

private fun haversine(a: GeoPoint, b: GeoPoint): Double {
    val lat1 = Math.toRadians(a.latitude); val lat2 = Math.toRadians(b.latitude)
    val dlat = lat2 - lat1; val dlon = Math.toRadians(b.longitude - a.longitude)
    val square = sin(dlat / 2).pow(2) + cos(lat1) * cos(lat2) * sin(dlon / 2).pow(2)
    return 6_371_000.0 * 2 * asin(sqrt(square.coerceIn(0.0, 1.0)))
}
