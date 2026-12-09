package dev.navframe.app

import org.robolectric.RuntimeEnvironment
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppUpdaterTest {
    @get:Rule val folder = TemporaryFolder()

    private class Connection(url: String, private val status: Int, private val body: ByteArray) : HttpURLConnection(URL(url)) {
        override fun connect() { }
        override fun usingProxy() = false
        override fun disconnect() { }
        override fun getResponseCode() = status
        override fun getContentLengthLong() = body.size.toLong()
        override fun getInputStream(): InputStream = ByteArrayInputStream(body)
    }

    private val prefix = AppUpdateChecker.DOWNLOAD_PREFIX
    private fun release(tag: String, draft: Boolean = false, prerelease: Boolean = false, assets: List<String> = listOf("navframe-$tag.apk", "build-info.json", "SHA256SUMS.txt")) =
        """{"tag_name":"$tag","draft":$draft,"prerelease":$prerelease,"html_url":"https://github.com/Dasemu/NavFrame/releases/tag/$tag",
           "assets":[${assets.joinToString(",") { """{"name":"$it","browser_download_url":"$prefix$tag/$it"}""" }}]}"""
    private fun hex(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test fun newestAppReleaseIgnoresMapDataDraftsPrereleasesAndIncompleteAssets() {
        val list = JSONArray("[" + listOf(
            release("offline-gf-asturias-1.1"),
            release("app-v0.16.6-build-70-aaaaaaaaaaaa", draft = true),
            release("app-v0.16.6-build-71-bbbbbbbbbbbb", prerelease = true),
            release("app-v0.16.6-build-72-cccccccccccc", assets = listOf("navframe-app-v0.16.6-build-72-cccccccccccc.apk", "build-info.json")),
            release("app-v0.14.6-build-42-d5819d939c92"),
            release("app-v0.15.6-build-59-b1044c3369f4"),
        ).joinToString(",") + "]")
        val candidate = newestAppRelease(list)!!
        assertEquals("app-v0.15.6-build-59-b1044c3369f4", candidate.tag)
        assertEquals("${prefix}app-v0.15.6-build-59-b1044c3369f4/build-info.json", candidate.buildInfoUrl)
    }

    @Test fun assetsOutsideTheReleaseDownloadPathAreRejected() {
        val tag = "app-v0.15.6-build-59-b1044c3369f4"
        val json = release(tag).replace("$prefix$tag/navframe-$tag.apk", "https://example.test/navframe-$tag.apk")
        assertNull(newestAppRelease(JSONArray("[$json]")))
    }

    @Test fun checksumIsReadForTheExactApkName() {
        val sum = "a".repeat(64)
        val text = "${"b".repeat(64)}  build-info.json\n${sum.uppercase()} *navframe.apk\n"
        assertEquals(sum, checksumFor(text, "navframe.apk"))
        assertNull(checksumFor(text, "other.apk"))
    }

    @Test fun latestReadsVersionFromBuildInfoAndDownloadVerifiesTheApk() = runBlocking {
        val tag = "app-v0.16.6-build-70-0123456789ab"
        val apkName = "navframe-$tag.apk"
        val apk = "apk-bytes".toByteArray()
        val bodies = mapOf(
            AppUpdateChecker.RELEASES_URL to "[${release(tag)}]",
            "$prefix$tag/build-info.json" to """{"versionName":"0.16.6","versionCode":1000070}""",
            "$prefix$tag/SHA256SUMS.txt" to "${hex(apk)}  $apkName\n",
        ).mapValues { it.value.toByteArray() } + ("$prefix$tag/$apkName" to apk)
        val checker = AppUpdateChecker { url -> Connection(url, 200, bodies.getValue(url)) }
        val latest = checker.latest()!!
        assertEquals("0.16.6", latest.versionName)
        assertEquals(1000070L, latest.versionCode)
        val target = folder.root.resolve("updates/$apkName")
        assertArrayEquals(apk, checker.download(latest, target).readBytes())

        val tampered = AppUpdateChecker { url -> Connection(url, 200, "other".toByteArray()) }
        target.delete()
        try { tampered.download(latest, target); fail("A mismatching APK must be rejected") } catch (_: IOException) { }
        assertFalse(target.exists())
        assertFalse(java.io.File(target.path + ".part").exists())
    }

    @Test fun rateLimitedResponsesReportAnError() = runBlocking {
        val checker = AppUpdateChecker { url -> Connection(url, 403, ByteArray(0)) }
        try { checker.latest(); fail("HTTP 403 must fail") } catch (error: IOException) { assertTrue(error.message!!.contains("HTTP403")) }
    }

    @Test fun preferencesThrottleChecksAndPostponeOnlyTheOfferedVersion() {
        var now = 1_000_000_000L
        val preferences = AppUpdatePreferences(RuntimeEnvironment.getApplication()) { now }
        val release = AppRelease("0.16.6", 1000070, "", "a.apk", "", "")
        assertTrue(preferences.checkDue())
        preferences.markChecked()
        assertFalse(preferences.checkDue())
        now += AppUpdatePreferences.CHECK_INTERVAL_MS
        assertTrue(preferences.checkDue())

        assertFalse(preferences.shouldOffer(release, installedCode = 1000070))
        assertTrue(preferences.shouldOffer(release, installedCode = 26))
        preferences.postpone(release)
        assertFalse(preferences.shouldOffer(release, installedCode = 26))
        assertTrue(preferences.shouldOffer(release.copy(versionCode = 1000071), installedCode = 26))
        now += AppUpdatePreferences.POSTPONE_MS
        assertTrue(preferences.shouldOffer(release, installedCode = 26))
    }
}
