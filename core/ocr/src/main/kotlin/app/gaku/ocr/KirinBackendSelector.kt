package app.gaku.ocr

import android.content.Context
import android.content.SharedPreferences
import kotlin.math.abs

enum class AcceleratorPreference(val prefValue: String, val label: String) {
    AUTO("auto", "Auto (Recommended)"),
    KIRIN_NPU("npu", "Kirin NPU (HiAI)"),
    GPU("gpu", "GPU (LiteRT ML Drift)"),
    CPU_XNNPACK("cpu", "CPU (XNNPACK FP16)");

    companion object {
        fun fromPref(value: String?): AcceleratorPreference = when (value?.trim()?.lowercase()) {
            "npu", "kirin_npu", "hiai" -> KIRIN_NPU
            "gpu" -> GPU
            "cpu", "xnnpack" -> CPU_XNNPACK
            else -> AUTO
        }
    }
}

enum class ActiveBackendTier(val displayName: String) {
    KIRIN_NPU("Kirin NPU (HiAI)"),
    LITERT_GPU("GPU"),
    LITERT_CPU_XNNPACK("XNNPACK-FP16"),
}

enum class GpuBackendChoice { AUTOMATIC, OPENCL, OPENGL }

enum class GpuPrecisionChoice(val shortTag: String) {
    FP16_WITH_FP32_ACCUM("FP16/32acc"),
    FP32("FP32"),
}

data class GpuAttemptConfig(
    val backend: GpuBackendChoice,
    val precision: GpuPrecisionChoice,
    val allowShaderCache: Boolean,
)

/**
 * Rich runtime telemetry exposed to Settings, Diagnostics UI, and OCR benchmark reports.
 */
data class OcrBackendTelemetry(
    val engineVersion: String = "LiteRT 2.5",
    val activeTier: ActiveBackendTier,
    val activeBadge: String,
    val detBackendDescription: String,
    val recBackendDescription: String,
    val socName: String,
    val gpuRenderer: String,
    val threadsUsed: Int,
    val fullyAccelerated: Boolean,
    val fallbackReason: String? = null,
    val hiAiDetected: Boolean,
    val gmsFree: Boolean,
    val modelTierId: String,
    val modelTierDisplayName: String = modelTierId,
    val modelTierSizeMb: Double = 0.0,
    val modelLoadMs: Long = 0L,
    val stageTimingsMs: Map<String, Long> = emptyMap(),
)

/**
 * Persisted GPU probe decision cache keyed by `(appVersion, modelHash, gpuRendererFingerprint)`
 * so verified GPUs skip redundant probes and failing/drifting GPUs fall straight to XNNPACK.
 */
interface GpuDecisionCache {
    fun getDecision(cacheKey: String): GpuCachedDecision?
    fun putDecision(cacheKey: String, decision: GpuCachedDecision)
    fun clear()

    companion object {
        fun makeKey(appVersion: String, modelHash: String, gpuRendererFingerprint: String): String =
            "gpu_v1_${appVersion}_${modelHash}_${gpuRendererFingerprint}"
    }
}

sealed class GpuCachedDecision {
    data class Verified(val config: GpuAttemptConfig) : GpuCachedDecision()
    data class Rejected(val reason: String) : GpuCachedDecision()

    fun serialize(): String = when (this) {
        is Verified -> "OK|${config.backend.name}|${config.precision.name}|${config.allowShaderCache}"
        is Rejected -> "FAIL|$reason"
    }

    companion object {
        fun deserialize(raw: String?): GpuCachedDecision? {
            if (raw.isNullOrBlank()) return null
            val parts = raw.split('|')
            return when (parts.firstOrNull()) {
                "OK" -> {
                    if (parts.size < 4) return null
                    val backend = runCatching { GpuBackendChoice.valueOf(parts[1]) }.getOrNull() ?: return null
                    val precision = runCatching { GpuPrecisionChoice.valueOf(parts[2]) }.getOrNull() ?: return null
                    val shader = parts[3].toBooleanStrictOrNull() ?: false
                    Verified(GpuAttemptConfig(backend, precision, shader))
                }
                "FAIL" -> Rejected(parts.drop(1).joinToString("|").ifBlank { "Previously failed GPU self-test" })
                else -> null
            }
        }
    }
}

class SharedPrefsGpuDecisionCache(private val prefs: SharedPreferences) : GpuDecisionCache {
    constructor(context: Context) : this(
        context.getSharedPreferences("gaku_gpu_probe_cache", Context.MODE_PRIVATE)
    )

    override fun getDecision(cacheKey: String): GpuCachedDecision? =
        GpuCachedDecision.deserialize(prefs.getString(cacheKey, null))

    override fun putDecision(cacheKey: String, decision: GpuCachedDecision) {
        prefs.edit().putString(cacheKey, decision.serialize()).apply()
    }

    override fun clear() {
        prefs.edit().clear().apply()
    }
}

class InMemoryGpuDecisionCache : GpuDecisionCache {
    private val map = HashMap<String, GpuCachedDecision>()
    override fun getDecision(cacheKey: String): GpuCachedDecision? = map[cacheKey]
    override fun putDecision(cacheKey: String, decision: GpuCachedDecision) {
        map[cacheKey] = decision
    }
    override fun clear() = map.clear()
}

data class SanityCheckResult(
    val passed: Boolean,
    val reason: String? = null,
    val minValue: Float = 0f,
    val maxValue: Float = 0f,
    val durationMs: Long = 0L,
)

/**
 * 1-shot numerical sanity check executed once when qualifying a GPU or NPU backend:
 * feeds a deterministic non-uniform tensor and verifies zero NaN/Inf and valid dynamic range.
 */
object NumericalSanityGuard {

    fun verify(kind: ModelKind, backend: InferenceBackend, maxDurationMs: Long = 5_000L): SanityCheckResult {
        val inCount = backend.inputShape.fold(1) { a, b -> a * b }
        val expectedOutCount = backend.outputShape.fold(1) { a, b -> a * b }
        if (inCount <= 0 || expectedOutCount <= 0) {
            return SanityCheckResult(false, "Invalid tensor shape")
        }

        // Deterministic synthetic pattern in [-1, 1] simulating realistic text contrast.
        val input = FloatArray(inCount) { idx ->
            val v = ((idx * 31 + 17) and 0xFF) / 127.5f - 1.0f
            v * 0.75f
        }

        val t0 = System.nanoTime()
        val output = try {
            backend.run(input)
        } catch (t: Throwable) {
            return SanityCheckResult(false, "Inference threw ${t.javaClass.simpleName}: ${t.message}")
        }
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L

        if (elapsedMs > maxDurationMs) {
            return SanityCheckResult(false, "Watchdog exceeded (${elapsedMs}ms > ${maxDurationMs}ms)", durationMs = elapsedMs)
        }
        if (output.size != expectedOutCount) {
            return SanityCheckResult(
                false,
                "Output size mismatch: got ${output.size}, expected $expectedOutCount",
                durationMs = elapsedMs,
            )
        }

        var minV = Float.POSITIVE_INFINITY
        var maxV = Float.NEGATIVE_INFINITY
        var nonZero = false
        for (v in output) {
            if (v.isNaN() || v.isInfinite()) {
                return SanityCheckResult(false, "Non-finite output detected (NaN/Inf)", durationMs = elapsedMs)
            }
            if (v < minV) minV = v
            if (v > maxV) maxV = v
            if (abs(v) > 1e-7f) nonZero = true
        }

        if (!nonZero) {
            return SanityCheckResult(false, "Degenerate all-zero output", minV, maxV, elapsedMs)
        }

        val dynamicRange = maxV - minV
        if (kind == ModelKind.REC) {
            // Softmax/logit outputs across T x C must not collapse to a single constant value.
            if (dynamicRange < 1e-5f) {
                return SanityCheckResult(false, "Collapsed REC output range ($dynamicRange)", minV, maxV, elapsedMs)
            }
            if (minV < -1e4f || maxV > 1e4f) {
                return SanityCheckResult(false, "Exploding REC output range [$minV, $maxV]", minV, maxV, elapsedMs)
            }
        } else {
            // DBNet probability map outputs should lie in a bounded probability/logit range.
            if (minV < -100f || maxV > 100f) {
                return SanityCheckResult(false, "Exploding DET output range [$minV, $maxV]", minV, maxV, elapsedMs)
            }
        }

        return SanityCheckResult(true, null, minV, maxV, elapsedMs)
    }
}

/** Provider interface allowing [KirinBackendSelector] to instantiate backends cleanly and remain JVM-testable. */
interface TieredBackendProvider {
    val supportsKirinNpu: Boolean

    /** Attempts Tier 1 Kirin DaVinci NPU pair (det, rec, matching charset lines). Null if unavailable. */
    fun createKirinNpuPair(threads: Int): SelectedBackendPair? = null

    /** Attempts Tier 2 LiteRT 2.5 ML Drift GPU backend for a single model. */
    fun createLiteRtGpu(
        kind: ModelKind,
        config: GpuAttemptConfig,
        caps: DeviceCapabilities,
    ): InferenceBackend

    /** Creates Tier 3 LiteRT 2.5 XNNPACK-FP16 CPU backend (guaranteed universal floor). */
    fun createLiteRtCpu(
        kind: ModelKind,
        threads: Int,
        caps: DeviceCapabilities,
    ): InferenceBackend

    /** Charset lines matching the active LiteRT tier (e.g., 7,730 JP-pruned lines or 18,708 full lines). */
    fun loadLiteRtCharsetLines(): List<String>
}

data class SelectedBackendPair(
    val det: InferenceBackend,
    val rec: InferenceBackend,
    val charsetLines: List<String>,
)

data class SelectedOcrEngineBundle(
    val det: InferenceBackend,
    val rec: InferenceBackend,
    val charset: List<String>,
    val telemetry: OcrBackendTelemetry,
)

/**
 * Implements the 3-tier Huawei Kirin + universal Android fallback state machine from #14:
 *   1. Tier 1: Kirin DaVinci NPU (Huawei flavor + HiAI runtime detected)
 *   2. Tier 2: LiteRT 2.5 ML Drift GPU (Mali/Maleoon/Adreno guarded; rejects SwiftShader/llvmpipe;
 *              Maleoon disables shader cache by default; requires `isNonCpuFullyAccelerated` + 1-shot sanity check)
 *   3. Tier 3: LiteRT 2.5 XNNPACK-FP16 CPU + Arm KleidiAI (guaranteed floor, capped to physical big cores 2..4)
 */
class KirinBackendSelector(
    private val capabilities: DeviceCapabilities,
    private val gpuCache: GpuDecisionCache,
    private val appVersion: String = "3.0.0",
    private val sanityChecker: (ModelKind, InferenceBackend) -> SanityCheckResult = { k, b ->
        NumericalSanityGuard.verify(k, b)
    },
) {

    fun gpuAttemptPlanFor(caps: DeviceCapabilities, allowShaderCacheOverride: Boolean = true): List<GpuAttemptConfig> {
        if (caps.gpu.isSoftwareGpu || caps.gpu.vendor == GpuVendor.UNKNOWN) return emptyList()
        return when (caps.gpu.vendor) {
            GpuVendor.MALEOON -> listOf(
                // Maleoon 910/920/935: shader cache disabled by default until driver is verified.
                GpuAttemptConfig(GpuBackendChoice.OPENCL, GpuPrecisionChoice.FP16_WITH_FP32_ACCUM, allowShaderCache = false),
                GpuAttemptConfig(GpuBackendChoice.OPENGL, GpuPrecisionChoice.FP16_WITH_FP32_ACCUM, allowShaderCache = false),
            )
            GpuVendor.MALI -> listOf(
                GpuAttemptConfig(GpuBackendChoice.OPENCL, GpuPrecisionChoice.FP16_WITH_FP32_ACCUM, allowShaderCache = allowShaderCacheOverride),
                GpuAttemptConfig(GpuBackendChoice.OPENGL, GpuPrecisionChoice.FP16_WITH_FP32_ACCUM, allowShaderCache = allowShaderCacheOverride),
                GpuAttemptConfig(GpuBackendChoice.OPENCL, GpuPrecisionChoice.FP32, allowShaderCache = allowShaderCacheOverride),
            )
            else -> listOf(
                GpuAttemptConfig(GpuBackendChoice.AUTOMATIC, GpuPrecisionChoice.FP16_WITH_FP32_ACCUM, allowShaderCache = allowShaderCacheOverride),
                GpuAttemptConfig(GpuBackendChoice.OPENCL, GpuPrecisionChoice.FP16_WITH_FP32_ACCUM, allowShaderCache = allowShaderCacheOverride),
                GpuAttemptConfig(GpuBackendChoice.OPENGL, GpuPrecisionChoice.FP16_WITH_FP32_ACCUM, allowShaderCache = allowShaderCacheOverride),
                GpuAttemptConfig(GpuBackendChoice.AUTOMATIC, GpuPrecisionChoice.FP32, allowShaderCache = allowShaderCacheOverride),
            )
        }
    }

    fun select(
        provider: TieredBackendProvider,
        options: BackendOptions,
        tierSpec: OcrModelTierSpec,
        modelHash: String,
    ): SelectedOcrEngineBundle {
        val t0 = System.currentTimeMillis()
        val pref = AcceleratorPreference.fromPref(options.accelerator)
        val threads = capabilities.optimalCpuThreads(options.threads)
        val fallbackReasons = ArrayList<String>()

        // ---- Tier 1: Huawei Kirin DaVinci NPU (Huawei flavor + HiAI detected) ----
        val wantsNpu = pref == AcceleratorPreference.KIRIN_NPU ||
            (pref == AcceleratorPreference.AUTO && provider.supportsKirinNpu && capabilities.isKirin)
        if (wantsNpu) {
            if (!provider.supportsKirinNpu) {
                fallbackReasons.add("Kirin NPU module not bundled in standard flavor")
            } else if (!capabilities.hiAiDetected) {
                fallbackReasons.add("HiAI NPU runtime not detected on device")
            } else {
                val npuPair = try {
                    provider.createKirinNpuPair(threads)
                } catch (t: Throwable) {
                    fallbackReasons.add("Kirin NPU init failed: ${t.message ?: t.javaClass.simpleName}")
                    null
                }
                if (npuPair != null) {
                    val detCheck = sanityChecker(ModelKind.DET, npuPair.det)
                    val recCheck = if (detCheck.passed) sanityChecker(ModelKind.REC, npuPair.rec) else null
                    if (detCheck.passed && recCheck?.passed == true) {
                        val loadMs = System.currentTimeMillis() - t0
                        val fullAcc = npuPair.det.isNonCpuFullyAccelerated && npuPair.rec.isNonCpuFullyAccelerated
                        val badge = buildBadge(
                            engine = "Kirin NPU (HiAI)",
                            soc = capabilities.socDisplayName,
                            detail = if (fullAcc) "DaVinci NPU" else "NPU+CPU",
                        )
                        return SelectedOcrEngineBundle(
                            det = npuPair.det,
                            rec = npuPair.rec,
                            charset = PaddleOcr.loadCharset(npuPair.charsetLines),
                            telemetry = OcrBackendTelemetry(
                                engineVersion = "MindSpore-HiAI + LiteRT 2.5",
                                activeTier = ActiveBackendTier.KIRIN_NPU,
                                activeBadge = badge,
                                detBackendDescription = npuPair.det.description,
                                recBackendDescription = npuPair.rec.description,
                                socName = capabilities.socDisplayName,
                                gpuRenderer = capabilities.gpu.renderer.ifBlank { capabilities.gpu.vendor.displayName },
                                threadsUsed = threads,
                                fullyAccelerated = fullAcc,
                                fallbackReason = null,
                                hiAiDetected = capabilities.hiAiDetected,
                                gmsFree = capabilities.gmsFree,
                                modelTierId = tierSpec.tierId.id,
                                modelTierDisplayName = tierSpec.displayName,
                                modelTierSizeMb = tierSpec.totalSizeMb,
                                modelLoadMs = loadMs,
                            ),
                        )
                    } else {
                        val reason = detCheck.reason ?: recCheck?.reason ?: "Kirin NPU sanity check failed"
                        fallbackReasons.add("Kirin NPU sanity failed: $reason")
                        runCatching { npuPair.det.close() }
                        runCatching { npuPair.rec.close() }
                    }
                } else if (fallbackReasons.isEmpty()) {
                    fallbackReasons.add("Kirin NPU unavailable")
                }
            }
        }

        val charsetLines = provider.loadLiteRtCharsetLines()

        // ---- Tier 2: LiteRT 2.5 ML Drift GPU (Mali / Maleoon / Adreno guarded) ----
        val wantsGpu = pref == AcceleratorPreference.GPU ||
            (pref == AcceleratorPreference.AUTO && options.allowAutoGpu && tierSpec.gpuFp16Native) ||
            (pref == AcceleratorPreference.KIRIN_NPU && options.allowAutoGpu && tierSpec.gpuFp16Native)

        if (wantsGpu) {
            if (capabilities.gpu.isSoftwareGpu) {
                fallbackReasons.add("Software GPU rejected (${capabilities.gpu.renderer.ifBlank { "software" }})")
            } else if (capabilities.gpu.vendor == GpuVendor.UNKNOWN) {
                fallbackReasons.add("No hardware EGL GPU detected")
            } else {
                val cacheKey = GpuDecisionCache.makeKey(appVersion, modelHash, capabilities.gpuRendererFingerprint)
                val cached = gpuCache.getDecision(cacheKey)
                if (cached is GpuCachedDecision.Rejected && pref != AcceleratorPreference.GPU) {
                    fallbackReasons.add("Cached GPU fallback: ${cached.reason}")
                } else {
                    val attempts = when (cached) {
                        is GpuCachedDecision.Verified -> listOf(cached.config)
                        else -> gpuAttemptPlanFor(capabilities, options.allowShaderCache)
                    }
                    var verifiedGpu: Pair<Pair<InferenceBackend, InferenceBackend>, GpuAttemptConfig>? = null
                    var lastGpuFailure: String? = null

                    for (cfg in attempts) {
                        var detGpu: InferenceBackend? = null
                        var recGpu: InferenceBackend? = null
                        try {
                            detGpu = provider.createLiteRtGpu(ModelKind.DET, cfg, capabilities)
                            recGpu = provider.createLiteRtGpu(ModelKind.REC, cfg, capabilities)

                            if (!detGpu.isNonCpuFullyAccelerated || !recGpu.isNonCpuFullyAccelerated) {
                                lastGpuFailure = "GPU not fully accelerated (det=${detGpu.isNonCpuFullyAccelerated}, rec=${recGpu.isNonCpuFullyAccelerated})"
                                runCatching { detGpu.close() }
                                runCatching { recGpu.close() }
                                continue
                            }

                            // Run 1-shot numerical sanity check unless already verified in cache.
                            if (cached !is GpuCachedDecision.Verified) {
                                val detSanity = sanityChecker(ModelKind.DET, detGpu)
                                val recSanity = if (detSanity.passed) sanityChecker(ModelKind.REC, recGpu) else null
                                if (!detSanity.passed || recSanity?.passed != true) {
                                    lastGpuFailure = "GPU sanity check failed: ${detSanity.reason ?: recSanity?.reason}"
                                    runCatching { detGpu.close() }
                                    runCatching { recGpu.close() }
                                    continue
                                }
                            }

                            verifiedGpu = (detGpu to recGpu) to cfg
                            break
                        } catch (t: Throwable) {
                            lastGpuFailure = "GPU ${cfg.backend}/${cfg.precision} error: ${t.message ?: t.javaClass.simpleName}"
                            runCatching { detGpu?.close() }
                            runCatching { recGpu?.close() }
                        }
                    }

                    if (verifiedGpu != null) {
                        val (pair, cfg) = verifiedGpu
                        if (cached !is GpuCachedDecision.Verified) {
                            gpuCache.putDecision(cacheKey, GpuCachedDecision.Verified(cfg))
                        }
                        val loadMs = System.currentTimeMillis() - t0
                        val gpuLabel = capabilities.gpu.renderer.ifBlank { capabilities.gpu.vendor.displayName }
                        val badge = buildBadge(
                            engine = "LiteRT 2.5",
                            soc = capabilities.socDisplayName,
                            detail = "$gpuLabel GPU (${cfg.precision.shortTag})",
                        )
                        return SelectedOcrEngineBundle(
                            det = pair.first,
                            rec = pair.second,
                            charset = PaddleOcr.loadCharset(charsetLines),
                            telemetry = OcrBackendTelemetry(
                                engineVersion = "LiteRT 2.5",
                                activeTier = ActiveBackendTier.LITERT_GPU,
                                activeBadge = badge,
                                detBackendDescription = pair.first.description,
                                recBackendDescription = pair.second.description,
                                socName = capabilities.socDisplayName,
                                gpuRenderer = gpuLabel,
                                threadsUsed = threads,
                                fullyAccelerated = true,
                                fallbackReason = fallbackReasons.takeIf { it.isNotEmpty() }?.joinToString("; "),
                                hiAiDetected = capabilities.hiAiDetected,
                                gmsFree = capabilities.gmsFree,
                                modelTierId = tierSpec.tierId.id,
                                modelTierDisplayName = tierSpec.displayName,
                                modelTierSizeMb = tierSpec.totalSizeMb,
                                modelLoadMs = loadMs,
                            ),
                        )
                    } else if (lastGpuFailure != null) {
                        gpuCache.putDecision(cacheKey, GpuCachedDecision.Rejected(lastGpuFailure))
                        fallbackReasons.add(lastGpuFailure)
                    }
                }
            }
        }

        // ---- Tier 3: LiteRT 2.5 XNNPACK-FP16 CPU + Arm KleidiAI (Guaranteed Floor) ----
        val detCpu = provider.createLiteRtCpu(ModelKind.DET, threads, capabilities)
        val recCpu = try {
            provider.createLiteRtCpu(ModelKind.REC, threads, capabilities)
        } catch (t: Throwable) {
            runCatching { detCpu.close() }
            throw t
        }
        val loadMs = System.currentTimeMillis() - t0
        val badge = buildBadge(
            engine = "LiteRT 2.5",
            soc = capabilities.socDisplayName,
            detail = "XNNPACK-FP16 (${threads}T)",
        )
        return SelectedOcrEngineBundle(
            det = detCpu,
            rec = recCpu,
            charset = PaddleOcr.loadCharset(charsetLines),
            telemetry = OcrBackendTelemetry(
                engineVersion = "LiteRT 2.5",
                activeTier = ActiveBackendTier.LITERT_CPU_XNNPACK,
                activeBadge = badge,
                detBackendDescription = detCpu.description,
                recBackendDescription = recCpu.description,
                socName = capabilities.socDisplayName,
                gpuRenderer = capabilities.gpu.renderer.ifBlank { capabilities.gpu.vendor.displayName },
                threadsUsed = threads,
                fullyAccelerated = false,
                fallbackReason = fallbackReasons.takeIf { it.isNotEmpty() }?.joinToString("; "),
                hiAiDetected = capabilities.hiAiDetected,
                gmsFree = capabilities.gmsFree,
                modelTierId = tierSpec.tierId.id,
                modelTierDisplayName = tierSpec.displayName,
                modelTierSizeMb = tierSpec.totalSizeMb,
                modelLoadMs = loadMs,
            ),
        )
    }

    companion object {
        fun buildBadge(engine: String, soc: String, detail: String): String =
            if (soc.isNotBlank() && soc != "Android") "$engine • $soc • $detail" else "$engine • $detail"
    }
}
