package app.gaku

import android.content.Context
import app.gaku.ocr.BackendFactory
import app.gaku.ocr.BackendOptions
import app.gaku.ocr.DeviceCapabilities
import app.gaku.ocr.DeviceCapabilityProbe
import app.gaku.ocr.GpuDecisionCache
import app.gaku.ocr.OcrModelTierManager
import app.gaku.ocr.SelectedOcrEngineBundle
import app.gaku.ocr.SharedPrefsGpuDecisionCache
import app.gaku.ocrlitert.LiteRtBackendFactory

/**
 * Standard flavor backend wiring:
 * - Primary engine: LiteRT 2.5.0 (`CompiledModel`, zero GMS) running optimized `balanced_fp16`
 *   PP-OCRv6 models (13.03 MB) with guarded ML Drift GPU -> XNNPACK-FP16 fallback.
 * - Zero MindSpore/HiAI `.ms` models bundled to keep standard APKs lean across arm64-v8a / armeabi-v7a / x86_64.
 */
object FlavorConfig {
    val liteRtFactory = LiteRtBackendFactory()
    val factory: BackendFactory = liteRtFactory
    const val supportsKirinNpu: Boolean = false

    val acceleratorValues = arrayOf("auto", "gpu", "cpu")
    val acceleratorLabels = arrayOf(
        "Auto (GPU → CPU XNNPACK)",
        "GPU (LiteRT ML Drift)",
        "CPU (XNNPACK FP16)",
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
        kirinNpuProvider = null,
    )
}
