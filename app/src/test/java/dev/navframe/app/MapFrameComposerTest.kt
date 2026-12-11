package dev.navframe.app

import android.graphics.*
import dev.navframe.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Test fixtures verify overlay/encoding only; they do not claim to execute MapLibre's Android GPU renderer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MapFrameComposerTest {
    private fun decode(frame: TftFrame) = requireNotNull(BitmapFactory.decodeByteArray(frame.encodedBytes, 0, frame.encodedBytes.size))
    @Test fun preservesNativeMapPixelsAndProjectsMarkerAtSuppliedSnapshotPoint() = runBlocking {
        val map = Bitmap.createBitmap(480, 240, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(44, 60, 76)) }
        val state = NavigationState(speed = 8f, bearing = 40f, navigationStatus = NavigationStatus.NAVIGATING)
        try {
            val decoded = decode(MapFrameComposer().compose(map, PointF(240f, 151f), state, NavigationMode.MAP_DEMO, ConfiguredMapDataSource.DEFAULT_ATTRIBUTION))
            try {
                assertEquals(480, decoded.width); assertEquals(240, decoded.height)
                val pixel = decoded.getPixel(20, 90)
                assertTrue(kotlin.math.abs(Color.red(pixel) - 44) < 8)
                assertTrue(Color.red(decoded.getPixel(240, 144)) > 180)
            } finally { decoded.recycle() }
        } finally { map.recycle() }
    }
    @Test fun unavailableSourceDoesNotRepeatOldMapOrLiveSpeed() = runBlocking {
        val state = NavigationState(speed = 19f, bearing = 60f, navigationStatus = NavigationStatus.NAVIGATING)
        val composer = MapFrameComposer()
        val frame = composer.compose(null, null, state, NavigationMode.MAP_GPS, ConfiguredMapDataSource.DEFAULT_ATTRIBUTION, unavailable = true)
        val decoded = decode(frame)
        try { assertEquals(480, decoded.width); assertTrue(Color.red(decoded.getPixel(20, 50)) < 25) }
        finally { decoded.recycle() }
    }
    @Test fun guidedLayoutReservesMoreOfTheTftForTheMap() = runBlocking {
        val map = Bitmap.createBitmap(480, 240, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(44, 60, 76)) }
        try {
            val route = RouteResult(listOf(GeoPoint(43.36, -5.85), GeoPoint(43.365, -5.845)), emptyList(), 12000, 900)
            val state = NavigationState(route = route, nextManeuver = Maneuver("Gira a la derecha", 400, 10, 0, 1, 20),
                distanceToNextManeuverMeters = 400, navigationStatus = NavigationStatus.NAVIGATING)
            val decoded = decode(MapFrameComposer().compose(map, PointF(240f, 145f), state, NavigationMode.MAP_GPS, ConfiguredMapDataSource.DEFAULT_ATTRIBUTION))
            try {
                assertEquals(480, decoded.width); assertEquals(240, decoded.height)
                // The HUD sits on the right; the Yamaha dashboard draws its zoom buttons on the left.
                assertTrue("Map should be visible beside the maneuver card", Color.red(decoded.getPixel(180, 20)) > 35)
                assertTrue("Map should be visible below the maneuver card", Color.red(decoded.getPixel(470, 80)) > 35)
                assertTrue("Left edge stays clear for the dashboard zoom buttons", Color.red(decoded.getPixel(20, 150)) > 35)
                assertTrue("Map should remain visible left of the trip panel", Color.red(decoded.getPixel(180, 205)) > 35)
                assertTrue("Trip panel occupies the bottom right", Color.red(decoded.getPixel(330, 225)) < 25)
                assertTrue("Credits strip spans the bottom edge", Color.red(decoded.getPixel(470, 236)) < 25)
            } finally { decoded.recycle() }
        } finally { map.recycle() }
    }
    @Test fun longAttributionRemainsInsideFrameAndUsesMultipleLines() = runBlocking {
        val frame = MapFrameComposer().compose(null, null, NavigationState(), NavigationMode.MAP_GPS, "© Example map provider and its contributors · OpenFreeMap · © OpenMapTiles · © OpenStreetMap contributors")
        val decoded = decode(frame)
        try {
            var whitePixels = 0
            for (y in 215 until 240) for (x in 8 until 472) if (Color.red(decoded.getPixel(x, y)) > 160) whitePixels++
            assertTrue("Credits must remain visible after JPEG encoding", whitePixels > 150)
        } finally { decoded.recycle() }
    }    @Test fun routePreviewShowsPlannedTotalsWithoutCountdownOrInventedManeuver() = runBlocking {
        val map = Bitmap.createBitmap(480, 240, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(44, 60, 76)) }
        try {
            val route = RouteResult(listOf(GeoPoint(43.36, -5.85), GeoPoint(43.365, -5.845)), emptyList(), 12000, 900)
            val base = NavigationState(speed = 8f, bearing = 20f, navigationStatus = NavigationStatus.NAVIGATING)
            val composer = MapFrameComposer()
            val plain = decode(composer.compose(map, PointF(240f, 151f), base, NavigationMode.MAP_DEMO, ConfiguredMapDataSource.DEFAULT_ATTRIBUTION))
            val planned = decode(composer.compose(map, PointF(240f, 151f), base.copy(route = route, navigationStatus = NavigationStatus.ROUTE_PREVIEW), NavigationMode.MAP_DEMO, ConfiguredMapDataSource.DEFAULT_ATTRIBUTION))
            try {
                assertTrue(Color.red(plain.getPixel(470, 35)) > 35)
                assertTrue(Color.red(planned.getPixel(470, 35)) < 25)
                assertEquals(480, planned.width)
                assertTrue(Color.red(planned.getPixel(240, 144)) > 180)
            } finally { plain.recycle(); planned.recycle() }
        } finally { map.recycle() }
    }
    @Test fun guidanceHudExportsRealCanvasPreviewAndSuppressesStaleTurnOnSignalLoss(): Unit = runBlocking {
        val route = RouteResult(
            listOf(GeoPoint(43.36, -5.85), GeoPoint(43.365, -5.85), GeoPoint(43.365, -5.845)),
            listOf(Maneuver("Sal hacia el norte", 556, 1, 0, 1, 50), Maneuver("Gira a la derecha hacia Calle de prueba", 404, 10, 1, 2, 40), Maneuver("Has llegado", 0, 4, 2, 2)), 960, 90)
        val state = RouteDemo(route).stateAt(12_000, 1_800_000_000_000L)
        assertTrue(requireNotNull(state.distanceToNextManeuverMeters) in 380..450)
        val map = Bitmap.createBitmap(480, 240, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(map)
        canvas.drawColor(Color.rgb(23, 31, 40))
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(43, 53, 65); strokeWidth = 2f }
        for (x in 0..480 step 40) canvas.drawLine(x.toFloat(), 0f, x.toFloat(), 240f, p)
        for (y in 0..240 step 40) canvas.drawLine(0f, y.toFloat(), 480f, y.toFloat(), p)
        p.color = Color.rgb(73, 99, 122); p.strokeWidth = 17f
        canvas.drawLine(240f, 190f, 240f, 108f, p); canvas.drawLine(240f, 108f, 430f, 108f, p)
        p.color = Color.rgb(80, 227, 194); p.strokeWidth = 6f
        canvas.drawLine(240f, 190f, 240f, 108f, p); canvas.drawLine(240f, 108f, 430f, 108f, p)
        p.color = Color.LTGRAY; p.textSize = 11f
        canvas.drawText("BASE DE PRUEBA · NO TESELAS", 8f, 102f, p)
        try {
            val composer = MapFrameComposer()
            val guided = decode(composer.compose(map, PointF(240f, 150f), state, NavigationMode.MAP_DEMO, ConfiguredMapDataSource.DEFAULT_ATTRIBUTION))
            val lost = decode(composer.compose(map, PointF(240f, 150f), state.copy(navigationStatus = NavigationStatus.GPS_LOST), NavigationMode.MAP_GPS, ConfiguredMapDataSource.DEFAULT_ATTRIBUTION))
            val rerouting = decode(composer.compose(map, PointF(240f, 150f), state.copy(navigationStatus = NavigationStatus.REROUTING), NavigationMode.MAP_GPS, ConfiguredMapDataSource.DEFAULT_ATTRIBUTION))
            fun iconPixels(bitmap: Bitmap): Int {
                var count = 0
                for (y in 12..58) for (x in 290..336) {
                    val color = bitmap.getPixel(x, y)
                    if (Color.red(color) > 200 && Color.green(color) > 200 && Color.blue(color) > 200) count++
                }
                return count
            }
            try {
                assertTrue(iconPixels(guided) > 100)
                assertEquals(0, iconPixels(lost))
                assertEquals(0, iconPixels(rerouting))
                val directory = java.io.File(requireNotNull(System.getProperty("navframe.previewDir"))).apply { mkdirs() }
                java.io.File(directory, "guidance.png").outputStream().use { guided.compress(Bitmap.CompressFormat.PNG, 100, it) }
            } finally { guided.recycle(); lost.recycle(); rerouting.recycle() }
        } finally { map.recycle() }
        Unit
    }

    @Test fun speedCameraBannerSitsBelowTheManeuverCardWithoutCoveringIt() = runBlocking {
        val map = Bitmap.createBitmap(480, 240, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(44, 60, 76)) }
        val route = RouteResult(listOf(GeoPoint(43.36, -5.85), GeoPoint(43.365, -5.845)), emptyList(), 12000, 900)
        val state = NavigationState(route = route, nextManeuver = Maneuver("Gira a la derecha", 400, 10, 0, 1, 20),
            distanceToNextManeuverMeters = 400, navigationStatus = NavigationStatus.NAVIGATING, speed = 24f)
        val composer = MapFrameComposer()
        val plain = decode(composer.compose(map, PointF(182f, 187f), state, NavigationMode.MAP_GPS, ConfiguredMapDataSource.DEFAULT_ATTRIBUTION))
        val radar = decode(composer.compose(map, PointF(182f, 187f), state.copy(speedCamera = SpeedCameraAlert("n/1", 300, 90)), NavigationMode.MAP_GPS, ConfiguredMapDataSource.DEFAULT_ATTRIBUTION))
        try {
            fun close(a: Int, b: Int) = kotlin.math.abs(Color.red(a) - Color.red(b)) < 12 && kotlin.math.abs(Color.green(a) - Color.green(b)) < 12
            var changedCard = 0
            for (y in 6..62) for (x in 284..474) if (!close(plain.getPixel(x, y), radar.getPixel(x, y))) changedCard++
            assertEquals("Maneuver card must stay untouched", 0, changedCard)
            var red = 0
            for (y in 67..97) for (x in 284..474) { val c = radar.getPixel(x, y); if (Color.red(c) > 170 && Color.green(c) < 90 && Color.blue(c) < 90) red++ }
            assertTrue("Banner draws the red speed-limit ring and border", red > 150)
            assertTrue("Map stays visible beside the banner", close(radar.getPixel(180, 80), plain.getPixel(180, 80)))
            assertTrue("Map stays visible below the banner", close(radar.getPixel(470, 110), plain.getPixel(470, 110)))
            val directory = java.io.File(requireNotNull(System.getProperty("navframe.previewDir"))).apply { mkdirs() }
            java.io.File(directory, "speed-camera.png").outputStream().use { radar.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally { plain.recycle(); radar.recycle(); map.recycle() }
        Unit
    }

    @Test fun roundaboutShowsExitNumberAndDirection() = runBlocking {
        val map = Bitmap.createBitmap(480, 240, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(44, 60, 76)) }
        // Heading north into the roundabout, leaving west: third exit, about 90° to the left.
        val geometry = listOf(GeoPoint(43.360, -5.850), GeoPoint(43.361, -5.850), GeoPoint(43.3612, -5.8502), GeoPoint(43.3612, -5.8510))
        val roundabout = Maneuver("Toma la tercera salida", 80, 26, 1, 2, 10, roundaboutExitCount = 3)
        val route = RouteResult(geometry, listOf(Maneuver("Sal", 100, 1, 0, 1, 10), roundabout, Maneuver("Sal de la rotonda", 60, 27, 2, 3, 5), Maneuver("Llegada", 0, 4, 3, 3, 0)), 300, 30)
        assertEquals(-90f, requireNotNull(roundaboutExitAngle(route, roundabout)), 15f)
        val state = NavigationState(route = route, nextManeuver = roundabout, distanceToNextManeuverMeters = 120, navigationStatus = NavigationStatus.NAVIGATING)
        val decoded = decode(MapFrameComposer().compose(map, PointF(182f, 187f), state, NavigationMode.MAP_GPS, ConfiguredMapDataSource.DEFAULT_ATTRIBUTION))
        try {
            var white = 0
            for (y in 12..58) for (x in 290..336) { val c = decoded.getPixel(x, y); if (Color.red(c) > 200 && Color.green(c) > 200 && Color.blue(c) > 200) white++ }
            assertTrue(white > 80)
            val directory = java.io.File(requireNotNull(System.getProperty("navframe.previewDir"))).apply { mkdirs() }
            java.io.File(directory, "roundabout.png").outputStream().use { decoded.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally { decoded.recycle(); map.recycle() }
        Unit
    }
    @Test fun forksExitsAndMergesDoNotDrawTheRightTurnArrow() = runBlocking {
        val map = Bitmap.createBitmap(480, 240, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(44, 60, 76)) }
        val geometry = listOf(GeoPoint(43.360, -5.850), GeoPoint(43.361, -5.850), GeoPoint(43.362, -5.850))
        // Turn right, slight right, sharp right, keep right, keep left, keep straight, exit right, ramp left, merge right, continue.
        val types = listOf(10, 9, 11, 23, 24, 22, 20, 19, 37, 8)
        val icons = types.map { type ->
            // No shape indices: each icon is drawn at its type's nominal angle.
            val maneuver = Maneuver("Maniobra $type", 100, type)
            val state = NavigationState(route = RouteResult(geometry, listOf(maneuver), 200, 20), nextManeuver = maneuver,
                distanceToNextManeuverMeters = 300, navigationStatus = NavigationStatus.NAVIGATING)
            val decoded = decode(MapFrameComposer().compose(map, PointF(182f, 187f), state, NavigationMode.MAP_GPS, ConfiguredMapDataSource.DEFAULT_ATTRIBUTION))
            try { Bitmap.createBitmap(decoded, 290, 10, 50, 50) } finally { decoded.recycle() }
        }
        try {
            fun white(icon: Bitmap) = (0 until 50).flatMap { y -> (0 until 50).map { x -> icon.getPixel(x, y) } }
                .map { Color.red(it) > 200 && Color.green(it) > 200 && Color.blue(it) > 200 }
            fun differing(a: Bitmap, b: Bitmap) = white(a).zip(white(b)).count { (p, q) -> p != q }
            val right = icons[0]
            for (index in 1 until icons.size) assertTrue("type ${types[index]} must not look like a right turn", differing(right, icons[index]) > 40)
            val sheet = Bitmap.createBitmap(50 * icons.size, 50, Bitmap.Config.ARGB_8888)
            Canvas(sheet).apply { icons.forEachIndexed { index, icon -> drawBitmap(icon, index * 50f, 0f, null) } }
            val directory = java.io.File(requireNotNull(System.getProperty("navframe.previewDir"))).apply { mkdirs() }
            java.io.File(directory, "maneuver_icons.png").outputStream().use { sheet.compress(Bitmap.CompressFormat.PNG, 100, it) }
            sheet.recycle()
        } finally { icons.forEach(Bitmap::recycle); map.recycle() }
        Unit
    }
}
