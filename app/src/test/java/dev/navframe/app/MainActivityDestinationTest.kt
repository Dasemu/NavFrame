package dev.navframe.app

import android.os.Bundle
import android.os.Looper
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.view.View
import android.view.ViewGroup
import dev.navframe.core.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class MainActivityDestinationTest {
    class PhoneWithoutGpu : MainActivity() { override fun createPhoneMap(savedState: Bundle?): PhoneMapView? = null }
    class RecenterTestActivity : MainActivity() {
        var reliable = false
        var recenterCalls = 0
        override fun createPhoneMap(savedState: Bundle?): PhoneMapView? = null
        override fun hasReliablePosition() = reliable
        override fun recenterPhoneMap() { recenterCalls++ }
    }
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Config(sdk = [34], qualifiers = "w360dp-h720dp-mdpi")
    @Test fun exportsCompactPhoneLayoutWithPlaceholderMap() {
        val controller = Robolectric.buildActivity(PhoneWithoutGpu::class.java).create()
        try {
            val activity = controller.get()
            val view = activity.findViewById<View>(android.R.id.content)
            view.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, 360, 720)
            val bitmap = android.graphics.Bitmap.createBitmap(360, 720, android.graphics.Bitmap.Config.ARGB_8888)
            view.draw(android.graphics.Canvas(bitmap))
            val directory = java.io.File(requireNotNull(System.getProperty("navframe.previewDir"))).apply { mkdirs() }
            java.io.File(directory, "phone-layout-placeholder.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            assertTrue(view.height > 0)
            fun field(name: String) = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
            field("destinationName").set(activity, "Destino de ejemplo")
            (field("routeInfo").get(activity) as android.widget.TextView).text = "Vista previa · 12,4 km · 18 min estimados"
            MainActivity::class.java.getDeclaredMethod("showRouteSheet").apply { isAccessible = true }.invoke(activity)
            val dialogView = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog().window!!.decorView
            dialogView.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(440, View.MeasureSpec.AT_MOST))
            dialogView.layout(0, 0, 360, dialogView.measuredHeight)
            val canvas = android.graphics.Canvas(bitmap)
            canvas.save(); canvas.translate(0f, (720 - dialogView.height).toFloat()); dialogView.draw(canvas); canvas.restore()
            java.io.File(directory, "phone-route-sheet-placeholder.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        } finally { controller.destroy() }
    }
    @Test fun editingQueryClearsChosenCoordinatesAndCannotRecalculateOldDestination() {
        val activityController = Robolectric.buildActivity(PhoneWithoutGpu::class.java).create()
        val serviceController = Robolectric.buildService(TftService::class.java).create()
        val activity = activityController.get()
        val service = serviceController.get()
        val route = RouteResult(listOf(GeoPoint(43.36, -5.85), GeoPoint(43.37, -5.85)), emptyList(), 1112, 120)
        var requests = 0
        service.routingEngineFactory = { object : RoutingEngine {
            override suspend fun calculateRoute(origin: GeoPoint, destination: GeoPoint, options: RouteOptions): RouteResult { requests++; return route }
            override suspend fun recalculateRoute(origin: GeoPoint, previousRoute: RouteResult, options: RouteOptions) = route
        } }
        service.mapRenderOverride = { _, _ -> TftFrame(encodedBytes = byteArrayOf(1), timestampMs = 0) }
        fun field(name: String) = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
        fun children(view: View): List<View> = listOf(view) + if (view is ViewGroup) (0 until view.childCount).flatMap { children(view.getChildAt(it)) } else emptyList()
        try {
            field("service").set(activity, service)
            MainActivity::class.java.getDeclaredMethod("observeService").apply { isAccessible = true }.invoke(activity)
            field("destination").set(activity, route.geometry.last())
            service.calculateRoute(route.geometry.last(), true, "https://example.test/route")
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            assertEquals(1, requests)
            (field("searchQuery").get(activity) as EditText).setText("Una dirección nueva")
            assertNull(field("destination").get(activity))
            (field("origin").get(activity) as Spinner).setSelection(1)
            MainActivity::class.java.getDeclaredMethod("calculateRoute").apply { isAccessible = true }.invoke(activity)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            assertEquals(1, requests)
            assertNull(service.navigationState.value.route)
        } finally { activityController.destroy(); serviceController.destroy() }
    }
    @Test fun recenterButtonRequiresFreshGpsAndRepeatedNoticeReplacesItsTimer() {
        val activityController = Robolectric.buildActivity(RecenterTestActivity::class.java).create()
        val serviceController = Robolectric.buildService(TftService::class.java).create()
        val activity = activityController.get()
        val service = serviceController.get()
        shadowOf(org.robolectric.RuntimeEnvironment.getApplication()).grantPermissions(android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_COARSE_LOCATION)
        fun field(name: String) = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
        // Locate through its accessible label, as a UI test would.
        fun children(view: View): List<View> = listOf(view) + if (view is ViewGroup) (0 until view.childCount).flatMap { children(view.getChildAt(it)) } else emptyList()
        val recenter = children(activity.window.decorView).first { it.contentDescription == "Centrar en mi posición y seguir el mapa" }
        try {
            field("service").set(activity, service)
            recenter.performClick()
            val notice = field("positionNotice").get(activity) as android.widget.TextView
            assertEquals(0, activity.recenterCalls)
            assertEquals(View.VISIBLE, notice.visibility)
            assertTrue(notice.text.toString().contains("GPS"))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1500))
            recenter.performClick()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1200))
            assertEquals(View.VISIBLE, notice.visibility)
            // The first tap's timer would have expired now; the second tap replaced it.
            activity.reliable = true
            recenter.performClick()
            assertEquals(1, activity.recenterCalls)
            assertEquals(View.GONE, notice.visibility)
        } finally { activityController.destroy(); serviceController.destroy() }
    }
    @Test fun choosingLocalPlaceFromItsRealDetailDialogCalculatesPreviewWithoutStartingGuidance() {
        val activityController = Robolectric.buildActivity(PhoneWithoutGpu::class.java).create()
        val serviceController = Robolectric.buildService(TftService::class.java).create()
        val activity = activityController.get()
        val service = serviceController.get()
        val place = OfflinePlace("n/123", "Taller de prueba", PlaceCategory.WORKSHOP, GeoPoint(43.37, -5.85), openingHours = "Mo-Fr 09:00-18:00")
        var requested: GeoPoint? = null
        service.routingEngineFactory = { object : RoutingEngine {
            override suspend fun calculateRoute(origin: GeoPoint, destination: GeoPoint, options: RouteOptions): RouteResult {
                requested = destination
                kotlinx.coroutines.delay(50)
                return RouteResult(listOf(origin, destination), emptyList(), 1000, 120)
            }
            override suspend fun recalculateRoute(origin: GeoPoint, previousRoute: RouteResult, options: RouteOptions) = previousRoute
        } }
        service.mapRenderOverride = { _, _ -> TftFrame(encodedBytes = byteArrayOf(1), timestampMs = 0) }
        fun field(name: String) = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
        try {
            field("service").set(activity, service)
            MainActivity::class.java.getDeclaredMethod("observeService").apply { isAccessible = true }.invoke(activity)
            (field("origin").get(activity) as Spinner).setSelection(1)
            MainActivity::class.java.getDeclaredMethod("showPlaceDetails", OfflinePlace::class.java).apply { isAccessible = true }.invoke(activity, place)
            val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
            assertNull(requested)
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
            assertEquals(place.position, requested)
            assertEquals(place.position, field("destination").get(activity))
            assertEquals(place.name, (field("searchQuery").get(activity) as EditText).text.toString())
            assertTrue(service.routeInfo.value.contains("Vista previa"))
            assertFalse(service.hasActiveGuidance())
            val sheet = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
            assertTrue(sheet.isShowing)
            fun children(view: View): List<View> = listOf(view) + if (view is ViewGroup) (0 until view.childCount).flatMap { children(view.getChildAt(it)) } else emptyList()
            val start = children(sheet.window!!.decorView).filterIsInstance<Button>().first { it.text.toString() == "Iniciar" }
            assertTrue(service.hasPreparedRoute())
            // A real press starts the prepared route; STOP clears its geometry.
            assertTrue(start.isEnabled)
            start.performClick()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            assertTrue(service.hasActiveGuidance())
            assertFalse(sheet.isShowing)
            val replacement = GeoPoint(43.38, -5.86)
            MainActivity::class.java.getDeclaredMethod("chooseDestination", GeoPoint::class.java, String::class.java, String::class.java).apply { isAccessible = true }.invoke(activity, replacement, "Nuevo lugar", "© OpenStreetMap contributors")
            val replacementSheet = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
            val replacementStart = children(replacementSheet.window!!.decorView).filterIsInstance<Button>().first { it.text.toString() == "Iniciar" }
            assertFalse(replacementStart.isEnabled)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1500))
            assertTrue(replacementSheet.isShowing)
            assertTrue(service.hasActiveGuidance())
            assertTrue(replacementStart.isEnabled)
            val stop = field("stopButton").get(activity) as Button
            stop.performClick()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            assertFalse(service.hasActiveGuidance())
            assertNull(service.navigationState.value.route)
            assertEquals(View.GONE, stop.visibility)
        } finally { activityController.destroy(); serviceController.destroy() }
    }


    @Test fun stopsCanBeAddedReorderedRemovedAndAreRoutedThroughInOrder() {
        val activityController = Robolectric.buildActivity(PhoneWithoutGpu::class.java).create()
        val serviceController = Robolectric.buildService(TftService::class.java).create()
        val activity = activityController.get()
        val service = serviceController.get()
        val origin = DemoNavigation.stateAt(0).position
        val destination = GeoPoint(43.40, -5.80)
        val first = GeoPoint(43.37, -5.84)
        val second = GeoPoint(43.38, -5.82)
        val requests = mutableListOf<List<GeoPoint>>()
        service.routingEngineFactory = { object : RoutingEngine {
            override suspend fun calculateRoute(origin: GeoPoint, destination: GeoPoint, options: RouteOptions): RouteResult {
                requests += listOf(origin, destination)
                return RouteResult(listOf(origin, destination), emptyList(), 1000, 100, destination = destination)
            }
            override suspend fun recalculateRoute(origin: GeoPoint, previousRoute: RouteResult, options: RouteOptions) = error("Unexpected")
            override suspend fun calculateRouteThrough(stops: List<GeoPoint>, options: RouteOptions): RouteResult {
                requests += stops
                return RouteResult(stops, emptyList(), 1000, 100, destination = stops.last())
            }
        } }
        service.mapRenderOverride = { _, _ -> TftFrame(encodedBytes = byteArrayOf(1), timestampMs = 0) }
        fun field(name: String) = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
        fun children(view: View): List<View> = listOf(view) + if (view is ViewGroup) (0 until view.childCount).flatMap { children(view.getChildAt(it)) } else emptyList()
        fun sheet() = children(org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog().window!!.decorView)
        fun click(description: String) = sheet().first { it.contentDescription == description || (it is Button && it.text == description) }.performClick()
        fun addStop(point: GeoPoint, name: String) = MainActivity::class.java.getDeclaredMethod("addStop", GeoPoint::class.java, String::class.java).apply { isAccessible = true }.invoke(activity, point, name)
        fun tick() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        try {
            field("service").set(activity, service)
            MainActivity::class.java.getDeclaredMethod("observeService").apply { isAccessible = true }.invoke(activity)
            (field("origin").get(activity) as Spinner).setSelection(1)
            field("destination").set(activity, destination); field("destinationName").set(activity, "Meta")
            addStop(first, "Primera"); tick()
            assertEquals(listOf(listOf(origin, first, destination)), requests)
            addStop(second, "Segunda"); tick()
            assertEquals(listOf(origin, first, second, destination), requests.last())
            click("Subir parada 2"); tick()
            assertEquals(listOf(origin, second, first, destination), requests.last())
            click("Quitar parada 1"); tick()
            assertEquals(listOf(origin, first, destination), requests.last())
            click("Quitar parada 1"); tick()
            assertEquals(listOf(origin, destination), requests.last())
        } finally { activityController.destroy(); serviceController.destroy() }
    }
    @Test fun longPressSheetOffersDestinationAndOnlyOffersStopWhenRouteExists() {
        val controller = Robolectric.buildActivity(PhoneWithoutGpu::class.java).create()
        val activity = controller.get()
        fun field(name: String) = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
        fun children(view: View): List<View> = listOf(view) + if (view is ViewGroup) (0 until view.childCount).flatMap { children(view.getChildAt(it)) } else emptyList()
        fun labels() = children(org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog().window!!.decorView).filterIsInstance<Button>().map { it.text.toString() }
        val sheet = MainActivity::class.java.getDeclaredMethod("showMapPointSheet", GeoPoint::class.java).apply { isAccessible = true }
        try {
            sheet.invoke(activity, GeoPoint(43.36, -5.85))
            assertTrue(labels().contains("Ir aquí"))
            assertFalse(labels().contains("Añadir parada"))
            field("destination").set(activity, GeoPoint(43.4, -5.8))
            sheet.invoke(activity, GeoPoint(43.36, -5.85))
            assertTrue(labels().containsAll(listOf("Ir aquí", "Añadir parada")))
        } finally { controller.destroy() }
    }
    @Test fun mapPointNamesUseSpainFormat() {
        assertEquals("Punto en el mapa (43,36000; -5,85000)", mapPointName(GeoPoint(43.36, -5.85)))
    }
    @Test fun closingSheetWhileStartWaitsForPreciseGpsCancelsStartAndClearingQueryRemovesRoute() {
        val activityController = Robolectric.buildActivity(PhoneWithoutGpu::class.java).create()
        val serviceController = Robolectric.buildService(TftService::class.java).create()
        val activity = activityController.get()
        val service = serviceController.get()
        val application = org.robolectric.RuntimeEnvironment.getApplication()
        shadowOf(application).grantPermissions(android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_COARSE_LOCATION)
        val manager = application.getSystemService(android.location.LocationManager::class.java)
        shadowOf(manager).setProviderEnabled(android.location.LocationManager.GPS_PROVIDER, true)
        fun tick(ms: Long = 100) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        fun fix(accuracy: Float) = shadowOf(manager).simulateLocation(android.location.Location(android.location.LocationManager.GPS_PROVIDER).apply {
            latitude = 43.36; longitude = -5.85; this.accuracy = accuracy
            time = System.currentTimeMillis(); elapsedRealtimeNanos = android.os.SystemClock.elapsedRealtimeNanos()
        })
        val destination = GeoPoint(43.37, -5.85)
        service.routingEngineFactory = { object : RoutingEngine {
            override suspend fun calculateRoute(origin: GeoPoint, destination: GeoPoint, options: RouteOptions) = RouteResult(listOf(origin, destination), emptyList(), 1112, 120)
            override suspend fun recalculateRoute(origin: GeoPoint, previousRoute: RouteResult, options: RouteOptions) = previousRoute
        } }
        service.mapRenderOverride = { _, _ -> TftFrame(encodedBytes = byteArrayOf(1), timestampMs = 0) }
        fun field(name: String) = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
        val action = MainActivity::class.java.declaredClasses.first { it.simpleName == "Action" }
        val perform = MainActivity::class.java.getDeclaredMethod("perform", action).apply { isAccessible = true }
        fun routeStarts() = generateSequence { shadowOf(activity).nextStartedService }.count { it.action == TftService.ACTION_ROUTE_GPS }
        try {
            field("service").set(activity, service)
            MainActivity::class.java.getDeclaredMethod("observeService").apply { isAccessible = true }.invoke(activity)
            service.setPhoneVisible(true); tick()
            fix(60f); tick() // Fresh enough to route from, too coarse to start guidance.
            MainActivity::class.java.getDeclaredMethod("chooseDestination", GeoPoint::class.java, String::class.java, String::class.java).apply { isAccessible = true }
                .invoke(activity, destination, "Destino de prueba", "© OpenStreetMap contributors")
            tick(500)
            assertTrue(service.hasPreparedRoute())
            assertNotNull(service.navigationState.value.route)
            val loading = field("routeLoading").get(activity) as View
            assertEquals(View.GONE, loading.visibility)

            perform.invoke(activity, action.enumConstants.first { (it as Enum<*>).name == "ROUTE" })
            tick()
            assertEquals(View.VISIBLE, loading.visibility)
            org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog().dismiss(); tick()
            assertEquals(View.GONE, loading.visibility)

            fix(5f); tick(1000) // A cancelled start must not begin once GPS becomes precise.
            assertEquals(0, routeStarts())
            assertFalse(service.hasActiveGuidance())

            (field("searchQuery").get(activity) as EditText).setText(""); tick()
            assertNull(service.navigationState.value.route)
            assertFalse(service.hasPreparedRoute())
        } finally { activityController.destroy(); serviceController.destroy() }
    }
}
