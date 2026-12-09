package dev.navframe.app

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest

/** A signed production build published as a GitHub Release by the Android workflow. */
data class AppRelease(val versionName: String, val versionCode: Long, val pageUrl: String, val apkName: String, val apkUrl: String, val apkSha256: String)

/** Release assets as listed by the GitHub API, before their metadata files are fetched. */
internal data class ReleaseCandidate(val tag: String, val pageUrl: String, val apkName: String, val apkUrl: String, val buildInfoUrl: String, val checksumsUrl: String)

/**
 * Finds the newest app release on GitHub and downloads its APK. Releases of offline map data share the
 * repository, so only `app-v…` tags carrying an APK, `build-info.json` and `SHA256SUMS.txt` qualify.
 */
class AppUpdateChecker(
    private val releasesUrl: String = RELEASES_URL,
    private val openConnection: (String) -> HttpURLConnection = { URI(it).toURL().openConnection() as HttpURLConnection },
) {
    /** Returns the newest published app release, or null when none is listed. */
    suspend fun latest(): AppRelease? = withContext(Dispatchers.IO) {
        val candidate = newestAppRelease(JSONArray(text(releasesUrl, 2_000_000))) ?: return@withContext null
        val info = JSONObject(text(candidate.buildInfoUrl, 64_000))
        val versionName = info.getString("versionName")
        val versionCode = info.getLong("versionCode")
        val sha256 = checksumFor(text(candidate.checksumsUrl, 64_000), candidate.apkName) ?: throw IOException("La release no publica la suma SHA-256 del APK")
        AppRelease(versionName, versionCode, candidate.pageUrl, candidate.apkName, candidate.apkUrl, sha256)
    }

    /** Downloads the APK to [target], reusing a verified copy, and deletes it if the SHA-256 does not match. */
    suspend fun download(release: AppRelease, target: File, progress: (Int) -> Unit = { }): File = withContext(Dispatchers.IO) {
        if (target.isFile && sha256(target) == release.apkSha256) return@withContext target
        target.parentFile?.mkdirs()
        val partial = File(target.path + ".part")
        try {
            val http = connect(release.apkUrl, "application/octet-stream")
            try {
                val total = http.contentLengthLong
                if (total > MAX_APK_BYTES) throw IOException("APK demasiado grande")
                http.inputStream.use { input ->
                    partial.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var copied = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            copied += count
                            if (copied > MAX_APK_BYTES) throw IOException("APK demasiado grande")
                            output.write(buffer, 0, count)
                            if (total > 0) progress((copied * 100 / total).toInt())
                        }
                    }
                }
            } finally { http.disconnect() }
            if (sha256(partial) != release.apkSha256) throw IOException("El APK descargado no coincide con su suma SHA-256")
            target.delete()
            if (!partial.renameTo(target)) throw IOException("No se pudo guardar el APK")
            target
        } finally { partial.delete() }
    }

    private suspend fun text(url: String, limit: Int): String {
        val http = connect(url, "application/json")
        try {
            val bytes = http.inputStream.use { input ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > limit) throw IOException("Respuesta de actualización demasiado grande")
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            return bytes.toString(Charsets.UTF_8)
        } finally { http.disconnect() }
    }

    private fun connect(url: String, accept: String): HttpURLConnection {
        val http = openConnection(url)
        try {
            http.requestMethod = "GET"
            http.connectTimeout = 10_000; http.readTimeout = 20_000
            http.setRequestProperty("User-Agent", "NavFrame/${BuildConfig.VERSION_NAME} (Android update check)")
            http.setRequestProperty("Accept", accept)
            val status = http.responseCode
            if (status != 200) throw IOException(if (status == 403 || status == 429) "GitHub limita las consultas (HTTP$status): prueba más tarde" else "Actualizaciones no disponibles (HTTP$status)")
            return http
        } catch (error: Exception) { http.disconnect(); throw error }
    }

    companion object {
        const val RELEASES_URL = "https://api.github.com/repos/Dasemu/NavFrame/releases?per_page=30"
        const val DOWNLOAD_PREFIX = "https://github.com/Dasemu/NavFrame/releases/download/"
        private const val MAX_APK_BYTES = 300L * 1024 * 1024
    }
}

private val APP_TAG = Regex("""^app-v(\d+)\.(\d+)\.(\d+)-build-(\d+)-[0-9a-f]+$""")

/** Picks the published app release with the highest workflow build number from a GitHub releases listing. */
internal fun newestAppRelease(releases: JSONArray): ReleaseCandidate? {
    var best: Pair<Long, ReleaseCandidate>? = null
    for (index in 0 until releases.length()) {
        val release = releases.optJSONObject(index) ?: continue
        if (release.optBoolean("draft") || release.optBoolean("prerelease")) continue
        val tag = release.optString("tag_name")
        val build = APP_TAG.matchEntire(tag)?.groupValues?.get(4)?.toLongOrNull() ?: continue
        val assets = release.optJSONArray("assets") ?: continue
        val urls = (0 until assets.length()).mapNotNull { assets.optJSONObject(it) }
            .associate { it.optString("name") to it.optString("browser_download_url") }
            .filterValues { it.startsWith(AppUpdateChecker.DOWNLOAD_PREFIX + tag + "/") }
        val apk = urls.keys.firstOrNull { it.startsWith("navframe-") && it.endsWith(".apk") } ?: continue
        val candidate = ReleaseCandidate(tag, release.optString("html_url"), apk, urls.getValue(apk), urls["build-info.json"] ?: continue, urls["SHA256SUMS.txt"] ?: continue)
        if (best == null || build > best.first) best = build to candidate
    }
    return best?.second
}

/** Reads the lowercase SHA-256 of [fileName] from `sha256sum` output. */
internal fun checksumFor(checksums: String, fileName: String): String? = checksums.lineSequence()
    .map { it.trim().split(Regex("\\s+"), limit = 2) }
    .firstOrNull { it.size == 2 && it[1].removePrefix("*") == fileName && it[0].matches(Regex("[0-9a-fA-F]{64}")) }
    ?.get(0)?.lowercase()

internal fun sha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/** Remembers when releases were last checked and which offered version the rider postponed. */
class AppUpdatePreferences(context: Context, private val clock: () -> Long = System::currentTimeMillis) {
    private val preferences = context.getSharedPreferences("app_updates", Context.MODE_PRIVATE)
    fun checkDue(): Boolean = clock() - preferences.getLong("last_check_ms", 0L) !in 0 until CHECK_INTERVAL_MS
    fun markChecked() { preferences.edit().putLong("last_check_ms", clock()).apply() }
    fun shouldOffer(release: AppRelease, installedCode: Long): Boolean {
        if (release.versionCode <= installedCode) return false
        if (preferences.getLong("postponed_code", -1L) != release.versionCode) return true
        return clock() - preferences.getLong("postponed_at_ms", 0L) !in 0 until POSTPONE_MS
    }
    fun postpone(release: AppRelease) { preferences.edit().putLong("postponed_code", release.versionCode).putLong("postponed_at_ms", clock()).apply() }

    companion object {
        const val CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000
        const val POSTPONE_MS = 24L * 60 * 60 * 1000
    }
}

/** Hands a verified APK to the system installer, which asks the rider to confirm the update. */
object AppUpdateInstaller {
    const val ACTION_STATUS = "dev.navframe.app.action.UPDATE_STATUS"

    fun install(context: Context, apk: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setAppPackageName(context.packageName) }
        val sessionId = installer.createSession(params)
        try {
            installer.openSession(sessionId).use { session ->
                session.openWrite("navframe.apk", 0, apk.length()).use { output ->
                    apk.inputStream().use { it.copyTo(output, 64 * 1024) }
                    session.fsync(output)
                }
                val status = Intent(context, MainActivity::class.java).setAction(ACTION_STATUS).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                // The installer fills in the status extras, so this PendingIntent must stay mutable.
                val pending = PendingIntent.getActivity(context, sessionId, status, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
                session.commit(pending.intentSender)
            }
        } catch (error: Exception) { installer.abandonSession(sessionId); throw error }
    }
}
