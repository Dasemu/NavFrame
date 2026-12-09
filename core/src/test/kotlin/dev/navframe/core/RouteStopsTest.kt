package dev.navframe.core

import org.junit.Assert.*
import org.junit.Test

class RouteStopsTest {
    private fun stop(n: Int) = RouteStop("S$n", GeoPoint(43.0 + n * 0.01, -5.0))
    private fun names(stops: RouteStops) = stops.items.map { it.name }

    @Test fun `add keeps order, ignores a repeated last stop and caps the list`() {
        var stops = RouteStops().add(stop(1)).add(stop(2)).add(stop(2))
        assertEquals(listOf("S1", "S2"), names(stops))
        repeat(20) { stops = stops.add(stop(it + 3)) }
        assertEquals(MAX_INTERMEDIATE_STOPS, stops.items.size)
    }

    @Test fun `remove and move stay inside the list`() {
        val stops = RouteStops().add(stop(1)).add(stop(2)).add(stop(3))
        assertEquals(listOf("S1", "S3"), names(stops.remove(1)))
        assertEquals(names(stops), names(stops.remove(7)))
        assertEquals(listOf("S2", "S1", "S3"), names(stops.move(1, -1)))
        assertEquals(listOf("S1", "S3", "S2"), names(stops.move(1, 1)))
        assertEquals(names(stops), names(stops.move(0, -1)))
        assertEquals(names(stops), names(stops.move(2, 1)))
        assertEquals(listOf(stop(1).position, stop(2).position, stop(3).position), stops.positions)
    }

    // North along a meridian: 0.01 degrees of latitude is about 1112 m.
    private val route = RouteResult((0..40).map { GeoPoint(43.0 + it * 0.001, -5.0) }, emptyList(), 4450, 300)
    private val first = GeoPoint(43.01, -5.0001)
    private val second = GeoPoint(43.03, -5.0)

    @Test fun `before progress starts every stop remains`() {
        assertEquals(listOf(first, second), remainingStops(route, listOf(first, second), 0.0))
    }

    @Test fun `a stop behind the progress is dropped and later ones are kept`() {
        assertEquals(listOf(second), remainingStops(route, listOf(first, second), 1_300.0))
        assertEquals(emptyList<GeoPoint>(), remainingStops(route, listOf(first, second), 3_400.0))
    }

    @Test fun `a stop skipped off route stays ahead of the frozen progress`() {
        // Progress froze 200 m before the first stop: the reroute must still pass through it.
        assertEquals(listOf(first, second), remainingStops(route, listOf(first, second), 900.0))
    }

    @Test fun `a stop next to the rider counts as reached`() {
        assertEquals(listOf(second), remainingStops(route, listOf(first, second), 900.0, GeoPoint(43.0101, -5.0001)))
    }

    @Test fun `stops are located in order when the route visits the same road twice`() {
        val there = (0..10).map { GeoPoint(43.0 + it * 0.001, -5.0) }
        val back = there.reversed().drop(1).map { GeoPoint(it.latitude, -5.0002) }
        val loop = RouteResult(there + back, emptyList(), 2200, 200)
        val outbound = GeoPoint(43.005, -5.0) // on the way out
        val inbound = GeoPoint(43.005, -5.0002) // on the way back, same latitude
        // Rider is on the way out past the first stop: the inbound stop is still ahead.
        assertEquals(listOf(inbound), remainingStops(loop, listOf(outbound, inbound), 600.0))
    }

    @Test fun `degenerate geometry keeps all stops`() {
        assertEquals(listOf(first), remainingStops(RouteResult(emptyList(), emptyList(), 0, 0), listOf(first), 0.0))
    }
}
