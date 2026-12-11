package dev.navframe.app

import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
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
@Config(sdk = [34], qualifiers = "w360dp-h720dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class MainActivityFuelTest {
    class FuelActivity : MainActivity() {
        override fun createPhoneMap(savedState: Bundle?): PhoneMapView? = null
        override fun createFuelFinder() = FuelStationFinder(cacheDir, fetch = { _, _ -> MINISTRY.toByteArray() })
    }

    private fun children(view: View): List<View> = listOf(view) + if (view is ViewGroup) (0 until view.childCount).flatMap { children(view.getChildAt(it)) } else emptyList()

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun fuelButtonListsCheapestOpenStationsAndAddsAStop() {
        val controller = Robolectric.buildActivity(FuelActivity::class.java).create()
        try {
            val activity = controller.get()
            children(activity.window.decorView).first { it.contentDescription == "Buscar gasolineras abiertas y baratas" }.performClick()
            val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
            fun texts() = children(dialog.window!!.decorView).filterIsInstance<TextView>().map { it.text.toString() }
            // The finder parses on background dispatchers; wait for the list to render.
            val deadline = System.currentTimeMillis() + 10_000
            while (texts().none { it.contains(" €") } && System.currentTimeMillis() < deadline) { Thread.sleep(50); shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50)) }
            val texts = texts()
            val prices = texts.filter { it.contains(" €") }
            assertEquals(texts.toString(), listOf("1,399 €  Ballenoil", "1,459 €  Plenoil", "1,599 €  Repsol"), prices)
            assertTrue(texts.any { it.startsWith("3 gasolineras") })
            assertTrue(texts.any { it.contains("low-cost") })

            val decor = dialog.window!!.decorView
            decor.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.AT_MOST))
            decor.layout(0, 0, 360, decor.measuredHeight)
            val bitmap = android.graphics.Bitmap.createBitmap(360, decor.measuredHeight, android.graphics.Bitmap.Config.ARGB_8888)
            decor.draw(android.graphics.Canvas(bitmap))
            val directory = java.io.File(requireNotNull(System.getProperty("navframe.previewDir"))).apply { mkdirs() }
            java.io.File(directory, "fuel-stations-sheet.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }

            children(decor).first { it.contentDescription == "Añadir Ballenoil como parada" }.performClick()
            val stops = MainActivity::class.java.getDeclaredField("stops").apply { isAccessible = true }.get(activity) as RouteStops
            assertEquals("Ballenoil", stops.items.single().name)
        } finally { controller.destroy() }
    }

    companion object {
        private val MINISTRY = """{"ListaEESSPrecio":[
            {"Dirección":"CALLE URIA, 10","Localidad":"OVIEDO","Horario":"L-D: 24H","Latitud":"43,3620","Longitud (WGS84)":"-5,8500","PrecioProducto":"1,459","Rótulo":"PLENOIL","Tipo Venta":"P","IDEESS":"1"},
            {"Dirección":"AVENIDA DE GALICIA, 3","Localidad":"OVIEDO","Horario":"L-D: 24H","Latitud":"43,3650","Longitud (WGS84)":"-5,8600","PrecioProducto":"1,599","Rótulo":"REPSOL","Tipo Venta":"P","IDEESS":"2"},
            {"Dirección":"POLIGONO ESPIRITU SANTO","Localidad":"OVIEDO","Horario":"L-D: 24H","Latitud":"43,3800","Longitud (WGS84)":"-5,8200","PrecioProducto":"1,399","Rótulo":"BALLENOIL","Tipo Venta":"P","IDEESS":"3"}
        ],"ResultadoConsulta":"OK"}"""
    }
}
