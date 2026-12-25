package app.gaku.dictionary

import android.content.Context
import app.gaku.model.Kana
import app.gaku.model.KanjiInfo
import app.gaku.model.ParsedText
import app.gaku.model.ParsedWord
import app.gaku.model.Sense
import app.gaku.model.WordStatus
import com.google.gson.JsonParser
import io.gaku.nativebridge.GakuNative
import java.io.Closeable
import java.io.File

data class DictEntry(
    val id: Int,
    val kanji: List<String>,
    val readings: List<String>,
    val senses: List<Sense>,
    val rank: Int,
) {
    fun readingFor(form: String, restr: Map<String, List<String>>): String {
        if (Kana.hasKanji(form).not()) return form
        return readings.firstOrNull { r -> restr[r]?.let { form in it } ?: true } ?: readings.firstOrNull().orEmpty()
    }
}

/** A dictionary hit for a substring: [term] is the dictionary form (after deinflection). */
data class Match(val surface: String, val term: String, val entryIds: List<Int>, val bestRank: Int, val reason: String)

/** A reverse search hit (English query -> Japanese dictionary entry, like Takaboto). */
data class ReverseSearchResult(
    val entryId: Int,
    val term: String,
    val reading: String,
    val glosses: List<String>,
    val pos: List<String>,
    val rank: Int,
    val isCommon: Boolean,
)

/**
 * Offline JMdict/KANJIDIC2/Kanjium dictionary backed by zero-copy `mmap` `GDK2` (`assets/dict/gaku.gdict`).
 *
 * - Opens `assets/dict/gaku.gdict` directly from the APK via `AssetManager.openFd` → `nativeGDictOpenFd`
 *   (0 ms extraction, 0 bytes copied to disk; graceful file fallback if compressed in test bundles).
 * - Serves `freqRank`, `posMask`, `posOf`, `isCommon`, and `primaryPitch` in O(1) directly from the
 *   8-byte `EntryMeta2` mmap table with ZERO Zstd decompression during DP sentence parsing.
 */
class Dictionary private constructor(
    private val opener: () -> Long,
    deinflectorProvider: () -> Deinflector,
    private val pitchLookupOverride: ((handle: Long, key: String, reading: String, hira: String) -> List<Int>)? = null,
) : Closeable {

    constructor(context: Context) : this(
        opener = { openFromAssets(context.applicationContext) },
        deinflectorProvider = {
            Deinflector(context.applicationContext.assets.open("dict/deinflect.dat").bufferedReader(Charsets.UTF_8))
        },
    )

    private data class DecodedEntry(
        val entry: DictEntry,
        val restr: Map<String, List<String>>,
        val pitchText: String,
    )

    private class SimpleLru<K, V>(private val maxEntries: Int) {
        private val map = object : LinkedHashMap<K, V>(maxEntries.coerceAtMost(256), 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean = size > maxEntries
        }

        @Synchronized
        fun get(key: K): V? = map[key]

        @Synchronized
        fun put(key: K, value: V) {
            map[key] = value
        }

        @Synchronized
        fun size(): Int = map.size

        @Synchronized
        fun clear() {
            map.clear()
        }
    }

    @Volatile
    private var handle: Long = 0L

    @Volatile
    private var closed: Boolean = false

    private val openLock = Any()

    private fun ensureHandle(): Long {
        val h = handle
        if (h != 0L) return h
        synchronized(openLock) {
            if (closed) return 0L
            if (handle == 0L) {
                handle = opener()
            }
            return handle
        }
    }

    val deinflector: Deinflector by lazy(deinflectorProvider)

    private val termCache = SimpleLru<String, List<Pair<Int, Int>>>(20_000) // term -> (entryId, rank)
    private val entryCache = SimpleLru<Int, DecodedEntry>(2_000)
    private val posCache = SimpleLru<Int, String>(5_000)
    private val kanjiCache = SimpleLru<String, Any>(4_000) // KanjiInfo or NO_KANJI
    private val pitchCache = SimpleLru<String, List<Int>>(8_000) // caches both hits and emptyList() misses

    internal fun pitchCacheSizeForTest(): Int = pitchCache.size()

    fun ensureReady() {
        ensureHandle()
    }

    val isNativeReady: Boolean
        get() = ensureHandle() != 0L

    override fun close() {
        synchronized(openLock) {
            closed = true
            val h = handle
            handle = 0L
            if (h != 0L && pitchLookupOverride == null && GakuNative.isLoaded) {
                GakuNative.nativeGDictClose(h)
            }
            termCache.clear()
            entryCache.clear()
            posCache.clear()
            kanjiCache.clear()
            pitchCache.clear()
        }
    }

    /** Optional Sudachi tokenizer (set by the app); used by [parse] when installed and [preferSudachi] says so. */
    @Volatile var sudachi: app.gaku.dictionary.sudachi.SudachiTokenizer? = null
    @Volatile var preferSudachi: () -> Boolean = { true }

    // ------------------------------------------------------------------------------------------ O(1) EntryMeta2 hot accessors

    private fun metaRaw(entryId: Int): Long {
        val h = ensureHandle()
        if (h == 0L || entryId < 0) return -1L
        return GakuNative.nativeGDictGetMeta(h, entryId)
    }

    /** O(1) frequency rank from mmap EntryMeta2 (zero Zstd decode). Returns 1000 if unavailable. */
    fun freqRank(entryId: Int): Int {
        val m = metaRaw(entryId)
        if (m == -1L) return 1000
        return metaFreqRank(m)
    }

    /** O(1) 12-bit hot POS bitmask from mmap EntryMeta2 (zero Zstd decode). */
    fun posMaskOf(entryId: Int): Int {
        val m = metaRaw(entryId)
        if (m == -1L) return 0
        return metaPosMask(m)
    }

    /** O(1) common-word flag from mmap EntryMeta2 (zero Zstd decode). */
    fun isCommon(entryId: Int): Boolean {
        val m = metaRaw(entryId)
        return m != -1L && metaIsCommon(m)
    }

    /** O(1) primary pitch accent downstep (0..30) from mmap EntryMeta2 (zero Zstd decode), or null if none. */
    fun primaryPitch(entryId: Int): Int? {
        val m = metaRaw(entryId)
        if (m == -1L) return null
        val p = metaPrimaryPitch(m)
        return if (p < PITCH_NONE) p else null
    }

    // ------------------------------------------------------------------------------------------ term lookup

    /** Looks up many terms at once; returns term -> [(entryId, rank)]. Zero Zstd decompression! */
    internal fun lookupTerms(terms: Collection<String>): Map<String, List<Pair<Int, Int>>> {
        val result = HashMap<String, List<Pair<Int, Int>>>(terms.size)
        val h = ensureHandle()
        if (h == 0L) {
            for (t in terms) result[t] = emptyList()
            return result
        }
        for (t in terms) {
            val cached = termCache.get(t)
            if (cached != null) {
                result[t] = cached
                continue
            }
            if (t.isEmpty()) {
                termCache.put(t, emptyList())
                result[t] = emptyList()
                continue
            }
            val ids = GakuNative.nativeGDictLookupExact(h, t)
            if (ids.isEmpty()) {
                termCache.put(t, emptyList())
                result[t] = emptyList()
                continue
            }
            val metas = LongArray(ids.size)
            GakuNative.nativeGDictGetMetaBatch(h, ids, metas)
            val list = ArrayList<Pair<Int, Int>>(ids.size)
            val seen = HashSet<Int>(ids.size * 2)
            for (i in ids.indices) {
                val eid = ids[i]
                val m = metas[i]
                if (m == -1L) continue
                val rank = metaFreqRank(m)
                // Skip pitch-overflow sentinel entries (freq_rank == 0xFFFF) in JMdict word lookups
                if (rank == FREQ_UNRANKED) continue
                if (seen.add(eid)) {
                    list.add(eid to rank)
                }
            }
            termCache.put(t, list)
            result[t] = list
        }
        return result
    }

    /**
     * O(1) POS string for [entryId].
     * Uses decoded exact sense POS tags when [entryId] is already cached (e.g. inside SudachiParser.rankEntries),
     * otherwise derives canonical JMdict POS tags directly from mmap `EntryMeta2.posMask` with zero Zstd decode.
     */
    internal fun posOf(entryId: Int): String {
        entryCache.get(entryId)?.let { dec ->
            return dec.entry.senses.asSequence().flatMap { it.pos.asSequence() }.joinToString(",")
        }
        posCache.get(entryId)?.let { return it }
        val pos = posMaskToCsv(posMaskOf(entryId))
        posCache.put(entryId, pos)
        return pos
    }

    /** All dictionary matches for [s] (exact or via deinflection). */
    fun matches(s: String): List<Match> = matchesBatch(listOf(s))[s].orEmpty()

    fun matchesBatch(surfaces: List<String>): Map<String, List<Match>> {
        val deinf = surfaces.associateWith { deinflector.deinflect(it) }
        val terms = deinf.values.flatten().map { it.word }.toSet()
        val hits = lookupTerms(terms)
        val out = HashMap<String, List<Match>>(surfaces.size)
        for ((s, cands) in deinf) {
            val ms = ArrayList<Match>()
            for (d in cands) {
                val ents = hits[d.word].orEmpty().filter {
                    d.type == 0xFF || posMaskMatchesDeinflector(d.type, posMaskOf(it.first))
                }
                if (ents.isNotEmpty()) {
                    ms.add(Match(s, d.word, ents.sortedBy { it.second }.map { it.first }, ents.minOf { it.second }, d.reason))
                }
            }
            out[s] = ms
        }
        return out
    }

    fun entry(id: Int): DictEntry = loadDecodedEntry(id).entry

    private fun loadDecodedEntry(id: Int): DecodedEntry {
        entryCache.get(id)?.let { return it }
        val h = ensureHandle()
        if (h == 0L) {
            return DecodedEntry(DictEntry(id, emptyList(), emptyList(), emptyList(), 1000), emptyMap(), "")
        }
        val m = GakuNative.nativeGDictGetMeta(h, id)
        val rank = if (m != -1L && metaFreqRank(m) != FREQ_UNRANKED) metaFreqRank(m) else 1000
        val jsonStr = GakuNative.nativeGDictGetEntryJson(h, id)
            ?: return DecodedEntry(DictEntry(id, emptyList(), emptyList(), emptyList(), rank), emptyMap(), "")
        if (jsonStr.isBlank()) {
            return DecodedEntry(DictEntry(id, emptyList(), emptyList(), emptyList(), rank), emptyMap(), "")
        }

        val dec = runCatching { parseGdk2JmdictJson(id, rank, jsonStr) }.getOrElse {
            DecodedEntry(DictEntry(id, emptyList(), emptyList(), emptyList(), rank), emptyMap(), "")
        }
        entryCache.put(id, dec)
        return dec
    }

    fun readingRestrictions(id: Int): Map<String, List<String>> {
        val m = metaRaw(id)
        if (m != -1L && !metaHasRestr(m)) return emptyMap()
        return loadDecodedEntry(id).restr
    }

    fun pitch(expression: String, reading: String): List<Int> {
        val h = ensureHandle()
        if (h == 0L || expression.isEmpty()) return emptyList()
        val rd = reading.ifEmpty { expression }
        val cacheKey = "$expression\u0000$rd"
        pitchCache.get(cacheKey)?.let { return it }
        val hira = Kana.toHiragana(rd)
        val direct = lookupPitchForKey(h, expression, rd, hira)
        val result = when {
            direct.isNotEmpty() -> direct
            hira.isNotEmpty() && hira != expression -> lookupPitchForKey(h, hira, rd, hira)
            else -> emptyList()
        }
        pitchCache.put(cacheKey, result)
        return result
    }

    private fun lookupPitchForKey(h: Long, key: String, reading: String, hira: String): List<Int> {
        pitchLookupOverride?.let { return it(h, key, reading, hira) }
        val ids = GakuNative.nativeGDictLookupExact(h, key)
        if (ids.isEmpty()) return emptyList()
        val metas = LongArray(ids.size)
        GakuNative.nativeGDictGetMetaBatch(h, ids, metas)

        var fallback: List<Int>? = null
        for (i in ids.indices) {
            val m = metas[i]
            if (m == -1L) continue
            val pp = metaPrimaryPitch(m)
            if (pp >= PITCH_NONE) continue // O(1) skip entries with no pitch (zero Zstd decode!)

            val dec = loadDecodedEntry(ids[i])
            if (dec.pitchText.isEmpty()) {
                // Fallback to EntryMeta2 primary + MultiPitch overflow if pitchText absent
                val mp = if (metaMultiPitch(m)) GakuNative.nativeGDictGetMultiPitch(h, ids[i]) else null
                val list = if (mp != null && mp.isNotEmpty()) mp.map { it.toInt() and 0xFF }.distinct() else listOf(pp)
                if (fallback == null) fallback = list
                continue
            }

            val resolved = resolvePitchText(dec.pitchText, dec.entry.readings, reading, hira)
            if (resolved.exactReadingMatch && resolved.accents.isNotEmpty()) {
                return resolved.accents
            }
            if (fallback == null && resolved.accents.isNotEmpty()) {
                fallback = resolved.accents
            }
        }
        return fallback ?: emptyList()
    }

    /** Batch KANJIDIC lookup; missing literals are absent from the map. */
    fun kanjiBatch(chars: Collection<String>): Map<String, KanjiInfo> {
        val out = HashMap<String, KanjiInfo>(chars.size)
        for (ch in chars) {
            val k = kanji(ch)
            if (k != null) out[ch] = k
        }
        return out
    }

    fun kanji(ch: String): KanjiInfo? {
        if (ch.isEmpty()) return null
        when (val c = kanjiCache.get(ch)) {
            is KanjiInfo -> return c
            NO_KANJI -> return null
        }
        val h = ensureHandle()
        if (h == 0L) return null
        val cp = Character.codePointAt(ch, 0)
        val payload = GakuNative.nativeGDictGetKanjiPayload(h, cp)
        if (payload == null) {
            kanjiCache.put(ch, NO_KANJI)
            return null
        }
        val info = decodeKanjiPayload(ch, payload)
        if (info != null) {
            kanjiCache.put(ch, info)
        } else {
            kanjiCache.put(ch, NO_KANJI)
        }
        return info
    }

    /** Builds a full ParsedWord from a match (best entry first). */
    fun toWord(m: Match, start: Int, status: (String, String) -> WordStatus): ParsedWord {
        val best = entry(m.entryIds.first())
        val reading = best.readingFor(m.term, readingRestrictions(best.id))
        return ParsedWord(
            surface = m.surface, start = start, end = start + m.surface.length,
            lemma = m.term, reading = reading, senses = best.senses,
            status = status(m.term, reading),
            pitchAccents = pitch(m.term, reading),
            deinflection = m.reason, source = "JMdict",
            meta = mapOf("entries" to m.entryIds.take(5).joinToString(",")),
        )
    }

    // ------------------------------------------------------------------------------------------ segmentation

    /**
     * Offline sentence parser: Sudachi segmentation + Jiten-style merging mapped onto JMdict ([SudachiParser]) using the
     * bundled zero-copy `system_compact.gsd` (or optional downloaded full `system_small.dic`) when [preferSudachi] says
     * so, else the built-in [parseBuiltin]. Any Sudachi failure falls back transparently.
     */
    fun parse(text: String, status: (String, String) -> WordStatus, maxLen: Int = 12): ParsedText {
        val s = sudachi
        if (s != null && preferSudachi() && s.isInstalled) {
            runCatching { SudachiParser(this, s).parse(text, status) }.getOrNull()?.let { return it }
        }
        return parseBuiltin(text, status, maxLen)
    }

    /** Sudachi parse path only (no fallback); throws when Sudachi is unavailable. For diagnostics/comparison. */
    fun parseSudachi(text: String, status: (String, String) -> WordStatus): ParsedText =
        SudachiParser(this, sudachi ?: error("Sudachi not configured")).parse(text, status)

    /**
     * Built-in offline sentence parser: dynamic programming over all dictionary matches (exact + deinflected), maximising
     * Σ len² (+ bonus for common words). Unmatched characters become single-char tokens.
     */
    fun parseBuiltin(text: String, status: (String, String) -> WordStatus, maxLen: Int = 12): ParsedText {
        val n = text.length
        val bestScore = DoubleArray(n + 1) { Double.NEGATIVE_INFINITY }
        val back = arrayOfNulls<Pair<Int, Match?>>(n + 1)
        bestScore[0] = 0.0
        val cand = Array(n) { emptyList<Match>() }
        for (i in 0 until n) {
            if (!Kana.isJapanese(text[i])) continue
            val subs = (1..minOf(maxLen, n - i)).map { text.substring(i, i + it) }.takeWhile { s -> s.all { Kana.isJapanese(it) } }
            val hits = matchesBatch(subs)
            cand[i] = subs.flatMap { hits[it].orEmpty().take(1) }
        }
        for (i in 0 until n) {
            if (bestScore[i] == Double.NEGATIVE_INFINITY) continue
            if (bestScore[i] > bestScore[i + 1]) { bestScore[i + 1] = bestScore[i]; back[i + 1] = i to null }
            for (m in cand[i]) {
                val len = m.surface.length
                val sc = bestScore[i] + len * len + (if (m.bestRank < 1000) 0.6 else 0.0) + (if (m.reason.isEmpty()) 0.1 else 0.0)
                if (sc > bestScore[i + len]) { bestScore[i + len] = sc; back[i + len] = i to m }
            }
        }
        val words = ArrayList<ParsedWord>()
        var j = n
        while (j > 0) {
            val (i, m) = back[j] ?: (j - 1 to null)
            if (m != null) words.add(toWord(m, i, status))
            else if (!text[i].isWhitespace()) words.add(ParsedWord(text.substring(i, j), i, j, source = "none"))
            j = i
        }
        words.reverse()
        return ParsedText(text, words, "Offline (JMdict)")
    }

    /** Longest dictionary match starting at [start] – used for manual lookups and correction scoring. */
    fun longestMatch(text: String, start: Int, maxLen: Int = 12): Match? {
        val subs = (1..minOf(maxLen, text.length - start)).map { text.substring(start, start + it) }
        val hits = matchesBatch(subs)
        return subs.reversed().firstNotNullOfOrNull { hits[it]?.firstOrNull() }
    }

    // ------------------------------------------------------------------------------------------ English-to-Japanese Reverse Search (Takaboto style)

    private val reverseCache = SimpleLru<String, List<ReverseSearchResult>>(500)
    @Volatile private var reverseIndex: Map<String, IntArray>? = null
    private val reverseIndexLock = Any()

    /** Total number of entries in gaku.gdict. */
    fun entryCount(): Int {
        val h = ensureHandle()
        if (h == 0L) return 0
        val stats = LongArray(6)
        return if (GakuNative.nativeGDictStats(h, stats)) stats[0].toInt() else 0
    }

    private val commonEntryIds: IntArray by lazy {
        val total = entryCount()
        if (total <= 0) return@lazy IntArray(0)
        val list = ArrayList<Int>(30_000)
        for (i in 0 until total) {
            if (isCommon(i) || freqRank(i) < 25_000) {
                list.add(i)
            }
        }
        list.sortBy { freqRank(it) }
        list.toIntArray()
    }

    /**
     * Reverse dictionary search: English query -> Japanese words (like Takaboto).
     *
     * Searches JMdict definitions for English keywords, ranking exact gloss matches,
     * common vocabulary, and high-frequency terms first.
     */
    fun reverseSearch(query: String, maxResults: Int = 40): List<ReverseSearchResult> {
        val raw = query.trim().lowercase()
        val q = raw.removePrefix("to ").trim()
        if (q.isEmpty()) return emptyList()

        reverseCache.get(q)?.let { return it }

        val h = ensureHandle()
        if (h == 0L) return emptyList()

        val idx = reverseIndex
        if (idx != null) {
            val matchingIds = idx[q]
            if (matchingIds != null && matchingIds.isNotEmpty()) {
                val results = matchingIds.take(maxResults).mapNotNull { eid ->
                    toReverseSearchResult(eid)
                }
                reverseCache.put(q, results)
                return results
            }
        }

        data class ScoredEntry(val score: Int, val rank: Int, val result: ReverseSearchResult)
        val candidates = ArrayList<ScoredEntry>()
        val idsToScan = commonEntryIds
        val toQ = "to $q"

        for (eid in idsToScan) {
            val dec = loadDecodedEntry(eid)
            val entry = dec.entry
            if (entry.senses.isEmpty()) continue

            var bestScore = 0
            val allGlosses = ArrayList<String>()
            for ((si, s) in entry.senses.withIndex()) {
                val isPrimary = si == 0
                for (g in s.glosses) {
                    allGlosses.add(g)
                    val gl = g.lowercase().trim()
                    val sc = when {
                        gl == q || gl == toQ -> if (isPrimary) 1000 else 600
                        gl.startsWith("$q ") || gl.startsWith("$toQ ") || gl.startsWith("$q,") || gl.startsWith("$q;") ->
                            if (isPrimary) 300 else 180
                        gl.contains(" $q ") || gl.contains(" $q,") || gl.contains(" $q;") -> 70
                        gl.contains(q) -> 30
                        else -> 0
                    }
                    if (sc > bestScore) bestScore = sc
                }
            }

            if (bestScore > 0) {
                val term = entry.kanji.firstOrNull() ?: entry.readings.firstOrNull().orEmpty()
                if (term.isNotEmpty()) {
                    val reading = entry.readingFor(term, dec.restr)
                    val pos = entry.senses.asSequence().flatMap { it.pos.asSequence() }.distinct().toList()
                    val isCom = isCommon(eid)
                    val rank = if (isCom) entry.rank.coerceAtMost(10_000) else entry.rank
                    val res = ReverseSearchResult(
                        entryId = eid,
                        term = term,
                        reading = reading,
                        glosses = allGlosses,
                        pos = pos,
                        rank = entry.rank,
                        isCommon = isCom,
                    )
                    candidates.add(ScoredEntry(bestScore, rank, res))
                }
            }
        }

        candidates.sortWith(compareByDescending<ScoredEntry> { it.score }.thenBy { it.rank })
        val results = candidates.take(maxResults).map { it.result }
        reverseCache.put(q, results)
        return results
    }

    private fun toReverseSearchResult(eid: Int): ReverseSearchResult? {
        val dec = loadDecodedEntry(eid)
        val entry = dec.entry
        val term = entry.kanji.firstOrNull() ?: entry.readings.firstOrNull().orEmpty()
        if (term.isEmpty()) return null
        val reading = entry.readingFor(term, dec.restr)
        val glosses = entry.senses.flatMap { it.glosses }
        val pos = entry.senses.flatMap { it.pos }.distinct()
        return ReverseSearchResult(
            entryId = eid,
            term = term,
            reading = reading,
            glosses = glosses,
            pos = pos,
            rank = entry.rank,
            isCommon = isCommon(eid),
        )
    }

    /** Pre-warms or builds the reverse search index on a background thread. */
    fun warmUpReverseIndex() {
        if (reverseIndex != null) return
        synchronized(reverseIndexLock) {
            if (reverseIndex != null) return
            val map = HashMap<String, MutableList<Int>>(30_000)
            val ids = commonEntryIds
            for (eid in ids) {
                val dec = loadDecodedEntry(eid)
                for (s in dec.entry.senses) {
                    for (g in s.glosses) {
                        for (token in g.lowercase().split(Regex("[^a-z0-9]+"))) {
                            val t = token.trim()
                            if (t.length >= 2 && t != "to" && t != "of" && t != "in" && t != "on" && t != "at" && t != "by" && t != "or" && t != "and" && t != "the" && t != "a" && t != "an") {
                                map.getOrPut(t) { ArrayList(2) }.add(eid)
                            }
                        }
                    }
                }
            }
            val frozen = HashMap<String, IntArray>(map.size)
            for ((k, v) in map) {
                v.sortBy { freqRank(it) }
                frozen[k] = v.distinct().toIntArray()
            }
            reverseIndex = frozen
        }
    }

    companion object {
        private val NO_KANJI = Any()
        private const val ASSET_GDICT = "dict/gaku.gdict"
        private const val RESTR_SENTINEL = "\u241E" // ␞
        private const val INFO_SENTINEL = "\u241F"  // ␟

        internal const val FREQ_UNRANKED = 0xFFFF
        internal const val PITCH_NONE = 31

        // 12-bit EntryMeta2 POS mask constants (must match native/gaku-native/include/gaku_native/gdict_format.h)
        internal const val POS_V1 = 1 shl 0
        internal const val POS_V5 = 1 shl 1
        internal const val POS_ADJ_I = 1 shl 2
        internal const val POS_ADJ_NA = 1 shl 3
        internal const val POS_VK = 1 shl 4
        internal const val POS_VS = 1 shl 5
        internal const val POS_N = 1 shl 6
        internal const val POS_ADV = 1 shl 7
        internal const val POS_PRT = 1 shl 8
        internal const val POS_AUX = 1 shl 9
        internal const val POS_EXP = 1 shl 10
        internal const val POS_PN = 1 shl 11

        /** Opens a standalone `.gdict` file from disk (primarily for JVM unit tests and CLI tooling). */
        fun openFile(gdictFile: File, deinflector: Deinflector): Dictionary =
            Dictionary(
                opener = {
                    if (!GakuNative.isLoaded) 0L else GakuNative.nativeGDictOpenPath(gdictFile.absolutePath)
                },
                deinflectorProvider = { deinflector },
            )

        /** Pure-JVM test factory with an injectable pitch lookup backend (no native library required). */
        internal fun forPitchCacheTest(
            lookup: (key: String, reading: String, hira: String) -> List<Int>,
        ): Dictionary =
            Dictionary(
                opener = { 1L },
                deinflectorProvider = { Deinflector(java.io.BufferedReader(java.io.StringReader(""))) },
                pitchLookupOverride = { _, key, reading, hira -> lookup(key, reading, hira) },
            )

        internal fun metaFreqRank(meta: Long): Int = (meta and 0xFFFFL).toInt()
        internal fun metaPosMask(meta: Long): Int = ((meta ushr 16) and 0xFFFL).toInt()
        internal fun metaIsCommon(meta: Long): Boolean = ((meta ushr 28) and 1L) != 0L
        internal fun metaJlpt(meta: Long): Int = ((meta ushr 29) and 0x7L).toInt()
        internal fun metaPrimaryPitch(meta: Long): Int = ((meta ushr 56) and 0x1FL).toInt()
        internal fun metaMultiPitch(meta: Long): Boolean = ((meta ushr 61) and 1L) != 0L
        internal fun metaKanaOnly(meta: Long): Boolean = ((meta ushr 62) and 1L) != 0L
        internal fun metaHasRestr(meta: Long): Boolean = ((meta ushr 63) and 1L) != 0L

        internal fun posMaskMatchesDeinflector(type: Int, posMask: Int): Boolean {
            if (type == 0xFF) return true
            return ((type and 1) != 0 && (posMask and POS_V1) != 0) ||
                ((type and 2) != 0 && (posMask and POS_V5) != 0) ||
                ((type and 4) != 0 && (posMask and POS_ADJ_I) != 0) ||
                ((type and 8) != 0 && (posMask and POS_VK) != 0) ||
                ((type and 16) != 0 && (posMask and POS_VS) != 0)
        }

        internal fun posMaskToCsv(posMask: Int): String {
            if (posMask == 0) return ""
            val sb = StringBuilder(32)
            fun add(tag: String) {
                if (sb.isNotEmpty()) sb.append(',')
                sb.append(tag)
            }
            if ((posMask and POS_V1) != 0) add("v1")
            if ((posMask and POS_V5) != 0) add("v5")
            if ((posMask and POS_ADJ_I) != 0) add("adj-i")
            if ((posMask and POS_ADJ_NA) != 0) add("adj-na")
            if ((posMask and POS_VK) != 0) add("vk")
            if ((posMask and POS_VS) != 0) add("vs")
            if ((posMask and POS_N) != 0) add("n")
            if ((posMask and POS_ADV) != 0) add("adv")
            if ((posMask and POS_PRT) != 0) add("prt")
            if ((posMask and POS_AUX) != 0) add("aux")
            if ((posMask and POS_EXP) != 0) add("exp")
            if ((posMask and POS_PN) != 0) add("pn")
            return sb.toString()
        }

        private fun openFromAssets(context: Context): Long {
            if (!GakuNative.isLoaded) return 0L
            // Clean up legacy 63 MB extracted SQLite DB if upgrading from an older version
            runCatching {
                val legacyDb = File(context.noBackupFilesDir, "gaku_dict.db")
                if (legacyDb.isFile) legacyDb.delete()
                val legacyStamp = File(context.noBackupFilesDir, "gaku_dict.stamp")
                if (legacyStamp.isFile) legacyStamp.delete()
            }
            // Fast path: zero-copy mmap directly from APK (0 ms extraction, 0 bytes extracted disk!)
            runCatching {
                context.assets.openFd(ASSET_GDICT).use { afd ->
                    val h = GakuNative.nativeGDictOpenFd(
                        afd.parcelFileDescriptor.fd,
                        afd.startOffset,
                        afd.length,
                    )
                    if (h != 0L) return h
                }
            }
            // Graceful fallback when asset is compressed (e.g. unit/instrumentation test APK)
            val target = File(context.noBackupFilesDir, "gaku.gdict")
            val stamp = File(context.noBackupFilesDir, "gaku.gdict.stamp")
            val version = AssetStamp.of(context)
            if (!target.exists() || !stamp.exists() || runCatching { stamp.readText() }.getOrNull() != version) {
                target.parentFile?.mkdirs()
                val tmp = File(target.path + ".tmp")
                context.assets.open(ASSET_GDICT).use { i ->
                    tmp.outputStream().use { o -> i.copyTo(o, 1 shl 16) }
                }
                target.delete()
                check(tmp.renameTo(target)) { "could not install gaku.gdict" }
                stamp.writeText(version)
            }
            return GakuNative.nativeGDictOpenPath(target.absolutePath)
        }

        private fun parseGdk2JmdictJson(id: Int, rank: Int, jsonStr: String): DecodedEntry {
            val root = JsonParser.parseString(jsonStr).asJsonObject
            val kanji = ArrayList<String>()
            root.getAsJsonArray("kanji")?.forEach { kanji.add(it.asString) }
            val readings = ArrayList<String>()
            root.getAsJsonArray("readings")?.forEach { readings.add(it.asString) }
            val pitchText = root.get("pitch")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            val miscPerSense = ArrayList<String>()
            root.getAsJsonArray("misc")?.forEach { miscPerSense.add(it.asString) }

            val restr = HashMap<String, MutableList<String>>()
            val senses = ArrayList<Sense>()
            val sensesArr = root.getAsJsonArray("senses")
            if (sensesArr != null) {
                for (si in 0 until sensesArr.size()) {
                    val so = sensesArr[si].asJsonObject
                    val posStr = so.get("pos")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                    val posList = if (posStr.isEmpty()) emptyList() else posStr.split(',').filter { it.isNotEmpty() }
                    val glosses = ArrayList<String>()
                    var info = ""
                    so.getAsJsonArray("glosses")?.forEach { gElem ->
                        val g = gElem.asString
                        when {
                            g.startsWith(INFO_SENTINEL) -> info = g.substring(INFO_SENTINEL.length)
                            g.startsWith(RESTR_SENTINEL) -> parseRestrSpec(g.substring(RESTR_SENTINEL.length), readings, kanji, restr)
                            g.isNotEmpty() -> glosses.add(g)
                        }
                    }
                    val miscStr = miscPerSense.getOrNull(si).orEmpty()
                    val miscList = if (miscStr.isEmpty()) emptyList() else miscStr.split(',').filter { it.isNotEmpty() }
                    senses.add(Sense(posList, glosses, miscList, info))
                }
            }
            return DecodedEntry(DictEntry(id, kanji, readings, senses, rank), restr, pitchText)
        }

        private fun parseRestrSpec(
            spec: String,
            readings: List<String>,
            kanji: List<String>,
            out: HashMap<String, MutableList<String>>,
        ) {
            if (spec.isEmpty()) return
            for (part in spec.split(';')) {
                val colon = part.indexOf(':')
                if (colon <= 0) continue
                val ri = part.substring(0, colon).toIntOrNull() ?: continue
                val reading = readings.getOrNull(ri) ?: continue
                val list = out.getOrPut(reading) { ArrayList() }
                val kpart = part.substring(colon + 1)
                if (kpart.isEmpty()) {
                    list.add("")
                } else {
                    for (ks in kpart.split(',')) {
                        val ki = ks.toIntOrNull() ?: continue
                        kanji.getOrNull(ki)?.let { list.add(it) }
                    }
                }
            }
        }

        private data class PitchResolution(val accents: List<Int>, val exactReadingMatch: Boolean)

        private fun resolvePitchText(
            pitchText: String,
            readings: List<String>,
            queryReading: String,
            queryHira: String,
        ): PitchResolution {
            val matchedRi = if (queryReading.isEmpty()) -1 else readings.indexOfFirst { r ->
                r == queryReading || Kana.toHiragana(r) == queryHira
            }
            if (':' !in pitchText) {
                val acc = parseAccentsCsv(pitchText)
                val exact = matchedRi >= 0 || readings.isEmpty() || queryReading.isEmpty()
                return PitchResolution(acc, exact)
            }
            var firstAcc: List<Int> = emptyList()
            for (part in pitchText.split(';')) {
                val colon = part.indexOf(':')
                if (colon <= 0) continue
                val ri = part.substring(0, colon).toIntOrNull() ?: continue
                val acc = parseAccentsCsv(part.substring(colon + 1))
                if (firstAcc.isEmpty()) firstAcc = acc
                if (matchedRi >= 0 && ri == matchedRi) {
                    return PitchResolution(acc, true)
                }
            }
            return PitchResolution(if (matchedRi < 0) firstAcc else emptyList(), false)
        }

        private fun parseAccentsCsv(csv: String): List<Int> =
            csv.split(',').mapNotNull { it.trim().toIntOrNull() }.distinct()

        internal fun decodeKanjiPayload(literal: String, payload: ByteArray): KanjiInfo? {
            if (payload.size < 8) return null
            var pos = 0
            val strokes = payload[pos++].toInt() and 0xFF
            val grade = payload[pos++].toInt() and 0xFF
            val jlpt = payload[pos++].toInt() and 0xFF
            val freq = (payload[pos].toInt() and 0xFF) or ((payload[pos + 1].toInt() and 0xFF) shl 8)
            pos += 2

            fun readUleb(): Int {
                var res = 0
                var shift = 0
                while (pos < payload.size && shift <= 28) {
                    val b = payload[pos++].toInt() and 0xFF
                    res = res or ((b and 0x7F) shl shift)
                    if ((b and 0x80) == 0) return res
                    shift += 7
                }
                return -1
            }

            fun readStringList(): List<String>? {
                if (pos >= payload.size) return null
                val count = payload[pos++].toInt() and 0xFF
                val list = ArrayList<String>(count)
                for (i in 0 until count) {
                    val len = readUleb()
                    if (len < 0 || pos + len > payload.size) return null
                    list.add(String(payload, pos, len, Charsets.UTF_8))
                    pos += len
                }
                return list
            }

            val onyomi = readStringList() ?: return null
            val kunyomi = readStringList() ?: return null
            val meanings = readStringList() ?: return null
            return KanjiInfo(
                literal = literal,
                onyomi = onyomi,
                kunyomi = kunyomi,
                meanings = meanings,
                strokes = if (strokes == 0) null else strokes,
                grade = if (grade == 0) null else grade,
                jlpt = if (jlpt == 0) null else jlpt,
                freq = if (freq == 0) null else freq,
            )
        }
    }
}
