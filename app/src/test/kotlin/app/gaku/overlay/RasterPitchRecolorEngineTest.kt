package app.gaku.overlay

import app.gaku.cards.Hatsuon
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.random.Random

class RasterPitchRecolorEngineTest {

    private val pitchRed = RubyAligner.pitchColor(Hatsuon.Pattern.ATAMADAKA, dark = true)
    private val pitchRedLight = RubyAligner.pitchColor(Hatsuon.Pattern.ATAMADAKA, dark = false)
    private val pitchOrange = RubyAligner.pitchColor(Hatsuon.Pattern.NAKADAKA, dark = true)
    private val pitchOrangeLight = RubyAligner.pitchColor(Hatsuon.Pattern.NAKADAKA, dark = false)
    private val pitchGreen = RubyAligner.pitchColor(Hatsuon.Pattern.ODAKA, dark = true)
    private val pitchGreenLight = RubyAligner.pitchColor(Hatsuon.Pattern.ODAKA, dark = false)
    private val pitchBlue = RubyAligner.pitchColor(Hatsuon.Pattern.HEIBAN, dark = true)
    private val pitchBlueLight = RubyAligner.pitchColor(Hatsuon.Pattern.HEIBAN, dark = false)

    private fun srcOverComposite(srcArgb: Int, ovArgb: Int): Int {
        val a = (ovArgb ushr 24) and 0xFF
        if (a == 0) return srcArgb
        if (a == 255) return ovArgb
        val sr = (srcArgb ushr 16) and 0xFF
        val sg = (srcArgb ushr 8) and 0xFF
        val sb = srcArgb and 0xFF
        val orR = (ovArgb ushr 16) and 0xFF
        val orG = (ovArgb ushr 8) and 0xFF
        val orB = ovArgb and 0xFF
        val inv = 255 - a
        val r = (orR * a + sr * inv + 127) / 255
        val g = (orG * a + sg * inv + 127) / 255
        val b = (orB * a + sb * inv + 127) / 255
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun luma(argb: Int): Int {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return (r * 77 + g * 151 + b * 28) ushr 8
    }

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

        // 2. Subtle gradient below threshold (contrast delta = 10 < 18)
        val lowContrastPixels = IntArray(total) { idx ->
            val l = 100 + (idx % 11)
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
    fun lightOnDark_segmentsGlyphAndRecolorsCrisply() {
        val scratch = RasterPitchRecolorEngine.ScratchBuffer()
        val w = 24
        val h = 24
        val bgDark = 0xFF101010.toInt()
        val glyphLight = 0xFFEFEFEF.toInt()
        val srcPixels = IntArray(w * h) { bgDark }
        for (y in 6..17) {
            for (x in 6..17) srcPixels[y * w + x] = glyphLight
        }

        val outPixels = IntArray(w * h)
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
            pitchColorLightBg = pitchBlueLight,
        )
        assertTrue("Light-on-dark glyph must be recognized and recolored", recolored)

        // Background outside [6..17] stays strictly transparent (zero outward bleed)
        for (y in 0 until h) {
            for (x in 0 until w) {
                if (x !in 6..17 || y !in 6..17) {
                    assertEquals("Background pixel ($x,$y) must remain transparent", 0, outPixels[y * w + x])
                }
            }
        }

        // Solid glyph interior recolored with crisp Heiban blue
        for (y in 7..16) {
            for (x in 7..16) {
                val p = outPixels[y * w + x]
                val alpha = (p ushr 24) and 0xFF
                val blue = p and 0xFF
                val red = (p ushr 16) and 0xFF
                assertEquals("Interior pixel ($x,$y) must have full alpha", 0xFF, alpha)
                assertTrue("Blue ($blue) must dominate red ($red) for Heiban blue", blue > red)
            }
        }
    }

    @Test
    fun darkOnLight_segmentsGlyphAndRecolorsCrisply() {
        val scratch = RasterPitchRecolorEngine.ScratchBuffer()
        val w = 24
        val h = 24
        val bgLight = 0xFFF0F0F0.toInt()
        val glyphDark = 0xFF151515.toInt()
        val srcPixels = IntArray(w * h) { bgLight }
        for (y in 6..17) {
            for (x in 6..17) srcPixels[y * w + x] = glyphDark
        }

        val outPixels = IntArray(w * h)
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
            pitchColorLightBg = pitchRedLight,
        )
        assertTrue("Dark-on-light glyph must be recognized and recolored", recolored)

        for (y in 0 until h) {
            for (x in 0 until w) {
                if (x !in 6..17 || y !in 6..17) {
                    assertEquals("Background pixel ($x,$y) must remain transparent", 0, outPixels[y * w + x])
                }
            }
        }

        for (y in 7..16) {
            for (x in 7..16) {
                val p = outPixels[y * w + x]
                val alpha = (p ushr 24) and 0xFF
                val red = (p ushr 16) and 0xFF
                val blue = p and 0xFF
                assertEquals("Interior pixel ($x,$y) must have full alpha", 0xFF, alpha)
                assertTrue("Red ($red) must dominate blue ($blue) for Atamadaka red", red > blue)
            }
        }
    }

    @Test
    fun thinOneAndTwoPixelStrokes_preservedWithoutBackgroundExpansion() {
        val scratch = RasterPitchRecolorEngine.ScratchBuffer()
        val w = 24
        val h = 24

        // 1-pixel wide horizontal line (e.g. '一' or Mincho hairline)
        val src1px = IntArray(w * h) { 0xFF000000.toInt() }
        for (x in 5..18) src1px[12 * w + x] = 0xFFFFFFFF.toInt()

        val out1px = IntArray(w * h)
        val rec1 = RasterPitchRecolorEngine.recolorBoxFast(
            srcFullPixels = src1px,
            outFullPixels = out1px,
            bw = w,
            bh = h,
            bx0 = 0,
            by0 = 0,
            W = w,
            H = h,
            pitchColor = pitchBlue,
            scratch = scratch,
        )
        assertTrue("1px thin stroke must be recolored (not erased by erosion)", rec1)
        for (x in 5..18) {
            val a = (out1px[12 * w + x] ushr 24) and 0xFF
            assertTrue("Stroke pixel ($x,12) must have positive alpha, got $a", a > 0)
            assertEquals("Adjacent bg above ($x,11) must stay 0", 0, out1px[11 * w + x])
            assertEquals("Adjacent bg below ($x,13) must stay 0", 0, out1px[13 * w + x])
        }

        // 2-pixel wide vertical stroke on bright background
        val src2px = IntArray(w * h) { 0xFFF8F8F8.toInt() }
        for (y in 4..19) {
            src2px[y * w + 11] = 0xFF181818.toInt()
            src2px[y * w + 12] = 0xFF181818.toInt()
        }
        val out2px = IntArray(w * h)
        val rec2 = RasterPitchRecolorEngine.recolorBoxFast(
            srcFullPixels = src2px,
            outFullPixels = out2px,
            bw = w,
            bh = h,
            bx0 = 0,
            by0 = 0,
            W = w,
            H = h,
            pitchColor = pitchRed,
            scratch = scratch,
            pitchColorLightBg = pitchRedLight,
        )
        assertTrue("2px stroke must be recolored", rec2)
        for (y in 4..19) {
            assertTrue(((out2px[y * w + 11] ushr 24) and 0xFF) > 0)
            assertTrue(((out2px[y * w + 12] ushr 24) and 0xFF) > 0)
            assertEquals("Adjacent bg left (10,$y) must stay 0", 0, out2px[y * w + 10])
            assertEquals("Adjacent bg right (13,$y) must stay 0", 0, out2px[y * w + 13])
        }
    }

    @Test
    fun antiAliasedRamp_producesMonotonicSoftAlphaWithZeroBackgroundBleed() {
        val scratch = RasterPitchRecolorEngine.ScratchBuffer()
        val w = 24
        val h = 24
        val src = IntArray(w * h) { 0xFFF0F0F0.toInt() }
        for (y in 5..18) {
            src[y * w + 8] = 0xFFB0B0B0.toInt()  // ~29% ink coverage
            src[y * w + 9] = 0xFF707070.toInt()  // ~57% ink coverage
            for (x in 10..15) src[y * w + x] = 0xFF151515.toInt() // 100% ink core
        }

        val out = IntArray(w * h)
        val rec = RasterPitchRecolorEngine.recolorBoxFast(
            srcFullPixels = src,
            outFullPixels = out,
            bw = w,
            bh = h,
            bx0 = 0,
            by0 = 0,
            W = w,
            H = h,
            pitchColor = pitchRed,
            scratch = scratch,
            pitchColorLightBg = pitchRedLight,
        )
        assertTrue(rec)

        val aBg = (out[12 * w + 6] ushr 24) and 0xFF
        val aAdj = (out[12 * w + 7] ushr 24) and 0xFF
        val aLow = (out[12 * w + 8] ushr 24) and 0xFF
        val aMid = (out[12 * w + 9] ushr 24) and 0xFF
        val aCore = (out[12 * w + 12] ushr 24) and 0xFF

        assertEquals("Pure background must have 0 alpha", 0, aBg)
        assertEquals("Background pixel next to AA edge must have 0 alpha", 0, aAdj)
        assertTrue("AA ramp must be strictly monotonic (0 < $aLow < $aMid < $aCore <= 255)",
            aLow > 0 && aLow < aMid && aMid < aCore && aCore <= 255)
    }

    @Test
    fun denseKanjiCounterGap_staysDistinctAndNeverBridged() {
        val scratch = RasterPitchRecolorEngine.ScratchBuffer()
        val w = 28
        val h = 28
        val src = IntArray(w * h) { 0xFFF5F5F5.toInt() }
        // Two horizontal strokes separated by a 1px anti-aliased light counter-gap (typical of 鬱 / 警)
        for (x in 5..22) {
            src[9 * w + x] = 0xFF181818.toInt()
            src[10 * w + x] = 0xFF181818.toInt()
            src[11 * w + x] = 0xFFCCCCCC.toInt() // 1px AA white gap (~18% grey from compression/AA)
            src[12 * w + x] = 0xFF181818.toInt()
            src[13 * w + x] = 0xFF181818.toInt()
        }

        val out = IntArray(w * h)
        val rec = RasterPitchRecolorEngine.recolorBoxFast(
            srcFullPixels = src,
            outFullPixels = out,
            bw = w,
            bh = h,
            bx0 = 0,
            by0 = 0,
            W = w,
            H = h,
            pitchColor = pitchBlue,
            scratch = scratch,
            pitchColorLightBg = pitchBlueLight,
        )
        assertTrue(rec)

        val aTopStroke = (out[10 * w + 14] ushr 24) and 0xFF
        val aGap = (out[11 * w + 14] ushr 24) and 0xFF
        val aBotStroke = (out[12 * w + 14] ushr 24) and 0xFF
        assertTrue("Top stroke must be strongly recolored ($aTopStroke)", aTopStroke >= 200)
        assertTrue("Bottom stroke must be strongly recolored ($aBotStroke)", aBotStroke >= 200)
        assertTrue("1px AA counter-gap must remain open (alpha=$aGap << stroke=$aTopStroke)", aGap < 48)
    }

    @Test
    fun tightBoxWithPerimeterStrokes_neverInvertsPolarity() {
        val scratch = RasterPitchRecolorEngine.ScratchBuffer()
        val w = 24
        val h = 24
        // Simulate tight OCR box around '口': dark 2px strokes touching all 4 box edges (~46% of perimeter
        // is dark ink, which pulls perimeter mean down toward 135, while perimeter mode stays locked on white!)
        val src = IntArray(w * h) { 0xFFF5F5F5.toInt() }
        for (y in 0 until h) {
            for (x in 0 until w) {
                val onTopBot = (y in 0..1 || y in (h - 2) until h) && x in 6..(w - 7)
                val onLeftRight = (x in 0..1 || x in (w - 2) until w) && y in 6..(h - 7)
                val onCorners = (x in 2..3 || x in (w - 4)..(w - 3)) && y in 2..(h - 3) ||
                    (y in 2..3 || y in (h - 4)..(h - 3)) && x in 2..(w - 3)
                if (onTopBot || onLeftRight || onCorners) src[y * w + x] = 0xFF181818.toInt()
            }
        }

        val out = IntArray(w * h)
        val rec = RasterPitchRecolorEngine.recolorBoxFast(
            srcFullPixels = src,
            outFullPixels = out,
            bw = w,
            bh = h,
            bx0 = 0,
            by0 = 0,
            W = w,
            H = h,
            pitchColor = pitchRed,
            scratch = scratch,
            pitchColorLightBg = pitchRedLight,
        )
        assertTrue("Tight box glyph must be recolored", rec)
        // Bright white center of '口' MUST remain transparent (not inverted!)
        assertEquals("Center hole of '口' must stay transparent", 0, out[12 * w + 12])
        // Dark stroke frame touching top edge MUST be recolored
        assertTrue("Dark stroke frame must be recolored", ((out[1 * w + 12] ushr 24) and 0xFF) > 150)
    }

    @Test
    fun threeLayerWhiteGlowOnDarkHatching_recolorsOnlyInnerBlackGlyph() {
        val scratch = RasterPitchRecolorEngine.ScratchBuffer()
        val w = 32
        val h = 32
        // Outer dark hatching (L≈38), thick white glow [4..27], inner black '+' strokes
        val src = IntArray(w * h) { 0xFF262626.toInt() }
        for (y in 4..27) {
            for (x in 4..27) src[y * w + x] = 0xFFF8F8F8.toInt()
        }
        for (i in 9..22) {
            for (t in 14..17) {
                src[t * w + i] = 0xFF121212.toInt()
                src[i * w + t] = 0xFF121212.toInt()
            }
        }

        val out = IntArray(w * h)
        val rec = RasterPitchRecolorEngine.recolorBoxFast(
            srcFullPixels = src,
            outFullPixels = out,
            bw = w,
            bh = h,
            bx0 = 0,
            by0 = 0,
            W = w,
            H = h,
            pitchColor = pitchBlue,
            scratch = scratch,
            pitchColorLightBg = pitchBlueLight,
        )
        assertTrue("Inner black glyph inside white glow must be recolored", rec)
        // Outer dark hatching corners pruned to 0
        assertEquals("Outer dark hatching corner (0,0) must stay transparent", 0, out[0])
        assertEquals("Outer dark hatching corner (31,31) must stay transparent", 0, out[31 * w + 31])
        // White glow ring stays untouched
        assertEquals("White glow ring (6,16) must stay transparent", 0, out[16 * w + 6])
        // Inner black '+' stroke recolored in Heiban blue
        val center = out[16 * w + 16]
        assertTrue("Inner black stroke must be recolored", ((center ushr 24) and 0xFF) == 255)
        assertTrue("Inner stroke must be blue", (center and 0xFF) > ((center ushr 16) and 0xFF))
    }

    @Test
    fun isoluminantColoredInk_detectedAndRecolored() {
        val scratch = RasterPitchRecolorEngine.ScratchBuffer()
        val w = 24
        val h = 24
        // Neutral grey bg (135, 135, 135) L=135 vs isoluminant cyan ink (35, 178, 182) L≈135
        val bgGrey = 0xFF878787.toInt()
        val cyanInk = 0xFF23B2B6.toInt()
        val src = IntArray(w * h) { bgGrey }
        for (y in 7..16) {
            for (x in 7..16) src[y * w + x] = cyanInk
        }

        val out = IntArray(w * h)
        val rec = RasterPitchRecolorEngine.recolorBoxFast(
            srcFullPixels = src,
            outFullPixels = out,
            bw = w,
            bh = h,
            bx0 = 0,
            by0 = 0,
            W = w,
            H = h,
            pitchColor = pitchRed,
            scratch = scratch,
            pitchColorLightBg = pitchRedLight,
        )
        assertTrue("Isoluminant colored ink must be detected via RGB color distance", rec)
        assertEquals("Grey background must remain transparent", 0, out[2 * w + 2])
        val p = out[12 * w + 12]
        assertTrue("Center cyan pixel must be recolored red", ((p ushr 16) and 0xFF) > (p and 0xFF))
    }

    @Test
    fun redInkOnBeige_deHaloSrcOverEliminatesRedFringe() {
        val scratch = RasterPitchRecolorEngine.ScratchBuffer()
        val w = 24
        val h = 24
        // Warm beige paper (235, 224, 198), red ink (175, 45, 40), and 50% AA edge (205, 135, 119)
        val beige = (0xFF shl 24) or (235 shl 16) or (224 shl 8) or 198
        val redInk = (0xFF shl 24) or (175 shl 16) or (45 shl 8) or 40
        val aaEdge = (0xFF shl 24) or (205 shl 16) or (135 shl 8) or 119
        val src = IntArray(w * h) { beige }
        for (y in 6..17) {
            src[y * w + 8] = aaEdge
            for (x in 9..15) src[y * w + x] = redInk
        }

        val out = IntArray(w * h)
        val rec = RasterPitchRecolorEngine.recolorBoxFast(
            srcFullPixels = src,
            outFullPixels = out,
            bw = w,
            bh = h,
            bx0 = 0,
            by0 = 0,
            W = w,
            H = h,
            pitchColor = pitchBlue,
            scratch = scratch,
            pitchColorLightBg = pitchBlueLight,
        )
        assertTrue(rec)

        val compEdge = srcOverComposite(aaEdge, out[12 * w + 8])
        val er = (compEdge ushr 16) and 0xFF
        val eb = compEdge and 0xFF
        assertTrue("De-halo SRC_OVER on red-to-blue AA edge must eliminate red fringe (B=$eb > R=$er)", eb > er)
    }

    @Test
    fun mutedLowLuminanceLightText_noOverflowAndPreservesLuminance() {
        val scratch = RasterPitchRecolorEngine.ScratchBuffer()
        val w = 24
        val h = 24
        // Muted light-on-dark with maxL = 130 (< 160 previously triggered RGB bit-OR overflow!)
        val bg = 0xFF181818.toInt()
        val mutedInk = 0xFF828282.toInt()
        val src = IntArray(w * h) { bg }
        for (y in 6..17) {
            for (x in 6..17) src[y * w + x] = mutedInk
        }

        val out = IntArray(w * h)
        val rec = RasterPitchRecolorEngine.recolorBoxFast(
            srcFullPixels = src,
            outFullPixels = out,
            bw = w,
            bh = h,
            bx0 = 0,
            by0 = 0,
            W = w,
            H = h,
            pitchColor = pitchRed,
            scratch = scratch,
            pitchColorLightBg = pitchRedLight,
        )
        assertTrue(rec)
        val p = out[12 * w + 12]
        val a = (p ushr 24) and 0xFF
        val r = (p ushr 16) and 0xFF
        val g = (p ushr 8) and 0xFF
        val b = p and 0xFF
        assertEquals(0xFF, a)
        assertTrue("Muted Atamadaka red must have R($r) > G($g) and R($r) > B($b) with zero overflow", r > g && r > b)
    }

    @Test
    fun texturedPaperNoise_remainsTransparent() {
        val scratch = RasterPitchRecolorEngine.ScratchBuffer()
        val w = 32
        val h = 32
        val rng = Random(42)
        val src = IntArray(w * h) {
            val n = rng.nextInt(-9, 10)
            val r = (224 + n).coerceIn(0, 255)
            val g = (208 + n).coerceIn(0, 255)
            val b = (172 + n).coerceIn(0, 255)
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        for (y in 10..21) {
            for (x in 12..19) src[y * w + x] = 0xFF2A2420.toInt()
        }

        val out = IntArray(w * h)
        val rec = RasterPitchRecolorEngine.recolorBoxFast(
            srcFullPixels = src,
            outFullPixels = out,
            bw = w,
            bh = h,
            bx0 = 0,
            by0 = 0,
            W = w,
            H = h,
            pitchColor = pitchGreen,
            scratch = scratch,
            pitchColorLightBg = pitchGreenLight,
        )
        assertTrue(rec)
        var bgLeaks = 0
        for (y in 0 until h) {
            for (x in 0 until w) {
                if (x !in 11..20 || y !in 9..22) {
                    if (out[y * w + x] != 0) bgLeaks++
                }
            }
        }
        assertEquals("Noisy beige paper outside glyph must have zero leaks", 0, bgLeaks)
    }

    @Test
    fun oklabHueShift_distinctVividHuesOnPureBlackAndPureWhite_andPreservesAaLuma() {
        val scratch = RasterPitchRecolorEngine.ScratchBuffer()
        val w = 24
        val h = 24
        val pairs = listOf(
            pitchRed to pitchRedLight,
            pitchOrange to pitchOrangeLight,
            pitchGreen to pitchGreenLight,
            pitchBlue to pitchBlueLight,
        )

        // 1. Pure #000000 black text on #FFFFFF white + 50% grey AA edge (128, 128, 128)
        val srcBlack = IntArray(w * h) { 0xFFFFFFFF.toInt() }
        for (y in 6..17) {
            srcBlack[y * w + 7] = 0xFF808080.toInt()
            for (x in 8..16) srcBlack[y * w + x] = 0xFF000000.toInt()
        }
        val blackResults = pairs.map { (darkC, lightC) ->
            val out = IntArray(w * h)
            assertTrue(RasterPitchRecolorEngine.recolorBoxFast(srcBlack, out, w, h, 0, 0, w, h, darkC, scratch, pitchColorLightBg = lightC))
            val aaComp = srcOverComposite(0xFF808080.toInt(), out[12 * w + 7])
            assertTrue("AA edge luma (${luma(aaComp)}) should stay near original 128", abs(luma(aaComp) - 128) <= 18)
            out[12 * w + 12]
        }
        // All 4 pitch colors on pure #000000 must be mutually well-separated (Euclidean RGB > 45)
        for (i in blackResults.indices) {
            for (j in i + 1 until blackResults.size) {
                val c1 = blackResults[i]; val c2 = blackResults[j]
                val dist = hypot(
                    hypot((((c1 ushr 16) and 0xFF) - ((c2 ushr 16) and 0xFF)).toDouble(),
                          (((c1 ushr 8) and 0xFF) - ((c2 ushr 8) and 0xFF)).toDouble()),
                    ((c1 and 0xFF) - (c2 and 0xFF)).toDouble(),
                )
                assertTrue("Pitch hues $i and $j on #000000 must be clearly distinct (dist=$dist)", dist > 45.0)
            }
        }
        // Orange (index 1) must stay vivid orange, not dark brown
        val orangeBlack = blackResults[1]
        val oR = (orangeBlack ushr 16) and 0xFF
        val oG = (orangeBlack ushr 8) and 0xFF
        val oB = orangeBlack and 0xFF
        assertTrue("Nakadaka orange on #000 must stay vivid orange (R=$oR >= 160, R>G>B)", oR >= 160 && oR > oG && oG > oB)

        // 2. Pure #FFFFFF white text on #101010 dark bg
        val srcWhite = IntArray(w * h) { 0xFF101010.toInt() }
        for (y in 6..17) {
            for (x in 8..16) srcWhite[y * w + x] = 0xFFFFFFFF.toInt()
        }
        val whiteResults = pairs.map { (darkC, lightC) ->
            val out = IntArray(w * h)
            assertTrue(RasterPitchRecolorEngine.recolorBoxFast(srcWhite, out, w, h, 0, 0, w, h, darkC, scratch, pitchColorLightBg = lightC))
            out[12 * w + 12]
        }
        for (i in whiteResults.indices) {
            for (j in i + 1 until whiteResults.size) {
                val c1 = whiteResults[i]; val c2 = whiteResults[j]
                val dist = hypot(
                    hypot((((c1 ushr 16) and 0xFF) - ((c2 ushr 16) and 0xFF)).toDouble(),
                          (((c1 ushr 8) and 0xFF) - ((c2 ushr 8) and 0xFF)).toDouble()),
                    ((c1 and 0xFF) - (c2 and 0xFF)).toDouble(),
                )
                assertTrue("Pitch hues $i and $j on #FFF must be clearly distinct (dist=$dist)", dist > 45.0)
            }
        }
    }

    @Test
    fun coarseSaliencyPrior_prunesDisconnectedMarginClutterWithoutClippingMismatchedStrokes() {
        val scratch = RasterPitchRecolorEngine.ScratchBuffer()
        val w = 32
        val h = 32
        // Build synthetic 16x16 saliency occupying central square [4..11, 4..11]
        val raw16 = IntArray(256)
        for (y in 4..11) {
            for (x in 4..11) raw16[y * 16 + x] = 255
        }
        val sal = RasterPitchRecolorEngine.buildCoarseSaliencyFromRaw(raw16)

        val src = IntArray(w * h) { 0xFFF8F6F0.toInt() }
        // 1. Main glyph in center PLUS an exaggerated calligraphic tail extending far bottom-right [20..29] (mismatched font!)
        for (y in 9..20) {
            for (x in 9..19) src[y * w + x] = 0xFF1A1A1A.toInt()
        }
        for (d in 0..9) {
            src[(19 + d) * w + (18 + d)] = 0xFF1A1A1A.toInt()
            src[(19 + d) * w + (19 + d)] = 0xFF1A1A1A.toInt()
        }
        // 2. Disconnected grazing furigana / divider bar strictly in right margin x=30..31, y=2..9
        for (y in 2..9) {
            src[y * w + 30] = 0xFF1A1A1A.toInt()
            src[y * w + 31] = 0xFF1A1A1A.toInt()
        }

        val out = IntArray(w * h)
        val rec = RasterPitchRecolorEngine.recolorBoxFast(
            srcFullPixels = src,
            outFullPixels = out,
            bw = w,
            bh = h,
            bx0 = 0,
            by0 = 0,
            W = w,
            H = h,
            pitchColor = pitchGreen,
            scratch = scratch,
            pitchColorLightBg = pitchGreenLight,
            saliencyCore16 = sal.core,
            saliencyEnv16 = sal.env,
        )
        assertTrue(rec)
        // Connected mismatched calligraphic tail MUST be 100% preserved (never clipped!)
        assertTrue("Connected mismatched flourish pixel (27,28) must NOT be clipped", ((out[28 * w + 27] ushr 24) and 0xFF) > 180)
        // Disconnected right-margin furigana/divider bar MUST be pruned
        assertEquals("Disconnected right-margin clutter (30,5) must be pruned", 0, out[5 * w + 30])
    }

    @Test
    fun mapBoxToCropBounds_usesFloorAndCeilForTightBoxes() {
        // Unit scale: fractional left/top floors down, fractional right/bottom ceils up
        val b1 = RasterPitchRecolorEngine.mapBoxToCropBounds(
            boxLeft = 10.8f, boxTop = 5.9f, boxRight = 20.1f, boxBottom = 15.2f,
            winLeft = 100, winTop = 200, originX = 100f, originY = 200f,
            sx = 1f, sy = 1f, bw = 100, bh = 100,
        )
        assertEquals(10, b1[0])
        assertEquals(5, b1[1])
        assertEquals(21, b1[2])
        assertEquals(16, b1[3])

        // Non-unit scale (0.75f) with float origin
        val b2 = RasterPitchRecolorEngine.mapBoxToCropBounds(
            boxLeft = 10f, boxTop = 20f, boxRight = 50f, boxBottom = 60f,
            winLeft = 100, winTop = 200, originX = 100.5f, originY = 200.5f,
            sx = 0.75f, sy = 0.75f, bw = 100, bh = 100,
        )
        // (10 - 0.5)*0.75 = 7.125 -> floor = 7; (50 - 0.5)*0.75 = 37.125 -> ceil = 38
        assertEquals(7, b2[0])
        assertEquals(14, b2[1])
        assertEquals(38, b2[2])
        assertEquals(45, b2[3])

        // Completely off-crop box collapses to empty (bx1 == bx0)
        val bOff = RasterPitchRecolorEngine.mapBoxToCropBounds(
            boxLeft = -50f, boxTop = -50f, boxRight = -10f, boxBottom = -10f,
            winLeft = 100, winTop = 200, originX = 100f, originY = 200f,
            sx = 1f, sy = 1f, bw = 100, bh = 100,
        )
        assertEquals(0, bOff[2] - bOff[0])
        assertEquals(0, bOff[3] - bOff[1])
    }

    @Test
    fun paddedBox_continuesConnectedStrokeTipsWithoutBleedingOntoDisconnectedFurigana() {
        val scratch = RasterPitchRecolorEngine.ScratchBuffer()
        val bw = 52
        val bh = 48
        val src = IntArray(bw * bh) { 0xFFF8F8F8.toInt() }

        // Original tight OCR box is [10..38, 10..38] (28x28 -> pad = 28/8 = 3 -> padded [7..41, 7..41]).
        // Main glyph stroke starts inside core [16..37, 20..23] and its tip extends 3px RIGHT past x=38 to x=40!
        for (y in 20..23) {
            for (x in 16..40) src[y * bw + x] = 0xFF141414.toInt()
        }
        // Disconnected tiny furigana sits inside top padding zone y=7..8, x=18..27 (outside core y0=10!)
        for (y in 7..8) {
            for (x in 18..27) src[y * bw + x] = 0xFF141414.toInt()
        }

        val padded = RasterPitchRecolorEngine.computeSafePaddedBoxes(
            boxes = listOf(intArrayOf(10, 10, 38, 38)),
            bw = bw,
            bh = bh,
            vertical = false,
        )[0]
        val px0 = padded[0]; val py0 = padded[1]
        val pW = padded[2] - px0; val pH = padded[3] - py0
        val out = IntArray(bw * bh)

        val rec = RasterPitchRecolorEngine.recolorBoxFast(
            srcFullPixels = src,
            outFullPixels = out,
            bw = bw,
            bh = bh,
            bx0 = px0,
            by0 = py0,
            W = pW,
            H = pH,
            pitchColor = pitchOrange,
            scratch = scratch,
            pitchColorLightBg = pitchOrangeLight,
            coreX0 = padded[4],
            coreY0 = padded[5],
            coreX1 = padded[6],
            coreY1 = padded[7],
        )
        assertTrue(rec)
        // Connected stroke tip extending into right padding (x=40, y=21) MUST be colored!
        assertTrue("Connected stroke tip at (40,21) must continue cleanly", ((out[21 * bw + 40] ushr 24) and 0xFF) > 180)
        // Disconnected furigana sitting in top padding (x=22, y=7) MUST stay strictly transparent!
        assertEquals("Disconnected furigana in top padding (22,7) must stay 0", 0, out[7 * bw + 22])
    }

    @Test
    fun lineStyleConsensus_fixesAmbiguousNarrowGlyphOnWhiteGlowLineWithoutOverridingDarkPill() {
        val scratch = RasterPitchRecolorEngine.ScratchBuffer()
        val bw = 120
        val bh = 40
        // Simulate a 3-char white-glow line on dark hatching:
        // Box 0 [4..34] & Box 1 [38..68]: clear 3-layer black-in-white-glow ('重', '苦')
        // Box 2 [74..98]: narrow ambiguous glyph ('い') where dark hatching fills 65% of box (innerMode is dark!)
        val src = IntArray(bw * bh) { 0xFF222222.toInt() }
        for (bx in listOf(4, 38)) {
            for (y in 8..31) for (x in (bx + 3)..(bx + 26)) src[y * bw + x] = 0xFFF8F8F8.toInt()
            for (i in 12..27) for (t in 18..21) {
                src[t * bw + (bx + i - 4)] = 0xFF141414.toInt()
                src[i * bw + (bx + t - 4)] = 0xFF141414.toInt()
            }
        }
        // Narrow 'い' in [74..98, 4..36]: small white glow island [79..93, 10..22] with 2 thin black strokes inside
        for (y in 10..22) for (x in 79..93) src[y * bw + x] = 0xFFF8F8F8.toInt()
        for (y in 13..19) {
            src[y * bw + 82] = 0xFF141414.toInt(); src[y * bw + 83] = 0xFF141414.toInt()
            src[y * bw + 89] = 0xFF141414.toInt(); src[y * bw + 90] = 0xFF141414.toInt()
        }

        val boxes = listOf(intArrayOf(4, 4, 34, 36), intArrayOf(38, 4, 68, 36), intArrayOf(74, 4, 98, 36))
        val probes = boxes.map { b ->
            RasterPitchRecolorEngine.probeBoxStyle(src, bw, bh, b[0], b[1], b[2] - b[0], b[3] - b[1], scratch)
        }
        val prior = RasterPitchRecolorEngine.buildLineStylePrior(probes)
        assertTrue("Line consensus must detect 3-layer white-glow line", prior != null && prior.useGlow3Layer)

        val out = IntArray(bw * bh)
        val recNarrow = RasterPitchRecolorEngine.recolorBoxFast(
            srcFullPixels = src, outFullPixels = out, bw = bw, bh = bh,
            bx0 = 74, by0 = 4, W = 24, H = 32,
            pitchColor = pitchRed, scratch = scratch, pitchColorLightBg = pitchRedLight,
            linePrior = prior,
        )
        assertTrue("Ambiguous narrow 'い' must be recolored via line consensus", recNarrow)
        // Inner black stroke of 'い' (82, 16) recolored red; white glow (85, 16) untouched!
        assertTrue("Inner black stroke of 'い' must be red", ((out[16 * bw + 82] ushr 16) and 0xFF) > (out[16 * bw + 82] and 0xFF))
        assertEquals("White glow ring of 'い' (85,16) must stay transparent (not salmon!)", 0, out[16 * bw + 85])

        // Now verify a 2-layer light-paper LineStylePrior NEVER overrides a dark-pill box (あずまきよひこ)!
        val beigeLinePrior = RasterPitchRecolorEngine.LineStylePrior(
            useGlow3Layer = false, isLightText = false,
            bgR = 230, bgG = 220, bgB = 195, bgLum = 220,
            inkR = 35, inkG = 30, inkB = 25, inkLum = 31,
        )
        val pillW = 24; val pillH = 24
        val pillSrc = IntArray(pillW * pillH) { 0xFF322820.toInt() } // dark brown pill L≈42
        for (y in 7..16) for (x in 8..15) pillSrc[y * pillW + x] = 0xFFF4EFE6.toInt() // white kanji inside pill
        val pillOut = IntArray(pillW * pillH)
        assertTrue(
            RasterPitchRecolorEngine.recolorBoxFast(
                srcFullPixels = pillSrc, outFullPixels = pillOut, bw = pillW, bh = pillH,
                bx0 = 0, by0 = 0, W = pillW, H = pillH,
                pitchColor = pitchBlue, scratch = scratch, pitchColorLightBg = pitchBlueLight,
                linePrior = beigeLinePrior,
            ),
        )
        assertEquals("Dark pill background (2,2) must stay transparent (not inverted!)", 0, pillOut[2 * pillW + 2])
        assertTrue("White text inside dark pill (12,12) must be recolored blue", (pillOut[12 * pillW + 12] and 0xFF) > ((pillOut[12 * pillW + 12] ushr 16) and 0xFF))
    }

    @Test
    fun whiteGlowExteriorMoat_prunesDarkBackgroundUnderneathGlyph() {
        val scratch = RasterPitchRecolorEngine.ScratchBuffer()
        val w = 32; val h = 36
        // Simulate Case 06 'づ': thin black stroke in [9..22, 10..19] enclosed by white glow [4..27, 4..23],
        // with a giant dark background block filling the ENTIRE lower third [0..31, 24..35] underneath!
        val src = IntArray(w * h) { 0xFF202020.toInt() }
        for (y in 4..23) for (x in 4..27) src[y * w + x] = 0xFFF8F8F8.toInt()
        for (y in 10..12) for (x in 9..22) src[y * w + x] = 0xFF141414.toInt()
        for (y in 12..19) for (x in 20..22) src[y * w + x] = 0xFF141414.toInt()

        val glowLinePrior = RasterPitchRecolorEngine.LineStylePrior(
            useGlow3Layer = true, isLightText = false,
            bgR = 248, bgG = 248, bgB = 248, bgLum = 248,
            inkR = 20, inkG = 20, inkB = 20, inkLum = 20,
        )
        val out = IntArray(w * h)
        val rec = RasterPitchRecolorEngine.recolorBoxFast(
            srcFullPixels = src, outFullPixels = out, bw = w, bh = h,
            bx0 = 0, by0 = 0, W = w, H = h,
            pitchColor = pitchGreen, scratch = scratch, pitchColorLightBg = pitchGreenLight,
            linePrior = glowLinePrior,
        )
        assertTrue(rec)
        // Inner black glyph stroke recolored green
        assertTrue("Inner stroke (15,11) must be recolored green", ((out[11 * w + 15] ushr 24) and 0xFF) == 255)
        // Entire dark background block underneath (y=25..34) MUST be pruned to 0 by white-glow moat!
        var underBleed = 0
        for (y in 25..34) for (x in 4..27) if (out[y * w + x] != 0) underBleed++
        assertEquals("Dark background block underneath white glow must have zero bleed", 0, underBleed)
    }

    @Test
    fun zeroCoreSaliencyBorderComponent_prunesDisconnectedBackgroundWithoutClippingCoreStroke() {
        val scratch = RasterPitchRecolorEngine.ScratchBuffer()
        val w = 32; val h = 32
        // Central glyph saliency occupying [4..11, 4..11] in 16x16 grid
        val raw16 = IntArray(256)
        for (y in 4..11) for (x in 4..11) raw16[y * 16 + x] = 255
        val sal = RasterPitchRecolorEngine.buildCoarseSaliencyFromRaw(raw16)

        val src = IntArray(w * h) { 0xFFF6F6F6.toInt() }
        // Core glyph stroke in center [10..21, 10..21]
        for (y in 10..21) for (x in 10..21) src[y * w + x] = 0xFF181818.toInt()
        // Disconnected border-hugging background patch on right edge [27..31, 10..22] (salCore == 0, even if salEnv > 30!)
        for (y in 10..22) for (x in 27..31) src[y * w + x] = 0xFF181818.toInt()

        val out = IntArray(w * h)
        val rec = RasterPitchRecolorEngine.recolorBoxFast(
            srcFullPixels = src, outFullPixels = out, bw = w, bh = h,
            bx0 = 0, by0 = 0, W = w, H = h,
            pitchColor = pitchBlue, scratch = scratch, pitchColorLightBg = pitchBlueLight,
            saliencyCore16 = sal.core, saliencyEnv16 = sal.env,
        )
        assertTrue(rec)
        assertEquals("Core glyph center (15,15) must stay fully recolored", 255, (out[15 * w + 15] ushr 24) and 0xFF)
        assertEquals("Disconnected zero-core-saliency right-edge patch (29,16) must be pruned", 0, out[16 * w + 29])
    }

    @Test
    fun boldWhitePopGlyphOnDarkBackground_neverMisclassifiedAsThreeLayerGlow() {
        val scratch = RasterPitchRecolorEngine.ScratchBuffer()
        val w = 44; val h = 44
        // Regression test from blind holdout validation (V03 'ぎゃっ' & V05 'ファイアパンチ'):
        // Bold solid white pop glyph filling ~45% of box on dark grey background (L=60) with black outline (L=18).
        val src = IntArray(w * h) { 0xFF3C3C3C.toInt() }
        // Black outline around bold white bars
        for (y in 8..35) for (x in 6..37) {
            val onTop = y in 8..18 && x in 6..37
            val onMid = y in 23..33 && x in 8..35
            val onDiag = (y in 10..34) && (x in (18 + (y - 10) / 3)..(24 + (y - 10) / 3))
            if (onTop || onMid || onDiag) src[y * w + x] = 0xFF121212.toInt()
        }
        // Bold white inner strokes (no black strokes trapped inside!)
        for (y in 10..33) for (x in 8..35) {
            val onTop = y in 10..16 && x in 8..35
            val onMid = y in 25..31 && x in 10..33
            val onDiag = (y in 11..32) && (x in (20 + (y - 11) / 3)..(22 + (y - 11) / 3))
            if (onTop || onMid || onDiag) src[y * w + x] = 0xFFFAFAFA.toInt()
        }

        val probe = RasterPitchRecolorEngine.probeBoxStyle(src, w, h, 0, 0, w, h, scratch)
        assertTrue(probe.valid)
        assertFalse("Bold white-on-dark pop glyph must NOT vote useGlow3Layer", probe.useGlow3Layer)
        assertTrue("Bold white-on-dark pop glyph must detect isLightText=true", probe.isLightText)

        val out = IntArray(w * h)
        val rec = RasterPitchRecolorEngine.recolorBoxFast(
            srcFullPixels = src, outFullPixels = out, bw = w, bh = h,
            bx0 = 0, by0 = 0, W = w, H = h,
            pitchColor = pitchRed, scratch = scratch, pitchColorLightBg = pitchRedLight,
        )
        assertTrue("Bold white pop glyph must be recolored (never erased!)", rec)
        // White bar center (20, 13) recolored red; dark grey background (2, 2) untouched
        val p = out[13 * w + 20]
        assertEquals(255, (p ushr 24) and 0xFF)
        assertTrue("White stroke must be recolored Atamadaka red", ((p ushr 16) and 0xFF) > (p and 0xFF))
        assertEquals("Dark background (2,2) must stay transparent", 0, out[2 * w + 2])
    }

    @Test
    fun scratchBuffer_growsGracefullyForLargeBuffers() {
        val scratch = RasterPitchRecolorEngine.ScratchBuffer()
        val needed = 10_000
        scratch.ensureCapacity(needed)
        assertTrue(scratch.lum.size >= needed)
        assertTrue(scratch.mask.size >= needed)
    }

    @Test
    fun tightUnionRegion_producesBitExactParityWithFullFrameRecolor() {
        val bw = 240
        val bh = 160
        // Large capture window with noisy background outside the text strip
        val rng = Random(1337)
        val fullSrc = IntArray(bw * bh) {
            val v = rng.nextInt(40, 220)
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }

        // Line 0: two adjacent dark-on-light boxes in [60..118, 40..68] (with overlapping padding zones + stroke tip)
        for (y in 34..74) {
            for (x in 54..124) fullSrc[y * bw + x] = 0xFFF6F6F6.toInt()
        }
        // Box 0 [60..86, 40..68] with stroke extending 2px left into padding
        for (y in 48..58) for (x in 58..82) fullSrc[y * bw + x] = 0xFF141414.toInt()
        // Box 1 [90..116, 40..68] with stroke extending 2px right into padding
        for (y in 46..60) for (x in 94..118) fullSrc[y * bw + x] = 0xFF141414.toInt()

        // Line 1: 3-layer white-glow line on dark hatching in [64..132, 82..114]
        for (y in 76..120) {
            for (x in 58..138) fullSrc[y * bw + x] = 0xFF202020.toInt()
        }
        for (bx in listOf(64, 100)) {
            for (y in 86..109) for (x in (bx + 3)..(bx + 26)) fullSrc[y * bw + x] = 0xFFF8F8F8.toInt()
            for (i in 10..23) for (t in 14..17) {
                fullSrc[(82 + t) * bw + (bx + i)] = 0xFF121212.toInt()
                fullSrc[(82 + i) * bw + (bx + t)] = 0xFF121212.toInt()
            }
        }

        val line0Boxes = listOf(
            RasterPitchRecolorEngine.PendingBox(intArrayOf(60, 40, 86, 68), pitchRed, pitchRedLight, null, vertical = false),
            RasterPitchRecolorEngine.PendingBox(intArrayOf(90, 40, 116, 68), pitchBlue, pitchBlueLight, null, vertical = false),
        )
        val line1Boxes = listOf(
            RasterPitchRecolorEngine.PendingBox(intArrayOf(64, 82, 94, 114), pitchGreen, pitchGreenLight, null, vertical = false),
            RasterPitchRecolorEngine.PendingBox(intArrayOf(100, 82, 130, 114), pitchOrange, pitchOrangeLight, null, vertical = false),
        )
        val raw0 = line0Boxes.map { it.bounds }
        val raw1 = line1Boxes.map { it.bounds }
        val prepared = listOf(
            RasterPitchRecolorEngine.PreparedLineGroup(
                line0Boxes, raw0, RasterPitchRecolorEngine.computeSafePaddedBoxes(raw0, bw, bh, vertical = false),
            ),
            RasterPitchRecolorEngine.PreparedLineGroup(
                line1Boxes, raw1, RasterPitchRecolorEngine.computeSafePaddedBoxes(raw1, bw, bh, vertical = false),
            ),
        )

        assertNull(RasterPitchRecolorEngine.computeTightUnionBounds(emptyList(), bw, bh))
        val union = RasterPitchRecolorEngine.computeTightUnionBounds(prepared, bw, bh)
        assertNotNull(union)
        val uX0 = union!![0]; val uY0 = union[1]; val uX1 = union[2]; val uY1 = union[3]
        val uW = uX1 - uX0; val uH = uY1 - uY0
        assertTrue("Tight union (${uW}x${uH}) must be much smaller than full frame (${bw}x${bh})", uW * uH * 3 < bw * bh)

        // 1. Reference full-frame recolor (origin 0,0, stride bw)
        val fullOut = IntArray(bw * bh)
        val drawnFull = RasterPitchRecolorEngine.recolorPreparedLineGroups(
            srcSub = fullSrc,
            outSub = fullOut,
            uX0 = 0,
            uY0 = 0,
            uW = bw,
            uH = bh,
            preparedGroups = prepared,
            scratch = RasterPitchRecolorEngine.ScratchBuffer(),
            saliencyLookup = { null },
        )
        assertTrue("Full-frame path must recolor pixels", drawnFull)
        assertTrue(fullOut.any { it != 0 })

        // 2. Optimized tight-union sub-region recolor + blit back into (bw x bh)
        val subSrc = IntArray(uW * uH)
        for (y in 0 until uH) {
            System.arraycopy(fullSrc, (uY0 + y) * bw + uX0, subSrc, y * uW, uW)
        }
        val subOut = IntArray(uW * uH)
        val drawnSub = RasterPitchRecolorEngine.recolorPreparedLineGroups(
            srcSub = subSrc,
            outSub = subOut,
            uX0 = uX0,
            uY0 = uY0,
            uW = uW,
            uH = uH,
            preparedGroups = prepared,
            scratch = RasterPitchRecolorEngine.ScratchBuffer(),
            saliencyLookup = { null },
        )
        assertTrue("Tight-union path must recolor pixels", drawnSub)

        val unionBlittedOut = IntArray(bw * bh)
        for (y in 0 until uH) {
            System.arraycopy(subOut, y * uW, unionBlittedOut, (uY0 + y) * bw + uX0, uW)
        }
        assertArrayEquals("Tight-union overlay output must be 100% bit-exact with full-frame output", fullOut, unionBlittedOut)
    }
}

