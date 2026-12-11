package dev.navframe.core
import org.junit.Assert.*
import org.junit.Test
class SpeedCameraTest {
    private val camera = SpeedCamera("n/1", GeoPoint(43.004, -5.0))
    private val route = RouteResult(listOf(GeoPoint(43.0,-5.0), GeoPoint(43.01,-5.0)), emptyList(), 1100, 100)
    private fun fix(lat: Double, accuracy: Float = 5f, bearing: Float = 0f) = LocationFix(GeoPoint(lat,-5.0),bearing,15f,accuracy,0)
    @Test fun approachAlertsOnce() {
        val engine = SpeedCameraAlertEngine()
        assertNull(engine.update(fix(43.0),listOf(camera),0,route=route))
        val alert = engine.update(fix(43.0001),listOf(camera),1000,route=route)
        assertNotNull(alert)
        assertNull(engine.update(fix(43.0002),listOf(camera),2000,route=route))
    }
    @Test fun uncertainOrStaleGpsAndRecedingDoNotAlert() {
        for (bad in listOf(fix(43.0001,50f), fix(43.0001,bearing=180f))) {
            val engine = SpeedCameraAlertEngine()
            engine.update(fix(43.0),listOf(camera),0,route=route)
            assertNull(engine.update(bad,listOf(camera),1000,route=route))
        }
        val engine = SpeedCameraAlertEngine()
        engine.update(fix(43.0002),listOf(camera),0,route=route)
        assertNull(engine.update(fix(43.0001),listOf(camera),1000,route=route))
        assertNull(engine.update(fix(43.0003),listOf(camera),2000,6000,route))
    }
    @Test fun absentRouteAndParallelRoadDoNotAlert() {
        val engine = SpeedCameraAlertEngine()
        assertNull(engine.update(fix(43.0),listOf(camera),0))
        val offRoute = camera.copy(position=GeoPoint(43.004,-5.001))
        engine.update(fix(43.0),listOf(offRoute),0,route=route)
        assertNull(engine.update(fix(43.0001),listOf(offRoute),1000,route=route))
    }
    @Test fun trackCountsDownUntilTheCameraIsPassed() {
        val engine = SpeedCameraAlertEngine()
        val limited = camera.copy(maxSpeedKmh = 90)
        assertNull(engine.track(fix(43.0), 0))
        engine.update(fix(43.0),listOf(limited),0,route=route)
        val alert = requireNotNull(engine.update(fix(43.0001),listOf(limited),1000,route=route))
        assertEquals(90, alert.maxSpeedKmh)
        val near = requireNotNull(engine.track(fix(43.003), 5000))
        assertEquals(110, near.distanceMeters)
        assertEquals("Radar a 110 m (90 km/h)", near.label)
        assertNull(engine.track(fix(43.0039), 9000))
        assertNull(engine.track(fix(43.003), 10000))
    }
    @Test fun trackEndsWhenMovingAwayOrStale() {
        val engine = SpeedCameraAlertEngine()
        engine.update(fix(43.0),listOf(camera),0,route=route)
        engine.update(fix(43.0001),listOf(camera),1000,route=route)
        assertEquals("Radar a 430 m", engine.track(fix(43.0001), 2000)?.label)
        assertNull(engine.track(fix(42.9995), 3000))
        engine.reset()
        engine.update(fix(43.0),listOf(camera),0,route=route)
        engine.update(fix(43.0001),listOf(camera),1000,route=route)
        assertNull(engine.track(fix(43.001), 2000, fixAgeMs = 20_000))
    }
    @Test fun policyBlocksCountriesThatForbidCameraWarnings() {
        assertFalse(SpeedCameraPolicy.allowed("https://download.geofabrik.de/europe/france/alsace-latest.osm.pbf"))
        assertFalse(SpeedCameraPolicy.allowed("https://download.geofabrik.de/europe/germany-latest.osm.pbf"))
        assertFalse(SpeedCameraPolicy.allowed("https://download.geofabrik.de/europe/switzerland-260901.osm.pbf"))
        assertTrue(SpeedCameraPolicy.allowed("https://download.geofabrik.de/europe/spain/asturias-latest.osm.pbf"))
        assertTrue(SpeedCameraPolicy.allowed("https://download.geofabrik.de/europe/united-kingdom-latest.osm.pbf"))
        assertTrue(SpeedCameraPolicy.allowed("https://download.geofabrik.de/north-america/us/california-latest.osm.pbf"))
    }
}
