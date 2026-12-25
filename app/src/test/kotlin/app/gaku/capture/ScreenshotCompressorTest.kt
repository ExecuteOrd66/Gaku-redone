package app.gaku.capture

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class ScreenshotCompressorTest {

    @Test
    fun qualityBoundsAreConfigured() {
        assertEquals(30, ScreenshotCompressor.DEFAULT_QUALITY)
        assertEquals(5, ScreenshotCompressor.MIN_QUALITY)
        assertEquals(90, ScreenshotCompressor.MAX_QUALITY)
    }

    @Test
    fun detectMimeTypeAccuratelyDetectsFormats() {
        // 1. WebP format header: "RIFF" (4 bytes) + 4 bytes size + "WEBP" (4 bytes)
        val webpBytes = ByteArray(16)
        webpBytes[0] = 'R'.code.toByte()
        webpBytes[1] = 'I'.code.toByte()
        webpBytes[2] = 'F'.code.toByte()
        webpBytes[3] = 'F'.code.toByte()
        webpBytes[8] = 'W'.code.toByte()
        webpBytes[9] = 'E'.code.toByte()
        webpBytes[10] = 'B'.code.toByte()
        webpBytes[11] = 'P'.code.toByte()
        assertEquals("image/webp", ScreenshotCompressor.detectMimeType(webpBytes))

        // 2. AVIF format header: 4 bytes length + "ftypavif" (8 bytes)
        val avifBytes = ByteArray(16)
        avifBytes[4] = 'f'.code.toByte()
        avifBytes[5] = 't'.code.toByte()
        avifBytes[6] = 'y'.code.toByte()
        avifBytes[7] = 'p'.code.toByte()
        avifBytes[8] = 'a'.code.toByte()
        avifBytes[9] = 'v'.code.toByte()
        avifBytes[10] = 'i'.code.toByte()
        avifBytes[11] = 'f'.code.toByte()
        assertEquals("image/avif", ScreenshotCompressor.detectMimeType(avifBytes))

        // 3. JPEG format header: 0xFF, 0xD8, 0xFF
        val jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        assertEquals("image/jpeg", ScreenshotCompressor.detectMimeType(jpegBytes))

        // 4. PNG format header: 0x89, 'P', 'N', 'G'
        val pngBytes = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())
        assertEquals("image/png", ScreenshotCompressor.detectMimeType(pngBytes))

        // 5. Unknown / fallback
        val unknownBytes = byteArrayOf(0x00, 0x01, 0x02)
        assertEquals("image/jpeg", ScreenshotCompressor.detectMimeType(unknownBytes))
    }

    @Test
    fun computeRoiCropBounds_scalesClampsAndEnforcesMinimumSize() {
        // 1:1 scale inside bounds
        val b1 = ScreenCapturer.computeRoiCropBounds(
            imgW = 1080, imgH = 2400, screenW = 1080, screenH = 2400,
            innerLeft = 100, innerTop = 500, innerRight = 980, innerBottom = 900,
        )
        assertArrayEquals(intArrayOf(100, 500, 980, 900), b1)

        // Scaled display (0.5x) with rounding
        val b2 = ScreenCapturer.computeRoiCropBounds(
            imgW = 540, imgH = 1200, screenW = 1080, screenH = 2400,
            innerLeft = 101, innerTop = 501, innerRight = 981, innerBottom = 901,
        )
        assertArrayEquals(intArrayOf(51, 251, 491, 451), b2)

        // Partially off-screen clamps cleanly to image bounds
        val b3 = ScreenCapturer.computeRoiCropBounds(
            imgW = 1080, imgH = 2400, screenW = 1080, screenH = 2400,
            innerLeft = -40, innerTop = -10, innerRight = 120, innerBottom = 2500,
        )
        assertArrayEquals(intArrayOf(0, 0, 120, 2400), b3)

        // Minimum 8x8 boundary
        assertNotNull(
            ScreenCapturer.computeRoiCropBounds(100, 100, 100, 100, 10, 10, 18, 18),
        )
        assertNull(
            "Width 7 < 8 must return null",
            ScreenCapturer.computeRoiCropBounds(100, 100, 100, 100, 10, 10, 17, 50),
        )
        assertNull(
            "Height 7 < 8 must return null",
            ScreenCapturer.computeRoiCropBounds(100, 100, 100, 100, 10, 10, 50, 17),
        )

        // Completely off-screen / inverted / zero dimensions
        assertNull(ScreenCapturer.computeRoiCropBounds(100, 100, 100, 100, -50, -50, -10, -10))
        assertNull(ScreenCapturer.computeRoiCropBounds(100, 100, 100, 100, 50, 50, 20, 80))
        assertNull(ScreenCapturer.computeRoiCropBounds(100, 100, 0, 100, 0, 0, 50, 50))
    }

    @Test
    fun copyRgbaRegionToBuffer_extractsSubRectAndPaddedStrideWithoutMutatingSource() {
        val imgW = 16
        val imgH = 12
        val pixelStride = 4
        val rowStride = imgW * pixelStride + 12 // 12 bytes of GPU alignment padding per row
        // Intentionally omit trailing padding after the last row (matches Adreno/Maleoon ImageReader buffers!)
        val srcLen = (imgH - 1) * rowStride + imgW * pixelStride
        val src = ByteBuffer.allocateDirect(srcLen)
        for (y in 0 until imgH) {
            val rowOff = y * rowStride
            for (x in 0 until imgW) {
                val p = rowOff + x * 4
                src.put(p, (x * 13 + y).toByte())
                src.put(p + 1, (y * 17 + x).toByte())
                src.put(p + 2, ((x + y) * 7).toByte())
                src.put(p + 3, 0xFF.toByte())
            }
        }
        src.position(20) // non-zero initial position must stay preserved!
        val origPos = src.position()
        val origLim = src.limit()

        // 1. Sub-region extraction from padded plane
        val cropL = 3; val cropT = 2; val cropW = 8; val cropH = 7
        val dstRoi = ByteBuffer.allocateDirect(cropW * cropH * 4)
        assertTrue(
            ScreenCapturer.copyRgbaRegionToBuffer(src, rowStride, pixelStride, cropL, cropT, cropW, cropH, dstRoi),
        )
        assertEquals(origPos, src.position())
        assertEquals(origLim, src.limit())
        assertEquals(0, dstRoi.position())
        assertEquals(cropW * cropH * 4, dstRoi.limit())
        for (ry in 0 until cropH) {
            for (rx in 0 until cropW) {
                val x = cropL + rx
                val y = cropT + ry
                val o = (ry * cropW + rx) * 4
                assertEquals((x * 13 + y).toByte(), dstRoi.get(o))
                assertEquals((y * 17 + x).toByte(), dstRoi.get(o + 1))
                assertEquals(((x + y) * 7).toByte(), dstRoi.get(o + 2))
                assertEquals(0xFF.toByte(), dstRoi.get(o + 3))
            }
        }

        // 2. Full-frame extraction from padded plane with unpadded final row
        val dstFull = ByteBuffer.allocateDirect(imgW * imgH * 4)
        assertTrue(
            ScreenCapturer.copyRgbaRegionToBuffer(src, rowStride, pixelStride, 0, 0, imgW, imgH, dstFull),
        )
        assertEquals(imgW * imgH * 4, dstFull.limit())
        // Spot-check last pixel of last row
        val lastOff = ((imgH - 1) * imgW + (imgW - 1)) * 4
        assertEquals(((imgW - 1) * 13 + (imgH - 1)).toByte(), dstFull.get(lastOff))
        assertEquals(0xFF.toByte(), dstFull.get(lastOff + 3))

        // 3. Undersized destination buffer or out-of-bounds crop fails cleanly
        val tinyDst = ByteBuffer.allocateDirect(16)
        assertFalse(ScreenCapturer.copyRgbaRegionToBuffer(src, rowStride, pixelStride, 0, 0, 8, 8, tinyDst))
        assertFalse(ScreenCapturer.copyRgbaRegionToBuffer(src, rowStride, pixelStride, 0, 0, imgW + 1, imgH, dstFull))
    }
}

