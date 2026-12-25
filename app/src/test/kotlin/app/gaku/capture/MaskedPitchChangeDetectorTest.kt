package app.gaku.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class MaskedPitchChangeDetectorTest {

    private fun makeRgbaFrame(
        w: Int,
        h: Int,
        r: Int = 30,
        g: Int = 30,
        b: Int = 30,
    ): ByteBuffer {
        val buf = ByteBuffer.allocate(w * h * 4)
        for (i in 0 until w * h) {
            buf.put(r.toByte())
            buf.put(g.toByte())
            buf.put(b.toByte())
            buf.put(0xFF.toByte())
        }
        buf.rewind()
        return buf
    }

    private fun fillRect(
        buf: ByteBuffer,
        imgW: Int,
        x0: Int,
        y0: Int,
        x1: Int,
        y1: Int,
        r: Int,
        g: Int,
        b: Int,
    ) {
        for (y in y0 until y1) {
            for (x in x0 until x1) {
                val off = (y * imgW + x) * 4
                buf.put(off, r.toByte())
                buf.put(off + 1, g.toByte())
                buf.put(off + 2, b.toByte())
                buf.put(off + 3, 0xFF.toByte())
            }
        }
    }

    private fun argb(a: Int, r: Int = 255, g: Int = 80, b: Int = 40): Int =
        ((a and 0xFF) shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    @Test
    fun buildMaskFromArgb_selectsSemiTransparentAnd1pxContourAroundOpaqueIgnoringBackground() {
        val w = 12
        val h = 12
        val pixels = IntArray(w * h) // all alpha == 0 initially

        // 2x2 opaque core at (5..6, 5..6) with alpha 255 and 245 (> 244)
        pixels[5 * w + 5] = argb(255)
        pixels[5 * w + 6] = argb(255)
        pixels[6 * w + 5] = argb(245)
        pixels[6 * w + 6] = argb(255)

        // Semi-transparent AA pixels at (2, 2) alpha=1, (3, 2) alpha=128, (4, 2) alpha=244
        pixels[2 * w + 2] = argb(1)
        pixels[2 * w + 3] = argb(128)
        pixels[2 * w + 4] = argb(244)

        val mask = MaskedPitchChangeDetector.buildMaskFromArgb(pixels, w, h)
        val coords = (0 until mask.count).map { mask.xs[it] to mask.ys[it] }.toSet()

        // Semi-transparent pixels (1..244) MUST be watched
        assertTrue((2 to 2) in coords)
        assertTrue((3 to 2) in coords)
        assertTrue((4 to 2) in coords)

        // Opaque core pixels (> 244) MUST NOT be watched (occluded under AUTO_MIRROR)
        assertFalse((5 to 5) in coords)
        assertFalse((6 to 5) in coords)
        assertFalse((5 to 6) in coords)
        assertFalse((6 to 6) in coords)

        // 4-adjacent 1px contour pixels around the opaque 2x2 core MUST be watched (8 pixels)
        val expectedContour = listOf(
            5 to 4, 6 to 4, // top
            5 to 7, 6 to 7, // bottom
            4 to 5, 4 to 6, // left
            7 to 5, 7 to 6, // right
        )
        for (p in expectedContour) {
            assertTrue("Expected 1px contour pixel $p to be watched", p in coords)
        }

        // Diagonal-only corners around opaque core and unrelated background MUST NOT be watched
        assertFalse((4 to 4) in coords)
        assertFalse((7 to 7) in coords)
        assertFalse((0 to 0) in coords)
        assertFalse((11 to 11) in coords)

        assertEquals(3 + expectedContour.size, mask.count)
        assertEquals(mask.count, mask.totalMatchedPixels)
    }

    @Test
    fun buildMaskFromArgb_uniformlyDownsamplesAboveMaxWatchedCoveringAllWords() {
        val w = 160
        val h = 60
        val pixels = IntArray(w * h)

        // Two separated words with semi-transparent pixels (> 2048 total)
        // Word 1: x in 10..69, y in 5..34 -> 60 * 30 = 1800 pixels
        for (y in 5 until 35) {
            for (x in 10 until 70) {
                pixels[y * w + x] = argb(160)
            }
        }
        // Word 2: x in 90..149, y in 25..54 -> 60 * 30 = 1800 pixels
        for (y in 25 until 55) {
            for (x in 90 until 150) {
                pixels[y * w + x] = argb(160)
            }
        }

        val mask = MaskedPitchChangeDetector.buildMaskFromArgb(pixels, w, h)
        assertEquals(3600, mask.totalMatchedPixels)
        assertEquals(MaskedPitchChangeDetector.MAX_WATCHED_PIXELS, mask.count)

        var word1Hits = 0
        var word2Hits = 0
        for (i in 0 until mask.count) {
            if (mask.xs[i] in 10 until 70) word1Hits++
            if (mask.xs[i] in 90 until 150) word2Hits++
        }
        assertTrue("Word 1 must receive substantial uniform coverage ($word1Hits)", word1Hits > 800)
        assertTrue("Word 2 must receive substantial uniform coverage ($word2Hits)", word2Hits > 800)
    }

    @Test
    fun changesOutsideMaskNeverTriggerClearing() {
        val imgW = 160
        val imgH = 100
        val cropLeft = 20
        val cropTop = 15
        val cropW = 100
        val cropH = 60

        // Recolored glyph occupies only crop-local (10..20, 10..20)
        val maskPixels = IntArray(cropW * cropH)
        for (y in 10 until 20) {
            for (x in 10 until 20) {
                maskPixels[y * cropW + x] = argb(140)
            }
        }
        val mask = MaskedPitchChangeDetector.buildMaskFromArgb(maskPixels, cropW, cropH)
        assertEquals(100, mask.count)

        val detector = MaskedPitchChangeDetector()
        detector.arm(mask, cropLeft, cropTop, cropW, cropH)

        val baseFrame = makeRgbaFrame(imgW, imgH, r = 30, g = 35, b = 40)
        assertTrue(detector.captureBaseline(baseFrame, imgW * 4, 4, imgW, imgH))

        // Mutate HUGE animated regions elsewhere in the crop and outside the crop (pulsing VN orb, portrait, etc.)
        val animatedBg = makeRgbaFrame(imgW, imgH, r = 30, g = 35, b = 40)
        fillRect(animatedBg, imgW, cropLeft + 30, cropTop + 5, cropLeft + 95, cropTop + 55, r = 245, g = 20, b = 220)
        fillRect(animatedBg, imgW, 0, 0, cropLeft, imgH, r = 250, g = 250, b = 250)

        var tNs = 1_000_000_000L
        repeat(5) {
            tNs += 20_000_000L
            assertFalse(
                "Unrelated background animation outside masked glyph must NEVER clear pitch colors",
                detector.checkFrame(animatedBg, imgW * 4, 4, imgW, imgH, tNs, enforceThrottle = true),
            )
            assertTrue("Detector must stay armed when untouched", detector.isArmed)
        }
    }

    @Test
    fun suddenChangeUnderMaskedPixelsOrOpaqueContourTriggersImmediatelyAndDisarms() {
        val imgW = 120
        val imgH = 80
        val cropLeft = 10
        val cropTop = 10
        val cropW = 80
        val cropH = 50

        // Test opaque 100%-alpha glyph core (4x4 at crop-local 20..23, 15..18) -> watched via 1px contour
        val maskPixels = IntArray(cropW * cropH)
        for (y in 15 until 19) {
            for (x in 20 until 24) {
                maskPixels[y * cropW + x] = argb(255)
            }
        }
        val mask = MaskedPitchChangeDetector.buildMaskFromArgb(maskPixels, cropW, cropH)
        assertEquals("4x4 opaque core has 16 1px 4-adjacent contour pixels", 16, mask.count)

        val detector = MaskedPitchChangeDetector()
        detector.arm(mask, cropLeft, cropTop, cropW, cropH)

        val baseFrame = makeRgbaFrame(imgW, imgH, r = 25, g = 25, b = 25)
        assertTrue(detector.captureBaseline(baseFrame, imgW * 4, 4, imgW, imgH))

        // Immediate underlying change right around the opaque glyph (simulating text line disappearing/changing)
        val changedFrame = makeRgbaFrame(imgW, imgH, r = 25, g = 25, b = 25)
        fillRect(changedFrame, imgW, cropLeft + 19, cropTop + 14, cropLeft + 25, cropTop + 20, r = 220, g = 220, b = 220)

        val triggered = detector.checkFrame(
            changedFrame, imgW * 4, 4, imgW, imgH,
            timestampNs = 1_000_000_000L,
            enforceThrottle = true,
        )
        assertTrue("Change beneath recolored glyph contour must trigger immediately", triggered)
        assertFalse("Detector must immediately disarm after triggering", detector.isArmed)
        assertFalse("Detector hasBaseline must reset after triggering", detector.hasBaseline)

        // Subsequent frames do not re-trigger
        assertFalse(
            detector.checkFrame(
                changedFrame, imgW * 4, 4, imgW, imgH,
                timestampNs = 1_050_000_000L,
                enforceThrottle = false,
            ),
        )
    }

    @Test
    fun gradualFadeUnderMaskedPixelsTriggersViaBaseDiffEvenWhenPerFrameDeltaIsSmall() {
        val imgW = 100
        val imgH = 60
        val maskPixels = IntArray(imgW * imgH)
        for (y in 20 until 30) {
            for (x in 20 until 30) {
                maskPixels[y * imgW + x] = argb(128)
            }
        }
        val mask = MaskedPitchChangeDetector.buildMaskFromArgb(maskPixels, imgW, imgH)

        val detector = MaskedPitchChangeDetector(deltaThreshold = 20)
        detector.arm(mask, 0, 0, imgW, imgH)

        val base = makeRgbaFrame(imgW, imgH, r = 40, g = 40, b = 40)
        assertTrue(detector.captureBaseline(base, imgW * 4, 4, imgW, imgH))

        var tNs = 1_000_000_000L
        // Frame 1: +7 (dPrev=7 < 20, dBase=7 < 20) -> false
        tNs += 20_000_000L
        val step1 = makeRgbaFrame(imgW, imgH, r = 47, g = 47, b = 47)
        assertFalse(detector.checkFrame(step1, imgW * 4, 4, imgW, imgH, tNs))

        // Frame 2: +7 (dPrev=7 < 20, dBase=14 < 20) -> false
        tNs += 20_000_000L
        val step2 = makeRgbaFrame(imgW, imgH, r = 54, g = 54, b = 54)
        assertFalse(detector.checkFrame(step2, imgW * 4, 4, imgW, imgH, tNs))

        // Frame 3: +7 (dPrev=7 < 20, dBase=21 >= 20) -> MUST trigger immediately via baseRgb!
        tNs += 20_000_000L
        val step3 = makeRgbaFrame(imgW, imgH, r = 61, g = 61, b = 61)
        assertTrue("Gradual fade exceeding deltaThreshold vs baseline must trigger", detector.checkFrame(step3, imgW * 4, 4, imgW, imgH, tNs))
        assertFalse(detector.isArmed)
    }

    @Test
    fun unarmedBeforeBaselineNeverSelfTriggersAndRespectsNoiseFloorAndThrottle() {
        val imgW = 80
        val imgH = 80
        val maskPixels = IntArray(imgW * imgH)
        for (y in 10 until 20) {
            for (x in 10 until 20) {
                maskPixels[y * imgW + x] = argb(120)
            }
        }
        val mask = MaskedPitchChangeDetector.buildMaskFromArgb(maskPixels, imgW, imgH)
        val detector = MaskedPitchChangeDetector(deltaThreshold = 20, minIntervalMs = 16L)

        val frameA = makeRgbaFrame(imgW, imgH, r = 20, g = 20, b = 20)
        val frameB = makeRgbaFrame(imgW, imgH, r = 220, g = 220, b = 220)

        // 1. Disarmed -> never triggers
        assertFalse(detector.checkFrame(frameB, imgW * 4, 4, imgW, imgH, 1_000_000_000L))

        // 2. Armed BEFORE captureBaseline -> never self-triggers while overlay is still committing
        detector.arm(mask, 0, 0, imgW, imgH)
        assertTrue(detector.isArmed)
        assertFalse(detector.hasBaseline)
        assertFalse(detector.checkFrame(frameB, imgW * 4, 4, imgW, imgH, 1_020_000_000L, enforceThrottle = false))

        // 3. Baseline captured -> tiny 2-pixel noise below minChanged=4 does NOT trigger
        assertTrue(detector.captureBaseline(frameA, imgW * 4, 4, imgW, imgH))
        val tinyNoise = makeRgbaFrame(imgW, imgH, r = 20, g = 20, b = 20)
        fillRect(tinyNoise, imgW, 10, 10, 12, 11, r = 240, g = 240, b = 240) // 2 pixels < 4
        assertFalse(detector.checkFrame(tinyNoise, imgW * 4, 4, imgW, imgH, 2_000_000_000L, enforceThrottle = true))

        // 4. Throttle: changed frame arriving 5ms later (< 16ms) is skipped; at +16ms triggers immediately
        assertFalse(detector.checkFrame(frameB, imgW * 4, 4, imgW, imgH, 2_005_000_000L, enforceThrottle = true))
        assertTrue(detector.checkFrame(frameB, imgW * 4, 4, imgW, imgH, 2_017_000_000L, enforceThrottle = true))

        // 5. Re-baseline absorbs Joycon/furigana change cleanly without triggering
        detector.arm(mask, 0, 0, imgW, imgH)
        assertTrue(detector.captureBaseline(frameA, imgW * 4, 4, imgW, imgH))
        assertTrue(detector.captureBaseline(frameB, imgW * 4, 4, imgW, imgH))
        assertFalse(detector.checkFrame(frameB, imgW * 4, 4, imgW, imgH, 3_000_000_000L, enforceThrottle = false))
    }

    @Test
    fun tinyMaskUnderFourPixelsTriggersOnSingleChangedPixel() {
        val imgW = 20
        val imgH = 20
        val maskPixels = IntArray(imgW * imgH)
        maskPixels[5 * imgW + 5] = argb(128)
        maskPixels[5 * imgW + 6] = argb(128)
        val mask = MaskedPitchChangeDetector.buildMaskFromArgb(maskPixels, imgW, imgH)
        assertEquals(2, mask.count)
        assertEquals(1, MaskedPitchChangeDetector.minChangedPixelsFor(mask.count))

        val detector = MaskedPitchChangeDetector()
        detector.arm(mask, 0, 0, imgW, imgH)
        val base = makeRgbaFrame(imgW, imgH, r = 40, g = 40, b = 40)
        assertTrue(detector.captureBaseline(base, imgW * 4, 4, imgW, imgH))

        val oneChanged = makeRgbaFrame(imgW, imgH, r = 40, g = 40, b = 40)
        fillRect(oneChanged, imgW, 5, 5, 6, 6, r = 200, g = 200, b = 200)
        assertTrue(detector.checkFrame(oneChanged, imgW * 4, 4, imgW, imgH, 1_000_000_000L, enforceThrottle = false))
    }

    @Test
    fun rearmPendingBaseline_recoversAfterAbortedMainClearAndRejectsAfterFullDisarm() {
        val imgW = 60
        val imgH = 60
        val maskPixels = IntArray(imgW * imgH)
        for (y in 10 until 20) {
            for (x in 10 until 20) {
                maskPixels[y * imgW + x] = argb(140)
            }
        }
        val mask = MaskedPitchChangeDetector.buildMaskFromArgb(maskPixels, imgW, imgH)
        val detector = MaskedPitchChangeDetector()
        detector.arm(mask, 0, 0, imgW, imgH)

        val frameA = makeRgbaFrame(imgW, imgH, r = 30, g = 30, b = 30)
        val frameB = makeRgbaFrame(imgW, imgH, r = 180, g = 180, b = 180)
        val frameC = makeRgbaFrame(imgW, imgH, r = 40, g = 220, b = 40)

        assertTrue(detector.captureBaseline(frameA, imgW * 4, 4, imgW, imgH))
        // Trigger on capture thread -> immediately disarms to avoid duplicate posts
        assertTrue(detector.checkFrame(frameB, imgW * 4, 4, imgW, imgH, 1_000_000_000L, enforceThrottle = false))
        assertFalse(detector.isArmed)
        assertFalse(detector.hasBaseline)

        // Simulate Main-thread runnable aborting due to in-flight popup/Joycon -> re-arms pending baseline
        assertTrue(detector.rearmPendingBaseline())
        assertTrue(detector.isArmed)
        assertFalse("Must stay unbaselined until post-popup/post-Joycon baseline capture", detector.hasBaseline)
        assertFalse(detector.checkFrame(frameC, imgW * 4, 4, imgW, imgH, 1_020_000_000L, enforceThrottle = false))

        // Post-popup / post-Joycon baseline refresh re-activates detection cleanly
        assertTrue(detector.captureBaseline(frameB, imgW * 4, 4, imgW, imgH))
        assertTrue(detector.hasBaseline)
        assertFalse(detector.checkFrame(frameB, imgW * 4, 4, imgW, imgH, 1_040_000_000L, enforceThrottle = false))
        assertTrue(detector.checkFrame(frameC, imgW * 4, 4, imgW, imgH, 1_060_000_000L, enforceThrottle = false))

        // Explicit full disarm discards mask so rearmPendingBaseline() returns false
        detector.disarm()
        assertFalse(detector.rearmPendingBaseline())
        assertFalse(detector.isArmed)
    }
}
