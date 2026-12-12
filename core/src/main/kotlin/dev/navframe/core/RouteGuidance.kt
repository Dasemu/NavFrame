package dev.navframe.core

import kotlin.math.*

/** Initial conservative thresholds, pending physical validation. Times use a monotonic clock. */
data class GuidanceConfig(
    val maxFixAgeMs: Long = 15_000,
    val maxAccuracyMeters: Float = 25f,
    val offRouteMeters: Double = 40.0,
    val offRouteDurationMs: Long = 5_000,
    val offRouteFixes: Int = 3,
    val arrivalRadiusMeters: Double = 25.0,
    val arrivalRemainingMeters: Double = 30.0,
    val arrivalDurationMs: Long = 2_000,
    val arrivalFixes: Int = 3,
) {
    init {
        require(maxFixAgeMs > 0 && maxAccuracyMeters.isFinite() && maxAccuracyMeters > 0)
        require(offRouteMeters.isFinite() && offRouteMeters > 0 && offRouteDurationMs >= 0 && offRouteFixes >= 2)
        require(arrivalRadiusMeters.isFinite() && arrivalRadiusMeters > 0 && arrivalRemainingMeters.isFinite() && arrivalRemainingMeters > 0)
        require(arrivalDurationMs >= 0 && arrivalFixes >= 2)
    }
}

/** Raw imported traces carry no travel time; road-routed imports keep the server's estimate. */
val RouteResult.hasEta: Boolean get() = !imported || durationSeconds > 0

/**
 * How the rider's real pace compares with the router's travel-time estimate, learned while riding.
 * [factor] multiplies the router's remaining time: below 1 the rider is faster than the estimate.
 * Recent riding weighs more (decay over [memorySeconds] of expected travel), and the factor starts
 * at 1 and only moves fully to the observed ratio after [warmupSeconds] of expected travel.
 * Pass the same instance to the tracker of a recalculated route so the trip keeps what it learned.
 */
class RidePace(
    private val warmupSeconds: Double = 180.0,
    private val memorySeconds: Double = 900.0,
    private val minFactor: Double = 0.4,
    private val maxFactor: Double = 1.6,
) {
    init { require(warmupSeconds > 0 && memorySeconds > 0 && minFactor > 0 && maxFactor >= minFactor) }
    private var actual = 0.0
    private var expected = 0.0
    private var observedExpected = 0.0
    private val tripRouter = DoubleArray(PaceBands.COUNT)
    private val tripActual = DoubleArray(PaceBands.COUNT)
    /** Router seconds per [PaceBands] band ridden on this trip, for the rider's profile. */
    val tripRouterSeconds: DoubleArray get() = tripRouter.copyOf()
    /** Real seconds per band on this trip; long stops are left out. */
    val tripActualSeconds: DoubleArray get() = tripActual.copyOf()
    /** Real riding time of the whole trip, long stops left out. */
    val tripSeconds: Double get() = tripActual.sum()
    /** Record a stretch on the router's own time (not the personal estimate) for the profile. */
    fun recordTrip(band: Int, routerSeconds: Double, actualSeconds: Double) {
        if (band !in 0 until PaceBands.COUNT || !routerSeconds.isFinite() || !actualSeconds.isFinite() || routerSeconds < 0 || actualSeconds < 0) return
        tripRouter[band] += routerSeconds
        tripActual[band] += actualSeconds
    }
    /** [expectedSeconds]: router time for the stretch just ridden; [actualSeconds]: time it really took. */
    fun observe(expectedSeconds: Double, actualSeconds: Double) {
        if (!expectedSeconds.isFinite() || !actualSeconds.isFinite() || expectedSeconds < 0 || actualSeconds < 0) return
        val decay = exp(-expectedSeconds / memorySeconds)
        actual = actual * decay + actualSeconds
        expected = expected * decay + expectedSeconds
        observedExpected += expectedSeconds
    }
    val factor: Double get() {
        if (expected <= 0.0) return 1.0
        val ratio = (actual / expected).coerceIn(minFactor, maxFactor)
        val weight = (observedExpected / warmupSeconds).coerceAtMost(1.0)
        return 1.0 + (ratio - 1.0) * weight
    }
}

/** Stateful projection/progress for one route. Create another tracker when replacing the route. */
class RouteGuidanceTracker(
    private val route: RouteResult,
    private val config: GuidanceConfig = GuidanceConfig(),
    /** Pace learned so far on this trip; shared across recalculated routes. */
    val pace: RidePace = RidePace(),
    /** The rider's personal time for this route; the in-trip pace corrects on top of it. */
    estimate: RouteEstimate = RouteEstimate.NEUTRAL,
) {
    private val line = RouteLine(route, estimate)
    private var paceProgress: Double? = null
    private var paceNow = 0L
    private var stillMs = 0L
    private var progress = 0.0
    /** Metres reached along the route; frozen while off route. */
    val progressMeters: Double get() = progress
    private var acquired = false
    private var lastPoint: GeoPoint? = null
    private var lastNow: Long? = null
    private var lastTimestamp: Long? = null
    private val outside = SustainedFixes()
    private val arrival = SustainedFixes()
    private val rejoin = SustainedFixes()
    private var importedDeviation = false
    private var rejoinProgress: Double? = null
    private var arrived = false
    private var needsRecovery = false
    private var lastState: NavigationState? = null
    private fun remember(state: NavigationState): NavigationState { lastState = state; return state }

    fun update(fix: LocationFix, nowMs: Long, epochMs: Long, fixAgeMs: Long = 0): NavigationState {
        val base = NavigationState(position = fix.position, bearing = fix.bearing,
            speed = fix.speedMetersPerSecond.takeIf { it.isFinite() && it >= 0 } ?: 0f,
            route = route, accuracyMeters = fix.accuracyMeters)
        val usable = validPoint(fix.position) && fixAgeMs in 0..config.maxFixAgeMs &&
            fix.accuracyMeters.isFinite() && fix.accuracyMeters in 0f..config.maxAccuracyMeters &&
            (lastNow == null || nowMs >= lastNow!!)
        if (!usable) {
            outside.reset(); arrival.reset(); rejoin.reset(); rejoinProgress = null
            needsRecovery = lastPoint != null
            return remember(base.copy(speed = 0f, navigationStatus = NavigationStatus.GPS_LOST))
        }
        val distinct = lastTimestamp != fix.timestampMs
        if (!distinct) return lastState ?: base.copy(navigationStatus = NavigationStatus.GPS_LOST)
        if (arrived) return remember(base.copy(speed = 0f, remainingDistanceMeters = 0,
            etaEpochMillis = if (!route.hasEta) null else epochMs, navigationStatus = NavigationStatus.ARRIVED))
        if (needsRecovery || lastNow?.let { nowMs - it > config.maxFixAgeMs } == true) {
            outside.reset(); arrival.reset(); rejoin.reset(); rejoinProgress = null
            needsRecovery = false
            acquired = false
            lastPoint = fix.position
            lastNow = nowMs
            lastTimestamp = fix.timestampMs
            return remember(base.copy(speed = 0f, navigationStatus = NavigationStatus.GPS_LOST))
        }
        val elapsed = lastNow?.let { (nowMs - it).coerceAtMost(config.maxFixAgeMs) / 1000.0 } ?: 0.0
        val movementAllowance = 60.0 + base.speed * elapsed * 3 + fix.accuracyMeters * 2
        val forwardAllowance = if (!acquired) line.total else movementAllowance
        val jumped = lastPoint?.let { earthDistance(it, fix.position) > movementAllowance } ?: false
        // Remember an isolated jump so a subsequently stable, genuine off-route position can recover.
        lastPoint = fix.position
        lastNow = nowMs
        lastTimestamp = fix.timestampMs
        if (jumped) {
            outside.reset(); arrival.reset(); rejoin.reset(); rejoinProgress = null
            return remember(base.copy(speed = 0f, navigationStatus = NavigationStatus.GPS_LOST))
        }
        var projection = line.project(fix.position, progress, forwardAllowance)
        val outsideThreshold = max(config.offRouteMeters, fix.accuracyMeters * 2.0)
        if (route.imported && importedDeviation) {
            // A detour may rejoin anywhere on the original trace, including behind progress.
            // Require stable fresh fixes before widening the normal crossing-safe progress window.
            val candidate = line.project(fix.position, 0.0, line.total)
            val candidateProgress = candidate.local
            val stable = candidateProgress != null && candidate.localDistance <= outsideThreshold &&
                (rejoinProgress == null || abs(candidateProgress - rejoinProgress!!) <= movementAllowance)
            val confirmed = rejoin.observe(stable, distinct, nowMs, 3, 2_000)
            rejoinProgress = candidateProgress.takeIf { stable }
            if (!confirmed) {
                arrival.reset()
                return remember(base.copy(navigationStatus = NavigationStatus.OFF_ROUTE))
            }
            progress = requireNotNull(candidateProgress)
            acquired = true
            importedDeviation = false
            outside.reset(); rejoin.reset(); rejoinProgress = null
            projection = candidate
        }
        val offRoute = outside.observe(projection.localDistance > outsideThreshold, distinct, nowMs,
            config.offRouteFixes, config.offRouteDurationMs)
        // Freeze progress during inaccurate projection, so driving parallel to the road does not advance turns.
        if (projection.distance <= outsideThreshold && projection.localDistance <= outsideThreshold && projection.local != null) {
            progress = max(progress, projection.local)
            acquired = true
        }
        if (offRoute) {
            if (route.imported) importedDeviation = true
            arrival.reset()
            return remember(base.copy(navigationStatus = NavigationStatus.OFF_ROUTE))
        }
        if (projection.localDistance > outsideThreshold) {
            arrival.reset()
            return remember(base.copy(navigationStatus = NavigationStatus.NAVIGATING))
        }
        val remaining = line.total - progress
        val close = projection.distance <= outsideThreshold && remaining <= config.arrivalRemainingMeters &&
            earthDistance(fix.position, route.geometry.last()) <= config.arrivalRadiusMeters
        arrived = arrival.observe(close, distinct, nowMs, config.arrivalFixes, config.arrivalDurationMs)
        if (arrived) return remember(base.copy(speed = 0f, remainingDistanceMeters = 0,
            etaEpochMillis = if (!route.hasEta) null else epochMs, navigationStatus = NavigationStatus.ARRIVED))
        observePace(base.speed, nowMs)
        return remember(line.guidedState(base, progress, epochMs, pace.factor))
    }

    /** Compare real time with the router's time between on-route fixes; gaps and long stops are skipped. */
    private fun observePace(speed: Float, nowMs: Long) {
        val from = paceProgress
        val elapsedMs = nowMs - paceNow
        paceProgress = progress
        paceNow = nowMs
        if (route.durationSeconds <= 0 || from == null || elapsedMs !in 0..config.maxFixAgeMs) { stillMs = 0; return }
        val expected = line.personalSecondsAt(progress) - line.personalSecondsAt(from)
        val router = line.expectedSecondsAt(progress) - line.expectedSecondsAt(from)
        val band = line.bandAt(progress)
        if (speed < STILL_SPEED_MPS) { stillMs += elapsedMs; pace.observe(expected, 0.0); pace.recordTrip(band, router, 0.0); return }
        // A traffic light is part of the ride; a stop for fuel or a photo is not.
        val stop = if (stillMs > MAX_COUNTED_STOP_MS) 0L else stillMs
        stillMs = 0
        pace.observe(expected, (elapsedMs + stop) / 1000.0)
        pace.recordTrip(band, router, (elapsedMs + stop) / 1000.0)
    }

    private companion object {
        const val STILL_SPEED_MPS = 1.0f
        const val MAX_COUNTED_STOP_MS = 120_000L
    }
}

/** HTTP remains outside core. A request must be marked before launching IO and finished on all exits. */
class ReroutePolicy(private val cooldownMs: Long = 30_000) {
    init { require(cooldownMs >= 1_000) }
    private var inFlight = false
    private var nextAllowedMs = Long.MIN_VALUE
    fun shouldRequest(state: NavigationState, nowMs: Long): Boolean =
        state.navigationStatus == NavigationStatus.OFF_ROUTE && !inFlight && nowMs >= nextAllowedMs
    fun markRequested(nowMs: Long) {
        check(!inFlight && nowMs >= nextAllowedMs) { "Reroute request already active or cooling down" }
        inFlight = true
        nextAllowedMs = saturatedAdd(nowMs, cooldownMs)
    }
    fun markFinished(nowMs: Long, retryAfterMs: Long = 0) {
        require(retryAfterMs >= 0)
        inFlight = false
        nextAllowedMs = max(nextAllowedMs, saturatedAdd(nowMs, max(cooldownMs, retryAfterMs)))
    }
    fun reset() { inFlight = false; nextAllowedMs = Long.MIN_VALUE }
}

/** Deterministic simulation along a calculated route; caller must visibly label it DEMO. */
class RouteDemo(private val route: RouteResult, private val speedMetersPerSecond: Float = 12f) {
    init { require(speedMetersPerSecond.isFinite() && speedMetersPerSecond > 0) }
    private val line = RouteLine(route)
    fun stateAt(elapsedMs: Long, epochMs: Long): NavigationState {
        val progress = (elapsedMs.coerceAtLeast(0) / 1000.0 * speedMetersPerSecond).coerceAtMost(line.total)
        val (position, bearing) = line.pointAt(progress)
        val base = NavigationState(position = position, bearing = bearing, speed = speedMetersPerSecond,
            route = route, accuracyMeters = 3f)
        if (progress >= line.total) return base.copy(speed = 0f, remainingDistanceMeters = 0,
            etaEpochMillis = if (!route.hasEta) null else epochMs, navigationStatus = NavigationStatus.ARRIVED)
        val state = line.guidedState(base, progress, epochMs)
        return state.copy(etaEpochMillis = if (!route.hasEta) null else saturatedAdd(epochMs, ((line.total - progress) / speedMetersPerSecond * 1000).roundToLong()))
    }
}

/** Valhalla RoundaboutEnter. A maneuver this close before it is announced as the roundabout (or after its exit, dropped). */
private const val ROUNDABOUT_ENTER_TYPE = 26
private const val ROUNDABOUT_APPROACH_METERS = 60.0
/** Valhalla RoundaboutExit, and the bear/keep types that right after it only mark a carriageway split. */
private const val ROUNDABOUT_EXIT_TYPE = 27
private val CARRIAGEWAY_SPLIT_TYPES = setOf(9, 16, 22, 23, 24)

enum class ManeuverDirection { LEFT, RIGHT, STRAIGHT, UTURN, ROUNDABOUT, ARRIVAL, UNKNOWN }

/**
 * Where a roundabout exit sits on the ring relative to the entry, in degrees clockwise from straight
 * ahead (-180..180): 0 is the arm opposite the entry, 90 the arm on the right. Null when the geometry
 * cannot tell.
 *
 * Headings at the entry and exit points are not used: right before the ring the route runs along the
 * entry flare, already bent towards the ring, so the approach looked turned to the right and every exit
 * landed too far left. Instead the ring's centre is fitted to the route's points on the roundabout, and
 * the angle is between the approach arm and the exit arm as seen from that centre. With too few points
 * on the ring to fit, it falls back to the road headings over [ROUNDABOUT_ARM_METERS] on either side.
 */
fun roundaboutExitAngle(route: RouteResult, maneuver: Maneuver): Float? {
    if (maneuverDirection(maneuver.type) != ManeuverDirection.ROUNDABOUT) return null
    val index = route.maneuvers.indexOfFirst { it === maneuver }.takeIf { it >= 0 } ?: route.maneuvers.indexOf(maneuver)
    val entry = maneuver.beginShapeIndex ?: return null
    val exit = route.maneuvers.getOrNull(index + 1)?.beginShapeIndex ?: return null
    val points = route.geometry
    if (entry < 1 || exit <= entry || exit + 1 > points.lastIndex) return null
    val approach = pointAlongRoute(points, entry, -1, ROUNDABOUT_ARM_METERS)
    val departure = pointAlongRoute(points, exit, 1, ROUNDABOUT_ARM_METERS)
    val centre = ringCentre(points.subList(entry, exit + 1))
    val angle = if (centre != null) {
        val inbound = initialBearing(approach, centre) ?: return null
        val outbound = initialBearing(centre, departure) ?: return null
        outbound - inbound
    } else {
        val inbound = initialBearing(approach, points[entry]) ?: return null
        val outbound = initialBearing(points[exit], departure) ?: return null
        outbound - inbound
    }
    return ((angle % 360 + 540) % 360 - 180).toFloat()
}
private const val ROUNDABOUT_ARM_METERS = 25.0

/** The point [meters] along [points] from [from], backwards when [step] is -1; the end if shorter. */
private fun pointAlongRoute(points: List<GeoPoint>, from: Int, step: Int, meters: Double): GeoPoint {
    var travelled = 0.0
    var at = from
    while (at + step in points.indices) {
        val next = at + step
        val length = earthDistance(points[at], points[next])
        if (travelled + length >= meters && length > 0) {
            val t = (meters - travelled) / length
            return GeoPoint(points[at].latitude + (points[next].latitude - points[at].latitude) * t,
                points[at].longitude + wrappedLongitude(points[next].longitude - points[at].longitude) * t)
        }
        travelled += length
        at = next
    }
    return points[at]
}

/**
 * Centre of the circle through the route's points on a roundabout (least-squares fit in a local metric
 * plane), or null when they are too few, nearly straight or do not lie on a plausible ring.
 */
private fun ringCentre(ring: List<GeoPoint>): GeoPoint? {
    val distinct = ring.distinct()
    if (distinct.size < 3) return null
    val origin = distinct.first()
    val metersPerDegreeLat = 111_320.0
    val metersPerDegreeLon = metersPerDegreeLat * cos(Math.toRadians(origin.latitude))
    val xs = distinct.map { wrappedLongitude(it.longitude - origin.longitude) * metersPerDegreeLon }
    val ys = distinct.map { (it.latitude - origin.latitude) * metersPerDegreeLat }
    val meanX = xs.average(); val meanY = ys.average()
    val u = xs.map { it - meanX }; val v = ys.map { it - meanY }
    var suu = 0.0; var svv = 0.0; var suv = 0.0; var suuu = 0.0; var svvv = 0.0; var suvv = 0.0; var svuu = 0.0
    for (k in u.indices) {
        val a = u[k]; val b = v[k]
        suu += a * a; svv += b * b; suv += a * b
        suuu += a * a * a; svvv += b * b * b; suvv += a * b * b; svuu += b * a * a
    }
    val det = suu * svv - suv * suv
    if (abs(det) < 1e-6) return null
    val cu = (0.5 * (suuu + suvv) * svv - 0.5 * (svvv + svuu) * suv) / det
    val cv = (0.5 * (svvv + svuu) * suu - 0.5 * (suuu + suvv) * suv) / det
    val radius = sqrt(cu * cu + cv * cv + (suu + svv) / u.size)
    if (!radius.isFinite() || radius !in MIN_RING_RADIUS_METERS..MAX_RING_RADIUS_METERS) return null
    val misfit = u.indices.maxOf { k -> abs(hypot(u[k] - cu, v[k] - cv) - radius) }
    if (misfit > radius * 0.25) return null
    return GeoPoint(origin.latitude + (cv + meanY) / metersPerDegreeLat,
        origin.longitude + (cu + meanX) / metersPerDegreeLon)
}
private const val MIN_RING_RADIUS_METERS = 4.0
private const val MAX_RING_RADIUS_METERS = 150.0

/** Valhalla's stable maneuver type IDs, independent of instruction language. */
fun maneuverDirection(type: Int?): ManeuverDirection = when (type) {
    2, 9, 10, 11, 18, 20, 23, 37 -> ManeuverDirection.RIGHT
    3, 14, 15, 16, 19, 21, 24, 38 -> ManeuverDirection.LEFT
    12, 13 -> ManeuverDirection.UTURN
    26, 27 -> ManeuverDirection.ROUNDABOUT
    4, 5, 6 -> ManeuverDirection.ARRIVAL
    1, 7, 8, 17, 22, 25 -> ManeuverDirection.STRAIGHT
    else -> ManeuverDirection.UNKNOWN
}

/** How a maneuver is taken, refining [ManeuverDirection] so the HUD does not draw every fork or exit as a 90° turn. */
enum class ManeuverStyle { TURN, SLIGHT, SHARP, KEEP, EXIT, MERGE }

/** Valhalla type to icon style: slight/sharp turns, forks (stay), ramps/exits and merges keep their own shape. */
fun maneuverStyle(type: Int?): ManeuverStyle = when (type) {
    9, 16 -> ManeuverStyle.SLIGHT
    11, 14 -> ManeuverStyle.SHARP
    22, 23, 24 -> ManeuverStyle.KEEP
    17, 18, 19, 20, 21 -> ManeuverStyle.EXIT
    25, 37, 38 -> ManeuverStyle.MERGE
    else -> ManeuverStyle.TURN
}

/** What the HUD draws for a maneuver; [angle] is the turn in degrees clockwise from straight ahead. */
data class ManeuverIcon(val direction: ManeuverDirection, val style: ManeuverStyle, val angle: Float)

/**
 * Icon for [maneuver]. Plain turns (slight, normal, sharp) are drawn at the angle the route geometry
 * actually takes at the junction, so a 30° bend that Valhalla labels "turn right" does not look like a
 * right angle. The geometry only adjusts the angle: the side always comes from the maneuver type.
 */
fun maneuverIcon(route: RouteResult?, maneuver: Maneuver?): ManeuverIcon {
    val direction = maneuverDirection(maneuver?.type)
    val style = maneuverStyle(maneuver?.type)
    val sign = when (direction) { ManeuverDirection.RIGHT -> 1f; ManeuverDirection.LEFT -> -1f; else -> return ManeuverIcon(direction, style, 0f) }
    val nominal = when (style) { ManeuverStyle.SLIGHT -> 45f; ManeuverStyle.SHARP -> 135f; ManeuverStyle.TURN -> 90f; else -> 45f }
    if (style !in setOf(ManeuverStyle.TURN, ManeuverStyle.SLIGHT, ManeuverStyle.SHARP)) return ManeuverIcon(direction, style, sign * nominal)
    val measured = if (route != null && maneuver != null) maneuverTurnAngle(route, maneuver) else null
    // Valhalla's "bear right/left" (es-ES "Siga por la derecha") is often a carriageway split or
    // re-merge where the road barely bends: below the smallest slight angle, draw it as a fork.
    if (style == ManeuverStyle.SLIGHT && measured != null && abs(measured) < SLIGHT_AS_FORK_DEGREES) return ManeuverIcon(direction, ManeuverStyle.KEEP, sign * nominal)
    // Each type keeps a plausible range, so a short or noisy shape cannot turn "slight" into a right angle.
    val range = when (style) { ManeuverStyle.SLIGHT -> 25f..60f; ManeuverStyle.SHARP -> 110f..155f; else -> 30f..135f }
    val magnitude = measured?.takeIf { it * sign > 0 }?.let { abs(it).coerceIn(range) } ?: nominal
    return ManeuverIcon(direction, style, sign * magnitude)
}
private const val SLIGHT_AS_FORK_DEGREES = 25f

/**
 * Turn at the start of [maneuver] from the route geometry, in degrees clockwise from straight ahead
 * (-180..180): the heading over the [spanMeters] before the junction versus the [spanMeters] after it.
 * Null when the geometry cannot tell.
 */
fun maneuverTurnAngle(route: RouteResult, maneuver: Maneuver, spanMeters: Double = 25.0): Float? {
    val at = maneuver.beginShapeIndex ?: return null
    val points = route.geometry
    if (at < 1 || at >= points.lastIndex) return null
    val junction = points[at]
    var before = at - 1
    while (before > 0 && earthDistance(points[before], junction) < spanMeters) before--
    var after = at + 1
    while (after < points.lastIndex && earthDistance(junction, points[after]) < spanMeters) after++
    val inbound = initialBearing(points[before], junction) ?: return null
    val outbound = initialBearing(junction, points[after]) ?: return null
    return (((outbound - inbound) % 360 + 540) % 360 - 180).toFloat()
}
private fun initialBearing(a: GeoPoint, b: GeoPoint): Double? {
    if (a == b) return null
    val lon = Math.toRadians(wrappedLongitude(b.longitude - a.longitude))
    val latA = Math.toRadians(a.latitude); val latB = Math.toRadians(b.latitude)
    return Math.toDegrees(atan2(sin(lon) * cos(latB), cos(latA) * sin(latB) - sin(latA) * cos(latB) * cos(lon)))
}

private class SustainedFixes {
    private var since: Long? = null
    private var count = 0
    private var confirmed = false
    fun observe(condition: Boolean, distinct: Boolean, now: Long, needed: Int, duration: Long): Boolean {
        if (!condition) { reset(); return false }
        if (distinct) {
            if (since == null) since = now
            count = min(count + 1, needed)
            confirmed = count >= needed && since?.let { now - it >= duration } == true
        }
        return confirmed
    }
    fun reset() { since = null; count = 0; confirmed = false }
}

private class RouteLine(private val route: RouteResult, private val estimate: RouteEstimate = RouteEstimate.NEUTRAL) {
    val cumulative: DoubleArray
    val total: Double
    private val indexed: List<Pair<Maneuver, Double>>
    /** Router travel time from the start to each geometry point, spread by each maneuver's own time. */
    private val expectedSeconds: DoubleArray
    /** The same, with the rider's personal factor for each segment's speed band. */
    private val personalSeconds: DoubleArray
    /** [PaceBands] band of the segment ending at each geometry index. */
    private val bands: IntArray
    init {
        require(route.geometry.size >= 2 && route.geometry.all(::validPoint)) { "Invalid guidance geometry" }
        cumulative = DoubleArray(route.geometry.size)
        for (i in 1 until route.geometry.size) cumulative[i] = cumulative[i - 1] + earthDistance(route.geometry[i - 1], route.geometry[i])
        total = cumulative.last()
        require(total.isFinite() && total > 0) { "Empty guidance geometry" }
        require(route.durationSeconds >= 0 && route.distanceMeters >= 0)
        indexed = route.maneuvers.mapNotNull { maneuver ->
            val begin = maneuver.beginShapeIndex ?: return@mapNotNull null
            val end = maneuver.endShapeIndex ?: return@mapNotNull null
            require(begin in route.geometry.indices && end in begin until route.geometry.size) { "Invalid guidance maneuver index" }
            if (maneuver.type != null && maneuver.type in 1..3) null else maneuver to cumulative[begin]
        }.sortedBy { it.second }.let { all ->
            // Leaving a roundabout onto a dual carriageway, Valhalla adds a bear/keep where the road
            // splits ("Siga por la derecha"); the other branch is the oncoming carriageway, so drop it.
            all.filterIndexed { i, (maneuver, at) ->
                val previous = all.getOrNull(i - 1)
                !(maneuver.type in CARRIAGEWAY_SPLIT_TYPES && previous != null &&
                    previous.first.type == ROUNDABOUT_EXIT_TYPE && at - previous.second <= ROUNDABOUT_APPROACH_METERS)
            }
        }
        expectedSeconds = expectedTimeProfile()
        bands = IntArray(route.geometry.size)
        personalSeconds = DoubleArray(route.geometry.size)
        for (i in 1 until route.geometry.size) {
            val length = cumulative[i] - cumulative[i - 1]
            val seconds = expectedSeconds[i] - expectedSeconds[i - 1]
            bands[i] = if (seconds > 0) PaceBands.of(length / seconds * 3.6) else bands[i - 1]
            personalSeconds[i] = personalSeconds[i - 1] + seconds * estimate.factor(bands[i])
        }
    }
    private fun expectedTimeProfile(): DoubleArray {
        val n = route.geometry.size
        // Seconds per metre for each segment ending at index i; NaN where no maneuver covers it.
        val rate = DoubleArray(n) { Double.NaN }
        for (maneuver in route.maneuvers) {
            val begin = maneuver.beginShapeIndex ?: continue
            val end = maneuver.endShapeIndex ?: continue
            val length = cumulative[end] - cumulative[begin]
            if (end <= begin || length <= 0 || maneuver.durationSeconds <= 0) continue
            for (i in begin + 1..end) rate[i] = maneuver.durationSeconds / length
        }
        val profile = DoubleArray(n)
        val average = route.durationSeconds / total
        for (i in 1 until n) profile[i] = profile[i - 1] + (cumulative[i] - cumulative[i - 1]) * rate[i].takeUnless { it.isNaN() }.let { it ?: average }
        // Keep the summary's total, which also counts turn costs the maneuvers may round away.
        val scale = if (profile.last() > 0) route.durationSeconds / profile.last() else 0.0
        for (i in profile.indices) profile[i] *= scale
        return profile
    }
    private fun segmentAt(progress: Double): Int =
        (1 until cumulative.size).firstOrNull { cumulative[it] >= progress } ?: cumulative.lastIndex
    private fun interpolate(profile: DoubleArray, progress: Double): Double {
        val at = progress.coerceIn(0.0, total)
        val end = segmentAt(at)
        val segment = cumulative[end] - cumulative[end - 1]
        val fraction = if (segment <= 0) 1.0 else (at - cumulative[end - 1]) / segment
        return profile[end - 1] + (profile[end] - profile[end - 1]) * fraction
    }
    fun expectedSecondsAt(progress: Double): Double = interpolate(expectedSeconds, progress)
    fun personalSecondsAt(progress: Double): Double = interpolate(personalSeconds, progress)
    fun bandAt(progress: Double): Int = bands[segmentAt(progress.coerceIn(0.0, total))]
    data class Projection(val distance: Double, val local: Double?, val localDistance: Double)
    fun project(point: GeoPoint, previous: Double, forwardAllowance: Double): Projection {
        var nearestDistance = Double.POSITIVE_INFINITY
        var localDistance = Double.POSITIVE_INFINITY
        var localProgress: Double? = null
        for (i in 1 until route.geometry.size) {
            val a = route.geometry[i - 1]; val b = route.geometry[i]
            val scale = cos(Math.toRadians((a.latitude + b.latitude) / 2)).coerceAtLeast(0.000001)
            val dx = wrappedLongitude(b.longitude - a.longitude) * scale
            val dy = b.latitude - a.latitude
            val px = wrappedLongitude(point.longitude - a.longitude) * scale
            val py = point.latitude - a.latitude
            val norm = dx * dx + dy * dy
            val fraction = if (norm == 0.0) 0.0 else ((px * dx + py * dy) / norm).coerceIn(0.0, 1.0)
            val projected = GeoPoint(a.latitude + dy * fraction, wrappedLongitude(a.longitude + wrappedLongitude(b.longitude - a.longitude) * fraction))
            val distance = earthDistance(point, projected)
            val along = cumulative[i - 1] + (cumulative[i] - cumulative[i - 1]) * fraction
            nearestDistance = min(nearestDistance, distance)
            // Compare against the reachable section, including its boundary points. A reliable
            // position behind progress or on a distant later branch is a deviation, not GPS loss.
            // Clamping the projection also avoids artificial gaps at the progress-window edges.
            val start = max(cumulative[i - 1], previous - 20)
            val end = min(cumulative[i], previous + forwardAllowance)
            if (start <= end) {
                val reachableAlong = along.coerceIn(start, end)
                val length = cumulative[i] - cumulative[i - 1]
                val reachableFraction = if (length == 0.0) 0.0 else (reachableAlong - cumulative[i - 1]) / length
                val reachablePoint = GeoPoint(a.latitude + dy * reachableFraction,
                    wrappedLongitude(a.longitude + wrappedLongitude(b.longitude - a.longitude) * reachableFraction))
                val reachableDistance = earthDistance(point, reachablePoint)
                if (reachableDistance < localDistance - 0.01) {
                    localDistance = reachableDistance; localProgress = reachableAlong
                }
            }
        }
        return Projection(nearestDistance, localProgress, localDistance)
    }
    fun guidedState(base: NavigationState, progress: Double, epochMs: Long, paceFactor: Double = 1.0): NavigationState {
        val nextIndex = indexed.indexOfFirst { (_, at) -> at + 5 >= progress }
        var next = indexed.getOrNull(nextIndex)
        // Valhalla often puts a short bear/turn on the slip road just before a roundabout. Announce
        // the roundabout itself from the start, not a stray turn that only switches on entry.
        val following = indexed.getOrNull(nextIndex + 1)
        if (next != null && following != null && following.first.type == ROUNDABOUT_ENTER_TYPE &&
            maneuverDirection(next.first.type) !in setOf(ManeuverDirection.ROUNDABOUT, ManeuverDirection.UTURN, ManeuverDirection.ARRIVAL) &&
            following.second - next.second <= ROUNDABOUT_APPROACH_METERS) next = following
        val remaining = (total - progress).coerceAtLeast(0.0)
        val etaMs = ((personalSeconds.last() - personalSecondsAt(progress)).coerceAtLeast(0.0) * paceFactor * 1000.0).roundToLong()
        return base.copy(nextManeuver = next?.first,
            distanceToNextManeuverMeters = next?.let { (it.second - progress).coerceAtLeast(0.0).roundToInt() },
            remainingDistanceMeters = remaining.roundToInt(), etaEpochMillis = if (!route.hasEta) null else saturatedAdd(epochMs, etaMs),
            navigationStatus = NavigationStatus.NAVIGATING)
    }
    fun pointAt(progress: Double): Pair<GeoPoint, Float> {
        val end = (1 until cumulative.size).firstOrNull { cumulative[it] >= progress } ?: cumulative.lastIndex
        val a = route.geometry[end - 1]; val b = route.geometry[end]
        val segment = cumulative[end] - cumulative[end - 1]
        val fraction = if (segment <= 0) 0.0 else ((progress - cumulative[end - 1]) / segment).coerceIn(0.0, 1.0)
        val position = when {
            fraction <= 0.0 -> a
            fraction >= 1.0 -> b
            else -> GeoPoint(a.latitude + (b.latitude - a.latitude) * fraction,
                wrappedLongitude(a.longitude + wrappedLongitude(b.longitude - a.longitude) * fraction))
        }
        val lat1 = Math.toRadians(a.latitude); val lat2 = Math.toRadians(b.latitude)
        val lon = Math.toRadians(wrappedLongitude(b.longitude - a.longitude))
        val bearing = ((Math.toDegrees(atan2(sin(lon) * cos(lat2), cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(lon))) + 360) % 360).toFloat()
        return position to bearing
    }
}
internal fun validPoint(point: GeoPoint) = point.latitude.isFinite() && point.longitude.isFinite() &&
    point.latitude in -90.0..90.0 && point.longitude in -180.0..180.0
private fun wrappedLongitude(value: Double): Double = ((value + 180) % 360 + 360) % 360 - 180
/** Farther than this from an imported route's first point, a road leg to it is prepended on start. */
const val IMPORTED_APPROACH_MIN_METERS = 150.0
fun needsApproach(position: GeoPoint, route: RouteResult): Boolean =
    route.geometry.isNotEmpty() && earthDistance(position, route.geometry.first()) > IMPORTED_APPROACH_MIN_METERS
/** Length of [route]'s geometry in metres, as measured by guidance. */
fun routeLength(route: RouteResult): Double = route.geometry.zipWithNext().sumOf { (a, b) -> earthDistance(a, b) }

/**
 * Off an imported route, passing within [radiusMeters] of a later point counts as having reached it:
 * returns the furthest such distance along [route] in the [windowMeters] after [fromMeters], or null.
 */
fun passedAlong(route: RouteResult, position: GeoPoint, fromMeters: Double, radiusMeters: Double = 100.0, windowMeters: Double = 3_000.0): Double? {
    var along = 0.0
    var passed: Double? = null
    route.geometry.forEachIndexed { i, point ->
        if (i > 0) along += earthDistance(route.geometry[i - 1], point)
        if (along > fromMeters + windowMeters) return passed
        if (along >= fromMeters && earthDistance(position, point) <= radiusMeters) passed = along
    }
    return passed
}

/**
 * The rest of [route] from its point nearest to [position] among those in the [windowMeters] after
 * [fromMeters] (never behind it), with maneuvers rebased and distance/duration prorated. Null when
 * only the final point is left.
 */
fun rejoinRemainder(route: RouteResult, position: GeoPoint, fromMeters: Double, windowMeters: Double = 10_000.0): RouteResult? {
    val cumulative = DoubleArray(route.geometry.size)
    for (i in 1 until route.geometry.size) cumulative[i] = cumulative[i - 1] + earthDistance(route.geometry[i - 1], route.geometry[i])
    val total = cumulative.last()
    val start = cumulative.indexOfFirst { it >= fromMeters }.takeIf { it >= 0 } ?: return null
    var best = start
    var bestDistance = Double.POSITIVE_INFINITY
    for (i in start until route.geometry.size) {
        if (cumulative[i] > fromMeters + windowMeters) break
        val distance = earthDistance(position, route.geometry[i])
        if (distance < bestDistance) { best = i; bestDistance = distance }
    }
    if (best >= route.geometry.lastIndex) return null
    if (best == 0) return route
    val share = if (total > 0) (total - cumulative[best]) / total else 0.0
    return route.copy(
        geometry = route.geometry.drop(best),
        maneuvers = route.maneuvers.filter { (it.beginShapeIndex ?: -1) >= best }.map {
            it.copy(beginShapeIndex = it.beginShapeIndex?.minus(best), endShapeIndex = it.endShapeIndex?.minus(best))
        },
        distanceMeters = (route.distanceMeters * share).roundToInt().coerceAtLeast(1),
        durationSeconds = (route.durationSeconds * share).roundToInt(),
    )
}
internal fun earthDistance(a: GeoPoint, b: GeoPoint): Double {
    val lat1 = Math.toRadians(a.latitude); val lat2 = Math.toRadians(b.latitude)
    val dlat = lat2 - lat1; val dlon = Math.toRadians(wrappedLongitude(b.longitude - a.longitude))
    val square = sin(dlat / 2).pow(2) + cos(lat1) * cos(lat2) * sin(dlon / 2).pow(2)
    return 6_371_000.0 * 2 * asin(sqrt(square.coerceIn(0.0, 1.0)))
}
private fun saturatedAdd(a: Long, nonnegative: Long): Long = if (a > Long.MAX_VALUE - nonnegative) Long.MAX_VALUE else a + nonnegative
