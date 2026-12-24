package app.gaku.ocr

import java.io.Closeable
import java.nio.ByteBuffer

enum class TensorLayout { NCHW, NHWC, OTHER }

/**
 * Runtime-agnostic model contract.
 * Implementations: LiteRT 2.5.0 ([CompiledModel] GPU/XNNPACK) and MindSpore Lite (Huawei Kirin NPU tier).
 * Input is always a dense float32 tensor in [inputLayout]; output is float32 in [outputShape].
 */
interface InferenceBackend : Closeable {
    /** Human readable description of what actually executes the graph, e.g. "LiteRT 2.5 • XNNPACK-FP16 (4T)". */
    val description: String
    val inputShape: IntArray
    val inputLayout: TensorLayout
    val outputShape: IntArray

    /** True if every op in the compiled graph executes on a non-CPU accelerator (GPU or NPU). */
    val isNonCpuFullyAccelerated: Boolean
        get() = false

    /** Last native inference duration reported by the runtime in nanoseconds, or -1 if unavailable. */
    val lastNativeInferenceDurationNs: Long
        get() = -1L

    fun run(input: FloatArray): FloatArray
}

enum class ModelKind(val assetBase: String) { DET("det"), REC("rec") }

/** Creates backends for both models. Each flavor provides one. */
interface BackendFactory {
    val engineName: String
    fun create(kind: ModelKind, model: ByteBuffer, options: BackendOptions): InferenceBackend
    fun modelAssetName(kind: ModelKind): String
    fun dictAssetName(): String = "models/ppocrv6_dict_jp.txt"
}

data class BackendOptions(
    /** "auto", "cpu", "gpu", "npu" – interpretation is flavor specific. */
    val accelerator: String = "auto",
    val threads: Int = 4,
    /** Selected OCR model tier id (e.g., "balanced_fp16", "compact_w8", "ultra_lite", "high_accuracy"). */
    val modelTierId: String = OcrModelTierId.BALANCED_FP16.id,
    /** Whether auto mode may attempt ML Drift GPU after hardware & numerical sanity guards. */
    val allowAutoGpu: Boolean = true,
    /** Whether GPU shader/program cache serialization is permitted (disabled by default on Maleoon). */
    val allowShaderCache: Boolean = true,
)

/** Shape helpers. */
internal fun IntArray.dims() = joinToString("x")

fun inferLayout(shape: IntArray): TensorLayout = when {
    shape.size != 4 -> TensorLayout.OTHER
    shape[1] == 3 || shape[1] == 1 -> TensorLayout.NCHW
    shape[3] == 3 || shape[3] == 1 -> TensorLayout.NHWC
    else -> TensorLayout.OTHER
}
