package dev.navframe.app

import dev.navframe.core.OPEN_METEO_ENDPOINT
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI

/**
 * One GET per prepared route to Open-Meteo (free, no key, CC BY 4.0). The URL carries only
 * grid-snapped route points built in core; no identifiers, headers beyond User-Agent, or cache.
 */
class OpenMeteoClient(private val openConnection: (String) -> HttpURLConnection = { URI(it).toURL().openConnection() as HttpURLConnection }) {
    suspend fun get(url: String): String {
        val uri = URI(url)
        require(url.startsWith("$OPEN_METEO_ENDPOINT?") && uri.userInfo == null && uri.fragment == null) { "URL de previsión no válida" }
        return withTimeout(20_000) {
            runInterruptible(Dispatchers.IO) {
                val http = openConnection(url)
                try {
                    http.requestMethod = "GET"
                    http.connectTimeout = 8_000; http.readTimeout = 10_000
                    http.instanceFollowRedirects = false
                    http.setRequestProperty("User-Agent", "NavFrame/${BuildConfig.VERSION_NAME} (Android)")
                    http.setRequestProperty("Accept", "application/json")
                    val status = http.responseCode
                    if (status != 200) throw IOException("Previsión no disponible (HTTP$status)")
                    val bytes = http.inputStream.use { input ->
                        val output = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (output.size() + count > 512 * 1024) throw IOException("Respuesta de previsión demasiado grande")
                            output.write(buffer, 0, count)
                        }
                        output.toByteArray()
                    }
                    bytes.toString(Charsets.UTF_8)
                } finally { http.disconnect() }
            }
        }
    }
}
