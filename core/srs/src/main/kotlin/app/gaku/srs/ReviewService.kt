package app.gaku.srs

import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.content.ContextCompat
import app.gaku.dictionary.PendingAction
import app.gaku.dictionary.UserDb
import app.gaku.model.CardContext
import app.gaku.model.Grade
import app.gaku.model.MiningAction
import app.gaku.model.ParsedWord
import app.gaku.model.WordStatus
import app.gaku.srs.local.LocalSrs
import app.gaku.srs.local.formatInterval
import app.gaku.srs.local.label
import app.gaku.srs.local.toRating
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

data class ActionResult(val status: WordStatus, val message: String, val ok: Boolean = true)

data class SyncReport(val synced: Int, val remaining: Int, val failed: Int, val message: String)

/**
 * Offline-first review/mining:
 *  1. The new status is written to the local user DB immediately (overlay updates at once).
 *  2. If a remote SRS is configured (Jiten preferred, JPDB optional) the action is appended to the sync outbox.
 *  3. The outbox is flushed now if possible; otherwise later by SyncWorker (network-constrained) or "Sync now".
 * Words looked up offline have no remote ids yet – they are resolved at sync time by asking the remote parser.
 */
class ReviewService(
    private val context: Context,
    private val settings: SrsSettings,
    private val user: UserDb,
    /** Local FSRS card store (used when [isLocalMode]). */
    val local: LocalSrs = LocalSrs(context, settings),
) {

    private val flushLock = Mutex()

    /** Called after a local review/mining change (the app schedules a background sync). */
    var onLocalChange: (() -> Unit)? = null

    /** Jiten-as-source-of-truth sync of the local FSRS mirror. */
    val jiten = JitenSync(settings, local) { flags ->
        for ((lemma, reading, st) in flags) user.setStatus(lemma, reading, if (st == 5) WordStatus.MASTERED else WordStatus.DISMISSED)
    }

    /** True when Gaku's own FSRS schedules reviews on the device (local-only or Jiten-synced). */
    fun isLocalMode() = settings.isLocalSrs()

    /** Jiten owns the cards; Gaku reviews offline and uploads the timestamped logs later. */
    fun isJitenSync() = settings.isJitenSync()

    /** Local reviews + queued actions not yet on the remote. */
    fun pendingCount(): Int = user.pendingCount() + if (isJitenSync()) runCatching { local.dirtyCount() }.getOrDefault(0) else 0

    /** Remote SRS the outbox syncs to, or null for local-only. */
    fun syncTarget(): String? {
        if (isJitenSync()) return "jiten"
        if (isLocalMode()) return null
        val t = when (settings.syncTarget) {
            "none" -> null
            "jiten", "jpdb" -> settings.syncTarget
            else -> when {
                settings.parserBackend == "jpdb" -> "jpdb"
                settings.parserBackend == "jiten" -> "jiten"
                settings.jitenKey.isNotBlank() -> "jiten"
                settings.jpdbKey.isNotBlank() -> "jpdb"
                else -> null
            }
        }
        return when (t) {
            "jiten" -> t.takeIf { settings.jitenKey.isNotBlank() }
            "jpdb" -> t.takeIf { settings.jpdbKey.isNotBlank() }
            else -> null
        }
    }

    suspend fun mine(word: ParsedWord, action: MiningAction, ctx: CardContext? = null): ActionResult {
        val newStatus = when (action) {
            MiningAction.ADD -> WordStatus.LEARNING
            MiningAction.BLACKLIST -> WordStatus.DISMISSED
            MiningAction.NEVER_FORGET -> WordStatus.MASTERED
            MiningAction.RESET -> WordStatus.UNKNOWN
        }
        if (isLocalMode()) return withContext(Dispatchers.IO) {
            user.setStatus(word.lemma, word.reading, newStatus)
            if (isJitenSync()) queueJitenState(word, action, ctx)
            when (action) {
                MiningAction.ADD -> {
                    val c = local.ensureCard(word.lemma, word.reading, ctx ?: CardContext(word.surface, 0, word.surface.length, word.surface, word.source))
                    val st = local.project(c)
                    ActionResult(st, if (c.state.phase == app.gaku.fsrs.Phase.NEW) "Added to local reviews" else "Already in reviews (${st.label.lowercase()})")
                }
                MiningAction.BLACKLIST, MiningAction.NEVER_FORGET -> { local.setSuspended(word.lemma, word.reading, true); ActionResult(newStatus, "Saved locally") }
                MiningAction.RESET -> { local.delete(word.lemma, word.reading); ActionResult(newStatus, "Reset") }
            }.also { onLocalChange?.invoke() }
        }
        user.setStatus(word.lemma, word.reading, newStatus)
        return queueAndFlush(word, "mine", action.name, ctx?.sentence.orEmpty(), newStatus)
    }

    suspend fun grade(word: ParsedWord, grade: Grade, ctx: CardContext? = null): ActionResult {
        if (isLocalMode()) return withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val card = local.ensureCard(word.lemma, word.reading, ctx ?: CardContext(word.surface, 0, word.surface.length, word.surface, word.source), now)
            val out = local.review(card, grade.toRating(), now)
            // Manual flags are cleared by an explicit grade; keep UserDb roughly in line for History.
            user.setStatus(word.lemma, word.reading, out.status)
            onLocalChange?.invoke()
            ActionResult(out.status, "${out.rating.label()} → due in ${formatInterval(out.card.state.due - now)}")
        }
        val newStatus = when (grade) {
            Grade.NOTHING, Grade.SOMETHING -> WordStatus.DUE
            Grade.HARD, Grade.GOOD -> WordStatus.LEARNING
            Grade.EASY -> WordStatus.KNOWN
        }
        user.setStatus(word.lemma, word.reading, newStatus)
        return queueAndFlush(word, "grade", grade.name, ctx?.sentence.orEmpty(), newStatus)
    }

    private suspend fun queueAndFlush(word: ParsedWord, kind: String, action: String, sentence: String, st: WordStatus): ActionResult {
        val target = syncTarget() ?: return ActionResult(st, "Saved locally")
        val id = user.enqueue(target, kind, action, word.lemma, word.reading, word.surface, sentence, word.meta)
        val report = flush()
        val stillPending = user.pending(includeFailed = true).any { it.id == id }
        return if (!stillPending) ActionResult(st, "Synced to ${targetName(target)}")
        else ActionResult(st, "Saved offline – will sync to ${targetName(target)} later (${report.remaining} pending)", ok = false)
    }

    /**
     * Jiten-synced mode: reviews travel as timestamped logs (JitenSync), but state changes (blacklist / never-forget / reset)
     * and study-deck mining still go through the ordered outbox.
     */
    private fun queueJitenState(word: ParsedWord, action: MiningAction, ctx: CardContext?) {
        if (settings.jitenKey.isBlank()) return
        val card = local.card(word.lemma, word.reading)
        val meta = word.meta.toMutableMap()
        card?.jitenWordId?.let { meta["wordId"] = it.toString(); meta["readingIndex"] = (card.jitenReadingIndex ?: 0).toString() }
        val needed = when (action) {
            MiningAction.ADD -> settings.jitenStudyDeck.isNotBlank()
            MiningAction.BLACKLIST, MiningAction.NEVER_FORGET -> true
            MiningAction.RESET -> card?.jitenWordId != null || word.status != WordStatus.UNKNOWN
        }
        if (needed) user.enqueue("jiten", "mine", action.name, word.lemma, word.reading, word.surface, ctx?.sentence.orEmpty(), meta)
    }

    private fun targetName(t: String) = if (t == "jpdb") "JPDB" else "Jiten"

    /** Pushes queued actions in order, then (Jiten-synced mode) uploads local reviews and refreshes the mirror. */
    suspend fun flush(): SyncReport = flushLock.withLock {
        val outbox = flushOutbox()
        if (!isJitenSync() || settings.jitenKey.isBlank()) return@withLock outbox
        val msg = try {
            jiten.sync().message
        } catch (e: ApiException) { e.message.orEmpty() } catch (e: IOException) { "Offline: ${e.message}" } catch (e: Exception) { "Sync failed: ${e.message}" }
        SyncReport(outbox.synced, pendingCount(), user.failedCount(),
            if (outbox.message == "Up to date" || outbox.synced > 0) msg else "${outbox.message} · $msg")
    }

    /** Stops at the first network/auth problem so ordering is preserved. */
    private suspend fun flushOutbox(): SyncReport {
        var synced = 0
        var message = "Up to date"
        for (p in user.pending()) {
            try {
                when (p.target) {
                    "jiten" -> pushJiten(p)
                    "jpdb" -> pushJpdb(p)
                }
                user.removePending(p.id); synced++
            } catch (e: ApiException) {
                if (e.code == 401 || e.code == 403 || e.code == 429 || e.code >= 500) {
                    user.markAttempt(p.id, e.message.orEmpty(), failed = false); message = e.message.orEmpty(); break
                }
                user.markAttempt(p.id, e.message.orEmpty(), failed = p.attempts + 1 >= 5); message = e.message.orEmpty()
            } catch (e: IOException) {
                message = "Offline: ${e.message}"; break
            } catch (e: Exception) {
                user.markAttempt(p.id, e.message.orEmpty(), failed = p.attempts + 1 >= 5); message = e.message.orEmpty()
            }
        }
        return SyncReport(synced, user.pendingCount(), user.failedCount(), if (synced > 0 && message == "Up to date") "Synced $synced" else message)
    }

    // -------------------------------------------------------------------------------------------- Jiten

    private suspend fun jitenIds(p: PendingAction): Pair<Int, Int> {
        p.meta["wordId"]?.toIntOrNull()?.let { return it to (p.meta["readingIndex"]?.toIntOrNull() ?: 0) }
        // resolve: parse the dictionary form (or surface) with Jiten and take the matching token
        for (q in listOf(p.lemma, p.surface).distinct().filter { it.isNotBlank() }) {
            val r = Jiten.call(settings, "reader/parse", mapOf("text" to listOf(q))).asJsonObject
            val vocab = r.getAsJsonArray("vocabulary") ?: continue
            val match = vocab.map { it.asJsonObject }.firstOrNull { it.get("spelling")?.asString == p.lemma }
                ?: vocab.map { it.asJsonObject }.firstOrNull()
            if (match != null) return match.get("wordId").asInt to match.get("readingIndex").asInt
        }
        throw ApiException(404, "Jiten does not know '${p.lemma}'")
    }

    /** Jiten SrsController: srs/review (rating 1-4) and srs/set-vocabulary-state (neverForget-/blacklist-/forget-add). */
    private suspend fun pushJiten(p: PendingAction) {
        val (id, ri) = jitenIds(p)
        suspend fun state(s: String) = Jiten.call(settings, "srs/set-vocabulary-state", mapOf("wordId" to id, "readingIndex" to ri, "state" to s))
        if (p.kind == "grade") {
            val g = Grade.valueOf(p.action)
            Jiten.call(settings, "srs/review", mapOf("wordId" to id, "readingIndex" to ri, "rating" to g.jiten,
                "clientRequestId" to "gaku-${p.id}-${p.timestamp}"))
            return
        }
        when (MiningAction.valueOf(p.action)) {
            MiningAction.ADD -> if (settings.isJitenSync()) {
                // Synced mode: the card itself travels with its first review (JitenSync); here only the study deck.
                settings.jitenStudyDeck.toIntOrNull()?.let { deck ->
                    Jiten.call(settings, "srs/study-decks/$deck/words", mapOf("wordId" to id, "readingIndex" to ri, "occurrences" to 1, "sentence" to p.sentence, "source" to "Gaku"))
                }
            } else {
                // Jiten has no "mining" state: a first review creates the FSRS card (as on jiten.moe).
                Jiten.call(settings, "srs/review", mapOf("wordId" to id, "readingIndex" to ri, "rating" to Grade.GOOD.jiten,
                    "clientRequestId" to "gaku-${p.id}-${p.timestamp}"))
                settings.jitenStudyDeck.toIntOrNull()?.let { deck ->
                    runCatching { Jiten.call(settings, "srs/study-decks/$deck/words", mapOf("wordId" to id, "readingIndex" to ri, "occurrences" to 1, "sentence" to p.sentence, "source" to "Gaku")) }
                }
            }
            MiningAction.BLACKLIST -> state("blacklist-add")
            MiningAction.NEVER_FORGET -> state("neverForget-add")
            MiningAction.RESET -> {
                runCatching { state("blacklist-remove") }; runCatching { state("neverForget-remove") }; state("forget-add")
            }
        }
    }

    suspend fun jitenStudyDecks(): List<Pair<String, String>> =
        Jiten.call(settings, "srs/reader-study-decks", null).asJsonArray.map {
            val o = it.asJsonObject; o.get("userStudyDeckId").asString to o.get("name").asString
        }

    // --------------------------------------------------------------------------------------------- JPDB

    private suspend fun jpdbIds(p: PendingAction): Pair<Long, Long> {
        p.meta["vid"]?.toLongOrNull()?.let { return it to (p.meta["sid"]?.toLongOrNull() ?: 0L) }
        val r = Http.post("https://jpdb.io/api/v1/parse", mapOf("text" to p.lemma, "token_fields" to emptyList<String>(),
            "vocabulary_fields" to listOf("vid", "sid", "spelling")), bearer = settings.jpdbKey).asJsonObject
        val v = r.getAsJsonArray("vocabulary").map { it.asJsonArray }
        val m = v.firstOrNull { it[2].asString == p.lemma } ?: v.firstOrNull() ?: throw ApiException(404, "JPDB does not know '${p.lemma}'")
        return m[0].asLong to m[1].asLong
    }

    private suspend fun pushJpdb(p: PendingAction) {
        val (vid, sid) = jpdbIds(p)
        if (p.kind == "grade") {
            Http.post("https://jpdb.io/api/v1/review", mapOf("vid" to vid, "sid" to sid, "grade" to Grade.valueOf(p.action).jpdb), bearer = settings.jpdbKey)
            return
        }
        val voc = listOf(listOf(vid, sid))
        suspend fun add(deck: Any) = Http.post("https://jpdb.io/api/v1/deck/add-vocabulary", mapOf("id" to deck, "vocabulary" to voc), bearer = settings.jpdbKey)
        suspend fun remove(deck: Any) = Http.post("https://jpdb.io/api/v1/deck/remove-vocabulary", mapOf("id" to deck, "vocabulary" to voc), bearer = settings.jpdbKey)
        when (MiningAction.valueOf(p.action)) {
            MiningAction.ADD -> add(settings.jpdbMiningDeck.toIntOrNull() ?: throw ApiException(400, "Choose a JPDB mining deck in Settings"))
            MiningAction.BLACKLIST -> add("blacklist")
            MiningAction.NEVER_FORGET -> add("never-forget")
            MiningAction.RESET -> { runCatching { remove("blacklist") }; runCatching { remove("never-forget") } }
        }
    }

    suspend fun jpdbDecks(): List<Pair<String, String>> {
        val r = Http.post("https://jpdb.io/api/v1/list-user-decks", mapOf("fields" to listOf("id", "name")), bearer = settings.jpdbKey).asJsonObject
        return r.getAsJsonArray("decks").map { val a = it.asJsonArray; a[0].asString to a[1].asString }
    }

    // --------------------------------------------------------------------------------------------- Anki

    private fun noteFields(w: ParsedWord, sentence: String): Pair<String, String> {
        val front = if (w.reading.isNotEmpty() && w.reading != w.lemma) "${w.lemma}[${w.reading}]" else w.lemma
        val back = buildString {
            if (w.reading.isNotEmpty()) append("<b>").append(w.reading).append("</b><br>")
            w.senses.take(6).forEachIndexed { i, s ->
                append(i + 1).append(". ")
                if (s.pos.isNotEmpty()) append("<i>(").append(s.pos.joinToString(", ")).append(")</i> ")
                append(s.glosses.joinToString("; ")).append("<br>")
            }
            if (sentence.isNotBlank()) append("<hr>").append(sentence.replace(w.surface, "<b>${w.surface}</b>"))
        }
        return front to back
    }

    suspend fun sendToAnki(w: ParsedWord, sentence: String): ActionResult = when (settings.ankiTarget) {
        "ankiconnect" -> runCatching { ankiConnectAdd(w, sentence) }.fold({ ActionResult(w.status, it) }, { ActionResult(w.status, "AnkiConnect failed: ${it.message}", false) })
        "ankidroid" -> runCatching { ankiDroidAdd(w, sentence) }.fold({ ActionResult(w.status, it) }, { ActionResult(w.status, "AnkiDroid failed: ${it.message}", false) })
        else -> ActionResult(w.status, "Anki export is disabled in Settings", false)
    }

    private suspend fun ankiConnect(action: String, params: Map<String, Any?>) =
        Http.post(settings.ankiConnectUrl, mapOf("action" to action, "version" to 6, "params" to params)).asJsonObject.also {
            val err = it.get("error")
            if (err != null && !err.isJsonNull) error(err.asString)
        }

    private suspend fun ankiConnectAdd(w: ParsedWord, sentence: String): String {
        val (front, back) = noteFields(w, sentence)
        ankiConnect("addNote", mapOf("note" to mapOf(
            "deckName" to settings.ankiDeck, "modelName" to settings.ankiModel,
            "fields" to mapOf("Front" to front, "Back" to back), "tags" to listOf("gaku"),
            "options" to mapOf("allowDuplicate" to false),
        )))
        return "AnkiConnect: added to ${settings.ankiDeck}"
    }

    suspend fun ankiConnectBrowse(w: ParsedWord) = runCatching {
        ankiConnect("guiBrowse", mapOf("query" to "deck:\"${settings.ankiDeck}\" ${w.lemma}")); "Opened Anki browser"
    }

    // AnkiDroid FlashCardsContract (content://com.ichi2.anki.flashcards)
    private val authority = Uri.parse("content://com.ichi2.anki.flashcards")

    fun ankiDroidAvailable() = runCatching { context.packageManager.getPackageInfo("com.ichi2.anki", 0); true }.getOrDefault(false)
    fun ankiDroidPermissionGranted() = ContextCompat.checkSelfPermission(context, ANKIDROID_PERMISSION) == PackageManager.PERMISSION_GRANTED

    private suspend fun ankiDroidAdd(w: ParsedWord, sentence: String): String = withContext(Dispatchers.IO) {
        check(ankiDroidAvailable()) { "AnkiDroid is not installed" }
        check(ankiDroidPermissionGranted()) { "Grant the AnkiDroid permission in Gaku (Main screen)" }
        val cr = context.contentResolver
        val modelId = cr.query(Uri.withAppendedPath(authority, "models"), arrayOf("_id", "name", "field_names"), null, null, null)?.use { c ->
            var id: Long? = null
            while (c.moveToNext()) if (c.getString(1) == settings.ankiModel) { id = c.getLong(0); break }
            id
        } ?: error("Note type '${settings.ankiModel}' not found in AnkiDroid")
        var deckId: Long? = cr.query(Uri.withAppendedPath(authority, "decks"), arrayOf("deck_id", "deck_name"), null, null, null)?.use { c ->
            var id: Long? = null
            while (c.moveToNext()) if (c.getString(1) == settings.ankiDeck) { id = c.getLong(0); break }
            id
        }
        if (deckId == null) {
            val u = cr.insert(Uri.withAppendedPath(authority, "decks"), ContentValues().apply { put("deck_name", settings.ankiDeck) })
            deckId = u?.lastPathSegment?.toLongOrNull()
        }
        val (front, back) = noteFields(w, sentence)
        val noteUri = cr.insert(Uri.withAppendedPath(authority, "notes"), ContentValues().apply {
            put("mid", modelId); put("flds", "$front\u001f$back"); put("tags", "gaku")
        }) ?: error("insert failed")
        if (deckId != null) {
            cr.query(Uri.withAppendedPath(noteUri, "cards"), arrayOf("ord"), null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    cr.update(Uri.withAppendedPath(Uri.withAppendedPath(noteUri, "cards"), c.getString(0)), ContentValues().apply { put("deck_id", deckId) }, null, null)
                }
            }
        }
        "AnkiDroid: added to ${settings.ankiDeck}"
    }

    companion object {
        const val ANKIDROID_PERMISSION = "com.ichi2.anki.permission.READ_WRITE_DATABASE"
    }
}
