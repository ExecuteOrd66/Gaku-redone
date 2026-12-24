package app.gaku.dictionary

import app.gaku.dictionary.sudachi.SudachiToken
import app.gaku.dictionary.sudachi.SudachiTokenizer
import app.gaku.model.Kana
import app.gaku.model.ParsedText
import app.gaku.model.ParsedWord
import app.gaku.model.WordStatus

/**
 * Offline parse path modelled on Jiten's: Sudachi (mode B) segmentation, merged into word units by the native rules
 * (verb/adjective + auxiliaries, て-form chains, suru-nouns, fixed expressions), then:
 *  1. adjacent nominal tokens are joined when JMdict has the compound (図書|館 → 図書館; SudachiDict small lacks many),
 *  2. each unit maps to JMdict by dictionary form (+ reading and part of speech to pick the entry), then surface, then
 *     normalized form; merged units JMdict can't resolve are re-parsed by the built-in parser.
 */
internal class SudachiParser(private val dict: Dictionary, private val sudachi: SudachiTokenizer) {

    fun parse(text: String, status: (String, String) -> WordStatus): ParsedText {
        val raw = sudachi.tokenize(text) ?: error(sudachi.lastError ?: "Sudachi unavailable")
        val tokens = joinCompounds(raw)

        val terms = HashSet<String>()
        for (t in tokens) if (t.surface.any { Kana.isJapanese(it) }) terms += candidates(t)
        val hits = dict.lookupTerms(terms)

        val words = ArrayList<ParsedWord>(tokens.size)
        for (t in tokens) {
            if (t.surface.isBlank()) continue
            if (t.surface.none { Kana.isJapanese(it) }) { words += ParsedWord(t.surface, t.begin, t.end, source = "none"); continue }
            val resolved = candidates(t).asSequence()
                .firstNotNullOfOrNull { term -> hits[term]?.takeIf { it.isNotEmpty() }?.let { term to it } }
            if (resolved != null) {
                val (term, ents) = resolved
                val ids = rankEntries(t, ents)
                val reason = if (t.surface == term) "" else reasonFor(t.surface, if (t.merge == "suru") t.lemma else term)
                words += dict.toWord(Match(t.surface, term, ids, ents.minOf { it.second }, reason), t.begin, status)
                    .copy(meta = mapOf("entries" to ids.take(5).joinToString(","), "tokenizer" to "sudachi", "pos" to t.pos.joinToString(",")))
                continue
            }
            if (t.parts.size > 1) {
                // A merge JMdict can't confirm: let the built-in parser segment just this span.
                dict.parseBuiltin(t.surface, status).words.forEach { w -> words += w.copy(start = w.start + t.begin, end = w.end + t.begin) }
                continue
            }
            val m = dict.matches(t.surface).firstOrNull()
            words += if (m != null) dict.toWord(m, t.begin, status)
            else ParsedWord(t.surface, t.begin, t.end, lemma = t.lemma, reading = Kana.toHiragana(t.reading), source = "none")
        }
        return ParsedText(text, words, BACKEND)
    }

    /** JMdict terms to try for [t], in order. Suru verbs live under the noun in JMdict (勉強した → 勉強 [vs]). */
    private fun candidates(t: SudachiToken): List<String> = buildList {
        if (t.merge == "suru") add(t.lemma.removeSuffix("する"))
        add(t.lemma); add(t.surface)
        if (t.normalized.isNotEmpty()) add(t.normalized)
    }.filter { it.isNotEmpty() }.distinct()

    /** Greedy longest join (2–4 tokens) of contiguous unmerged nominal tokens whose concatenation is a JMdict form. */
    private fun joinCompounds(tokens: List<SudachiToken>): List<SudachiToken> {
        fun nominal(t: SudachiToken) = t.merge.isEmpty() && t.pos0 in NOMINAL && t.surface.all { Kana.isJapanese(it) }
        val cands = HashSet<String>()
        for (i in tokens.indices) {
            var s = ""
            for (j in i until minOf(i + 4, tokens.size)) {
                val t = tokens[j]
                if (!nominal(t) || (j > i && tokens[j - 1].end != t.begin)) break
                s += t.surface
                if (j > i) cands += s
            }
        }
        if (cands.isEmpty()) return tokens
        val known = dict.lookupTerms(cands).filterValues { it.isNotEmpty() }.keys
        val out = ArrayList<SudachiToken>(tokens.size)
        var i = 0
        while (i < tokens.size) {
            var best = -1
            if (nominal(tokens[i]) && tokens[i].pos0 != "接尾辞") {
                var s = tokens[i].surface
                for (j in i + 1 until minOf(i + 4, tokens.size)) {
                    val t = tokens[j]
                    if (!nominal(t) || tokens[j - 1].end != t.begin) break
                    s += t.surface
                    if (s in known && t.pos0 != "接頭辞") best = j
                }
            }
            if (best < 0) { out += tokens[i]; i++; continue }
            val run = tokens.subList(i, best + 1)
            val surface = run.joinToString("") { it.surface }
            val reading = run.joinToString("") { it.reading }
            out += SudachiToken(
                surface, run.first().begin, run.last().end, surface, reading, reading, "", listOf("名詞", "普通名詞", "一般"),
                run.flatMap { it.parts }, "compound", false,
            )
            i = best + 1
        }
        return out
    }

    /** Entries for [t]'s term, best first: reading agrees with Sudachi, part of speech agrees, then JMdict rank. */
    private fun rankEntries(t: SudachiToken, ents: List<Pair<Int, Int>>): List<Int> {
        if (ents.size == 1) return listOf(ents[0].first)
        val wantReading = Kana.toHiragana(t.lemmaReading)
        val byRank = ents.sortedBy { it.second }.take(12)
        return byRank.sortedWith(compareByDescending<Pair<Int, Int>> { (id, _) ->
            val e = dict.entry(id)
            (if (wantReading.isNotEmpty() && e.readings.any { Kana.toHiragana(it) == wantReading }) 2 else 0) +
                (if (posAgrees(t.pos0, dict.posOf(id))) 1 else 0)
        }.thenBy { it.second }).map { it.first } + ents.sortedBy { it.second }.drop(12).map { it.first }
    }

    private fun reasonFor(surface: String, term: String): String {
        val cands = dict.deinflector.deinflect(surface)
        return (cands.firstOrNull { it.word == term } ?: cands.firstOrNull { Kana.toHiragana(it.word) == Kana.toHiragana(term) })?.reason.orEmpty()
    }

    companion object {
        const val BACKEND = "Offline (Sudachi + JMdict)"
        private val NOMINAL = setOf("名詞", "接頭辞", "接尾辞")

        /** Sudachi top-level POS vs JMdict sense POS tags (comma-joined). */
        fun posAgrees(pos0: String, jm: String): Boolean {
            val tags = jm.split(',')
            return when (pos0) {
                "動詞" -> tags.any { it.startsWith("v") }
                "形容詞" -> tags.any { it == "adj-i" || it == "adj-ix" }
                "形状詞" -> tags.any { it == "adj-na" || it == "adj-no" }
                "名詞", "代名詞" -> tags.any { it == "n" || it == "pn" || it == "vs" || it.startsWith("n-") }
                "副詞" -> tags.any { it.startsWith("adv") }
                "助詞" -> tags.any { it == "prt" }
                "助動詞" -> tags.any { it == "aux" || it == "aux-v" || it == "aux-adj" || it == "cop" }
                "接続詞" -> tags.any { it == "conj" }
                "感動詞" -> tags.any { it == "int" }
                "連体詞" -> tags.any { it == "adj-pn" }
                "接尾辞" -> tags.any { it == "suf" || it == "ctr" }
                "接頭辞" -> tags.any { it == "pref" }
                "表現" -> tags.any { it == "exp" || it == "conj" || it == "adv" || it == "prt" }
                else -> false
            }
        }
    }
}
