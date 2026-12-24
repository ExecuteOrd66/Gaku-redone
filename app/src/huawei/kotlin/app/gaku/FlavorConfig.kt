package app.gaku

import android.content.Context
import app.gaku.ocr.BackendFactory
import app.gaku.ocr.BackendOptions
import app.gaku.ocr.DeviceCapabilities
import app.gaku.ocr.DeviceCapabilityProbe
import app.gaku.ocr.GpuDecisionCache
import app.gaku.ocr.ModelKind
import app.gaku.ocr.OcrModelTierManager
import app.gaku.ocr.SelectedBackendPair
import app.gaku.ocr.SelectedOcrEngineBundle
import app.gaku.ocr.SharedPrefsGpuDecisionCache
import app.gaku.ocrlitert.LiteRtBackendFactory
import app.gaku.ocrmindspore.MindSporeBackend
import app.gaku.ocrmindspore.MindSporeBackendFactory
import java.io.File

/**
 * Huawei Kirin flavor backend wiring (`arm64-v8a`, zero GMS):
 * - Primary engine: LiteRT 2.5.0 (`:core:ocr-litert`) running optimized `balanced_fp16` PP-OCRv6 models.
 * - Optional Tier 1: Kirin DaVinci NPU via MindSpore Lite 2.6 + HiAI DDK (`:core:ocr-mindspore`),
 *   automatically falling back to LiteRT 2.5.0 GPU (Mali/Maleoon guarded) -> XNNPACK-FP16 (4T big cores)
 *   whenever HiAI is absent or fails the 1-shot numerical sanity guard.
 */
object FlavorConfig {
    val liteRtFactory = LiteRtBackendFactory()
    val mindSporeFactory = MindSporeBackendFactory()

    /** Primary engine is LiteRT 2.5.0 across both standard and huawei flavors. */
    val factory: BackendFactory = liteRtFactory
    const val supportsKirinNpu: Boolean = true

    val acceleratorValues = arrayOf("auto", "npu", "gpu", "cpu")
    val acceleratorLabels = arrayOf(
        "Auto (Kirin NPU → LiteRT GPU → XNNPACK)",
        "Kirin NPU (HiAI)",
        "GPU (LiteRT ML Drift)",
        "CPU (LiteRT XNNPACK FP16)",
    )

    fun createSelectedOcrEngine(
        context: Context,
        options: BackendOptions,
        tierManager: OcrModelTierManager = OcrModelTierManager(context),
        capabilities: DeviceCapabilities = DeviceCapabilityProbe.probe(),
        gpuCache: GpuDecisionCache = SharedPrefsGpuDecisionCache(context),
    ): SelectedOcrEngineBundle = liteRtFactory.createSelectedBundle(
        context = context,
        options = options,
        tierManager = tierManager,
        capabilities = capabilities,
        gpuCache = gpuCache,
        kirinNpuProvider = { threads ->
            createKirinNpuPairOrNull(context, tierManager, threads)
        },
    )

    private fun createKirinNpuPairOrNull(
        context: Context,
        tierManager: OcrModelTierManager,
        threads: Int,
    ): SelectedBackendPair? {
        val stageDir = File(context.noBackupFilesDir, "ocr_models/staged/kirin_npu").apply { mkdirs() }
        val detFile = runCatching {
            tierManager.stageAssetAtomically(
                assetPath = mindSporeFactory.modelAssetName(ModelKind.DET),
                targetFile = File(stageDir, "ppocrv6_small_det_736.ms"),
            )
        }.getOrNull() ?: return null
        val recFile = runCatching {
            tierManager.stageAssetAtomically(
                assetPath = mindSporeFactory.modelAssetName(ModelKind.REC),
                targetFile = File(stageDir, "ppocrv6_small_rec_640.ms"),
            )
        }.getOrNull() ?: return null
        val dictLines = runCatching {
            context.assets.open(mindSporeFactory.dictAssetName()).bufferedReader(Charsets.UTF_8).use { it.readLines() }
        }.getOrNull() ?: return null

        val det = MindSporeBackend.createNpuTierOrNull(detFile, threads) ?: return null
        val rec = MindSporeBackend.createNpuTierOrNull(recFile, threads)
        if (rec == null) {
            runCatching { det.close() }
            return null
        }
        return SelectedBackendPair(det = det, rec = rec, charsetLines = dictLines)
    }
}
