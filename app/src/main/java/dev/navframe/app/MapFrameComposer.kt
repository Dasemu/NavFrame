package dev.navframe.app

import android.graphics.*
import dev.navframe.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/** Native JPEG overlay, independent of a map SDK so its layout can be verified without GPU access. */
class MapFrameComposer {
    suspend fun compose(map: Bitmap?, marker: PointF?, state: NavigationState, mode: NavigationMode, attribution: String, unavailable: Boolean = false, failureCode: String? = null): TftFrame = withContext(Dispatchers.Default) {
        require(map == null || (map.width == WIDTH && map.height == HEIGHT)) { "Bitmap dimensions invalid" }
        val bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.rgb(13, 19, 25))
            map?.let { canvas.drawBitmap(it, 0f, 0f, null) }
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            fun text(value: String, x: Float, y: Float, size: Float, color: Int = Color.WHITE) {
                paint.apply { this.color = color; textSize = size; style = Paint.Style.FILL; typeface = Typeface.create("sans-serif", Typeface.BOLD) }
                canvas.drawText(value, x, y, paint)
            }
            fun fitted(value: String, size: Float, width: Float): String {
                paint.textSize = size
                if (paint.measureText(value) <= width) return value
                var result = value
                while (result.isNotEmpty() && paint.measureText("$result…") > width) result = result.dropLast(1)
                return if (result.isEmpty()) "" else "$result…"
            }

            val lost = state.navigationStatus == NavigationStatus.GPS_LOST
            val approximate = lost && state.accuracyMeters?.let { it.isFinite() && it > AndroidLocationProvider.GUIDANCE_ACCURACY_METERS && it <= AndroidLocationProvider.MAP_ACCURACY_METERS } == true
            val accent = Color.rgb(80, 227, 194)
            val guidanceVisible = state.route != null && state.navigationStatus != NavigationStatus.ROUTE_PREVIEW
            val preview = state.route != null && !guidanceVisible
            val topHeight = when { guidanceVisible -> 0; preview -> PREVIEW_HEIGHT; else -> STATUS_HEIGHT }
            val dark = Color.rgb(7, 12, 17)

            if (!guidanceVisible) {
                paint.color = dark
                canvas.drawRect(0f, 0f, WIDTH.toFloat(), topHeight.toFloat(), paint)
                val modeText = if (mode == NavigationMode.MAP_DEMO) "DEMO" else "GPS"
                val routeText = when {
                    approximate -> "POSICIÓN APROXIMADA"
                    lost -> "SIN SEÑAL GPS"
                    unavailable || map == null -> "MAPA NO DISPONIBLE"
                    state.route != null -> "RUTA"
                    else -> "MAPA"
                }
                text("$modeText · $routeText", 8f, 13f, 10f, if (lost || unavailable) Color.YELLOW else accent)
            }

            if (guidanceVisible) {
                // Maneuver card: only the turn icon and the distance to it, large enough to read at a glance.
                val warning = when {
                    unavailable || map == null -> "GUIADO EN ESPERA · SIN MAPA"
                    approximate -> "PRECISIÓN BAJA · guiado en espera"
                    lost -> "SIN GPS · esperando posición precisa"
                    state.navigationStatus == NavigationStatus.REROUTING -> "RECALCULANDO · espera nueva ruta"
                    state.navigationStatus == NavigationStatus.OFF_ROUTE -> "FUERA DE RUTA · revisa el recorrido"
                    state.navigationStatus == NavigationStatus.ARRIVED -> "HAS LLEGADO AL DESTINO"
                    else -> null
                }
                if (warning != null) {
                    paint.apply { color = dark; style = Paint.Style.FILL }
                    canvas.drawRoundRect(WARNING_CARD_LEFT, CARD_TOP, CARD_RIGHT, CARD_TOP + 34f, 10f, 10f, paint)
                    text(fitted(warning, 15f, CARD_RIGHT - WARNING_CARD_LEFT - 20f), WARNING_CARD_LEFT + 10f, CARD_TOP + 23f, 15f, if (state.navigationStatus == NavigationStatus.ARRIVED) accent else Color.YELLOW)
                } else {
                    paint.apply { color = CARD_COLOR; style = Paint.Style.FILL }
                    canvas.drawRoundRect(CARD_LEFT, CARD_TOP, CARD_RIGHT, CARD_BOTTOM, 10f, 10f, paint)
                    val imported = state.route?.let { it.imported && it.maneuvers.isEmpty() } == true
                    val maneuver = state.nextManeuver
                    val direction = maneuverDirection(maneuver?.type).name
                    canvas.save()
                    canvas.translate(CARD_LEFT + 30f, (CARD_TOP + CARD_BOTTOM) / 2f)
                    canvas.scale(1.3f, 1.3f)
                    canvas.rotate(if (direction.contains("LEFT")) -90f else if (direction.contains("RIGHT")) 90f else 0f)
                    paint.apply { style = Paint.Style.STROKE; color = Color.WHITE; strokeWidth = 5f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
                    val icon = Path().apply { moveTo(0f, 14f); lineTo(0f, -13f); moveTo(-10f, -3f); lineTo(0f, -13f); lineTo(10f, -3f) }
                    if (direction == "ARRIVAL") {
                        canvas.drawLine(-8f, 15f, -8f, -15f, paint)
                        canvas.drawPath(Path().apply { moveTo(-8f, -15f); lineTo(13f, -9f); lineTo(-8f, -2f) }, paint)
                    } else if (direction.contains("ROUNDABOUT")) drawRoundabout(canvas, paint, state.route?.let { route -> maneuver?.let { roundaboutExitAngle(route, it) } })
                    else if (direction.contains("UTURN") || direction.contains("U_TURN")) {
                        canvas.drawArc(-12f, -14f, 12f, 11f, 180f, 180f, false, paint)
                        canvas.drawLine(-12f, -2f, -12f, 15f, paint); canvas.drawLine(12f, -2f, 12f, 15f, paint)
                    } else canvas.drawPath(icon, paint)
                    canvas.restore()
                    paint.strokeCap = Paint.Cap.BUTT
                    val textLeft = CARD_LEFT + 64f
                    val textWidth = CARD_RIGHT - textLeft - 8f
                    if (imported) text(fitted("Sigue el trazado", 17f, textWidth), textLeft, CARD_TOP + 34f, 17f)
                    else {
                        val next = state.distanceToNextManeuverMeters?.let { formatDistance(it) } ?: "-- m"
                        val exit = maneuver?.roundaboutExitCount?.takeIf { direction == "ROUNDABOUT" }
                        if (exit == null) text(fitted(next, 32f, textWidth), textLeft, CARD_TOP + 41f, 32f)
                        else {
                            text(fitted(next, 28f, textWidth), textLeft, CARD_TOP + 30f, 28f)
                            text(fitted("$exit.ª salida", 15f, textWidth), textLeft, CARD_TOP + 49f, 15f)
                        }
                    }
                }
                if (mode == NavigationMode.MAP_DEMO) text("DEMO", CARD_RIGHT - 34f, CARD_BOTTOM + 14f, 11f, Color.YELLOW)
            } else if (preview) {
                val route = requireNotNull(state.route)
                val summary = if (route.imported && route.maneuvers.isEmpty()) "GPX · %.1f km · seguir trazado".format(java.util.Locale.ROOT, route.distanceMeters / 1000.0) else "PREVIA · %.1f km · %d min".format(java.util.Locale.ROOT, route.distanceMeters / 1000.0, (route.durationSeconds + 59) / 60)
                text(fitted(summary, 13f, 460f), 8f, 31f, 13f)
            }

            if (map != null && marker != null) drawMotorcycle(canvas, paint, marker.x, marker.y, lost, accent)

            if (unavailable || map == null) {
                paint.color = Color.rgb(7, 12, 17)
                canvas.drawRect(36f, 78f, 444f, 132f, paint)
                text(if (unavailable) "MAPA NO DISPONIBLE" else "ESPERANDO GPS", 50f, 101f, 21f)
                text(if (unavailable) "TFT: ${failureCode ?: "SDK"} · ${if (lost) "SIN GPS" else "Comprueba fuente"}" else "No se usa una posición ficticia", 50f, 121f, 13f)
            }

            // Credits stay visible, but consume only their actual wrapped lines.
            val creditPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = CREDIT_SIZE; typeface = Typeface.DEFAULT }
            val credits = wrap(attribution, creditPaint, WIDTH - 16f)
            val footer = (HEIGHT - credits.size * CREDIT_LINE_HEIGHT).coerceAtLeast(topHeight + MIN_MAP_HEIGHT)
            paint.apply { color = dark; style = Paint.Style.FILL }
            canvas.drawRect(0f, footer.toFloat(), WIDTH.toFloat(), HEIGHT.toFloat(), paint)

            var speedBottom = footer.toFloat()
            if (guidanceVisible) {
                // Trip panel, bottom right: time remaining large, then distance and arrival time.
                val valid = !lost && !unavailable && map != null && state.navigationStatus in setOf(NavigationStatus.NAVIGATING, NavigationStatus.ARRIVED)
                val eta = if (valid) state.etaEpochMillis else null
                val duration = eta?.let { formatDuration(it - System.currentTimeMillis()) } ?: "-- min"
                val remaining = if (valid) state.remainingDistanceMeters?.let { formatDistance(it) } ?: "-- km" else "-- km"
                val arrival = eta?.let { java.text.SimpleDateFormat("HH:mm", java.util.Locale.ROOT).format(java.util.Date(it)) } ?: "--:--"
                val panelTop = footer - TRIP_PANEL_HEIGHT
                paint.apply { color = dark; style = Paint.Style.FILL }
                val panelLeft = WIDTH - TRIP_PANEL_WIDTH
                canvas.drawRoundRect(panelLeft, panelTop.toFloat(), WIDTH + 12f, footer + 12f, 12f, 12f, paint)
                text(fitted(duration, 22f, TRIP_PANEL_WIDTH - 20f), panelLeft + 10f, panelTop + 23f, 22f, accent)
                text(fitted("$remaining · $arrival", 13f, TRIP_PANEL_WIDTH - 20f), panelLeft + 10f, panelTop + 40f, 13f)
                speedBottom = panelTop.toFloat()
            }
            // Current speed, small: the Yamaha panel already shows it in full size.
            if (map != null && !unavailable && !lost) {
                val cx = WIDTH - 8f - SPEED_RADIUS; val cy = speedBottom - 6f - SPEED_RADIUS
                paint.apply { color = dark; style = Paint.Style.FILL }
                canvas.drawCircle(cx, cy, SPEED_RADIUS, paint)
                paint.apply { color = accent; style = Paint.Style.STROKE; strokeWidth = 2f }
                canvas.drawCircle(cx, cy, SPEED_RADIUS, paint)
                paint.apply { style = Paint.Style.FILL; textAlign = Paint.Align.CENTER }
                text("${(state.speed.coerceAtLeast(0f) * 3.6f).roundToInt()}", cx, cy + 4f, 15f)
                text("km/h", cx, cy + 13f, 7f, Color.LTGRAY)
                paint.textAlign = Paint.Align.LEFT
            }
            credits.forEachIndexed { index, credit ->
                canvas.drawText(credit, 8f, footer + (index + 1) * CREDIT_LINE_HEIGHT.toFloat() - 2f, creditPaint)
            }
            val bytes = ByteArrayOutputStream().use { out -> check(bitmap.compress(Bitmap.CompressFormat.JPEG, 70, out)); out.toByteArray() }
            TftFrame(encodedBytes = bytes, timestampMs = System.currentTimeMillis())
        } finally { bitmap.recycle() }
    }

    /**
     * Roundabout icon in the maneuver card's local units, like the usual navigation glyph: a thin ring,
     * and the path to ride drawn thick — in from below, anticlockwise round the ring (right-hand traffic)
     * and out at [exitAngle] (clockwise from straight ahead) with an arrowhead. Without an angle only the
     * entry and the ring are drawn; the exit number is shown as text beside the icon.
     */
    private fun drawRoundabout(canvas: Canvas, paint: Paint, exitAngle: Float?) {
        val ring = 9f
        val color = paint.color
        paint.apply { strokeWidth = 2.5f; this.color = Color.argb(150, 255, 255, 255) }
        canvas.drawCircle(0f, 0f, ring, paint)
        paint.apply { strokeWidth = 4.5f; this.color = color }
        canvas.drawLine(0f, 19f, 0f, ring, paint)
        if (exitAngle == null) return
        // Canvas angles: 0° east, clockwise positive. Entry is at the bottom (90°); the exit sits at
        // exitAngle - 90°. Riding anticlockwise on screen means a negative sweep.
        var sweep = exitAngle - 180f
        if (sweep > -25f) sweep -= 360f
        canvas.drawArc(-ring, -ring, ring, ring, 90f, sweep, false, paint)
        canvas.save()
        canvas.rotate(exitAngle)
        canvas.drawLine(0f, -ring, 0f, -19f, paint)
        canvas.drawPath(Path().apply { moveTo(-5.5f, -13.5f); lineTo(0f, -19.5f); lineTo(5.5f, -13.5f) }, paint)
        canvas.restore()
    }

    /** Heading-up motorcycle seen from above and behind, centred on the projected rider position. */
    private fun drawMotorcycle(canvas: Canvas, paint: Paint, x: Float, y: Float, lost: Boolean, accent: Int) {
        val outline = Color.rgb(7, 12, 17)
        val body = if (lost) Color.GRAY else Color.WHITE
        canvas.save()
        canvas.translate(x, y)
        canvas.scale(1.25f, 1.25f)
        paint.apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; color = outline; strokeWidth = 7f }
        canvas.drawLine(-11f, -8f, 11f, -8f, paint)
        paint.apply { color = body; strokeWidth = 3.5f }
        canvas.drawLine(-11f, -8f, 11f, -8f, paint)
        paint.apply { style = Paint.Style.FILL; color = outline }
        canvas.drawRoundRect(-5.5f, -21f, 5.5f, -6f, 5f, 5f, paint)
        canvas.drawRoundRect(-6.5f, 3f, 6.5f, 19f, 6f, 6f, paint)
        canvas.drawRoundRect(-8.5f, -11f, 8.5f, 9f, 7f, 7f, paint)
        paint.color = Color.rgb(40, 44, 50)
        canvas.drawRoundRect(-3.5f, -19f, 3.5f, -8f, 3f, 3f, paint)
        canvas.drawRoundRect(-4.5f, 5f, 4.5f, 17f, 4f, 4f, paint)
        paint.color = body
        canvas.drawRoundRect(-6.5f, -9f, 6.5f, 7f, 6f, 6f, paint)
        paint.color = if (lost) Color.YELLOW else accent
        canvas.drawCircle(0f, 0f, 4.5f, paint)
        paint.strokeCap = Paint.Cap.BUTT
        canvas.restore()
    }

    private fun formatDistance(meters: Int): String = when {
        meters < 1000 -> "${(meters / 10) * 10} m"
        meters < 10_000 -> "%.1f km".format(SPAIN, meters / 1000.0)
        else -> "${(meters + 500) / 1000} km"
    }

    private fun formatDuration(millis: Long): String {
        val minutes = ((millis.coerceAtLeast(0) + 59_999) / 60_000).toInt()
        return if (minutes < 60) "$minutes min" else "%d h %02d min".format(SPAIN, minutes / 60, minutes % 60)
    }

    private fun wrap(value: String, paint: Paint, maxWidth: Float): List<String> {
        val lines = mutableListOf<String>()
        var line = ""
        for (character in value.trim().replace(Regex("\\s+"), " ")) {
            val next = line + character
            if (line.isNotEmpty() && paint.measureText(next) > maxWidth) { lines += line.trim(); line = character.toString() }
            else line = next
        }
        if (line.isNotEmpty()) lines += line
        return lines.ifEmpty { listOf("") }
    }

    companion object {
        const val WIDTH = 480
        const val HEIGHT = 240
        const val PREVIEW_HEIGHT = 36
        const val STATUS_HEIGHT = 20
        const val MIN_MAP_HEIGHT = 88
        // The guidance HUD sits on the right: the Yamaha dashboard overlays its own zoom buttons on the left.
        private const val CARD_RIGHT = WIDTH - 6f
        private const val CARD_LEFT = CARD_RIGHT - 190f
        private const val CARD_TOP = 6f
        private const val CARD_BOTTOM = 62f
        private const val WARNING_CARD_LEFT = WIDTH - 330f
        private val CARD_COLOR = Color.rgb(22, 128, 84)
        private const val TRIP_PANEL_WIDTH = 168f
        private const val TRIP_PANEL_HEIGHT = 46
        private const val SPEED_RADIUS = 19f
        private val SPAIN = java.util.Locale.forLanguageTag("es-ES")
        private const val CREDIT_SIZE = 8.5f
        private const val CREDIT_LINE_HEIGHT = 10
    }
}
