package app.gaku.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RasterPitchRecolorEngineTest {

    private val pitchRed = 0xFFE74C3C.toInt()   // Atamadaka red
    private val pitchBlue = 0xFF3498DB.toInt()  // Heiban blue

    @Test
    fun lowContrastDetection_skipsRecoloring() {
        val scratch = RasterPitchRecolorEngine.ScratchBuffer()
        val w = 24
        val h = 24
        val total = w * h

        // 1. Completely flat image (contrast delta = 0)
        val flatPixels = IntArray(total) { 0xFF7F7F7F.toInt() }
        val outPixels = IntArray(total)

        val recoloredFlat = RasterPitchRecolorEngine.recolorBoxFast(
            srcFullPixels = flatPixels,
            outFullPixels = outPixels,
            bw = w,
            bh = h,
            bx0 = 0,
            by0 = 0,
            W = w,
            H = h,
            pitchColor = pitchRed,
            scratch = scratch,
            minContrast = 18,
        )
        assertFalse("Flat image must not be recolored", recoloredFlat)
        assertTrue("All output pixels must remain transparent", outPixels.all { it == 0 })

        // 2. Subtle gradient below threshold (e.g. contrast delta = 10 < 18)
        val lowContrastPixels = IntArray(total) { idx ->
            val l = 100 + (idx % 11) // 100..110
            (0xFF shl 24) or (l shl 16) or (l shl 8) or l
        }
        val outLow = IntArray(total)
        val recoloredLow = RasterPitchRecolorEngine.recolorBoxFast(
            srcFullPixels = lowContrastPixels,
            outFullPixels = outLow,
            bw = w,
            bh = h,
            bx0 = 0,
            by0 = 0,
            W = w,
            H = h,
            pitchColor = pitchRed,
            scratch = scratch,
            minContrast = 18,
        )
        assertFalse("Contrast below minContrast must skip recoloring", recoloredLow)
        assertTrue("Output buffer must remain completely untouched", outLow.all { it == 0 })
    }

    @Test
    fun lightOnDark_segmentsGlyphAndRecolorsErodedInterior() {
        val scratch = RasterPitchRecolorEngine.ScratchBuffer()
        val w = 24
        val h = 24
        val total = w * h

        // Dark background (0xFF101010) with bright glyph (0xFFEFEFEF) in center [6..17, 6..17] (12x12)
        val bgDark = 0xFF101010.toInt()
        val glyphLight = 0xFFEFEFEF.toInt()
        val srcPixels = IntArray(total) { bgDark }
        for (y in 6..17) {
            for (x in 6..17) {
                srcPixels[y * w + x] = glyphLight
            }
        }

        val outPixels = IntArray(total)
        val recolored = RasterPitchRecolorEngine.recolorBoxFast(
            srcFullPixels = srcPixels,
            outFullPixels = outPixels,
            bw = w,
            bh = h,
            bx0 = 0,
            by0 = 0,
            W = w,
            H = h,
            pitchColor = pitchBlue,
            scratch = scratch,
        )
        assertTrue("Light-on-dark glyph must be recognized and recolored", recolored)

        // Verify background pixels remain untouched/transparent
        assertEquals(0, outPixels[0 * w + 0])
        assertEquals(0, outPixels[3 * w + 3])

        // Verify outer boundary pixels (1px perimeter of glyph) remain untouched/transparent
        // Top edge y=6, bottom edge y=17, left edge x=6, right edge x=17
        for (x in 6..17) {
            assertEquals("Top perimeter pixel at ($x, 6) must remain transparent", 0, outPixels[6 * w + x])
            assertEquals("Bottom perimeter pixel at ($x, 17) must remain transparent", 0, outPixels[17 * w + x])
        }
        for (y in 6..17) {
            assertEquals("Left perimeter pixel at (6, $y) must remain transparent", 0, outPixels[y * w + 6])
            assertEquals("Right perimeter pixel at (17, $y) must remain transparent", 0, outPixels[y * w + 17])
        }

        // Verify interior pixels [7..16, 7..16] are recolored with pitch accent blue
        for (y in 7..16) {
            for (x in 7..16) {
                val p = outPixels[y * w + x]
                val alpha = (p ushr 24) and 0xFF
                val blue = p and 0xFF
                val red = (p ushr 16) and 0xFF
                assertEquals("Interior pixel at ($x, $y) must have 0xFF alpha", 0xFF, alpha)
                assertTrue("Blue channel ($blue) should dominate red ($red) for Heiban blue", blue > red)
            }
        }
    }

    @Test
    fun darkOnLight_segmentsGlyphAndRecolorsErodedInterior() {
        val scratch = RasterPitchRecolorEngine.ScratchBuffer()
        val w = 24
        val h = 24
        val total = w * h

        // Bright background (0xFFF0F0F0) with dark glyph (0xFF151515) in center [6..17, 6..17]
        val bgLight = 0xFFF0F0F0.toInt()
        val glyphDark = 0xFF151515.toInt()
        val srcPixels = IntArray(total) { bgLight }
        for (y in 6..17) {
            for (x in 6..17) {
                srcPixels[y * w + x] = glyphDark
            }
        }

        val outPixels = IntArray(total)
        val recolored = RasterPitchRecolorEngine.recolorBoxFast(
            srcFullPixels = srcPixels,
            outFullPixels = outPixels,
            bw = w,
            bh = h,
            bx0 = 0,
            by0 = 0,
            W = w,
            H = h,
            pitchColor = pitchRed,
            scratch = scratch,
        )
        assertTrue("Dark-on-light glyph must be recognized and recolored", recolored)

        // Outer boundary pixels remain untouched/transparent
        for (x in 6..17) {
            assertEquals("Top boundary pixel ($x, 6) must remain transparent", 0, outPixels[6 * w + x])
            assertEquals("Bottom boundary pixel ($x, 17) must remain transparent", 0, outPixels[17 * w + x])
        }
        for (y in 6..17) {
            assertEquals("Left boundary pixel (6, $y) must remain transparent", 0, outPixels[y * w + 6])
            assertEquals("Right boundary pixel (17, $y) must remain transparent", 0, outPixels[y * w + 17])
        }

        // Interior pixels [7..16, 7..16] are recolored with pitch accent red
        for (y in 7..16) {
            for (x in 7..16) {
                val p = outPixels[y * w + x]
                val alpha = (p ushr 24) and 0xFF
                val red = (p ushr 16) and 0xFF
                val blue = p and 0xFF
                assertEquals("Interior pixel at ($x, $y) must have 0xFF alpha", 0xFF, alpha)
                assertTrue("Red channel ($red) should dominate blue ($blue) for Atamadaka red", red > blue)
            }
        }
    }

    @Test
    fun morphologicalErosion_thinStrokesRemainEntirelyBoundary() {
        val scratch = RasterPitchRecolorEngine.ScratchBuffer()
        val w = 24
        val h = 24
        val total = w * h

        // 1-pixel wide line glyph: all stroke pixels touch background above and below
        val bgDark = 0xFF000000.toInt()
        val textLight = 0xFFFFFFFF.toInt()
        val srcPixels = IntArray(total) { bgDark }
        for (x in 5..18) {
            srcPixels[12 * w + x] = textLight // 1px height horizontal stroke
        }

        val outPixels = IntArray(total)
        val recolored = RasterPitchRecolorEngine.recolorBoxFast(
            srcFullPixels = srcPixels,
            outFullPixels = outPixels,
            bw = w,
            bh = h,
            bx0 = 0,
            by0 = 0,
            W = w,
            H = h,
            pitchColor = pitchBlue,
            scratch = scratch,
        )
        // Since all pixels are on the outer perimeter (4-connected neighbors touch bg), none are interior
        assertFalse("1-pixel thin stroke has no interior pixels and must not recolor", recolored)
        assertTrue("All pixels remain transparent, preserving natural 1px stroke", outPixels.all { it == 0 })
    }

    @Test
    fun diagonalErosion_checkedOnLargeGlyphs() {
        val scratch = RasterPitchRecolorEngine.ScratchBuffer()
        // Size >= 36 triggers checkDiagonals = true
        val w = 40
        val h = 40
        val total = w * h

        val bgDark = 0xFF000000.toInt()
        val textLight = 0xFFFFFFFF.toInt()
        val srcPixels = IntArray(total) { bgDark }

        // Create a large glyph [10..35, 10..35] with a top-left cutout [10..15, 10..15] forming an interior concave corner
        for (y in 10..35) {
            for (x in 10..35) {
                if (x <= 15 && y <= 15) continue // cutout: remains dark background
                srcPixels[y * w + x] = textLight
            }
        }

        val outPixels = IntArray(total)
        val recolored = RasterPitchRecolorEngine.recolorBoxFast(
            srcFullPixels = srcPixels,
            outFullPixels = outPixels,
            bw = w,
            bh = h,
            bx0 = 0,
            by0 = 0,
            W = w,
            H = h,
            pitchColor = pitchBlue,
            scratch = scratch,
        )
        assertTrue(recolored)

        // At concave corner (16, 16):
        // 4-connected neighbors: (15, 16), (17, 16), (16, 15), (16, 17) are all textLight (mask = 1)
        // Diagonal top-left neighbor (15, 15) is background cutout (mask = 0)!
        // With checkDiagonals enabled (W, H >= 36), (16, 16) is eroded and must remain transparent.
        assertEquals("Concave corner at (16, 16) with diagonal background must remain transparent", 0, outPixels[16 * w + 16])

        // Interior pixel far from edges at (25, 25) has all 8 neighbors as textLight -> recolored
        val centerPixel = outPixels[25 * w + 25]
        assertEquals("Deep interior pixel must have 0xFF alpha", 0xFF, (centerPixel ushr 24) and 0xFF)
    }

    @Test
    fun scratchBuffer_growsGracefullyForLargeBuffers() {
        val scratch = RasterPitchRecolorEngine.ScratchBuffer()
        val needed = 10_000
        scratch.ensureCapacity(needed)
        assertTrue(scratch.lum.size >= needed)
        assertTrue(scratch.mask.size >= needed)
    }
}
