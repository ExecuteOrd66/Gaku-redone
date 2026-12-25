package app.gaku.overlay

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import app.gaku.cards.Hatsuon
import app.gaku.model.Kana
import app.gaku.ui.Palette

/**
 * A single furigana (ruby) span targeting characters `[startCharIdx, endCharIdxExclusive)` of `surface`.
 * Enhanced with pitch accent pattern and category color.
 */
data class RubySegment(
    val startCharIdx: Int,
    val endCharIdxExclusive: Int,
    val ruby: String,
    val pitchPattern: Hatsuon.Pattern = Hatsuon.Pattern.UNKNOWN,
    val pitchColor: Int = 0,
)

/**
 * Spacing constraint informing furigana placement to prevent overlaps with adjacent lines.
 */
data class SpacingConstraint(
    val hasLineAbove: Boolean = false,
    val lineAboveBottom: Float = Float.NEGATIVE_INFINITY,
    val hasLineRight: Boolean = false,
    val lineRightLeft: Float = Float.POSITIVE_INFINITY,
    val isActiveLine: Boolean = true,
    val isDense: Boolean = false,
)

/**
 * Precision Japanese kanji-to-reading (ruby / furigana) aligner.
 *
 * Aligns dictionary or surface readings strictly onto the kanji runs of `surface`,
 * stripping leading kana, inner okurigana anchors, and conjugated verb/adjective endings
 * so furigana floats directly over (or to the right of, in tategaki) the target kanji.
 *
 * Features:
 * - Pitch accent category coloring (Atamadaka: red, Nakadaka: orange, Odaka: green, Heiban: blue)
 * - Multi-line dense sentence vertical spacing constraints & active-line focus
 * - Experimental raster text pitch accent recoloring with glyph shrink
 */
object RubyAligner {

    private data class Run(val start: Int, val end: Int, val isKanji: Boolean)

    /**
     * Pitch accent category colors:
     * - Atamadaka (頭高, accent 1): Red
     * - Nakadaka (中高, accent 2..n-1): Orange
     * - Odaka (尾高, accent n): Green
     * - Heiban (平板, accent 0): Blue
     */
    fun pitchColor(pattern: Hatsuon.Pattern, dark: Boolean = true): Int = when (pattern) {
        Hatsuon.Pattern.ATAMADAKA -> if (dark) 0xFFFF5A43.toInt() else Palette.VERMILION
        Hatsuon.Pattern.NAKADAKA -> if (dark) 0xFFFF9800.toInt() else 0xFFE67E22.toInt()
        Hatsuon.Pattern.ODAKA -> if (dark) 0xFF66BB6A.toInt() else Palette.MATCHA
        Hatsuon.Pattern.HEIBAN -> if (dark) 0xFF5C6BC0.toInt() else Palette.INDIGO
        Hatsuon.Pattern.UNKNOWN -> if (dark) Palette.NIGHT_INK else Palette.INK
    }

    /**
     * Returns kanji-only [RubySegment] spans indexed into [surface].
     *
     * Handles:
     * - Conjugated forms where [surface] differs from [lemma] and [reading] is the lemma reading
     *   (e.g. `surface="見つめていた"`, `lemma="見つめる"`, `reading="みつめる"` → `[0..1:"み"]`).
     * - Surface readings where [reading] matches [surface] directly.
     * - Mixed multi-kanji-run words with inner/leading/trailing kana anchors
     *   (e.g. `食べ物`/`たべもの` → `[0..1:"た", 2..3:"もの"]`, `お母さん`/`おかあさん` → `[1..2:"かあ"]`).
     * - Pure kanji compounds, iteration marks (`々`), and counter markers (`ヶ`, `ヵ`) inside kanji runs.
     * - Safe fallback spanning strictly `[firstKanji..lastKanji]` (never covering trailing kana).
     * - Pitch accent category determination and coloring.
     */
    fun align(
        surface: String,
        lemma: String,
        reading: String,
        pitchAccents: List<Int> = emptyList(),
        dark: Boolean = true,
    ): List<RubySegment> {
        val cleanReading = reading.trim()
        if (surface.isEmpty() || cleanReading.isEmpty()) return emptyList()

        val pattern = if (pitchAccents.isNotEmpty()) {
            Hatsuon.info(cleanReading.ifEmpty { surface }, pitchAccents.first()).pattern
        } else {
            Hatsuon.Pattern.UNKNOWN
        }
        val pColor = if (pattern != Hatsuon.Pattern.UNKNOWN) pitchColor(pattern, dark) else 0

        val raw = alignInternal(surface, lemma, cleanReading)
        if (raw.isEmpty()) return raw
        if (pColor == 0 && pattern == Hatsuon.Pattern.UNKNOWN) return raw
        return raw.map { it.copy(pitchPattern = pattern, pitchColor = pColor) }
    }

    private fun alignInternal(surface: String, lemma: String, cleanReading: String): List<RubySegment> {
        val surfaceMask = classifyKanjiMask(surface)
        if (!surfaceMask.any { it }) return emptyList()

        // 1. When surface is conjugated / differs from lemma, align lemma <-> reading first
        //    (since JMdict/deinflector readings belong to lemma) and project kanji runs onto surface.
        if (lemma.isNotEmpty() && lemma != surface) {
            val lemmaSegments = alignDirect(lemma, cleanReading)
            if (lemmaSegments != null && lemmaSegments.isNotEmpty()) {
                val projected = projectLemmaToSurface(surface, lemma, lemmaSegments)
                if (projected != null) return projected
            }
        }

        // 2. Direct alignment between surface and reading (exact kana anchor DP).
        val direct = alignDirect(surface, cleanReading)
        if (direct != null) return direct

        // 3. Variant orthography / conjugated surface with unmatched lemma kanji
        //    (e.g. surface="見つめていた", lemma="見詰める", reading="みつめる").
        val variant = alignOrthographicVariant(surface, cleanReading, surfaceMask)
        if (variant != null) return variant

        // 4. Safe fallback: align strictly over [firstKanji..lastKanji], never over leading/trailing kana.
        return fallbackKanjiSpan(surface, cleanReading, surfaceMask)
    }

    private fun isKanjiCore(c: Char): Boolean =
        Kana.isKanji(c) || c == '々' || c == '〆' || c == '〇' || c == '仝'

    private fun isKanjiJoiner(c: Char): Boolean = c == 'ヶ' || c == 'ヵ'

    /**
     * Marks each index of [s] that belongs to a kanji run, including `々`, `ヶ`, `ヵ`
     * when adjacent to a core kanji character (e.g. `一ヶ月`, `三ヵ月`, `関ヶ原`, `人々`).
     */
    private fun classifyKanjiMask(s: String): BooleanArray {
        val n = s.length
        val mask = BooleanArray(n)
        for (i in 0 until n) {
            if (isKanjiCore(s[i])) mask[i] = true
        }
        for (i in 0 until n) {
            if (isKanjiJoiner(s[i])) {
                val prevKanji = i > 0 && (mask[i - 1] || isKanjiCore(s[i - 1]))
                val nextKanji = i + 1 < n && isKanjiCore(s[i + 1])
                if (prevKanji || nextKanji) mask[i] = true
            }
        }
        return mask
    }

    private fun tokenizeRuns(s: String, mask: BooleanArray): List<Run> {
        if (s.isEmpty()) return emptyList()
        val runs = ArrayList<Run>(4)
        var start = 0
        var curKanji = mask[0]
        for (i in 1 until s.length) {
            if (mask[i] != curKanji) {
                runs.add(Run(start, i, curKanji))
                start = i
                curKanji = mask[i]
            }
        }
        runs.add(Run(start, s.length, curKanji))
        return runs
    }

    private fun normalizeKana(s: String): String = Kana.toHiragana(s)

    /**
     * Exact anchor-matching DP between alternating kanji/kana runs of [text] and [reading].
     * Returns `null` if kana anchors cannot be matched consistently with non-empty kanji readings.
     */
    private fun alignDirect(text: String, reading: String): List<RubySegment>? {
        val mask = classifyKanjiMask(text)
        val runs = tokenizeRuns(text, mask)
        if (runs.none { it.isKanji }) return emptyList()
        if (runs.size == 1 && runs[0].isKanji) {
            return listOf(RubySegment(0, text.length, reading))
        }

        val normReading = normalizeKana(reading)
        val rLen = normReading.length
        val m = runs.size

        // Minimum reading characters needed for runs[i until m].
        val minRem = IntArray(m + 1)
        for (i in m - 1 downTo 0) {
            val r = runs[i]
            val need = if (r.isKanji) 1 else (r.end - r.start)
            minRem[i] = minRem[i + 1] + need
        }
        if (rLen < minRem[0]) return null

        val inf = Double.POSITIVE_INFINITY
        val dp = Array(m + 1) { DoubleArray(rLen + 1) { inf } }
        val prevPos = Array(m + 1) { IntArray(rLen + 1) { -1 } }
        dp[0][0] = 0.0

        for (i in 0 until m) {
            val run = runs[i]
            val remAfter = minRem[i + 1]
            if (!run.isKanji) {
                val anchor = normalizeKana(text.substring(run.start, run.end))
                val aLen = anchor.length
                val pStart = if (i == 0) 0 else 0
                val pEnd = if (i == 0) 0 else (rLen - aLen - remAfter)
                for (p in pStart..pEnd) {
                    val baseCost = dp[i][p]
                    if (baseCost.isInfinite()) continue
                    val nextP = p + aLen
                    if (i == m - 1 && nextP != rLen) continue
                    if (nextP > rLen) continue
                    if (normReading.regionMatches(p, anchor, 0, aLen)) {
                        if (baseCost < dp[i + 1][nextP]) {
                            dp[i + 1][nextP] = baseCost
                            prevPos[i + 1][nextP] = p
                        }
                    }
                }
            } else {
                val kCount = run.end - run.start
                val expected = kCount * 1.8
                val maxP = rLen - 1 - remAfter
                for (p in 0..maxP) {
                    val baseCost = dp[i][p]
                    if (baseCost.isInfinite()) continue
                    val minNext = if (i == m - 1) rLen else (p + 1)
                    val maxNext = rLen - remAfter
                    for (nextP in minNext..maxNext) {
                        val segLen = nextP - p
                        if (segLen < 1) continue
                        val diff = segLen - expected
                        val cost = baseCost + diff * diff + 0.001 * segLen
                        if (cost < dp[i + 1][nextP]) {
                            dp[i + 1][nextP] = cost
                            prevPos[i + 1][nextP] = p
                        }
                    }
                }
            }
        }

        if (dp[m][rLen].isInfinite()) return null

        val out = ArrayList<RubySegment>()
        var curP = rLen
        for (i in m - 1 downTo 0) {
            val startP = prevPos[i + 1][curP]
            if (startP < 0) return null
            val run = runs[i]
            if (run.isKanji) {
                out.add(RubySegment(run.start, run.end, reading.substring(startP, curP)))
            }
            curP = startP
        }
        out.reverse()
        return out
    }

    /**
     * Projects kanji segments aligned on [lemma] onto [surface] by matching each kanji run
     * left-to-right in [surface].
     */
    private fun projectLemmaToSurface(
        surface: String,
        lemma: String,
        lemmaSegments: List<RubySegment>,
    ): List<RubySegment>? {
        val projected = ArrayList<RubySegment>(lemmaSegments.size)
        var cursor = 0
        for (seg in lemmaSegments) {
            val kanjiText = lemma.substring(seg.startCharIdx, seg.endCharIdxExclusive)
            val idx = surface.indexOf(kanjiText, cursor)
            if (idx < 0) return null
            projected.add(RubySegment(idx, idx + kanjiText.length, seg.ruby))
            cursor = idx + kanjiText.length
        }
        return projected
    }

    /**
     * Handles conjugated surfaces whose kanji spelling is a subset of an orthographic variant lemma
     * (e.g. `surface="見つめていた"`, `lemma="見詰める"`, `reading="みつめる"` → `見`=`み`).
     */
    private fun alignOrthographicVariant(
        surface: String,
        reading: String,
        surfaceMask: BooleanArray,
    ): List<RubySegment>? {
        val runs = tokenizeRuns(surface, surfaceMask)
        val kanjiRuns = runs.filter { it.isKanji }
        if (kanjiRuns.size != 1) return null

        val kRun = kanjiRuns[0]
        val normReading = normalizeKana(reading)
        var rStart = 0
        if (kRun.start > 0) {
            val prefix = normalizeKana(surface.substring(0, kRun.start))
            if (!normReading.startsWith(prefix) || normReading.length <= prefix.length) return null
            rStart = prefix.length
        }

        if (kRun.end >= surface.length) return null
        val trailing = normalizeKana(surface.substring(kRun.end))
        if (trailing.isEmpty()) return null

        val minMatchLen = if (trailing.length >= 2) 2 else 1
        val maxMatchLen = minOf(trailing.length, normReading.length - rStart - 1)
        for (len in maxMatchLen downTo minMatchLen) {
            val probe = trailing.substring(0, len)
            val pos = normReading.indexOf(probe, rStart + 1)
            if (pos > rStart) {
                return listOf(RubySegment(kRun.start, kRun.end, reading.substring(rStart, pos)))
            }
        }
        return null
    }

    /**
     * Safe fallback when reading cannot be cleanly anchored: spans strictly `[firstKanji..lastKanji]`
     * in [surface], trimming any matching leading/trailing kana from [reading], and NEVER covering
     * leading or trailing kana characters.
     */
    private fun fallbackKanjiSpan(
        surface: String,
        reading: String,
        surfaceMask: BooleanArray,
    ): List<RubySegment> {
        val firstKanji = surfaceMask.indexOfFirst { it }
        val lastKanji = surfaceMask.indexOfLast { it }
        if (firstKanji < 0 || lastKanji < firstKanji) return emptyList()

        val normReading = normalizeKana(reading)
        var rStart = 0
        var rEnd = reading.length

        if (firstKanji > 0) {
            val lead = normalizeKana(surface.substring(0, firstKanji))
            if (normReading.startsWith(lead) && rEnd - lead.length > 0) {
                rStart = lead.length
            }
        }
        if (lastKanji + 1 < surface.length) {
            val trail = normalizeKana(surface.substring(lastKanji + 1))
            if (normReading.endsWith(trail) && rEnd - trail.length > rStart) {
                rEnd -= trail.length
            }
        }

        val trimmed = reading.substring(rStart, rEnd)
        if (trimmed.isEmpty()) return emptyList()
        return listOf(RubySegment(firstKanji, lastKanji + 1, trimmed))
    }

    /**
     * Boosted pitch accent category colors via [OklabContrastEngine] for dark mode and complex backgrounds.
     */
    fun boostedPitchColor(pattern: Hatsuon.Pattern, dark: Boolean = true): Int =
        OklabContrastEngine.boostPitchColor(pattern, dark)

    /**
     * Determines whether furigana for [targetRect] should be rendered based on line spacing constraints.
     * Prevents ruby badges from blocking the scanned characters on the line above in multi-line dense text.
     *
     * In dense multi-line text where the vertical clearance to the line above is smaller than the badge
     * height, ruby is rendered strictly for the active focused line, preventing occlusion of the text above.
     */
    fun shouldRenderRuby(
        targetRect: RectF,
        vertical: Boolean,
        constraint: SpacingConstraint,
        estimatedPillHeight: Float,
        estimatedPillWidth: Float,
        minClearance: Float = 2f,
    ): Boolean {
        if (!vertical) {
            if (!constraint.hasLineAbove) return true
            val clearance = targetRect.top - constraint.lineAboveBottom
            if (clearance < estimatedPillHeight + minClearance) {
                return constraint.isActiveLine
            }
            return true
        } else {
            if (!constraint.hasLineRight) return true
            val clearance = constraint.lineRightLeft - targetRect.right
            if (clearance < estimatedPillWidth + minClearance) {
                return constraint.isActiveLine
            }
            return true
        }
    }

    /**
     * Calculates the safe vertical position `(top, bottom)` for horizontal ruby above [targetTop].
     *
     * GUARANTEES:
     * - Never squashes the pill shorter than [pillH] (`bottom - top == max(pillH, minMargin)`).
     * - Never produces an inverted rectangle (`top <= bottom - minMargin`).
     * - Keeps `bottom = targetTop - minMargin` so ruby does not cover the active target kanji;
     *   in tight multi-line layouts where `constraint.lineAboveBottom` is closer than [pillH],
     *   preserves the full-height pill backing so it cleanly masks the overlapped edge of the
     *   inactive line above instead of collapsing into a sliver.
     * - When [minTop] is finite and `top < minTop` (e.g. top edge of the capture canvas), shifts
     *   the full-height pill down to [minTop] so it is never silently clipped off-canvas.
     */
    fun clampHorizontalRubyTop(
        targetTop: Float,
        pillH: Float,
        constraint: SpacingConstraint,
        minMargin: Float = 1.2f,
        minTop: Float = Float.NEGATIVE_INFINITY,
    ): Pair<Float, Float> {
        val safeMargin = minMargin.coerceAtLeast(0f)
        val safePillH = maxOf(pillH, safeMargin)
        var bottom = targetTop - safeMargin
        var top = bottom - safePillH
        if (minTop.isFinite() && top < minTop) {
            top = minTop
            bottom = top + safePillH
        }
        return top to bottom
    }

    /**
     * Calculates the safe horizontal position `(left, right)` for vertical ruby (tategaki) to the
     * right of [targetRight].
     *
     * GUARANTEES:
     * - Never squashes the pill narrower than [pillW] (`right - left == max(pillW, minMargin)`).
     * - Never produces an inverted rectangle (`right >= left + minMargin`).
     * - Keeps `left = targetRight + minMargin` so ruby does not cover the active target kanji;
     *   in tight multi-column layouts where `constraint.lineRightLeft` is closer than [pillW],
     *   preserves the full-width pill backing so it cleanly masks the overlapped edge of the
     *   adjacent column instead of collapsing into a sliver.
     * - When [maxRight] is finite and `right > maxRight` (e.g. right edge of the capture canvas),
     *   shifts the full-width pill left to [maxRight] so it is never silently clipped off-canvas.
     */
    fun clampVerticalRubyLeft(
        targetRight: Float,
        pillW: Float,
        constraint: SpacingConstraint,
        minMargin: Float = 1.2f,
        maxRight: Float = Float.POSITIVE_INFINITY,
    ): Pair<Float, Float> {
        val safeMargin = minMargin.coerceAtLeast(0f)
        val safePillW = maxOf(pillW, safeMargin)
        var left = targetRight + safeMargin
        var right = left + safePillW
        if (maxRight.isFinite() && right > maxRight) {
            left = (maxRight - safePillW).coerceAtLeast(0f)
            right = left + safePillW
        }
        return left to right
    }

    /**
     * Attempts to fit a ruby pill of thickness [basePillThickness] (height for horizontal, width for
     * vertical) inside [availableSpace] by modestly compacting [baseTextSize] down to
     * `min(baseTextSize, max(minReadableTextSize, baseTextSize * compactRatio))`.
     *
     * When [keepCompactedIfStillOverflowing] is `false` (adjacent line/column constraint): returns
     * [baseTextSize] unchanged if even the readable floor cannot fit inside [availableSpace], so
     * active-line furigana keeps a full-size solid pill cleanly masking the overlapped adjacent line.
     *
     * When [keepCompactedIfStillOverflowing] is `true` (canvas edge guard with no adjacent line):
     * keeps the readable floor size if even the floor exceeds [availableSpace], minimizing overlap
     * when the pill is shifted back inside canvas bounds.
     */
    inline fun resolveCompactTextSize(
        baseTextSize: Float,
        basePillThickness: Float,
        padTotal: Float,
        availableSpace: Float,
        minReadableTextSize: Float,
        compactRatio: Float = 0.72f,
        keepCompactedIfStillOverflowing: Boolean = false,
        measurePillThickness: (Float) -> Float,
    ): Float {
        if (availableSpace >= basePillThickness) return baseTextSize
        val compactFloor = minOf(baseTextSize, maxOf(minReadableTextSize, baseTextSize * compactRatio))
        if (compactFloor >= baseTextSize - 0.1f) return baseTextSize

        val minThickness = measurePillThickness(compactFloor)
        if (minThickness <= availableSpace) {
            val baseContent = (basePillThickness - padTotal).coerceAtLeast(1f)
            val availContent = (availableSpace - padTotal).coerceAtLeast(0f)
            val candidate = (baseTextSize * (availContent / baseContent)).coerceIn(compactFloor, baseTextSize)
            return if (measurePillThickness(candidate) <= availableSpace) candidate else compactFloor
        }
        return if (keepCompactedIfStillOverflowing) compactFloor else baseTextSize
    }

    /**
     * Experimental mode: raster text pitch accent recoloring with glyph shrink.
     *
     * Colors text according to pitch accent category (Atamadaka: red, Nakadaka: orange,
     * Odaka: green, Heiban: blue). Uses a glyph shrink factor (default 0.85f) to ensure
     * the recolored glyph sits slightly inside the detected character bounds, so that
     * the underlying raster text provides a crisp, high-contrast dark outline around the
     * recolored character without inflating stroke thickness.
     */
    fun drawRasterPitchGlyph(
        canvas: Canvas,
        char: Char,
        charBox: RectF,
        pitchColor: Int,
        shrinkFactor: Float = 0.85f,
        paint: Paint,
    ) {
        if (char.isWhitespace() || charBox.isEmpty) return
        val baseSize = minOf(charBox.width(), charBox.height())
        if (baseSize <= 1f) return

        val oldColor = paint.color
        val oldSize = paint.textSize
        val oldAlign = paint.textAlign
        val oldStyle = paint.style

        paint.color = pitchColor
        paint.textSize = baseSize * shrinkFactor
        paint.textAlign = Paint.Align.CENTER
        paint.style = Paint.Style.FILL

        val cx = charBox.centerX()
        val cy = charBox.centerY()
        val fm = paint.fontMetrics
        val baseline = cy - (fm.ascent + fm.descent) / 2f

        canvas.save()
        canvas.scale(shrinkFactor, shrinkFactor, cx, cy)
        canvas.drawText(char.toString(), cx, baseline, paint)
        canvas.restore()

        paint.color = oldColor
        paint.textSize = oldSize
        paint.textAlign = oldAlign
        paint.style = oldStyle
    }

    /**
     * Batch recolors text characters across all words in the view using glyph shrink.
     */
    fun drawRasterPitchRecoloring(
        canvas: Canvas,
        words: List<OverlayWord>,
        paint: Paint,
        shrinkFactor: Float = 0.85f,
    ) {
        for (ow in words) {
            if (!ow.word.isLookupable || ow.charBoxes.isEmpty()) continue
            val pattern = if (ow.word.pitchAccents.isNotEmpty()) {
                Hatsuon.info(ow.word.reading.ifEmpty { ow.word.surface }, ow.word.pitchAccents.first()).pattern
            } else {
                Hatsuon.Pattern.UNKNOWN
            }
            if (pattern == Hatsuon.Pattern.UNKNOWN) continue
            val color = pitchColor(pattern, dark = true)
            val text = ow.word.surface
            for (i in text.indices) {
                if (i >= ow.charBoxes.size) break
                val cBox = ow.charBoxes[i]
                drawRasterPitchGlyph(canvas, text[i], cBox, color, shrinkFactor, paint)
            }
        }
    }

}
