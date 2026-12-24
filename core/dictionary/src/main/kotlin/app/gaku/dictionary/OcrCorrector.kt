package app.gaku.dictionary

import app.gaku.model.CandidateSource
import app.gaku.model.Kana
import app.gaku.model.OcrResult
import kotlin.math.ln

/**
 * Automatic kanji/kana correction:
 *  1. Script-context rules (カ/力, ロ/口, エ/工, タ/夕, ニ/二, ハ/八, ト/卜, ー/一, く/<).
 *  2. Dictionary-guided choice among the model's top-k candidates (and lookalikes) for low-confidence characters:
 *     score = ln p(candidate) + λ · (length of the dictionary word covering that position).
 * Every change keeps OcrChar.original so the user can restore it.
 */
class OcrCorrector(private val dict: Dictionary) {

    var lowConfidence = 0.85f
    var lambda = 1.2

    private val kanaToKanji = mapOf("カ" to "力", "ロ" to "口", "エ" to "工", "タ" to "夕", "ニ" to "二", "ハ" to "八", "ト" to "卜", "ー" to "一")
    private val kanjiToKana = kanaToKanji.entries.associate { (k, v) -> v to k }

    fun correct(result: OcrResult, useDictionary: Boolean = true): OcrResult {
        var r = applyRules(result)
        if (useDictionary) r = applyDictionary(r)
        return r
    }

    private fun applyRules(result: OcrResult): OcrResult {
        var r = result
        r.lines.forEachIndexed { li, line ->
            val cs = line.chars.map { it.text }
            cs.forEachIndexed { i, c ->
                val prev = cs.getOrNull(i - 1)?.firstOrNull()
                val next = cs.getOrNull(i + 1)?.firstOrNull()
                val ns = listOfNotNull(prev, next)
                val replacement = when {
                    c in kanjiToKana && ns.isNotEmpty() && ns.all { Kana.isKatakana(it) && it != 'ー' } -> kanjiToKana[c]
                    c in kanjiToKana && c == "一" && prev != null && Kana.isKatakana(prev) -> "ー"
                    c in kanaToKanji && c != "ー" && ns.isNotEmpty() && ns.any { Kana.isKanji(it) } && ns.none { Kana.isKatakana(it) } -> kanaToKanji[c]
                    c == "ー" && prev != null && next != null && Kana.isKanji(prev) && Kana.isKanji(next) -> "一"
                    c in setOf("<", "〈", "＜") && ns.any { Kana.isJapanese(it) } -> "く"
                    // Japanese full stop misread as degree/ring/zero next to Japanese text (common in vertical text)
                    c in setOf("°", "º", "˚", "゜", "o", "0", "O", "○") && prev != null && Kana.isJapanese(prev) &&
                        (next == null || Kana.isJapanese(next)) && (c != "0" && c != "O" || line.vertical) -> "。"
                    // ideographic comma misread
                    c in setOf("､", "`", "'") && prev != null && Kana.isJapanese(prev) -> "、"
                    else -> null
                }
                if (replacement != null) r = r.replaceChar(li, i, replacement, CandidateSource.RULE)
            }
        }
        return r
    }

    private fun coverage(text: String, pos: Int): Int {
        var best = 0
        for (s in maxOf(0, pos - 7)..pos) {
            val m = dict.longestMatch(text, s) ?: continue
            if (s + m.surface.length > pos) best = maxOf(best, m.surface.length)
        }
        return best
    }

    private fun applyDictionary(result: OcrResult): OcrResult {
        var r = result
        r.lines.forEachIndexed { li, _ ->
            val line = r.lines[li]
            line.chars.forEachIndexed { i, ch ->
                if (ch.prob >= lowConfidence || ch.correctedBy != null) return@forEachIndexed
                val text = r.lines[li].text
                // character offset of i within the line text
                val off = r.lines[li].chars.take(i).sumOf { it.text.length }
                val baseCov = coverage(text, off)
                var bestText = ch.text
                var bestScore = ln(ch.prob.toDouble().coerceAtLeast(0.02)) + lambda * baseCov
                var bestSource = CandidateSource.MODEL
                var bestCov = baseCov
                for (c in ch.candidates.take(10)) {
                    if (c.text == ch.text) continue
                    val p = if (c.source == CandidateSource.MODEL) c.prob.toDouble() else 0.03
                    if (p < 0.02) continue
                    val t2 = text.substring(0, off) + c.text + text.substring(off + ch.text.length)
                    val cov = coverage(t2, off)
                    val sc = ln(p) + lambda * cov
                    if (sc > bestScore) { bestScore = sc; bestText = c.text; bestSource = c.source; bestCov = cov }
                }
                if (bestText != ch.text && bestCov >= 2 && bestCov > baseCov) r = r.replaceChar(li, i, bestText, bestSource)
            }
        }
        return r
    }
}
