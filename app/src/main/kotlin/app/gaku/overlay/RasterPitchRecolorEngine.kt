package app.gaku.overlay

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import app.gaku.cards.Hatsuon
import kotlin.math.min

/**
 * Ultra-fast pure raster text pitch accent recoloring engine.
 *
 * Operates directly on the raw raster pixels captured from the screen (e.g. from the game or visual novel).
 * Segments the glyphs from background in each detected word/character bounding box, applies a morphological
 * erosion (glyph shrink) to preserve the original raster outer boundary, and recolors the eroded interior
 * with the NHK pitch accent category color.
 *
 * Performance optimizations:
 * - Single full-frame bitmap read (getPixels) and write (setPixels), eliminating repetitive JNI transitions.
 * - Fast bitwise integer luminance ((r * 77 + g * 151 + b * 28) ushr 8) with zero divisions.
 * - Reusable flat primitive scratch buffers with zero object allocations in the inner loop.
 * - Non-blocking asynchronous execution off the UI and OCR threads.
 *
 * Visual Guarantees:
 * - 100% font match: Never renders Android system font glyphs (no canvas.drawText).
 * - Outline preservation: The outer 1-2 pixels of each character stroke remain untouched (transparent in the
 *   overlay so the underlying original pixels show through), acting as a natural outline that preserves local
 *   contrast against the game background without inflating stroke thickness.
 */
object RasterPitchRecolorEngine {

    // Thread-local scratch buffers to avoid allocations per scan frame
    class ScratchBuffer {
        var lum = IntArray(4096)
        var mask = ByteArray(4096)

        fun ensureCapacity(needed: Int) {
            if (lum.size < needed) {
                var newCap = lum.size
                while (newCap < needed) newCap *= 2
                lum = IntArray(newCap)
                mask = ByteArray(newCap)
            }
        }
    }

    private val threadScratch = object : ThreadLocal<ScratchBuffer>() {
        override fun initialValue() = ScratchBuffer()
    }

    /**
     * Processes raw ARGB pixels of a box in-place.
     * Writes recolored interior pixels into [outFullPixels] at (by0 + y) * bw + (bx0 + x).
     * Returns true if any pixels were recolored.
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
    ): Boolean {
        val N = W * H
        scratch.ensureCapacity(N)
        val lum = scratch.lum
        val mask = scratch.mask

        var minL = 255
        var maxL = 0

        // Step 1: Extract box luminance using ITU-R BT.601 integer approximation
        for (y in 0 until H) {
            val srcRow = (by0 + y) * bw + bx0
            val dstRow = y * W
            for (x in 0 until W) {
                val c = srcFullPixels[srcRow + x]
                val r = (c ushr 16) and 0xFF
                val g = (c ushr 8) and 0xFF
                val b = c and 0xFF
                val l = (r * 77 + g * 151 + b * 28) ushr 8
                lum[dstRow + x] = l
                if (l < minL) minL = l
                if (l > maxL) maxL = l
            }
        }

        if (maxL - minL < minContrast) return false

        // Step 2: Sample perimeter pixels to establish background reference luminance
        var borderSum = 0
        val bottomRow = (H - 1) * W
        for (x in 0 until W) {
            borderSum += lum[x] + lum[bottomRow + x]
        }
        val rightCol = W - 1
        for (y in 1 until H - 1) {
            borderSum += lum[y * W] + lum[y * W + rightCol]
        }
        val perimeterCount = 2 * (W + H - 2)
        val bgLum = if (perimeterCount > 0) borderSum / perimeterCount else 128

        // Step 3: Determine contrast polarity (light-on-dark vs dark-on-light)
        val isLightText = (maxL - bgLum) >= (bgLum - minL)
        val thresh = if (isLightText) {
            bgLum + ((maxL - bgLum) * 38 ushr 7) // ~0.30 threshold above background
        } else {
            bgLum - ((bgLum - minL) * 38 ushr 7)
        }

        // Step 4: Binary glyph segmentation
        if (isLightText) {
            for (i in 0 until N) mask[i] = if (lum[i] >= thresh) 1.toByte() else 0.toByte()
        } else {
            for (i in 0 until N) mask[i] = if (lum[i] <= thresh) 1.toByte() else 0.toByte()
        }

        // Step 5: Morphological erosion (glyph shrink) & recoloring directly into outFullPixels
        val pR = (pitchColor ushr 16) and 0xFF
        val pG = (pitchColor ushr 8) and 0xFF
        val pB = pitchColor and 0xFF
        val checkDiagonals = min(W, H) >= 36
        var recoloredCount = 0

        for (y in 1 until H - 1) {
            val row = y * W
            val outRow = (by0 + y) * bw + bx0
            for (x in 1 until W - 1) {
                val idx = row + x
                if (mask[idx] != 1.toByte()) continue

                // Verify 4-connected neighbors for 1-pixel shrink
                if (mask[idx - 1] == 1.toByte() && mask[idx + 1] == 1.toByte() &&
                    mask[idx - W] == 1.toByte() && mask[idx + W] == 1.toByte()
                ) {
                    if (checkDiagonals) {
                        if (mask[idx - W - 1] != 1.toByte() || mask[idx - W + 1] != 1.toByte() ||
                            mask[idx + W - 1] != 1.toByte() || mask[idx + W + 1] != 1.toByte()
                        ) {
                            continue
                        }
                    }

                    // Interior pixel confirmed: apply pitch color with luminance modulation
                    val l = lum[idx]
                    val factor = if (isLightText) {
                        (l.coerceIn(160, 255) * 255) / maxL.coerceAtLeast(1)
                    } else {
                        255 - ((l * 40) ushr 8)
                    }

                    val r = (pR * factor) ushr 8
                    val g = (pG * factor) ushr 8
                    val b = (pB * factor) ushr 8

                    outFullPixels[outRow + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    recoloredCount++
                }
            }
        }

        return recoloredCount > 0
    }

    /**
     * Generates a transparent overlay Bitmap of size (bw x bh) where only the eroded
     * glyph interiors of words with known pitch accents are recolored.
     */
    fun generateOverlay(
        cropBmp: Bitmap,
        words: List<OverlayWord>,
        cropOrigin: Pair<Int, Int>,
        cropViewRect: Rect,
        scale: Pair<Float, Float>,
    ): Bitmap? {
        if (cropBmp.isRecycled || words.isEmpty()) return null

        val bw = cropBmp.width
        val bh = cropBmp.height
        if (bw <= 4 || bh <= 4) return null

        val srcPixels = IntArray(bw * bh)
        cropBmp.getPixels(srcPixels, 0, bw, 0, 0, bw, bh)
        val outPixels = IntArray(bw * bh) // 0x00000000 (Color.TRANSPARENT)

        val (sx, sy) = scale
        val originX = cropOrigin.first
        val originY = cropOrigin.second
        val winLeft = cropViewRect.left
        val winTop = cropViewRect.top

        val scratch = threadScratch.get() ?: ScratchBuffer()
        var hasDrawnAny = false

        for (ow in words) {
            if (!ow.word.isLookupable || ow.word.pitchAccents.isEmpty()) continue
            val pattern = Hatsuon.info(ow.word.reading.ifEmpty { ow.word.surface }, ow.word.pitchAccents.first()).pattern
            if (pattern == Hatsuon.Pattern.UNKNOWN) continue
            val color = RubyAligner.pitchColor(pattern, dark = true)

            val boxesToProcess = if (ow.charBoxes.isNotEmpty()) ow.charBoxes else ow.boxes

            for (box in boxesToProcess) {
                // Map local view coords back to cropBmp pixel coords
                val bx0 = ((box.left + winLeft - originX) * sx).toInt().coerceIn(0, bw - 1)
                val by0 = ((box.top + winTop - originY) * sy).toInt().coerceIn(0, bh - 1)
                val bx1 = ((box.right + winLeft - originX) * sx).toInt().coerceIn(bx0 + 1, bw)
                val by1 = ((box.bottom + winTop - originY) * sy).toInt().coerceIn(by0 + 1, bh)

                val W = bx1 - bx0
                val H = by1 - by0
                if (W <= 2 || H <= 2) continue

                val recolored = recolorBoxFast(
                    srcFullPixels = srcPixels,
                    outFullPixels = outPixels,
                    bw = bw,
                    bh = bh,
                    bx0 = bx0,
                    by0 = by0,
                    W = W,
                    H = H,
                    pitchColor = color,
                    scratch = scratch,
                )
                if (recolored) hasDrawnAny = true
            }
        }

        if (!hasDrawnAny) return null

        val overlayBmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        overlayBmp.setPixels(outPixels, 0, bw, 0, 0, bw, bh)
        return overlayBmp
    }
}
