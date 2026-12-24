package app.gaku.overlay

import app.gaku.model.Kana

/**
 * A single furigana (ruby) span targeting characters `[startCharIdx, endCharIdxExclusive)` of `surface`.
 */
data class RubySegment(
    val startCharIdx: Int,
    val endCharIdxExclusive: Int,
    val ruby: String,
)

/**
 * Precision Japanese kanji-to-reading (ruby / furigana) aligner.
 *
 * Aligns dictionary or surface readings strictly onto the kanji runs of `surface`,
 * stripping leading kana, inner okurigana anchors, and conjugated verb/adjective endings
 * so furigana floats directly over (or to the right of, in tategaki) the target kanji.
 */
object RubyAligner {

    private data class Run(val start: Int, val end: Int, val isKanji: Boolean)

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
     */
    fun align(surface: String, lemma: String, reading: String): List<RubySegment> {
        val cleanReading = reading.trim()
        if (surface.isEmpty() || cleanReading.isEmpty()) return emptyList()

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
}
