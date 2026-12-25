package app.gaku.updater

import android.content.Context
import android.content.pm.ApplicationInfo
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.io.File
import java.lang.reflect.Proxy
import java.security.MessageDigest

@RunWith(JUnit4::class)
class UpdateManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var mockServer: MockWebServer
    private lateinit var updateManager: UpdateManager
    private lateinit var dummyContext: Context
    private lateinit var dummyBaseApk: File

    @Before
    fun setUp() {
        mockServer = MockWebServer()
        mockServer.start()

        dummyBaseApk = tempFolder.newFile("base.apk").apply {
            writeText("DUMMY_BASE_APK_V3.0.0-alpha2")
        }

        val appInfo = ApplicationInfo().apply {
            sourceDir = dummyBaseApk.absolutePath
        }

        dummyContext = object : android.content.ContextWrapper(null) {
            override fun getApplicationInfo(): ApplicationInfo = appInfo
            override fun getCacheDir(): File = tempFolder.root
            override fun getPackageName(): String = "app.gaku.reader"
        }

        updateManager = UpdateManager(
            context = dummyContext,
            httpClient = OkHttpClient.Builder().build(),
        )
    }

    @After
    fun tearDown() {
        mockServer.shutdown()
    }

    @Test
    fun testObtainiumDeepLinkUri() {
        val expected = "obtainium://app/https://github.com/ExecuteOrd66/Gaku-redone"
        assertEquals(expected, UpdateManager.OBTAINIUM_DEEP_LINK)
    }

    @Test
    fun testParseGitHubReleaseJson() {
        val json = """
        {
          "tag_name": "v3.0.0-alpha3",
          "name": "Gaku v3.0.0-alpha3: Fast Immersion Updates",
          "body": "## Changelog\n- In-app bsdiff delta updates\n- Full Obtainium compatibility",
          "html_url": "https://github.com/ExecuteOrd66/Gaku-redone/releases/tag/v3.0.0-alpha3",
          "assets": [
            {
              "name": "Gaku-v3.0.0-alpha3-arm64-v8a.apk",
              "browser_download_url": "https://github.com/ExecuteOrd66/Gaku-redone/releases/download/v3.0.0-alpha3/Gaku-v3.0.0-alpha3-arm64-v8a.apk",
              "size": 63320000,
              "content_type": "application/vnd.android.package-archive"
            },
            {
              "name": "Gaku-v3.0.0-alpha3-from-v3.0.0-alpha2-arm64-v8a.patch",
              "browser_download_url": "https://github.com/ExecuteOrd66/Gaku-redone/releases/download/v3.0.0-alpha3/Gaku-v3.0.0-alpha3-from-v3.0.0-alpha2-arm64-v8a.patch",
              "size": 2500000,
              "content_type": "application/octet-stream"
            },
            {
              "name": "Gaku-v3.0.0-alpha3-universal.apk",
              "browser_download_url": "https://github.com/ExecuteOrd66/Gaku-redone/releases/download/v3.0.0-alpha3/Gaku-v3.0.0-alpha3-universal.apk",
              "size": 90320000,
              "content_type": "application/vnd.android.package-archive"
            }
          ]
        }
        """.trimIndent()

        val release = updateManager.parseGitHubReleaseJson(json)
        assertEquals("v3.0.0-alpha3", release.tagName)
        assertEquals("3.0.0-alpha3", release.versionName)
        assertEquals(3, release.assets.size)
        assertEquals("Gaku-v3.0.0-alpha3-arm64-v8a.apk", release.assets[0].name)
        assertEquals("Gaku-v3.0.0-alpha3-from-v3.0.0-alpha2-arm64-v8a.patch", release.assets[1].name)
        assertEquals("Gaku-v3.0.0-alpha3-universal.apk", release.assets[2].name)
    }

    @Test
    fun testSha256SumsParsing() {
        val sumsText = """
        3d88a1d47a6bb42bea23b486f7cd2f66ae4675770ab84e37bd6eb730999ed119  Gaku-v3.0.0-alpha2-arm64-v8a.apk
        abbb00b660974c6ae3a9d1cb03d7e9720889f2c78ec374c2f6750487d9a2960a  Gaku-v3.0.0-alpha2-universal.apk
        a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90 *Gaku-v3.0.0-alpha3-from-v3.0.0-alpha2-arm64-v8a.patch
        """.trimIndent()

        val map = mutableMapOf<String, String>()
        sumsText.lines().forEach { line ->
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size >= 2) {
                val hash = parts[0].trim().lowercase()
                val filename = parts[1].trim().removePrefix("*")
                if (hash.length == 64) map[filename] = hash
            }
        }

        assertEquals("3d88a1d47a6bb42bea23b486f7cd2f66ae4675770ab84e37bd6eb730999ed119", map["Gaku-v3.0.0-alpha2-arm64-v8a.apk"])
        assertEquals("abbb00b660974c6ae3a9d1cb03d7e9720889f2c78ec374c2f6750487d9a2960a", map["Gaku-v3.0.0-alpha2-universal.apk"])
        assertEquals("a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90", map["Gaku-v3.0.0-alpha3-from-v3.0.0-alpha2-arm64-v8a.patch"])
    }

    @Test
    fun testUpdateAssetDownloadAndChecksumVerification() {
        val testContent = "Test APK binary payload for download verification".toByteArray()
        val expectedSha256 = MessageDigest.getInstance("SHA-256")
            .digest(testContent)
            .joinToString("") { "%02x".format(it) }

        mockServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(okio.Buffer().write(testContent))
                .setHeader("Content-Length", testContent.size)
        )

        val destination = tempFolder.newFile("downloaded.apk")
        destination.delete()

        val asset = ReleaseAsset(
            name = "test.apk",
            downloadUrl = mockServer.url("/test.apk").toString(),
            sizeBytes = testContent.size.toLong(),
        )

        var progressReported = false
        kotlinx.coroutines.runBlocking {
            updateManager.downloadAsset(
                asset = asset,
                destinationFile = destination,
                expectedSha256 = expectedSha256,
            ) { downloaded, total ->
                assertTrue(downloaded <= total)
                progressReported = true
            }
        }

        assertTrue("Downloaded file should exist", destination.exists())
        assertEquals("Content should match", String(testContent), destination.readText())
        assertTrue("Download progress should be reported", progressReported)
    }

    @Test
    fun testInstalledBaseApkComputation() {
        val baseFile = updateManager.getInstalledBaseApkFile()
        assertEquals(dummyBaseApk.absolutePath, baseFile.absolutePath)

        val sha256 = updateManager.getInstalledApkSha256()
        val expectedSha = MessageDigest.getInstance("SHA-256").digest(dummyBaseApk.readBytes()).joinToString("") { "%02x".format(it) }
        assertEquals(expectedSha, sha256)
    }

    @Test
    fun testParseGitHubReleasesListJson() {
        val jsonArray = """
        [
          {
            "tag_name": "v3.0.0-alpha5",
            "name": "Gaku v3.0.0-alpha5: Permanent Signing",
            "prerelease": true,
            "draft": false,
            "body": "Alpha 5",
            "html_url": "https://github.com/ExecuteOrd66/Gaku-redone/releases/tag/v3.0.0-alpha5",
            "assets": []
          },
          {
            "tag_name": "v3.0.0",
            "name": "Gaku v3.0.0 Stable",
            "prerelease": false,
            "draft": false,
            "body": "Stable release",
            "html_url": "https://github.com/ExecuteOrd66/Gaku-redone/releases/tag/v3.0.0",
            "assets": []
          }
        ]
        """.trimIndent()

        val prerelease = updateManager.parseGitHubReleasesListJson(jsonArray, includePrereleases = true)
        assertNotNull(prerelease)
        assertEquals("v3.0.0-alpha5", prerelease?.tagName)
        assertTrue(prerelease?.isPrerelease == true)

        val stable = updateManager.parseGitHubReleasesListJson(jsonArray, includePrereleases = false)
        assertNotNull(stable)
        assertEquals("v3.0.0", stable?.tagName)
        assertFalse(stable?.isPrerelease == true)
    }

    @Test
    fun testVersionComparison() {
        // Alpha progression
        assertTrue(updateManager.isVersionNewer("3.0.0-alpha5", "3.0.0-alpha4", 0, 0))
        assertTrue(updateManager.isVersionNewer("3.0.0-alpha4", "3.0.0-alpha3", 0, 0))
        assertFalse(updateManager.isVersionNewer("3.0.0-alpha3", "3.0.0-alpha4", 0, 0))
        assertFalse(updateManager.isVersionNewer("3.0.0-alpha4", "3.0.0-alpha4", 0, 0))

        // Stable over prerelease
        assertTrue(updateManager.isVersionNewer("3.0.0", "3.0.0-alpha5", 0, 0))
        assertFalse(updateManager.isVersionNewer("3.0.0-alpha5", "3.0.0", 0, 0))

        // Semver bump
        assertTrue(updateManager.isVersionNewer("3.0.1", "3.0.0", 0, 0))
        assertTrue(updateManager.isVersionNewer("3.1.0", "3.0.5", 0, 0))

        // Nightlies
        assertTrue(updateManager.isVersionNewer("nightly-20261226", "nightly-20261225", 0, 0))
        assertFalse(updateManager.isVersionNewer("nightly-20261224", "nightly-20261225", 0, 0))
        assertTrue(updateManager.isVersionNewer("nightly-20261226", "3.0.0", 0, 0))
    }
}
