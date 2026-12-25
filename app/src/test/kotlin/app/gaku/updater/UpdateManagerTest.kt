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
import org.junit.Assert.assertNull
import org.junit.Assert.assertArrayEquals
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
        // Downgrade protection and incompatible versionCode scales
        assertFalse(updateManager.isVersionNewer("3.0.0-alpha7", "3.0.0-alpha7", 30007, 206))
        assertFalse(updateManager.isVersionNewer("3.0.0-alpha6", "3.0.0-alpha7", 30006, 206))
        assertTrue(updateManager.isVersionNewer("3.0.0-alpha8", "3.0.0-alpha7", 30008, 206))
        assertTrue(updateManager.isVersionNewer("3.0.0-beta1", "3.0.0-alpha7", 0, 0))
        assertTrue(updateManager.isVersionNewer("3.0.0-rc1", "3.0.0-beta2", 0, 0))
    }

    @Test
    fun testSplitTopLevelJsonObjects() {
        val json = """
        [
          {
            "tag_name": "v3.0.0",
            "author": { "login": "dev1" },
            "body": "Fixed {bug} in release }",
            "uploader": { "login": "bot" }
          },
          {
            "tag_name": "v2.9.0",
            "body": "Escaped \"quotes\" and braces { } inside string",
            "assets": [
              {
                "name": "app.apk",
                "uploader": { "login": "bot2" }
              }
            ]
          }
        ]
        """.trimIndent()

        val objects = updateManager.splitTopLevelJsonObjects(json)
        assertEquals(2, objects.size)
        assertTrue(objects[0].contains("\"tag_name\": \"v3.0.0\""))
        assertTrue(objects[0].contains("\"login\": \"bot\""))
        assertTrue(objects[0].contains("\"body\": \"Fixed {bug} in release }\""))

        assertTrue(objects[1].contains("\"tag_name\": \"v2.9.0\""))
        assertTrue(objects[1].contains("\"uploader\": { \"login\": \"bot2\" }"))
    }

    @Test
    fun testParseGitHubReleasesListJsonWithNestedUploader() {
        val json = """
        [
          {
            "tag_name": "v3.0.0-alpha6",
            "name": "Gaku v3.0.0-alpha6",
            "author": {
              "login": "ExecuteOrd66",
              "id": 12345
            },
            "prerelease": false,
            "draft": false,
            "body": "Alpha 6 release with full uploader objects",
            "html_url": "https://github.com/ExecuteOrd66/Gaku-redone/releases/tag/v3.0.0-alpha6",
            "assets": [
              {
                "name": "Gaku-v3.0.0-alpha6-arm64-v8a.apk",
                "browser_download_url": "https://example.com/Gaku-v3.0.0-alpha6-arm64-v8a.apk",
                "size": 65000000,
                "content_type": "application/vnd.android.package-archive",
                "uploader": {
                  "login": "github-actions[bot]",
                  "id": 999
                }
              },
              {
                "name": "Gaku-v3.0.0-alpha6-from-v3.0.0-alpha5-arm64-v8a.patch",
                "browser_download_url": "https://example.com/patch.patch",
                "size": 1500000,
                "content_type": "application/octet-stream",
                "uploader": {
                  "login": "github-actions[bot]",
                  "id": 999
                }
              }
            ]
          }
        ]
        """.trimIndent()

        val release = updateManager.parseGitHubReleasesListJson(json, includePrereleases = false)
        assertNotNull(release)
        assertEquals("v3.0.0-alpha6", release?.tagName)
        assertEquals("3.0.0-alpha6", release?.versionName)
        assertEquals(2, release?.assets?.size)
        assertEquals("Gaku-v3.0.0-alpha6-arm64-v8a.apk", release?.assets?.get(0)?.name)
        assertEquals("github-actions[bot]", release?.assets?.get(0)?.uploader)
        assertEquals("github-actions[bot]", release?.assets?.get(1)?.uploader)
        assertEquals("ExecuteOrd66", release?.author)
    }

    @Test
    fun testResolveMultiHopPatchChainSingleHop() {
        val rel5 = ReleaseInfo(
            tagName = "v3.0.0-alpha5",
            versionName = "3.0.0-alpha5",
            versionCode = 205,
            title = "Alpha 5",
            body = "",
            htmlUrl = "",
            assets = listOf(
                ReleaseAsset(
                    name = "Gaku-v3.0.0-alpha5-from-v3.0.0-alpha4-arm64-v8a.patch",
                    downloadUrl = "https://example.com/patch5.patch",
                    sizeBytes = 2_000_000L,
                ),
                ReleaseAsset(
                    name = "Gaku-v3.0.0-alpha5-arm64-v8a.apk",
                    downloadUrl = "https://example.com/apk5.apk",
                    sizeBytes = 60_000_000L,
                )
            )
        )

        val sha256Map = mapOf(
            "Gaku-v3.0.0-alpha5-from-v3.0.0-alpha4-arm64-v8a.patch" to "patch5hash",
            "Gaku-v3.0.0-alpha5-arm64-v8a.apk" to "target5hash",
        )

        val chain = updateManager.resolveMultiHopPatchChain(
            startVersion = "3.0.0-alpha4",
            targetVersion = "3.0.0-alpha5",
            releases = listOf(rel5),
            flavor = "standard",
            abi = "arm64-v8a",
            sha256Map = sha256Map,
        )

        assertNotNull(chain)
        assertEquals(1, chain?.size)
        assertEquals("3.0.0-alpha4", chain?.get(0)?.fromVersion)
        assertEquals("3.0.0-alpha5", chain?.get(0)?.toVersion)
        assertEquals("patch5hash", chain?.get(0)?.patchSha256)
        assertEquals("target5hash", chain?.get(0)?.expectedTargetSha256)
    }

    @Test
    fun testResolveMultiHopPatchChainBFSShortestPath() {
        val rel3 = ReleaseInfo(
            tagName = "v3.0.0-alpha3",
            versionName = "3.0.0-alpha3",
            versionCode = 203,
            title = "Alpha 3",
            body = "",
            htmlUrl = "",
            assets = listOf(
                ReleaseAsset("Gaku-v3.0.0-alpha3-from-v3.0.0-alpha2-arm64-v8a.patch", "url3", 2_000_000L),
                ReleaseAsset("Gaku-v3.0.0-alpha3-arm64-v8a.apk", "apk3", 60_000_000L)
            )
        )
        val rel4 = ReleaseInfo(
            tagName = "v3.0.0-alpha4",
            versionName = "3.0.0-alpha4",
            versionCode = 204,
            title = "Alpha 4",
            body = "",
            htmlUrl = "",
            assets = listOf(
                ReleaseAsset("Gaku-v3.0.0-alpha4-from-v3.0.0-alpha3-arm64-v8a.patch", "url4", 2_100_000L),
                ReleaseAsset("Gaku-v3.0.0-alpha4-arm64-v8a.apk", "apk4", 61_000_000L)
            )
        )
        val rel5 = ReleaseInfo(
            tagName = "v3.0.0-alpha5",
            versionName = "3.0.0-alpha5",
            versionCode = 205,
            title = "Alpha 5",
            body = "",
            htmlUrl = "",
            assets = listOf(
                ReleaseAsset("Gaku-v3.0.0-alpha5-from-v3.0.0-alpha4-arm64-v8a.patch", "url5", 1_900_000L),
                ReleaseAsset("Gaku-v3.0.0-alpha5-arm64-v8a.apk", "apk5", 62_000_000L)
            )
        )

        val sha256Map = mapOf(
            "Gaku-v3.0.0-alpha3-from-v3.0.0-alpha2-arm64-v8a.patch" to "p3",
            "Gaku-v3.0.0-alpha3-arm64-v8a.apk" to "apk3hash",
            "Gaku-v3.0.0-alpha4-from-v3.0.0-alpha3-arm64-v8a.patch" to "p4",
            "Gaku-v3.0.0-alpha4-arm64-v8a.apk" to "apk4hash",
            "Gaku-v3.0.0-alpha5-from-v3.0.0-alpha4-arm64-v8a.patch" to "p5",
            "Gaku-v3.0.0-alpha5-arm64-v8a.apk" to "apk5hash",
        )

        val chain = updateManager.resolveMultiHopPatchChain(
            startVersion = "3.0.0-alpha2",
            targetVersion = "3.0.0-alpha5",
            releases = listOf(rel5, rel4, rel3),
            flavor = "standard",
            abi = "arm64-v8a",
            sha256Map = sha256Map,
        )

        assertNotNull(chain)
        assertEquals(3, chain?.size)
        assertEquals("3.0.0-alpha2", chain?.get(0)?.fromVersion)
        assertEquals("3.0.0-alpha3", chain?.get(0)?.toVersion)
        assertEquals("3.0.0-alpha3", chain?.get(1)?.fromVersion)
        assertEquals("3.0.0-alpha4", chain?.get(1)?.toVersion)
        assertEquals("3.0.0-alpha4", chain?.get(2)?.fromVersion)
        assertEquals("3.0.0-alpha5", chain?.get(2)?.toVersion)
    }

    @Test
    fun testResolveMultiHopPatchChainNoPathReturnsNull() {
        val rel3 = ReleaseInfo(
            tagName = "v3.0.0-alpha3",
            versionName = "3.0.0-alpha3",
            versionCode = 203,
            title = "Alpha 3",
            body = "",
            htmlUrl = "",
            assets = listOf(
                ReleaseAsset("Gaku-v3.0.0-alpha3-from-v3.0.0-alpha2-arm64-v8a.patch", "url3", 2_000_000L),
            )
        )

        // Missing step from alpha3 to alpha5
        val rel5 = ReleaseInfo(
            tagName = "v3.0.0-alpha5",
            versionName = "3.0.0-alpha5",
            versionCode = 205,
            title = "Alpha 5",
            body = "",
            htmlUrl = "",
            assets = listOf(
                ReleaseAsset("Gaku-v3.0.0-alpha5-from-v3.0.0-alpha4-arm64-v8a.patch", "url5", 1_900_000L),
            )
        )

        val chain = updateManager.resolveMultiHopPatchChain(
            startVersion = "3.0.0-alpha2",
            targetVersion = "3.0.0-alpha5",
            releases = listOf(rel5, rel3),
            flavor = "standard",
            abi = "arm64-v8a",
        )

        assertNull("Chain should be null when graph is disconnected", chain)
    }

    @Test
    fun testApplyLocalPatchFile() = kotlinx.coroutines.runBlocking {
        val targetFile = tempFolder.newFile("local_target.apk")
        val patchFile = tempFolder.newFile("local.patch")

        // Construct synthetic target data
        val targetData = (dummyBaseApk.readText() + "_MODIFIED_CUSTOM_PATCH").toByteArray(Charsets.UTF_8)
        targetFile.writeBytes(targetData)

        // Generate bsdiff patch
        val process = ProcessBuilder("bsdiff", dummyBaseApk.absolutePath, targetFile.absolutePath, patchFile.absolutePath)
            .redirectErrorStream(true)
            .start()
        val exitCode = process.waitFor()
        assertEquals(0, exitCode)

        targetFile.delete()

        val expectedSha = MessageDigest.getInstance("SHA-256").digest(targetData).joinToString("") { "%02x".format(it) }

        val computedSha = updateManager.applyLocalPatchFile(
            patchFile = patchFile,
            targetApkFile = targetFile,
            expectedTargetSha256 = expectedSha,
        )

        assertEquals(expectedSha, computedSha)
        assertEquals(String(targetData), targetFile.readText())
    }

    @Test
    fun testApplyDeltaPatchChainSequential() = kotlinx.coroutines.runBlocking {
        // Step 1: Base (dummyBaseApk: v1) -> v2
        val v2Data = (dummyBaseApk.readText() + "_V2").toByteArray(Charsets.UTF_8)
        val v2File = tempFolder.newFile("v2.apk").apply { writeBytes(v2Data) }
        val patch1File = tempFolder.newFile("patch1.patch")
        ProcessBuilder("bsdiff", dummyBaseApk.absolutePath, v2File.absolutePath, patch1File.absolutePath).start().waitFor()
        val v2Sha = MessageDigest.getInstance("SHA-256").digest(v2Data).joinToString("") { "%02x".format(it) }
        val p1Sha = MessageDigest.getInstance("SHA-256").digest(patch1File.readBytes()).joinToString("") { "%02x".format(it) }

        // Step 2: v2 -> v3
        val v3Data = (String(v2Data) + "_V3").toByteArray(Charsets.UTF_8)
        val v3File = tempFolder.newFile("v3.apk").apply { writeBytes(v3Data) }
        val patch2File = tempFolder.newFile("patch2.patch")
        ProcessBuilder("bsdiff", v2File.absolutePath, v3File.absolutePath, patch2File.absolutePath).start().waitFor()
        val v3Sha = MessageDigest.getInstance("SHA-256").digest(v3Data).joinToString("") { "%02x".format(it) }
        val p2Sha = MessageDigest.getInstance("SHA-256").digest(patch2File.readBytes()).joinToString("") { "%02x".format(it) }

        // Enqueue downloads on mock server
        mockServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(okio.Buffer().write(patch1File.readBytes()))
        )
        mockServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(okio.Buffer().write(patch2File.readBytes()))
        )

        val step1 = PatchStep(
            fromVersion = "v1",
            toVersion = "v2",
            patchAsset = ReleaseAsset("p1.patch", mockServer.url("/p1.patch").toString(), patch1File.length()),
            patchSha256 = p1Sha,
            expectedTargetSha256 = v2Sha,
        )
        val step2 = PatchStep(
            fromVersion = "v2",
            toVersion = "v3",
            patchAsset = ReleaseAsset("p2.patch", mockServer.url("/p2.patch").toString(), patch2File.length()),
            patchSha256 = p2Sha,
            expectedTargetSha256 = v3Sha,
        )

        val finalTargetFile = tempFolder.newFile("final_v3.apk").apply { delete() }

        var lastStepReported = 0
        val finalSha = updateManager.applyDeltaPatchChain(
            chain = listOf(step1, step2),
            finalTargetApkFile = finalTargetFile,
        ) { stepIndex, totalSteps, _, _ ->
            lastStepReported = stepIndex
            assertEquals(2, totalSteps)
        }

        assertEquals(v3Sha, finalSha)
        assertEquals(String(v3Data), finalTargetFile.readText())
        assertEquals(2, lastStepReported)
    }

    @Test
    fun testCheckForUpdatesMultiHopChain() = kotlinx.coroutines.runBlocking {
        val interceptingClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val original = chain.request()
                val newUrl = original.url.newBuilder()
                    .scheme("http")
                    .host(mockServer.hostName)
                    .port(mockServer.port)
                    .build()
                chain.proceed(original.newBuilder().url(newUrl).build())
            }
            .build()

        val customUpdateManager = UpdateManager(
            context = dummyContext,
            httpClient = interceptingClient,
        )

        val currentVer = app.gaku.BuildConfig.VERSION_NAME
        val hop1Ver = "9.0.0-alpha1"
        val hop2Ver = "9.0.0-alpha2"
        val releasesJson = """
        [
          {
            "tag_name": "v${hop2Ver}",
            "name": "Gaku v${hop2Ver}",
            "prerelease": true,
            "draft": false,
            "body": "Future Hop 2",
            "html_url": "https://github.com/ExecuteOrd66/Gaku-redone/releases/tag/v${hop2Ver}",
            "assets": [
              {
                "name": "Gaku-v${hop2Ver}-universal.apk",
                "browser_download_url": "https://example.com/apk9.apk",
                "size": 65000000,
                "content_type": "application/vnd.android.package-archive"
              },
              {
                "name": "Gaku-v${hop2Ver}-from-v${hop1Ver}-universal.patch",
                "browser_download_url": "https://example.com/p9.patch",
                "size": 1200000,
                "content_type": "application/octet-stream"
              }
            ]
          },
          {
            "tag_name": "v${hop1Ver}",
            "name": "Gaku v${hop1Ver}",
            "prerelease": true,
            "draft": false,
            "body": "Future Hop 1",
            "html_url": "https://github.com/ExecuteOrd66/Gaku-redone/releases/tag/v${hop1Ver}",
            "assets": [
              {
                "name": "Gaku-v${hop1Ver}-universal.apk",
                "browser_download_url": "https://example.com/apk8.apk",
                "size": 64000000,
                "content_type": "application/vnd.android.package-archive"
              },
              {
                "name": "Gaku-v${hop1Ver}-from-v${currentVer}-universal.patch",
                "browser_download_url": "https://example.com/p8.patch",
                "size": 1100000,
                "content_type": "application/octet-stream"
              }
            ]
          }
        ]
        """.trimIndent()

        mockServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(releasesJson)
        )

        val result = customUpdateManager.checkForUpdates(includePrereleases = true)
        assertTrue("Update should be available", result.isUpdateAvailable)
        assertEquals(hop2Ver, result.latestVersionName)
        assertTrue("Should be able to use delta", result.canUseDelta)
        assertNotNull("Delta asset should not be null", result.deltaPatchAsset)
        assertEquals(2, result.patchChain.size)
        assertEquals(currentVer, result.patchChain[0].fromVersion)
        assertEquals(hop1Ver, result.patchChain[0].toVersion)
        assertEquals(hop1Ver, result.patchChain[1].fromVersion)
        assertEquals(hop2Ver, result.patchChain[1].toVersion)
        assertEquals(2300000L, result.deltaPatchAsset?.sizeBytes)
    }

    @Test
    fun testCheckForUpdatesRejectsDeltaWhenBaseSha256MismatchesManifestFromSha256() = kotlinx.coroutines.runBlocking {
        val currentVer = app.gaku.BuildConfig.VERSION_NAME
        val flavor = app.gaku.BuildConfig.FLAVOR
        val installedSha = updateManager.getInstalledApkSha256()
        val releaseBaseSha = "ce8c567e0e1f111122223333444455556666777788889999aaaabbbbccccdddd"
        val targetVer = "9.1.0-alpha1"
        val hop1Ver = "9.0.5-alpha1"

        val releasesJson = """
        [
          {
            "tag_name": "v$targetVer",
            "name": "Gaku v$targetVer",
            "prerelease": true,
            "draft": false,
            "body": "Target release",
            "html_url": "https://github.com/ExecuteOrd66/Gaku-redone/releases/tag/v$targetVer",
            "assets": [
              {
                "name": "update-manifest.json",
                "browser_download_url": "https://example.com/update-manifest.json",
                "size": 1024,
                "content_type": "application/json"
              },
              {
                "name": "Gaku-v$targetVer-universal.apk",
                "browser_download_url": "https://example.com/Gaku-v$targetVer-universal.apk",
                "size": 90000000,
                "content_type": "application/vnd.android.package-archive"
              },
              {
                "name": "Gaku-v$targetVer-from-v$currentVer-universal.patch",
                "browser_download_url": "https://example.com/Gaku-v$targetVer-from-v$currentVer-universal.patch",
                "size": 680000,
                "content_type": "application/octet-stream"
              },
              {
                "name": "Gaku-v$targetVer-from-v$hop1Ver-universal.patch",
                "browser_download_url": "https://example.com/Gaku-v$targetVer-from-v$hop1Ver-universal.patch",
                "size": 650000,
                "content_type": "application/octet-stream"
              }
            ]
          },
          {
            "tag_name": "v$hop1Ver",
            "name": "Gaku v$hop1Ver",
            "prerelease": true,
            "draft": false,
            "body": "Intermediate release",
            "html_url": "https://github.com/ExecuteOrd66/Gaku-redone/releases/tag/v$hop1Ver",
            "assets": [
              {
                "name": "Gaku-v$hop1Ver-universal.apk",
                "browser_download_url": "https://example.com/Gaku-v$hop1Ver-universal.apk",
                "size": 89000000,
                "content_type": "application/vnd.android.package-archive"
              },
              {
                "name": "Gaku-v$hop1Ver-from-v$currentVer-universal.patch",
                "browser_download_url": "https://example.com/Gaku-v$hop1Ver-from-v$currentVer-universal.patch",
                "size": 620000,
                "content_type": "application/octet-stream"
              }
            ]
          }
        ]
        """.trimIndent()

        val manifestJson = """
        {
          "versionName": "$targetVer",
          "versionCode": 91001,
          "packages": [
            {
              "flavor": "$flavor",
              "abi": "universal",
              "apkName": "Gaku-v$targetVer-universal.apk",
              "apkUrl": "https://example.com/Gaku-v$targetVer-universal.apk",
              "apkSha256": "1111111111111111111111111111111111111111111111111111111111111111",
              "apkSizeBytes": 90000000,
              "patches": [
                {
                  "fromVersion": "$currentVer",
                  "fromSha256": "$releaseBaseSha",
                  "patchName": "Gaku-v$targetVer-from-v$currentVer-universal.patch",
                  "patchUrl": "https://example.com/Gaku-v$targetVer-from-v$currentVer-universal.patch",
                  "patchSha256": "2222222222222222222222222222222222222222222222222222222222222222",
                  "patchSizeBytes": 680000
                }
              ]
            }
          ]
        }
        """.trimIndent()

        mockServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse = when {
                request.path?.contains("update-manifest.json") == true -> MockResponse().setResponseCode(200).setBody(manifestJson)
                else -> MockResponse().setResponseCode(200).setBody(releasesJson)
            }
        }

        val interceptingClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val original = chain.request()
                val newUrl = original.url.newBuilder()
                    .scheme("http")
                    .host(mockServer.hostName)
                    .port(mockServer.port)
                    .build()
                chain.proceed(original.newBuilder().url(newUrl).build())
            }
            .build()

        val customUpdateManager = UpdateManager(context = dummyContext, httpClient = interceptingClient)
        val result = customUpdateManager.checkForUpdates(includePrereleases = true)

        assertTrue("Update should be available", result.isUpdateAvailable)
        assertFalse("Delta must be rejected when baseSha256 mismatches manifest fromSha256", result.canUseDelta)
        assertNull("deltaPatchAsset must be null on base checksum mismatch", result.deltaPatchAsset)
        assertTrue("patchChain must stay empty (no filename or multi-hop fallback)", result.patchChain.isEmpty())
        assertEquals("Gaku-v$targetVer-universal.apk", result.targetApkAsset?.name)
        val reason = result.fallbackReason
        assertNotNull("fallbackReason should explain checksum mismatch", reason)
        assertTrue(reason!!.contains(installedSha.take(8)))
        assertTrue(reason.contains(releaseBaseSha.take(8)))
        assertTrue(reason.contains("full APK download required"))
    }

    @Test
    fun testCheckForUpdatesMatchesExactBaseSha256PackageOverPrimaryAbi() = kotlinx.coroutines.runBlocking {
        val currentVer = app.gaku.BuildConfig.VERSION_NAME
        val flavor = app.gaku.BuildConfig.FLAVOR
        val installedSha = updateManager.getInstalledApkSha256()
        val targetVer = "9.2.0-alpha1"

        // On host JVM, Build.SUPPORTED_ABIS is null so primaryAbi resolves to "universal".
        // Put a mismatched "universal" package FIRST and an exact-hash-matching "arm64-v8a" package SECOND
        // (uppercase hash to verify case-insensitive matching).
        val releasesJson = """
        [
          {
            "tag_name": "v$targetVer",
            "name": "Gaku v$targetVer",
            "prerelease": true,
            "draft": false,
            "body": "Exact baseSha256 package match test",
            "html_url": "https://github.com/ExecuteOrd66/Gaku-redone/releases/tag/v$targetVer",
            "assets": [
              {
                "name": "update-manifest.json",
                "browser_download_url": "https://example.com/update-manifest.json",
                "size": 2048,
                "content_type": "application/json"
              }
            ]
          }
        ]
        """.trimIndent()

        val manifestJson = """
        {
          "versionName": "$targetVer",
          "versionCode": 92001,
          "packages": [
            {
              "flavor": "$flavor",
              "abi": "universal",
              "apkName": "Gaku-v$targetVer-universal.apk",
              "apkUrl": "https://example.com/Gaku-v$targetVer-universal.apk",
              "apkSha256": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
              "apkSizeBytes": 90000000,
              "patches": [
                {
                  "fromVersion": "$currentVer",
                  "fromSha256": "0000000000000000000000000000000000000000000000000000000000000000",
                  "patchName": "Gaku-v$targetVer-from-v$currentVer-universal.patch",
                  "patchUrl": "https://example.com/Gaku-v$targetVer-from-v$currentVer-universal.patch",
                  "patchSha256": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                  "patchSizeBytes": 700000
                }
              ]
            },
            {
              "flavor": "$flavor",
              "abi": "arm64-v8a",
              "apkName": "Gaku-v$targetVer-arm64-v8a.apk",
              "apkUrl": "https://example.com/Gaku-v$targetVer-arm64-v8a.apk",
              "apkSha256": "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc",
              "apkSizeBytes": 63500000,
              "patches": [
                {
                  "fromVersion": "$currentVer",
                  "fromSha256": "${installedSha.uppercase()}",
                  "patchName": "Gaku-v$targetVer-from-v$currentVer-arm64-v8a.patch",
                  "patchUrl": "https://example.com/Gaku-v$targetVer-from-v$currentVer-arm64-v8a.patch",
                  "patchSha256": "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd",
                  "patchSizeBytes": 674000
                }
              ]
            }
          ]
        }
        """.trimIndent()

        mockServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse = when {
                request.path?.contains("update-manifest.json") == true -> MockResponse().setResponseCode(200).setBody(manifestJson)
                else -> MockResponse().setResponseCode(200).setBody(releasesJson)
            }
        }

        val interceptingClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val original = chain.request()
                val newUrl = original.url.newBuilder()
                    .scheme("http")
                    .host(mockServer.hostName)
                    .port(mockServer.port)
                    .build()
                chain.proceed(original.newBuilder().url(newUrl).build())
            }
            .build()

        val customUpdateManager = UpdateManager(context = dummyContext, httpClient = interceptingClient)
        val result = customUpdateManager.checkForUpdates(includePrereleases = true)

        assertTrue("Update should be available", result.isUpdateAvailable)
        assertTrue("Exact baseSha256 package should enable delta over primaryAbi mismatch", result.canUseDelta)
        assertEquals("Gaku-v$targetVer-arm64-v8a.apk", result.targetApkAsset?.name)
        assertEquals("Gaku-v$targetVer-from-v$currentVer-arm64-v8a.patch", result.deltaPatchAsset?.name)
        assertEquals("cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc", result.targetApkSha256)
        assertEquals("dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd", result.patchSha256)
        assertEquals(1, result.patchChain.size)
        assertNull("fallbackReason should be null on exact checksum match", result.fallbackReason)
    }

    @Test
    fun testMultiHopChainSkipsMismatchedBaseSha256FirstHop() {
        val ciAlpha5Sha = "aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111"
        val localAlpha5Sha = "deadbeef0000111122223333444455556666777788889999aaaabbbbccccdddd"
        val alpha6Sha = "bbbb2222bbbb2222bbbb2222bbbb2222bbbb2222bbbb2222bbbb2222bbbb2222"
        val alpha7Sha = "cccc3333cccc3333cccc3333cccc3333cccc3333cccc3333cccc3333cccc3333"

        val manifest6 = UpdateManifest(
            versionName = "3.0.0-alpha6",
            versionCode = 2060,
            packages = listOf(
                ManifestPackage(
                    flavor = "standard",
                    abi = "arm64-v8a",
                    apkName = "Gaku-v3.0.0-alpha6-arm64-v8a.apk",
                    apkUrl = "https://example.com/a6.apk",
                    apkSha256 = alpha6Sha,
                    apkSizeBytes = 63_000_000L,
                    patches = listOf(
                        ManifestPatch(
                            fromVersion = "3.0.0-alpha5",
                            fromSha256 = ciAlpha5Sha,
                            patchName = "Gaku-v3.0.0-alpha6-from-3.0.0-alpha5-arm64-v8a.patch",
                            patchUrl = "https://example.com/p5to6.patch",
                            patchSha256 = "p56sha",
                            patchSizeBytes = 500_000L,
                        ),
                    ),
                ),
            ),
        )
        val manifest7 = UpdateManifest(
            versionName = "3.0.0-alpha7",
            versionCode = 2070,
            packages = listOf(
                ManifestPackage(
                    flavor = "standard",
                    abi = "arm64-v8a",
                    apkName = "Gaku-v3.0.0-alpha7-arm64-v8a.apk",
                    apkUrl = "https://example.com/a7.apk",
                    apkSha256 = alpha7Sha,
                    apkSizeBytes = 63_500_000L,
                    patches = listOf(
                        ManifestPatch(
                            fromVersion = "3.0.0-alpha6",
                            fromSha256 = alpha6Sha,
                            patchName = "Gaku-v3.0.0-alpha7-from-3.0.0-alpha6-arm64-v8a.patch",
                            patchUrl = "https://example.com/p6to7.patch",
                            patchSha256 = "p67sha",
                            patchSizeBytes = 520_000L,
                        ),
                    ),
                ),
            ),
        )

        // Include matching release assets too so we also verify rejected manifest first hops are not resurrected by filename
        val rel6 = ReleaseInfo(
            tagName = "v3.0.0-alpha6",
            versionName = "3.0.0-alpha6",
            versionCode = 2060,
            title = "Alpha 6",
            body = "",
            htmlUrl = "",
            assets = listOf(
                ReleaseAsset("Gaku-v3.0.0-alpha6-arm64-v8a.apk", "https://example.com/a6.apk", 63_000_000L),
                ReleaseAsset("Gaku-v3.0.0-alpha6-from-3.0.0-alpha5-arm64-v8a.patch", "https://example.com/p5to6.patch", 500_000L),
            ),
        )
        val rel7 = ReleaseInfo(
            tagName = "v3.0.0-alpha7",
            versionName = "3.0.0-alpha7",
            versionCode = 2070,
            title = "Alpha 7",
            body = "",
            htmlUrl = "",
            assets = listOf(
                ReleaseAsset("Gaku-v3.0.0-alpha7-arm64-v8a.apk", "https://example.com/a7.apk", 63_500_000L),
                ReleaseAsset("Gaku-v3.0.0-alpha7-from-3.0.0-alpha6-arm64-v8a.patch", "https://example.com/p6to7.patch", 520_000L),
            ),
        )

        // 1. Mismatched baseSha256 must reject the first hop and return null
        val rejectedChain = updateManager.resolveMultiHopPatchChain(
            startVersion = "3.0.0-alpha5",
            targetVersion = "3.0.0-alpha7",
            releases = listOf(rel7, rel6),
            manifests = listOf(manifest7, manifest6),
            flavor = "standard",
            abi = "arm64-v8a",
            baseSha256 = localAlpha5Sha,
        )
        assertNull("Multi-hop chain must skip first hop with mismatched fromSha256", rejectedChain)

        // 2. Matching baseSha256 (case-insensitive) resolves the full 2-hop chain without rejecting hop 2
        val validChain = updateManager.resolveMultiHopPatchChain(
            startVersion = "3.0.0-alpha5",
            targetVersion = "3.0.0-alpha7",
            releases = listOf(rel7, rel6),
            manifests = listOf(manifest7, manifest6),
            flavor = "standard",
            abi = "arm64-v8a",
            baseSha256 = ciAlpha5Sha.uppercase(),
        )
        assertNotNull("Matching baseSha256 must resolve 2-hop chain", validChain)
        assertEquals(2, validChain!!.size)
        assertEquals("3.0.0-alpha5", validChain[0].fromVersion)
        assertEquals("3.0.0-alpha6", validChain[0].toVersion)
        assertEquals("3.0.0-alpha6", validChain[1].fromVersion)
        assertEquals("3.0.0-alpha7", validChain[1].toVersion)

        // 3. When manifest offers both a smaller mismatched first hop and a larger matching first hop, pick the matching one
        val manifest6WithBoth = manifest6.copy(
            packages = listOf(
                manifest6.packages[0].copy(
                    patches = listOf(
                        manifest6.packages[0].patches[0],
                        ManifestPatch(
                            fromVersion = "3.0.0-alpha5",
                            fromSha256 = localAlpha5Sha,
                            patchName = "Gaku-v3.0.0-alpha6-from-3.0.0-alpha5-local-arm64-v8a.patch",
                            patchUrl = "https://example.com/p5to6-local.patch",
                            patchSha256 = "p56localsha",
                            patchSizeBytes = 900_000L,
                        ),
                    ),
                ),
            ),
        )
        val matchedAltChain = updateManager.resolveMultiHopPatchChain(
            startVersion = "3.0.0-alpha5",
            targetVersion = "3.0.0-alpha7",
            releases = listOf(rel7, rel6),
            manifests = listOf(manifest7, manifest6WithBoth),
            flavor = "standard",
            abi = "arm64-v8a",
            baseSha256 = localAlpha5Sha,
        )
        assertNotNull("Should select matching first-hop patch when an alternative exists", matchedAltChain)
        assertEquals(2, matchedAltChain!!.size)
        assertEquals("Gaku-v3.0.0-alpha6-from-3.0.0-alpha5-local-arm64-v8a.patch", matchedAltChain[0].patchAsset.name)
    }
}
