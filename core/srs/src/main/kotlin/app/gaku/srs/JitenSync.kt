package app.gaku.srs

import app.gaku.fsrs.Rating
import app.gaku.fsrs.Schedulers
import app.gaku.srs.local.LocalSrs
import app.gaku.srs.local.RemoteCard
import app.gaku.srs.local.RemoteParams
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.UUID

data class JitenSyncReport(val uploaded: Int, val rejected: Int, val added: Int, val updated: Int, val removed: Int, val message: String)

/**
 * Jiten is the source of truth; Gaku reviews offline against a local mirror and syncs later.
 *
 *  push: cards with un-uploaded reviews go to POST user/vocabulary/import-from-anki (Overwrite=true). That endpoint keeps the
 *        real review timestamps, de-duplicates logs Jiten already has (to the second), replays the whole history with the
 *        user's FSRS parameters, and lets the most recently studied side own the schedule.
 *  pull: GET srs/settings + srs/study-settings (FSRS version/weights/retention, learning steps, new cards per day) and
 *        GET user/vocabulary/export (every card with its full review log) replace the local mirror.
 *
 * Push always runs before pull so a pull never overwrites reviews Jiten hasn't seen.
 */
class JitenSync(private val settings: SrsSettings, private val local: LocalSrs, private val onFlags: (List<Triple<String, String, Int>>) -> Unit) {

    private val base get() = settings.jitenUrl.trimEnd('/')

    private suspend fun get(path: String): JsonElement = Http.request("GET", "$base/$path", null, apiKey = settings.jitenKey, slow = true)
    private suspend fun post(path: String, body: Any): JsonElement = Http.request("POST", "$base/$path", body, apiKey = settings.jitenKey, slow = true)

    suspend fun sync(): JitenSyncReport = withContext(Dispatchers.IO) {
        val (up, rej) = push()
        pullParams()
        val r = pullCards()
        val msg = buildString {
            append(if (up > 0) "Uploaded $up card${if (up == 1) "" else "s"}" else "Nothing to upload")
            append(" · ").append(r.added + r.updated).append(" cards from Jiten")
            if (rej > 0) append(" · $rej not found on Jiten")
        }
        local.putMeta("last_sync", System.currentTimeMillis().toString())
        JitenSyncReport(up, rej, r.added, r.updated, r.removed, msg)
    }

    fun lastSync(): Long? = local.meta("last_sync")?.toLongOrNull()

    // ------------------------------------------------------------------------------------------------ push

    private fun iso(ms: Long) = Instant.ofEpochMilli(ms).toString()

    /** Returns (uploaded, rejected). */
    suspend fun push(): Pair<Int, Int> {
        val cards = local.dirtyCards()
        if (cards.isEmpty()) return 0 to 0
        var uploaded = 0; var rejected = 0
        val batchId = UUID.randomUUID().toString()
        for (chunk in cards.chunked(100)) {
            val startedAt = System.currentTimeMillis()
            val keyed = chunk.associateBy { it.lemma to it.reading }
            val body = mapOf(
                "cards" to chunk.map { c ->
                    val logs = local.logs(c.id)
                    mapOf(
                        "card" to buildMap {
                            put("word", c.lemma)
                            if (c.reading.isNotBlank()) put("reading", c.reading)
                            put("state", c.state.phase.ordinal.coerceAtLeast(1))
                            put("reps", logs.size); put("lapses", c.state.lapses)
                            put("due", iso(c.state.due))
                            c.state.lastReview?.let { put("lastReview", iso(it)) }
                        },
                        "reviewLogs" to logs.map { mapOf("rating" to it.rating.value, "reviewDateTime" to iso(it.ts)) },
                    )
                },
                "overwrite" to true, "parseWords" to false, "batchId" to batchId, "deckName" to "Gaku",
            )
            val r = post("user/vocabulary/import-from-anki", body).takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
            val skipped = HashSet<String>()
            for (k in listOf("skippedWords", "skippedWordsReadingMismatch", "skippedWordsNoReviews")) {
                r.getAsJsonArray(k)?.forEach { e -> skipped += e.asString.substringBefore(" (").trim() }
            }
            val bad = keyed.filter { (k, _) -> k.first in skipped }.values.map { it.id }
            val good = chunk.map { it.id } - bad.toSet()
            local.markSynced(good, startedAt)
            if (bad.isNotEmpty()) local.markRejected(bad, "Jiten does not know this word/reading")
            uploaded += good.size; rejected += bad.size
        }
        return uploaded to rejected
    }

    // ------------------------------------------------------------------------------------------------ pull

    suspend fun pullParams() {
        val fsrs = get("srs/settings").asJsonObject
        val weights = fsrs.get("parameters")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
            .split(",").mapNotNull { it.trim().toDoubleOrNull() }
        val version = when (weights.size) {
            34 -> Schedulers.FSRS7
            21 -> Schedulers.FSRS6
            else -> if (fsrs.get("version")?.asInt == 6) Schedulers.FSRS6 else Schedulers.FSRS7
        }
        val retention = fsrs.get("desiredRetention")?.asDouble ?: settings.desiredRetention
        val study = runCatching { get("srs/study-settings").asJsonObject }.getOrNull()
        fun steps(k: String) = study?.get(k)?.takeIf { it.isJsonArray }?.asJsonArray?.map { it.asInt }
        local.setRemoteParams(RemoteParams(
            version = version,
            weights = weights.takeIf { it.size == 34 || it.size == 21 }?.toDoubleArray(),
            desiredRetention = retention,
            learningSteps = steps("learningSteps") ?: listOf(10),
            relearningSteps = steps("relearningSteps") ?: listOf(10),
            newPerDay = study?.get("newCardsPerDay")?.takeIf { !it.isJsonNull }?.asInt,
        ))
    }

    suspend fun pullCards(): LocalSrs.ApplyResult {
        val export = get("user/vocabulary/export?includeWordText=true").asJsonObject
        val cards = export.getAsJsonArray("cards") ?: export.getAsJsonArray("Cards") ?: error("Unexpected Jiten export format")
        val remote = cards.mapNotNull { e ->
            val o = e.asJsonObject
            val text = o.get("t")?.takeIf { !it.isJsonNull }?.asString ?: return@mapNotNull null
            RemoteCard(
                wordId = o.get("w").asInt, readingIndex = o.get("r").asInt, text = text,
                reading = o.get("k")?.takeIf { !it.isJsonNull }?.asString.orEmpty(),
                state = o.get("s").asInt, step = o.get("sp")?.takeIf { !it.isJsonNull }?.asInt,
                due = o.get("du").asLong * 1000, lastReview = o.get("lr")?.takeIf { !it.isJsonNull }?.asLong?.times(1000),
                created = (o.get("ca")?.asLong ?: 0L) * 1000,
                logs = o.getAsJsonArray("l")?.mapNotNull { l ->
                    val lo = l.asJsonObject
                    val rating = Rating.entries.firstOrNull { it.value == lo.get("r").asInt } ?: return@mapNotNull null
                    lo.get("dt").asLong * 1000 to rating
                }.orEmpty(),
            )
        }
        val r = local.applyRemote(remote, deleteMissing = true)
        if (r.flags.isNotEmpty()) onFlags(r.flags)
        return r
    }

}
