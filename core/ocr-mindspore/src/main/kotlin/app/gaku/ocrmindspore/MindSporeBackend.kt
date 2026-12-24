package app.gaku.ocrmindspore

import android.util.Log
import app.gaku.ocr.BackendFactory
import app.gaku.ocr.BackendOptions
import app.gaku.ocr.InferenceBackend
import app.gaku.ocr.ModelKind
import app.gaku.ocr.TensorLayout
import app.gaku.ocr.inferLayout
import com.mindspore.MSTensor
import com.mindspore.Model
import com.mindspore.config.CpuBindMode
import com.mindspore.config.DeviceType
import com.mindspore.config.MSContext
import com.mindspore.config.ModelType
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * MindSpore Lite 2.6 + Huawei HiAI DDK backend (Huawei flavor Tier 1 optional Kirin DaVinci NPU engine).
 *
 * - In `huawei` flavor, LiteRT 2.5.0 (`:core:ocr-litert`) is the primary AI engine across GPU & XNNPACK,
 *   while this backend provides optional Tier 1 Kirin DaVinci NPU acceleration when HiAI runtime is present.
 * - Caps thread count to `2..4` physical big cores (`CpuBindMode.HIGHER_CPU`) so Kirin Taishan 2-way SMT
 *   is never oversubscribed.
 * - If NPU build or runtime inference fails, [createNpuTierOrNull] returns null (letting [KirinBackendSelector]
 *   fall back seamlessly to LiteRT 2.5.0 GPU -> XNNPACK-FP16), while legacy [create] retains CPU fallback.
 */
class MindSporeBackend private constructor(
    private var model: Model,
    private var context: MSContext,
    private val modelBuffer: ByteBuffer,
    private val options: BackendOptions,
    override var description: String,
    private var npuActive: Boolean,
) : InferenceBackend {

    private var inputTensor: MSTensor = model.inputs[0]
    override val inputShape: IntArray = inputTensor.shape
    override val inputLayout: TensorLayout = inferLayout(inputShape)
    override val outputShape: IntArray = model.outputs[0].shape
    private val inBuf = ByteBuffer.allocateDirect(inputShape.fold(4) { a, b -> a * b }).order(ByteOrder.nativeOrder())

    override val isNonCpuFullyAccelerated: Boolean
        get() = npuActive

    @Volatile
    private var lastDurationNs: Long = -1L
    override val lastNativeInferenceDurationNs: Long
        get() = lastDurationNs

    override fun run(input: FloatArray): FloatArray {
        try {
            return predict(input)
        } catch (t: Throwable) {
            if (npuActive) {
                Log.w(TAG, "Kirin NPU inference failed – rebuilding MindSpore on CPU", t)
                rebuildCpu()
                return predict(input)
            }
            throw t
        }
    }

    private fun predict(input: FloatArray): FloatArray {
        val t0 = System.nanoTime()
        inBuf.rewind()
        inBuf.asFloatBuffer().put(input)
        inBuf.rewind()
        check(inputTensor.setData(inBuf)) { "MindSpore setData failed" }
        check(model.predict()) { "MindSpore predict() failed" }
        val out = model.outputs[0].floatData
        lastDurationNs = System.nanoTime() - t0
        return out
    }

    private fun rebuildCpu() {
        model.free()
        context.free()
        val cappedThreads = options.threads.coerceIn(2, 4)
        val (m, c) = build(modelBuffer, cappedThreads, npu = false) ?: error("MindSpore CPU rebuild failed")
        model = m
        context = c
        inputTensor = m.inputs[0]
        npuActive = false
        description = "MindSpore Lite CPU (${cappedThreads}T, NPU fallback)"
    }

    override fun close() {
        runCatching { model.free() }
        runCatching { context.free() }
    }

    companion object {
        private const val TAG = "MindSporeBackend"

        private fun build(buf: ByteBuffer, threads: Int, npu: Boolean): Pair<Model, MSContext>? {
            val ctx = MSContext()
            ctx.init(threads.coerceIn(1, 4), CpuBindMode.HIGHER_CPU)
            if (npu) ctx.addDeviceInfo(DeviceType.DT_NPU, false, 0)
            ctx.addDeviceInfo(DeviceType.DT_CPU, false, 0)
            val model = Model()
            buf.rewind()
            val ok = model.build(buf as MappedByteBuffer, ModelType.MT_MINDIR, ctx)
            if (!ok) {
                model.free()
                ctx.free()
                return null
            }
            return model to ctx
        }

        private fun mapFile(file: File): MappedByteBuffer =
            RandomAccessFile(file, "r").use { it.channel.map(FileChannel.MapMode.READ_ONLY, 0L, it.length()) }

        /**
         * Attempts to create a Kirin DaVinci NPU (`DT_NPU`) backend from a staged `.ms` file.
         * Returns null on any failure so [KirinBackendSelector] falls back cleanly to LiteRT 2.5.0
         * (GPU -> XNNPACK-FP16) rather than MindSpore CPU!
         */
        fun createNpuTierOrNull(modelFile: File, threads: Int): MindSporeBackend? {
            if (!modelFile.isFile) return null
            val capped = threads.coerceIn(2, 4)
            return try {
                val mapped = mapFile(modelFile)
                val built = build(mapped, capped, npu = true) ?: return null
                MindSporeBackend(
                    model = built.first,
                    context = built.second,
                    modelBuffer = mapped,
                    options = BackendOptions(accelerator = "npu", threads = capped),
                    description = "MindSpore-HiAI Kirin NPU",
                    npuActive = true,
                )
            } catch (t: Throwable) {
                Log.w(TAG, "Kirin NPU MindSpore build failed for ${modelFile.name}", t)
                null
            }
        }

        fun create(model: ByteBuffer, options: BackendOptions): MindSporeBackend {
            val capped = options.threads.coerceIn(1, 4)
            val wantNpu = options.accelerator == "auto" || options.accelerator == "npu"
            if (wantNpu) {
                try {
                    build(model, capped, npu = true)?.let { (m, c) ->
                        return MindSporeBackend(
                            model = m,
                            context = c,
                            modelBuffer = model,
                            options = options.copy(threads = capped),
                            description = "MindSpore-HiAI Kirin NPU+CPU",
                            npuActive = true,
                        )
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "NPU context failed", t)
                }
            }
            val (m, c) = build(model, capped, npu = false) ?: error("MindSpore Lite failed to build model")
            return MindSporeBackend(
                model = m,
                context = c,
                modelBuffer = model,
                options = options.copy(threads = capped),
                description = "MindSpore Lite CPU (${capped}T)",
                npuActive = false,
            )
        }
    }
}

class MindSporeBackendFactory : BackendFactory {
    override val engineName = "PP-OCRv6 small · MindSpore-HiAI (Kirin NPU)"

    override fun modelAssetName(kind: ModelKind): String = when (kind) {
        ModelKind.DET -> "models/ppocrv6_small_det_736.ms"
        ModelKind.REC -> "models/ppocrv6_small_rec_640.ms"
    }

    /** MindSpore `.ms` models use the full 18,710-class recognition head (`ppocrv6_dict_full.txt`). */
    override fun dictAssetName(): String = "models/ppocrv6_dict_full.txt"

    override fun create(kind: ModelKind, model: ByteBuffer, options: BackendOptions): InferenceBackend =
        MindSporeBackend.create(model, options)
}
