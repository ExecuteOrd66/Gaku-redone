package app.gaku.ocr

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import app.gaku.model.Box
import app.gaku.model.Candidate
import app.gaku.model.CandidateSource
import app.gaku.model.OcrChar
import app.gaku.model.OcrLine
import app.gaku.model.OcrResult
import app.gaku.model.TextDirection
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * PP-OCRv6 pipeline: DB text detection → per-line recognition (SVTR + CTC) → per-character top-k candidates.
 *
 * Upgrades over `gaku-next`:
 * - Dynamic detector input size (`736x736` for `balanced_fp16`/`compact_w8`/`high_accuracy`,
 *   `640x640` for `ultra_lite` `PP-OCRv6_tiny_det_640`, or any static square/rectangular input).
 * - Zero per-pixel `FloatArray(3)` allocations: reuses flat input tensors and delegates hot pre/post
 *   kernels to `libgaku_native.so` ([NativeOcrOps]) when loaded, with a zero-alloc Kotlin fallback.
 * - Upgraded vertical text reflow: adaptive Otsu local-contrast + vertical Sobel-Y valley projection
 *   (handles gradient JRPG & outlined white text) + confidence-gated 90° CCW rotation fallback when
 *   reflow mean confidence `< 0.72f` (picks whichever decode has higher mean confidence).
 * - Preserves 100% of [Lookalikes], CTC top-k candidates, `Furigana` compatibility, and [OcrResult] contracts.
 *
 * Not thread-safe: callers serialise access.
 */
class PaddleOcr(
    private val det: InferenceBackend,
    private val rec: InferenceBackend,
    private val charset: List<String>,
    private val engine: String,
    val telemetry: OcrBackendTelemetry? = null,
) : AutoCloseable {

    var detThresh = 0.2f
    var boxThresh = 0.45f
    var unclipRatio = 1.4f
    var topK = 6

    /** Vertical reflow decodes with mean confidence below this trigger a 90° CCW fallback comparison. */
    var verticalReflowFallbackThreshold = DEFAULT_VERTICAL_FALLBACK_CONF

    /** Exposed for tests and diagnostics. */
    val detInputHeight: Int
    val detInputWidth: Int
    val recInputHeight: Int
    val recInputWidth: Int

    private val detSize: Int
    private val recH: Int
    private val recW: Int
    private val steps: Int
    private val classes: Int

    // Preallocated reusable tensor buffers (zero per-frame large float-array GC pressure).
    private val detInputBuf: FloatArray
    private val recInputBuf: FloatArray
    private val scratch = NativeOcrOps.ScratchBuffers()

    @Volatile
    var lastTelemetry: OcrBackendTelemetry? = telemetry
        private set

    init {
        val ds = det.inputShape
        if (det.inputLayout == TensorLayout.NHWC) {
            detInputHeight = ds[1]
            detInputWidth = ds[2]
        } else {
            detInputHeight = ds[2]
            detInputWidth = ds[3]
        }
        detSize = min(detInputHeight, detInputWidth)

        val rs = rec.inputShape
        if (rec.inputLayout == TensorLayout.NHWC) {
            recH = rs[1]
            recW = rs[2]
        } else {
            recH = rs[2]
            recW = rs[3]
        }
        recInputHeight = recH
        recInputWidth = recW

        val os = rec.outputShape
        steps = os[os.size - 2]
        classes = os[os.size - 1]
        require(classes == charset.size) {
            "Recogniser has $classes classes but charset has ${charset.size} entries"
        }

        detInputBuf = FloatArray(3 * detInputHeight * detInputWidth)
        recInputBuf = FloatArray(3 * recH * recW)
    }

    val description: String
        get() = telemetry?.activeBadge ?: "$engine | det ${det.description} | rec ${rec.description}"

    override fun close() {
        det.close()
        rec.close()
    }

    // ------------------------------------------------------------------------------------------------ public

    @Synchronized
    fun recognize(src: Bitmap, direction: TextDirection = TextDirection.AUTO): OcrResult {
        val t0 = System.nanoTime()
        val bmp = if (src.config != Bitmap.Config.ARGB_8888) src.copy(Bitmap.Config.ARGB_8888, false) else src
        try {
            var preNs = 0L
            var detInferNs = 0L
            var dbPostNs = 0L
            var recInferNs = 0L
            var ctcNs = 0L

            val detTiming = DetStageTimings()
            val boxes = detect(bmp, detTiming)
            preNs += detTiming.preNs
            detInferNs += detTiming.inferNs
            dbPostNs += detTiming.postNs
            val t1 = System.nanoTime()

            val recTiming = RecStageTimings()
            val lines = ArrayList<OcrLine>(boxes.size)
            for (b in boxes) {
                val vertical = when (direction) {
                    TextDirection.VERTICAL -> true
                    TextDirection.HORIZONTAL -> false
                    TextDirection.AUTO -> b.height() >= b.width() * 1.5f
                }
                val line = recognizeLine(bmp, b, vertical, recTiming) ?: continue
                if (line.chars.isNotEmpty()) lines.add(line)
            }
            preNs += recTiming.preNs
            recInferNs += recTiming.inferNs
            ctcNs += recTiming.ctcNs
            val t2 = System.nanoTime()

            val ordered = orderLines(lines)
            val timings = linkedMapOf(
                "pre" to preNs / 1_000_000L,
                "det" to (t1 - t0) / 1_000_000L,
                "detInfer" to detInferNs / 1_000_000L,
                "dbPost" to dbPostNs / 1_000_000L,
                "rec" to (t2 - t1) / 1_000_000L,
                "recInfer" to recInferNs / 1_000_000L,
                "ctc" to ctcNs / 1_000_000L,
                "total" to (t2 - t0) / 1_000_000L,
            )
            telemetry?.let { lastTelemetry = it.copy(stageTimingsMs = timings) }
            return OcrResult(
                lines = ordered,
                imageWidth = bmp.width,
                imageHeight = bmp.height,
                backend = description,
                timingsMs = timings,
            )
        } finally {
            if (bmp !== src) bmp.recycle()
        }
    }

    /**
     * Pure-ARGB_8888 entry point executing the exact same PP-OCRv6 detection, DB CCL,
     * adaptive Otsu + Sobel-Y vertical reflow, confidence-gated 90° CCW fallback, and CTC+Lookalikes
     * pipeline without requiring Android `Bitmap`/`Canvas` (ideal for JVM unit tests and off-bitmap buffers).
     */
    @Synchronized
    fun recognizeArgb(
        argb: IntArray,
        width: Int,
        height: Int,
        direction: TextDirection = TextDirection.AUTO,
    ): OcrResult {
        require(width > 0 && height > 0 && argb.size >= width * height) {
            "Invalid ARGB buffer: ${argb.size} for ${width}x${height}"
        }
        val t0 = System.nanoTime()
        val s = min(detSize.toFloat() / max(width, height), 3f)
        val nw = (width * s).roundToInt().coerceIn(1, detInputWidth)
        val nh = (height * s).roundToInt().coerceIn(1, detInputHeight)
        val nchw = det.inputLayout != TensorLayout.NHWC

        val tPre0 = System.nanoTime()
        val resized = resizeArgbBilinear(argb, width, height, nw, nh)
        NativeOcrOps.detPreprocessArgbFlat(resized, nw, nh, detInputWidth, detInputHeight, nchw, detInputBuf)
        val tPre1 = System.nanoTime()
        var preNs = tPre1 - tPre0

        val prob = det.run(detInputBuf)
        val tInf1 = System.nanoTime()
        val detInferNs = tInf1 - tPre1

        val boxes = NativeOcrOps.dbPostProcessFlat(
            prob = prob,
            d = detInputWidth,
            nw = nw,
            nh = nh,
            detThresh = detThresh,
            boxThresh = boxThresh,
            unclipRatio = unclipRatio,
            scale = s,
            origW = width,
            origH = height,
            scratch = scratch,
        )
        val t1 = System.nanoTime()
        val dbPostNs = t1 - tInf1

        val recTiming = RecStageTimings()
        val lines = ArrayList<OcrLine>(boxes.size)
        for (r in boxes) {
            val vertical = when (direction) {
                TextDirection.VERTICAL -> true
                TextDirection.HORIZONTAL -> false
                TextDirection.AUTO -> r.height >= r.width * 1.5f
            }
            val line = recognizeLineArgb(argb, width, r, vertical, recTiming) ?: continue
            if (line.chars.isNotEmpty()) lines.add(line)
        }
        preNs += recTiming.preNs
        val t2 = System.nanoTime()
        val ordered = orderLines(lines)
        val timings = linkedMapOf(
            "pre" to preNs / 1_000_000L,
            "det" to (t1 - t0) / 1_000_000L,
            "detInfer" to detInferNs / 1_000_000L,
            "dbPost" to dbPostNs / 1_000_000L,
            "rec" to (t2 - t1) / 1_000_000L,
            "recInfer" to recTiming.inferNs / 1_000_000L,
            "ctc" to recTiming.ctcNs / 1_000_000L,
            "total" to (t2 - t0) / 1_000_000L,
        )
        telemetry?.let { lastTelemetry = it.copy(stageTimingsMs = timings) }
        return OcrResult(
            lines = ordered,
            imageWidth = width,
            imageHeight = height,
            backend = description,
            timingsMs = timings,
        )
    }

    private class ArgbSegment(
        val pixels: IntArray,
        val width: Int,
        val height: Int,
        val boxOf: (centers: List<Float>, nw: Int) -> List<Box>,
    )

    private fun recognizeLineArgb(
        src: IntArray,
        srcW: Int,
        r: NativeOcrOps.DbRect,
        vertical: Boolean,
        timings: RecStageTimings,
    ): OcrLine? {
        if (r.width < 2 || r.height < 2) return null
        val cropW = r.width
        val cropH = r.height
        val crop = IntArray(cropW * cropH)
        for (y in 0 until cropH) {
            System.arraycopy(src, (r.top + y) * srcW + r.left, crop, y * cropW, cropW)
        }
        val lineBox = Box(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat())
        if (!vertical) {
            val chars = decodeArgbSegments(horizontalArgbSegments(crop, cropW, cropH), r, timings)
            return OcrLine(chars, lineBox, vertical = false)
        }
        val reflowChars = decodeArgbSegments(verticalArgbSegments(crop, cropW, cropH), r, timings)
        val reflowConf = meanConfidence(reflowChars)
        val finalChars = if (reflowChars.isEmpty() || reflowConf < verticalReflowFallbackThreshold) {
            val rotChars = decodeVerticalArgbRotatedCcw(crop, cropW, cropH, r, timings)
            val rotConf = meanConfidence(rotChars)
            when {
                rotChars.isEmpty() -> reflowChars
                reflowChars.isEmpty() -> rotChars
                rotConf > reflowConf -> rotChars
                else -> reflowChars
            }
        } else {
            reflowChars
        }
        return OcrLine(finalChars, lineBox, vertical = true)
    }

    private fun decodeArgbSegments(
        segments: List<ArgbSegment>,
        r: NativeOcrOps.DbRect,
        timings: RecStageTimings,
    ): List<OcrChar> {
        val chars = ArrayList<OcrChar>()
        for (seg in segments) {
            val (decoded, nw) = recognizeArgbSegment(seg.pixels, seg.width, seg.height, timings)
            if (decoded.isEmpty()) continue
            val boxes = seg.boxOf(decoded.map { it.center }, nw)
            decoded.forEachIndexed { i, dch ->
                if (dch.text.isBlank()) return@forEachIndexed
                chars.add(OcrChar(dch.text, dch.prob, boxes[i].offset(r.left.toFloat(), r.top.toFloat()), dch.candidates))
            }
        }
        return chars
    }

    private fun decodeVerticalArgbRotatedCcw(
        crop: IntArray,
        cropW: Int,
        cropH: Int,
        r: NativeOcrOps.DbRect,
        timings: RecStageTimings,
    ): List<OcrChar> {
        // 90° CCW: (x, y) -> (x' = y, y' = cropW - 1 - x), output dimensions [rotW = cropH, rotH = cropW].
        val rotW = cropH
        val rotH = cropW
        val rot = IntArray(rotW * rotH)
        for (y in 0 until cropH) {
            for (x in 0 until cropW) {
                rot[(cropW - 1 - x) * rotW + y] = crop[y * cropW + x]
            }
        }
        val chars = ArrayList<OcrChar>()
        val colW = cropW.toFloat()
        val colH = cropH.toFloat()
        for (seg in horizontalArgbSegments(rot, rotW, rotH)) {
            val (decoded, nw) = recognizeArgbSegment(seg.pixels, seg.width, seg.height, timings)
            if (decoded.isEmpty()) continue
            val hBoxes = seg.boxOf(decoded.map { it.center }, nw)
            decoded.forEachIndexed { i, dch ->
                if (dch.text.isBlank()) return@forEachIndexed
                val hb = hBoxes[i]
                val top = hb.left.coerceIn(0f, colH - 1f)
                val bottom = hb.right.coerceIn(top + 1f, colH)
                chars.add(OcrChar(dch.text, dch.prob, Box(0f, top, colW, bottom).offset(r.left.toFloat(), r.top.toFloat()), dch.candidates))
            }
        }
        return chars
    }

    private fun horizontalArgbSegments(crop: IntArray, w: Int, h: Int): List<ArgbSegment> {
        val maxW = (recW.toFloat() * h / recH * 0.96f).toInt().coerceAtLeast(h)
        val cuts = ArrayList<Int>().apply { add(0) }
        if (w > maxW) {
            val ink = computeAdaptiveColumnProjection(crop, w, h)
            var x = 0
            while (w - x > maxW) {
                val lo = x + (maxW * 0.75f).toInt()
                val hi = x + maxW
                var best = hi
                var bestV = Int.MAX_VALUE
                for (c in lo until hi) if (ink[c] < bestV) { bestV = ink[c]; best = c }
                x = best
                cuts.add(x)
            }
        }
        cuts.add(w)
        return (0 until cuts.size - 1).map { k ->
            val x0 = cuts[k]
            val x1 = cuts[k + 1]
            val sw = x1 - x0
            val px = if (x0 == 0 && x1 == w) crop else IntArray(sw * h).also { dst ->
                for (y in 0 until h) System.arraycopy(crop, y * w + x0, dst, y * sw, sw)
            }
            val segW = sw.toFloat()
            ArgbSegment(px, sw, h) { centers, nw ->
                val toCrop = segW / nw
                val cs = centers.map { x0 + it * toCrop }
                val half = h * 0.5f
                cs.mapIndexed { i, c ->
                    val l = if (i == 0) max(x0.toFloat(), c - half) else (cs[i - 1] + c) / 2f
                    val rr = if (i == cs.size - 1) min(x1.toFloat(), c + half) else (c + cs[i + 1]) / 2f
                    Box(l, 0f, max(rr, l + 1f), h.toFloat())
                }
            }
        }
    }

    private fun verticalArgbSegments(col: IntArray, w: Int, h: Int): List<ArgbSegment> {
        val ink = computeAdaptiveRowProjection(col, w, h)
        val cells = ArrayList<IntArray>()
        var y = 0
        val cell = max(w, 4)
        while (y < h) {
            var y1 = min(h, y + cell)
            val lo = (y + cell * 0.75f).toInt()
            val hi = min(h, (y + cell * 1.25f).toInt())
            if (hi > lo && y1 < h) {
                var best = lo
                var bv = Int.MAX_VALUE
                for (k in lo until hi) if (ink[k] < bv) { bv = ink[k]; best = k }
                y1 = best
            }
            var s = 0
            for (k in y until y1) s += ink[k]
            if (s > 0) cells.add(intArrayOf(y, y1))
            y = max(y1, y + 1)
        }
        if (cells.isEmpty()) return emptyList()
        val maxH = cells.maxOf { it[1] - it[0] }
        val bg = borderColorArgb(col, w, h)
        val cellRecW = recH.toFloat() * w / maxH
        val perSeg = max(1, (recW / cellRecW).toInt())
        return cells.chunked(perSeg).map { group ->
            val outW = w * group.size
            val out = IntArray(outW * maxH) { bg }
            group.forEachIndexed { i, c ->
                val ch = c[1] - c[0]
                for (ry in 0 until ch) {
                    System.arraycopy(col, (c[0] + ry) * w, out, ry * outW + i * w, w)
                }
            }
            ArgbSegment(out, outW, maxH) { centers, nw ->
                val toOut = outW.toFloat() / nw
                val idx = centers.map { ((it * toOut) / w).toInt().coerceIn(0, group.size - 1) }
                val counts = idx.groupingBy { it }.eachCount()
                val seen = HashMap<Int, Int>()
                idx.map { k ->
                    val n = counts[k]!!
                    val j = seen.merge(k, 1, Int::plus)!! - 1
                    val c = group[k]
                    val ch = (c[1] - c[0]).toFloat() / n
                    Box(0f, c[0] + j * ch, w.toFloat(), c[0] + (j + 1) * ch)
                }
            }
        }
    }

    private fun recognizeArgbSegment(
        px: IntArray,
        w: Int,
        h: Int,
        timings: RecStageTimings,
    ): Pair<List<Decoded>, Int> {
        val nw = min(recW, ceil(recH.toFloat() * w / h).toInt()).coerceAtLeast(1)
        val nchw = rec.inputLayout != TensorLayout.NHWC
        val tPre0 = System.nanoTime()
        val resized = resizeArgbBilinear(px, w, h, nw, recH)
        NativeOcrOps.recPreprocessArgbFlat(resized, nw, recW, recH, nchw, recInputBuf)
        val tPre1 = System.nanoTime()
        timings.preNs += (tPre1 - tPre0)

        val out = rec.run(recInputBuf)
        val tInf1 = System.nanoTime()
        timings.inferNs += (tInf1 - tPre1)

        val tv = min(steps, ceil(steps.toFloat() * nw / recW).toInt())
        val stepW = recW.toFloat() / steps
        val rawChars = NativeOcrOps.ctcDecode(out, tv, classes, topK, MIN_CAND_PROB, stepW, scratch)
        val result = ArrayList<Decoded>(rawChars.size)
        for (raw in rawChars) result.add(buildDecoded(raw))
        timings.ctcNs += (System.nanoTime() - tInf1)
        return result to nw
    }

    private fun borderColorArgb(px: IntArray, w: Int, h: Int): Int {
        val ls = IntArray((w + h) * 2)
        var n = 0
        for (x in 0 until w) {
            ls[n++] = px[x]
            ls[n++] = px[(h - 1) * w + x]
        }
        for (y in 0 until h) {
            ls[n++] = px[y * w]
            ls[n++] = px[y * w + (w - 1)]
        }
        val sorted = ls.copyOf(n).sortedBy { luminance(it) }
        return sorted[n / 2] or (0xFF shl 24)
    }

    private fun resizeArgbBilinear(src: IntArray, sw: Int, sh: Int, dw: Int, dh: Int): IntArray {
        if (sw == dw && sh == dh) return src
        val dst = IntArray(dw * dh)
        val sxScale = sw.toFloat() / dw
        val syScale = sh.toFloat() / dh
        for (y in 0 until dh) {
            val fy = ((y + 0.5f) * syScale - 0.5f).coerceIn(0f, (sh - 1).toFloat())
            val y0 = fy.toInt()
            val y1 = min(y0 + 1, sh - 1)
            val wy = fy - y0
            val wy0 = 1f - wy
            val row0 = y0 * sw
            val row1 = y1 * sw
            val dstRow = y * dw
            for (x in 0 until dw) {
                val fx = ((x + 0.5f) * sxScale - 0.5f).coerceIn(0f, (sw - 1).toFloat())
                val x0 = fx.toInt()
                val x1 = min(x0 + 1, sw - 1)
                val wx = fx - x0
                val wx0 = 1f - wx
                val p00 = src[row0 + x0]
                val p01 = src[row0 + x1]
                val p10 = src[row1 + x0]
                val p11 = src[row1 + x1]
                val r = ((p00 ushr 16 and 0xFF) * wx0 + (p01 ushr 16 and 0xFF) * wx) * wy0 +
                    ((p10 ushr 16 and 0xFF) * wx0 + (p11 ushr 16 and 0xFF) * wx) * wy
                val g = ((p00 ushr 8 and 0xFF) * wx0 + (p01 ushr 8 and 0xFF) * wx) * wy0 +
                    ((p10 ushr 8 and 0xFF) * wx0 + (p11 ushr 8 and 0xFF) * wx) * wy
                val b = ((p00 and 0xFF) * wx0 + (p01 and 0xFF) * wx) * wy0 +
                    ((p10 and 0xFF) * wx0 + (p11 and 0xFF) * wx) * wy
                dst[dstRow + x] = (0xFF shl 24) or
                    (r.roundToInt().coerceIn(0, 255) shl 16) or
                    (g.roundToInt().coerceIn(0, 255) shl 8) or
                    b.roundToInt().coerceIn(0, 255)
            }
        }
        return dst
    }

    // ------------------------------------------------------------------------------------------- detection

    private class DetStageTimings(var preNs: Long = 0L, var inferNs: Long = 0L, var postNs: Long = 0L)
    private class RecStageTimings(var preNs: Long = 0L, var inferNs: Long = 0L, var ctcNs: Long = 0L)

    private fun detect(bmp: Bitmap, timings: DetStageTimings): List<Rect> {
        val w = bmp.width
        val h = bmp.height
        val s = min(detSize.toFloat() / max(w, h), 3f)
        val nw = (w * s).roundToInt().coerceIn(1, detInputWidth)
        val nh = (h * s).roundToInt().coerceIn(1, detInputHeight)
        val nchw = det.inputLayout != TensorLayout.NHWC

        val tPre0 = System.nanoTime()
        NativeOcrOps.detPreprocessBitmap(
            bmp = bmp,
            detW = detInputWidth,
            detH = detInputHeight,
            nw = nw,
            nh = nh,
            nchw = nchw,
            dst = detInputBuf,
            scratch = scratch,
        )
        val tPre1 = System.nanoTime()
        timings.preNs += (tPre1 - tPre0)

        val prob = det.run(detInputBuf) // detInputWidth * detInputHeight probability map
        val tInf1 = System.nanoTime()
        timings.inferNs += (tInf1 - tPre1)

        val boxes = NativeOcrOps.dbPostProcess(
            prob = prob,
            d = detInputWidth,
            nw = nw,
            nh = nh,
            detThresh = detThresh,
            boxThresh = boxThresh,
            unclipRatio = unclipRatio,
            scale = s,
            origW = w,
            origH = h,
            scratch = scratch,
        )
        timings.postNs += (System.nanoTime() - tInf1)
        return boxes
    }

    // ----------------------------------------------------------------------------------------- recognition

    /** A recogniser input segment and how to map its x coordinate back to character boxes in crop space. */
    private class Segment(val bitmap: Bitmap, val boxOf: (centers: List<Float>, nw: Int) -> List<Box>)

    private fun recognizeLine(bmp: Bitmap, r: Rect, vertical: Boolean, timings: RecStageTimings): OcrLine? {
        if (r.width() < 2 || r.height() < 2) return null
        val lineBox = Box(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat())
        if (!vertical) {
            recognizeHorizontalLineFromCachedFrame(bmp, r, timings)?.let { chars ->
                return OcrLine(chars, lineBox, vertical = false)
            }
        }
        val crop = Bitmap.createBitmap(bmp, r.left, r.top, r.width(), r.height())
        try {
            if (!vertical) {
                val chars = decodeSegments(horizontalSegments(crop), crop, r, timings)
                return OcrLine(chars, lineBox, vertical = false)
            }

            // Primary vertical decode: adaptive Otsu/local-contrast + Sobel-Y valley glyph-cell reflow.
            val reflowChars = decodeSegments(verticalSegments(crop), crop, r, timings)
            val reflowConf = meanConfidence(reflowChars)

            // Confidence-gated 90° CCW fallback when reflow is empty or mean confidence < 0.72.
            val finalChars = if (reflowChars.isEmpty() || reflowConf < verticalReflowFallbackThreshold) {
                val rotatedChars = decodeVerticalRotatedCcw(crop, r, timings)
                val rotatedConf = meanConfidence(rotatedChars)
                when {
                    rotatedChars.isEmpty() -> reflowChars
                    reflowChars.isEmpty() -> rotatedChars
                    rotatedConf > reflowConf -> rotatedChars
                    else -> reflowChars
                }
            } else {
                reflowChars
            }
            return OcrLine(finalChars, lineBox, vertical = true)
        } finally {
            crop.recycle()
        }
    }

    /**
     * Zero-copy horizontal line recognition directly from [scratch.rgbaDirectBuf] populated during
     * [detect]. Eliminates per-line `Bitmap.createBitmap` and `copyPixelsToBuffer` for both
     * single-segment (common case) and multi-cut horizontal lines.
     */
    private fun recognizeHorizontalLineFromCachedFrame(
        bmp: Bitmap,
        r: Rect,
        timings: RecStageTimings,
    ): List<OcrChar>? {
        val w = r.width()
        val h = r.height()
        if (!NativeOcrOps.isNativeActive || !NativeOcrOps.canUseCachedFrameRoi(r.left, r.top, w, h, scratch)) {
            return null
        }
        val maxW = (recW.toFloat() * h / recH * 0.96f).toInt().coerceAtLeast(h)
        val lineLeft = r.left.toFloat()
        val lineTop = r.top.toFloat()
        if (w <= maxW) {
            val (decoded, nw) = recognizeSegmentFromCachedFrame(r.left, r.top, w, h, timings) ?: return null
            val chars = ArrayList<OcrChar>(decoded.size)
            appendHorizontalDecodedChars(decoded, nw, 0, w, h, lineLeft, lineTop, chars)
            return chars
        }
        val px = scratch.ensureArgbPixels(w * h)
        bmp.getPixels(px, 0, w, r.left, r.top, w, h)
        val ink = computeAdaptiveColumnProjection(px, w, h)
        val cuts = computeHorizontalCuts(ink, w, maxW)
        val chars = ArrayList<OcrChar>()
        for (k in 0 until cuts.size - 1) {
            val x0 = cuts[k]
            val x1 = cuts[k + 1]
            val sw = x1 - x0
            val (decoded, nw) = recognizeSegmentFromCachedFrame(r.left + x0, r.top, sw, h, timings) ?: return null
            appendHorizontalDecodedChars(decoded, nw, x0, x1, h, lineLeft, lineTop, chars)
        }
        return chars
    }

    private fun appendHorizontalDecodedChars(
        decoded: List<Decoded>,
        nw: Int,
        x0: Int,
        x1: Int,
        h: Int,
        lineLeft: Float,
        lineTop: Float,
        out: MutableList<OcrChar>,
    ) {
        if (decoded.isEmpty()) return
        val segW = (x1 - x0).toFloat()
        val toCrop = segW / nw
        val n = decoded.size
        val cs = FloatArray(n) { i -> x0 + decoded[i].center * toCrop }
        val half = h * 0.5f
        val x0f = x0.toFloat()
        val x1f = x1.toFloat()
        val hf = h.toFloat()
        for (i in 0 until n) {
            val dch = decoded[i]
            if (dch.text.isBlank()) continue
            val c = cs[i]
            val l = if (i == 0) max(x0f, c - half) else (cs[i - 1] + c) / 2f
            val rr = if (i == n - 1) min(x1f, c + half) else (c + cs[i + 1]) / 2f
            out.add(
                OcrChar(
                    text = dch.text,
                    prob = dch.prob,
                    box = Box(l, 0f, max(rr, l + 1f), hf).offset(lineLeft, lineTop),
                    candidates = dch.candidates,
                )
            )
        }
    }

    private fun decodeSegments(
        segments: List<Segment>,
        crop: Bitmap,
        r: Rect,
        timings: RecStageTimings,
    ): List<OcrChar> {
        val chars = ArrayList<OcrChar>()
        for (seg in segments) {
            try {
                val (decoded, nw) = recognizeSegment(seg.bitmap, timings)
                if (decoded.isEmpty()) continue
                val boxes = seg.boxOf(decoded.map { it.center }, nw)
                decoded.forEachIndexed { i, dch ->
                    if (dch.text.isBlank()) return@forEachIndexed
                    chars.add(
                        OcrChar(
                            text = dch.text,
                            prob = dch.prob,
                            box = boxes[i].offset(r.left.toFloat(), r.top.toFloat()),
                            candidates = dch.candidates,
                        )
                    )
                }
            } finally {
                if (seg.bitmap !== crop) seg.bitmap.recycle()
            }
        }
        return chars
    }

    /**
     * Rotates a vertical column crop 90° counter-clockwise so top-to-bottom text becomes left-to-right,
     * decodes via horizontal segments, and maps horizontal boxes back into vertical column coordinates.
     */
    private fun decodeVerticalRotatedCcw(crop: Bitmap, r: Rect, timings: RecStageTimings): List<OcrChar> {
        val matrix = Matrix().apply { postRotate(-90f) }
        val rotated = Bitmap.createBitmap(crop, 0, 0, crop.width, crop.height, matrix, true)
        try {
            val segs = horizontalSegments(rotated)
            val chars = ArrayList<OcrChar>()
            val colW = crop.width.toFloat()
            val colH = crop.height.toFloat()
            for (seg in segs) {
                try {
                    val (decoded, nw) = recognizeSegment(seg.bitmap, timings)
                    if (decoded.isEmpty()) continue
                    val horizBoxes = seg.boxOf(decoded.map { it.center }, nw)
                    decoded.forEachIndexed { i, dch ->
                        if (dch.text.isBlank()) return@forEachIndexed
                        val hb = horizBoxes[i]
                        // Under 90° CCW rotation, x' in [0, colH] corresponds directly to y in [0, colH].
                        val top = hb.left.coerceIn(0f, colH - 1f)
                        val bottom = hb.right.coerceIn(top + 1f, colH)
                        val vertBox = Box(0f, top, colW, bottom).offset(r.left.toFloat(), r.top.toFloat())
                        chars.add(OcrChar(dch.text, dch.prob, vertBox, dch.candidates))
                    }
                } finally {
                    if (seg.bitmap !== rotated) seg.bitmap.recycle()
                }
            }
            return chars
        } finally {
            if (rotated !== crop) rotated.recycle()
        }
    }

    private fun horizontalSegments(crop: Bitmap): List<Segment> {
        val w = crop.width
        val h = crop.height
        val maxW = (recW.toFloat() * h / recH * 0.96f).toInt().coerceAtLeast(h)
        val cuts = ArrayList<Int>().apply { add(0) }
        if (w > maxW) {
            val ink = adaptiveColumnProjection(crop)
            var x = 0
            while (w - x > maxW) {
                val lo = x + (maxW * 0.75f).toInt()
                val hi = x + maxW
                var best = hi
                var bestV = Int.MAX_VALUE
                for (c in lo until hi) {
                    if (ink[c] < bestV) {
                        bestV = ink[c]
                        best = c
                    }
                }
                x = best
                cuts.add(x)
            }
        }
        cuts.add(w)
        return (0 until cuts.size - 1).map { k ->
            val x0 = cuts[k]
            val x1 = cuts[k + 1]
            val bm = if (x0 == 0 && x1 == w) crop else Bitmap.createBitmap(crop, x0, 0, x1 - x0, h)
            val segW = (x1 - x0).toFloat()
            Segment(bm) { centers, nw ->
                val toCrop = segW / nw
                val cs = centers.map { x0 + it * toCrop }
                val half = h * 0.5f
                cs.mapIndexed { i, c ->
                    val l = if (i == 0) max(x0.toFloat(), c - half) else (cs[i - 1] + c) / 2f
                    val rr = if (i == cs.size - 1) min(x1.toFloat(), c + half) else (c + cs[i + 1]) / 2f
                    Box(l, 0f, max(rr, l + 1f), h.toFloat())
                }
            }
        }
    }

    /**
     * Cut a vertical column into ~square glyph cells using adaptive Otsu local-contrast +
     * vertical Sobel-Y valley projection (robust on gradient JRPG & outlined white text)
     * and lay them out horizontally.
     */
    private fun verticalSegments(col: Bitmap): List<Segment> {
        val w = col.width
        val h = col.height
        val ink = adaptiveRowValleyProjection(col)
        val cells = ArrayList<IntArray>() // [y0, y1]
        var y = 0
        val cell = max(w, 4)
        while (y < h) {
            var y1 = min(h, y + cell)
            val lo = (y + cell * 0.75f).toInt()
            val hi = min(h, (y + cell * 1.25f).toInt())
            if (hi > lo && y1 < h) {
                var best = lo
                var bv = Int.MAX_VALUE
                for (k in lo until hi) {
                    if (ink[k] < bv) {
                        bv = ink[k]
                        best = k
                    }
                }
                y1 = best
            }
            var s = 0
            for (k in y until y1) s += ink[k]
            if (s > 0) cells.add(intArrayOf(y, y1))
            y = max(y1, y + 1)
        }
        if (cells.isEmpty()) return emptyList()
        val maxH = cells.maxOf { it[1] - it[0] }
        val bg = borderColor(col)
        val cellRecW = recH.toFloat() * w / maxH
        val perSeg = max(1, (recW / cellRecW).toInt())
        return cells.chunked(perSeg).map { group ->
            val out = Bitmap.createBitmap(w * group.size, maxH, Bitmap.Config.ARGB_8888)
            val cv = Canvas(out)
            cv.drawColor(bg)
            group.forEachIndexed { i, c ->
                cv.drawBitmap(col, Rect(0, c[0], w, c[1]), Rect(i * w, 0, (i + 1) * w, c[1] - c[0]), null)
            }
            Segment(out) { centers, nw ->
                val toOut = out.width.toFloat() / nw
                val idx = centers.map { ((it * toOut) / w).toInt().coerceIn(0, group.size - 1) }
                val counts = idx.groupingBy { it }.eachCount()
                val seen = HashMap<Int, Int>()
                idx.map { k ->
                    val n = counts[k]!!
                    val j = seen.merge(k, 1, Int::plus)!! - 1
                    val c = group[k]
                    val ch = (c[1] - c[0]).toFloat() / n
                    Box(0f, c[0] + j * ch, w.toFloat(), c[0] + (j + 1) * ch)
                }
            }
        }
    }

    private class Decoded(val text: String, val prob: Float, val center: Float, val candidates: List<Candidate>)

    private fun recognizeSegment(seg: Bitmap, timings: RecStageTimings): Pair<List<Decoded>, Int> {
        val nw = min(recW, ceil(recH.toFloat() * seg.width / seg.height).toInt()).coerceAtLeast(1)
        val nchw = rec.inputLayout != TensorLayout.NHWC

        val tPre0 = System.nanoTime()
        NativeOcrOps.recPreprocessBitmap(
            seg = seg,
            recW = recW,
            recH = recH,
            nw = nw,
            nchw = nchw,
            dst = recInputBuf,
            scratch = scratch,
        )
        val tPre1 = System.nanoTime()
        timings.preNs += (tPre1 - tPre0)
        return runRecAndDecode(nw, timings, tPre1)
    }

    private fun recognizeSegmentFromCachedFrame(
        srcX: Int,
        srcY: Int,
        srcW: Int,
        srcH: Int,
        timings: RecStageTimings,
    ): Pair<List<Decoded>, Int>? {
        val nw = min(recW, ceil(recH.toFloat() * srcW / srcH).toInt()).coerceAtLeast(1)
        val nchw = rec.inputLayout != TensorLayout.NHWC

        val tPre0 = System.nanoTime()
        val ok = NativeOcrOps.recPreprocessFromCachedFrameRgba(
            srcX = srcX,
            srcY = srcY,
            srcW = srcW,
            srcH = srcH,
            recW = recW,
            recH = recH,
            nw = nw,
            nchw = nchw,
            dst = recInputBuf,
            scratch = scratch,
        )
        if (!ok) return null
        val tPre1 = System.nanoTime()
        timings.preNs += (tPre1 - tPre0)
        return runRecAndDecode(nw, timings, tPre1)
    }

    private fun runRecAndDecode(
        nw: Int,
        timings: RecStageTimings,
        tPre1: Long,
    ): Pair<List<Decoded>, Int> {
        val out = rec.run(recInputBuf) // [T, C] softmax
        val tInf1 = System.nanoTime()
        timings.inferNs += (tInf1 - tPre1)

        val tv = min(steps, ceil(steps.toFloat() * nw / recW).toInt())
        val stepW = recW.toFloat() / steps

        val rawChars = NativeOcrOps.ctcDecode(
            probs = out,
            stepsValid = tv,
            classes = classes,
            topK = topK,
            minProb = MIN_CAND_PROB,
            stepWidth = stepW,
            scratch = scratch,
        )

        val result = ArrayList<Decoded>(rawChars.size)
        for (raw in rawChars) {
            result.add(buildDecoded(raw))
        }
        timings.ctcNs += (System.nanoTime() - tInf1)
        return result to nw
    }

    private fun buildDecoded(raw: NativeOcrOps.RawCtcChar): Decoded {
        val text = charset[raw.classIdx]
        val cands = ArrayList<Candidate>(raw.candCount + 4)
        for (j in 0 until raw.candCount) {
            val ci = raw.candIndices[j]
            if (ci <= 0 || raw.candProbs[j] < MIN_CAND_PROB) continue
            val s = charset[ci]
            if (s.isBlank()) continue
            cands.add(Candidate(s, raw.candProbs[j], CandidateSource.MODEL))
        }
        if (cands.none { it.text == text }) cands.add(0, Candidate(text, raw.prob, CandidateSource.MODEL))
        val lookalikes = Lookalikes.of(text)
        if (lookalikes.isNotEmpty()) {
            val have = HashSet<String>(cands.size + lookalikes.size)
            for (c in cands) have.add(c.text)
            for (l in lookalikes) if (have.add(l)) cands.add(Candidate(l, 0f, CandidateSource.LOOKALIKE))
        }
        return Decoded(text, raw.prob, raw.center, cands)
    }

    // -------------------------------------------------------------------------------------------- helpers

    private fun orderLines(lines: List<OcrLine>): List<OcrLine> {
        if (lines.size < 2) return lines
        val verticalMajority = lines.count { it.vertical } * 2 > lines.size
        return if (verticalMajority) {
            lines.sortedWith(compareBy<OcrLine>({ -it.box.right }, { it.box.top }))
        } else {
            // group into rows by vertical overlap, then left-to-right
            val sorted = lines.sortedBy { it.box.top }
            val rows = ArrayList<MutableList<OcrLine>>()
            for (l in sorted) {
                val row = rows.lastOrNull()
                val ref = row?.first()
                if (ref != null && overlap(ref.box.top, ref.box.bottom, l.box.top, l.box.bottom) > 0.5f * min(ref.box.height, l.box.height)) {
                    row.add(l)
                } else {
                    rows.add(mutableListOf(l))
                }
            }
            rows.flatMap { r -> r.sortedBy { it.box.left } }
        }
    }

    private fun overlap(a0: Float, a1: Float, b0: Float, b1: Float) = max(0f, min(a1, b1) - max(a0, b0))

    private fun borderColor(b: Bitmap): Int {
        val w = b.width
        val h = b.height
        val n = (w + h) * 2
        val ls = IntArray(n)
        b.getPixels(ls, 0, w, 0, 0, w, 1)
        b.getPixels(ls, w, w, 0, h - 1, w, 1)
        b.getPixels(ls, w * 2, 1, 0, 0, 1, h)
        b.getPixels(ls, w * 2 + h, 1, w - 1, 0, 1, h)
        val sorted = ls.sortedBy { luminance(it) }
        return sorted[n / 2] or Color.BLACK
    }

    /**
     * Computes adaptive Otsu local-contrast + vertical Sobel-Y edge energy projection per row
     * for robust vertical glyph-cell valley snapping on gradient JRPG & outlined white text.
     */
    private fun adaptiveRowValleyProjection(b: Bitmap): IntArray {
        val w = b.width
        val h = b.height
        val px = scratch.ensureArgbPixels(w * h)
        b.getPixels(px, 0, w, 0, 0, w, h)
        return computeAdaptiveRowProjection(px, w, h)
    }

    private fun adaptiveColumnProjection(b: Bitmap): IntArray {
        val w = b.width
        val h = b.height
        val px = scratch.ensureArgbPixels(w * h)
        b.getPixels(px, 0, w, 0, 0, w, h)
        return computeAdaptiveColumnProjection(px, w, h)
    }

    companion object {
        const val DEFAULT_VERTICAL_FALLBACK_CONF = 0.72f
        private const val MIN_CAND_PROB = 0.0005f

        internal fun computeHorizontalCuts(ink: IntArray, w: Int, maxW: Int): IntArray {
            val cuts = ArrayList<Int>(4)
            cuts.add(0)
            var x = 0
            while (w - x > maxW) {
                val lo = x + (maxW * 0.75f).toInt()
                val hi = x + maxW
                var best = hi
                var bestV = Int.MAX_VALUE
                for (c in lo until hi) {
                    if (ink[c] < bestV) {
                        bestV = ink[c]
                        best = c
                    }
                }
                x = best
                cuts.add(x)
            }
            cuts.add(w)
            return cuts.toIntArray()
        }

        /** charset = blank + dictionary lines + space (PaddleOCR CTCLabelDecode with use_space_char). */
        fun loadCharset(lines: List<String>): List<String> = buildList {
            add("")
            addAll(lines)
            add(" ")
        }

        internal fun luminance(p: Int): Int =
            ((p ushr 16 and 0xFF) * 299 + (p ushr 8 and 0xFF) * 587 + (p and 0xFF) * 114) / 1000

        internal fun meanConfidence(chars: List<OcrChar>): Float {
            if (chars.isEmpty()) return 0f
            var sum = 0f
            for (c in chars) sum += c.prob
            return sum / chars.size
        }

        /** Computes Otsu's between-class variance threshold on a 256-bin histogram of [values] in 0..255. */
        internal fun otsuThreshold(values: IntArray): Int {
            if (values.isEmpty()) return 40
            val hist = IntArray(256)
            var sumAll = 0L
            for (v in values) {
                val c = v.coerceIn(0, 255)
                hist[c]++
                sumAll += c
            }
            val total = values.size.toDouble()
            var weightBg = 0.0
            var sumBg = 0.0
            var maxVar = -1.0
            var bestT = 40
            for (t in 0 until 256) {
                weightBg += hist[t]
                if (weightBg == 0.0) continue
                val weightFg = total - weightBg
                if (weightFg == 0.0) break
                sumBg += t * hist[t]
                val meanBg = sumBg / weightBg
                val meanFg = (sumAll - sumBg) / weightFg
                val diff = meanBg - meanFg
                val betweenVar = weightBg * weightFg * diff * diff
                if (betweenVar > maxVar) {
                    maxVar = betweenVar
                    bestT = t
                }
            }
            return bestT.coerceIn(18, 80)
        }

        /**
         * Pure testable adaptive Otsu local-contrast + vertical Sobel-Y edge energy row projection.
         * Handles:
         * - Clean manga / light novel text (sharp Otsu ink contrast)
         * - Gradient JRPG backgrounds (per-row local border background estimate suppresses vertical gradients)
         * - Outlined white-on-bright text (Sobel-Y gradient detects glyph strokes & clean inter-char valleys)
         */
        internal fun computeAdaptiveRowProjection(argb: IntArray, w: Int, h: Int): IntArray {
            if (w <= 0 || h <= 0) return IntArray(0)
            val lum = IntArray(w * h) { luminance(argb[it]) }
            val contrast = IntArray(w * h)

            // Per-row local background luminance from left/right edge pixels suppresses vertical background gradients!
            for (y in 0 until h) {
                val row = y * w
                val leftLum = lum[row]
                val rightLum = lum[row + w - 1]
                val rowBg = (leftLum + rightLum) / 2
                for (x in 0 until w) {
                    contrast[row + x] = abs(lum[row + x] - rowBg)
                }
            }

            val contrastThresh = otsuThreshold(contrast)
            val edgeThresh = max(16, contrastThresh / 2)

            val out = IntArray(h)
            for (y in 0 until h) {
                val row = y * w
                val yPrev = max(0, y - 1) * w
                val yNext = min(h - 1, y + 1) * w
                var fg = 0
                var sobelY = 0
                for (x in 0 until w) {
                    if (contrast[row + x] >= contrastThresh) fg++
                    // 3-tap Sobel-Y vertical edge kernel: [-1,-2,-1; 0,0,0; +1,+2,+1] / 4
                    val xl = max(0, x - 1)
                    val xr = min(w - 1, x + 1)
                    val gy = abs(
                        (lum[yNext + xl] + 2 * lum[yNext + x] + lum[yNext + xr]) -
                            (lum[yPrev + xl] + 2 * lum[yPrev + x] + lum[yPrev + xr])
                    ) / 4
                    if (gy >= edgeThresh) sobelY++
                }
                // Weighted combination of local-contrast ink and vertical Sobel-Y edge energy.
                out[y] = fg * 2 + sobelY
            }
            return out
        }

        internal fun computeAdaptiveColumnProjection(argb: IntArray, w: Int, h: Int): IntArray {
            if (w <= 0 || h <= 0) return IntArray(0)
            val lum = IntArray(w * h) { luminance(argb[it]) }
            val contrast = IntArray(w * h)

            for (x in 0 until w) {
                val topLum = lum[x]
                val botLum = lum[(h - 1) * w + x]
                val colBg = (topLum + botLum) / 2
                for (y in 0 until h) {
                    contrast[y * w + x] = abs(lum[y * w + x] - colBg)
                }
            }
            val contrastThresh = otsuThreshold(contrast)
            val edgeThresh = max(16, contrastThresh / 2)

            val out = IntArray(w)
            for (x in 0 until w) {
                val xPrev = max(0, x - 1)
                val xNext = min(w - 1, x + 1)
                var fg = 0
                var sobelX = 0
                for (y in 0 until h) {
                    val row = y * w
                    if (contrast[row + x] >= contrastThresh) fg++
                    val yt = max(0, y - 1) * w
                    val yb = min(h - 1, y + 1) * w
                    val gx = abs(
                        (lum[yt + xNext] + 2 * lum[row + xNext] + lum[yb + xNext]) -
                            (lum[yt + xPrev] + 2 * lum[row + xPrev] + lum[yb + xPrev])
                    ) / 4
                    if (gx >= edgeThresh) sobelX++
                }
                out[x] = fg * 2 + sobelX
            }
            return out
        }
    }
}
