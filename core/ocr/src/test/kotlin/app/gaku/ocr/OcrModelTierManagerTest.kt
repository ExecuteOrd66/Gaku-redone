package app.gaku.ocr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest

class OcrModelTierManagerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun repoRoot(): File {
        var dir: File = File(System.getProperty("user.dir") ?: ".")
        while (dir.parentFile != null && !File(dir, "settings.gradle.kts").exists()) {
            dir = dir.parentFile!!
        }
        return dir
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun parsesInstalledRegistryAndVerifiesBundledAssets() {
        val stdModels = File(repoRoot(), "app/src/standard/assets/models")
        val registryFile = File(stdModels, "model_tiers.json")
        assertTrue("Expected model_tiers.json in standard flavor assets", registryFile.isFile)

        val specs = OcrModelTierManager.parseRegistryJson(registryFile.readText(Charsets.UTF_8))
        assertEquals(4, specs.size)

        val byId = specs.associateBy { it.tierId }
        assertTrue(byId.containsKey(OcrModelTierId.ULTRA_LITE))
        assertTrue(byId.containsKey(OcrModelTierId.COMPACT_W8))
        assertTrue(byId.containsKey(OcrModelTierId.BALANCED_FP16))
        assertTrue(byId.containsKey(OcrModelTierId.HIGH_ACCURACY))

        val bundled = byId.getValue(OcrModelTierId.BALANCED_FP16)
        assertTrue(bundled.bundledDefault)
        assertFalse(bundled.downloadable)
        assertTrue(bundled.gpuFp16Native)
        assertEquals(736, bundled.detInputSize)
        assertEquals(7732, bundled.dict.classes)

        val ultra = byId.getValue(OcrModelTierId.ULTRA_LITE)
        assertEquals(640, ultra.detInputSize)
        assertEquals(7732, ultra.dict.classes)

        // Verify exact SHA-256 of the installed balanced_fp16 assets
        assertEquals(bundled.det.sha256, OcrModelTierManager.sha256Hex(File(stdModels, bundled.det.fileName)))
        assertEquals(bundled.rec.sha256, OcrModelTierManager.sha256Hex(File(stdModels, bundled.rec.fileName)))
        assertEquals(bundled.dict.sha256, OcrModelTierManager.sha256Hex(File(stdModels, bundled.dict.fileName)))

        // Verify Huawei flavor also has balanced_fp16 + model_tiers.json + full dict + MindSpore .ms
        val hwModels = File(repoRoot(), "app/src/huawei/assets/models")
        assertTrue(File(hwModels, "model_tiers.json").isFile)
        assertTrue(File(hwModels, bundled.det.fileName).isFile)
        assertTrue(File(hwModels, bundled.rec.fileName).isFile)
        assertTrue(File(hwModels, bundled.dict.fileName).isFile)
        assertTrue(File(hwModels, "ppocrv6_dict_full.txt").isFile)
        assertTrue(File(hwModels, "ppocrv6_small_det_736.ms").isFile)
        assertTrue(File(hwModels, "ppocrv6_small_rec_640.ms").isFile)

        // Ensure standard flavor does NOT ship any .ms MindSpore models
        val msInStandard = stdModels.listFiles()?.filter { it.extension == "ms" }.orEmpty()
        assertTrue("Standard flavor must not ship .ms models", msInStandard.isEmpty())
    }

    @Test
    fun installVerifySwitchUninstallAndResetLifecycle() {
        val detBytes = "fake-ultra-det-640-bytes".toByteArray()
        val recBytes = "fake-ultra-rec-w8-bytes".toByteArray()
        val dictBytes = "あ\nい\nう\n".toByteArray()
        val bundledDetBytes = "fake-bundled-det".toByteArray()
        val bundledRecBytes = "fake-bundled-rec".toByteArray()
        val bundledDictBytes = "あ\nい\n".toByteArray()

        val testJson = """
            {
              "schema_version": 1,
              "default_tier_id": "balanced_fp16",
              "tiers": [
                {
                  "id": "ultra_lite",
                  "display_name": "Ultra-Lite",
                  "bundled_default": false,
                  "downloadable": true,
                  "total_size_bytes": ${detBytes.size + recBytes.size + dictBytes.size},
                  "savings_vs_gaku_next_pct": 74.2,
                  "gpu_fp16_native": false,
                  "det": { "file": "det_u.tflite", "size_bytes": ${detBytes.size}, "sha256": "${sha256(detBytes)}", "input_shape": [1,640,640,3], "output_shape": [1,640,640,1], "layout": "NHWC" },
                  "rec": { "file": "rec_u.tflite", "size_bytes": ${recBytes.size}, "sha256": "${sha256(recBytes)}", "input_shape": [1,48,640,3], "output_shape": [1,80,7732], "layout": "NHWC" },
                  "dict": { "file": "dict_u.txt", "size_bytes": ${dictBytes.size}, "sha256": "${sha256(dictBytes)}", "lines": 3, "classes": 5 }
                },
                {
                  "id": "balanced_fp16",
                  "display_name": "Balanced FP16",
                  "bundled_default": true,
                  "downloadable": false,
                  "total_size_bytes": ${bundledDetBytes.size + bundledRecBytes.size + bundledDictBytes.size},
                  "savings_vs_gaku_next_pct": 36.9,
                  "gpu_fp16_native": true,
                  "det": { "file": "det_b.tflite", "size_bytes": ${bundledDetBytes.size}, "sha256": "${sha256(bundledDetBytes)}", "input_shape": [1,736,736,3], "output_shape": [1,736,736,1], "layout": "NHWC" },
                  "rec": { "file": "rec_b.tflite", "size_bytes": ${bundledRecBytes.size}, "sha256": "${sha256(bundledRecBytes)}", "input_shape": [1,48,640,3], "output_shape": [1,80,7732], "layout": "NHWC" },
                  "dict": { "file": "dict_b.txt", "size_bytes": ${bundledDictBytes.size}, "sha256": "${sha256(bundledDictBytes)}", "lines": 2, "classes": 4 }
                }
              ]
            }
        """.trimIndent()

        val fakeAssets = mapOf(
            "models/det_b.tflite" to bundledDetBytes,
            "models/rec_b.tflite" to bundledRecBytes,
            "models/dict_b.txt" to bundledDictBytes,
        )

        val root = tmp.newFolder("noBackup")
        val prefs = InMemoryTierStore()
        val mgr = OcrModelTierManager(
            noBackupRoot = root,
            prefs = prefs,
            registryJsonProvider = { testJson },
            assetOpener = { path -> ByteArrayInputStream(fakeAssets.getValue(path)) },
        )

        // Initially defaults to BALANCED_FP16
        assertEquals(OcrModelTierId.BALANCED_FP16, mgr.getActiveTierId())
        assertTrue(mgr.isTierAvailable(OcrModelTierId.BALANCED_FP16))
        assertFalse(mgr.isTierAvailable(OcrModelTierId.ULTRA_LITE))
        assertFalse(mgr.setActiveTier(OcrModelTierId.ULTRA_LITE))

        // Atomic staging of bundled default
        val staged = mgr.resolveModelFiles(OcrModelTierId.BALANCED_FP16)
        assertTrue(staged.fromBundledAssets)
        assertTrue(staged.detFile.isFile)
        assertEquals(bundledDetBytes.size.toLong(), staged.detFile.length())

        // Bad SHA-256 install must throw SecurityException and clean up temp files
        try {
            mgr.installTierFromStreams(
                tierId = OcrModelTierId.ULTRA_LITE,
                detStream = ByteArrayInputStream("corrupted".toByteArray()),
                recStream = ByteArrayInputStream(recBytes),
                dictStream = ByteArrayInputStream(dictBytes),
                verifySha256 = true,
            )
            fail("Expected SecurityException on SHA-256 mismatch")
        } catch (_: SecurityException) {
            // expected
        }
        assertFalse(mgr.isTierAvailable(OcrModelTierId.ULTRA_LITE))
        assertEquals(OcrModelTierId.BALANCED_FP16, mgr.getActiveTierId())

        // Valid SHA-256 install succeeds and activates ULTRA_LITE
        val installed = mgr.installTierFromStreams(
            tierId = OcrModelTierId.ULTRA_LITE,
            detStream = ByteArrayInputStream(detBytes),
            recStream = ByteArrayInputStream(recBytes),
            dictStream = ByteArrayInputStream(dictBytes),
            verifySha256 = true,
            activateImmediately = true,
        )
        assertFalse(installed.fromBundledAssets)
        assertTrue(mgr.isTierAvailable(OcrModelTierId.ULTRA_LITE))
        assertEquals(OcrModelTierId.ULTRA_LITE, mgr.getActiveTierId())

        val summary = mgr.storageSummary()
        assertEquals(OcrModelTierId.ULTRA_LITE, summary.activeTier)
        assertTrue(summary.downloadedTiersBytes >= (detBytes.size + recBytes.size + dictBytes.size).toLong())

        // 1-tap uninstall reclaims disk space and resets active tier to BALANCED_FP16
        val reclaimed = mgr.uninstallTier(OcrModelTierId.ULTRA_LITE)
        assertTrue(reclaimed >= (detBytes.size + recBytes.size + dictBytes.size).toLong())
        assertFalse(mgr.isTierAvailable(OcrModelTierId.ULTRA_LITE))
        assertEquals(OcrModelTierId.BALANCED_FP16, mgr.getActiveTierId())
    }
}
