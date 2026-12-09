package dev.navframe.core

/** Parameters for a bearing-up, rider-following TFT renderer, independent of any map SDK. */
data class TftCameraParameters(
    val bearingDegrees: Float,
    val zoom: Double,
    /** Rider position as a fraction of the frame height, measured from the top. */
    val riderAnchorY: Float = 0.78f,
    /** Rider position as a fraction of the frame width; right of center while guidance panels sit on the left. */
    val riderAnchorX: Float = 0.5f,
    /** Perspective tilt; the road ahead stays visible further away than in a flat view. */
    val pitchDegrees: Double = 0.0,
)

/**
 * Wide enough to read the next bends before reaching them. [zoomOffset] is the rider's own
 * adjustment (handlebar or phone controls), added to the speed-based level.
 */
class TftCameraPolicy(private val zoomOffset: Double = 0.0) {
    fun parameters(state: NavigationState): TftCameraParameters {
        val kmh = state.speed.coerceAtLeast(0f) * 3.6f
        val approachingTurn = state.nextManeuver != null &&
            state.distanceToNextManeuverMeters?.let { it in 0..200 } == true
        val base = when {
            approachingTurn -> 15.0
            kmh < 30 -> 15.0
            kmh <= 70 -> 14.5
            else -> 14.0
        }
        val zoom = (base + zoomOffset.coerceIn(MIN_OFFSET, MAX_OFFSET)).coerceIn(12.0, 18.0)
        val guided = state.route != null && state.navigationStatus != NavigationStatus.ROUTE_PREVIEW
        return TftCameraParameters(normalizeBearing(state.bearing), zoom, riderAnchorX = if (guided) GUIDED_ANCHOR_X else 0.5f, pitchDegrees = PITCH_DEGREES)
    }
    companion object {
        const val PITCH_DEGREES = 58.0
        /** Keeps the rider clear of the left-hand maneuver card and trip panel. */
        const val GUIDED_ANCHOR_X = 0.38f
        const val ZOOM_STEP = 0.5
        const val MIN_OFFSET = -2.0
        const val MAX_OFFSET = 2.0
        fun stepOffset(current: Double, steps: Int): Double = (current + steps * ZOOM_STEP).coerceIn(MIN_OFFSET, MAX_OFFSET)
    }
}
