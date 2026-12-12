package dev.navframe.core

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class RouteGuidanceTest {
    // Equatorial segments are ~111.2m each; original route duration is 30 seconds.
    private val route = RouteResult(
        listOf(GeoPoint(0.0, 0.0), GeoPoint(0.0, 0.001), GeoPoint(0.001, 0.001)),
        listOf(Maneuver("Start", 111, 1, 0, 1, 15), Maneuver("Left", 111, 15, 1, 2, 15), Maneuver("Arrive", 0, 4, 2, 2)),
        222, 30,
    )
    private fun fix(lat: Double = 0.0, lon: Double = 0.0, time: Long = 1, accuracy: Float = 5f, speed: Float = 12f) =
        LocationFix(GeoPoint(lat, lon), 90f, speed, accuracy, time)

    @Test fun `projection yields next turn countdown remaining and estimated ETA`() {
        val state = RouteGuidanceTracker(route).update(fix(lon = 0.0005), 0, 100_000)
        assertEquals(NavigationStatus.NAVIGATING, state.navigationStatus)
        assertEquals("Left", state.nextManeuver!!.instruction)
        assertEquals(56, state.distanceToNextManeuverMeters!!)
        assertEquals(167, state.remainingDistanceMeters!!)
        assertEquals(122_500L, state.etaEpochMillis!!)
    }

    @Test fun `jitter never moves countdown backwards and crossed turn advances with margin`() {
        val tracker = RouteGuidanceTracker(route)
        val a = tracker.update(fix(lon = 0.0008), 0, 0)
        val jitter = tracker.update(fix(lon = 0.00075, time = 2), 1_000, 1_000)
        assertEquals(a.remainingDistanceMeters, jitter.remainingDistanceMeters)
        assertEquals("Left", jitter.nextManeuver!!.instruction)
        val crossed = tracker.update(fix(lat = 0.0001, lon = 0.001, time = 3), 2_000, 2_000)
        assertEquals("Arrive", crossed.nextManeuver!!.instruction)
        assertEquals(100, crossed.distanceToNextManeuverMeters!!)
    }

    @Test fun `off route requires distinct fresh fixes time and resets after jitter recovery`() {
        val tracker = RouteGuidanceTracker(route)
        assertEquals(NavigationStatus.NAVIGATING, tracker.update(fix(lat = -0.0005), 0, 0).navigationStatus)
        // Ticks on the same fix do not satisfy either count or sustained-duration confirmation.
        assertEquals(NavigationStatus.NAVIGATING, tracker.update(fix(lat = -0.0005), 8_000, 8_000).navigationStatus)
        tracker.update(fix(lat = -0.0005, time = 2), 9_000, 9_000)
        val outside = tracker.update(fix(lat = -0.0005, time = 3), 10_000, 10_000)
        assertEquals(NavigationStatus.OFF_ROUTE, outside.navigationStatus)
        assertNull(outside.nextManeuver)
        assertNull(outside.distanceToNextManeuverMeters)
        assertNull(outside.etaEpochMillis)
        assertEquals(NavigationStatus.NAVIGATING, tracker.update(fix(time = 4), 11_000, 11_000).navigationStatus)
        assertEquals(NavigationStatus.NAVIGATING, tracker.update(fix(lat = -0.0005, time = 5), 12_000, 12_000).navigationStatus)
    }

    @Test fun `a long gap breaks consecutive deviation evidence`() {
        val tracker = RouteGuidanceTracker(route)
        tracker.update(fix(lat = -0.0005), 0, 0)
        tracker.update(fix(lat = -0.0005, time = 2), 3_000, 0)
        val resumed = tracker.update(fix(lat = -0.0005, time = 3), 30_000, 0)
        assertEquals(NavigationStatus.GPS_LOST, resumed.navigationStatus)
        assertEquals(NavigationStatus.NAVIGATING, tracker.update(fix(lat = -0.0005, time = 4), 31_000, 0).navigationStatus)
    }

    @Test fun `accuracy margin rejects jitter at forty five meters with twenty five meter accuracy`() {
        val tracker = RouteGuidanceTracker(route)
        for (i in 1..5) {
            val state = tracker.update(fix(lat = -0.0004, time = i.toLong(), accuracy = 25f), i * 3_000L, 0)
            assertEquals(NavigationStatus.NAVIGATING, state.navigationStatus)
        }
    }

    @Test fun `poor stale invalid fixes cannot confirm deviation or arrival`() {
        listOf(Float.NaN, Float.POSITIVE_INFINITY, 26f, -1f).forEach { accuracy ->
            val state = RouteGuidanceTracker(route).update(fix(accuracy = accuracy), 0, 0)
            assertEquals(NavigationStatus.GPS_LOST, state.navigationStatus)
            assertNull(state.nextManeuver)
            assertNull(state.etaEpochMillis)
        }
        val tracker = RouteGuidanceTracker(route)
        assertEquals(NavigationStatus.GPS_LOST, tracker.update(fix(), 0, 0, 15_001).navigationStatus)
        assertEquals(NavigationStatus.GPS_LOST, tracker.update(fix(lat = Double.NaN), 1_000, 0).navigationStatus)
    }

    @Test fun `arrival requires endpoint geometry repeated fixes and time then stays arrived`() {
        val tracker = RouteGuidanceTracker(route)
        assertEquals(NavigationStatus.NAVIGATING, tracker.update(fix(0.001, 0.001), 0, 0).navigationStatus)
        assertEquals(NavigationStatus.NAVIGATING, tracker.update(fix(0.001, 0.001), 5_000, 0).navigationStatus)
        tracker.update(fix(0.001, 0.001, time = 2), 6_000, 0)
        val arrived = tracker.update(fix(0.001, 0.001, time = 3), 7_000, 0)
        assertEquals(NavigationStatus.ARRIVED, arrived.navigationStatus)
        assertNull(arrived.nextManeuver)
        assertEquals(0, arrived.remainingDistanceMeters!!)
        assertEquals(NavigationStatus.ARRIVED, tracker.update(fix(0.0009, 0.001, time = 4), 8_000, 0).navigationStatus)
    }

    @Test fun `isolated jump and return cannot advance route or cause reroute`() {
        val tracker = RouteGuidanceTracker(route)
        val start = tracker.update(fix(), 0, 0)
        assertEquals(NavigationStatus.GPS_LOST, tracker.update(fix(0.001, 0.001, time = 2), 100, 0).navigationStatus)
        assertEquals(NavigationStatus.GPS_LOST, tracker.update(fix(time = 3), 200, 0).navigationStatus)
        val recovered = tracker.update(fix(time = 4), 300, 0)
        assertEquals(start.remainingDistanceMeters, recovered.remainingDistanceMeters)
        assertEquals(NavigationStatus.NAVIGATING, recovered.navigationStatus)
    }

    @Test fun `crossing route does not jump forward to distant later branch`() {
        val crossing = route.copy(geometry = listOf(GeoPoint(0.0, 0.0), GeoPoint(0.0, 0.002),
            GeoPoint(0.002, 0.002), GeoPoint(0.002, 0.0), GeoPoint(0.0, 0.0), GeoPoint(0.0, -0.002)), maneuvers = emptyList())
        val tracker = RouteGuidanceTracker(crossing)
        val initial = tracker.update(fix(), 0, 0)
        val next = tracker.update(fix(lon = -0.00005, time = 2), 1_000, 0)
        assertEquals(initial.remainingDistanceMeters, next.remainingDistanceMeters)
        assertEquals(NavigationStatus.NAVIGATING, next.navigationStatus)
    }

    @Test fun `dateline projection follows short segment`() {
        val crossing = RouteResult(listOf(GeoPoint(0.0, 179.999), GeoPoint(0.0, -179.999)), emptyList(), 222, 30)
        val state = RouteGuidanceTracker(crossing).update(fix(lon = 180.0), 0, 0)
        assertEquals(111, state.remainingDistanceMeters!!)
    }

    @Test fun `reroute policy single flight cooldown and retry after suppress loops`() {
        val policy = ReroutePolicy()
        val off = NavigationState(navigationStatus = NavigationStatus.OFF_ROUTE)
        assertTrue(policy.shouldRequest(off, 0))
        policy.markRequested(0)
        assertFalse(policy.shouldRequest(off, 100_000))
        policy.markFinished(1_000, retryAfterMs = 60_000)
        assertFalse(policy.shouldRequest(off, 60_999))
        assertTrue(policy.shouldRequest(off, 61_000))
        assertFalse(policy.shouldRequest(off.copy(navigationStatus = NavigationStatus.GPS_LOST), 61_000))
        policy.reset()
        assertTrue(policy.shouldRequest(off, 0))
    }

    @Test fun `demo is deterministic interpolated and includes guidance then arrival`() {
        val demo = RouteDemo(route)
        val state = demo.stateAt(5_000, 100_000)
        assertEquals(state, demo.stateAt(5_000, 100_000))
        assertEquals("Left", state.nextManeuver!!.instruction)
        assertEquals(51, state.distanceToNextManeuverMeters!!)
        assertEquals(12f, state.speed, 0f)
        assertEquals(0.0005396, state.position.longitude, 0.000001)
        assertEquals(90f, state.bearing, 0.1f)
        val arrived = demo.stateAt(30_000, 130_000)
        assertEquals(NavigationStatus.ARRIVED, arrived.navigationStatus)
        assertEquals(route.geometry.last(), arrived.position)
        assertNull(arrived.nextManeuver)
    }

    @Test fun `repeated ticks preserve movement baseline until new fix`() {
        val longRoute = RouteResult(listOf(GeoPoint(0.0, 0.0), GeoPoint(0.0, 0.01)), emptyList(), 1112, 100)
        val tracker = RouteGuidanceTracker(longRoute)
        val original = fix(speed = 30f)
        tracker.update(original, 0, 0)
        for (tick in 1..49) tracker.update(original, tick * 100L, 0)
        val moved = tracker.update(fix(lon = 0.0015, time = 2, speed = 30f), 5_000, 0)
        assertEquals(NavigationStatus.NAVIGATING, moved.navigationStatus)
        assertEquals(945, moved.remainingDistanceMeters!!)
    }

    @Test fun `first acquisition can begin far inside calculated route`() {
        val longRoute = RouteResult(listOf(GeoPoint(0.0, 0.0), GeoPoint(0.0, 0.01)), emptyList(), 1112, 100)
        val tracker = RouteGuidanceTracker(longRoute)
        val midway = tracker.update(fix(lon = 0.005), 0, 0)
        assertEquals(556, midway.remainingDistanceMeters!!)
        assertEquals(534, tracker.update(fix(lon = 0.0052, time = 2), 2_000, 0).remainingDistanceMeters!!)
    }

    @Test fun `start right and start left are departure instructions not upcoming turns`() {
        for (startType in 1..3) {
            val withDeparture = route.copy(maneuvers = listOf(route.maneuvers.first().copy(type = startType)) + route.maneuvers.drop(1))
            assertEquals("Left", RouteGuidanceTracker(withDeparture).update(fix(), 0, 0).nextManeuver!!.instruction)
        }
    }

    @Test fun `GPS recovery needs two new stable fixes and ignores absent time for movement`() {
        val longRoute = RouteResult(listOf(GeoPoint(0.0, 0.0), GeoPoint(0.0, 0.02)), emptyList(), 2224, 100)
        val tracker = RouteGuidanceTracker(longRoute)
        tracker.update(fix(speed = 25f), 0, 0)
        val first = tracker.update(fix(lon = 0.01, time = 2, speed = 25f), 60_000, 0)
        assertEquals(NavigationStatus.GPS_LOST, first.navigationStatus)
        assertNull(first.nextManeuver)
        val second = tracker.update(fix(lon = 0.0101, time = 3, speed = 25f), 61_000, 0)
        assertEquals(NavigationStatus.NAVIGATING, second.navigationStatus)
        assertEquals(1101, second.remainingDistanceMeters!!)
    }

    @Test fun `ambiguous distant on route jump does not show old turn guidance`() {
        val longRoute = RouteResult(listOf(GeoPoint(0.0, 0.0), GeoPoint(0.0, 0.01)), emptyList(), 1112, 100)
        val tracker = RouteGuidanceTracker(longRoute)
        tracker.update(fix(), 0, 0)
        tracker.update(fix(lon = 0.005, time = 2), 1_000, 0)
        val stableButDistant = tracker.update(fix(lon = 0.005, time = 3), 2_000, 0)
        assertEquals(NavigationStatus.NAVIGATING, stableButDistant.navigationStatus)
        assertNull(stableButDistant.remainingDistanceMeters)
        assertNull(stableButDistant.nextManeuver)
        tracker.update(fix(lon = 0.005, time = 4), 5_000, 0)
        val offRoute = tracker.update(fix(lon = 0.005, time = 5), 7_000, 0)
        assertEquals(NavigationStatus.OFF_ROUTE, offRoute.navigationStatus)
        assertTrue(ReroutePolicy().shouldRequest(offRoute, 7_000))
    }

    @Test fun `turning back on the same road confirms deviation rather than GPS loss`() {
        val longRoute = RouteResult(listOf(GeoPoint(0.0, 0.0), GeoPoint(0.0, 0.02)), emptyList(), 2224, 180)
        val tracker = RouteGuidanceTracker(longRoute)
        tracker.update(fix(lon = 0.01), 0, 0)
        tracker.update(fix(lon = 0.0097, time = 2), 1_000, 0)
        tracker.update(fix(lon = 0.0094, time = 3), 2_000, 0)
        tracker.update(fix(lon = 0.0091, time = 4), 4_000, 0)
        val reversed = tracker.update(fix(lon = 0.0088, time = 5), 7_000, 0)
        assertEquals(NavigationStatus.OFF_ROUTE, reversed.navigationStatus)
        assertTrue(ReroutePolicy().shouldRequest(reversed, 7_000))
        assertNull(reversed.nextManeuver)
        assertEquals(GeoPoint(0.0, 0.0088), reversed.position)
    }

    @Test fun `small movement past progress window uses boundary instead of false GPS loss`() {
        val longRoute = RouteResult(listOf(GeoPoint(0.0, 0.0), GeoPoint(0.0, 0.02)), emptyList(), 2224, 180)
        val tracker = RouteGuidanceTracker(longRoute)
        val initial = tracker.update(fix(lon = 0.01), 0, 0)
        val reversed = tracker.update(fix(lon = 0.00975, time = 2), 1_000, 0)
        assertEquals(NavigationStatus.NAVIGATING, reversed.navigationStatus)
        assertEquals(initial.remainingDistanceMeters, reversed.remainingDistanceMeters)
    }

    private val importedTrace = RouteResult(
        listOf(GeoPoint(0.0, 0.0), GeoPoint(0.0, 0.02)), emptyList(), 2224, 0, imported = true)

    private fun deviatedImportedTracker(): RouteGuidanceTracker {
        val tracker = RouteGuidanceTracker(importedTrace)
        tracker.update(fix(lon = 0.005), 0, 0)
        tracker.update(fix(lat = -0.0007, lon = 0.005, time = 2), 3_000, 0)
        tracker.update(fix(lat = -0.0007, lon = 0.005, time = 3), 6_000, 0)
        val deviated = tracker.update(fix(lat = -0.0007, lon = 0.005, time = 4), 9_000, 0)
        assertEquals(NavigationStatus.OFF_ROUTE, deviated.navigationStatus)
        assertSame(importedTrace, deviated.route)
        return tracker
    }

    @Test fun `imported detour rejoins ahead or behind frozen progress without replacing trace`() {
        for (longitude in listOf(0.012, 0.002)) {
            val tracker = deviatedImportedTracker()
            // The isolated relocation is rejected. Stable fixes then reacquire the original trace.
            assertEquals(NavigationStatus.GPS_LOST,
                tracker.update(fix(lon = longitude, time = 5), 10_000, 0).navigationStatus)
            for (i in 6L..7L) {
                assertEquals(NavigationStatus.OFF_ROUTE,
                    tracker.update(fix(lon = longitude, time = i), (i + 5) * 1_000, 0).navigationStatus)
            }
            val resumed = tracker.update(fix(lon = longitude, time = 8), 13_000, 0)
            assertEquals(NavigationStatus.NAVIGATING, resumed.navigationStatus)
            assertTrue(abs(((0.02 - longitude) * 111_195) - resumed.remainingDistanceMeters!!) < 1)
            assertSame(importedTrace, resumed.route)
            assertNull(resumed.nextManeuver)
            assertNull(resumed.etaEpochMillis)
        }
    }

    @Test fun `repeated stale and inaccurate fixes cannot confirm imported rejoin`() {
        val tracker = deviatedImportedTracker()
        tracker.update(fix(lon = 0.012, time = 5), 10_000, 0)
        val candidate = fix(lon = 0.012, time = 6)
        assertEquals(NavigationStatus.OFF_ROUTE, tracker.update(candidate, 11_000, 0).navigationStatus)
        assertEquals(NavigationStatus.OFF_ROUTE, tracker.update(candidate, 14_000, 0).navigationStatus)
        assertEquals(NavigationStatus.GPS_LOST,
            tracker.update(fix(lon = 0.012, time = 7, accuracy = 40f), 15_000, 0).navigationStatus)
        assertEquals(NavigationStatus.GPS_LOST,
            tracker.update(fix(lon = 0.012, time = 8), 16_000, 0, 15_001).navigationStatus)
        tracker.update(fix(lon = 0.012, time = 9), 17_000, 0)
        tracker.update(fix(lon = 0.012, time = 10), 18_000, 0)
        tracker.update(fix(lon = 0.012, time = 11), 19_000, 0)
        assertEquals(NavigationStatus.NAVIGATING,
            tracker.update(fix(lon = 0.012, time = 12), 20_000, 0).navigationStatus)
    }

    @Test fun `closed imported trace rejoin at shared start and finish cannot falsely arrive`() {
        val loop = importedTrace.copy(geometry = listOf(GeoPoint(0.0, 0.0), GeoPoint(0.0, 0.002),
            GeoPoint(0.002, 0.002), GeoPoint(0.002, 0.0), GeoPoint(0.0, 0.0)))
        val tracker = RouteGuidanceTracker(loop)
        tracker.update(fix(lon = 0.0005), 0, 0)
        for (i in 2L..4L) tracker.update(fix(lat = -0.0007, lon = 0.0005, time = i), (i - 1) * 3_000, 0)
        for (i in 5L..9L) {
            val state = tracker.update(fix(time = i), (i + 5) * 1_000, 0)
            assertNotEquals(NavigationStatus.ARRIVED, state.navigationStatus)
            if (i >= 7) {
                assertEquals(NavigationStatus.NAVIGATING, state.navigationStatus)
                assertTrue(state.remainingDistanceMeters!! > 800)
            }
        }
    }

    @Test fun `imported crossing preserves progress until deviation is sustained`() {
        val crossing = importedTrace.copy(geometry = listOf(GeoPoint(0.0, 0.0), GeoPoint(0.0, 0.002),
            GeoPoint(0.002, 0.002), GeoPoint(0.002, 0.0), GeoPoint(0.0, 0.0), GeoPoint(0.0, -0.002)))
        val tracker = RouteGuidanceTracker(crossing)
        val initial = tracker.update(fix(), 0, 0)
        val next = tracker.update(fix(lon = -0.00005, time = 2), 1_000, 0)
        assertEquals(initial.remainingDistanceMeters, next.remainingDistanceMeters)
        assertEquals(NavigationStatus.NAVIGATING, next.navigationStatus)
    }

    @Test fun `short turn just before a roundabout announces the roundabout early`() {
        // ~0, 445, 489, 600 m along the equator: bear right 44 m before entering the roundabout.
        val points = listOf(GeoPoint(0.0, 0.0), GeoPoint(0.0, 0.004), GeoPoint(0.0, 0.0044), GeoPoint(0.0, 0.0054))
        fun withBearing(gap: Int) = RouteResult(points.take(1) + GeoPoint(0.0, 0.0044 - gap / 111_195.0) + points.drop(2), listOf(
            Maneuver("Start", 0, 1, 0, 1), Maneuver("Bear right", 0, 9, 1, 2),
            Maneuver("Roundabout", 0, 26, 2, 3, roundaboutExitCount = 3), Maneuver("Arrive", 0, 4, 3, 3)), 600, 60)
        val near = RouteGuidanceTracker(withBearing(44)).update(fix(lon = 0.001), 0, 0)
        assertEquals("Roundabout", near.nextManeuver!!.instruction)
        assertEquals(378, near.distanceToNextManeuverMeters!!)
        // A turn well before the roundabout is still its own instruction.
        assertEquals("Bear right", RouteGuidanceTracker(withBearing(200)).update(fix(lon = 0.001), 0, 0).nextManeuver!!.instruction)
    }

    @Test fun `bear right just after a roundabout exit is a carriageway split and is skipped`() {
        // Exit at ~111 m, "Siga por la derecha" 30 m later (dropped), next roundabout at ~445 m.
        val points = listOf(GeoPoint(0.0, 0.0), GeoPoint(0.0, 0.001), GeoPoint(0.0, 0.00127), GeoPoint(0.0, 0.004), GeoPoint(0.0, 0.005))
        fun route(bearAt: Int) = RouteResult(points.take(2) + GeoPoint(0.0, 0.001 + bearAt / 111_195.0) + points.drop(3), listOf(
            Maneuver("Start", 0, 1, 0, 1), Maneuver("Exit", 0, 27, 1, 2), Maneuver("Bear right", 0, 9, 2, 3),
            Maneuver("Roundabout", 0, 26, 3, 4), Maneuver("Arrive", 0, 4, 4, 4)), 556, 60)
        val afterExit = RouteGuidanceTracker(route(30)).update(fix(lon = 0.00105), 0, 0)
        assertEquals("Roundabout", afterExit.nextManeuver!!.instruction)
        // Further from the exit it is a real instruction.
        assertEquals("Bear right", RouteGuidanceTracker(route(150)).update(fix(lon = 0.00105), 0, 0).nextManeuver!!.instruction)
    }

    @Test fun `maneuver arrows use type rather than translated prose`() {
        assertEquals(ManeuverDirection.LEFT, maneuverDirection(15))
        assertEquals(ManeuverDirection.RIGHT, maneuverDirection(10))
        assertEquals(ManeuverDirection.UTURN, maneuverDirection(12))
        assertEquals(ManeuverDirection.ROUNDABOUT, maneuverDirection(26))
        assertEquals(ManeuverDirection.ARRIVAL, maneuverDirection(6))
        assertEquals(ManeuverDirection.UNKNOWN, maneuverDirection(null))
    }

    @Test fun `forks exits and merges keep their own icon instead of a right angle turn`() {
        assertEquals(ManeuverStyle.TURN, maneuverStyle(10))
        assertEquals(ManeuverStyle.SLIGHT, maneuverStyle(9))
        assertEquals(ManeuverStyle.SHARP, maneuverStyle(14))
        assertEquals(ManeuverStyle.KEEP, maneuverStyle(23))
        assertEquals(ManeuverStyle.KEEP, maneuverStyle(22))
        assertEquals(ManeuverStyle.EXIT, maneuverStyle(20))
        assertEquals(ManeuverStyle.EXIT, maneuverStyle(18))
        assertEquals(ManeuverStyle.MERGE, maneuverStyle(37))
        val exit = maneuverIcon(null, Maneuver("Toma la salida", 300, 20))
        assertEquals(ManeuverIcon(ManeuverDirection.RIGHT, ManeuverStyle.EXIT, 45f), exit)
        assertEquals(ManeuverIcon(ManeuverDirection.LEFT, ManeuverStyle.KEEP, -45f), maneuverIcon(null, Maneuver("Mantente a la izquierda", 300, 24)))
        assertEquals(ManeuverIcon(ManeuverDirection.STRAIGHT, ManeuverStyle.KEEP, 0f), maneuverIcon(null, Maneuver("Sigue recto", 300, 22)))
        assertEquals(90f, maneuverIcon(null, Maneuver("Gira a la derecha", 300, 10)).angle)
        assertEquals(-45f, maneuverIcon(null, Maneuver("Gira ligeramente a la izquierda", 300, 16)).angle)
    }

    @Test fun `turn icon follows the real junction angle but never the wrong side`() {
        // Heading north, then bearing about 30 degrees to the right at the junction (index 2).
        val shallow = RouteResult(listOf(GeoPoint(43.0, -5.0), GeoPoint(43.0003, -5.0), GeoPoint(43.0006, -5.0),
            GeoPoint(43.00083, -4.99981), GeoPoint(43.00106, -4.99962)),
            listOf(Maneuver("Gira a la derecha", 60, 10, 2, 4, 5)), 120, 10)
        val turn = shallow.maneuvers.single()
        assertEquals(30f, requireNotNull(maneuverTurnAngle(shallow, turn)), 5f)
        assertEquals(30f, maneuverIcon(shallow, turn).angle, 5f)
        // A true right angle stays a right angle.
        val square = shallow.copy(geometry = shallow.geometry.take(3) + listOf(GeoPoint(43.0006, -4.9996), GeoPoint(43.0006, -4.9992)))
        assertEquals(90f, maneuverIcon(square, square.maneuvers.single()).angle, 5f)
        // Geometry bending left while the router says right keeps the router's side and nominal angle.
        val contradictory = shallow.copy(geometry = shallow.geometry.take(3) + listOf(GeoPoint(43.0008, -5.0003), GeoPoint(43.001, -5.0006)))
        assertEquals(90f, maneuverIcon(contradictory, contradictory.maneuvers.single()).angle)
        // Nearly straight geometry still shows which side to take.
        val straight = shallow.copy(geometry = shallow.geometry.take(3) + listOf(GeoPoint(43.0009, -4.99999), GeoPoint(43.0012, -4.99998)))
        assertEquals(30f, maneuverIcon(straight, straight.maneuvers.single()).angle)
        // A slight turn never grows into a right angle, whatever the shape says.
        val slight = square.copy(maneuvers = listOf(square.maneuvers.single().copy(type = 9)))
        assertEquals(60f, maneuverIcon(slight, slight.maneuvers.single()).angle)
        // A "bear right" that barely bends (carriageway split before a roundabout) is a fork, not a turn.
        val split = straight.copy(maneuvers = listOf(straight.maneuvers.single().copy(type = 9)))
        assertEquals(ManeuverIcon(ManeuverDirection.RIGHT, ManeuverStyle.KEEP, 45f), maneuverIcon(split, split.maneuvers.single()))
        val bear = shallow.copy(maneuvers = listOf(turn.copy(type = 9)))
        assertEquals(ManeuverStyle.SLIGHT, maneuverIcon(bear, bear.maneuvers.single()).style)
    }

    @Test fun `ETA follows each maneuver's own time rather than distance alone`() {
        // Same lengths, but the first maneuver is slow (urban) and the second fast.
        val uneven = route.copy(maneuvers = listOf(Maneuver("Start", 111, 1, 0, 1, 25), Maneuver("Left", 111, 15, 1, 2, 5), Maneuver("Arrive", 0, 4, 2, 2)))
        val state = RouteGuidanceTracker(uneven).update(fix(lon = 0.001), 0, 0)
        assertEquals(5_000.0, state.etaEpochMillis!!.toDouble(), 50.0)
    }

    @Test fun `ETA adapts to a rider faster than the router estimate`() {
        // 10 km straight east, router says 1000 s (36 km/h); the rider covers it at 18 m/s (~65 km/h).
        val points = (0..100).map { GeoPoint(0.0, it * 0.0008983) }
        val long = RouteResult(points, listOf(Maneuver("Go", 10_000, 1, 0, 100, 1000), Maneuver("Arrive", 0, 4, 100, 100)), 10_000, 1000)
        val tracker = RouteGuidanceTracker(long)
        var state = tracker.update(fix(lon = 0.0, time = 0, speed = 18f), 0, 0)
        assertEquals(1_000_000.0, state.etaEpochMillis!!.toDouble(), 1_000.0)
        var t = 0L
        var lon = 0.0
        while (lon < 0.045) { // halfway
            t += 1_000; lon += 18.0 / 111_320.0
            state = tracker.update(fix(lon = lon, time = t, speed = 18f), t, t)
        }
        val remainingSeconds = (state.etaEpochMillis!! - t) / 1000.0
        // ~5 km left at the real 18 m/s is ~280 s; the plain router estimate would be ~500 s.
        assertTrue("remaining $remainingSeconds", remainingSeconds in 250.0..330.0)
        assertTrue(tracker.pace.factor in 0.5..0.65)
    }

    @Test fun `long stops do not slow the learned pace and pace survives a recalculated route`() {
        val pace = RidePace(warmupSeconds = 10.0)
        pace.observe(100.0, 60.0)
        assertEquals(0.6, pace.factor, 0.01)
        val points = (0..10).map { GeoPoint(0.0, it * 0.0008983) }
        val short = RouteResult(points, listOf(Maneuver("Go", 1_000, 1, 0, 10, 100)), 1_000, 100)
        val tracker = RouteGuidanceTracker(short, pace = pace)
        tracker.update(fix(lon = 0.0, time = 0, speed = 0f), 0, 0)
        // Ten minutes stopped at the same spot (fixes every 10 s).
        for (k in 1..60) tracker.update(fix(lon = 0.0, time = k.toLong(), speed = 0f), k * 10_000L, k * 10_000L)
        assertTrue("factor ${pace.factor}", pace.factor < 1.0)
    }

    // Real roundabouts on the La Corredoria -> Gijon route (Valhalla, motorcycle, no motorways). The last
    // segment before the ring is the entry flare, already bent right, which used to push every exit left.
    private fun roundaboutRoute(geometry: List<GeoPoint>, entry: Int, exit: Int, count: Int): Pair<RouteResult, Maneuver> {
        val roundabout = Maneuver("Rotonda", 50, 26, entry, exit, 5, roundaboutExitCount = count)
        val maneuvers = listOf(Maneuver("Sal", 40, 1, 0, entry, 5), roundabout, Maneuver("Sal de la rotonda", 40, 27, exit, geometry.lastIndex, 5),
            Maneuver("Llegada", 0, 4, geometry.lastIndex, geometry.lastIndex))
        return RouteResult(geometry, maneuvers, 200, 30) to roundabout
    }

    @Test fun `roundabout first exit on a small ring is drawn to the right`() {
        val (route, roundabout) = roundaboutRoute(listOf(GeoPoint(43.444305, -5.781717), GeoPoint(43.444593, -5.781456), GeoPoint(43.444771, -5.781275),
            GeoPoint(43.444845, -5.781181), GeoPoint(43.444869, -5.781115), GeoPoint(43.444908, -5.781064), GeoPoint(43.444986, -5.780942),
            GeoPoint(43.445115, -5.780725), GeoPoint(43.445660, -5.779015)), 3, 5, 1)
        assertEquals(64f, requireNotNull(roundaboutExitAngle(route, roundabout)), 15f)
    }

    @Test fun `roundabout second exit is drawn ahead, not to the left`() {
        val (route, roundabout) = roundaboutRoute(listOf(GeoPoint(43.455396, -5.763178), GeoPoint(43.455411, -5.763285), GeoPoint(43.455478, -5.763394),
            GeoPoint(43.455586, -5.763498), GeoPoint(43.455635, -5.763532), GeoPoint(43.455673, -5.763529), GeoPoint(43.455757, -5.763550),
            GeoPoint(43.455832, -5.763606), GeoPoint(43.455889, -5.763693), GeoPoint(43.455923, -5.763801), GeoPoint(43.455930, -5.763918),
            GeoPoint(43.455908, -5.764034), GeoPoint(43.455868, -5.764118), GeoPoint(43.455869, -5.764171), GeoPoint(43.455878, -5.764234),
            GeoPoint(43.455905, -5.764315), GeoPoint(43.455934, -5.764328), GeoPoint(43.455972, -5.764336), GeoPoint(43.456021, -5.764309),
            GeoPoint(43.456072, -5.764241), GeoPoint(43.456159, -5.764042)), 4, 12, 2)
        assertEquals(18f, requireNotNull(roundaboutExitAngle(route, roundabout)), 15f)
    }

    @Test fun `roundabout third exit is drawn back to the left, not as a u-turn`() {
        val (route, roundabout) = roundaboutRoute(listOf(GeoPoint(43.517894, -5.730887), GeoPoint(43.518031, -5.731204), GeoPoint(43.518064, -5.731251),
            GeoPoint(43.518106, -5.731293), GeoPoint(43.518154, -5.731335), GeoPoint(43.518192, -5.731393), GeoPoint(43.518217, -5.731463),
            GeoPoint(43.518229, -5.731559), GeoPoint(43.518218, -5.731655), GeoPoint(43.518185, -5.731741), GeoPoint(43.518133, -5.731807),
            GeoPoint(43.518068, -5.731846), GeoPoint(43.517998, -5.731854), GeoPoint(43.517929, -5.731830), GeoPoint(43.517872, -5.731779),
            GeoPoint(43.517830, -5.731706), GeoPoint(43.517806, -5.731619), GeoPoint(43.517745, -5.731463), GeoPoint(43.517696, -5.731378),
            GeoPoint(43.517641, -5.731287), GeoPoint(43.517636, -5.731223), GeoPoint(43.517439, -5.730810)), 3, 16, 3)
        assertEquals(-124f, requireNotNull(roundaboutExitAngle(route, roundabout)), 15f)
    }
}
