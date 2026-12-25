package app.gaku.capture

import android.graphics.Bitmap
import android.graphics.Rect
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max

/**
 * Zero-allocation, double-buffered masked pixel change detector for stale pitch-accent recoloring.
 *
 * Monitors ONLY the exact pixels affected by `rasterRecolorBitmap`, ignoring unrelated background
 * animation, character blinking, or pulsing VN orbs elsewhere in the capture crop:
 *
 * - Because `VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR` composites opaque overlay pixels (`alpha == 255`)
 *   completely over the underlying app, the watched mask combines:
 *   1. Semi-transparent / anti-aliased affected pixels (`alpha in 1..244`), where underlying color
 *      changes shine through `SRC_OVER`, PLUS
 *   2. 1px contour pixels (`alpha == 0` that are 4-adjacent to an opaque affected pixel `alpha > 244`),
 *      so even crisp 100%-opaque glyph cores detect underlying changes immediately without watching
 *      unrelated background regions.
 *
 * - Double-buffered RGB comparison (`prevRgb` for immediate frame-to-frame changes AND `baseRgb`
 *   for gradual fades/drifts), both populated only AFTER `CaptureWindow` commits the pitch overlay
 *   to SurfaceFlinger so the overlay appearing never self-triggers.
 *
 * - Operates directly on `ImageReader`'s zero-copy RGBA `ByteBuffer` (~15–40µs per frame for up to
 *   [MAX_WATCHED_PIXELS] pixels, zero per-frame allocations).
 */
class MaskedPitchChangeDetector(
    private val deltaThreshold: Int = DEFAULT_DELTA_THRESHOLD,
    private val minIntervalMs: Long = DEFAULT_POLL_MS,
) {
    /** Compact, immutable coordinates (relative to `rasterRecolorBitmap`) selected for monitoring. */
    class PixelMask(
        val xs: IntArray,
        val ys: IntArray,
        val maskWidth: Int,
        val maskHeight: Int,
        val totalMatchedPixels: Int,
    ) {
        val count: Int get() = xs.size
        val isEmpty: Boolean get() = xs.isEmpty()
    }

    private val lock = Any()

    @Volatile var isArmed: Boolean = false; private set
    @Volatile var hasBaseline: Boolean = false; private set

    private var maskXs = IntArray(0)
    private var maskYs = IntArray(0)
    private var count = 0
    private var maskWidth = 0
    private var maskHeight = 0
    private var cropLeft = 0
    private var cropTop = 0
    private var cropWidth = 0
    private var cropHeight = 0

    // Pre-allocated double-buffered packed RGB (0x00RRGGBB) snapshots — zero per-frame allocations
    private val prevRgb = IntArray(MAX_WATCHED_PIXELS)
    private val baseRgb = IntArray(MAX_WATCHED_PIXELS)
    private var lastCheckedNs = 0L

    /** Installs [mask] for [cropRect] in `ImageReader` pixel coordinates; remains disarmed for checks until [captureBaseline]. */
    fun arm(mask: PixelMask, cropRect: Rect) {
        arm(mask, cropRect.left, cropRect.top, cropRect.width(), cropRect.height())
    }

    /** Pure-JVM overload of [arm] using primitive coordinates (unit-testable without Android `Rect`). */
    fun arm(
        mask: PixelMask,
        cropLeft: Int,
        cropTop: Int,
        cropWidth: Int,
        cropHeight: Int,
    ) = synchronized(lock) {
        if (mask.isEmpty || cropWidth <= 0 || cropHeight <= 0 || mask.maskWidth <= 0 || mask.maskHeight <= 0) {
            clearLocked()
            return@synchronized
        }
        maskXs = mask.xs
        maskYs = mask.ys
        count = mask.count.coerceAtMost(MAX_WATCHED_PIXELS)
        maskWidth = mask.maskWidth
        maskHeight = mask.maskHeight
        this.cropLeft = cropLeft
        this.cropTop = cropTop
        this.cropWidth = cropWidth
        this.cropHeight = cropHeight
        hasBaseline = false
        isArmed = true
        lastCheckedNs = 0L
    }

    /** Immediately stops monitoring and discards the mask (e.g. after clearing pitch colours or capture content). */
    fun disarm() = synchronized(lock) {
        clearLocked()
    }

    /**
     * Re-arms the detector using the retained mask with `hasBaseline = false` (pending the next
     * post-render [captureBaseline] call). Used when a posted Main-thread clear is aborted because
     * a pause reason (e.g. popup open or Joycon interaction) became active in-flight.
     */
    fun rearmPendingBaseline(): Boolean = synchronized(lock) {
        if (count <= 0 || maskXs.isEmpty() || cropWidth <= 0 || cropHeight <= 0) {
            return@synchronized false
        }
        isArmed = true
        hasBaseline = false
        lastCheckedNs = 0L
        true
    }

    private fun clearLocked() {
        isArmed = false
        hasBaseline = false
        count = 0
        maskXs = IntArray(0)
        maskYs = IntArray(0)
        lastCheckedNs = 0L
    }

    private fun disarmKeepMaskLocked() {
        isArmed = false
        hasBaseline = false
        lastCheckedNs = 0L
    }

    /**
     * Populates both [baseRgb] and [prevRgb] from the post-render `ImageReader` RGBA plane AFTER
     * `CaptureWindow` has composited the pitch overlay onto SurfaceFlinger.
     */
    fun captureBaseline(
        rgbaBuffer: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        imgW: Int,
        imgH: Int,
    ): Boolean = synchronized(lock) {
        if (!isArmed || count <= 0 || imgW <= 0 || imgH <= 0 || rowStride <= 0 || pixelStride < 3) {
            return@synchronized false
        }
        val cap = rgbaBuffer.capacity()
        val n = count
        val xs = maskXs
        val ys = maskYs
        val sameScale = (maskWidth == cropWidth && maskHeight == cropHeight)
        val cLeft = cropLeft
        val cTop = cropTop
        val cW = cropWidth
        val cH = cropHeight
        val mW = maskWidth.coerceAtLeast(1)
        val mH = maskHeight.coerceAtLeast(1)

        for (i in 0 until n) {
            val sx = cLeft + if (sameScale) xs[i] else ((xs[i].toLong() * cW) / mW).toInt()
            val sy = cTop + if (sameScale) ys[i] else ((ys[i].toLong() * cH) / mH).toInt()
            val rgb = readRgb(rgbaBuffer, cap, rowStride, pixelStride, imgW, imgH, sx, sy)
            baseRgb[i] = rgb
            prevRgb[i] = rgb
        }
        hasBaseline = true
        lastCheckedNs = 0L
        true
    }

    /**
     * Subtracts current frame against both `prevRgb` (sudden change) and `baseRgb` (gradual fade)
     * across ONLY the watched masked pixels, updates `prevRgb` in place, and OR-reduces with a small
     * noise floor (`max(4, count / 80)`, or `1` when `count < 4`).
     *
     * Returns `true` and immediately disarms the detector (retaining the mask in case Main aborts
     * the clear and calls [rearmPendingBaseline]) when an underlying pixel change is detected.
     */
    fun checkFrame(
        rgbaBuffer: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        imgW: Int,
        imgH: Int,
        timestampNs: Long = System.nanoTime(),
        enforceThrottle: Boolean = true,
    ): Boolean = synchronized(lock) {
        if (!isArmed || !hasBaseline || count <= 0 || imgW <= 0 || imgH <= 0 || rowStride <= 0 || pixelStride < 3) {
            return@synchronized false
        }
        if (enforceThrottle && lastCheckedNs > 0L) {
            if (timestampNs - lastCheckedNs < minIntervalMs * 1_000_000L) {
                return@synchronized false
            }
        }
        lastCheckedNs = timestampNs

        val cap = rgbaBuffer.capacity()
        val n = count
        val xs = maskXs
        val ys = maskYs
        val sameScale = (maskWidth == cropWidth && maskHeight == cropHeight)
        val cLeft = cropLeft
        val cTop = cropTop
        val cW = cropWidth
        val cH = cropHeight
        val mW = maskWidth.coerceAtLeast(1)
        val mH = maskHeight.coerceAtLeast(1)
        val thresh = deltaThreshold
        val minChanged = minChangedPixelsFor(n)

        var changedCount = 0
        for (i in 0 until n) {
            val sx = cLeft + if (sameScale) xs[i] else ((xs[i].toLong() * cW) / mW).toInt()
            val sy = cTop + if (sameScale) ys[i] else ((ys[i].toLong() * cH) / mH).toInt()
            val curr = readRgb(rgbaBuffer, cap, rowStride, pixelStride, imgW, imgH, sx, sy)
            val prev = prevRgb[i]
            val base = baseRgb[i]
            prevRgb[i] = curr

            val r = (curr ushr 16) and 0xFF
            val g = (curr ushr 8) and 0xFF
            val b = curr and 0xFF

            val dPrev = max(
                abs(r - ((prev ushr 16) and 0xFF)),
                max(abs(g - ((prev ushr 8) and 0xFF)), abs(b - (prev and 0xFF))),
            )
            if (dPrev >= thresh) {
                changedCount++
            } else {
                val dBase = max(
                    abs(r - ((base ushr 16) and 0xFF)),
                    max(abs(g - ((base ushr 8) and 0xFF)), abs(b - (base and 0xFF))),
                )
                if (dBase >= thresh) {
                    changedCount++
                }
            }
        }

        if (changedCount >= minChanged) {
            disarmKeepMaskLocked()
            return@synchronized true
        }
        false
    }

    private fun readRgb(
        buf: ByteBuffer,
        cap: Int,
        rowStride: Int,
        pixelStride: Int,
        imgW: Int,
        imgH: Int,
        x: Int,
        y: Int,
    ): Int {
        val cx = x.coerceIn(0, imgW - 1)
        val cy = y.coerceIn(0, imgH - 1)
        val off = cy * rowStride + cx * pixelStride
        if (off < 0 || off + 2 >= cap) return 0
        val r = buf.get(off).toInt() and 0xFF
        val g = buf.get(off + 1).toInt() and 0xFF
        val b = buf.get(off + 2).toInt() and 0xFF
        return (r shl 16) or (g shl 8) or b
    }

    companion object {
        const val MAX_WATCHED_PIXELS = 2048
        const val DEFAULT_DELTA_THRESHOLD = 20
        const val DEFAULT_POLL_MS = 16L
        const val SEMI_TRANSPARENT_MAX_ALPHA = 244

        val EMPTY_MASK = PixelMask(IntArray(0), IntArray(0), 0, 0, 0)

        internal fun minChangedPixelsFor(watchedCount: Int): Int =
            if (watchedCount < 4) 1 else max(4, watchedCount / 80)

        /**
         * Extracts the watched pixel mask directly from `rasterRecolorBitmap` (off Main thread).
         */
        fun buildMaskFromBitmap(
            bitmap: Bitmap,
            maxWatched: Int = MAX_WATCHED_PIXELS,
        ): PixelMask {
            if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
                return EMPTY_MASK
            }
            val w = bitmap.width
            val h = bitmap.height
            val pixels = IntArray(w * h)
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            return buildMaskFromArgb(pixels, w, h, maxWatched)
        }

        /**
         * Pure-JVM mask extraction from packed ARGB_8888 pixels:
         * - Selects pixels with `alpha in 1..244` (semi-transparent / AA edges)
         * - Selects 1px contour pixels (`alpha == 0` with at least one 4-neighbor having `alpha > 244`)
         * - Excludes opaque core pixels (`alpha > 244`) occluded under `AUTO_MIRROR` and unrelated background pixels
         * - Uniformly strides down to [maxWatched] samples when more than [maxWatched] pixels match.
         */
        fun buildMaskFromArgb(
            pixels: IntArray,
            width: Int,
            height: Int,
            maxWatched: Int = MAX_WATCHED_PIXELS,
        ): PixelMask {
            if (width <= 0 || height <= 0 || pixels.size < width * height || maxWatched <= 0) {
                return EMPTY_MASK
            }

            // Pass 1: count matching pixels without allocating oversized temporary buffers
            var totalMatched = 0
            for (y in 0 until height) {
                val row = y * width
                for (x in 0 until width) {
                    if (isWatchedPixel(pixels, width, height, x, y, row + x)) {
                        totalMatched++
                    }
                }
            }
            if (totalMatched == 0) {
                return PixelMask(IntArray(0), IntArray(0), width, height, 0)
            }

            val cap = maxWatched.coerceAtMost(MAX_WATCHED_PIXELS)
            val targetCount = if (totalMatched <= cap) totalMatched else cap
            val xs = IntArray(targetCount)
            val ys = IntArray(targetCount)

            // Pass 2: collect all matches (or uniformly strided subset covering every recolored word)
            var matchedIdx = 0
            var outIdx = 0
            var nextTargetIdx = 0
            for (y in 0 until height) {
                val row = y * width
                for (x in 0 until width) {
                    if (isWatchedPixel(pixels, width, height, x, y, row + x)) {
                        if (totalMatched <= targetCount) {
                            xs[outIdx] = x
                            ys[outIdx] = y
                            outIdx++
                        } else if (outIdx < targetCount && matchedIdx == nextTargetIdx) {
                            xs[outIdx] = x
                            ys[outIdx] = y
                            outIdx++
                            nextTargetIdx = ((outIdx.toLong() * totalMatched) / targetCount).toInt()
                        }
                        matchedIdx++
                    }
                }
            }

            return PixelMask(
                xs = xs,
                ys = ys,
                maskWidth = width,
                maskHeight = height,
                totalMatchedPixels = totalMatched,
            )
        }

        private fun isWatchedPixel(
            pixels: IntArray,
            width: Int,
            height: Int,
            x: Int,
            y: Int,
            idx: Int,
        ): Boolean {
            val alpha = (pixels[idx] ushr 24) and 0xFF
            if (alpha in 1..SEMI_TRANSPARENT_MAX_ALPHA) return true
            if (alpha != 0) return false
            // 1px contour: alpha == 0 and 4-adjacent to an opaque affected pixel (alpha > 244)
            if (x > 0 && ((pixels[idx - 1] ushr 24) and 0xFF) > SEMI_TRANSPARENT_MAX_ALPHA) return true
            if (x + 1 < width && ((pixels[idx + 1] ushr 24) and 0xFF) > SEMI_TRANSPARENT_MAX_ALPHA) return true
            if (y > 0 && ((pixels[idx - width] ushr 24) and 0xFF) > SEMI_TRANSPARENT_MAX_ALPHA) return true
            if (y + 1 < height && ((pixels[idx + width] ushr 24) and 0xFF) > SEMI_TRANSPARENT_MAX_ALPHA) return true
            return false
        }
    }
}
