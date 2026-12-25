package app.gaku.updater

import android.content.Context
import android.content.pm.ApplicationInfo
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.io.File

@RunWith(JUnit4::class)
class UpdateManagerApiContractTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var dummyContext: Context
    private lateinit var updateManager: UpdateManager
    private lateinit var dummyBaseApk: File

    @Before
    fun setUp() {
        dummyBaseApk = tempFolder.newFile("base.apk").apply {
            writeText("DUMMY_BASE_APK_V3.0.0-alpha4")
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

    @Test
    fun testComplexGitHubReleasePayloadWithNestedObjectsDoesNotTruncate() {
        // Real-world complex GitHub Releases API payload with nested uploader, reactions, and assets
        val payload = """
        [
          {
            "url": "https://api.github.com/repos/ExecuteOrd66/Gaku-redone/releases/1954201",
            "assets_url": "https://api.github.com/repos/ExecuteOrd66/Gaku-redone/releases/1954201/assets",
            "html_url": "https://github.com/ExecuteOrd66/Gaku-redone/releases/tag/v3.0.0-alpha6",
            "id": 1954201,
            "author": {
              "login": "ExecuteOrd66",
              "id": 492019,
              "node_id": "MDQ6VXNlcjQ5MjAxOQ==",
              "avatar_url": "https://avatars.githubusercontent.com/u/492019?v=4",
              "site_admin": false
            },
            "tag_name": "v3.0.0-alpha6",
            "target_commitish": "main",
            "name": "Gaku v3.0.0-alpha6: Live Color Boost",
            "draft": false,
            "prerelease": true,
            "created_at": "2026-12-25T10:00:00Z",
            "published_at": "2026-12-25T10:15:00Z",
            "body": "## Changes\n- High contrast furigana\n- Fix alpha5 updater",
            "assets": [
              {
                "url": "https://api.github.com/repos/ExecuteOrd66/Gaku-redone/releases/assets/991201",
                "id": 991201,
                "name": "Gaku-v3.0.0-alpha6-arm64-v8a.apk",
                "label": null,
                "uploader": {
                  "login": "github-actions[bot]",
                  "id": 41898282,
                  "site_admin": false
                },
                "content_type": "application/vnd.android.package-archive",
                "state": "uploaded",
                "size": 63900000,
                "download_count": 42,
                "browser_download_url": "https://github.com/ExecuteOrd66/Gaku-redone/releases/download/v3.0.0-alpha6/Gaku-v3.0.0-alpha6-arm64-v8a.apk"
              },
              {
                "url": "https://api.github.com/repos/ExecuteOrd66/Gaku-redone/releases/assets/991202",
                "id": 991202,
                "name": "Gaku-v3.0.0-alpha6-from-v3.0.0-alpha5-arm64-v8a.patch",
                "label": null,
                "uploader": {
                  "login": "github-actions[bot]",
                  "id": 41898282,
                  "site_admin": false
                },
                "content_type": "application/octet-stream",
                "state": "uploaded",
                "size": 520000,
                "download_count": 18,
                "browser_download_url": "https://github.com/ExecuteOrd66/Gaku-redone/releases/download/v3.0.0-alpha6/Gaku-v3.0.0-alpha6-from-v3.0.0-alpha5-arm64-v8a.patch"
              },
              {
                "url": "https://api.github.com/repos/ExecuteOrd66/Gaku-redone/releases/assets/991203",
                "id": 991203,
                "name": "Gaku-v3.0.0-alpha6-universal.apk",
                "label": null,
                "uploader": {
                  "login": "github-actions[bot]",
                  "id": 41898282,
                  "site_admin": false
                },
                "content_type": "application/vnd.android.package-archive",
                "state": "uploaded",
                "size": 91500000,
                "download_count": 105,
                "browser_download_url": "https://github.com/ExecuteOrd66/Gaku-redone/releases/download/v3.0.0-alpha6/Gaku-v3.0.0-alpha6-universal.apk"
              }
            ],
            "reactions": {
              "url": "https://api.github.com/repos/ExecuteOrd66/Gaku-redone/releases/1954201/reactions",
              "total_count": 5,
              "+1": 5,
              "-1": 0,
              "laugh": 0,
              "hooray": 0,
              "confused": 0,
              "heart": 0,
              "rocket": 0,
              "eyes": 0
            }
          }
        ]
        """.trimIndent()

        // 1. Bracket scanner test
        val blocks = UpdateManager.splitTopLevelJsonObjects(payload)
        assertEquals("Should extract exactly 1 top-level release object", 1, blocks.size)

        // 2. Full release parsing test
        val release = updateManager.parseGitHubReleasesListJson(payload, includePrereleases = true)
        assertNotNull("Release should be parsed successfully", release)
        assertEquals("v3.0.0-alpha6", release!!.tagName)
        assertEquals("3.0.0-alpha6", release.versionName)
        assertEquals("Gaku v3.0.0-alpha6: Live Color Boost", release.title)
        assertTrue(release.isPrerelease)
        assertFalse(release.isDraft)

        // 3. Verify ALL assets parsed without truncation at nested uploader
        assertEquals("Should have parsed all 3 assets without truncation", 3, release.assets.size)
        assertEquals("Gaku-v3.0.0-alpha6-arm64-v8a.apk", release.assets[0].name)
        assertEquals(63900000L, release.assets[0].sizeBytes)
        assertEquals("github-actions[bot]", release.assets[0].uploader)

        assertEquals("Gaku-v3.0.0-alpha6-from-v3.0.0-alpha5-arm64-v8a.patch", release.assets[1].name)
        assertEquals(520000L, release.assets[1].sizeBytes)
        assertEquals("github-actions[bot]", release.assets[1].uploader)

        assertEquals("Gaku-v3.0.0-alpha6-universal.apk", release.assets[2].name)
        assertEquals(91500000L, release.assets[2].sizeBytes)
    }

    @Test
    fun testMultiHopChainedPatchingResolution() {
        val rel5 = ReleaseInfo(
            tagName = "v3.0.0-alpha5",
            versionName = "3.0.0-alpha5",
            versionCode = 205,
            title = "Alpha 5",
            body = "",
            htmlUrl = "",
            assets = listOf(
                ReleaseAsset("Gaku-v3.0.0-alpha5-arm64-v8a.apk", "url_apk5", 60_000_000L),
                ReleaseAsset("Gaku-v3.0.0-alpha5-from-v3.0.0-alpha4-arm64-v8a.patch", "url_p5", 500_000L),
            ),
        )

        val rel6 = ReleaseInfo(
            tagName = "v3.0.0-alpha6",
            versionName = "3.0.0-alpha6",
            versionCode = 206,
            title = "Alpha 6",
            body = "",
            htmlUrl = "",
            assets = listOf(
                ReleaseAsset("Gaku-v3.0.0-alpha6-arm64-v8a.apk", "url_apk6", 61_000_000L),
                ReleaseAsset("Gaku-v3.0.0-alpha6-from-v3.0.0-alpha5-arm64-v8a.patch", "url_p6", 510_000L),
            ),
        )

        val rel7 = ReleaseInfo(
            tagName = "v3.0.0-alpha7",
            versionName = "3.0.0-alpha7",
            versionCode = 207,
            title = "Alpha 7",
            body = "",
            htmlUrl = "",
            assets = listOf(
                ReleaseAsset("Gaku-v3.0.0-alpha7-arm64-v8a.apk", "url_apk7", 62_000_000L),
                ReleaseAsset("Gaku-v3.0.0-alpha7-from-v3.0.0-alpha6-arm64-v8a.patch", "url_p7", 520_000L),
            ),
        )

        val chain = updateManager.resolveMultiHopPatchChain(
            startVersion = "3.0.0-alpha4",
            targetVersion = "3.0.0-alpha7",
            releases = listOf(rel7, rel6, rel5),
            flavor = "standard",
            abi = "arm64-v8a",
        )

        assertNotNull("Chain should be resolved from alpha4 to alpha7", chain)
        assertEquals("Should require 3 sequential hops", 3, chain!!.size)

        assertEquals("3.0.0-alpha4", chain[0].fromVersion)
        assertEquals("3.0.0-alpha5", chain[0].toVersion)
        assertEquals("Gaku-v3.0.0-alpha5-from-v3.0.0-alpha4-arm64-v8a.patch", chain[0].patchAsset.name)

        assertEquals("3.0.0-alpha5", chain[1].fromVersion)
        assertEquals("3.0.0-alpha6", chain[1].toVersion)
        assertEquals("Gaku-v3.0.0-alpha6-from-v3.0.0-alpha5-arm64-v8a.patch", chain[1].patchAsset.name)

        assertEquals("3.0.0-alpha6", chain[2].fromVersion)
        assertEquals("3.0.0-alpha7", chain[2].toVersion)
        assertEquals("Gaku-v3.0.0-alpha7-from-v3.0.0-alpha6-arm64-v8a.patch", chain[2].patchAsset.name)
    }

    @Test
    fun testForbidFragileRegexJsonParsingInUpdateManager() {
        val updateManagerSourceFile = File("src/main/kotlin/app/gaku/updater/UpdateManager.kt")
        val altPath = File("app/src/main/kotlin/app/gaku/updater/UpdateManager.kt")
        val file = if (updateManagerSourceFile.exists()) updateManagerSourceFile else altPath
        assertTrue("UpdateManager.kt must exist for contract inspection", file.exists())

        val source = file.readText()

        // Contract: The legacy broken regex that truncated at nested uploader objects must never exist
        assertFalse(
            "UpdateManager.kt must not contain fragile regex \\{[\\s\\S]*?\"tag_name\"[\\s\\S]*?\\}",
            source.contains("""\{[\s\S]*?"tag_name"[\s\S]*?\}"""),
        )

        // Contract: No regex attempting to match entire JSON blocks with wildcard curly braces
        assertFalse(
            "UpdateManager.kt must not parse JSON blocks with regex like \\{[^{}]*\"browser_download_url\"",
            source.contains("""\{[^{}]*"browser_download_url""""),
        )
    }
}
