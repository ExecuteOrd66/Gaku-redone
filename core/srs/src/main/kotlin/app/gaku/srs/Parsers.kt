package app.gaku.srs

import app.gaku.dictionary.Dictionary
import app.gaku.dictionary.UserDb
import app.gaku.model.Kana
import app.gaku.model.ParsedText
import app.gaku.model.ParsedWord
import app.gaku.model.Sense
import app.gaku.model.WordStatus
import app.gaku.srs.local.LocalSrs
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

interface SentenceParser {
    val name: String
    suspend fun parse(text: String): ParsedText
}

class LocalParser(private val dict: Dictionary, private val user: UserDb, private val srs: LocalSrs? = null, private val settings: SrsSettings? = null) : SentenceParser {
    override val name = "Offline (JMdict)"
    override suspend fun parse(text: String): ParsedText = withContext(Dispatchers.Default) {
        dict.parse(text, { t, r -> localStatus(settings, srs, user, t, r) })
    }
}

/**
 * Who owns the review schedule:
 *  - "jiten": Jiten is the source of truth; Gaku mirrors the Jiten cards + FSRS parameters locally, reviews offline with its
 *    own FSRS and uploads the timestamped review logs later (see JitenSync). Default whenever a Jiten key is set.
 *  - "remote": the remote SRS (JPDB, or Jiten live) schedules; offline grades are replayed through the outbox.
 *  - "local": Gaku's FSRS only, no sync.
 */
fun SrsSettings.resolvedSrsMode(): String = when (srsMode) {
    "local", "remote" -> srsMode
    "jiten" -> if (jitenKey.isNotBlank()) "jiten" else "local"
    else -> when {
        jitenKey.isNotBlank() && parserBackend != "jpdb" -> "jiten"
        parserBackend == "jpdb" && jpdbKey.isNotBlank() -> "remote"
        else -> "local"
    }
}

/** True when Gaku's FSRS schedules reviews on the device (local-only or Jiten-synced). */
fun SrsSettings.isLocalSrs() = resolvedSrsMode() != "remote"

fun SrsSettings.isJitenSync() = resolvedSrsMode() == "jiten"

/** Manual flags (blacklist / never-forget) always come from UserDb; in local mode an active card's projection comes next. */
internal fun localStatus(settings: SrsSettings?, srs: LocalSrs?, user: UserDb, lemma: String, reading: String): WordStatus {
    val u = user.status(lemma, reading)
    if (u == WordStatus.DISMISSED || u == WordStatus.MASTERED) return u
    if (srs != null && settings != null && settings.isLocalSrs()) srs.status(lemma, reading)?.let { return it }
    return u
}

/**
 * Remote mode: remote status is authoritative except local manual flags (DISMISSED/MASTERED); a local status is also
 * used while the remote knows nothing yet (offline mining waiting in the outbox). Local mode: the local status wins.
 */
private fun mergeStatus(remote: WordStatus, settings: SrsSettings, srs: LocalSrs?, user: UserDb, lemma: String, reading: String): WordStatus {
    if (settings.resolvedSrsMode() == "local" && srs != null) return localStatus(settings, srs, user, lemma, reading)
    val u = user.status(lemma, reading)
    if (u == WordStatus.DISMISSED || u == WordStatus.MASTERED) return u
    // Jiten-synced: the local mirror is newer than the server between syncs (offline reviews), so it wins when present.
    if (settings.isJitenSync() && srs != null) srs.status(lemma, reading)?.let { return it }
    return if (remote == WordStatus.UNKNOWN) u else remote
}

// -------------------------------------------------------------------------------------------------- Jiten

/** Jiten.moe reader API (same contract as JitenReader): POST {base}/reader/parse, Authorization: ApiKey <key>. */
class JitenParser(private val settings: SrsSettings, private val user: UserDb, private val srs: LocalSrs? = null) : SentenceParser {
    override val name = "Jiten.moe"

    override suspend fun parse(text: String): ParsedText {
        val resp = Jiten.call(settings, "reader/parse", mapOf("text" to listOf(text))).asJsonObject
        val vocab = HashMap<String, JsonObject>()
        resp.getAsJsonArray("vocabulary")?.forEach { v ->
            val o = v.asJsonObject
            vocab["${o.get("wordId").asInt}:${o.get("readingIndex").asInt}"] = o
        }
        val group = resp.getAsJsonArray("tokens")?.firstOrNull()?.asJsonArray ?: JsonArray()
        val words = group.mapNotNull { t ->
            val o = t.asJsonObject
            val wordId = o.get("wordId").asInt
            val ri = o.get("readingIndex").asInt
            val start = o.get("start").asInt.coerceIn(0, text.length)
            val end = (o.get("end")?.asInt ?: (start + o.get("length").asInt)).coerceIn(start, text.length)
            if (end <= start) return@mapNotNull null
            val v = vocab["$wordId:$ri"]
            val conj = o.getAsJsonArray("conjugations")?.map { it.asString }.orEmpty()
            toWord(text.substring(start, end), start, end, wordId, ri, v, conj)
        }
        return ParsedText(text, words, name)
    }

    private fun toWord(surface: String, s: Int, e: Int, wordId: Int, ri: Int, v: JsonObject?, conj: List<String>): ParsedWord {
        val spelling = v?.get("spelling")?.asString ?: surface
        val reading = plainReading(v?.get("reading")?.asString.orEmpty())
        val chunks = v?.getAsJsonArray("meaningsChunks")
        val chunkPos = v?.getAsJsonArray("meaningsPartOfSpeech")
        val senses = chunks?.mapIndexed { i, c ->
            Sense(chunkPos?.getOrNull(i)?.takeIf { it.isJsonArray }?.asJsonArray?.map { it.asString } ?: emptyList(), c.asJsonArray.map { it.asString })
        } ?: emptyList()
        val pitch = v?.get("pitchAccents")?.takeIf { it.isJsonArray }?.asJsonArray?.map { it.asInt } ?: emptyList()
        val states = v?.getAsJsonArray("knownState")?.map { it.asInt } ?: emptyList()
        val remote = Jiten.statusOf(states)
        return ParsedWord(
            surface, s, e, lemma = spelling, reading = reading, senses = senses,
            status = mergeStatus(remote, settings, srs, user, spelling, reading), pitchAccents = pitch,
            deinflection = conj.joinToString(" « "), source = name,
            meta = mapOf("wordId" to wordId.toString(), "readingIndex" to ri.toString()),
        )
    }

    private fun JsonArray.getOrNull(i: Int) = if (i < size()) get(i) else null

    /** "食[た]べる" -> "たべる" */
    private fun plainReading(annotated: String) =
        annotated.replace(Regex("[^\\[\\]\u3040-\u30ff]+\\[([^\\]]*)]"), "$1")
}

object Jiten {
    suspend fun call(settings: SrsSettings, action: String, body: Any?): JsonElement {
        val base = settings.jitenUrl.trimEnd('/')
        val r = Http.post("$base/$action", body ?: emptyMap<String, Any>(), apiKey = settings.jitenKey)
        if (r.isJsonObject && r.asJsonObject.has("error_message")) throw ApiException(200, r.asJsonObject.get("error_message").asString)
        return r
    }

    /** knownState codes: 0 new, 1 young, 2 mature, 3 blacklisted, 4 due, 5 mastered, 6 redundant, 7 suspended. */
    fun statusOf(states: List<Int>): WordStatus = when {
        states.isEmpty() -> WordStatus.UNKNOWN
        4 in states -> WordStatus.DUE
        3 in states -> WordStatus.DISMISSED
        5 in states -> WordStatus.MASTERED
        2 in states -> WordStatus.MATURE
        1 in states -> WordStatus.LEARNING
        7 in states -> WordStatus.DISMISSED
        else -> WordStatus.UNKNOWN
    }
}

// -------------------------------------------------------------------------------------------------- JPDB

/** jpdb.io API v1 (Bearer auth). Fields follow the jpdb browser reader that JitenReader is derived from. */
class JpdbParser(private val settings: SrsSettings, private val user: UserDb, private val srs: LocalSrs? = null) : SentenceParser {
    override val name = "JPDB"

    override suspend fun parse(text: String): ParsedText {
        val body = mapOf(
            "text" to listOf(text),
            "position_length_encoding" to "utf16",
            "token_fields" to listOf("vocabulary_index", "position", "length", "furigana"),
            "vocabulary_fields" to listOf("vid", "sid", "rid", "spelling", "reading", "frequency_rank", "part_of_speech",
                "meanings_chunks", "meanings_part_of_speech", "card_state", "pitch_accent"),
        )
        val resp = Http.post("https://jpdb.io/api/v1/parse", body, bearer = settings.jpdbKey).asJsonObject
        val vocab = resp.getAsJsonArray("vocabulary")
        val tokens = resp.getAsJsonArray("tokens").firstOrNull()?.let { if (it.isJsonArray && it.asJsonArray.firstOrNull()?.isJsonArray == true) it.asJsonArray else null }
            ?: resp.getAsJsonArray("tokens")
        val words = tokens.map { tok ->
            val t = tok.asJsonArray
            val v = vocab[t[0].asInt].asJsonArray
            val start = t[1].asInt.coerceIn(0, text.length)
            val end = (start + t[2].asInt).coerceIn(start, text.length)
            val vid = v[0].asLong; val sid = v[1].asLong
            val spelling = v[3].asString; val reading = v[4].asString
            val chunks = v[7].takeIf { it.isJsonArray }?.asJsonArray
            val chunkPos = v[8].takeIf { it.isJsonArray }?.asJsonArray
            val senses = chunks?.mapIndexed { i, c ->
                Sense(chunkPos?.get(i)?.takeIf { it.isJsonArray }?.asJsonArray?.map { it.asString } ?: emptyList(), c.asJsonArray.map { it.asString })
            } ?: emptyList()
            val pitch = v[10].takeIf { it.isJsonArray }?.asJsonArray?.map { it.asString } ?: emptyList()
            ParsedWord(
                text.substring(start, end), start, end, lemma = spelling, reading = reading, senses = senses,
                status = mergeStatus(mapState(v[9]), settings, srs, user, spelling, reading),
                pitchAccents = pitch.mapNotNull { downstepFromLH(it) }, source = name,
                meta = mapOf("vid" to vid.toString(), "sid" to sid.toString()),
            )
        }
        return ParsedText(text, words, name)
    }

    private fun downstepFromLH(p: String): Int? {
        if (p.isEmpty()) return null
        if (p[0] == 'H') return 1
        val hi = p.indexOf('H')
        if (hi < 0) return 0
        val drop = p.indexOf('L', hi)
        return if (drop < 0) 0 else drop
    }

    private fun mapState(state: JsonElement?): WordStatus {
        if (state == null || state.isJsonNull) return WordStatus.UNKNOWN
        val arr = if (state.isJsonArray) state.asJsonArray.map { it.asString } else listOf(state.asString)
        var s = arr.firstOrNull() ?: "new"
        if ((s == "locked" || s == "redundant") && arr.size > 1) s = arr[1]
        return when (s) {
            "new" -> WordStatus.UNKNOWN
            "never-forget" -> WordStatus.MASTERED
            "due", "failed" -> WordStatus.DUE
            "suspended", "blacklisted" -> WordStatus.DISMISSED
            "learning" -> WordStatus.LEARNING
            "known" -> WordStatus.KNOWN
            else -> WordStatus.UNKNOWN
        }
    }
}

/** Settings snapshot needed by remote services (implemented by the app's preferences). */
interface SrsSettings {
    val parserBackend: String // offline | jiten | jpdb
    val jitenUrl: String
    val jitenKey: String
    val jpdbKey: String
    val jpdbMiningDeck: String
    val jitenStudyDeck: String
    /** auto | none | jiten | jpdb – where offline reviews are synced. */
    val syncTarget: String
    val youngThresholdDays: Int
    val ankiTarget: String // none | ankidroid | ankiconnect
    val ankiConnectUrl: String
    val ankiDeck: String
    val ankiModel: String
    /** auto | jiten | local | remote – who owns the review schedule (see [resolvedSrsMode]). */
    val srsMode: String get() = "auto"
    /** FSRS-7 | FSRS-6 */
    val fsrsVersion: String get() = "FSRS-7"
    val desiredRetention: Double get() = 0.90
    val newCardsPerDay: Int get() = 20
}
