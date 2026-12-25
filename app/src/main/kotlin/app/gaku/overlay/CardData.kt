package app.gaku.overlay

import android.util.Log
import android.util.LruCache
import app.gaku.GakuApp
import app.gaku.cards.KanjiEtymology
import app.gaku.model.Kana
import app.gaku.model.KanjiInfo
import app.gaku.model.ParsedText
import app.gaku.model.ParsedWord
import app.gaku.model.WordStatus
import app.gaku.ui.Palette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Word frequency: [rank] is a (possibly approximate) corpus rank, null when only a band is known. */
data class Freq(val rank: Int?, val tier: Int, val label: String, val approximate: Boolean) {
    val color get() = Palette.FREQ[tier.coerceIn(0, Palette.FREQ.lastIndex)]

    companion object {
        fun ofRank(rank: Int, approximate: Boolean): Freq {
            val tier = when { rank <= 1000 -> 0; rank <= 5000 -> 1; rank <= 10000 -> 2; rank <= 20000 -> 3; else -> 4 }
            val label = when (tier) { 0 -> "Top 1k"; 1 -> "Top 5k"; 2 -> "Top 10k"; 3 -> "Top 20k"; else -> "Rare" }
            return Freq(rank, tier, label, approximate)
        }

        /** JMdict priority band (see tools/build_dict.py pri_rank): nfXX = XX×500 words, news1/ichi1… = common. */
        fun ofJmdict(band: Int): Freq? = when {
            band in 1..48 -> ofRank(band * 500, true)
            band in 60..69 -> Freq(null, 2, "Common", true)
            band in 80..89 -> Freq(null, 3, "Uncommon", true)
            else -> null
        }
    }
}

/** Everything the word card needs beyond the ParsedWord itself, precomputed off the main thread. */
class CardInfo(val kanji: List<KanjiInfo>, val others: List<ParsedWord>, val freq: Freq?)

/** Per lemma+reading cache of [CardInfo]; filled right after a parse so opening the popup does no SQLite work. */
object CardCache {
    private val cache = LruCache<String, CardInfo>(800)

    private fun key(w: ParsedWord) = "${w.lemma}\u0000${w.reading}\u0000${w.meta["entries"].orEmpty()}"

    fun peek(w: ParsedWord): CardInfo? = cache.get(key(w))

    /** Cached info or computed synchronously (cache miss: only for words that were never prefetched). */
    fun get(w: ParsedWord): CardInfo = peek(w) ?: compute(w).also { cache.put(key(w), it) }

    suspend fun prefetch(words: List<ParsedWord>) = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        var n = 0
        words.filter { it.isLookupable }.distinctBy { key(it) }.forEach { w ->
            if (peek(w) == null) { runCatching { cache.put(key(w), compute(w)) }; n++ }
        }
        Log.d("GakuPerf", "prefetch ${words.size} words ($n computed) in ${(System.nanoTime() - t0) / 1_000_000}ms")
    }

    fun clear() = cache.evictAll()

    private fun compute(w: ParsedWord): CardInfo {
        val app = GakuApp.instance
        val dict = app.dictionary
        val ids = w.meta["entries"]?.split(',')?.mapNotNull { it.toIntOrNull() }.orEmpty()
        val chars = w.lemma.filter { Kana.isKanji(it) }.map { it.toString() }.distinct().take(6)
        val kmap = runCatching { dict.kanjiBatch(chars) }.getOrDefault(emptyMap())
        val kanji = chars.mapNotNull { ch ->
            kmap[ch]?.let { k ->
                val etym = KanjiEtymology.getEtymology(k.literal, k.meanings)
                val radStr = etym.radical?.let { "${it.glyph} (${it.jaName} · ${it.enMeaning})" }
                k.copy(
                    radical = radStr,
                    etymology = "${etym.category} · ${etym.explanation}",
                )
            }
        }
        val others = ids.drop(1).take(4).mapNotNull { id ->
            runCatching {
                val e = dict.entry(id)
                val lemma = e.kanji.firstOrNull() ?: e.readings.firstOrNull() ?: return@runCatching null
                val reading = e.readings.firstOrNull().orEmpty()
                ParsedWord(lemma, 0, lemma.length, lemma, reading, e.senses, w.status, source = "JMdict",
                    meta = mapOf("entries" to id.toString(), NESTED to "1"))
            }.getOrNull()
        }
        val imported = runCatching { app.imported.frequency(w.lemma, w.reading) }.getOrNull()
        val freq = if (imported != null) Freq.ofRank(imported, false) else {
            val band = ids.firstOrNull()?.let { runCatching { dict.entry(it).rank }.getOrNull() }
                ?: runCatching { dict.matches(w.lemma).firstOrNull()?.bestRank }.getOrNull()
            band?.let { Freq.ofJmdict(it) }
        }
        return CardInfo(kanji, others, freq)
    }

    /**
     * Recursive lookup: the longest dictionary word starting at [offset] of [text] (definition / gloss / kanji), enriched
     * with imported definitions, pitch and card info. Runs on a background dispatcher.
     */
    suspend fun lookupAt(text: String, offset: Int): ParsedWord? = withContext(Dispatchers.IO) {
        val app = GakuApp.instance
        if (offset !in text.indices || !Kana.isJapanese(text[offset])) return@withContext null
        val status = { t: String, r: String -> runCatching { app.review.local.status(t, r) }.getOrNull() ?: app.userDb.status(t, r) }
        val m = app.dictionary.longestMatch(text, offset)
        var w = if (m != null) app.dictionary.toWord(m, offset, status) else {
            val ch = text.substring(offset, offset + 1)
            if (!Kana.isKanji(ch[0])) return@withContext null
            val ki = runCatching { app.dictionary.kanji(ch) }.getOrNull()
            val rd = ki?.onyomi?.firstOrNull() ?: ki?.kunyomi?.firstOrNull() ?: ""
            ParsedWord(ch, offset, offset + 1, ch, reading = rd, source = "kanji")
        }
        w = w.copy(meta = w.meta + (NESTED to "1"))
        w = runCatching { app.imported.enrich(ParsedText(text, listOf(w), "lookup"), app.settings.definitionLanguage).words.first() }.getOrDefault(w)
        get(w)
        w
    }

    /** Pitch for a word that came from the "other entries" list (its ParsedWord was built without one). */
    suspend fun complete(w: ParsedWord): ParsedWord = withContext(Dispatchers.IO) {
        val app = GakuApp.instance
        var r = w
        val term = r.lemma.ifEmpty { r.surface }
        val rd = r.reading.ifEmpty { term }
        if (r.pitchAccents.isEmpty() && term.isNotEmpty()) {
            r = r.copy(pitchAccents = runCatching { app.dictionary.pitch(term, rd) }.getOrDefault(emptyList()))
        }
        if (r.definitions.isEmpty()) r = runCatching { app.imported.enrich(ParsedText(r.lemma, listOf(r), "lookup"), app.settings.definitionLanguage).words.first() }.getOrDefault(r)
        val st = runCatching { app.review.local.status(r.lemma, r.reading) }.getOrNull() ?: runCatching { app.userDb.status(r.lemma, r.reading) }.getOrDefault(WordStatus.UNKNOWN)
        r = r.copy(status = st)
        get(r)
        r
    }

    /** Marks words looked up from inside the card (not from the captured sentence). */
    const val NESTED = "nested"
}
