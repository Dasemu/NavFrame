package dev.navframe.core

import kotlin.math.*

/**
 * Community mapped fixed camera; raw OSM direction is evidence, not a certified traffic direction.
 * [maxSpeedKmh] is the camera's OSM `maxspeed`, when mapped.
 */
data class SpeedCamera(val id: String, val position: GeoPoint, val direction: String? = null, val maxSpeedKmh: Int? = null)
data class SpeedCameraAlert(val cameraId: String, val distanceMeters: Int, val maxSpeedKmh: Int? = null) {
    val label: String get() = "Radar a $distanceMeters m" + (maxSpeedKmh?.let { " ($it km/h)" } ?: "")
}

/** Conservative proximity advisory. Distance is straight-line, never a route or lane guarantee. */
class SpeedCameraAlertEngine {
    private val previous = mutableMapOf<String, Double>()
    private val notified = mutableMapOf<String, Long>()
    private var active: Active? = null
    private class Active(val camera: SpeedCamera, val startedMs: Long, var closest: Double)
    fun reset() { previous.clear(); notified.clear(); active = null }
    fun update(fix: LocationFix, cameras: List<SpeedCamera>, nowMs: Long, fixAgeMs: Long = 0, route: RouteResult? = null): SpeedCameraAlert? {
        if (route == null || route.geometry.size < 2 || fixAgeMs !in 0..5_000 || !fix.accuracyMeters.isFinite() || fix.accuracyMeters !in 0f..25f ||
            !fix.speedMetersPerSecond.isFinite() || fix.speedMetersPerSecond < 3f || !fix.bearing.isFinite() ||
            !valid(fix.position)) { previous.clear(); return null }
        notified.entries.removeAll { nowMs - it.value > 600_000 }
        val candidates = cameras.distinctBy { it.id }.filter { valid(it.position) && onRoute(it.position, route.geometry) }.mapNotNull { camera ->
            val distance = cameraDistance(fix.position, camera.position)
            val before = previous.put(camera.id, distance)
            val heading = cameraBearing(fix.position, camera.position)
            val delta = abs(((heading - fix.bearing + 540) % 360) - 180)
            // Require a second fix establishing approach; bearing alone can be stale or noisy.
            if (distance !in 35.0..500.0 || before == null || before - distance < 3 || delta > 25 ||
                distance * sin(Math.toRadians(delta)) > 35 || notified.containsKey(camera.id)) null
            else camera to distance
        }
        val visibleIds = cameras.map { it.id }.toSet()
        previous.keys.retainAll(visibleIds)
        val closest = candidates.minByOrNull { it.second } ?: return null
        notified[closest.first.id] = nowMs
        active = Active(closest.first, nowMs, closest.second)
        return SpeedCameraAlert(closest.first.id, (closest.second / 25).roundToInt() * 25, closest.first.maxSpeedKmh)
    }

    /**
     * Live countdown for the camera last announced by [update], for the HUD banner. It ends once the camera
     * is passed (closer than [PASSED_METERS], or the distance grows again), the fix is stale, or after two minutes.
     */
    fun track(fix: LocationFix, nowMs: Long, fixAgeMs: Long = 0): SpeedCameraAlert? {
        val current = active ?: return null
        if (fixAgeMs !in 0..15_000 || !valid(fix.position) || nowMs - current.startedMs !in 0..120_000) { active = null; return null }
        val distance = cameraDistance(fix.position, current.camera.position)
        current.closest = min(current.closest, distance)
        if (distance < PASSED_METERS || distance > current.closest + 25 || distance > 600) { active = null; return null }
        return SpeedCameraAlert(current.camera.id, (distance / 10).roundToInt() * 10, current.camera.maxSpeedKmh)
    }
    private fun onRoute(camera: GeoPoint, geometry: List<GeoPoint>): Boolean = geometry.zipWithNext().any { (a, b) ->
        val scale = cos(Math.toRadians(camera.latitude))
        val ax = (a.longitude-camera.longitude)*scale*111_195; val ay = (a.latitude-camera.latitude)*111_195
        val bx = (b.longitude-camera.longitude)*scale*111_195; val by = (b.latitude-camera.latitude)*111_195
        val dx = bx-ax; val dy = by-ay
        val length = dx*dx+dy*dy
        val t = if (length == 0.0) 0.0 else ((-ax*dx-ay*dy)/length).coerceIn(0.0,1.0)
        hypot(ax+t*dx, ay+t*dy) <= 12
    }
    private companion object { const val PASSED_METERS = 15.0 }
    private fun valid(p: GeoPoint) = p.latitude.isFinite() && p.longitude.isFinite() && p.latitude in -90.0..90.0 && p.longitude in -180.0..180.0
}
fun cameraDistance(a: GeoPoint, b: GeoPoint): Double {
    val lat = Math.toRadians(b.latitude - a.latitude); val lon = Math.toRadians(b.longitude - a.longitude)
    val h = sin(lat / 2).pow(2) + cos(Math.toRadians(a.latitude)) * cos(Math.toRadians(b.latitude)) * sin(lon / 2).pow(2)
    return 6_371_008.8 * 2 * asin(sqrt(h.coerceIn(0.0, 1.0)))
}
private fun cameraBearing(a: GeoPoint, b: GeoPoint): Double {
    val lon = Math.toRadians(b.longitude - a.longitude)
    val latA = Math.toRadians(a.latitude); val latB = Math.toRadians(b.latitude)
    return (Math.toDegrees(atan2(sin(lon) * cos(latB), cos(latA) * sin(latB) - sin(latA) * cos(latB) * cos(lon))) + 360) % 360
}

/**
 * Regions where warning about fixed speed-camera locations while driving is forbidden or restricted
 * (France: Code de la route R413-15; Germany: StVO §23 (1c); Switzerland: SVG Art. 98a). Cameras from
 * packs built from these Geofabrik extracts are never loaded, whatever the setting says.
 */
object SpeedCameraPolicy {
    private val blocked = setOf("europe/france", "europe/germany", "europe/switzerland")
    fun allowed(extractUrl: String): Boolean {
        val path = extractUrl.substringAfter("://", "").substringAfter('/').lowercase()
        return blocked.none { path == it || path.startsWith("$it/") || path.startsWith("$it-") }
    }
}
