package app.gaku.overlay

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import app.gaku.cards.Hatsuon
import app.gaku.ui.Palette
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Oklab adaptive high-contrast furigana engine.
 *
 * Implements perceptual color math in the Oklab color space (Björn Ottosson, 2020)
 * to guarantee WCAG / APCA accessibility and maximum furigana readability over
 * arbitrary background imagery (e.g. manga screen tones, anime hair, fountain water, textures).
 *
 * Capabilities:
 * - Exact sRGB <-> Oklab perceptual color conversions.
 * - Local background & complexity analyzer (mean lightness and standard deviation sigma).
 * - Minimum perceptual contrast enforcement (delta L >= 0.65 for small text).
 * - Dark-mode pitch accent color boosting (Heiban blue/indigo L~0.50 -> L~0.85 clear sky blue/cyan,
 *   Atamadaka red, Nakadaka orange, and Odaka green boosted to vibrant readable tones).
 * - Dynamic pill background opacity scaling from 0.82 (flat) to 0.98 (noisy/complex) to prevent bleed-through.
 * - Contrasting pill borders with boosted pitch accent color and text halos on complex backgrounds.
 */
object OklabContrastEngine {

    const val MIN_CONTRAST_DELTA_L = 0.65f
    const val MIN_PILL_OPACITY = 0.82f
    const val MAX_PILL_OPACITY = 0.98f
    const val COMPLEXITY_SIGMA_THRESHOLD = 0.18f
    const val TARGET_DARK_MODE_TEXT_L = 0.85f
    const val DEFAULT_DARK_PILL_BG = 0xFF15181D.toInt()

    /**
     * Color representation in the Oklab color space.
     * @param l Perceptual lightness in [0.0, 1.0].
     * @param a Green-red opponent axis (negative is green, positive is red).
     * @param b Blue-yellow opponent axis (negative is blue, positive is yellow).
     * @param alpha Normalized alpha in [0.0, 1.0].
     */
    data class Oklab(
        val l: Float,
        val a: Float,
        val b: Float,
        val alpha: Float = 1f,
    )

    /**
     * Background statistics extracted by the local complexity analyzer.
     * @param meanL Mean perceptual lightness in [0.0, 1.0].
     * @param sigma Standard deviation of lightness in [0.0, 1.0] representing texture complexity/noise.
     * @param isDark True if background is dark (meanL < 0.50).
     */
    data class BackgroundStats(
        val meanL: Float,
        val sigma: Float,
        val isDark: Boolean = meanL < 0.5f,
    )

    /**
     * Dynamically styled parameters for drawing high-contrast furigana pills.
     */
    data class PillStyle(
        val bgColor: Int,
        val borderColor: Int,
        val borderWidth: Float,
        val textColor: Int,
        val hasHalo: Boolean,
        val haloColor: Int,
        val haloRadius: Float,
    )

    // ---------------------------------------------------------------------------------------------
    // sRGB <-> Oklab exact perceptual math
    // ---------------------------------------------------------------------------------------------

    private fun srgbToLinear(c: Float): Float {
        return if (c <= 0.04045f) {
            c / 12.92f
        } else {
            Math.pow(((c + 0.055) / 1.055), 2.4).toFloat()
        }
    }

    private fun linearToSrgb(c: Float): Float {
        val clamped = c.coerceIn(0f, 1f)
        return if (clamped <= 0.0031308f) {
            12.92f * clamped
        } else {
            (1.055 * Math.pow(clamped.toDouble(), 1.0 / 2.4) - 0.055).toFloat()
        }
    }

    /**
     * Converts linear sRGB channels in [0, 1] to Oklab (L, a, b).
     */
    fun linearRgbToOklab(r: Float, g: Float, b: Float, alpha: Float = 1f): Oklab {
        val l = 0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b
        val m = 0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b
        val s = 0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b

        val l_ = if (l > 0.0) Math.cbrt(l) else 0.0
        val m_ = if (m > 0.0) Math.cbrt(m) else 0.0
        val s_ = if (s > 0.0) Math.cbrt(s) else 0.0

        val L = (0.2104542553 * l_ + 0.7936177850 * m_ - 0.0040720468 * s_).toFloat()
        val aVal = (1.9779984951 * l_ - 2.4285922050 * m_ + 0.4505937099 * s_).toFloat()
        val bVal = (0.0259040371 * l_ + 0.7827717662 * m_ - 0.8086757660 * s_).toFloat()

        return Oklab(L, aVal, bVal, alpha)
    }

    /**
     * Converts Oklab (L, a, b) to linear sRGB channels in [0, 1].
     */
    fun oklabToLinearRgb(L: Float, a: Float, b: Float): Triple<Float, Float, Float> {
        val l_ = L.toDouble() + 0.3963377774 * a + 0.2158037573 * b
        val m_ = L.toDouble() - 0.1055613458 * a - 0.0638541728 * b
        val s_ = L.toDouble() - 0.0894841775 * a - 1.2914855480 * b

        val l = l_ * l_ * l_
        val m = m_ * m_ * m_
        val s = s_ * s_ * s_

        val r = (+4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s).toFloat()
        val g = (-1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s).toFloat()
        val bVal = (-0.0041960863 * l - 0.7034186147 * m + 1.7076147010 * s).toFloat()

        return Triple(r, g, bVal)
    }

    /**
     * Checks if (L, a, b) falls inside the standard sRGB gamut [0, 1].
     */
    fun inGamut(L: Float, a: Float, b: Float): Boolean {
        val (lr, lg, lb) = oklabToLinearRgb(L, a, b)
        return lr in 0f..1f && lg in 0f..1f && lb in 0f..1f
    }

    /**
     * Scales chroma (a, b) towards neutral gray until (L, a, b) fits within sRGB gamut,
     * preserving target perceptual lightness L exactly.
     */
    fun fitToGamut(L: Float, a: Float, b: Float): Pair<Float, Float> {
        if (inGamut(L, a, b)) return a to b
        var low = 0f
        var high = 1f
        var best = 0f
        for (i in 0 until 14) {
            val mid = (low + high) * 0.5f
            if (inGamut(L, a * mid, b * mid)) {
                best = mid
                low = mid
            } else {
                high = mid
            }
        }
        return (a * best) to (b * best)
    }

    /**
     * Converts sRGB integer color to Oklab.
     */
    fun srgbToOklab(color: Int): Oklab {
        val a = (color ushr 24) and 0xFF
        val r = (color ushr 16) and 0xFF
        val g = (color ushr 8) and 0xFF
        val b = color and 0xFF
        return srgbToOklab(r, g, b, a)
    }

    /**
     * Converts 8-bit channel components [0..255] to Oklab.
     */
    fun srgbToOklab(r: Int, g: Int, b: Int, alpha: Int = 255): Oklab {
        val lr = srgbToLinear(r.coerceIn(0, 255) / 255f)
        val lg = srgbToLinear(g.coerceIn(0, 255) / 255f)
        val lb = srgbToLinear(b.coerceIn(0, 255) / 255f)
        val aNorm = alpha.coerceIn(0, 255) / 255f
        return linearRgbToOklab(lr, lg, lb, aNorm)
    }

    /**
     * Converts Oklab coordinates back to an sRGB 32-bit integer color.
     */
    fun oklabToSrgb(L: Float, a: Float, b: Float, alpha: Float = 1f): Int {
        val (lr, lg, lb) = oklabToLinearRgb(L, a, b)
        val r = (linearToSrgb(lr) * 255f).roundToInt().coerceIn(0, 255)
        val g = (linearToSrgb(lg) * 255f).roundToInt().coerceIn(0, 255)
        val bVal = (linearToSrgb(lb) * 255f).roundToInt().coerceIn(0, 255)
        val aInt = (alpha.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        return (aInt shl 24) or (r shl 16) or (g shl 8) or bVal
    }

    /**
     * Converts [Oklab] object back to an sRGB 32-bit integer color.
     */
    fun oklabToSrgb(oklab: Oklab): Int = oklabToSrgb(oklab.l, oklab.a, oklab.b, oklab.alpha)

    /**
     * Returns perceptual lightness L in [0.0, 1.0] for a 32-bit ARGB color.
     */
    fun getLightness(color: Int): Float = srgbToOklab(color).l

    /**
     * Returns perceptual lightness L in [0.0, 1.0] for RGB channel values.
     */
    fun getLightness(r: Int, g: Int, b: Int): Float = srgbToOklab(r, g, b).l

    // ---------------------------------------------------------------------------------------------
    // Local background & complexity analyzer
    // ---------------------------------------------------------------------------------------------

    /**
     * Calculates mean lightness and standard deviation (sigma) from an array of lightness values.
     */
    fun calculateLightnessStats(lValues: FloatArray, count: Int = lValues.size): BackgroundStats {
        if (count <= 0) return BackgroundStats(0.208f, 0f, true)
        var sumL = 0.0
        for (i in 0 until count) {
            sumL += lValues[i]
        }
        val meanL = (sumL / count).toFloat()
        var sumSq = 0.0
        for (i in 0 until count) {
            val diff = lValues[i] - meanL
            sumSq += diff * diff
        }
        val variance = (sumSq / count).toFloat()
        val sigma = sqrt(variance)
        return BackgroundStats(meanL, sigma, meanL < 0.5f)
    }

    /**
     * Analyzes an array of ARGB pixels to calculate local lightness and complexity sigma.
     */
    fun analyzePixels(pixels: IntArray, offset: Int = 0, length: Int = pixels.size): BackgroundStats {
        val count = length.coerceAtMost(pixels.size - offset)
        if (count <= 0) return BackgroundStats(0.208f, 0f, true)
        val step = max(1, count / 512)
        val sampledCount = (count + step - 1) / step
        val lValues = FloatArray(sampledCount)
        var idx = 0
        var p = offset
        while (p < offset + count && idx < sampledCount) {
            lValues[idx++] = getLightness(pixels[p])
            p += step
        }
        return calculateLightnessStats(lValues, idx)
    }

    /**
     * Analyzes a 2D pixel buffer inside [region] for mean lightness and complexity sigma.
     */
    fun analyzeBackground(pixels: IntArray, width: Int, height: Int, region: Rect): BackgroundStats {
        if (width <= 0 || height <= 0 || pixels.isEmpty()) return BackgroundStats(0.208f, 0f, true)
        val x0 = region.left.coerceIn(0, width - 1)
        val y0 = region.top.coerceIn(0, height - 1)
        val x1 = region.right.coerceIn(x0 + 1, width)
        val y1 = region.bottom.coerceIn(y0 + 1, height)
        val w = x1 - x0
        val h = y1 - y0
        if (w <= 0 || h <= 0) return BackgroundStats(0.208f, 0f, true)

        val stepX = max(1, w / 24)
        val stepY = max(1, h / 24)
        val sampled = FloatArray(32 * 32)
        var count = 0
        var y = y0
        while (y < y1 && count < sampled.size) {
            val row = y * width
            var x = x0
            while (x < x1 && count < sampled.size) {
                sampled[count++] = getLightness(pixels[row + x])
                x += stepX
            }
            y += stepY
        }
        return calculateLightnessStats(sampled, count)
    }

    /**
     * Analyzes [bitmap] within [region] (or the entire bitmap if region is null).
     */
    fun analyzeBackground(bitmap: Bitmap?, region: RectF? = null): BackgroundStats {
        if (bitmap == null || bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return BackgroundStats(0.208f, 0f, true)
        }
        val bw = bitmap.width
        val bh = bitmap.height
        val rect = if (region != null) {
            Rect(
                region.left.toInt().coerceIn(0, bw - 1),
                region.top.toInt().coerceIn(0, bh - 1),
                region.right.toInt().coerceIn(1, bw),
                region.bottom.toInt().coerceIn(1, bh),
            )
        } else {
            Rect(0, 0, bw, bh)
        }
        if (rect.width() <= 0 || rect.height() <= 0) return BackgroundStats(0.208f, 0f, true)
        val w = rect.width()
        val h = rect.height()
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, rect.left, rect.top, w, h)
        return analyzePixels(pixels)
    }

    // ---------------------------------------------------------------------------------------------
    // Dynamic pill opacity scaling (0.82 flat -> 0.98 complex)
    // ---------------------------------------------------------------------------------------------

    /**
     * Scales pill background opacity dynamically from 0.82 on flat backgrounds (sigma ~ 0)
     * up to 0.98 on noisy/complex backgrounds (hair, fountain water, textures) to prevent bleed-through.
     */
    fun calculatePillOpacity(
        sigma: Float,
        minOpacity: Float = MIN_PILL_OPACITY,
        maxOpacity: Float = MAX_PILL_OPACITY,
    ): Float {
        if (sigma <= 0f) return minOpacity
        val factor = (sigma / COMPLEXITY_SIGMA_THRESHOLD).coerceIn(0f, 1f)
        return minOpacity + (maxOpacity - minOpacity) * factor
    }

    fun calculatePillOpacity(stats: BackgroundStats): Float = calculatePillOpacity(stats.sigma)

    /**
     * Returns the 8-bit integer alpha value [0..255] corresponding to the dynamic pill opacity.
     */
    fun calculatePillAlpha(sigma: Float): Int {
        val opacity = calculatePillOpacity(sigma)
        return (opacity * 255f).roundToInt().coerceIn(0, 255)
    }

    fun calculatePillAlpha(stats: BackgroundStats): Int = calculatePillAlpha(stats.sigma)

    /**
     * Returns true if the background is complex/noisy based on its standard deviation sigma.
     */
    fun isComplexBackground(sigma: Float, threshold: Float = COMPLEXITY_SIGMA_THRESHOLD): Boolean =
        sigma >= threshold

    fun isComplexBackground(stats: BackgroundStats): Boolean = isComplexBackground(stats.sigma)

    // ---------------------------------------------------------------------------------------------
    // Perceptual contrast enforcement (delta L >= 0.65)
    // ---------------------------------------------------------------------------------------------

    /**
     * Calculates the perceptual contrast delta L between two colors in Oklab.
     */
    fun getContrastDeltaL(color1: Int, color2: Int): Float {
        return abs(getLightness(color1) - getLightness(color2))
    }

    /**
     * Checks if two colors satisfy the minimum perceptual contrast threshold (default: delta L >= 0.65).
     */
    fun hasSufficientContrast(textColor: Int, bgColor: Int, minDeltaL: Float = MIN_CONTRAST_DELTA_L): Boolean {
        return getContrastDeltaL(textColor, bgColor) >= minDeltaL
    }

    /**
     * Enforces minimum perceptual contrast delta L >= [minDeltaL] between [textColor] and [bgColor].
     * If delta L is already sufficient, returns [textColor] unmodified; otherwise adjusts lightness
     * and maps gamut cleanly.
     */
    fun enforceContrast(textColor: Int, bgColor: Int, minDeltaL: Float = MIN_CONTRAST_DELTA_L): Int {
        val fgOklab = srgbToOklab(textColor)
        val bgOklab = srgbToOklab(bgColor)
        val curDelta = abs(fgOklab.l - bgOklab.l)
        if (curDelta >= minDeltaL) return textColor

        val targetL = if (bgOklab.l < 0.5f) {
            (bgOklab.l + minDeltaL).coerceIn(0f, 1f)
        } else {
            (bgOklab.l - minDeltaL).coerceIn(0f, 1f)
        }

        val (fa, fb) = fitToGamut(targetL, fgOklab.a, fgOklab.b)
        return oklabToSrgb(targetL, fa, fb, fgOklab.alpha)
    }

    fun enforceContrast(fgOklab: Oklab, bgL: Float, minDeltaL: Float = MIN_CONTRAST_DELTA_L): Oklab {
        val curDelta = abs(fgOklab.l - bgL)
        if (curDelta >= minDeltaL) return fgOklab

        val targetL = if (bgL < 0.5f) {
            (bgL + minDeltaL).coerceIn(0f, 1f)
        } else {
            (bgL - minDeltaL).coerceIn(0f, 1f)
        }

        val (fa, fb) = fitToGamut(targetL, fgOklab.a, fgOklab.b)
        return Oklab(targetL, fa, fb, fgOklab.alpha)
    }

    // ---------------------------------------------------------------------------------------------
    // Pitch accent color boosting for dark mode
    // ---------------------------------------------------------------------------------------------

    /**
     * Boosts color lightness in Oklab to [targetL] (default 0.85).
     * Blue/indigo tones are shifted towards clear sky blue / cyan so they remain vibrant
     * and readable in dark mode instead of muddying or clipping in gamut.
     */
    fun boostColor(color: Int, targetL: Float = TARGET_DARK_MODE_TEXT_L): Int {
        val oklab = srgbToOklab(color)
        val isBlue = oklab.b < -0.05f && oklab.a in -0.06f..0.06f
        val (ta, tb) = if (isBlue) {
            -0.11f to -0.07f // clear sky blue / cyan
        } else {
            oklab.a to oklab.b
        }
        val (fa, fb) = fitToGamut(targetL, ta, tb)
        return oklabToSrgb(targetL, fa, fb, oklab.alpha)
    }

    fun boostColorForDarkMode(color: Int, targetL: Float = TARGET_DARK_MODE_TEXT_L): Int =
        boostColor(color, targetL)

    fun boostLightness(color: Int, minL: Float = 0.80f, targetL: Float = TARGET_DARK_MODE_TEXT_L): Int {
        val curL = getLightness(color)
        if (curL >= minL) return color
        return boostColor(color, targetL)
    }

    /**
     * Returns boosted pitch accent colors optimized for high legibility in dark mode:
     * - Heiban (blue/indigo) boosted from L~0.50 to L~0.85 (clear sky blue/cyan)
     * - Atamadaka red, Nakadaka orange, and Odaka green boosted to vibrant readable tones (L >= 0.80).
     */
    fun boostPitchColor(pattern: Hatsuon.Pattern, dark: Boolean = true): Int {
        if (!dark) {
            return when (pattern) {
                Hatsuon.Pattern.ATAMADAKA -> Palette.VERMILION
                Hatsuon.Pattern.NAKADAKA -> 0xFFE67E22.toInt()
                Hatsuon.Pattern.ODAKA -> Palette.MATCHA
                Hatsuon.Pattern.HEIBAN -> Palette.INDIGO
                Hatsuon.Pattern.UNKNOWN -> Palette.INK
            }
        }
        return when (pattern) {
            Hatsuon.Pattern.ATAMADAKA -> 0xFFFFA199.toInt() // Vibrant coral/red, L ~ 0.80 - 0.85
            Hatsuon.Pattern.NAKADAKA -> 0xFFFFBA42.toInt()  // Vibrant amber/orange, L ~ 0.83 - 0.85
            Hatsuon.Pattern.ODAKA -> 0xFF69F0AE.toInt()     // Vibrant mint/green, L ~ 0.86
            Hatsuon.Pattern.HEIBAN -> 0xFF29E3FF.toInt()    // Clear sky blue/cyan, L ~ 0.84 - 0.85
            Hatsuon.Pattern.UNKNOWN -> Palette.NIGHT_INK    // 0xFFF3F1EC, L ~ 0.95
        }
    }

    fun boostPitchColor(color: Int, dark: Boolean = true): Int {
        if (!dark) return color
        return boostColor(color, TARGET_DARK_MODE_TEXT_L)
    }

    fun boostPitchAccent(pattern: Hatsuon.Pattern, dark: Boolean = true): Int = boostPitchColor(pattern, dark)
    fun boostPitchAccentColor(color: Int, dark: Boolean = true): Int = boostPitchColor(color, dark)

    // ---------------------------------------------------------------------------------------------
    // Pill styling & halo computation
    // ---------------------------------------------------------------------------------------------

    /**
     * Computes complete dynamic pill style (background, contrasting border, boosted text color, halo).
     */
    fun computePillStyle(
        stats: BackgroundStats,
        pitchColor: Int,
        pitchPattern: Hatsuon.Pattern = Hatsuon.Pattern.UNKNOWN,
        dark: Boolean = true,
        density: Float = 1f,
    ): PillStyle {
        val sigma = stats.sigma
        val complex = isComplexBackground(sigma)
        val opacity = calculatePillOpacity(sigma)
        val alphaInt = (opacity * 255f).roundToInt().coerceIn(0, 255)

        val baseBgRgb = if (dark) 0x15181D else 0xFAF8F5
        val pillBgColor = (alphaInt shl 24) or (baseBgRgb and 0x00FFFFFF)

        val boostedPitch = if (pitchPattern != Hatsuon.Pattern.UNKNOWN) {
            boostPitchColor(pitchPattern, dark)
        } else if (pitchColor != 0) {
            if (dark) boostPitchColor(pitchColor, true) else pitchColor
        } else {
            if (dark) Palette.NIGHT_INK else Palette.INK
        }

        val finalTextColor = enforceContrast(boostedPitch, pillBgColor, MIN_CONTRAST_DELTA_L)

        val borderColor = if (complex) {
            (0xE6 shl 24) or (boostedPitch and 0x00FFFFFF)
        } else if (pitchColor != 0) {
            (0x55 shl 24) or (boostedPitch and 0x00FFFFFF)
        } else {
            0
        }

        val borderWidth = if (complex) 1.5f * density else 1.0f * density
        val hasHalo = complex
        val haloColor = if (dark) 0xEE0A0C0E.toInt() else 0xEEFFFFFF.toInt()
        val haloRadius = if (complex) 2.0f * density else 0f

        return PillStyle(
            bgColor = pillBgColor,
            borderColor = borderColor,
            borderWidth = borderWidth,
            textColor = finalTextColor,
            hasHalo = hasHalo,
            haloColor = haloColor,
            haloRadius = haloRadius,
        )
    }
}
