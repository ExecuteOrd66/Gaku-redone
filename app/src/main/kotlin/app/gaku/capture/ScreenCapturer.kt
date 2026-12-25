package app.gaku.capture

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/**
 * Result of a direct ROI capture from [ScreenCapturer.captureRoi].
 * [fullBitmap] is `null` unless explicitly requested (`includeFullBitmap = true`), avoiding a
 * ~10–18 MB full-screen bitmap allocation on the hot OCR scan path.
 */
data class CapturedFrame(
    val crop: Bitmap,
    val cropRect: Rect,
    val fullWidth: Int,
    val fullHeight: Int,
    val fullBitmap: Bitmap? = null,
)

/**
 * Wraps one MediaProjection session: a single VirtualDisplay rendering into an ImageReader.
 * - Never recreates the VirtualDisplay (Android 14+ forbids it per token); rotation → resize() + setSurface().
 * - Keeps the most recent frame; [capture] / [captureRoi] wait for a frame newer than `notBeforeNs`
 *   (so the overlay's own border, hidden just before, is not in the image) and fall back to the
 *   latest frame on timeout.
 * - Exposes a zero-allocation [frameObserver] hook invoked directly on the capture thread for Auto-Rescan.
 */
class ScreenCapturer(
    private val projection: MediaProjection,
    width: Int,
    height: Int,
    private val dpi: Int,
) {
    private class PendingRequest(
        val notBeforeNs: Long,
        val onFrame: (Image?) -> Unit,
    )

    private val thread = HandlerThread("gaku-capture").apply { start() }
    private val handler = Handler(thread.looper)
    private var reader: ImageReader = newReader(width, height)
    private var display: VirtualDisplay? = null
    private var latest: Image? = null
    private var pending: PendingRequest? = null
    private var scratchBuf: ByteBuffer? = null
    @Volatile var paused = false; private set
    @Volatile var frameObserver: ((Image) -> Unit)? = null
    var width = width; private set
    var height = height; private set

    @SuppressLint("WrongConstant")
    private fun newReader(w: Int, h: Int) = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3).also { r ->
        r.setOnImageAvailableListener({ onImage(it) }, handler)
    }

    fun start() {
        display = projection.createVirtualDisplay(
            "gaku-capture", width, height, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.surface, null, handler,
        )
    }

    private fun onImage(r: ImageReader) {
        if (r !== reader) return
        val img = try { r.acquireLatestImage() } catch (e: IllegalStateException) { null } ?: return
        latest?.close()
        latest = img
        val p = pending
        if (p != null && img.timestamp >= p.notBeforeNs) {
            pending = null
            p.onFrame(img)
        }
        frameObserver?.let { obs ->
            runCatching { obs(img) }
        }
    }

    /** Runs [action] on the capture thread with the latest zero-copy [Image] (e.g. post-render baseline). */
    fun inspectLatestImage(action: (Image) -> Unit) {
        handler.post {
            latest?.let { img -> runCatching { action(img) } }
        }
    }

    /** Capture-thread-only reusable direct ByteBuffer for compact row-by-row RGBA extraction. */
    private fun ensureScratchBuf(minBytes: Int): ByteBuffer {
        val cur = scratchBuf
        if (cur != null && cur.capacity() >= minBytes) {
            cur.clear()
            return cur
        }
        return ByteBuffer.allocateDirect(minBytes).also { scratchBuf = it }
    }

    /**
     * Extracts `[cropLeft, cropTop, cropW, cropH]` directly from [img]'s RGBA plane into a single
     * tightly-packed `ARGB_8888` [Bitmap] without ever allocating a padded intermediate Bitmap.
     */
    private fun extractRegionBitmap(
        img: Image,
        cropLeft: Int,
        cropTop: Int,
        cropW: Int,
        cropH: Int,
    ): Bitmap? = try {
        val plane = img.planes[0]
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val srcBuf = plane.buffer
        val neededBytes = cropW.toLong() * cropH.toLong() * 4L
        if (cropW <= 0 || cropH <= 0 || neededBytes > Int.MAX_VALUE) {
            null
        } else if (pixelStride == 4 && cropLeft == 0 && cropW * 4 == rowStride) {
            // Contiguous unpadded fast path: copy directly from ImageReader plane into Bitmap (zero scratch copy).
            val start = cropTop * rowStride
            val dup = srcBuf.duplicate()
            if (start < 0 || start.toLong() + neededBytes > dup.limit().toLong()) {
                null
            } else {
                dup.position(0)
                dup.limit(start + neededBytes.toInt())
                dup.position(start)
                Bitmap.createBitmap(cropW, cropH, Bitmap.Config.ARGB_8888).also { bmp ->
                    bmp.copyPixelsFromBuffer(dup)
                }
            }
        } else {
            val dst = ensureScratchBuf(neededBytes.toInt())
            if (!copyRgbaRegionToBuffer(srcBuf, rowStride, pixelStride, cropLeft, cropTop, cropW, cropH, dst)) {
                null
            } else {
                Bitmap.createBitmap(cropW, cropH, Bitmap.Config.ARGB_8888).also { bmp ->
                    bmp.copyPixelsFromBuffer(dst)
                }
            }
        }
    } catch (e: Exception) {
        Log.e("ScreenCapturer", "frame conversion failed", e)
        null
    }

    private fun toBitmap(img: Image): Bitmap? =
        extractRegionBitmap(img, 0, 0, img.width, img.height)

    private fun toCapturedFrame(
        img: Image,
        screenW: Int,
        screenH: Int,
        inL: Int,
        inT: Int,
        inR: Int,
        inB: Int,
        includeFullBitmap: Boolean,
    ): CapturedFrame? {
        val fullW = img.width
        val fullH = img.height
        val bounds = computeRoiCropBounds(fullW, fullH, screenW, screenH, inL, inT, inR, inB) ?: return null
        val cropL = bounds[0]
        val cropT = bounds[1]
        val cropR = bounds[2]
        val cropB = bounds[3]
        val cropW = cropR - cropL
        val cropH = cropB - cropT

        val cropBmp = extractRegionBitmap(img, cropL, cropT, cropW, cropH) ?: return null
        val fullBmp = if (includeFullBitmap) {
            toBitmap(img) ?: run {
                cropBmp.recycle()
                return null
            }
        } else {
            null
        }
        return CapturedFrame(
            crop = cropBmp,
            cropRect = Rect(cropL, cropT, cropR, cropB),
            fullWidth = fullW,
            fullHeight = fullH,
            fullBitmap = fullBmp,
        )
    }

    private suspend fun <T> captureWith(
        notBeforeNs: Long,
        timeoutMs: Long,
        extract: (Image) -> T?,
        onDiscard: (T) -> Unit,
    ): T? {
        if (paused) resume()
        val d = CompletableDeferred<T?>()
        // Accessed exclusively on the single capture handler thread.
        var delivered = false
        var deliveredValue: T? = null
        val req = PendingRequest(notBeforeNs) { img ->
            if (!d.isActive) return@PendingRequest
            val value = img?.let(extract)
            delivered = true
            deliveredValue = value
            d.complete(value)
        }
        val posted = handler.post {
            val l = latest
            if (l != null && l.timestamp >= notBeforeNs) {
                if (d.isActive) {
                    val value = extract(l)
                    delivered = true
                    deliveredValue = value
                    d.complete(value)
                }
            } else {
                pending?.onFrame(null)
                pending = req
            }
        }
        if (!posted) return null

        val fresh = try {
            withTimeoutOrNull(timeoutMs) { d.await() }
        } catch (ce: CancellationException) {
            d.cancel()
            handler.post {
                if (pending === req) pending = null
                if (delivered) {
                    deliveredValue?.let(onDiscard)
                    deliveredValue = null
                }
            }
            throw ce
        }
        if (fresh != null) return fresh
        d.cancel()

        val fallback = CompletableDeferred<T?>()
        val fallbackPosted = handler.post {
            if (pending === req) pending = null
            if (delivered) {
                fallback.complete(deliveredValue)
            } else {
                fallback.complete(latest?.let(extract))
            }
        }
        if (!fallbackPosted) return null
        return fallback.await()
    }

    /** Full-screen bitmap from a frame presented at/after [notBeforeNs] (System.nanoTime clock). */
    suspend fun capture(notBeforeNs: Long, timeoutMs: Long = 700): Bitmap? =
        captureWith(
            notBeforeNs = notBeforeNs,
            timeoutMs = timeoutMs,
            extract = { toBitmap(it) },
            onDiscard = { it.recycle() },
        )

    /**
     * Captures a frame presented at/after [notBeforeNs] and extracts ONLY the ROI corresponding to
     * [innerScreenRect] directly from the ImageReader RGBA plane (avoiding full-screen bitmap
     * allocation when [includeFullBitmap] is false).
     */
    suspend fun captureRoi(
        notBeforeNs: Long,
        screenW: Int,
        screenH: Int,
        innerScreenRect: Rect,
        includeFullBitmap: Boolean,
        timeoutMs: Long = 140L,
    ): CapturedFrame? {
        val inL = innerScreenRect.left
        val inT = innerScreenRect.top
        val inR = innerScreenRect.right
        val inB = innerScreenRect.bottom
        return captureWith(
            notBeforeNs = notBeforeNs,
            timeoutMs = timeoutMs,
            extract = { toCapturedFrame(it, screenW, screenH, inL, inT, inR, inB, includeFullBitmap) },
            onDiscard = { frame ->
                frame.crop.recycle()
                frame.fullBitmap?.recycle()
            },
        )
    }

    /** Rotation / app-window resize: resize the existing display and swap in a correctly sized reader. */
    fun resize(w: Int, h: Int) {
        if (w == width && h == height) return
        handler.post {
            val old = reader
            latest?.close(); latest = null
            reader = newReader(w, h)
            width = w; height = h
            display?.resize(w, h, dpi)
            if (!paused) display?.surface = reader.surface
            old.close()
        }
    }

    /** Stops frame production (battery) without ending the projection session. */
    fun pause() {
        handler.post {
            paused = true
            display?.surface = null
            latest?.close(); latest = null
            scratchBuf = null
        }
    }

    fun resume() { handler.post { paused = false; display?.surface = reader.surface } }

    fun release() {
        frameObserver = null
        handler.post {
            display?.release(); display = null
            latest?.close(); latest = null
            reader.close()
            pending?.onFrame(null); pending = null
            scratchBuf = null
            thread.quitSafely()
        }
    }

    companion object {
        internal const val MIN_CROP_PX = 8

        /**
         * Pure-JVM helper mapping `[innerLeft, innerTop, innerRight, innerBottom]` in screen coordinates
         * (`screenW × screenH`) to image coordinates (`imgW × imgH`), intersected with `(0, 0, imgW, imgH)`.
         * Returns `[left, top, right, bottom]` or `null` if invalid or narrower/shorter than 8 px.
         */
        internal fun computeRoiCropBounds(
            imgW: Int,
            imgH: Int,
            screenW: Int,
            screenH: Int,
            innerLeft: Int,
            innerTop: Int,
            innerRight: Int,
            innerBottom: Int,
        ): IntArray? {
            if (imgW <= 0 || imgH <= 0 || screenW <= 0 || screenH <= 0) return null
            val sx = imgW.toFloat() / screenW
            val sy = imgH.toFloat() / screenH
            val l = (innerLeft * sx).roundToInt().coerceIn(0, imgW)
            val t = (innerTop * sy).roundToInt().coerceIn(0, imgH)
            val r = (innerRight * sx).roundToInt().coerceIn(0, imgW)
            val b = (innerBottom * sy).roundToInt().coerceIn(0, imgH)
            if (r - l < MIN_CROP_PX || b - t < MIN_CROP_PX) return null
            return intArrayOf(l, t, r, b)
        }

        /**
         * Copies a `[cropLeft, cropTop, cropW, cropH]` RGBA_8888 region from a row-strided [src]
         * plane buffer into tightly-packed [dst] (`cropW * cropH * 4` bytes) without mutating
         * [src]'s position/limit. Compatible with Android API 28+.
         */
        internal fun copyRgbaRegionToBuffer(
            src: ByteBuffer,
            rowStride: Int,
            pixelStride: Int,
            cropLeft: Int,
            cropTop: Int,
            cropW: Int,
            cropH: Int,
            dst: ByteBuffer,
        ): Boolean {
            if (cropLeft < 0 || cropTop < 0 || cropW <= 0 || cropH <= 0) return false
            if (pixelStride < 4 || rowStride < cropW * pixelStride) return false
            val neededDstLong = cropW.toLong() * cropH.toLong() * 4L
            if (neededDstLong > Int.MAX_VALUE || dst.capacity().toLong() < neededDstLong) return false

            val srcDup = src.duplicate()
            val srcLimit = srcDup.limit().toLong()
            val lastRowLastPixelEnd =
                (cropTop + cropH - 1).toLong() * rowStride +
                    (cropLeft + cropW - 1).toLong() * pixelStride + 4L
            if (lastRowLastPixelEnd > srcLimit) return false

            val neededDst = neededDstLong.toInt()
            dst.clear()
            dst.limit(neededDst)

            if (pixelStride == 4) {
                val rowBytes = cropW * 4
                srcDup.position(0)
                if (cropLeft == 0 && rowBytes == rowStride) {
                    val start = cropTop * rowStride
                    srcDup.limit(start + neededDst)
                    srcDup.position(start)
                    dst.put(srcDup)
                } else {
                    for (r in 0 until cropH) {
                        val rowStart = (cropTop + r) * rowStride + cropLeft * 4
                        srcDup.limit(rowStart + rowBytes)
                        srcDup.position(rowStart)
                        dst.put(srcDup)
                    }
                }
            } else {
                for (r in 0 until cropH) {
                    val rowBase = (cropTop + r) * rowStride + cropLeft * pixelStride
                    for (x in 0 until cropW) {
                        val p = rowBase + x * pixelStride
                        dst.put(srcDup.get(p))
                        dst.put(srcDup.get(p + 1))
                        dst.put(srcDup.get(p + 2))
                        dst.put(srcDup.get(p + 3))
                    }
                }
            }
            dst.flip()
            return true
        }
    }
}

/**
 * Compresses full-screen frames to low-quality AVIF / WebP (5% to 90%)
 * for sentence history and multimodal Gemini AI context.
 */
object ScreenshotCompressor {
    const val DEFAULT_QUALITY = 30
    const val MIN_QUALITY = 5
    const val MAX_QUALITY = 90

    fun compress(
        bitmap: Bitmap,
        quality: Int = DEFAULT_QUALITY,
        preferAvif: Boolean = true,
    ): Pair<ByteArray, String> {
        val q = quality.coerceIn(MIN_QUALITY, MAX_QUALITY)
        val baos = java.io.ByteArrayOutputStream()

        // 1. Try AVIF on Android 14+ (API 34+)
        if (preferAvif && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val avifFormat = runCatching { Bitmap.CompressFormat.valueOf("AVIF") }.getOrNull()
            if (avifFormat != null) {
                val ok = runCatching { bitmap.compress(avifFormat, q, baos) }.getOrDefault(false)
                if (ok && baos.size() > 0) {
                    return baos.toByteArray() to "image/avif"
                }
            }
        }

        // 2. Try WebP lossy (supported on all modern Android devices)
        baos.reset()
        val webpFormat = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }
        val okWebp = runCatching { bitmap.compress(webpFormat, q, baos) }.getOrDefault(false)
        if (okWebp && baos.size() > 0) {
            return baos.toByteArray() to "image/webp"
        }

        // 3. Graceful fallback to JPEG
        baos.reset()
        bitmap.compress(Bitmap.CompressFormat.JPEG, q, baos)
        return baos.toByteArray() to "image/jpeg"
    }

    fun detectMimeType(bytes: ByteArray): String = when {
        bytes.size >= 12 && bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte() -> "image/webp"
        bytes.size >= 12 && bytes[4] == 'f'.code.toByte() && bytes[5] == 't'.code.toByte() &&
            bytes[6] == 'y'.code.toByte() && bytes[7] == 'p'.code.toByte() &&
            bytes[8] == 'a'.code.toByte() && bytes[9] == 'v'.code.toByte() &&
            bytes[10] == 'i'.code.toByte() && (bytes[11] == 'f'.code.toByte() || bytes[11] == 's'.code.toByte()) -> "image/avif"
        bytes.size >= 3 && (bytes[0].toInt() and 0xFF == 0xFF) && (bytes[1].toInt() and 0xFF == 0xD8) && (bytes[2].toInt() and 0xFF == 0xFF) -> "image/jpeg"
        bytes.size >= 4 && (bytes[0].toInt() and 0xFF == 0x89) && bytes[1] == 'P'.code.toByte() &&
            bytes[2] == 'N'.code.toByte() && bytes[3] == 'G'.code.toByte() -> "image/png"
        else -> "image/jpeg"
    }
}
