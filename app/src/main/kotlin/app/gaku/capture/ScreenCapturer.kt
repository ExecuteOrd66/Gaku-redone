package app.gaku.capture

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Wraps one MediaProjection session: a single VirtualDisplay rendering into an ImageReader.
 * - Never recreates the VirtualDisplay (Android 14+ forbids it per token); rotation → resize() + setSurface().
 * - Keeps the most recent frame; [capture] waits for a frame newer than `notBeforeNs` (so the overlay's own
 *   border, hidden just before, is not in the image) and falls back to the latest frame on timeout.
 * - Exposes a zero-allocation [frameObserver] hook invoked directly on the capture thread for Auto-Rescan.
 */
class ScreenCapturer(
    private val projection: MediaProjection,
    width: Int,
    height: Int,
    private val dpi: Int,
) {
    private val thread = HandlerThread("gaku-capture").apply { start() }
    private val handler = Handler(thread.looper)
    private var reader: ImageReader = newReader(width, height)
    private var display: VirtualDisplay? = null
    private var latest: Image? = null
    private var pending: Pair<Long, CompletableDeferred<Bitmap?>>? = null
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
        if (p != null && img.timestamp >= p.first) {
            pending = null
            p.second.complete(toBitmap(img))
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

    private fun toBitmap(img: Image): Bitmap? = try {
        val plane = img.planes[0]
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val w = img.width; val h = img.height
        val padded = rowStride / pixelStride
        val bmp = Bitmap.createBitmap(padded, h, Bitmap.Config.ARGB_8888)
        plane.buffer.rewind()
        bmp.copyPixelsFromBuffer(plane.buffer)
        if (padded == w) bmp else Bitmap.createBitmap(bmp, 0, 0, w, h).also { bmp.recycle() }
    } catch (e: Exception) {
        Log.e("ScreenCapturer", "frame conversion failed", e); null
    }

    /** Full-screen bitmap from a frame presented at/after [notBeforeNs] (System.nanoTime clock). */
    suspend fun capture(notBeforeNs: Long, timeoutMs: Long = 700): Bitmap? {
        if (paused) resume()
        val d = CompletableDeferred<Bitmap?>()
        handler.post {
            val l = latest
            if (l != null && l.timestamp >= notBeforeNs) d.complete(toBitmap(l)) else pending = notBeforeNs to d
        }
        return withTimeoutOrNull(timeoutMs) { d.await() } ?: run {
            val fallback = CompletableDeferred<Bitmap?>()
            handler.post { pending = null; fallback.complete(latest?.let { toBitmap(it) }) }
            fallback.await()
        }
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
    fun pause() { handler.post { paused = true; display?.surface = null; latest?.close(); latest = null } }
    fun resume() { handler.post { paused = false; display?.surface = reader.surface } }

    fun release() {
        frameObserver = null
        handler.post {
            display?.release(); display = null
            latest?.close(); latest = null
            reader.close()
            pending?.second?.complete(null)
            thread.quitSafely()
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
