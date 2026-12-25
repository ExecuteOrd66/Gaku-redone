package app.gaku.ocr

import app.gaku.model.CandidateSource
import app.gaku.model.TextDirection
import io.gaku.nativebridge.GakuNative
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class PaddleOcrPipelineTest {

    private class ScriptedBackend(
        override val description: String,
        override val inputShape: IntArray,
        override val outputShape: IntArray,
        private val fn: (FloatArray) -> FloatArray,
    ) : InferenceBackend {
        override val inputLayout: TensorLayout = inferLayout(inputShape)
        var calls = 0
        override fun run(input: FloatArray): FloatArray {
            calls++
            return fn(input)
        }
        override fun close() {}
    }

    private fun rgb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    @Test
    fun zeroAllocPreprocessMatchesExactPaddleConstantsNhwcAndNchw() {
        val pixel = rgb(200, 100, 50) // R=200, G=100, B=50
        val argb = intArrayOf(pixel)
        val detNhwc = FloatArray(3 * 2 * 2)
        NativeOcrOps.detPreprocessArgbFlat(argb, nw = 1, nh = 1, detW = 2, detH = 2, nchw = false, dst = detNhwc)
        assertEquals((50f / 255f - 0.485f) / 0.229f, detNhwc[0], 1e-5f)
        assertEquals((100f / 255f - 0.456f) / 0.224f, detNhwc[1], 1e-5f)
        assertEquals((200f / 255f - 0.406f) / 0.225f, detNhwc[2], 1e-5f)
        // Padded pixel must be 0
        assertEquals(0f, detNhwc[3], 1e-6f)

        val detNchw = FloatArray(3 * 2 * 2)
        NativeOcrOps.detPreprocessArgbFlat(argb, nw = 1, nh = 1, detW = 2, detH = 2, nchw = true, dst = detNchw)
        assertEquals((50f / 255f - 0.485f) / 0.229f, detNchw[0], 1e-5f)
        assertEquals((100f / 255f - 0.456f) / 0.224f, detNchw[4], 1e-5f)
        assertEquals((200f / 255f - 0.406f) / 0.225f, detNchw[8], 1e-5f)

        val recNhwc = FloatArray(3 * 2 * 2)
        val recArgb = intArrayOf(pixel, pixel)
        NativeOcrOps.recPreprocessArgbFlat(recArgb, nw = 1, recW = 2, recH = 2, nchw = false, dst = recNhwc)
        assertEquals(50f / 127.5f - 1f, recNhwc[0], 1e-5f)
        assertEquals(100f / 127.5f - 1f, recNhwc[1], 1e-5f)
        assertEquals(200f / 127.5f - 1f, recNhwc[2], 1e-5f)
    }

    @Test
    fun supportsDynamicDetectorInputSizes736And640AndLookalikes() {
        val charset = PaddleOcr.loadCharset(listOf("漢", "字", "待", "持"))
        for (detSize in listOf(736, 640)) {
            val det = ScriptedBackend(
                description = "FakeDet-$detSize",
                inputShape = intArrayOf(1, detSize, detSize, 3),
                outputShape = intArrayOf(1, detSize, detSize, 1),
            ) {
                val prob = FloatArray(detSize * detSize)
                // Place one strong horizontal box in scaled space [10..70, 10..26]
                for (y in 10 until 26) for (x in 10 until 70) {
                    prob[y * detSize + x] = 0.92f
                }
                prob
            }
            val steps = 10
            val classes = charset.size // 6: "", 漢, 字, 待, 持, " "
            val rec = ScriptedBackend(
                description = "FakeRec",
                inputShape = intArrayOf(1, 48, 640, 3),
                outputShape = intArrayOf(1, steps, classes),
            ) {
                val out = FloatArray(steps * classes)
                // t=0: blank, t=1: 待 (idx 3) with runner-up 持 (idx 4), t=2: blank
                out[0 * classes + 0] = 0.99f
                out[1 * classes + 3] = 0.91f
                out[1 * classes + 4] = 0.06f
                for (t in 2 until steps) out[t * classes + 0] = 0.99f
                out
            }

            val ocr = PaddleOcr(det, rec, charset, "LiteRT 2.5")
            assertEquals(detSize, ocr.detInputWidth)
            assertEquals(detSize, ocr.detInputHeight)

            val img = IntArray(200 * 100) { rgb(255, 255, 255) }
            val result = ocr.recognizeArgb(img, 200, 100, TextDirection.HORIZONTAL)

            assertEquals(1, result.lines.size)
            assertEquals("待", result.text)
            val ch = result.lines[0].chars[0]
            assertTrue(ch.candidates.any { it.text == "持" && it.source == CandidateSource.MODEL })
            // Lookalikes.of("待") includes "特", "侍", "時"
            assertTrue(ch.candidates.any { it.text == "特" && it.source == CandidateSource.LOOKALIKE })
            assertTrue(result.timingsMs.containsKey("pre"))
            assertTrue(result.timingsMs.containsKey("det"))
            assertTrue(result.timingsMs.containsKey("dbPost"))
            assertTrue(result.timingsMs.containsKey("rec"))
            assertTrue(result.timingsMs.containsKey("ctc"))
            assertTrue(result.timingsMs.containsKey("total"))
            ocr.close()
        }
    }

    @Test
    fun adaptiveRowProjectionFindsValleysOnGradientJrpgAndOutlinedWhiteText() {
        val w = 24
        val h = 72
        val px = IntArray(w * h)
        // Smooth vertical JRPG blue-to-purple gradient background (lum varies across rows!)
        for (y in 0 until h) {
            val bg = rgb((30 + y * 2).coerceAtMost(255), (40 + y * 2).coerceAtMost(255), (120 + y).coerceAtMost(255))
            for (x in 0 until w) px[y * w + x] = bg
        }
        // Draw two outlined white glyphs at y=[6..22] and y=[40..56], leaving a clean valley at y=[26..36]
        fun drawOutlinedGlyph(y0: Int, y1: Int) {
            for (y in y0..y1) {
                for (x in 5 until w - 5) {
                    val isBorder = y == y0 || y == y1 || x == 5 || x == w - 6
                    px[y * w + x] = if (isBorder) rgb(10, 10, 10) else rgb(255, 255, 255)
                }
            }
        }
        drawOutlinedGlyph(6, 22)
        drawOutlinedGlyph(40, 56)

        val proj = PaddleOcr.computeAdaptiveRowProjection(px, w, h)
        val glyph1Energy = (8..20).map { proj[it] }.average()
        val valleyEnergy = (27..35).map { proj[it] }.average()
        val glyph2Energy = (42..54).map { proj[it] }.average()

        assertTrue("Glyph 1 should have strong energy ($glyph1Energy vs valley $valleyEnergy)", glyph1Energy > valleyEnergy * 4.0)
        assertTrue("Glyph 2 should have strong energy ($glyph2Energy vs valley $valleyEnergy)", glyph2Energy > valleyEnergy * 4.0)
        assertEquals("Valley rows should be near zero despite vertical gradient", 0.0, valleyEnergy, 1.0)
    }

    @Test
    fun verticalReflowTriggersConfidenceGated90CcwFallbackAndPicksHigherConfidence() {
        val charset = PaddleOcr.loadCharset(listOf("山", "川"))
        val detSize = 64
        val det = ScriptedBackend(
            description = "Det64",
            inputShape = intArrayOf(1, detSize, detSize, 3),
            outputShape = intArrayOf(1, detSize, detSize, 1),
        ) {
            val prob = FloatArray(detSize * detSize)
            // Tall vertical column: w=12, h=48
            for (y in 8 until 56) for (x in 20 until 32) prob[y * detSize + x] = 0.95f
            prob
        }
        val steps = 8
        val classes = charset.size // 4: "", 山, 川, " "
        var recCallNum = 0
        val rec = ScriptedBackend(
            description = "Rec",
            inputShape = intArrayOf(1, 48, 640, 3),
            outputShape = intArrayOf(1, steps, classes),
        ) {
            recCallNum++
            val out = FloatArray(steps * classes)
            for (t in 0 until steps) out[t * classes + 0] = 0.99f
            // Call 1 (vertical reflow) returns low confidence 0.45 (< 0.72 threshold) -> "山"
            // Call 2 (90° CCW rotated fallback) returns high confidence 0.96 -> "川"
            if (recCallNum == 1) {
                out[1 * classes + 0] = 0.40f
                out[1 * classes + 1] = 0.45f
            } else {
                out[1 * classes + 0] = 0.02f
                out[1 * classes + 2] = 0.96f
            }
            out
        }

        val ocr = PaddleOcr(det, rec, charset, "LiteRT 2.5")
        val img = IntArray(64 * 64) { rgb(255, 255, 255) }
        for (y in 12 until 52) for (x in 22 until 30) img[y * 64 + x] = rgb(0, 0, 0)

        val result = ocr.recognizeArgb(img, 64, 64, TextDirection.VERTICAL)
        assertEquals("Expected fallback to invoke recognizer twice", 2, rec.calls)
        assertEquals("Expected higher-confidence 90° CCW fallback result", "川", result.text)
        assertTrue(result.lines[0].vertical)
        assertEquals(0.96f, result.lines[0].chars[0].prob, 1e-4f)
        ocr.close()
    }

    @Test
    fun verticalReflowSkipsFallbackWhenConfidenceIsHigh() {
        val charset = PaddleOcr.loadCharset(listOf("山", "川"))
        val detSize = 64
        val det = ScriptedBackend(
            description = "Det64",
            inputShape = intArrayOf(1, detSize, detSize, 3),
            outputShape = intArrayOf(1, detSize, detSize, 1),
        ) {
            val prob = FloatArray(detSize * detSize)
            for (y in 8 until 56) for (x in 20 until 32) prob[y * detSize + x] = 0.95f
            prob
        }
        val steps = 8
        val classes = charset.size
        val rec = ScriptedBackend(
            description = "Rec",
            inputShape = intArrayOf(1, 48, 640, 3),
            outputShape = intArrayOf(1, steps, classes),
        ) {
            val out = FloatArray(steps * classes)
            for (t in 0 until steps) out[t * classes + 0] = 0.99f
            out[1 * classes + 0] = 0.03f
            out[1 * classes + 1] = 0.94f // >= 0.72 -> no fallback needed!
            out
        }

        val ocr = PaddleOcr(det, rec, charset, "LiteRT 2.5")
        val img = IntArray(64 * 64) { rgb(255, 255, 255) }
        for (y in 12 until 52) for (x in 22 until 30) img[y * 64 + x] = rgb(0, 0, 0)

        val result = ocr.recognizeArgb(img, 64, 64, TextDirection.VERTICAL)
        assertEquals("High-confidence reflow must not trigger 90° CCW fallback", 1, rec.calls)
        assertEquals("山", result.text)
        ocr.close()
    }

    @Test
    fun cachedFrameRgbaRoiChecksBoundsAndIsolatesSegBuffer() {
        val scratch = NativeOcrOps.ScratchBuffers()
        assertFalse(NativeOcrOps.canUseCachedFrameRoi(0, 0, 10, 10, scratch))

        val frameW = 80
        val frameH = 40
        val stride = frameW * 4
        val frameBuf = scratch.ensureRgbaBuffer(stride * frameH)
        frameBuf.put(0, 0x5A.toByte())
        scratch.markFrameRgbaValid(frameW, frameH, stride)

        assertTrue(NativeOcrOps.canUseCachedFrameRoi(0, 0, frameW, frameH, scratch))
        assertTrue(NativeOcrOps.canUseCachedFrameRoi(10, 8, 50, 20, scratch))
        assertFalse(NativeOcrOps.canUseCachedFrameRoi(-1, 0, 10, 10, scratch))
        assertFalse(NativeOcrOps.canUseCachedFrameRoi(0, -1, 10, 10, scratch))
        assertFalse(NativeOcrOps.canUseCachedFrameRoi(75, 0, 10, 10, scratch))
        assertFalse(NativeOcrOps.canUseCachedFrameRoi(0, 35, 10, 10, scratch))
        assertFalse(NativeOcrOps.canUseCachedFrameRoi(10, 10, 0, 10, scratch))

        // Writing into segRgbaDirectBuf (used by vertical/fallback segments) must NEVER overwrite rgbaDirectBuf!
        val segBuf = scratch.ensureSegRgbaBuffer(1024)
        assertNotSame(frameBuf, segBuf)
        segBuf.put(0, 0x11.toByte())
        assertEquals(0x5A.toByte(), frameBuf.get(0))
        assertTrue(NativeOcrOps.canUseCachedFrameRoi(10, 8, 50, 20, scratch))

        scratch.invalidateFrameRgba()
        assertFalse(NativeOcrOps.canUseCachedFrameRoi(10, 8, 50, 20, scratch))
    }

    @Test
    fun computeHorizontalCutsSnapsToInterCharValleys() {
        val w = 250
        val maxW = 100
        val ink = IntArray(w) { 20 }
        // Place low-ink valleys at x=88 and x=174 (inside [0.75*maxW .. maxW) windows)
        ink[88] = 0
        ink[174] = 0
        val cuts = PaddleOcr.computeHorizontalCuts(ink, w, maxW)
        assertArrayEquals(intArrayOf(0, 88, 174, 250), cuts)
    }

    @Test
    fun recPreprocessFromCachedFrameRgbaMatchesFlatReference() {
        assumeTrue("Host libgaku_native.so not loaded", GakuNative.isLoaded)
        val frameW = 48
        val frameH = 32
        val stride = frameW * 4
        val scratch = NativeOcrOps.ScratchBuffers()
        val rgba = scratch.ensureRgbaBuffer(stride * frameH)
        val roiX = 8; val roiY = 6; val roiW = 16; val roiH = 8
        val roiArgb = IntArray(roiW * roiH)
        for (y in 0 until frameH) {
            for (x in 0 until frameW) {
                val r = (x * 5 + y * 3) and 0xFF
                val g = (x * 3 + y * 7) and 0xFF
                val b = (x * 11 + y * 2) and 0xFF
                val off = y * stride + x * 4
                rgba.put(off, r.toByte())
                rgba.put(off + 1, g.toByte())
                rgba.put(off + 2, b.toByte())
                rgba.put(off + 3, 0xFF.toByte())
                if (x in roiX until (roiX + roiW) && y in roiY until (roiY + roiH)) {
                    roiArgb[(y - roiY) * roiW + (x - roiX)] = rgb(r, g, b)
                }
            }
        }
        scratch.markFrameRgbaValid(frameW, frameH, stride)

        val recW = 32
        val recH = roiH // 1:1 height & width so bilinear == exact 1:1 pixel parity with flat reference
        for (nchw in listOf(false, true)) {
            val expected = FloatArray(3 * recW * recH)
            NativeOcrOps.recPreprocessArgbFlat(roiArgb, nw = roiW, recW = recW, recH = recH, nchw = nchw, dst = expected)

            val actual = FloatArray(3 * recW * recH)
            assertTrue(
                NativeOcrOps.recPreprocessFromCachedFrameRgba(
                    srcX = roiX, srcY = roiY, srcW = roiW, srcH = roiH,
                    recW = recW, recH = recH, nw = roiW, nchw = nchw,
                    dst = actual, scratch = scratch,
                ),
            )
            for (i in expected.indices) {
                assertEquals("Mismatch at $i (nchw=$nchw)", expected[i], actual[i], 1e-4f)
            }
        }
    }
}

