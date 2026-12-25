package app.gaku.ocrlitert

import android.content.Context
import android.util.Log
import app.gaku.ocr.BackendFactory
import app.gaku.ocr.BackendOptions
import app.gaku.ocr.DeviceCapabilities
import app.gaku.ocr.DeviceCapabilityProbe
import app.gaku.ocr.GpuAttemptConfig
import app.gaku.ocr.GpuBackendChoice
import app.gaku.ocr.GpuDecisionCache
import app.gaku.ocr.GpuPrecisionChoice
import app.gaku.ocr.InferenceBackend
import app.gaku.ocr.KirinBackendSelector
import app.gaku.ocr.ModelKind
import app.gaku.ocr.OcrModelTierId
import app.gaku.ocr.OcrModelTierManager
import app.gaku.ocr.SelectedBackendPair
import app.gaku.ocr.SelectedOcrEngineBundle
import app.gaku.ocr.SharedPrefsGpuDecisionCache
import app.gaku.ocr.TensorLayout
import app.gaku.ocr.TieredBackendProvider
import app.gaku.ocr.inferLayout
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.security.MessageDigest

/**
 * Pure LiteRT 2.5.0 backend using the modern [CompiledModel] API (ZERO legacy `org.tensorflow.lite.*`,
 * ZERO Google Play Services / GMS dependencies).
 *
 * Lifecycle & performance contracts (per LiteRT 2.5.0 spec):
 * - Shares a single process-wide [Environment] across all detector and recognizer models.
 * - Loads models via [CompiledModel.create] from mmap-backed files staged atomically (`.tmp` -> rename)
 *   into `noBackupFilesDir`.
 * - Preallocates and reuses [TensorBuffer]s across inferences and closes buffers *before* closing
 *   [CompiledModel], including on init/warm-up failure.
 * - CPU XNNPACK + Arm KleidiAI: `xnnPackFlags = 0x23` (FP16 + INT8/UINT8 + transient indirection buffer),
 *   persistent weight cache in `codeCacheDir`, and Kirin Taishan SMT-aware thread capping (`2..4` physical big cores).
 * - ML Drift GPU: `Precision.FP16_WITH_FP32_ACCUM` + `infiniteFloatCapping = true`, guarded shader cache
 *   (disabled by default on Huawei Maleoon GPUs), verified via `isNonCpuFullyAccelerated()` + 1-shot
 *   numerical sanity check in [KirinBackendSelector].
 */
class LiteRtBackend private constructor(
    private val compiledModel: CompiledModel,
    private val inputBuffers: List<TensorBuffer>,
    private val outputBuffers: List<TensorBuffer>,
    override val inputShape: IntArray,
    override val outputShape: IntArray,
    override val description: String,
    override val isNonCpuFullyAccelerated: Boolean,
) : InferenceBackend {

    override val inputLayout: TensorLayout = inferLayout(inputShape)

    @Volatile
    private var closed = false

    // Reusable output transfer buffers initialized after the first readFloat() verifies native size,
    // avoiding ~2.1 MB/call Android ART Large Object Space allocations across multi-line OCR scans.
    private var outputDirectBuf: ByteBuffer? = null
    private var outputFloatView: FloatBuffer? = null
    private var outputFloatArray: FloatArray? = null
    private var reusableOutputDisabled = false

    override val lastNativeInferenceDurationNs: Long
        get() = if (closed) -1L else runCatching { compiledModel.lastNativeInferenceDurationNanoseconds }.getOrDefault(-1L)

    override fun run(input: FloatArray): FloatArray {
        check(!closed) { "LiteRtBackend already closed" }
        inputBuffers[0].writeFloat(input)
        compiledModel.run(inputBuffers, outputBuffers)

        if (!reusableOutputDisabled) {
            val buf = outputDirectBuf
            val view = outputFloatView
            val arr = outputFloatArray
            if (buf != null && view != null && arr != null) {
                try {
                    buf.clear()
                    outputBuffers[0].read(buf)
                    view.clear()
                    view.get(arr)
                    return arr
                } catch (t: Throwable) {
                    Log.w(TAG, "TensorBuffer.read(ByteBuffer) failed; falling back to readFloat()", t)
                    reusableOutputDisabled = true
                    outputDirectBuf = null
                    outputFloatView = null
                    outputFloatArray = null
                }
            } else {
                val first = outputBuffers[0].readFloat()
                if (first.isNotEmpty() && first.size.toLong() * 4L <= Int.MAX_VALUE) {
                    runCatching {
                        val direct = ByteBuffer.allocateDirect(first.size * 4).order(ByteOrder.nativeOrder())
                        outputDirectBuf = direct
                        outputFloatView = direct.asFloatBuffer()
                        outputFloatArray = first
                    }.onFailure {
                        reusableOutputDisabled = true
                    }
                } else {
                    reusableOutputDisabled = true
                }
                return first
            }
        }
        return outputBuffers[0].readFloat()
    }

    override fun close() {
        if (closed) return
        closed = true
        outputDirectBuf = null
        outputFloatView = null
        outputFloatArray = null
        closeSafely(compiledModel, inputBuffers, outputBuffers)
    }

    companion object {
        private const val TAG = "LiteRtBackend"

        /**
         * 0x03 (default FP16 + INT8/UINT8 XNNPACK kernels) | 0x20 (transient indirection buffer:
         * ~1% latency impact for major RAM reduction on mobile devices). NEVER pass 0x20 alone.
         */
        const val XNNPACK_FLAGS_DEFAULT_PLUS_TRANSIENT = 0x23

        @Volatile
        private var sharedEnv: Environment? = null

        /** Single process-wide LiteRT 2.5.0 [Environment] shared across det & rec models. */
        fun getSharedEnvironment(): Environment {
            sharedEnv?.let { return it }
            return synchronized(this) {
                sharedEnv ?: Environment.create().also { sharedEnv = it }
            }
        }

        private fun closeSafely(
            cm: CompiledModel?,
            inputs: List<TensorBuffer>?,
            outputs: List<TensorBuffer>?,
        ) {
            // Mandatory LiteRT 2.5.0 order: destroy all TensorBuffers BEFORE CompiledModel.
            inputs?.forEach { runCatching { it.close() } }
            outputs?.forEach { runCatching { it.close() } }
            cm?.let { runCatching { it.close() } }
        }

        /**
         * Creates a LiteRT 2.5.0 ML Drift GPU [CompiledModel] backed by an on-disk `.tflite` file.
         * Callers (such as [KirinBackendSelector]) verify [isNonCpuFullyAccelerated] and run the
         * 1-shot numerical sanity check before committing to GPU.
         */
        fun createGpuFromFile(
            modelFile: File,
            inputShape: IntArray,
            outputShape: IntArray,
            gpuConfig: GpuAttemptConfig,
            cacheDir: File? = null,
            modelKey: String = modelFile.nameWithoutExtension,
            gpuRendererFingerprint: String = "gpu",
        ): LiteRtBackend {
            val env = getSharedEnvironment()
            val gpuPrecision = when (gpuConfig.precision) {
                GpuPrecisionChoice.FP16_WITH_FP32_ACCUM -> CompiledModel.GpuOptions.Precision.FP16_WITH_FP32_ACCUM
                GpuPrecisionChoice.FP32 -> CompiledModel.GpuOptions.Precision.FP32
            }
            val gpuBackend = when (gpuConfig.backend) {
                GpuBackendChoice.AUTOMATIC -> CompiledModel.GpuOptions.Backend.AUTOMATIC
                GpuBackendChoice.OPENCL -> CompiledModel.GpuOptions.Backend.OPENCL
                GpuBackendChoice.OPENGL -> CompiledModel.GpuOptions.Backend.OPENGL
            }
            val serDir = if (gpuConfig.allowShaderCache && cacheDir != null) {
                File(cacheDir, "litert_gpu_cache").apply { mkdirs() }.absolutePath
            } else {
                null
            }
            val gpuOpts = CompiledModel.Options(Accelerator.GPU).apply {
                gpuOptions = CompiledModel.GpuOptions(
                    precision = gpuPrecision,
                    infiniteFloatCapping = true,
                    backend = gpuBackend,
                    serializationDir = serDir,
                    modelCacheKey = "${modelKey}_${gpuRendererFingerprint}",
                    serializeProgramCache = gpuConfig.allowShaderCache && serDir != null,
                    priority = CompiledModel.GpuOptions.Priority.NORMAL,
                )
            }

            var cm: CompiledModel? = null
            var inputs: List<TensorBuffer>? = null
            var outputs: List<TensorBuffer>? = null
            try {
                cm = CompiledModel.create(modelFile.absolutePath, gpuOpts, env)
                inputs = cm.createInputBuffers()
                outputs = cm.createOutputBuffers()
                val fullGpu = runCatching { cm.isNonCpuFullyAccelerated() }.getOrDefault(false)
                val desc = buildString {
                    append("LiteRT 2.5 GPU ")
                    append(gpuConfig.backend.name)
                    append(" (")
                    append(gpuConfig.precision.shortTag)
                    if (!fullGpu) append(", partial-CPU")
                    append(")")
                }
                return LiteRtBackend(
                    compiledModel = cm,
                    inputBuffers = inputs,
                    outputBuffers = outputs,
                    inputShape = inputShape,
                    outputShape = outputShape,
                    description = desc,
                    isNonCpuFullyAccelerated = fullGpu,
                )
            } catch (t: Throwable) {
                closeSafely(cm, inputs, outputs)
                throw t
            }
        }

        /**
         * Creates a LiteRT 2.5.0 XNNPACK + Arm KleidiAI CPU [CompiledModel] backed by an on-disk
         * `.tflite` file (guaranteed universal floor across Android & Huawei Kirin 980–9030).
         */
        fun createCpuFromFile(
            modelFile: File,
            inputShape: IntArray,
            outputShape: IntArray,
            threads: Int,
            cacheDir: File? = null,
            modelKey: String = modelFile.nameWithoutExtension,
            capabilities: DeviceCapabilities? = null,
        ): LiteRtBackend {
            val env = getSharedEnvironment()
            val effectiveThreads = capabilities?.optimalCpuThreads(threads) ?: threads.coerceIn(2, 4)
            val weightCachePath = cacheDir?.let {
                File(it, "litert_xnnpack_cache").apply { mkdirs() }
                    .let { dir -> File(dir, "${modelKey}.xnnpack_cache").absolutePath }
            }
            val cpuOpts = CompiledModel.Options(Accelerator.CPU).apply {
                cpuOptions = CompiledModel.CpuOptions(
                    numThreads = effectiveThreads,
                    xnnPackFlags = XNNPACK_FLAGS_DEFAULT_PLUS_TRANSIENT,
                    xnnPackWeightCachePath = weightCachePath,
                )
            }

            var cm: CompiledModel? = null
            var inputs: List<TensorBuffer>? = null
            var outputs: List<TensorBuffer>? = null
            try {
                cm = CompiledModel.create(modelFile.absolutePath, cpuOpts, env)
                inputs = cm.createInputBuffers()
                outputs = cm.createOutputBuffers()
                return LiteRtBackend(
                    compiledModel = cm,
                    inputBuffers = inputs,
                    outputBuffers = outputs,
                    inputShape = inputShape,
                    outputShape = outputShape,
                    description = "LiteRT 2.5 XNNPACK-FP16 (${effectiveThreads}T)",
                    isNonCpuFullyAccelerated = false,
                )
            } catch (t: Throwable) {
                closeSafely(cm, inputs, outputs)
                throw t
            }
        }

        /**
         * Convenience file-based entry point that probes hardware capabilities, honors `gpu`/`auto`/`cpu`
         * options, and falls back safely to XNNPACK-FP16 CPU.
         */
        fun createFromFile(
            modelFile: File,
            inputShape: IntArray,
            outputShape: IntArray,
            options: BackendOptions,
            cacheDir: File? = null,
            modelKey: String = modelFile.nameWithoutExtension,
            capabilities: DeviceCapabilities = DeviceCapabilityProbe.probe(),
        ): LiteRtBackend {
            val tryGpu = (options.accelerator == "gpu" || (options.accelerator == "auto" && options.allowAutoGpu)) &&
                !capabilities.gpu.isSoftwareGpu &&
                capabilities.gpu.vendor != app.gaku.ocr.GpuVendor.UNKNOWN
            if (tryGpu) {
                val cfg = GpuAttemptConfig(
                    backend = if (capabilities.isMaliGpu || capabilities.isMaleoonGpu) {
                        GpuBackendChoice.OPENCL
                    } else {
                        GpuBackendChoice.AUTOMATIC
                    },
                    precision = GpuPrecisionChoice.FP16_WITH_FP32_ACCUM,
                    allowShaderCache = options.allowShaderCache && !capabilities.isMaleoonGpu,
                )
                try {
                    val gpu = createGpuFromFile(
                        modelFile = modelFile,
                        inputShape = inputShape,
                        outputShape = outputShape,
                        gpuConfig = cfg,
                        cacheDir = cacheDir,
                        modelKey = modelKey,
                        gpuRendererFingerprint = capabilities.gpuRendererFingerprint,
                    )
                    if (gpu.isNonCpuFullyAccelerated) return gpu
                    Log.w(TAG, "LiteRT 2.5 GPU partial acceleration for $modelKey; falling back to XNNPACK CPU")
                    gpu.close()
                } catch (t: Throwable) {
                    Log.w(TAG, "LiteRT 2.5 GPU unavailable for $modelKey; falling back to XNNPACK CPU", t)
                }
            }
            return createCpuFromFile(
                modelFile = modelFile,
                inputShape = inputShape,
                outputShape = outputShape,
                threads = options.threads,
                cacheDir = cacheDir,
                modelKey = modelKey,
                capabilities = capabilities,
            )
        }

        /**
         * Stages a [ByteBuffer] atomically to an on-disk `.tflite` file (content-addressed by SHA-256)
         * and loads it via LiteRT 2.5.0 [CompiledModel] (zero legacy `Interpreter`).
         */
        fun createFromBuffer(
            kind: ModelKind,
            model: ByteBuffer,
            options: BackendOptions,
            stagingDir: File = File(System.getProperty("java.io.tmpdir") ?: ".", "gaku_litert_staged"),
            cacheDir: File? = stagingDir,
        ): LiteRtBackend {
            val dup = model.duplicate()
            dup.rewind()
            val bytes = ByteArray(dup.remaining())
            dup.get(bytes)

            val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }.take(16)
            stagingDir.mkdirs()
            val target = File(stagingDir, "${kind.assetBase}_${sha}.tflite")
            if (!target.isFile || target.length() != bytes.size.toLong()) {
                val tmp = File(stagingDir, "${target.name}.tmp")
                try {
                    tmp.writeBytes(bytes)
                    if (target.exists()) target.delete()
                    check(tmp.renameTo(target)) { "Atomic stage rename failed for ${target.path}" }
                } catch (t: Throwable) {
                    tmp.delete()
                    throw t
                }
            }
            val shapes = TfliteShapeInspector.readShapes(ByteBuffer.wrap(bytes))
            return createFromFile(
                modelFile = target,
                inputShape = shapes.inputShape,
                outputShape = shapes.outputShape,
                options = options,
                cacheDir = cacheDir,
                modelKey = "${kind.assetBase}_${sha}",
            )
        }
    }
}

/**
 * [BackendFactory] backed by LiteRT 2.5.0 [CompiledModel] and the optimized `balanced_fp16` PP-OCRv6 models.
 */
class LiteRtBackendFactory : BackendFactory {
    override val engineName = "PP-OCRv6 small · LiteRT 2.5"

    override fun modelAssetName(kind: ModelKind): String = when (kind) {
        ModelKind.DET -> "models/ppocrv6_small_det_736_fp16.tflite"
        ModelKind.REC -> "models/ppocrv6_small_rec_640_jp_fp16.tflite"
    }

    override fun dictAssetName(): String = "models/ppocrv6_dict_jp.txt"

    override fun create(kind: ModelKind, model: ByteBuffer, options: BackendOptions): InferenceBackend =
        LiteRtBackend.createFromBuffer(kind, model, options)

    /**
     * Full tiered selector entry point: stages the active [OcrModelTierManager] tier atomically to
     * `noBackupFilesDir`, probes device/Kirin capabilities, runs guarded ML Drift GPU (or optional
     * Huawei Kirin NPU tier if supplied via [kirinNpuProvider]) + 1-shot numerical sanity check,
     * and falls back cleanly to XNNPACK-FP16 on physical big cores (`2..4T`).
     */
    fun createSelectedBundle(
        context: Context,
        options: BackendOptions,
        tierManager: OcrModelTierManager = OcrModelTierManager(context),
        capabilities: DeviceCapabilities = DeviceCapabilityProbe.probe(),
        gpuCache: GpuDecisionCache = SharedPrefsGpuDecisionCache(context),
        appVersion: String = resolveAppVersion(context),
        kirinNpuProvider: ((threads: Int) -> SelectedBackendPair?)? = null,
    ): SelectedOcrEngineBundle {
        val requestedTier = OcrModelTierId.fromId(options.modelTierId)
        val tierToUse = if (tierManager.isTierAvailable(requestedTier)) requestedTier else tierManager.getActiveTierId()
        val resolved = tierManager.resolveModelFiles(tierToUse)
        val cacheDir = context.codeCacheDir

        val provider = object : TieredBackendProvider {
            override val supportsKirinNpu: Boolean = kirinNpuProvider != null

            override fun createKirinNpuPair(threads: Int): SelectedBackendPair? =
                kirinNpuProvider?.invoke(threads)

            override fun createLiteRtGpu(
                kind: ModelKind,
                config: GpuAttemptConfig,
                caps: DeviceCapabilities,
            ): InferenceBackend {
                val (file, spec) = when (kind) {
                    ModelKind.DET -> resolved.detFile to resolved.tier.det
                    ModelKind.REC -> resolved.recFile to resolved.tier.rec
                }
                return LiteRtBackend.createGpuFromFile(
                    modelFile = file,
                    inputShape = spec.inputShape,
                    outputShape = spec.outputShape,
                    gpuConfig = config,
                    cacheDir = cacheDir,
                    modelKey = "${resolved.tier.tierId.id}_${kind.assetBase}_${spec.sha256.take(12)}",
                    gpuRendererFingerprint = caps.gpuRendererFingerprint,
                )
            }

            override fun createLiteRtCpu(
                kind: ModelKind,
                threads: Int,
                caps: DeviceCapabilities,
            ): InferenceBackend {
                val (file, spec) = when (kind) {
                    ModelKind.DET -> resolved.detFile to resolved.tier.det
                    ModelKind.REC -> resolved.recFile to resolved.tier.rec
                }
                return LiteRtBackend.createCpuFromFile(
                    modelFile = file,
                    inputShape = spec.inputShape,
                    outputShape = spec.outputShape,
                    threads = threads,
                    cacheDir = cacheDir,
                    modelKey = "${resolved.tier.tierId.id}_${kind.assetBase}_${spec.sha256.take(12)}",
                    capabilities = caps,
                )
            }

            override fun loadLiteRtCharsetLines(): List<String> =
                resolved.dictFile.readLines(Charsets.UTF_8)
        }

        val selector = KirinBackendSelector(
            capabilities = capabilities,
            gpuCache = gpuCache,
            appVersion = appVersion,
        )
        return selector.select(
            provider = provider,
            options = options,
            tierSpec = resolved.tier,
            modelHash = resolved.combinedModelHash,
        )
    }

    private fun resolveAppVersion(context: Context): String = runCatching {
        val pm = context.packageManager
        val info = pm.getPackageInfo(context.packageName, 0)
        "${info.versionName ?: "3.0.0"}_${info.longVersionCode}"
    }.getOrDefault("3.0.0")
}
