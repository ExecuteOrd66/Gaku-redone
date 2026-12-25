package app.gaku.overlay

import app.gaku.cards.Hatsuon
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt

class OklabContrastEngineTest {

    // ---------------------------------------------------------------------------------------------
    // 1. sRGB <-> Oklab roundtrip conversion precision
    // ---------------------------------------------------------------------------------------------

    @Test
    fun srgbToOklabAndBack_roundtripsWithQuantizationPrecision() {
        val testColors = listOf(
            0xFFFFFFFF.toInt(), // White
            0xFF000000.toInt(), // Black
            0xFFFF0000.toInt(), // Pure Red
            0xFF00FF00.toInt(), // Pure Green
            0xFF0000FF.toInt(), // Pure Blue
            0xFF808080.toInt(), // Mid Gray
            0xFF3498DB.toInt(), // Heiban blue
            0xFFE74C3C.toInt(), // Atamadaka red
            0xFFE67E22.toInt(), // Nakadaka orange
            0xFF2ECC71.toInt(), // Odaka green
            0xFF15181D.toInt(), // Dark pill background
            0xFFFAF8F5.toInt(), // Light pill background
        )

        for (color in testColors) {
            val aOrig = (color ushr 24) and 0xFF
            val rOrig = (color ushr 16) and 0xFF
            val gOrig = (color ushr 8) and 0xFF
            val bOrig = color and 0xFF

            val oklab = OklabContrastEngine.srgbToOklab(color)
            val recovered = OklabContrastEngine.oklabToSrgb(oklab)

            val aRec = (recovered ushr 24) and 0xFF
            val rRec = (recovered ushr 16) and 0xFF
            val gRec = (recovered ushr 8) and 0xFF
            val bRec = recovered and 0xFF

            assertEquals("Alpha channel must be preserved", aOrig, aRec)
            assertTrue(
                "Red channel $rOrig vs $rRec exceeded tolerance for color ${Integer.toHexString(color)}",
                abs(rOrig - rRec) <= 1,
            )
            assertTrue(
                "Green channel $gOrig vs $gRec exceeded tolerance for color ${Integer.toHexString(color)}",
                abs(gOrig - gRec) <= 1,
            )
            assertTrue(
                "Blue channel $bOrig vs $bRec exceeded tolerance for color ${Integer.toHexString(color)}",
                abs(bOrig - bRec) <= 1,
            )
        }
    }

    @Test
    fun oklabCoordinates_matchPerceptualBounds() {
        // Pure white: L should be ~1.0, chroma ~ 0
        val white = OklabContrastEngine.srgbToOklab(255, 255, 255)
        assertEquals(1.0f, white.l, 0.005f)
        assertEquals(0.0f, white.a, 0.005f)
        assertEquals(0.0f, white.b, 0.005f)

        // Pure black: L should be ~0.0, chroma ~ 0
        val black = OklabContrastEngine.srgbToOklab(0, 0, 0)
        assertEquals(0.0f, black.l, 0.001f)
        assertEquals(0.0f, black.a, 0.001f)
        assertEquals(0.0f, black.b, 0.001f)

        // Mid gray 128: perceptual L is around 0.599 in Oklab
        val gray = OklabContrastEngine.srgbToOklab(128, 128, 128)
        assertTrue("Mid-gray L (${gray.l}) should be between 0.55 and 0.65", gray.l in 0.55f..0.65f)
        assertEquals(0.0f, gray.a, 0.005f)
        assertEquals(0.0f, gray.b, 0.005f)

        // Linear RGB roundtrip precision
        val linearR = 0.65f
        val linearG = 0.25f
        val linearB = 0.85f
        val okLinear = OklabContrastEngine.linearRgbToOklab(linearR, linearG, linearB)
        val (backR, backG, backB) = OklabContrastEngine.oklabToLinearRgb(okLinear.l, okLinear.a, okLinear.b)
        assertEquals(linearR, backR, 0.0001f)
        assertEquals(linearG, backG, 0.0001f)
        assertEquals(linearB, backB, 0.0001f)
    }

    // ---------------------------------------------------------------------------------------------
    // 2. Minimum contrast delta L >= 0.65 and pitch accent lightness boosting for dark mode
    // ---------------------------------------------------------------------------------------------

    @Test
    fun minimumContrastEnforcement_guaranteesDeltaLAtLeast065() {
        val darkBg = 0xFF15181D.toInt() // Dark background, L ~ 0.21
        val bgL = OklabContrastEngine.getLightness(darkBg)

        // Low-contrast text on dark background (L ~ 0.45, delta L ~ 0.24 < 0.65)
        val lowContrastText = 0xFF4A6572.toInt()
        val curDelta = OklabContrastEngine.getContrastDeltaL(lowContrastText, darkBg)
        assertTrue("Initial contrast delta ($curDelta) should be < 0.65", curDelta < 0.65f)
        assertFalse(OklabContrastEngine.hasSufficientContrast(lowContrastText, darkBg))

        // Enforce contrast
        val enforcedText = OklabContrastEngine.enforceContrast(lowContrastText, darkBg, minDeltaL = 0.65f)
        val enforcedDelta = OklabContrastEngine.getContrastDeltaL(enforcedText, darkBg)
        assertTrue(
            "Enforced contrast delta ($enforcedDelta) must be >= 0.65",
            enforcedDelta >= 0.65f - 0.01f,
        )
        assertTrue(OklabContrastEngine.hasSufficientContrast(enforcedText, darkBg))

        // High contrast text (e.g. pure white L ~ 1.0) remains untouched
        val white = 0xFFFFFFFF.toInt()
        val untouched = OklabContrastEngine.enforceContrast(white, darkBg)
        assertEquals(white, untouched)
    }

    @Test
    fun pitchAccentLightnessBoosting_forDarkMode_boostsHeibanBlueAndAllCategories() {
        // Dark-mode Heiban blue boosted to clear sky blue/cyan L >= 0.80
        val heibanBoosted = OklabContrastEngine.boostPitchColor(Hatsuon.Pattern.HEIBAN, dark = true)
        val heibanL = OklabContrastEngine.getLightness(heibanBoosted)
        assertTrue(
            "Heiban blue in dark mode must be boosted to L >= 0.80 (got $heibanL)",
            heibanL >= 0.80f,
        )

        // Verify Atamadaka (red) boosted in dark mode
        val atamadakaBoosted = OklabContrastEngine.boostPitchColor(Hatsuon.Pattern.ATAMADAKA, dark = true)
        val atamadakaL = OklabContrastEngine.getLightness(atamadakaBoosted)
        assertTrue("Atamadaka red in dark mode must have L >= 0.80 (got $atamadakaL)", atamadakaL >= 0.80f)

        // Verify Nakadaka (orange) boosted in dark mode
        val nakadakaBoosted = OklabContrastEngine.boostPitchColor(Hatsuon.Pattern.NAKADAKA, dark = true)
        val nakadakaL = OklabContrastEngine.getLightness(nakadakaBoosted)
        assertTrue("Nakadaka orange in dark mode must have L >= 0.80 (got $nakadakaL)", nakadakaL >= 0.80f)

        // Verify Odaka (green) boosted in dark mode
        val odakaBoosted = OklabContrastEngine.boostPitchColor(Hatsuon.Pattern.ODAKA, dark = true)
        val odakaL = OklabContrastEngine.getLightness(odakaBoosted)
        assertTrue("Odaka green in dark mode must have L >= 0.80 (got $odakaL)", odakaL >= 0.80f)

        // Verify boostLightness utility
        val unboostedIndigo = 0xFF283593.toInt() // Dark indigo, L ~ 0.32
        val boostedIndigo = OklabContrastEngine.boostLightness(unboostedIndigo, minL = 0.80f)
        val boostedIndigoL = OklabContrastEngine.getLightness(boostedIndigo)
        assertTrue("boostLightness must boost indigo to L >= 0.80 (got $boostedIndigoL)", boostedIndigoL >= 0.80f)
    }

    // ---------------------------------------------------------------------------------------------
    // 3. Background complexity metric (sigma) adapts pill opacity and border styling
    // ---------------------------------------------------------------------------------------------

    @Test
    fun backgroundComplexity_calculatesLightnessAndSigmaAccurately() {
        val total = 400
        // 1. Flat background: zero variance
        val flatPixels = IntArray(total) { 0xFF202020.toInt() }
        val flatStats = OklabContrastEngine.analyzePixels(flatPixels)
        assertEquals(0.0f, flatStats.sigma, 0.001f)
        assertTrue("Flat dark background isDark must be true", flatStats.isDark)
        assertFalse("Flat background must not be flagged complex", OklabContrastEngine.isComplexBackground(flatStats))

        // 2. High-complexity texture: checkerboard / high contrast noise
        val complexPixels = IntArray(total) { idx ->
            if (idx % 2 == 0) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }
        val complexStats = OklabContrastEngine.analyzePixels(complexPixels)
        assertTrue("Checkerboard texture sigma (${complexStats.sigma}) must be > 0.40", complexStats.sigma > 0.40f)
        assertTrue(
            "High noise texture must exceed complexity threshold (0.18)",
            OklabContrastEngine.isComplexBackground(complexStats),
        )
    }

    @Test
    fun pillOpacity_scalesDynamicallyFromFlatToComplex() {
        // Flat background (sigma = 0) -> minimum opacity 0.82
        val flatOpacity = OklabContrastEngine.calculatePillOpacity(0.0f)
        assertEquals(0.82f, flatOpacity, 0.001f)
        assertEquals((0.82f * 255f).toInt(), OklabContrastEngine.calculatePillAlpha(0.0f))

        // Complex background at threshold (sigma = 0.18) -> maximum opacity 0.98
        val thresholdOpacity = OklabContrastEngine.calculatePillOpacity(0.18f)
        assertEquals(0.98f, thresholdOpacity, 0.001f)

        // Extreme noise (sigma >= 0.30) -> clamped at 0.98
        val highNoiseOpacity = OklabContrastEngine.calculatePillOpacity(0.40f)
        assertEquals(0.98f, highNoiseOpacity, 0.001f)
        assertEquals((0.98f * 255f).roundToInt(), OklabContrastEngine.calculatePillAlpha(0.40f))

        // Mid complexity (sigma = 0.09, halfway between 0 and 0.18) -> halfway between 0.82 and 0.98 (0.90)
        val midOpacity = OklabContrastEngine.calculatePillOpacity(0.09f)
        assertEquals(0.90f, midOpacity, 0.005f)
    }

    @Test
    fun computePillStyle_adaptsBordersAndHalosBasedOnComplexity() {
        val flatStats = OklabContrastEngine.BackgroundStats(meanL = 0.20f, sigma = 0.02f)
        val noisyStats = OklabContrastEngine.BackgroundStats(meanL = 0.20f, sigma = 0.25f)

        // Flat background pill style:
        val flatStyle = OklabContrastEngine.computePillStyle(
            stats = flatStats,
            pitchColor = 0xFF3498DB.toInt(),
            pitchPattern = Hatsuon.Pattern.HEIBAN,
            dark = true,
            density = 2f,
        )
        // Opacity around 0.82 -> alpha in 205..215
        val flatAlpha = (flatStyle.bgColor ushr 24) and 0xFF
        assertTrue("Flat pill alpha ($flatAlpha) should reflect ~0.82 opacity", flatAlpha in 205..215)
        assertFalse("Flat background should not require text halo", flatStyle.hasHalo)
        assertEquals("Flat background border width is 1.0 * density", 2.0f, flatStyle.borderWidth, 0.001f)

        // Complex background pill style:
        val noisyStyle = OklabContrastEngine.computePillStyle(
            stats = noisyStats,
            pitchColor = 0xFF3498DB.toInt(),
            pitchPattern = Hatsuon.Pattern.HEIBAN,
            dark = true,
            density = 2f,
        )
        // Opacity 0.98 -> alpha ~ 250
        val noisyAlpha = (noisyStyle.bgColor ushr 24) and 0xFF
        assertTrue("Noisy pill alpha ($noisyAlpha) should reflect ~0.98 opacity", noisyAlpha >= 249)
        assertTrue("Complex background must activate text halo", noisyStyle.hasHalo)
        assertEquals("Complex background border width is 1.5 * density", 3.0f, noisyStyle.borderWidth, 0.001f)
        assertEquals("Complex background halo radius is 2.0 * density", 4.0f, noisyStyle.haloRadius, 0.001f)

        // Both styles must enforce text contrast against pill background
        val flatDelta = OklabContrastEngine.getContrastDeltaL(flatStyle.textColor, flatStyle.bgColor)
        assertTrue("Flat style text contrast delta ($flatDelta) must be >= 0.65", flatDelta >= 0.65f - 0.01f)

        val noisyDelta = OklabContrastEngine.getContrastDeltaL(noisyStyle.textColor, noisyStyle.bgColor)
        assertTrue("Noisy style text contrast delta ($noisyDelta) must be >= 0.65", noisyDelta >= 0.65f - 0.01f)
    }

    // ---------------------------------------------------------------------------------------------
    // 4. Pitch-recolor SRC_OVER compositing, LUT accuracy, and alpha-aware bright-bg contrast
    // ---------------------------------------------------------------------------------------------

    @Test
    fun srgbToLinearLut_matchesExactLightnessAcrossAllGrayLevels() {
        for (v in 0..255) {
            val c = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            val oklab = OklabContrastEngine.srgbToOklab(c)
            val fastL = OklabContrastEngine.getLightness(c)
            assertEquals("Fast getLightness must match srgbToOklab.l for gray=$v", oklab.l, fastL, 1e-6f)
        }
    }

    @Test
    fun compositeSrcOverAndAnalyzer_detectsPitchRecolorStrokesAndRaisesStats() {
        val count = 1600
        // Dark flat VN textbox backdrop (L ~ 0.27)
        val bgPixels = IntArray(count) { 0xFF282828.toInt() }

        // 1. Transparent overlay -> no overlay hit, zero variance
        val emptyOverlay = IntArray(count) { 0x00000000 }
        val clean = OklabContrastEngine.analyzeCompositedPixels(bgPixels, emptyOverlay)
        assertFalse("Transparent overlay must not flag hasOverlayPixels", clean.hasOverlayPixels)
        assertEquals(0.0f, clean.stats.sigma, 0.001f)

        // 2. Sub-threshold alpha (23 < 24) -> still no overlay hit
        val faintOverlay = IntArray(count) { idx -> if (idx == 17) 0x17FF5A43 else 0 }
        val faint = OklabContrastEngine.analyzeCompositedPixels(bgPixels, faintOverlay)
        assertFalse("Alpha below 24 must not flag hasOverlayPixels", faint.hasOverlayPixels)

        // 3. Single thin pitch-recolored stroke pixel (alpha = 24) at a non-strided index -> detected!
        val thinStrokeOverlay = IntArray(count) { idx -> if (idx == 17) 0x18FF5A43 else 0 }
        val thinHit = OklabContrastEngine.analyzeCompositedPixels(bgPixels, thinStrokeOverlay)
        assertTrue("Even a single pitch-recolored pixel with alpha >= 24 must be detected", thinHit.hasOverlayPixels)

        // 4. Realistic 2D pitch-recolored kanji strokes (40x40 pill overlapping Line 1 kanji bottom)
        val recolorOverlay = IntArray(count) { idx ->
            val x = idx % 40
            val y = idx / 40
            when {
                y < 14 && (x in 4..10 || x in 20..26 || y in 8..11) -> 0xE8FFA199.toInt() // Atamadaka kanji stroke
                y < 14 && x in 30..36 -> 0xF029E3FF.toInt() // Heiban kanji stroke
                else -> 0x00000000
            }
        }
        val composited = OklabContrastEngine.analyzeCompositedPixels(bgPixels, recolorOverlay)
        assertTrue("Recolored strokes must flag hasOverlayPixels", composited.hasOverlayPixels)
        assertTrue(
            "Composited meanL (${composited.stats.meanL}) must increase above raw backdrop (${clean.stats.meanL})",
            composited.stats.meanL > clean.stats.meanL + 0.08f,
        )
        assertTrue(
            "Composited sigma (${composited.stats.sigma}) must capture stroke contrast variance",
            composited.stats.sigma > OklabContrastEngine.COMPLEXITY_SIGMA_THRESHOLD,
        )

        // 5. Mismatched dimensions fallback (analyzeCompositedRegions)
        val scaled = OklabContrastEngine.analyzeCompositedRegions(
            bgPixels = bgPixels,
            bgW = 40,
            bgH = 40,
            overlayPixels = IntArray(20 * 20) { if (it % 2 == 0) 0xE029E3FF.toInt() else 0 },
            ovW = 20,
            ovH = 20,
        )
        assertTrue(scaled.hasOverlayPixels)
        assertTrue(scaled.stats.meanL > clean.stats.meanL + 0.10f)
    }

    @Test
    fun computePillStyle_enforcesTrueAlphaCompositedContrastAcrossBrightBackgroundsAndAllPatterns() {
        val patterns = listOf(
            Hatsuon.Pattern.ATAMADAKA to RubyAligner.pitchColor(Hatsuon.Pattern.ATAMADAKA, dark = true),
            Hatsuon.Pattern.NAKADAKA to RubyAligner.pitchColor(Hatsuon.Pattern.NAKADAKA, dark = true),
            Hatsuon.Pattern.ODAKA to RubyAligner.pitchColor(Hatsuon.Pattern.ODAKA, dark = true),
            Hatsuon.Pattern.HEIBAN to RubyAligner.pitchColor(Hatsuon.Pattern.HEIBAN, dark = true),
            Hatsuon.Pattern.UNKNOWN to 0,
        )
        val meanLevels = floatArrayOf(0.0f, 0.20f, 0.50f, 0.70f, 0.85f, 1.0f)

        for (meanL in meanLevels) {
            val stats = OklabContrastEngine.BackgroundStats(meanL = meanL, sigma = 0.0f)
            for ((pattern, rawColor) in patterns) {
                val style = OklabContrastEngine.computePillStyle(
                    stats = stats,
                    pitchColor = rawColor,
                    pitchPattern = pattern,
                    dark = true,
                    density = 2f,
                )
                val compositedBg = OklabContrastEngine.compositePillOverMeanLightness(style.bgColor, meanL)
                val realDeltaL = OklabContrastEngine.getContrastDeltaL(style.textColor, compositedBg)
                assertTrue(
                    "True on-screen composited delta L ($realDeltaL) must be >= 0.65 for pattern=$pattern over meanL=$meanL",
                    realDeltaL >= OklabContrastEngine.MIN_CONTRAST_DELTA_L - 0.005f,
                )
                val baseDeltaL = OklabContrastEngine.getContrastDeltaL(style.textColor, style.bgColor)
                assertTrue(
                    "Base pill delta L ($baseDeltaL) must also be >= 0.65 for pattern=$pattern over meanL=$meanL",
                    baseDeltaL >= OklabContrastEngine.MIN_CONTRAST_DELTA_L - 0.005f,
                )
            }
        }

        // Bright white background boosts dark-pill opacity smoothly up to MAX_PILL_OPACITY (~250)
        val brightWhiteStyle = OklabContrastEngine.computePillStyle(
            stats = OklabContrastEngine.BackgroundStats(meanL = 1.0f, sigma = 0.0f),
            pitchColor = RubyAligner.pitchColor(Hatsuon.Pattern.ATAMADAKA, dark = true),
            pitchPattern = Hatsuon.Pattern.ATAMADAKA,
            dark = true,
            density = 2f,
        )
        val whiteAlpha = (brightWhiteStyle.bgColor ushr 24) and 0xFF
        assertTrue("Bright white background must boost pill alpha ($whiteAlpha) to >= 249", whiteAlpha >= 249)

        // Elevated complexity (e.g. pitch-recolor / adjacent-line overlap) forces near-opaque pill, 0xE6 border, and halo
        val overlapStats = OklabContrastEngine.BackgroundStats(
            meanL = 0.72f,
            sigma = OklabContrastEngine.COMPLEXITY_SIGMA_THRESHOLD,
        )
        val overlapStyle = OklabContrastEngine.computePillStyle(
            stats = overlapStats,
            pitchColor = RubyAligner.pitchColor(Hatsuon.Pattern.HEIBAN, dark = true),
            pitchPattern = Hatsuon.Pattern.HEIBAN,
            dark = true,
            density = 3f,
        )
        assertTrue("Overlap pill alpha must be >= 249", ((overlapStyle.bgColor ushr 24) and 0xFF) >= 249)
        assertEquals("Overlap border alpha must be 0xE6", 0xE6, (overlapStyle.borderColor ushr 24) and 0xFF)
        assertEquals("Overlap border width must be 1.5 * density", 4.5f, overlapStyle.borderWidth, 0.001f)
        assertTrue("Overlap style must activate text halo", overlapStyle.hasHalo)
        assertEquals("Overlap halo radius must be 2.0 * density", 6.0f, overlapStyle.haloRadius, 0.001f)
    }
}
