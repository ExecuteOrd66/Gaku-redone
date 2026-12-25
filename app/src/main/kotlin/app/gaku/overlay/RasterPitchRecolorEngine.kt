package app.gaku.overlay

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import app.gaku.cards.Hatsuon
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * High-fidelity raster text pitch-accent recoloring engine (`v7` — `v6_winner_oklab` + safe padded
 * stroke continuation, Pass 0 line-level style consensus, per-component white-glow moat exterior
 * flood-fill masking, and zero-core-saliency disconnected border pruning).
 *
 * Operates directly on the captured crop pixels using an unblurred continuous RGB ink-coverage
 * strength map, mild integer Coverage-Space XDoG fine-line sharpening, optional cached `16×16`
 * coarse vector glyph saliency (strictly non-clipping), an `O(1)` perceptual Oklab
 * luminance-preserving hue/chroma shift LUT, and an exact minimal-alpha `SRC_OVER` de-halo solver.
 *
 * Performance guarantees:
 * - Single full-frame bitmap `getPixels` / `setPixels`.
 * - Zero per-box heap allocations inside pixel loops via reusable [ScratchBuffer].
 * - `O(1)` precomputed 256-entry Oklab constant-lightness pitch hue LUTs (zero `pow`/`cbrt` per pixel).
 *
 * Visual guarantees:
 * - Native-font anti-aliasing and fine-line contrast preserved pixel-for-pixel.
 * - Safe padding + 8-connected core-anchored continuation recovers clipped stroke tips (`の`/`奥`)
 *   without bleeding onto disconnected neighbor characters or furigana.
 * - Pass 0 line-style consensus resolves narrow/ambiguous glyphs (`い`) on outlined white-glow lines
 *   while per-box corroboration prevents overriding dark pills (`あずまきよひこ`) or mixed backgrounds.
 * - White-glow exterior moat masking + zero-core-saliency pruning eliminate dark background patches
 *   (`づ`/`に`) with 0% font-mismatch clipping on rotated/stretched/brush lettering.
 */
object RasterPitchRecolorEngine {

    /** Pass 0 line-level style consensus passed into [recolorBoxFast] (corroborated per-box before adoption). */
    data class LineStylePrior(
        val useGlow3Layer: Boolean,
        val isLightText: Boolean,
        val bgR: Int,
        val bgG: Int,
        val bgB: Int,
        val bgLum: Int,
        val inkR: Int,
        val inkG: Int,
        val inkB: Int,
        val inkLum: Int,
    )

    internal data class BoxStyleProbe(
        val valid: Boolean,
        val useGlow3Layer: Boolean = false,
        val isLightText: Boolean = false,
        val bgR: Int = 0,
        val bgG: Int = 0,
        val bgB: Int = 0,
        val bgLum: Int = 0,
        val inkR: Int = 0,
        val inkG: Int = 0,
        val inkB: Int = 0,
        val inkLum: Int = 0,
    )

    /**
     * Reusable per-thread primitive scratch buffers — zero heap allocations inside pixel loops.
     * Retains public [lum] and [mask] arrays for backwards compatibility with existing unit tests.
     */
    class ScratchBuffer {
        var lum = IntArray(4096)
        var mask = ByteArray(4096)
        internal var cov = IntArray(4096)
        internal var blurTmp = IntArray(4096)
        internal var blurOut = IntArray(4096)
        internal var visited = ByteArray(4096)
        internal var exteriorMask = ByteArray(4096)
        internal var anchored = ByteArray(4096)
        internal var bfsQueue = IntArray(4096)
        internal var borderSeeds = IntArray(1024)

        internal val boxHist = IntArray(64)
        internal val perimHist = IntArray(64)
        internal val innerHist = IntArray(64)

        internal var topR = IntArray(128)
        internal var topG = IntArray(128)
        internal var topB = IntArray(128)
        internal var botR = IntArray(128)
        internal var botG = IntArray(128)
        internal var botB = IntArray(128)
        internal var lefR = IntArray(128)
        internal var lefG = IntArray(128)
        internal var lefB = IntArray(128)
        internal var rigR = IntArray(128)
        internal var rigG = IntArray(128)
        internal var rigB = IntArray(128)

        fun ensureCapacity(needed: Int) {
            if (lum.size < needed) {
                var newCap = lum.size.coerceAtLeast(16)
                while (newCap < needed) newCap *= 2
                lum = IntArray(newCap)
                mask = ByteArray(newCap)
                cov = IntArray(newCap)
                blurTmp = IntArray(newCap)
                blurOut = IntArray(newCap)
                visited = ByteArray(newCap)
                exteriorMask = ByteArray(newCap)
                anchored = ByteArray(newCap)
                bfsQueue = IntArray(newCap)
            }
        }

        internal fun ensureEdgeCapacity(w: Int, h: Int) {
            if (topR.size < w) {
                var cap = topR.size.coerceAtLeast(16)
                while (cap < w) cap *= 2
                topR = IntArray(cap); topG = IntArray(cap); topB = IntArray(cap)
                botR = IntArray(cap); botG = IntArray(cap); botB = IntArray(cap)
            }
            if (lefR.size < h) {
                var cap = lefR.size.coerceAtLeast(16)
                while (cap < h) cap *= 2
                lefR = IntArray(cap); lefG = IntArray(cap); lefB = IntArray(cap)
                rigR = IntArray(cap); rigG = IntArray(cap); rigB = IntArray(cap)
            }
            val seedCap = max(w * h, 6 * (w + h))
            if (borderSeeds.size < seedCap) {
                var cap = borderSeeds.size.coerceAtLeast(64)
                while (cap < seedCap) cap *= 2
                borderSeeds = IntArray(cap)
            }
        }
    }

    private val threadScratch = object : ThreadLocal<ScratchBuffer>() {
        override fun initialValue() = ScratchBuffer()
    }

    // -----------------------------------------------------------------------------------------
    // Precomputed O(1) Oklab constant-lightness hue lookup tables (reusing OklabContrastEngine)
    // -----------------------------------------------------------------------------------------

    private class OklabHueLut(
        val rgbLut: IntArray, // 256 packed 0x00RRGGBB entries indexed by quantized Oklab L [0..255]
        val baseOkL: Int,     // Quantized Oklab L [0..255] of the base pitch color
    )

    private val LUMA_TO_OKL: IntArray = IntArray(256) { i ->
        (OklabContrastEngine.srgbToOklab(i, i, i).l * 255f).roundToInt().coerceIn(0, 255)
    }

    private val oklabLutCache = ConcurrentHashMap<Int, OklabHueLut>().apply {
        val patterns = arrayOf(
            Hatsuon.Pattern.ATAMADAKA,
            Hatsuon.Pattern.NAKADAKA,
            Hatsuon.Pattern.ODAKA,
            Hatsuon.Pattern.HEIBAN,
        )
        for (p in patterns) {
            val cDark = RubyAligner.pitchColor(p, dark = true) and 0x00FFFFFF
            val cLight = RubyAligner.pitchColor(p, dark = false) and 0x00FFFFFF
            putIfAbsent(cDark, buildOklabHueLut(cDark))
            putIfAbsent(cLight, buildOklabHueLut(cLight))
        }
    }

    private fun getOklabHueLut(pitchColor: Int): OklabHueLut {
        val key = pitchColor and 0x00FFFFFF
        return oklabLutCache.getOrPut(key) { buildOklabHueLut(key) }
    }

    private fun buildOklabHueLut(rgb24: Int): OklabHueLut {
        val pr = (rgb24 ushr 16) and 0xFF
        val pg = (rgb24 ushr 8) and 0xFF
        val pb = rgb24 and 0xFF
        val baseLab = OklabContrastEngine.srgbToOklab(pr, pg, pb)
        val baseOkL = (baseLab.l * 255f).roundToInt().coerceIn(0, 255)
        val cBase = hypot(baseLab.a.toDouble(), baseLab.b.toDouble()).toFloat()
        val lut = IntArray(256)
        if (cBase < 1e-6f) {
            for (i in 0 until 256) {
                lut[i] = (i shl 16) or (i shl 8) or i
            }
        } else {
            val au = baseLab.a / cBase
            val bu = baseLab.b / cBase
            val targetC = max(cBase, 0.175f)
            for (i in 0 until 256) {
                val l = i / 255f
                val (fa, fb) = OklabContrastEngine.fitToGamut(l, au * targetC, bu * targetC)
                lut[i] = OklabContrastEngine.oklabToSrgb(l, fa, fb) and 0x00FFFFFF
            }
        }
        return OklabHueLut(lut, baseOkL)
    }

    // -----------------------------------------------------------------------------------------
    // Cached 16x16 ALPHA_8 Coarse Vector Glyph Saliency Prior (safe fallback under JVM stubs)
    // -----------------------------------------------------------------------------------------

    internal class CoarseSaliency16(
        val core: ByteArray, // 256 unsigned [0..255]: 1-pass blurred glyph silhouette
        val env: ByteArray,  // 256 unsigned [0..255]: 3x3 dilated + blurred wide fuzzy envelope
    )

    private const val SALIENCY_CACHE_MAX = 256
    private val saliencyLock = Any()
    private val saliencyCache = object : LinkedHashMap<Char, CoarseSaliency16>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Char, CoarseSaliency16>?): Boolean =
            size > SALIENCY_CACHE_MAX
    }

    private var saliencyRasterUnavailable = false
    private var salBmp: Bitmap? = null
    private var salCanvas: Canvas? = null
    private var salPaint: Paint? = null
    private var salBounds: Rect? = null
    private var salBuf: ByteBuffer? = null
    private val salRaw = IntArray(256)

    private fun getCoarseSaliency16(ch: Char): CoarseSaliency16? {
        if (ch.isWhitespace() || saliencyRasterUnavailable) return null
        synchronized(saliencyLock) {
            saliencyCache[ch]?.let { return it }
            if (saliencyRasterUnavailable) return null
            return try {
                val bmp: Bitmap? = salBmp ?: Bitmap.createBitmap(16, 16, Bitmap.Config.ALPHA_8)?.also { salBmp = it }
                if (bmp == null) {
                    saliencyRasterUnavailable = true
                    return null
                }
                val canvas = salCanvas ?: Canvas(bmp).also { salCanvas = it }
                val paint = salPaint ?: Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = 0xFFFFFFFF.toInt()
                    textSize = 13f
                    typeface = Typeface.DEFAULT
                    textAlign = Paint.Align.LEFT
                }.also { salPaint = it }
                val bounds = salBounds ?: Rect().also { salBounds = it }
                val buf = salBuf ?: ByteBuffer.allocate(256).also { salBuf = it }

                bmp.eraseColor(0)
                val s = ch.toString()
                paint.getTextBounds(s, 0, 1, bounds)
                val bw = bounds.width()
                val bh = bounds.height()
                if (bw <= 0 || bh <= 0) return null
                val ox = (16f - bw) * 0.5f - bounds.left
                val oy = (16f - bh) * 0.5f - bounds.top
                canvas.drawText(s, ox, oy, paint)

                buf.rewind()
                bmp.copyPixelsToBuffer(buf)
                val arr = buf.array()
                var anyNonZero = false
                for (i in 0 until 256) {
                    val v = arr[i].toInt() and 0xFF
                    salRaw[i] = v
                    if (v > 0) anyNonZero = true
                }
                if (!anyNonZero) return null

                val result = buildCoarseSaliencyFromRaw(salRaw)
                saliencyCache[ch] = result
                result
            } catch (_: Throwable) {
                saliencyRasterUnavailable = true
                null
            }
        }
    }

    /**
     * Pure-JVM helper computing `(core16, env16)` from a 16×16 unsigned [0..255] alpha raster.
     */
    internal fun buildCoarseSaliencyFromRaw(raw16: IntArray): CoarseSaliency16 {
        val core = ByteArray(256)
        val dil = IntArray(256)
        val env = ByteArray(256)

        for (y in 0 until 16) {
            val yu = max(0, y - 1) shl 4
            val ym = y shl 4
            val yd = min(15, y + 1) shl 4
            for (x in 0 until 16) {
                val xl = max(0, x - 1)
                val xr = min(15, x + 1)
                val v00 = raw16[yu + xl]; val v01 = raw16[yu + x]; val v02 = raw16[yu + xr]
                val v10 = raw16[ym + xl]; val v11 = raw16[ym + x]; val v12 = raw16[ym + xr]
                val v20 = raw16[yd + xl]; val v21 = raw16[yd + x]; val v22 = raw16[yd + xr]
                val blur = (v00 + v01 + v02 + v10 + (v11 shl 1) + v12 + v20 + v21 + v22) / 10
                core[ym + x] = blur.coerceIn(0, 255).toByte()

                var mx = v00
                if (v01 > mx) mx = v01; if (v02 > mx) mx = v02
                if (v10 > mx) mx = v10; if (v11 > mx) mx = v11; if (v12 > mx) mx = v12
                if (v20 > mx) mx = v20; if (v21 > mx) mx = v21; if (v22 > mx) mx = v22
                dil[ym + x] = mx
            }
        }

        for (y in 0 until 16) {
            val yu = max(0, y - 1) shl 4
            val ym = y shl 4
            val yd = min(15, y + 1) shl 4
            for (x in 0 until 16) {
                val xl = max(0, x - 1)
                val xr = min(15, x + 1)
                val sum = dil[yu + xl] + dil[yu + x] + dil[yu + xr] +
                    dil[ym + xl] + dil[ym + x] + dil[ym + xr] +
                    dil[yd + xl] + dil[yd + x] + dil[yd + xr]
                env[ym + x] = (sum / 9).coerceIn(0, 255).toByte()
            }
        }

        return CoarseSaliency16(core, env)
    }

    // -----------------------------------------------------------------------------------------
    // Pure integer math & layout helpers
    // -----------------------------------------------------------------------------------------

    private inline fun clamp255(v: Int): Int = if (v < 0) 0 else if (v > 255) 255 else v

    private inline fun luma(r: Int, g: Int, b: Int): Int = (r * 77 + g * 151 + b * 28) ushr 8

    private fun modeBin64(hist: IntArray): Int {
        var bestIdx = 0
        var bestVal = -1
        for (i in 0 until 64) {
            var v = hist[i] * 3
            if (i > 0) v += hist[i - 1] * 2
            if (i < 63) v += hist[i + 1] * 2
            if (i > 1) v += hist[i - 2]
            if (i < 62) v += hist[i + 2]
            if (v > bestVal) {
                bestVal = v
                bestIdx = i
            }
        }
        return bestIdx
    }

    private fun hist64Kth(hist: IntArray, kFromStart: Int): Int {
        var acc = 0
        for (i in 0 until 64) {
            acc += hist[i]
            if (acc >= kFromStart) return (i shl 2) + 2
        }
        return 254
    }

    /**
     * O(N) separable sliding-window box blur of radius [r] (constant cost independent of [r]).
     * Enables scale-adaptive Coverage-Space XDoG (`r = 1` for tiny 11px kanji, `r = 2` for standard
     * 24–42px text, `r = 3..4` for large bold manga titles and brush lettering).
     */
    private fun sepBoxR(buf: IntArray, tmp: IntArray, out: IntArray, w: Int, h: Int, r: Int) {
        val k = 2 * r + 1
        for (y in 0 until h) {
            val row = y * w
            var acc = buf[row] * (r + 1)
            for (d in 1..r) acc += buf[row + min(w - 1, d)]
            tmp[row] = acc / k
            for (x in 1 until w) {
                val addIdx = if (x + r < w) x + r else w - 1
                val subIdx = if (x - r - 1 > 0) x - r - 1 else 0
                acc += buf[row + addIdx] - buf[row + subIdx]
                tmp[row + x] = acc / k
            }
        }
        for (x in 0 until w) {
            var acc = tmp[x] * (r + 1)
            for (d in 1..r) acc += tmp[min(h - 1, d) * w + x]
            out[x] = acc / k
            for (y in 1 until h) {
                val addRow = (if (y + r < h) y + r else h - 1) * w
                val subRow = (if (y - r - 1 > 0) y - r - 1 else 0) * w
                acc += tmp[addRow + x] - tmp[subRow + x]
                out[y * w + x] = acc / k
            }
        }
    }

    /**
     * Maps view-local box bounds `(boxLeft, boxTop, boxRight, boxBottom)` into integer crop pixel
     * bounds `[bx0, by0, bx1, by1]` using `floor` on left/top and `ceil` on right/bottom so tight
     * OCR boxes never clip outer glyph strokes.
     */
    internal fun mapBoxToCropBounds(
        boxLeft: Float,
        boxTop: Float,
        boxRight: Float,
        boxBottom: Float,
        winLeft: Int,
        winTop: Int,
        originX: Float,
        originY: Float,
        sx: Float,
        sy: Float,
        bw: Int,
        bh: Int,
    ): IntArray {
        val rawX0 = floor(((boxLeft + winLeft - originX) * sx).toDouble()).toInt()
        val rawY0 = floor(((boxTop + winTop - originY) * sy).toDouble()).toInt()
        val rawX1 = ceil(((boxRight + winLeft - originX) * sx).toDouble()).toInt()
        val rawY1 = ceil(((boxBottom + winTop - originY) * sy).toDouble()).toInt()

        val bx0 = rawX0.coerceIn(0, bw)
        val by0 = rawY0.coerceIn(0, bh)
        val bx1 = rawX1.coerceIn(bx0, bw)
        val by1 = rawY1.coerceIn(by0, bh)
        return intArrayOf(bx0, by0, bx1, by1)
    }

    /**
     * Expands each box in a single OCR line by `pad = clamp(min(W, H) / 8, 2, 5)` px on all 4 sides,
     * clamped to `[0, bw] × [0, bh]` and along the reading axis clamped to the midpoint (or sibling
     * center when slightly overlapping) between adjacent sibling boxes.
     *
     * @param boxes List of `[x0, y0, x1, y1]` integer crop boxes belonging to one OCR line.
     * @return List of `[px0, py0, px1, py1, coreX0, coreY0, coreX1, coreY1]` where `core*` are
     *         relative to `(px0, py0)`.
     */
    internal fun computeSafePaddedBoxes(
        boxes: List<IntArray>,
        bw: Int,
        bh: Int,
        vertical: Boolean,
    ): List<IntArray> {
        val n = boxes.size
        if (n == 0) return emptyList()

        val order = (0 until n).sortedBy { i ->
            val b = boxes[i]
            if (vertical) b[1] + b[3] else b[0] + b[2]
        }
        val prevOf = IntArray(n) { -1 }
        val nextOf = IntArray(n) { -1 }
        for (pos in order.indices) {
            val idx = order[pos]
            if (pos > 0) prevOf[idx] = order[pos - 1]
            if (pos + 1 < n) nextOf[idx] = order[pos + 1]
        }

        val out = ArrayList<IntArray>(n)
        for (i in 0 until n) {
            val b = boxes[i]
            val x0 = b[0]; val y0 = b[1]; val x1 = b[2]; val y1 = b[3]
            val w = x1 - x0
            val h = y1 - y0
            val pad = (min(w, h) / 8).coerceIn(2, 5)
            var px0 = max(0, x0 - pad)
            var py0 = max(0, y0 - pad)
            var px1 = min(bw, x1 + pad)
            var py1 = min(bh, y1 + pad)

            val pIdx = prevOf[i]
            val nIdx = nextOf[i]
            if (!vertical) {
                if (pIdx >= 0) {
                    val pb = boxes[pIdx]
                    px0 = if (pb[2] <= x0) max(px0, (pb[2] + x0) / 2) else max(px0, (pb[0] + pb[2]) / 2)
                }
                if (nIdx >= 0) {
                    val nb = boxes[nIdx]
                    px1 = if (nb[0] >= x1) min(px1, (x1 + nb[0] + 1) / 2) else min(px1, (nb[0] + nb[2]) / 2)
                }
            } else {
                if (pIdx >= 0) {
                    val pb = boxes[pIdx]
                    py0 = if (pb[3] <= y0) max(py0, (pb[3] + y0) / 2) else max(py0, (pb[1] + pb[3]) / 2)
                }
                if (nIdx >= 0) {
                    val nb = boxes[nIdx]
                    py1 = if (nb[1] >= y1) min(py1, (y1 + nb[1] + 1) / 2) else min(py1, (nb[1] + nb[3]) / 2)
                }
            }

            px0 = min(px0, x0); py0 = min(py0, y0)
            px1 = max(px1, x1); py1 = max(py1, y1)
            out.add(intArrayOf(px0, py0, px1, py1, x0 - px0, y0 - py0, x1 - px0, y1 - py0))
        }
        return out
    }

    // -----------------------------------------------------------------------------------------
    // Pass 0: Lightweight Line-Level Style Consensus Probe
    // -----------------------------------------------------------------------------------------

    /**
     * 1D Bright-Sandwich topological guard: returns `true` iff `>= 42%` of inner dark pixels (`< 95`)
     * are sandwiched between bright white glow (`> 190`) on BOTH opposite sides (L&R or U&D) within
     * `1..6px`. Cleanly separates 3-layer black-in-white-glow manga (`重苦しい`: 43–81%, immune to
     * stroke tips grazing box edges) from bold white-on-dark pop/logo glyphs (`ぎゃっ`: 11–38%,
     * `ファイアパンチ`: 1–27%).
     */
    private fun hasBrightSandwichedDark(
        lum: IntArray,
        W: Int,
        x0: Int,
        y0: Int,
        x1: Int,
        y1: Int,
    ): Boolean {
        val cW = x1 - x0
        val cH = y1 - y0
        val ix0 = x0 + cW / 6
        val ix1 = x1 - cW / 6
        val iy0 = y0 + cH / 6
        val iy1 = y1 - cH / 6
        var swDark = 0L
        var totDark = 0L
        for (y in iy0 until iy1) {
            val row = y * W
            for (x in ix0 until ix1) {
                if (lum[row + x] < 95) {
                    totDark++
                    var hl = false
                    for (d in 1..6) {
                        if (x - d >= x0 && lum[row + x - d] > 190) { hl = true; break }
                    }
                    var hr = false
                    if (hl) {
                        for (d in 1..6) {
                            if (x + d < x1 && lum[row + x + d] > 190) { hr = true; break }
                        }
                    }
                    if (hl && hr) {
                        swDark++
                        continue
                    }
                    var hu = false
                    for (d in 1..6) {
                        if (y - d >= y0 && lum[(y - d) * W + x] > 190) { hu = true; break }
                    }
                    var hd = false
                    if (hu) {
                        for (d in 1..6) {
                            if (y + d < y1 && lum[(y + d) * W + x] > 190) { hd = true; break }
                        }
                    }
                    if (hu && hd) swDark++
                }
            }
        }
        return totDark >= 12L && swDark * 100L >= totDark * 42L
    }

    internal fun probeBoxStyle(
        srcFullPixels: IntArray,
        bw: Int,
        bh: Int,
        x0: Int,
        y0: Int,
        W: Int,
        H: Int,
        scratch: ScratchBuffer,
        minContrast: Int = 18,
    ): BoxStyleProbe {
        if (W <= 2 || H <= 2 || x0 < 0 || y0 < 0 || x0 + W > bw || y0 + H > bh) {
            return BoxStyleProbe(valid = false)
        }
        val N = W * H
        scratch.ensureCapacity(N)
        val lum = scratch.lum
        val boxHist = scratch.boxHist; boxHist.fill(0)
        val perimHist = scratch.perimHist; perimHist.fill(0)
        val innerHist = scratch.innerHist; innerHist.fill(0)

        val ix0 = W / 6; val ix1 = W - ix0
        val iy0 = H / 6; val iy1 = H - iy0
        var innerN = 0

        for (y in 0 until H) {
            val srow = (y0 + y) * bw + x0
            val row = y * W
            val isTB = (y == 0 || y == H - 1)
            val inY = (y >= iy0 && y < iy1)
            for (x in 0 until W) {
                val c = srcFullPixels[srow + x]
                val l = (((c ushr 16) and 0xFF) * 77 + ((c ushr 8) and 0xFF) * 151 + (c and 0xFF) * 28) ushr 8
                lum[row + x] = l
                val bi = l ushr 2
                boxHist[bi]++
                if (isTB || x == 0 || x == W - 1) perimHist[bi]++
                if (inY && x >= ix0 && x < ix1) {
                    innerHist[bi]++
                    innerN++
                }
            }
        }
        val activeInner = if (innerN > 0) innerHist else boxHist
        if (innerN == 0) innerN = N

        val perimMode = (modeBin64(perimHist) shl 2) + 2
        val innerMode = (modeBin64(activeInner) shl 2) + 2
        val kBox = max(2, N / 180)
        val kIn = max(2, innerN / 180)
        val boxP1 = hist64Kth(boxHist, kBox)
        val boxP99 = hist64Kth(boxHist, max(1, N - kBox))
        val innerP1 = hist64Kth(activeInner, kIn)
        val innerP99 = hist64Kth(activeInner, max(1, innerN - kIn))
        if (boxP99 - boxP1 < minContrast) return BoxStyleProbe(valid = false)

        var useGlow = false
        var bgAnchor = perimMode
        val cx0 = W / 4; val cx1 = W - cx0
        val cy0 = H / 4; val cy1 = H - cy0

        if (innerP1 < 85 && innerP99 > 195 && innerMode > 185 && W >= 12 && H >= 12) {
            if (perimMode < 105) {
                var cDark = 0L; var cBright = 0L; var rBright = 0L
                val cTot = max(1, (cx1 - cx0) * (cy1 - cy0)).toLong()
                val rTot = max(1, N - cTot.toInt()).toLong()
                for (y in 0 until H) {
                    val row = y * W; val inCY = (y >= cy0 && y < cy1)
                    for (x in 0 until W) {
                        val l = lum[row + x]
                        if (inCY && x >= cx0 && x < cx1) {
                            if (l < 90) cDark++ else if (l > 180) cBright++
                        } else if (l > 180) {
                            rBright++
                        }
                    }
                }
                if (cDark * 100L >= cTot * 10L &&
                    cBright * 100L >= cTot * 20L &&
                    rBright * 100L >= rTot * 22L &&
                    hasBrightSandwichedDark(lum, W, 0, 0, W, H)
                ) {
                    useGlow = true
                    bgAnchor = innerMode
                }
            } else if (perimMode > 185) {
                // Require >= 3 dark corners so a vertical divider bar on 2 same-side corners never votes white-glow!
                val cornersDark =
                    (if (lum[0] < 95) 1 else 0) +
                    (if (lum[W - 1] < 95) 1 else 0) +
                    (if (lum[(H - 1) * W] < 95) 1 else 0) +
                    (if (lum[(H - 1) * W + W - 1] < 95) 1 else 0)
                if (cornersDark >= 3) {
                    useGlow = true
                    bgAnchor = innerMode
                }
            }
        }

        var bgRSum = 0L; var bgGSum = 0L; var bgBSum = 0L; var bgLSum = 0L; var bgCnt = 0
        if (useGlow) {
            for (y in iy0 until iy1) {
                val srow = (y0 + y) * bw + x0; val row = y * W
                for (x in ix0 until ix1) {
                    val l = lum[row + x]
                    if (abs(l - bgAnchor) <= 34) {
                        val c = srcFullPixels[srow + x]
                        bgRSum += (c ushr 16) and 0xFF; bgGSum += (c ushr 8) and 0xFF; bgBSum += c and 0xFF
                        bgLSum += l; bgCnt++
                    }
                }
            }
        } else {
            val botOff = (H - 1) * W
            val topSrc = y0 * bw + x0
            val botSrc = (y0 + H - 1) * bw + x0
            for (x in 0 until W) {
                val lt = lum[x]
                if (abs(lt - bgAnchor) <= 24) {
                    val c = srcFullPixels[topSrc + x]
                    bgRSum += (c ushr 16) and 0xFF; bgGSum += (c ushr 8) and 0xFF; bgBSum += c and 0xFF
                    bgLSum += lt; bgCnt++
                }
                val lb = lum[botOff + x]
                if (abs(lb - bgAnchor) <= 24) {
                    val c = srcFullPixels[botSrc + x]
                    bgRSum += (c ushr 16) and 0xFF; bgGSum += (c ushr 8) and 0xFF; bgBSum += c and 0xFF
                    bgLSum += lb; bgCnt++
                }
            }
            for (y in 1 until H - 1) {
                val row = y * W; val srow = (y0 + y) * bw + x0
                val ll = lum[row]
                if (abs(ll - bgAnchor) <= 24) {
                    val c = srcFullPixels[srow]
                    bgRSum += (c ushr 16) and 0xFF; bgGSum += (c ushr 8) and 0xFF; bgBSum += c and 0xFF
                    bgLSum += ll; bgCnt++
                }
                val lr = lum[row + W - 1]
                if (abs(lr - bgAnchor) <= 24) {
                    val c = srcFullPixels[srow + W - 1]
                    bgRSum += (c ushr 16) and 0xFF; bgGSum += (c ushr 8) and 0xFF; bgBSum += c and 0xFF
                    bgLSum += lr; bgCnt++
                }
            }
        }
        if (bgCnt == 0) return BoxStyleProbe(valid = false)

        val bgR = (bgRSum / bgCnt).toInt(); val bgG = (bgGSum / bgCnt).toInt(); val bgB = (bgBSum / bgCnt).toInt()
        val bgLum = (bgLSum / bgCnt).toInt()
        val p1 = if (useGlow) innerP1 else boxP1
        val p99 = if (useGlow) innerP99 else boxP99
        val lightSpan = p99 - bgLum; val darkSpan = bgLum - p1
        if (max(lightSpan, darkSpan) < minContrast) return BoxStyleProbe(valid = false)

        val isLight = if (useGlow) false else (lightSpan >= darkSpan)
        val span = if (isLight) lightSpan else darkSpan
        val tailT = if (isLight) bgLum + (span * 76) / 100 else bgLum - (span * 76) / 100
        var ir = 0L; var ig = 0L; var ib = 0L; var icnt = 0
        val ys = if (useGlow) iy0 else 0; val ye = if (useGlow) iy1 else H
        val xs = if (useGlow) ix0 else 0; val xe = if (useGlow) ix1 else W
        for (y in ys until ye) {
            val srow = (y0 + y) * bw + x0; val row = y * W
            for (x in xs until xe) {
                val l = lum[row + x]
                if ((isLight && l >= tailT) || (!isLight && l <= tailT)) {
                    val c = srcFullPixels[srow + x]
                    ir += (c ushr 16) and 0xFF; ig += (c ushr 8) and 0xFF; ib += c and 0xFF; icnt++
                }
            }
        }
        if (icnt == 0) return BoxStyleProbe(valid = false)
        val inkR = (ir / icnt).toInt(); val inkG = (ig / icnt).toInt(); val inkB = (ib / icnt).toInt()
        return BoxStyleProbe(true, useGlow, isLight, bgR, bgG, bgB, bgLum, inkR, inkG, inkB, luma(inkR, inkG, inkB))
    }

    internal fun buildLineStylePrior(probes: List<BoxStyleProbe>): LineStylePrior? {
        val valid = probes.filter { it.valid }
        if (valid.size < 2) return null

        val glowVotes = valid.filter { it.useGlow3Layer }
        if (glowVotes.size >= 2 || (glowVotes.isNotEmpty() && glowVotes.size * 100 >= valid.size * 30)) {
            val n = glowVotes.size
            return LineStylePrior(
                useGlow3Layer = true,
                isLightText = false,
                bgR = glowVotes.sumOf { it.bgR } / n,
                bgG = glowVotes.sumOf { it.bgG } / n,
                bgB = glowVotes.sumOf { it.bgB } / n,
                bgLum = glowVotes.sumOf { it.bgLum } / n,
                inkR = glowVotes.sumOf { it.inkR } / n,
                inkG = glowVotes.sumOf { it.inkG } / n,
                inkB = glowVotes.sumOf { it.inkB } / n,
                inkLum = glowVotes.sumOf { it.inkLum } / n,
            )
        }

        val lightVotes = valid.filter { it.isLightText }
        val darkVotes = valid.filter { !it.isLightText }
        val maj = if (lightVotes.size >= darkVotes.size) lightVotes else darkVotes
        if (maj.size * 100 < valid.size * 65) return null

        val sortedBg = maj.map { it.bgLum }.sorted()
        val medBg = sortedBg[sortedBg.size / 2]
        val consistent = maj.filter { abs(it.bgLum - medBg) <= 45 }
        if (consistent.size < 2 || consistent.size * 100 < valid.size * 55) return null

        val n = consistent.size
        return LineStylePrior(
            useGlow3Layer = false,
            isLightText = consistent[0].isLightText,
            bgR = consistent.sumOf { it.bgR } / n,
            bgG = consistent.sumOf { it.bgG } / n,
            bgB = consistent.sumOf { it.bgB } / n,
            bgLum = consistent.sumOf { it.bgLum } / n,
            inkR = consistent.sumOf { it.inkR } / n,
            inkG = consistent.sumOf { it.inkG } / n,
            inkB = consistent.sumOf { it.inkB } / n,
            inkLum = consistent.sumOf { it.inkLum } / n,
        )
    }

    // -----------------------------------------------------------------------------------------
    // Core Per-Box Recoloring (`v7`)
    // -----------------------------------------------------------------------------------------

    /**
     * Processes raw ARGB pixels of a (possibly safely padded) box in-place and writes straight
     * (non-premultiplied) ARGB overlay pixels into [outFullPixels] at `(by0 + y) * bw + (bx0 + x)`
     * using max-alpha overlap.
     *
     * @param coreX0 Original OCR box left offset relative to [bx0] (default `0`).
     * @param coreY0 Original OCR box top offset relative to [by0] (default `0`).
     * @param coreX1 Original OCR box right offset relative to [bx0] (default [W]).
     * @param coreY1 Original OCR box bottom offset relative to [by0] (default [H]).
     * @param linePrior Optional Pass 0 line-level style consensus (corroborated per-box before adoption).
     */
    fun recolorBoxFast(
        srcFullPixels: IntArray,
        outFullPixels: IntArray,
        bw: Int,
        bh: Int,
        bx0: Int,
        by0: Int,
        W: Int,
        H: Int,
        pitchColor: Int,
        scratch: ScratchBuffer,
        minContrast: Int = 18,
        pitchColorLightBg: Int = pitchColor,
        saliencyCore16: ByteArray? = null,
        saliencyEnv16: ByteArray? = null,
        coreX0: Int = 0,
        coreY0: Int = 0,
        coreX1: Int = W,
        coreY1: Int = H,
        linePrior: LineStylePrior? = null,
    ): Boolean {
        if (W <= 2 || H <= 2 || bx0 < 0 || by0 < 0 || bx0 + W > bw || by0 + H > bh) return false

        val cX0 = coreX0.coerceIn(0, W - 1)
        val cY0 = coreY0.coerceIn(0, H - 1)
        val cX1 = coreX1.coerceIn(cX0 + 1, W)
        val cY1 = coreY1.coerceIn(cY0 + 1, H)
        val cW = cX1 - cX0
        val cH = cY1 - cY0
        if (cW <= 2 || cH <= 2) return false
        val cN = cW * cH
        val N = W * H
        val isPadded = cX0 > 0 || cY0 > 0 || cX1 < W || cY1 < H

        scratch.ensureCapacity(N)
        scratch.ensureEdgeCapacity(W, H)

        val lum = scratch.lum
        val cLin = scratch.cov
        val mask = scratch.mask
        val boxHist = scratch.boxHist; boxHist.fill(0)
        val perimHist = scratch.perimHist; perimHist.fill(0)
        val innerHist = scratch.innerHist; innerHist.fill(0)

        val ix0 = cX0 + cW / 6
        val ix1 = cX1 - cW / 6
        val iy0 = cY0 + cH / 6
        val iy1 = cY1 - cH / 6
        var innerN = 0

        // Step 1: Extract full padded luma + histograms strictly on original OCR core box [cX0..cX1, cY0..cY1]
        for (y in 0 until H) {
            val srcRow = (by0 + y) * bw + bx0
            val dstRow = y * W
            val inCoreY = (y >= cY0 && y < cY1)
            val isCoreTB = (y == cY0 || y == cY1 - 1)
            val inInnerY = (y >= iy0 && y < iy1)
            for (x in 0 until W) {
                val c = srcFullPixels[srcRow + x]
                val l = (((c ushr 16) and 0xFF) * 77 + ((c ushr 8) and 0xFF) * 151 + (c and 0xFF) * 28) ushr 8
                lum[dstRow + x] = l
                if (inCoreY && x >= cX0 && x < cX1) {
                    val bidx = l ushr 2
                    boxHist[bidx]++
                    if (isCoreTB || x == cX0 || x == cX1 - 1) perimHist[bidx]++
                    if (inInnerY && x >= ix0 && x < ix1) {
                        innerHist[bidx]++
                        innerN++
                    }
                }
            }
        }

        val activeInnerHist = if (innerN > 0) innerHist else boxHist
        if (innerN == 0) innerN = cN

        val perimMode = (modeBin64(perimHist) shl 2) + 2
        val innerMode = (modeBin64(activeInnerHist) shl 2) + 2

        val kBox = max(2, cN / 180)
        val kIn = max(2, innerN / 180)
        val boxP1 = hist64Kth(boxHist, kBox)
        val boxP99 = hist64Kth(boxHist, max(1, cN - kBox))
        val innerP1 = hist64Kth(activeInnerHist, kIn)
        val innerP99 = hist64Kth(activeInnerHist, max(1, innerN - kIn))

        // Optional coarse 16x16 saliency luminance correlation (aligned to original core box)
        val hasSal = saliencyCore16 != null && saliencyEnv16 != null &&
            saliencyCore16.size >= 256 && saliencyEnv16.size >= 256
        var salMuIn = -1
        var salMuRing = -1
        if (hasSal) {
            val sCore = saliencyCore16!!
            val sEnv = saliencyEnv16!!
            var inNum = 0L; var inDen = 0L
            var ringNum = 0L; var ringDen = 0L
            for (y in cY0 until cY1) {
                val srow = (((y - cY0) * 16) / cH) shl 4
                val row = y * W
                for (x in cX0 until cX1) {
                    val sidx = srow + (((x - cX0) * 16) / cW)
                    val sc = sCore[sidx].toInt() and 0xFF
                    val se = sEnv[sidx].toInt() and 0xFF
                    val l = lum[row + x].toLong()
                    if (sc > 24) { inNum += sc * l; inDen += sc }
                    if (se > sc) { val wr = se - sc; ringNum += wr * l; ringDen += wr }
                }
            }
            if (inDen > 0L) salMuIn = (inNum / inDen).toInt()
            if (ringDen > 0L) salMuRing = (ringNum / ringDen).toInt()
        }

        // Step 2: 3-layer white-glow detector + Pass 0 line-style consensus adoption (with corroboration guard)
        var useGlow3Layer = false
        var hasDarkCorners = false
        var bgAnchor = perimMode
        val cx0 = cX0 + cW / 4
        val cx1 = cX1 - cW / 4
        val cy0 = cY0 + cH / 4
        val cy1 = cY1 - cH / 4

        if (innerP1 < 85 && innerP99 > 195 && innerMode > 185 && cW >= 12 && cH >= 12) {
            if (perimMode < 105) {
                var cDark = 0L; var cBright = 0L; var rBright = 0L
                val cTot = max(1, (cx1 - cx0) * (cy1 - cy0)).toLong()
                val rTot = max(1, cN - cTot.toInt()).toLong()
                for (y in cY0 until cY1) {
                    val row = y * W; val inCY = (y >= cy0 && y < cy1)
                    for (x in cX0 until cX1) {
                        val l = lum[row + x]
                        if (inCY && x >= cx0 && x < cx1) {
                            if (l < 90) cDark++ else if (l > 180) cBright++
                        } else if (l > 180) {
                            rBright++
                        }
                    }
                }
                if (cDark * 100L >= cTot * 10L &&
                    cBright * 100L >= cTot * 20L &&
                    rBright * 100L >= rTot * 22L &&
                    hasBrightSandwichedDark(lum, W, cX0, cY0, cX1, cY1)
                ) {
                    useGlow3Layer = true
                    bgAnchor = innerMode
                }
            } else if (perimMode > 185) {
                val cornersDark =
                    (if (lum[cY0 * W + cX0] < 95) 1 else 0) +
                    (if (lum[cY0 * W + cX1 - 1] < 95) 1 else 0) +
                    (if (lum[(cY1 - 1) * W + cX0] < 95) 1 else 0) +
                    (if (lum[(cY1 - 1) * W + cX1 - 1] < 95) 1 else 0)
                if (cornersDark >= 2) {
                    hasDarkCorners = true
                    if (cornersDark >= 3) useGlow3Layer = true
                }
            }
        }

        var inheritedGlowPrior = false
        var inherited2LayerPrior = false
        if (linePrior != null) {
            if (linePrior.useGlow3Layer && !useGlow3Layer) {
                if (boxP99 >= linePrior.bgLum - 45 && boxP1 <= linePrior.inkLum + 55) {
                    var brightCnt = 0L
                    val glowMinL = linePrior.bgLum - 55
                    for (y in cY0 until cY1) {
                        val row = y * W
                        for (x in cX0 until cX1) {
                            if (lum[row + x] >= glowMinL) brightCnt++
                        }
                    }
                    if (brightCnt * 100L >= cN.toLong() * 18L) {
                        useGlow3Layer = true
                        inheritedGlowPrior = true
                        bgAnchor = linePrior.bgLum
                    }
                }
            } else if (!linePrior.useGlow3Layer && !useGlow3Layer) {
                // Corroborate 2-layer prior ONLY when box matches priorBgLum (protects dark pills like あずまきよひこ!)
                if (abs(perimMode - linePrior.bgLum) <= 45 && abs(innerMode - linePrior.bgLum) <= 55) {
                    val spanDir = if (linePrior.isLightText) boxP99 - linePrior.bgLum else linePrior.bgLum - boxP1
                    if (spanDir >= minContrast) inherited2LayerPrior = true
                }
            }
        }

        // Bimodal tight-box rescue (only when not white-glow)
        if (!useGlow3Layer && abs(innerMode - perimMode) >= 60 && innerN > 0) {
            val pTot = max(1, 2 * (cW + cH - 2)).toLong()
            var pMatch = 0L
            val topRowOff = cY0 * W
            val botRowOff = (cY1 - 1) * W
            for (x in cX0 until cX1) {
                if (abs(lum[topRowOff + x] - innerMode) <= 24) pMatch++
                if (abs(lum[botRowOff + x] - innerMode) <= 24) pMatch++
            }
            for (y in cY0 + 1 until cY1 - 1) {
                val row = y * W
                if (abs(lum[row + cX0] - innerMode) <= 24) pMatch++
                if (abs(lum[row + cX1 - 1] - innerMode) <= 24) pMatch++
            }
            if (pMatch * 100L >= pTot * 32L) {
                var iMatch = 0L
                for (y in iy0 until iy1) {
                    val row = y * W
                    for (x in ix0 until ix1) {
                        if (abs(lum[row + x] - innerMode) <= 24) iMatch++
                    }
                }
                if (iMatch * 100L >= innerN.toLong() * 55L) bgAnchor = innerMode
            }
        }

        // Mode-inlier background RGB & MAD noise (sampled strictly on original core box)
        var bgRSum = 0L; var bgGSum = 0L; var bgBSum = 0L; var bgLSum = 0L; var bgCnt = 0
        if (useGlow3Layer) {
            for (y in cY0 until cY1) {
                val srcRow = (by0 + y) * bw + bx0; val row = y * W
                for (x in cX0 until cX1) {
                    val l = lum[row + x]
                    if (abs(l - bgAnchor) <= 34) {
                        val c = srcFullPixels[srcRow + x]
                        bgRSum += (c ushr 16) and 0xFF; bgGSum += (c ushr 8) and 0xFF; bgBSum += c and 0xFF
                        bgLSum += l; bgCnt++
                    }
                }
            }
        } else {
            val topRowOff = cY0 * W
            val botRowOff = (cY1 - 1) * W
            val topSrcOff = (by0 + cY0) * bw + bx0
            val botSrcOff = (by0 + cY1 - 1) * bw + bx0
            for (x in cX0 until cX1) {
                val lt = lum[topRowOff + x]
                if (abs(lt - bgAnchor) <= 24) {
                    val c = srcFullPixels[topSrcOff + x]
                    bgRSum += (c ushr 16) and 0xFF; bgGSum += (c ushr 8) and 0xFF; bgBSum += c and 0xFF
                    bgLSum += lt; bgCnt++
                }
                val lb = lum[botRowOff + x]
                if (abs(lb - bgAnchor) <= 24) {
                    val c = srcFullPixels[botSrcOff + x]
                    bgRSum += (c ushr 16) and 0xFF; bgGSum += (c ushr 8) and 0xFF; bgBSum += c and 0xFF
                    bgLSum += lb; bgCnt++
                }
            }
            for (y in cY0 + 1 until cY1 - 1) {
                val row = y * W; val srcRow = (by0 + y) * bw + bx0
                val ll = lum[row + cX0]
                if (abs(ll - bgAnchor) <= 24) {
                    val c = srcFullPixels[srcRow + cX0]
                    bgRSum += (c ushr 16) and 0xFF; bgGSum += (c ushr 8) and 0xFF; bgBSum += c and 0xFF
                    bgLSum += ll; bgCnt++
                }
                val lr = lum[row + cX1 - 1]
                if (abs(lr - bgAnchor) <= 24) {
                    val c = srcFullPixels[srcRow + cX1 - 1]
                    bgRSum += (c ushr 16) and 0xFF; bgGSum += (c ushr 8) and 0xFF; bgBSum += c and 0xFF
                    bgLSum += lr; bgCnt++
                }
            }
        }

        val bgR: Int; val bgG: Int; val bgB: Int; val bgLum: Int; val bgNoise: Int
        if (bgCnt == 0) {
            if (inheritedGlowPrior && linePrior != null) {
                bgR = linePrior.bgR; bgG = linePrior.bgG; bgB = linePrior.bgB; bgLum = linePrior.bgLum; bgNoise = 4
            } else {
                return false
            }
        } else {
            bgR = (bgRSum / bgCnt).toInt()
            bgG = (bgGSum / bgCnt).toInt()
            bgB = (bgBSum / bgCnt).toInt()
            bgLum = (bgLSum / bgCnt).toInt()
            var madSum = 0L
            if (useGlow3Layer) {
                for (y in cY0 until cY1) {
                    val row = y * W
                    for (x in cX0 until cX1) {
                        val l = lum[row + x]
                        if (abs(l - bgAnchor) <= 34) madSum += abs(l - bgLum)
                    }
                }
            } else {
                val topRowOff = cY0 * W; val botRowOff = (cY1 - 1) * W
                for (x in cX0 until cX1) {
                    val lt = lum[topRowOff + x]; if (abs(lt - bgAnchor) <= 24) madSum += abs(lt - bgLum)
                    val lb = lum[botRowOff + x]; if (abs(lb - bgAnchor) <= 24) madSum += abs(lb - bgLum)
                }
                for (y in cY0 + 1 until cY1 - 1) {
                    val row = y * W
                    val ll = lum[row + cX0]; if (abs(ll - bgAnchor) <= 24) madSum += abs(ll - bgLum)
                    val lr = lum[row + cX1 - 1]; if (abs(lr - bgAnchor) <= 24) madSum += abs(lr - bgLum)
                }
            }
            bgNoise = (madSum / bgCnt).toInt()
        }

        // Step 2.5 (v7): Per-Component White-Glow Moat Exterior Flood-Fill Masking
        // Floods exterior dark background from the 1px padded perimeter, stopping strictly at the bright
        // white glow moat (lum >= bgLum - 52). Protected per component so touching glyph tips (like 奥) are safe!
        val exteriorMask = scratch.exteriorMask
        exteriorMask.fill(0, 0, N)
        if (useGlow3Layer) {
            val seedThresh = bgLum - 65
            val moatThresh = bgLum - 52
            var coreDarkTotal = 0L
            for (y in cY0 until cY1) {
                val row = y * W
                for (x in cX0 until cX1) {
                    if (lum[row + x] < seedThresh) coreDarkTotal++
                }
            }

            val visMoat = scratch.visited
            visMoat.fill(0, 0, N)
            val seeds = scratch.borderSeeds
            var seedCount = 0
            val botOff = (H - 1) * W
            for (x in 0 until W) {
                if (lum[x] < seedThresh) seeds[seedCount++] = x
                if (lum[botOff + x] < seedThresh) seeds[seedCount++] = botOff + x
            }
            for (y in 1 until H - 1) {
                val row = y * W
                if (lum[row] < seedThresh) seeds[seedCount++] = row
                if (lum[row + W - 1] < seedThresh) seeds[seedCount++] = row + W - 1
            }

            val queue = scratch.bfsQueue
            val sCore = saliencyCore16
            var totalMaskedCoreDark = 0L

            for (si in 0 until seedCount) {
                val seed = seeds[si]
                if (visMoat[seed] != 0.toByte()) continue
                var head = 0; var tail = 0
                queue[tail++] = seed
                visMoat[seed] = 1
                var compCoreDark = 0L
                var compCenterHits = 0L
                var compSalHits = 0L

                while (head < tail) {
                    val cur = queue[head++]
                    val cx = cur % W
                    val cy = cur / W
                    if (cx >= cX0 && cx < cX1 && cy >= cY0 && cy < cY1) {
                        if (lum[cur] < seedThresh) compCoreDark++
                        if (cx >= cx0 && cx < cx1 && cy >= cy0 && cy < cy1) compCenterHits++
                        if (hasSal) {
                            val sidx = (((cy - cY0) * 16) / cH shl 4) + (((cx - cX0) * 16) / cW)
                            if ((sCore!![sidx].toInt() and 0xFF) >= 32) compSalHits++
                        }
                    }
                    if (cx > 0 && visMoat[cur - 1] == 0.toByte() && lum[cur - 1] < moatThresh) {
                        visMoat[cur - 1] = 1; queue[tail++] = cur - 1
                    }
                    if (cx + 1 < W && visMoat[cur + 1] == 0.toByte() && lum[cur + 1] < moatThresh) {
                        visMoat[cur + 1] = 1; queue[tail++] = cur + 1
                    }
                    if (cy > 0 && visMoat[cur - W] == 0.toByte() && lum[cur - W] < moatThresh) {
                        visMoat[cur - W] = 1; queue[tail++] = cur - W
                    }
                    if (cy + 1 < H && visMoat[cur + W] == 0.toByte() && lum[cur + W] < moatThresh) {
                        visMoat[cur + W] = 1; queue[tail++] = cur + W
                    }
                }

                val clen = tail.toLong()
                val remAfter = coreDarkTotal - (totalMaskedCoreDark + compCoreDark)
                val minRem = max(8L, (coreDarkTotal * 5L) / 100L)
                val centerSafe = compCenterHits * 100L < clen * 28L
                val salSafe = !hasSal || (compSalHits * 100L < clen * 20L)
                if ((coreDarkTotal == 0L || remAfter >= minRem) && centerSafe && salSafe) {
                    for (k in 0 until tail) exteriorMask[queue[k]] = 1
                    totalMaskedCoreDark += compCoreDark
                }
            }
        }

        // Step 3: Polarity + optional saliency tie-breaker + area-sanity guard + ink RGB (with isoluminant fallback)
        val p1 = if (useGlow3Layer) innerP1 else boxP1
        val p99 = if (useGlow3Layer) innerP99 else boxP99
        val lightSpan = p99 - bgLum
        val darkSpan = bgLum - p1

        val isLightText: Boolean
        val inkR: Int
        val inkG: Int
        val inkB: Int

        if (max(lightSpan, darkSpan) >= minContrast) {
            var lightDir = when {
                useGlow3Layer -> false
                inherited2LayerPrior && linePrior != null -> linePrior.isLightText
                else -> lightSpan >= darkSpan
            }
            if (!useGlow3Layer && !inherited2LayerPrior) {
                if (hasSal && salMuIn >= 0 && salMuRing >= 0 &&
                    lightSpan >= minContrast && darkSpan >= minContrast
                ) {
                    val salDiff = salMuIn - salMuRing
                    if (salDiff >= 12) lightDir = true
                    else if (salDiff <= -12) lightDir = false
                }
                fun countPastMid(ld: Boolean): Long {
                    val sp = if (ld) lightSpan else darkSpan
                    val mid = if (ld) bgLum + (sp shr 1) else bgLum - (sp shr 1)
                    var cnt = 0L
                    for (y in cY0 until cY1) {
                        val row = y * W
                        for (x in cX0 until cX1) {
                            val l = lum[row + x]
                            if (if (ld) l >= mid else l <= mid) cnt++
                        }
                    }
                    return cnt
                }
                if (countPastMid(lightDir) * 100L > cN.toLong() * 65L) {
                    val oppSpan = if (lightDir) darkSpan else lightSpan
                    if (oppSpan >= minContrast && countPastMid(!lightDir) * 100L < cN.toLong() * 55L) {
                        lightDir = !lightDir
                    }
                }
            }
            isLightText = lightDir

            var inkRSum = 0L; var inkGSum = 0L; var inkBSum = 0L; var inkCnt = 0
            val span = if (isLightText) lightSpan else darkSpan
            val tailThresh = if (isLightText) bgLum + (span * 76) / 100 else bgLum - (span * 76) / 100
            for (y in cY0 until cY1) {
                val srcRow = (by0 + y) * bw + bx0; val row = y * W
                for (x in cX0 until cX1) {
                    if (exteriorMask[row + x] != 0.toByte()) continue
                    val l = lum[row + x]
                    if ((isLightText && l >= tailThresh) || (!isLightText && l <= tailThresh)) {
                        val c = srcFullPixels[srcRow + x]
                        inkRSum += (c ushr 16) and 0xFF; inkGSum += (c ushr 8) and 0xFF; inkBSum += c and 0xFF
                        inkCnt++
                    }
                }
            }
            if (inkCnt == 0) {
                if (linePrior != null && (inheritedGlowPrior || inherited2LayerPrior)) {
                    inkR = linePrior.inkR; inkG = linePrior.inkG; inkB = linePrior.inkB
                } else {
                    return false
                }
            } else {
                inkR = (inkRSum / inkCnt).toInt()
                inkG = (inkGSum / inkCnt).toInt()
                inkB = (inkBSum / inkCnt).toInt()
            }
        } else {
            // Isoluminant colored-ink fallback (sampled on original core box)
            var maxD2 = 0
            for (y in cY0 until cY1) {
                val srcRow = (by0 + y) * bw + bx0
                for (x in cX0 until cX1) {
                    val c = srcFullPixels[srcRow + x]
                    val dr = ((c ushr 16) and 0xFF) - bgR
                    val dg = ((c ushr 8) and 0xFF) - bgG
                    val db = (c and 0xFF) - bgB
                    val d2 = 2 * dr * dr + 4 * dg * dg + 3 * db * db
                    if (d2 > maxD2) maxD2 = d2
                }
            }
            if (maxD2 < 9 * minContrast * minContrast) return false
            val halfD2 = (maxD2.toLong() * 55L / 100L).toInt()
            var inkRSum = 0L; var inkGSum = 0L; var inkBSum = 0L; var inkCnt = 0
            for (y in cY0 until cY1) {
                val srcRow = (by0 + y) * bw + bx0
                for (x in cX0 until cX1) {
                    val c = srcFullPixels[srcRow + x]
                    val r = (c ushr 16) and 0xFF; val g = (c ushr 8) and 0xFF; val b = c and 0xFF
                    val dr = r - bgR; val dg = g - bgG; val db = b - bgB
                    if (2 * dr * dr + 4 * dg * dg + 3 * db * db >= halfD2) {
                        inkRSum += r; inkGSum += g; inkBSum += b; inkCnt++
                    }
                }
            }
            if (inkCnt == 0) return false
            inkR = (inkRSum / inkCnt).toInt(); inkG = (inkGSum / inkCnt).toInt(); inkB = (inkBSum / inkCnt).toInt()
            isLightText = bgLum < 128
        }

        val inkLum = luma(inkR, inkG, inkB)
        val vr = inkR - bgR; val vg = inkG - bgG; val vb = inkB - bgB
        val denom = 2 * vr * vr + 4 * vg * vg + 3 * vb * vb
        if (denom < (9 * minContrast * minContrast) / 2) return false

        // Step 4: Inverse-distance 4-edge local background (sampled along core box perimeter, extrapolated into pad)
        var useLocalBg = false
        val topR = scratch.topR; val topG = scratch.topG; val topB = scratch.topB
        val botR = scratch.botR; val botG = scratch.botG; val botB = scratch.botB
        val lefR = scratch.lefR; val lefG = scratch.lefG; val lefB = scratch.lefB
        val rigR = scratch.rigR; val rigG = scratch.rigG; val rigB = scratch.rigB

        if (!useGlow3Layer && !hasDarkCorners && cW >= 8 && cH >= 8) {
            var pMinL = 255
            var pMaxL = 0
            var nonInkBorder = 0
            val negHalfDenom = -(denom shr 1)

            fun checkBorder(c: Int, dstR: IntArray, dstG: IntArray, dstB: IntArray, idx: Int, insideCore: Boolean) {
                val r = (c ushr 16) and 0xFF; val g = (c ushr 8) and 0xFF; val b = c and 0xFF
                val dr = r - bgR; val dg = g - bgG; val db = b - bgB
                val num = 2 * dr * vr + 4 * dg * vg + 3 * db * vb
                val covEst = if (num > 0) (num * 255) / denom else 0
                if (covEst < 148 && num > negHalfDenom) {
                    dstR[idx] = r; dstG[idx] = g; dstB[idx] = b
                    if (insideCore) {
                        val l = luma(r, g, b)
                        if (l < pMinL) pMinL = l
                        if (l > pMaxL) pMaxL = l
                        nonInkBorder++
                    }
                } else {
                    dstR[idx] = bgR; dstG[idx] = bgG; dstB[idx] = bgB
                }
            }

            val topSrcOff = (by0 + cY0) * bw + bx0
            val botSrcOff = (by0 + cY1 - 1) * bw + bx0
            for (x in 0 until W) {
                val sx = x.coerceIn(cX0, cX1 - 1)
                val inCore = x >= cX0 && x < cX1
                checkBorder(srcFullPixels[topSrcOff + sx], topR, topG, topB, x, inCore)
                checkBorder(srcFullPixels[botSrcOff + sx], botR, botG, botB, x, inCore)
            }
            for (y in 0 until H) {
                val sy = y.coerceIn(cY0, cY1 - 1)
                val inCore = y >= cY0 && y < cY1
                val srow = (by0 + sy) * bw + bx0
                checkBorder(srcFullPixels[srow + cX0], lefR, lefG, lefB, y, inCore)
                checkBorder(srcFullPixels[srow + cX1 - 1], rigR, rigG, rigB, y, inCore)
            }
            if (pMaxL - pMinL >= 16 && nonInkBorder >= (cW + cH)) {
                useLocalBg = true
            }
        }

        // Step 5: Unblurred weighted-RGB linear coverage + off-axis chroma guard + Coverage-Space XDoG
        val tLo = (14 + bgNoise * 2 + if (useLocalBg) 16 else 0).coerceIn(14, 74)
        val tHi = 236
        val spanT = tHi - tLo
        val quarterDenom = denom shr 2

        for (y in 0 until H) {
            val srcRow = (by0 + y) * bw + bx0
            val row = y * W
            val dyT = max(0, y - cY0)
            val dyB = max(0, cY1 - 1 - y)
            val wT = 65536 / (dyT + 2)
            val wB = 65536 / (dyB + 2)
            for (x in 0 until W) {
                if (exteriorMask[row + x] != 0.toByte()) {
                    cLin[row + x] = 0
                    continue
                }
                val c = srcFullPixels[srcRow + x]
                val sr = (c ushr 16) and 0xFF; val sg = (c ushr 8) and 0xFF; val sb = c and 0xFF

                var cov: Int
                val curBgR: Int; val curBgG: Int; val curBgB: Int
                val curVr: Int; val curVg: Int; val curVb: Int; val curDen: Int

                if (useLocalBg) {
                    val dxL = max(0, x - cX0); val dxR = max(0, cX1 - 1 - x)
                    val wL = 65536 / (dxL + 2); val wR = 65536 / (dxR + 2)
                    val wSum = wT + wB + wL + wR
                    val lbgR = (topR[x] * wT + botR[x] * wB + lefR[y] * wL + rigR[y] * wR) / wSum
                    val lbgG = (topG[x] * wT + botG[x] * wB + lefG[y] * wL + rigG[y] * wR) / wSum
                    val lbgB = (topB[x] * wT + botB[x] * wB + lefB[y] * wL + rigB[y] * wR) / wSum
                    val lvr = inkR - lbgR; val lvg = inkG - lbgG; val lvb = inkB - lbgB
                    val ldenom = 2 * lvr * lvr + 4 * lvg * lvg + 3 * lvb * lvb
                    curBgR = lbgR; curBgG = lbgG; curBgB = lbgB
                    if (ldenom >= quarterDenom) {
                        val num = 2 * (sr - lbgR) * lvr + 4 * (sg - lbgG) * lvg + 3 * (sb - lbgB) * lvb
                        cov = if (num <= 0) 0 else min(255, (num * 255) / ldenom)
                        curVr = lvr; curVg = lvg; curVb = lvb; curDen = ldenom
                    } else {
                        cov = 0; curVr = vr; curVg = vg; curVb = vb; curDen = denom
                    }
                } else {
                    val num = 2 * (sr - bgR) * vr + 4 * (sg - bgG) * vg + 3 * (sb - bgB) * vb
                    cov = if (num <= 0) 0 else min(255, (num * 255) / denom)
                    curBgR = bgR; curBgG = bgG; curBgB = bgB
                    curVr = vr; curVg = vg; curVb = vb; curDen = denom
                }

                if (cov in 1..234 && (bgNoise > 2 || useLocalBg)) {
                    val er = sr - (curBgR + ((curVr * cov) shr 8))
                    val eg = sg - (curBgG + ((curVg * cov) shr 8))
                    val eb = sb - (curBgB + ((curVb * cov) shr 8))
                    val err2 = 2 * er * er + 4 * eg * eg + 3 * eb * eb
                    val errLimit = curDen shr 4
                    if (errLimit > 0 && err2 > errLimit) {
                        cov = ((cov.toLong() * errLimit.toLong()) / err2.toLong()).toInt()
                    }
                }

                cLin[row + x] = when {
                    cov <= tLo -> 0
                    cov >= tHi -> 255
                    else -> ((cov - tLo) * 255) / spanT
                }
            }
        }

        // Mild O(N) scale-adaptive integer Coverage-Space XDoG (p = 90/256 ≈ 0.35; arithmetic `shr 8`)
        if (W >= 8 && H >= 8) {
            val dogRadius = (min(cW, cH) / 14).coerceIn(1, 4)
            val blurOut = scratch.blurOut
            sepBoxR(cLin, scratch.blurTmp, blurOut, W, H, dogRadius)
            for (i in 0 until N) {
                val c = cLin[i]
                if (c > 0) cLin[i] = clamp255(c + (((c - blurOut[i]) * 90) shr 8))
            }
        }

        // Step 6A (v7): 8-Connected Core-Anchored Stroke Continuation!
        // Preserves padding pixels ONLY if 8-connected to at least one ink pixel inside [cX0..cX1, cY0..cY1].
        if (isPadded) {
            val anchored = scratch.anchored
            anchored.fill(0, 0, N)
            val queue = scratch.bfsQueue
            var head = 0; var tail = 0
            for (y in cY0 until cY1) {
                val row = y * W
                for (x in cX0 until cX1) {
                    val idx = row + x
                    if (cLin[idx] > 0) {
                        anchored[idx] = 1
                        queue[tail++] = idx
                    }
                }
            }
            while (head < tail) {
                val cur = queue[head++]
                val cx = cur % W; val cy = cur / W
                val yLo = max(0, cy - 1); val yHi = min(H - 1, cy + 1)
                val xLo = max(0, cx - 1); val xHi = min(W - 1, cx + 1)
                for (ny in yLo..yHi) {
                    val nrow = ny * W
                    for (nx in xLo..xHi) {
                        val ni = nrow + nx
                        if (anchored[ni] == 0.toByte() && cLin[ni] > 0) {
                            anchored[ni] = 1
                            queue[tail++] = ni
                        }
                    }
                }
            }
            for (i in 0 until N) {
                if (cLin[i] > 0 && anchored[i] == 0.toByte()) cLin[i] = 0
            }
        }

        // Step 6B: Center-Protected Outer-Border Component Pruning + Zero-Core-Saliency Rule (v7)
        val runBorderPrune = useGlow3Layer || hasDarkCorners || hasSal || (isLightText && cW >= 14)
        if (runBorderPrune) {
            val visited = scratch.visited
            visited.fill(0, 0, N)
            val seeds = scratch.borderSeeds
            var seedCount = 0
            val margin = if (hasSal) 3 else 1
            for (y in 0 until H) {
                val row = y * W
                val onYMargin = y < cY0 + margin || y >= cY1 - margin
                for (x in 0 until W) {
                    if (cLin[row + x] > 0 && (onYMargin || x < cX0 + margin || x >= cX1 - margin)) {
                        seeds[seedCount++] = row + x
                    }
                }
            }

            val mx0 = cX0 + max(2, cW / 6)
            val mx1 = cX1 - max(2, cW / 6)
            val queue = scratch.bfsQueue
            val sCore = saliencyCore16
            val sEnv = saliencyEnv16

            for (si in 0 until seedCount) {
                val seed = seeds[si]
                if (visited[seed] != 0.toByte() || cLin[seed] == 0) continue

                var head = 0; var tail = 0
                queue[tail++] = seed
                visited[seed] = 1

                var borderHits = 0L; var centerHits = 0L; var innerXHits = 0L
                var salSum = 0L; var coreHits = 0L

                while (head < tail) {
                    val cur = queue[head++]
                    val cx = cur % W; val cy = cur / W
                    if (cx <= cX0 || cx >= cX1 - 1 || cy <= cY0 || cy >= cY1 - 1) borderHits++
                    if (cx >= cx0 && cx < cx1 && cy >= cy0 && cy < cy1) centerHits++
                    if (cx >= mx0 && cx < mx1) innerXHits++
                    if (hasSal) {
                        val scx = (((cx - cX0) * 16) / cW).coerceIn(0, 15)
                        val scy = (((cy - cY0) * 16) / cH).coerceIn(0, 15)
                        val sidx = (scy shl 4) + scx
                        salSum += (sEnv!![sidx].toInt() and 0xFF)
                        if ((sCore!![sidx].toInt() and 0xFF) >= 32) coreHits++
                    }
                    if (cx > 0 && visited[cur - 1] == 0.toByte() && cLin[cur - 1] > 0) {
                        visited[cur - 1] = 1; queue[tail++] = cur - 1
                    }
                    if (cx + 1 < W && visited[cur + 1] == 0.toByte() && cLin[cur + 1] > 0) {
                        visited[cur + 1] = 1; queue[tail++] = cur + 1
                    }
                    if (cy > 0 && visited[cur - W] == 0.toByte() && cLin[cur - W] > 0) {
                        visited[cur - W] = 1; queue[tail++] = cur - W
                    }
                    if (cy + 1 < H && visited[cur + W] == 0.toByte() && cLin[cur + W] > 0) {
                        visited[cur + W] = 1; queue[tail++] = cur + W
                    }
                }

                val compLen = tail.toLong()
                var prune = when {
                    (useGlow3Layer || hasDarkCorners) && borderHits > 0L &&
                        centerHits * 100L < compLen * 22L && borderHits * 100L >= compLen * 12L -> true
                    isLightText && borderHits > 0L && innerXHits == 0L && centerHits == 0L -> true
                    else -> false
                }
                if (!prune && hasSal) {
                    // Rule D (zero-core-saliency border prune, guarded by border/center ratio so rotated radicals like 幻 stay intact!)
                    if (borderHits * 100L >= compLen * 8L &&
                        centerHits * 100L < compLen * 25L &&
                        coreHits * 100L < compLen * 4L
                    ) {
                        prune = true
                    } else if (coreHits * 100L < compLen * 8L &&
                        (salSum / compLen) < 30L &&
                        centerHits * 100L < compLen * 15L
                    ) {
                        prune = true
                    }
                }
                if (prune) {
                    for (k in 0 until tail) cLin[queue[k]] = 0
                }
            }
        }

        // Sync mask buffer for diagnostics / backwards-compatible ScratchBuffer contract
        for (i in 0 until N) mask[i] = cLin[i].toByte()

        // Step 7: Core-support + 2-sided thin-ridge gate + O(1) Oklab Hue Shift + Exact Minimal-Alpha SRC_OVER
        val basePitch = if (isLightText) pitchColor else pitchColorLightBg
        val hueLut = getOklabHueLut(basePitch)
        val rgbLut = hueLut.rgbLut

        val okLMin = ((hueLut.baseOkL * 218) ushr 8).coerceIn(122, 150)
        val okLMax = if (isLightText && bgLum >= 95) 217 else 206
        val okBg = LUMA_TO_OKL[bgLum]

        val bgChroma = max(bgR, max(bgG, bgB)) - min(bgR, min(bgG, bgB))
        val inkChroma = max(inkR, max(inkG, inkB)) - min(inkR, min(inkG, inkB))
        val cleanNeutral = bgNoise <= 2 && bgChroma <= 18 && inkChroma <= 24 && !useLocalBg
        val coreThresh = if (useLocalBg) 144 else 128

        val inkRDelta = inkR - inkLum
        val inkGDelta = inkG - inkLum
        val inkBDelta = inkB - inkLum

        var recoloredCount = 0

        for (y in 0 until H) {
            val row = y * W
            val rowU = if (y > 0) (y - 1) * W else row
            val rowD = if (y + 1 < H) (y + 1) * W else row
            val rowU2 = if (y > 1) (y - 2) * W else rowU
            val rowD2 = if (y + 2 < H) (y + 2) * W else rowD
            val srcRow = (by0 + y) * bw + bx0

            for (x in 0 until W) {
                val c = cLin[row + x]
                if (c == 0) continue

                if (c < coreThresh) {
                    val xl = if (x > 0) x - 1 else x
                    val xr = if (x + 1 < W) x + 1 else x
                    var nbMax = cLin[rowU + xl]
                    var v = cLin[rowU + x]; if (v > nbMax) nbMax = v
                    v = cLin[rowU + xr]; if (v > nbMax) nbMax = v
                    v = cLin[row + xl]; if (v > nbMax) nbMax = v
                    v = cLin[row + xr]; if (v > nbMax) nbMax = v
                    v = cLin[rowD + xl]; if (v > nbMax) nbMax = v
                    v = cLin[rowD + x]; if (v > nbMax) nbMax = v
                    v = cLin[rowD + xr]; if (v > nbMax) nbMax = v

                    if (nbMax < coreThresh) {
                        val xl2 = if (x > 1) x - 2 else xl
                        val xr2 = if (x + 2 < W) x + 2 else xr
                        val flankV = max(cLin[rowU2 + x], cLin[rowD2 + x])
                        val flankH = max(cLin[row + xl2], cLin[row + xr2])
                        val flankD1 = max(cLin[rowU2 + xl2], cLin[rowD2 + xr2])
                        val flankD2 = max(cLin[rowU2 + xr2], cLin[rowD2 + xl2])
                        val bestFlank = min(min(flankV, flankH), min(flankD1, flankD2))
                        if (c - bestFlank < 48) continue
                    }
                }

                val srcC = srcFullPixels[srcRow + x]
                val sr = (srcC ushr 16) and 0xFF
                val sg = (srcC ushr 8) and 0xFF
                val sb = srcC and 0xFF
                val sl = lum[row + x]

                val okLs = LUMA_TO_OKL[sl]
                var clampedL = okLs.coerceIn(okLMin, okLMax)
                if (!isLightText && clampedL > okBg - 55) {
                    clampedL = max(85, okBg - 55)
                } else if (isLightText && clampedL < okBg + 52) {
                    clampedL = min(226, okBg + 52)
                }
                val okLt = clamp255(okLs + (c * (clampedL - okLs)) / 255)
                val pitchRgb = rgbLut[okLt]
                val prL = (pitchRgb ushr 16) and 0xFF
                val pgL = (pitchRgb ushr 8) and 0xFF
                val pbL = pitchRgb and 0xFF

                val baseR: Int; val baseG: Int; val baseB: Int
                if (cleanNeutral && (max(sr, max(sg, sb)) - min(sr, min(sg, sb)) > 12)) {
                    baseR = sl; baseG = sl; baseB = sl
                } else {
                    baseR = clamp255(sr - (c * inkRDelta) / 255)
                    baseG = clamp255(sg - (c * inkGDelta) / 255)
                    baseB = clamp255(sb - (c * inkBDelta) / 255)
                }

                val invC = 255 - c
                val tr = (baseR * invC + prL * c + 127) / 255
                val tg = (baseG * invC + pgL * c + 127) / 255
                val tb = (baseB * invC + pbL * c + 127) / 255

                val dr = tr - sr; val dg = tg - sg; val db = tb - sb
                if (dr == 0 && dg == 0 && db == 0) continue

                var aReq = c
                if (dr > 0) {
                    val hr = 255 - sr
                    val a = if (hr <= dr) 255 else (dr * 255 + hr - 1) / hr
                    if (a > aReq) aReq = a
                } else if (dr < 0) {
                    val adr = -dr
                    val a = if (sr <= adr) 255 else (adr * 255 + sr - 1) / sr
                    if (a > aReq) aReq = a
                }
                if (dg > 0) {
                    val hr = 255 - sg
                    val a = if (hr <= dg) 255 else (dg * 255 + hr - 1) / hr
                    if (a > aReq) aReq = a
                } else if (dg < 0) {
                    val adg = -dg
                    val a = if (sg <= adg) 255 else (adg * 255 + sg - 1) / sg
                    if (a > aReq) aReq = a
                }
                if (db > 0) {
                    val hr = 255 - sb
                    val a = if (hr <= db) 255 else (db * 255 + hr - 1) / hr
                    if (a > aReq) aReq = a
                } else if (db < 0) {
                    val adb = -db
                    val a = if (sb <= adb) 255 else (adb * 255 + sb - 1) / sb
                    if (a > aReq) aReq = a
                }

                if (aReq <= 0) continue
                if (aReq > 255) aReq = 255

                val orR = clamp255(sr + (dr * 255) / aReq)
                val orG = clamp255(sg + (dg * 255) / aReq)
                val orB = clamp255(sb + (db * 255) / aReq)

                val outIdx = srcRow + x
                val existingA = (outFullPixels[outIdx] ushr 24) and 0xFF
                if (aReq > existingA) {
                    outFullPixels[outIdx] = (aReq shl 24) or (orR shl 16) or (orG shl 8) or orB
                    recoloredCount++
                }
            }
        }

        return recoloredCount > 0
    }

    // -----------------------------------------------------------------------------------------
    // Overlay Bitmap Generation (Pass 0 Line Consensus + Safe Padded Boxes)
    // -----------------------------------------------------------------------------------------

    internal class PendingBox(
        val bounds: IntArray, // [bx0, by0, bx1, by1]
        val colorDarkBg: Int,
        val colorLightBg: Int,
        val charLabel: Char?,
        val vertical: Boolean,
    )

    internal class PreparedLineGroup(
        val boxes: List<PendingBox>,
        val rawBounds: List<IntArray>,
        val paddedBounds: List<IntArray>,
    )

    /**
     * Computes the tight union bounding rect `[uX0, uY0, uX1, uY1]` covering all raw and padded
     * boxes across [preparedGroups], clamped to `[0, bw] × [0, bh]`. Returns `null` if empty.
     */
    internal fun computeTightUnionBounds(
        preparedGroups: List<PreparedLineGroup>,
        bw: Int,
        bh: Int,
    ): IntArray? {
        var uX0 = Int.MAX_VALUE
        var uY0 = Int.MAX_VALUE
        var uX1 = Int.MIN_VALUE
        var uY1 = Int.MIN_VALUE
        for (pg in preparedGroups) {
            for (b in pg.rawBounds) {
                if (b[2] - b[0] <= 2 || b[3] - b[1] <= 2) continue
                if (b[0] < uX0) uX0 = b[0]
                if (b[1] < uY0) uY0 = b[1]
                if (b[2] > uX1) uX1 = b[2]
                if (b[3] > uY1) uY1 = b[3]
            }
            for (p in pg.paddedBounds) {
                if (p[2] - p[0] <= 2 || p[3] - p[1] <= 2) continue
                if (p[0] < uX0) uX0 = p[0]
                if (p[1] < uY0) uY0 = p[1]
                if (p[2] > uX1) uX1 = p[2]
                if (p[3] > uY1) uY1 = p[3]
            }
        }
        if (uX0 == Int.MAX_VALUE) return null
        val x0 = uX0.coerceIn(0, bw)
        val y0 = uY0.coerceIn(0, bh)
        val x1 = uX1.coerceIn(x0, bw)
        val y1 = uY1.coerceIn(y0, bh)
        if (x1 - x0 <= 2 || y1 - y0 <= 2) return null
        return intArrayOf(x0, y0, x1, y1)
    }

    /**
     * Pure-JVM pipeline executing Pass 0 line consensus + per-box [recolorBoxFast] strictly inside
     * the tight union sub-region `[uX0, uY0, uX0 + uW, uY0 + uH]` of the source crop.
     */
    internal fun recolorPreparedLineGroups(
        srcSub: IntArray,
        outSub: IntArray,
        uX0: Int,
        uY0: Int,
        uW: Int,
        uH: Int,
        preparedGroups: List<PreparedLineGroup>,
        scratch: ScratchBuffer,
        saliencyLookup: (Char) -> CoarseSaliency16? = ::getCoarseSaliency16,
    ): Boolean {
        var hasDrawnAny = false
        for (pg in preparedGroups) {
            val group = pg.boxes
            if (group.isEmpty()) continue
            val rawBounds = pg.rawBounds
            val padded = pg.paddedBounds

            // Pass 0: Lightweight line-level style consensus probe
            val probes = ArrayList<BoxStyleProbe>(group.size)
            for (b in rawBounds) {
                probes.add(
                    probeBoxStyle(
                        srcFullPixels = srcSub,
                        bw = uW,
                        bh = uH,
                        x0 = b[0] - uX0,
                        y0 = b[1] - uY0,
                        W = b[2] - b[0],
                        H = b[3] - b[1],
                        scratch = scratch,
                    ),
                )
            }
            val linePrior = buildLineStylePrior(probes)

            for (i in group.indices) {
                val entry = group[i]
                val p = padded[i]
                val px0 = p[0]; val py0 = p[1]
                val pW = p[2] - px0; val pH = p[3] - py0
                if (pW <= 2 || pH <= 2) continue

                val sal = entry.charLabel?.let(saliencyLookup)
                val recolored = recolorBoxFast(
                    srcFullPixels = srcSub,
                    outFullPixels = outSub,
                    bw = uW,
                    bh = uH,
                    bx0 = px0 - uX0,
                    by0 = py0 - uY0,
                    W = pW,
                    H = pH,
                    pitchColor = entry.colorDarkBg,
                    scratch = scratch,
                    pitchColorLightBg = entry.colorLightBg,
                    saliencyCore16 = sal?.core,
                    saliencyEnv16 = sal?.env,
                    coreX0 = p[4],
                    coreY0 = p[5],
                    coreX1 = p[6],
                    coreY1 = p[7],
                    linePrior = linePrior,
                )
                if (recolored) hasDrawnAny = true
            }
        }
        return hasDrawnAny
    }

    /**
     * Generates a transparent overlay Bitmap of size `(bw x bh)` where words with known pitch accents
     * are recolored in-place using exact float crop origins, Pass 0 line-level style consensus, and
     * safe sibling-clamped padded boxes with 8-connected stroke continuation.
     */
    fun generateOverlay(
        cropBitmap: Bitmap,
        words: List<OverlayWord>,
        cropOriginX: Float,
        cropOriginY: Float,
        cropScaleX: Float,
        cropScaleY: Float,
        windowScreenLeft: Int,
        windowScreenTop: Int,
    ): Bitmap? {
        if (cropBitmap.isRecycled || words.isEmpty()) return null

        val bw = cropBitmap.width
        val bh = cropBitmap.height
        if (bw <= 4 || bh <= 4) return null

        // Group mapped crop boxes by OCR lineIndex BEFORE touching any bitmap pixels
        val lineGroups = LinkedHashMap<Int, MutableList<PendingBox>>()
        for (ow in words) {
            if (!ow.word.isLookupable || ow.word.pitchAccents.isEmpty()) continue
            val pattern = Hatsuon.info(
                ow.word.reading.ifEmpty { ow.word.surface },
                ow.word.pitchAccents.first(),
            ).pattern
            if (pattern == Hatsuon.Pattern.UNKNOWN) continue

            val colorDarkBg = RubyAligner.pitchColor(pattern, dark = true)
            val colorLightBg = RubyAligner.pitchColor(pattern, dark = false)

            val useCharBoxes = ow.charBoxes.isNotEmpty()
            val boxesToProcess = if (useCharBoxes) ow.charBoxes else ow.boxes
            val surface = ow.word.surface
            val hasPerCharLabels = useCharBoxes && boxesToProcess.size == surface.length
            val group = lineGroups.getOrPut(ow.lineIndex) { ArrayList() }

            for (idx in boxesToProcess.indices) {
                val box = boxesToProcess[idx]
                val bounds = mapBoxToCropBounds(
                    boxLeft = box.left,
                    boxTop = box.top,
                    boxRight = box.right,
                    boxBottom = box.bottom,
                    winLeft = windowScreenLeft,
                    winTop = windowScreenTop,
                    originX = cropOriginX,
                    originY = cropOriginY,
                    sx = cropScaleX,
                    sy = cropScaleY,
                    bw = bw,
                    bh = bh,
                )
                if (bounds[2] - bounds[0] <= 2 || bounds[3] - bounds[1] <= 2) continue
                group.add(
                    PendingBox(
                        bounds = bounds,
                        colorDarkBg = colorDarkBg,
                        colorLightBg = colorLightBg,
                        charLabel = if (hasPerCharLabels) surface[idx] else null,
                        vertical = ow.vertical,
                    ),
                )
            }
        }
        if (lineGroups.isEmpty()) return null

        // Precompute sibling-clamped padded boxes and tight union rect [uX0, uY0, uX1, uY1]
        val preparedGroups = ArrayList<PreparedLineGroup>(lineGroups.size)
        for (group in lineGroups.values) {
            if (group.isEmpty()) continue
            val vertical = group.any { it.vertical }
            val rawBounds = group.map { it.bounds }
            val padded = computeSafePaddedBoxes(rawBounds, bw, bh, vertical)
            preparedGroups.add(PreparedLineGroup(group, rawBounds, padded))
        }
        val union = computeTightUnionBounds(preparedGroups, bw, bh) ?: return null
        val uX0 = union[0]
        val uY0 = union[1]
        val uW = union[2] - uX0
        val uH = union[3] - uY0

        // Copy and allocate ONLY the tight union sub-region (uW × uH)
        val srcSub = IntArray(uW * uH)
        cropBitmap.getPixels(srcSub, 0, uW, uX0, uY0, uW, uH)
        val outSub = IntArray(uW * uH) // 0x00000000 (transparent)

        val scratch = threadScratch.get() ?: ScratchBuffer()
        val hasDrawnAny = recolorPreparedLineGroups(
            srcSub = srcSub,
            outSub = outSub,
            uX0 = uX0,
            uY0 = uY0,
            uW = uW,
            uH = uH,
            preparedGroups = preparedGroups,
            scratch = scratch,
        )
        if (!hasDrawnAny) return null

        // Preserve (bw × bh) overlayBmp dimensions for 0.0px alignment while blitting only dirty union rows
        val overlayBmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        overlayBmp.setPixels(outSub, 0, uW, uX0, uY0, uW, uH)
        return overlayBmp
    }

    /** Backwards-compatible overload accepting integer crop origins. */
    fun generateOverlay(
        cropBitmap: Bitmap,
        words: List<OverlayWord>,
        cropOriginX: Int,
        cropOriginY: Int,
        cropScaleX: Float,
        cropScaleY: Float,
        windowScreenLeft: Int,
        windowScreenTop: Int,
    ): Bitmap? = generateOverlay(
        cropBitmap = cropBitmap,
        words = words,
        cropOriginX = cropOriginX.toFloat(),
        cropOriginY = cropOriginY.toFloat(),
        cropScaleX = cropScaleX,
        cropScaleY = cropScaleY,
        windowScreenLeft = windowScreenLeft,
        windowScreenTop = windowScreenTop,
    )

    /** Legacy `Pair`/`Rect` overload preserved for backwards compatibility. */
    fun generateOverlay(
        cropBmp: Bitmap,
        words: List<OverlayWord>,
        cropOrigin: Pair<Int, Int>,
        cropViewRect: Rect,
        scale: Pair<Float, Float>,
    ): Bitmap? = generateOverlay(
        cropBitmap = cropBmp,
        words = words,
        cropOriginX = cropOrigin.first.toFloat(),
        cropOriginY = cropOrigin.second.toFloat(),
        cropScaleX = scale.first,
        cropScaleY = scale.second,
        windowScreenLeft = cropViewRect.left,
        windowScreenTop = cropViewRect.top,
    )
}
