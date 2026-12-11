package dev.navframe.core

import org.junit.Assert.*
import org.junit.Test

class RiderProfileTest {
    private fun bands(vararg pairs: Pair<Int, Double>) = DoubleArray(PaceBands.COUNT).also { a -> pairs.forEach { (b, v) -> a[b] = v } }

    // 10 km east in two halves: a slow 5 km stretch (router 25 km/h) and a faster one (router 40 km/h).
    private val points = (0..100).map { GeoPoint(0.0, it * 0.0008983) }
    private val route = RouteResult(points, listOf(
        Maneuver("Go", 5_000, 1, 0, 50, 720), Maneuver("On", 5_000, 8, 50, 100, 450), Maneuver("Arrive", 0, 4, 100, 100)), 10_000, 1_170)

    @Test fun `bands and day parts`() {
        assertEquals(0, PaceBands.of(14.0)); assertEquals(1, PaceBands.of(26.0)); assertEquals(2, PaceBands.of(38.0))
        assertEquals(3, PaceBands.of(60.0)); assertEquals(4, PaceBands.of(110.0))
        assertEquals(DayPart.MORNING_RUSH, DayPart.of(8)); assertEquals(DayPart.NIGHT, DayPart.of(23)); assertEquals(DayPart.EVENING_RUSH, DayPart.of(18))
    }

    @Test fun `an empty profile keeps the router time`() {
        val estimate = RiderProfile().estimate(route, DayPart.DAY)
        assertEquals(1_170, estimate.seconds)
        for (b in 0 until PaceBands.COUNT) assertEquals(1.0, estimate.factor(b), 1e-9)
    }

    @Test fun `learned riding shortens the bands it was learned on, and thin data is pulled to the overall pace`() {
        val profile = RiderProfile()
        // Two hours of band 1 riding in half the router time.
        profile.learn(DayPart.DAY, bands(1 to 7_200.0), bands(1 to 3_600.0))
        assertEquals(0.50, profile.factor(1, DayPart.DAY), 0.02)
        // Other bands and day parts lean on what is known instead of staying at 1.
        assertTrue(profile.factor(2, DayPart.DAY) < 0.75)
        assertTrue(profile.factor(1, DayPart.NIGHT) < 0.75)
        val estimate = profile.estimate(route, DayPart.DAY)
        assertTrue("seconds ${estimate.seconds}", estimate.seconds in 560..700)
    }

    @Test fun `repeated trips between the same places pull the estimate to what they really took`() {
        val profile = RiderProfile()
        repeat(4) { profile.record(TripRecord(GeoPoint(0.0, 0.001), GeoPoint(0.0, 0.0899), 10_100, 1_170, 600, DayPart.DAY)) }
        // A different destination does not count.
        profile.record(TripRecord(GeoPoint(0.0, 0.001), GeoPoint(0.5, 0.5), 10_000, 1_170, 2_000, DayPart.DAY))
        val estimate = profile.estimate(route, DayPart.DAY)
        // Weight 4/6 towards a ratio of ~0.51: about 1170 × (1 − 2/3 × 0.49) ≈ 790 s.
        assertTrue("seconds ${estimate.seconds}", estimate.seconds in 740..840)
        assertTrue(estimate.factor(1) < 1.0)
    }

    @Test fun `profile survives JSON and a damaged file gives an empty profile`() {
        val profile = RiderProfile()
        profile.learn(DayPart.MORNING_RUSH, bands(3 to 1_000.0), bands(3 to 800.0))
        profile.record(TripRecord(GeoPoint(43.38, -5.82), GeoPoint(43.53, -5.69), 22_600, 3_000, 1_600, DayPart.MORNING_RUSH))
        val copy = RiderProfile.fromJson(profile.toJson())
        assertEquals(1, copy.tripCount)
        assertEquals(1_000.0, copy.learnedSeconds, 1e-6)
        assertEquals(profile.factor(3, DayPart.MORNING_RUSH), copy.factor(3, DayPart.MORNING_RUSH), 1e-9)
        assertEquals(0, RiderProfile.fromJson("{not json").tripCount)
        assertEquals(0.0, RiderProfile.fromJson("""{"version":2}""").learnedSeconds, 0.0)
    }

    @Test fun `old riding fades once a cell is full and trips are bounded`() {
        val profile = RiderProfile()
        profile.learn(DayPart.DAY, bands(2 to 20_000.0), bands(2 to 40_000.0))
        profile.learn(DayPart.DAY, bands(2 to 20_000.0), bands(2 to 10_000.0))
        assertEquals(RiderProfile.MAX_CELL_SECONDS, profile.learnedSeconds, 1e-6)
        repeat(150) { profile.record(TripRecord(GeoPoint(0.0, 0.0), GeoPoint(0.0, 0.1), 10_000, 1_000, 900, DayPart.DAY)) }
        assertEquals(RiderProfile.MAX_TRIPS, profile.tripCount)
    }

    @Test fun `guidance starts from the personal estimate and records the trip on router time`() {
        val estimate = RouteEstimate(DoubleArray(PaceBands.COUNT) { 0.5 }, 585)
        val tracker = RouteGuidanceTracker(route, estimate = estimate)
        fun fix(lon: Double, t: Long) = LocationFix(GeoPoint(0.0, lon), 90f, 17f, 5f, t)
        val first = tracker.update(fix(0.0, 0), 0, 0)
        assertEquals(585_000.0, first.etaEpochMillis!!.toDouble(), 2_000.0)
        var t = 0L; var lon = 0.0
        repeat(120) { t += 1_000; lon += 17.0 / 111_320.0; tracker.update(fix(lon, t), t, t) }
        // ~2 km in 120 s on the slow band, where the router expected ~290 s.
        val router = tracker.pace.tripRouterSeconds; val actual = tracker.pace.tripActualSeconds
        assertEquals(120.0, actual[1], 1.0)
        assertTrue("router ${router[1]}", router[1] in 270.0..310.0)
        assertEquals(0.0, router[2], 1e-9)
    }
}
