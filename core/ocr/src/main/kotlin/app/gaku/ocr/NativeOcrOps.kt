package app.gaku.ocr

import android.graphics.Bitmap
import android.graphics.Rect
import io.gaku.nativebridge.GakuNative
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Low-level OCR tensor pre-processing and post-processing kernels.
 *
 * Delegates to the `llvm-mca`-optimized C++20 / ARM64 NEON library (`libgaku_native.so` via [GakuNative])
 * when loaded on Android, and falls back seamlessly to a zero-per-pixel-allocation flat-array Kotlin
 * implementation for pure JVM unit tests or environments without the native library.
 */
object NativeOcrOps {

    // Pre-folded DB detector normalization constants: (u8 / 255 - mean) / std = u8 * scale + bias
    // Matches PaddleOCR BGR ImageNet mean = (0.485, 0.456, 0.406), std = (0.229, 0.224, 0.225).
    private const val DET_SCALE_B = 1f / (255f * 0.229f)
    private const val DET_SCALE_G = 1f / (255f * 0.224f)
    private const val DET_SCALE_R = 1f / (255f * 0.225f)
    private const val DET_BIAS_B = -0.485f / 0.229f
    private const val DET_BIAS_G = -0.456f / 0.224f
    private const val DET_BIAS_R = -0.406f / 0.225f

    // PaddleOCR SVTR recognizer normalization constants: u8 / 127.5f - 1.0f
    private const val REC_SCALE = 1f / 127.5f
    private const val REC_BIAS = -1.0f

    private const val MAX_DB_BOXES = 512

    /** Reusable scratch buffers per pipeline instance to keep per-frame heap allocations near zero. */
    class ScratchBuffers {
        var rgbaDirectBuf: ByteBuffer? = null
        internal var segRgbaDirectBuf: ByteBuffer? = null
        internal var frameRgbaValid: Boolean = false
        internal var frameRgbaWidth: Int = 0
        internal var frameRgbaHeight: Int = 0
        internal var frameRgbaStride: Int = 0
        var argbPixels: IntArray = IntArray(0)
        var dbOutBoxes: IntArray = IntArray(MAX_DB_BOXES * 4)
        var dbVisited: BooleanArray = BooleanArray(0)
        var dbStack: IntArray = IntArray(0)
        var ctcSpanMeta: IntArray = IntArray(0)
        var ctcSpanFloat: FloatArray = FloatArray(0)
        var ctcCandIdx: IntArray = IntArray(0)
        var ctcCandProb: FloatArray = FloatArray(0)

        fun ensureRgbaBuffer(minBytes: Int): ByteBuffer {
            val cur = rgbaDirectBuf
            if (cur != null && cur.capacity() >= minBytes) {
                cur.clear()
                return cur
            }
            val allocated = ByteBuffer.allocateDirect(minBytes).order(ByteOrder.nativeOrder())
            rgbaDirectBuf = allocated
            return allocated
        }

        internal fun ensureSegRgbaBuffer(minBytes: Int): ByteBuffer {
            val cur = segRgbaDirectBuf
            if (cur != null && cur.capacity() >= minBytes) {
                cur.clear()
                return cur
            }
            val allocated = ByteBuffer.allocateDirect(minBytes).order(ByteOrder.nativeOrder())
            segRgbaDirectBuf = allocated
            return allocated
        }

        internal fun markFrameRgbaValid(width: Int, height: Int, stride: Int) {
            frameRgbaValid = true
            frameRgbaWidth = width
            frameRgbaHeight = height
            frameRgbaStride = stride
        }

        internal fun invalidateFrameRgba() {
            frameRgbaValid = false
            frameRgbaWidth = 0
            frameRgbaHeight = 0
            frameRgbaStride = 0
        }

        fun ensureArgbPixels(minLen: Int): IntArray {
            if (argbPixels.size < minLen) argbPixels = IntArray(minLen)
            return argbPixels
        }

        fun ensureDbScratch(minLen: Int) {
            if (dbVisited.size < minLen) dbVisited = BooleanArray(minLen)
            else java.util.Arrays.fill(dbVisited, 0, minLen, false)
            if (dbStack.size < minLen) dbStack = IntArray(minLen)
        }

        fun ensureCtcScratch(maxChars: Int, topK: Int) {
            if (ctcSpanMeta.size < maxChars * 3) ctcSpanMeta = IntArray(maxChars * 3)
            if (ctcSpanFloat.size < maxChars * 2) ctcSpanFloat = FloatArray(maxChars * 2)
            if (ctcCandIdx.size < maxChars * topK) ctcCandIdx = IntArray(maxChars * topK)
            if (ctcCandProb.size < maxChars * topK) ctcCandProb = FloatArray(maxChars * topK)
        }
    }

    data class RawCtcChar(
        val classIdx: Int,
        val prob: Float,
        val center: Float,
        val peakT: Int,
        val candIndices: IntArray,
        val candProbs: FloatArray,
        val candCount: Int,
    )

    /** True when native NEON/SSE2 OCR kernels are active. */
    val isNativeActive: Boolean get() = GakuNative.isLoaded

    /**
     * Detector preprocess: resizes [bmp] to `[nw, nh]` inside `[detW, detH]` (zero-padded),
     * converts ARGB/RGBA -> BGR, and applies Paddle ImageNet mean/std normalization directly
     * into [dst] with ZERO per-pixel object allocations.
     */
    fun detPreprocessBitmap(
        bmp: Bitmap,
        detW: Int,
        detH: Int,
        nw: Int,
        nh: Int,
        nchw: Boolean,
        dst: FloatArray,
        scratch: ScratchBuffers,
        useNative: Boolean = GakuNative.isLoaded,
    ) {
        scratch.invalidateFrameRgba()
        if (useNative && GakuNative.isLoaded) {
            val byteCount = bmp.byteCount
            if (byteCount > 0 && bmp.config == Bitmap.Config.ARGB_8888) {
                val rgbaBuf = scratch.ensureRgbaBuffer(byteCount)
                bmp.copyPixelsToBuffer(rgbaBuf)
                rgbaBuf.rewind()
                scratch.markFrameRgbaValid(bmp.width, bmp.height, bmp.rowBytes)
                GakuNative.nativeDetPreprocessRgbaToArray(
                    rgbaBuf = rgbaBuf,
                    srcStride = bmp.rowBytes,
                    srcX = 0,
                    srcY = 0,
                    srcW = bmp.width,
                    srcH = bmp.height,
                    dstArr = dst,
                    dstW = detW,
                    dstH = detH,
                    dstValidW = nw,
                    dstValidH = nh,
                    nchw = nchw,
                )
                return
            }
        }

        val scaled = if (bmp.width == nw && bmp.height == nh) bmp else Bitmap.createScaledBitmap(bmp, nw, nh, true)
        val px = scratch.ensureArgbPixels(nw * nh)
        scaled.getPixels(px, 0, nw, 0, 0, nw, nh)
        if (scaled !== bmp) scaled.recycle()

        detPreprocessArgbFlat(px, nw, nh, detW, detH, nchw, dst)
    }

    /** Zero-allocation Kotlin detector normalization from packed Android ARGB_8888 ints. */
    fun detPreprocessArgbFlat(
        argb: IntArray,
        nw: Int,
        nh: Int,
        detW: Int,
        detH: Int,
        nchw: Boolean,
        dst: FloatArray,
    ) {
        java.util.Arrays.fill(dst, 0f)
        if (nchw) {
            val plane = detW * detH
            val plane2 = plane * 2
            for (y in 0 until nh) {
                val srcRow = y * nw
                val dstRow = y * detW
                for (x in 0 until nw) {
                    val p = argb[srcRow + x]
                    val o = dstRow + x
                    dst[o] = (p and 0xFF) * DET_SCALE_B + DET_BIAS_B
                    dst[plane + o] = ((p ushr 8) and 0xFF) * DET_SCALE_G + DET_BIAS_G
                    dst[plane2 + o] = ((p ushr 16) and 0xFF) * DET_SCALE_R + DET_BIAS_R
                }
            }
        } else {
            for (y in 0 until nh) {
                val srcRow = y * nw
                val dstRow = y * detW
                for (x in 0 until nw) {
                    val p = argb[srcRow + x]
                    val o = (dstRow + x) * 3
                    dst[o] = (p and 0xFF) * DET_SCALE_B + DET_BIAS_B
                    dst[o + 1] = ((p ushr 8) and 0xFF) * DET_SCALE_G + DET_BIAS_G
                    dst[o + 2] = ((p ushr 16) and 0xFF) * DET_SCALE_R + DET_BIAS_R
                }
            }
        }
    }

    /**
     * Checks whether [scratch.rgbaDirectBuf] currently holds a valid full-frame RGBA snapshot
     * covering `[srcX, srcY, srcW, srcH]`.
     */
    internal fun canUseCachedFrameRoi(
        srcX: Int,
        srcY: Int,
        srcW: Int,
        srcH: Int,
        scratch: ScratchBuffers,
    ): Boolean {
        val rgbaBuf = scratch.rgbaDirectBuf ?: return false
        if (!scratch.frameRgbaValid) return false
        if (srcX < 0 || srcY < 0 || srcW <= 0 || srcH <= 0 ||
            srcX + srcW > scratch.frameRgbaWidth || srcY + srcH > scratch.frameRgbaHeight) {
            return false
        }
        val neededBytes = (srcY + srcH - 1).toLong() * scratch.frameRgbaStride + (srcX + srcW).toLong() * 4L
        return neededBytes <= rgbaBuf.capacity().toLong()
    }

    /**
     * Zero-copy recognizer preprocess directly from a sub-region `[srcX, srcY, srcW, srcH]` of the
     * full-frame RGBA direct buffer already populated by [detPreprocessBitmap] in [scratch].
     * Eliminates per-line `Bitmap.createBitmap` and `copyPixelsToBuffer` completely.
     */
    fun recPreprocessFromCachedFrameRgba(
        srcX: Int,
        srcY: Int,
        srcW: Int,
        srcH: Int,
        recW: Int,
        recH: Int,
        nw: Int,
        nchw: Boolean,
        dst: FloatArray,
        scratch: ScratchBuffers,
        useNative: Boolean = GakuNative.isLoaded,
    ): Boolean {
        if (!useNative || !GakuNative.isLoaded) return false
        if (!canUseCachedFrameRoi(srcX, srcY, srcW, srcH, scratch)) return false
        val rgbaBuf = scratch.rgbaDirectBuf ?: return false
        GakuNative.nativeRecPreprocessRgbaToArray(
            rgbaBuf = rgbaBuf,
            srcStride = scratch.frameRgbaStride,
            srcX = srcX,
            srcY = srcY,
            srcW = srcW,
            srcH = srcH,
            dstArr = dst,
            recW = recW,
            recH = recH,
            dstValidW = nw,
            nchw = nchw,
        )
        return true
    }

    /**
     * Recognizer preprocess: resizes [seg] to `[nw, recH]` inside `[recW, recH]` (zero right-padded),
     * converts ARGB/RGBA -> BGR, and normalizes to `[-1, 1]` directly into [dst] with ZERO per-pixel allocations.
     */
    fun recPreprocessBitmap(
        seg: Bitmap,
        recW: Int,
        recH: Int,
        nw: Int,
        nchw: Boolean,
        dst: FloatArray,
        scratch: ScratchBuffers,
        useNative: Boolean = GakuNative.isLoaded,
    ) {
        if (useNative && GakuNative.isLoaded) {
            val byteCount = seg.byteCount
            if (byteCount > 0 && seg.config == Bitmap.Config.ARGB_8888) {
                val rgbaBuf = scratch.ensureSegRgbaBuffer(byteCount)
                seg.copyPixelsToBuffer(rgbaBuf)
                rgbaBuf.rewind()
                GakuNative.nativeRecPreprocessRgbaToArray(
                    rgbaBuf = rgbaBuf,
                    srcStride = seg.rowBytes,
                    srcX = 0,
                    srcY = 0,
                    srcW = seg.width,
                    srcH = seg.height,
                    dstArr = dst,
                    recW = recW,
                    recH = recH,
                    dstValidW = nw,
                    nchw = nchw,
                )
                return
            }
        }

        val scaled = if (seg.width == nw && seg.height == recH) seg else Bitmap.createScaledBitmap(seg, nw, recH, true)
        val px = scratch.ensureArgbPixels(nw * recH)
        scaled.getPixels(px, 0, nw, 0, 0, nw, recH)
        if (scaled !== seg) scaled.recycle()

        recPreprocessArgbFlat(px, nw, recW, recH, nchw, dst)
    }

    /** Zero-allocation Kotlin recognizer normalization from packed Android ARGB_8888 ints. */
    fun recPreprocessArgbFlat(
        argb: IntArray,
        nw: Int,
        recW: Int,
        recH: Int,
        nchw: Boolean,
        dst: FloatArray,
    ) {
        java.util.Arrays.fill(dst, 0f)
        if (nchw) {
            val plane = recW * recH
            val plane2 = plane * 2
            for (y in 0 until recH) {
                val srcRow = y * nw
                val dstRow = y * recW
                for (x in 0 until nw) {
                    val p = argb[srcRow + x]
                    val o = dstRow + x
                    dst[o] = (p and 0xFF) * REC_SCALE + REC_BIAS
                    dst[plane + o] = ((p ushr 8) and 0xFF) * REC_SCALE + REC_BIAS
                    dst[plane2 + o] = ((p ushr 16) and 0xFF) * REC_SCALE + REC_BIAS
                }
            }
        } else {
            for (y in 0 until recH) {
                val srcRow = y * nw
                val dstRow = y * recW
                for (x in 0 until nw) {
                    val p = argb[srcRow + x]
                    val o = (dstRow + x) * 3
                    dst[o] = (p and 0xFF) * REC_SCALE + REC_BIAS
                    dst[o + 1] = ((p ushr 8) and 0xFF) * REC_SCALE + REC_BIAS
                    dst[o + 2] = ((p ushr 16) and 0xFF) * REC_SCALE + REC_BIAS
                }
            }
        }
    }

    data class DbRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
    }

    /**
     * DBNet threshold + 8-connected CCL + unclip box extraction returning Android [Rect]s.
     */
    fun dbPostProcess(
        prob: FloatArray,
        d: Int,
        nw: Int,
        nh: Int,
        detThresh: Float,
        boxThresh: Float,
        unclipRatio: Float,
        scale: Float,
        origW: Int,
        origH: Int,
        scratch: ScratchBuffers,
        useNative: Boolean = GakuNative.isLoaded,
    ): List<Rect> = dbPostProcessFlat(
        prob, d, nw, nh, detThresh, boxThresh, unclipRatio, scale, origW, origH, scratch, useNative
    ).map { Rect(it.left, it.top, it.right, it.bottom) }

    /**
     * Pure-JVM / Android DBNet threshold + 8-connected CCL + unclip box extraction.
     * Uses `GakuNative.nativeDbPostProcess` when loaded, otherwise zero-box primitive Kotlin CCL.
     */
    fun dbPostProcessFlat(
        prob: FloatArray,
        d: Int,
        nw: Int,
        nh: Int,
        detThresh: Float,
        boxThresh: Float,
        unclipRatio: Float,
        scale: Float,
        origW: Int,
        origH: Int,
        scratch: ScratchBuffers,
        useNative: Boolean = GakuNative.isLoaded,
    ): List<DbRect> {
        if (useNative && GakuNative.isLoaded) {
            val flat = scratch.dbOutBoxes
            val count = GakuNative.nativeDbPostProcess(
                probArr = prob,
                d = d,
                nw = nw,
                nh = nh,
                detThresh = detThresh,
                boxThresh = boxThresh,
                unclipRatio = unclipRatio,
                scale = scale,
                origW = origW,
                origH = origH,
                outBoxes = flat,
            )
            val out = ArrayList<DbRect>(count)
            for (i in 0 until count) {
                val b = i * 4
                out.add(DbRect(flat[b], flat[b + 1], flat[b + 2], flat[b + 3]))
            }
            return out
        }

        scratch.ensureDbScratch(nw * nh)
        val visited = scratch.dbVisited
        val stack = scratch.dbStack
        val out = ArrayList<DbRect>()
        for (y0 in 0 until nh) {
            val rowOff = y0 * d
            val visRow = y0 * nw
            for (x0 in 0 until nw) {
                val i0 = visRow + x0
                if (visited[i0] || prob[rowOff + x0] <= detThresh) continue
                var sp = 0
                stack[sp++] = i0
                visited[i0] = true
                var minX = x0
                var maxX = x0
                var minY = y0
                var maxY = y0
                var count = 0
                var sum = 0.0
                while (sp > 0) {
                    val i = stack[--sp]
                    val x = i % nw
                    val y = i / nw
                    count++
                    sum += prob[y * d + x]
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                    for (dy in -1..1) {
                        val ny = y + dy
                        if (ny < 0 || ny >= nh) continue
                        val nRowProb = ny * d
                        val nRowVis = ny * nw
                        for (dx in -1..1) {
                            val nx = x + dx
                            if (nx < 0 || nx >= nw) continue
                            val j = nRowVis + nx
                            if (!visited[j] && prob[nRowProb + nx] > detThresh) {
                                visited[j] = true
                                stack[sp++] = j
                            }
                        }
                    }
                }
                val bw = maxX - minX + 1
                val bh = maxY - minY + 1
                if (count < 4 || min(bw, bh) < 3) continue
                if (sum / count < boxThresh) continue
                val dist = (bw.toFloat() * bh * unclipRatio) / (2f * (bw + bh))
                val l = ((minX - dist) / scale).roundToInt().coerceIn(0, origW - 1)
                val t = ((minY - dist) / scale).roundToInt().coerceIn(0, origH - 1)
                val r = ((maxX + 1 + dist) / scale).roundToInt().coerceIn(l + 1, origW)
                val b = ((maxY + 1 + dist) / scale).roundToInt().coerceIn(t + 1, origH)
                out.add(DbRect(l, t, r, b))
            }
        }
        return out
    }

    /**
     * CTC greedy collapse + peak-timestep partial top-k over `[stepsValid, classes]`.
     * Delegates to `GakuNative.nativeCtcDecode` (NEON/SSE2 4x-unrolled argmax + SIMD block-reject top-k)
     * when loaded, with an exact Kotlin fallback on JVM.
     */
    fun ctcDecode(
        probs: FloatArray,
        stepsValid: Int,
        classes: Int,
        topK: Int,
        minProb: Float,
        stepWidth: Float,
        scratch: ScratchBuffers,
        useNative: Boolean = GakuNative.isLoaded,
    ): List<RawCtcChar> {
        if (stepsValid <= 0 || classes <= 1) return emptyList()
        val k = (topK + 1).coerceIn(1, 16)

        if (useNative && GakuNative.isLoaded) {
            scratch.ensureCtcScratch(stepsValid, k)
            val meta = scratch.ctcSpanMeta
            val flt = scratch.ctcSpanFloat
            val cIdx = scratch.ctcCandIdx
            val cProb = scratch.ctcCandProb
            val count = GakuNative.nativeCtcDecode(
                probsArr = probs,
                T = stepsValid,
                K = classes,
                topK = k,
                minProb = minProb,
                stepWidth = stepWidth,
                outSpanMeta = meta,
                outSpanFloat = flt,
                outCandIdx = cIdx,
                outCandProb = cProb,
            )
            val result = ArrayList<RawCtcChar>(count)
            for (i in 0 until count) {
                val nCands = meta[i * 3 + 2].coerceIn(0, k)
                val idxs = IntArray(nCands) { j -> cIdx[i * k + j] }
                val pbs = FloatArray(nCands) { j -> cProb[i * k + j] }
                result.add(
                    RawCtcChar(
                        classIdx = meta[i * 3 + 0],
                        prob = flt[i * 2 + 0],
                        center = flt[i * 2 + 1],
                        peakT = meta[i * 3 + 1],
                        candIndices = idxs,
                        candProbs = pbs,
                        candCount = nCands,
                    )
                )
            }
            return result
        }

        val result = ArrayList<RawCtcChar>()
        var prev = 0
        var spanStart = -1
        var peakT = -1
        var peakP = 0f
        var spanIdx = 0

        fun flush(endT: Int) {
            if (spanStart < 0) return
            val center = ((spanStart + endT + 1) / 2f) * stepWidth
            val base = peakT * classes
            val topI = IntArray(k) { -1 }
            val topP = FloatArray(k) { -1f }
            for (c in 1 until classes) {
                val v = probs[base + c]
                if (v <= topP[k - 1]) continue
                var j = k - 1
                while (j > 0 && topP[j - 1] < v) {
                    topP[j] = topP[j - 1]
                    topI[j] = topI[j - 1]
                    j--
                }
                topP[j] = v
                topI[j] = c
            }
            var nCands = 0
            for (j in 0 until k) {
                if (topI[j] > 0 && topP[j] >= minProb) nCands++ else break
            }
            result.add(
                RawCtcChar(
                    classIdx = spanIdx,
                    prob = peakP,
                    center = center,
                    peakT = peakT,
                    candIndices = topI,
                    candProbs = topP,
                    candCount = nCands,
                )
            )
            spanStart = -1
        }

        for (t in 0 until stepsValid) {
            val base = t * classes
            var bi = 0
            var bp = probs[base]
            for (c in 1 until classes) {
                val v = probs[base + c]
                if (v > bp) {
                    bp = v
                    bi = c
                }
            }
            if (bi != 0 && bi != prev) {
                flush(t - 1)
                spanStart = t
                peakT = t
                peakP = bp
                spanIdx = bi
            } else if (bi != 0 && bi == prev) {
                if (bp > peakP) {
                    peakP = bp
                    peakT = t
                }
            } else if (bi == 0) {
                flush(t - 1)
            }
            prev = bi
        }
        flush(stepsValid - 1)
        return result
    }
}
