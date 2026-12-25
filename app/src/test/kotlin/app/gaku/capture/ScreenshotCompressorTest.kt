package app.gaku.capture

import org.junit.Assert.assertEquals
import org.junit.Test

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
}
