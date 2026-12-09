package dev.navframe.app

import dev.navframe.core.GeoPoint
import java.util.Locale

private val SPAIN = Locale("es", "ES")

/** Spain-style coordinates: decimal comma, five decimals, semicolon between latitude and longitude. */
fun formatCoordinates(point: GeoPoint): String = String.format(SPAIN, "%.5f; %.5f", point.latitude, point.longitude)

/** Default name for a point picked on the map when no offline place is nearby. */
fun mapPointName(point: GeoPoint): String = "Punto en el mapa (${formatCoordinates(point)})"

/** An offline place counts as "the" picked point only when the rider pressed practically on it. */
const val MAP_POINT_PLACE_RADIUS_METERS = 100.0
