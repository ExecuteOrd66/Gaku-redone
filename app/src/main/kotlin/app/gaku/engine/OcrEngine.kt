package app.gaku.engine

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import app.gaku.FlavorConfig
import app.gaku.Settings
import app.gaku.dictionary.Dictionary
import app.gaku.dictionary.OcrCorrector
import app.gaku.model.OcrResult
import app.gaku.model.TextDirection
import app.gaku.ocr.BackendOptions
import app.gaku.ocr.DeviceCapabilities
import app.gaku.ocr.DeviceCapabilityProbe
import app.gaku.ocr.GpuDecisionCache
import app.gaku.ocr.OcrBackendTelemetry
import app.gaku.ocr.OcrModelTierId
import app.gaku.ocr.OcrModelTierManager
import app.gaku.ocr.PaddleOcr
import app.gaku.ocr.SharedPrefsGpuDecisionCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Owns the LiteRT 2.5.0 (+ Kirin NPU on huawei flavor) OCR pipeline:
 * - Resolves the active [OcrModelTierId] via [OcrModelTierManager] (`balanced_fp16` 13.0 MB bundled default)
 * - Runs the 3-tier Kirin/Android fallback selector (`NPU -> ML Drift GPU -> XNNPACK-FP16`) via [FlavorConfig.createSelectedOcrEngine]
 * - Serialises inference and rebuilds lazily whenever accelerator, threads, or active model tier changes
 * - Exposes live [OcrBackendTelemetry] and per-stage timings to Settings & Diagnostics
 */
class OcrEngine(
    private val context: Context,
    private val settings: Settings,
    private val dict: Dictionary,
    val tierManager: OcrModelTierManager = OcrModelTierManager(context),
    val gpuCache: GpuDecisionCache = SharedPrefsGpuDecisionCache(context),
) {

    private val mutex = Mutex()
    private var ocr: PaddleOcr? = null
    private var builtWith: Pair<BackendOptions, OcrModelTierId>? = null
    private val corrector by lazy { OcrCorrector(dict) }

    @Volatile var loadTimeMs = 0L; private set
    @Volatile var lastError: String? = null; private set
    @Volatile var telemetry: OcrBackendTelemetry? = null; private set
    @Volatile var capabilities: DeviceCapabilities = DeviceCapabilityProbe.probe(); private set

    val description: String
        get() = telemetry?.activeBadge
            ?: ocr?.description
            ?: "${FlavorConfig.factory.engineName} (${tierManager.getActiveTierSpec().displayName})"

    /** Forces reload on next OCR / warmUp (call after switching model tier or clearing GPU probe cache). */
    suspend fun invalidate() = withContext(Dispatchers.Default) {
        mutex.withLock {
            runCatching { ocr?.close() }
            ocr = null
            builtWith = null
            telemetry = null
        }
    }

    private fun ensure(): PaddleOcr {
        val activeTier = tierManager.getActiveTierId()
        val opts = BackendOptions(settings.accelerator, settings.threads)
        val key = opts to activeTier
        ocr?.let {
            if (builtWith == key) return it
            runCatching { it.close() }
            ocr = null
        }

        val t0 = System.currentTimeMillis()
        try {
            val caps = DeviceCapabilityProbe.probe()
            capabilities = caps
            val bundle = FlavorConfig.createSelectedOcrEngine(
                context = context,
                options = opts,
                tierManager = tierManager,
                capabilities = caps,
                gpuCache = gpuCache,
            )
            val p = PaddleOcr(
                det = bundle.det,
                rec = bundle.rec,
                charset = bundle.charset,
                engine = bundle.telemetry.activeBadge,
                telemetry = bundle.telemetry,
            )
            val elapsed = System.currentTimeMillis() - t0
            ocr = p
            builtWith = key
            lastError = null
            loadTimeMs = elapsed
            telemetry = bundle.telemetry.copy(modelLoadMs = elapsed)
            Log.i(TAG, "OCR ready in ${loadTimeMs}ms: ${bundle.telemetry.activeBadge} [${activeTier.id}]")
            return p
        } catch (t: Throwable) {
            lastError = t.toString()
            Log.e(TAG, "OCR init failed", t)
            throw t
        }
    }

    suspend fun warmUp() = withContext(Dispatchers.Default) {
        mutex.withLock { runCatching { ensure() } }
    }

    suspend fun recognize(
        bitmap: Bitmap,
        direction: TextDirection = settings.textDirection,
        correct: Boolean = settings.autoCorrect,
    ): OcrResult = withContext(Dispatchers.Default) {
        mutex.withLock {
            val engine = ensure()
            val raw = engine.recognize(bitmap, direction).let {
                if (settings.stripFurigana) Furigana.strip(it) else it
            }
            val finalResult = if (!correct) raw else {
                val t = System.currentTimeMillis()
                val c = runCatching {
                    corrector.lowConfidence = settings.correctThreshold
                    corrector.correct(raw)
                }.getOrElse { raw }
                c.copy(timingsMs = c.timingsMs + ("correct" to (System.currentTimeMillis() - t)))
            }
            telemetry = telemetry?.copy(stageTimingsMs = finalResult.timingsMs)
            finalResult
        }
    }

    companion object {
        private const val TAG = "OcrEngine"
    }
}
