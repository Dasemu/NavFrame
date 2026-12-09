package dev.navframe.app

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import dev.navframe.core.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h720dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class UiPreviewTest {
    class PhoneWithoutGpu : MainActivity() { override fun createPhoneMap(savedState: Bundle?): PhoneMapView? = null }
    private fun texts(view: View): List<String> = (if (view is TextView) listOf(view.text.toString()) else emptyList()) + if (view is ViewGroup) (0 until view.childCount).flatMap { texts(view.getChildAt(it)) } else emptyList()
    private fun save(name: String) {
        val view = ShadowAlertDialog.getLatestAlertDialog().window!!.decorView
        view.measure(View.MeasureSpec.makeMeasureSpec(340, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.AT_MOST))
        view.layout(0, 0, 340, view.measuredHeight)
        val bitmap = android.graphics.Bitmap.createBitmap(340, view.measuredHeight.coerceAtLeast(1), android.graphics.Bitmap.Config.ARGB_8888)
        android.graphics.Canvas(bitmap).apply { drawColor(0xFF0D1319.toInt()); view.draw(this) }
        val directory = java.io.File(requireNotNull(System.getProperty("navframe.previewDir"))).apply { mkdirs() }
        java.io.File(directory, name).outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
    }
    @Test fun settingsAndAdvancedAreOrganisedAndHideServerFieldsFromMainSettings() {
        val activityController = Robolectric.buildActivity(PhoneWithoutGpu::class.java).create()
        val serviceController = Robolectric.buildService(TftService::class.java).create()
        val activity = activityController.get()
        fun invoke(name: String) = MainActivity::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(activity)
        try {
            MainActivity::class.java.getDeclaredField("service").apply { isAccessible = true }.set(activity, serviceController.get())
            invoke("showSettings")
            val settings = texts(ShadowAlertDialog.getLatestAlertDialog().window!!.decorView)
            save("phone-settings.png")
            listOf("NAVEGACIÓN", "PANTALLA DE LA MOTO", "MAPAS", "SISTEMA", "Avanzado").forEach { assertTrue(it, it in settings) }
            assertTrue(settings.none { it.contains("Valhalla") || it.contains("Nominatim") })
            invoke("showAdvanced")
            val advanced = texts(ShadowAlertDialog.getLatestAlertDialog().window!!.decorView)
            save("phone-advanced.png")
            assertTrue("Servidores y fuentes de mapa" in advanced)
            assertTrue(("Conectar simulador TFT" in advanced) == BuildConfig.DEBUG)
            invoke("showServers")
            assertTrue(texts(ShadowAlertDialog.getLatestAlertDialog().window!!.decorView).any { it.contains("Valhalla") })
            save("phone-servers.png")
        } finally { activityController.destroy(); serviceController.destroy() }
    }
    @Test fun routeSheetListsStopsAndMapPointSheetOffersActions() {
        val activityController = Robolectric.buildActivity(PhoneWithoutGpu::class.java).create()
        val activity = activityController.get()
        fun field(name: String) = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
        try {
            field("destination").set(activity, GeoPoint(43.53, -5.66)); field("destinationName").set(activity, "Playa de San Lorenzo, Gijón")
            field("stops").set(activity, RouteStops().add(RouteStop("Gasolinera Avilés", GeoPoint(43.55, -5.92))).add(RouteStop("Mirador del Fitu", GeoPoint(43.43, -5.21))))
            (field("routeInfo").get(activity) as TextView).text = "Vista previa · 84 km · 1 h 12 min · 2 paradas"
            MainActivity::class.java.getDeclaredMethod("showRouteSheet").apply { isAccessible = true }.invoke(activity)
            val sheet = texts(ShadowAlertDialog.getLatestAlertDialog().window!!.decorView)
            save("phone-route-stops.png")
            assertTrue("PARADAS" in sheet)
            assertTrue(sheet.any { it.contains("Mirador del Fitu") })
            MainActivity::class.java.getDeclaredMethod("showMapPointSheet", GeoPoint::class.java).apply { isAccessible = true }.invoke(activity, GeoPoint(43.36, -5.85))
            save("phone-map-point.png")
        } finally { activityController.destroy() }
    }
    @Test fun placesAreListRowsNotButtons() {
        val activityController = Robolectric.buildActivity(PhoneWithoutGpu::class.java).create()
        val activity = activityController.get()
        try {
            MainActivity::class.java.getDeclaredMethod("showPlaces").apply { isAccessible = true }.invoke(activity)
            val root = ShadowAlertDialog.getLatestAlertDialog().window!!.decorView
            fun buttons(view: View): List<Button> = (if (view is Button) listOf(view) else emptyList()) + if (view is ViewGroup) (0 until view.childCount).flatMap { buttons(view.getChildAt(it)) } else emptyList()
            assertTrue(buttons(root).any { it.text == "Ocultar marcadores" })
            assertTrue(texts(root).none { it.contains("línea recta") || it.contains("Elegir destino calcula") })
            save("phone-places.png")
        } finally { activityController.destroy() }
    }
}
