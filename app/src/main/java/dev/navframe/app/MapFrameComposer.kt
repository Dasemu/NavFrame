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
                    val icon = maneuverIcon(state.route, maneuver)
                    val direction = icon.direction.name
                    canvas.save()
                    canvas.translate(CARD_LEFT + 30f, (CARD_TOP + CARD_BOTTOM) / 2f)
                    canvas.scale(1.3f, 1.3f)
                    paint.apply { style = Paint.Style.STROKE; color = Color.WHITE; strokeWidth = 5f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
                    if (direction == "ARRIVAL") {
                        canvas.drawLine(-8f, 15f, -8f, -15f, paint)
                        canvas.drawPath(Path().apply { moveTo(-8f, -15f); lineTo(13f, -9f); lineTo(-8f, -2f) }, paint)
                    } else if (direction.contains("ROUNDABOUT")) drawRoundabout(canvas, paint, state.route?.let { route -> maneuver?.let { roundaboutExitAngle(route, it) } })
                    else if (direction.contains("UTURN") || direction.contains("U_TURN")) {
                        canvas.drawArc(-12f, -14f, 12f, 11f, 180f, 180f, false, paint)
                        canvas.drawLine(-12f, -2f, -12f, 15f, paint); canvas.drawLine(12f, -2f, 12f, 15f, paint)
                    } else drawTurn(canvas, paint, icon)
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
                state.speedCamera?.let { camera ->
                    // Speed-camera banner right under the maneuver card, so it never hides the turn or the distance.
                    val top = if (warning != null) CARD_TOP + 38f else CARD_BOTTOM + 5f
                    val bottom = top + RADAR_HEIGHT
                    paint.apply { color = dark; style = Paint.Style.FILL }
                    canvas.drawRoundRect(CARD_LEFT, top, CARD_RIGHT, bottom, 8f, 8f, paint)
                    paint.apply { color = RADAR_RED; style = Paint.Style.STROKE; strokeWidth = 2f }
                    canvas.drawRoundRect(CARD_LEFT + 1f, top + 1f, CARD_RIGHT - 1f, bottom - 1f, 8f, 8f, paint)
                    var textLeft = CARD_LEFT + 10f
                    camera.maxSpeedKmh?.let { limit ->
                        // Speed-limit sign: white disc, red ring, the limit in black.
                        val radius = RADAR_HEIGHT / 2f - 3f
                        val cx = CARD_LEFT + 6f + radius; val cy = (top + bottom) / 2f
                        paint.apply { color = Color.WHITE; style = Paint.Style.FILL }
                        canvas.drawCircle(cx, cy, radius, paint)
                        paint.apply { color = RADAR_RED; style = Paint.Style.STROKE; strokeWidth = 3.5f }
                        canvas.drawCircle(cx, cy, radius - 1.75f, paint)
                        paint.apply { style = Paint.Style.FILL; textAlign = Paint.Align.CENTER }
                        text("$limit", cx, cy + 4.5f, if (limit >= 100) 11f else 13f, Color.BLACK)
                        paint.textAlign = Paint.Align.LEFT
                        textLeft = cx + radius + 7f
                    }
                    text(fitted("Radar a ${camera.distanceMeters} m", 17f, CARD_RIGHT - textLeft - 8f), textLeft, (top + bottom) / 2f + 6f, 17f)
                }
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
    /**
     * Turn, fork, exit and merge arrows. The bold stroke is the path to take; a thin stroke is the road
     * left behind, so "keep right" and "take the exit" do not read as a right-angle turn.
     */
    private fun drawTurn(canvas: Canvas, paint: Paint, icon: ManeuverIcon) {
        val color = paint.color
        val width = paint.strokeWidth
        val side = when { icon.angle > 0f -> 1f; icon.angle < 0f -> -1f; else -> 0f }
        fun towards(x: Float, y: Float, angle: Float, length: Float): PointF {
            val radians = Math.toRadians(angle.toDouble())
            return PointF(x + length * kotlin.math.sin(radians).toFloat(), y - length * kotlin.math.cos(radians).toFloat())
        }
        fun thin(path: Path) {
            paint.apply { strokeWidth = 2.5f; this.color = Color.argb(150, 255, 255, 255) }
            canvas.drawPath(path, paint)
            paint.apply { strokeWidth = width; this.color = color }
        }
        fun arrow(x: Float, y: Float, angle: Float, length: Float) {
            val tip = towards(x, y, angle, length)
            val left = towards(tip.x, tip.y, angle + 145f, 7.5f)
            val right = towards(tip.x, tip.y, angle - 145f, 7.5f)
            canvas.drawPath(Path().apply { moveTo(x, y); lineTo(tip.x, tip.y); moveTo(left.x, left.y); lineTo(tip.x, tip.y); lineTo(right.x, right.y) }, paint)
        }
        when (icon.style) {
            ManeuverStyle.KEEP -> {
                // Fork: the branch not taken stays thin.
                val unused = if (side == 0f) listOf(-40f, 40f) else listOf(-side * 35f)
                unused.forEach { angle -> towards(0f, 3f, angle, 15f).let { end -> thin(Path().apply { moveTo(0f, 3f); lineTo(end.x, end.y) }) } }
                canvas.drawLine(0f, 15f, 0f, 3f, paint)
                arrow(0f, 3f, side * 35f, 17f)
            }
            ManeuverStyle.EXIT -> {
                // Slip road: the main road carries on thin, the exit peels off to its side.
                if (side != 0f) thin(Path().apply { moveTo(0f, 4f); lineTo(0f, -15f) })
                canvas.drawLine(0f, 15f, 0f, 4f, paint)
                arrow(0f, 4f, side * 45f, 16f)
            }
            ManeuverStyle.MERGE -> {
                // Joining road: come in from the opposite side and carry on straight.
                val from = if (side == 0f) 1f else -side
                thin(Path().apply { moveTo(0f, 15f); lineTo(0f, 2f) })
                canvas.drawLine(from * 11f, 15f, 0f, 2f, paint)
                arrow(0f, 2f, 0f, 17f)
            }
            else -> {
                // A sharp turn bends higher up so its tail does not run back into the stem.
                val sharp = kotlin.math.abs(icon.angle) > 100f
                val pivot = if (sharp) -11f else -1f
                canvas.drawLine(0f, 15f, 0f, pivot, paint)
                arrow(0f, pivot, icon.angle, if (sharp) 19f else 15f)
            }
        }
    }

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
        private val RADAR_RED = Color.rgb(222, 35, 35)
        private const val RADAR_HEIGHT = 30f
        private const val TRIP_PANEL_WIDTH = 168f
        private const val TRIP_PANEL_HEIGHT = 46
        private const val SPEED_RADIUS = 19f
        private val SPAIN = java.util.Locale.forLanguageTag("es-ES")
        private const val CREDIT_SIZE = 8.5f
        private const val CREDIT_LINE_HEIGHT = 10
    }
}
