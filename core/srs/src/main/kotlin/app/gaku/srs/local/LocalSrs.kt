package app.gaku.srs.local

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import app.gaku.fsrs.CardState
import app.gaku.fsrs.Phase
import app.gaku.fsrs.Rating
import app.gaku.fsrs.Scheduler
import app.gaku.fsrs.SchedulerConfig
import app.gaku.fsrs.Schedulers
import app.gaku.model.CardContext
import app.gaku.model.Grade
import app.gaku.model.WordStatus
import app.gaku.srs.SrsSettings
import app.gaku.srs.isJitenSync
import java.util.Calendar

/** A local sentence-context card. [state] is the FSRS scheduling state. */
data class LocalCard(
    val id: Long,
    val lemma: String,
    val reading: String,
    val sentence: String,
    val ctxStart: Int,
    val ctxEnd: Int,
    val surface: String,
    val source: String,
    val state: CardState,
    val suspended: Boolean,
    val created: Long,
    /** Jiten (wordId, readingIndex) once the card is known to Jiten. */
    val jitenWordId: Int? = null,
    val jitenReadingIndex: Int? = null,
    /** Has local reviews Jiten has not received yet. */
    val dirty: Boolean = false,
)

/** One review in a card's history (epoch ms). [remote] = came from Jiten, [synced] = Jiten has it. */
data class LogEntry(val ts: Long, val rating: Rating, val remote: Boolean, val synced: Boolean)

/** A card as Jiten exports it (times epoch ms). state: 0 new, 1 learning, 2 review, 3 relearning, 4 blacklisted, 5 mastered, 6 suspended. */
data class RemoteCard(
    val wordId: Int, val readingIndex: Int, val text: String, val reading: String,
    val state: Int, val step: Int?, val due: Long, val lastReview: Long?, val created: Long,
    val logs: List<Pair<Long, Rating>>,
)

/** Jiten's FSRS + study settings mirrored for offline scheduling. */
data class RemoteParams(
    val version: String, val weights: DoubleArray?, val desiredRetention: Double,
    val learningSteps: List<Int>?, val relearningSteps: List<Int>?, val newPerDay: Int?,
)

data class ReviewCounts(val due: Int, val newAvailable: Int, val reviewedToday: Int, val nextDue: Long?)

data class ReviewOutcome(val card: LocalCard, val rating: Rating, val status: WordStatus)

fun Grade.toRating(): Rating = when (this) {
    Grade.NOTHING, Grade.SOMETHING -> Rating.AGAIN
    Grade.HARD -> Rating.HARD
    Grade.GOOD -> Rating.GOOD
    Grade.EASY -> Rating.EASY
}

fun Rating.label() = when (this) { Rating.AGAIN -> "Again"; Rating.HARD -> "Hard"; Rating.GOOD -> "Good"; Rating.EASY -> "Easy" }

/** "45s", "10m", "3h", "8d", "2.5mo", "1.2y" */
fun formatInterval(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return when {
        s < 60 -> "${s}s"
        s < 3600 -> "${(s + 30) / 60}m"
        s < 86400 -> "${(s + 1800) / 3600}h"
        s < 30L * 86400 -> "${(s + 43200) / 86400}d"
        s < 365L * 86400 -> "%.1fmo".format(s / (30.0 * 86400))
        else -> "%.1fy".format(s / (365.0 * 86400))
    }
}

private class SrsDb(context: Context) : SQLiteOpenHelper(context, "gaku_srs.db", null, 2) {
    override fun onConfigure(db: SQLiteDatabase) { db.setForeignKeyConstraintsEnabled(true) }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE card (id INTEGER PRIMARY KEY AUTOINCREMENT, lemma TEXT NOT NULL, reading TEXT NOT NULL DEFAULT '',
            sentence TEXT NOT NULL DEFAULT '', ctx_start INTEGER NOT NULL DEFAULT 0, ctx_end INTEGER NOT NULL DEFAULT 0,
            surface TEXT NOT NULL DEFAULT '', source TEXT NOT NULL DEFAULT '', phase INTEGER NOT NULL DEFAULT 0,
            stability REAL NOT NULL DEFAULT 0, difficulty REAL NOT NULL DEFAULT 0, fast_stability REAL, due INTEGER NOT NULL,
            last_review INTEGER, reps INTEGER NOT NULL DEFAULT 0, lapses INTEGER NOT NULL DEFAULT 0, step INTEGER NOT NULL DEFAULT 0,
            suspended INTEGER NOT NULL DEFAULT 0, created INTEGER NOT NULL, UNIQUE(lemma, reading))""",
        )
        db.execSQL("CREATE INDEX card_due ON card(suspended, phase, due)")
        db.execSQL(
            """CREATE TABLE review_log (id INTEGER PRIMARY KEY AUTOINCREMENT, card_id INTEGER NOT NULL REFERENCES card(id) ON DELETE CASCADE,
            ts INTEGER NOT NULL, rating INTEGER NOT NULL, prev_phase INTEGER NOT NULL, prev_stability REAL NOT NULL, prev_difficulty REAL NOT NULL,
            prev_fast_stability REAL, prev_due INTEGER NOT NULL, prev_last_review INTEGER, prev_reps INTEGER NOT NULL, prev_lapses INTEGER NOT NULL,
            prev_step INTEGER NOT NULL, new_due INTEGER NOT NULL, scheduler TEXT NOT NULL)""",
        )
        db.execSQL("CREATE INDEX log_ts ON review_log(ts)")
        onUpgrade(db, 1, 2)
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE card ADD COLUMN jiten_word_id INTEGER")
            db.execSQL("ALTER TABLE card ADD COLUMN jiten_ri INTEGER")
            db.execSQL("ALTER TABLE card ADD COLUMN dirty INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE card ADD COLUMN sync_error TEXT")
            db.execSQL("ALTER TABLE review_log ADD COLUMN remote INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE review_log ADD COLUMN synced INTEGER NOT NULL DEFAULT 0")
            db.execSQL("CREATE INDEX card_jiten ON card(jiten_word_id, jiten_ri)")
            db.execSQL("CREATE INDEX log_card ON review_log(card_id, ts)")
            db.execSQL("CREATE TABLE meta (k TEXT PRIMARY KEY, v TEXT)")
            // Reviews made before Jiten sync existed are uploaded on the first sync (Jiten merges them by timestamp).
            db.execSQL("UPDATE card SET dirty=1 WHERE last_review IS NOT NULL")
        }
    }
}

/**
 * Local FSRS card store (gaku_srs.db). Gaku owns the schedule when the SRS mode is "local".
 * Card update + review log are committed in one transaction; [undo] restores the previous state from the log.
 */
class LocalSrs(context: Context, private val settings: SrsSettings) {
    private val helper = SrsDb(context.applicationContext)
    private val db get() = helper.writableDatabase

    @Volatile private var cached: Pair<String, Scheduler>? = null

    @Volatile private var remoteCache: RemoteParams? = null
    @Volatile private var remoteLoaded = false

    /** Jiten's parameters when Jiten owns the schedule (null otherwise / before the first sync). */
    fun remoteParams(): RemoteParams? {
        if (!settings.isJitenSync()) return null
        if (!remoteLoaded) {
            remoteCache = meta("params")?.let { runCatching { decodeParams(it) }.getOrNull() }
            remoteLoaded = true
        }
        return remoteCache
    }

    fun setRemoteParams(p: RemoteParams) {
        putMeta("params", encodeParams(p)); remoteCache = p; remoteLoaded = true
    }

    private fun encodeParams(p: RemoteParams) = listOf(
        p.version, p.weights?.joinToString(",").orEmpty(), p.desiredRetention.toString(),
        p.learningSteps?.joinToString(",") ?: "-", p.relearningSteps?.joinToString(",") ?: "-", p.newPerDay?.toString().orEmpty(),
    ).joinToString("|")

    private fun decodeParams(s: String): RemoteParams {
        val f = s.split("|")
        fun ints(x: String) = if (x == "-") null else x.split(",").filter { it.isNotBlank() }.map { it.trim().toInt() }
        return RemoteParams(
            f[0], f[1].takeIf { it.isNotBlank() }?.split(",")?.map { it.toDouble() }?.toDoubleArray(), f[2].toDouble(),
            ints(f[3]), ints(f[4]), f[5].toIntOrNull(),
        )
    }

    fun meta(k: String): String? = db.rawQuery("SELECT v FROM meta WHERE k=?", arrayOf(k)).use { if (it.moveToFirst()) it.getString(0) else null }
    fun putMeta(k: String, v: String) { db.insertWithOnConflict("meta", null, ContentValues().apply { put("k", k); put("v", v) }, SQLiteDatabase.CONFLICT_REPLACE) }

    val newCardsPerDay: Int get() = remoteParams()?.newPerDay ?: settings.newCardsPerDay

    fun scheduler(): Scheduler {
        val rp = remoteParams()
        val key = if (rp != null) "jiten|" + encodeParams(rp) else "${settings.fsrsVersion}|${settings.desiredRetention}"
        cached?.let { if (it.first == key) return it.second }
        val s = if (rp != null) {
            val base = SchedulerConfig()
            Schedulers.create(rp.version, base.copy(
                desiredRetention = rp.desiredRetention.coerceIn(0.7, 0.99), weights = rp.weights,
                learningStepsMinutes = rp.learningSteps ?: base.learningStepsMinutes,
                relearningStepsMinutes = rp.relearningSteps ?: base.relearningStepsMinutes,
            ))
        } else {
            val version = settings.fsrsVersion.takeIf { it in Schedulers.available } ?: Schedulers.FSRS7
            Schedulers.create(version, SchedulerConfig(desiredRetention = settings.desiredRetention.coerceIn(0.7, 0.99)))
        }
        cached = key to s
        return s
    }

    // ----------------------------------------------------------------------------------------- reads

    private fun Cursor.toCard(): LocalCard {
        fun i(n: String) = getColumnIndexOrThrow(n)
        return LocalCard(
            id = getLong(i("id")), lemma = getString(i("lemma")), reading = getString(i("reading")), sentence = getString(i("sentence")),
            ctxStart = getInt(i("ctx_start")), ctxEnd = getInt(i("ctx_end")), surface = getString(i("surface")), source = getString(i("source")),
            state = CardState(
                phase = Phase.entries[getInt(i("phase"))], stability = getDouble(i("stability")), difficulty = getDouble(i("difficulty")),
                fastStability = if (isNull(i("fast_stability"))) null else getDouble(i("fast_stability")),
                due = getLong(i("due")), lastReview = if (isNull(i("last_review"))) null else getLong(i("last_review")),
                reps = getInt(i("reps")), lapses = getInt(i("lapses")), step = getInt(i("step")),
            ),
            suspended = getInt(i("suspended")) != 0, created = getLong(i("created")),
            jitenWordId = getColumnIndex("jiten_word_id").takeIf { it >= 0 && !isNull(it) }?.let { getInt(it) },
            jitenReadingIndex = getColumnIndex("jiten_ri").takeIf { it >= 0 && !isNull(it) }?.let { getInt(it) },
            dirty = getColumnIndex("dirty").let { it >= 0 && getInt(it) != 0 },
        )
    }

    private fun query(where: String, args: Array<String>, order: String? = null, limit: Int? = null): List<LocalCard> =
        db.query("card", null, where, args, null, null, order, limit?.toString()).use { c -> buildList { while (c.moveToNext()) add(c.toCard()) } }

    fun card(id: Long): LocalCard? = query("id=?", arrayOf(id.toString())).firstOrNull()

    fun card(lemma: String, reading: String): LocalCard? {
        val all = query("lemma=?", arrayOf(lemma))
        return all.firstOrNull { it.reading == reading } ?: all.firstOrNull { it.reading.isEmpty() || reading.isEmpty() }
    }

    /** Status projection computed at read time; null if there is no active card. */
    fun status(lemma: String, reading: String, now: Long = System.currentTimeMillis()): WordStatus? =
        card(lemma, reading)?.takeIf { !it.suspended }?.let { project(it, now) }

    fun project(c: LocalCard, now: Long = System.currentTimeMillis()): WordStatus = when {
        c.state.phase == Phase.NEW -> WordStatus.LEARNING
        c.state.due <= now -> WordStatus.DUE
        c.state.phase == Phase.LEARNING || c.state.phase == Phase.RELEARNING -> WordStatus.LEARNING
        c.state.stability < settings.youngThresholdDays -> WordStatus.KNOWN
        else -> WordStatus.MATURE
    }

    private fun startOfDay(now: Long) = Calendar.getInstance().apply {
        timeInMillis = now; set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    private fun count(sql: String, args: Array<String>) = db.rawQuery(sql, args).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    private fun newRemainingToday(now: Long): Int {
        val introduced = count("SELECT COUNT(DISTINCT card_id) FROM review_log WHERE ts>=? AND prev_phase=0", arrayOf(startOfDay(now).toString()))
        return (newCardsPerDay - introduced).coerceAtLeast(0)
    }

    fun counts(now: Long = System.currentTimeMillis()): ReviewCounts {
        val due = count("SELECT COUNT(*) FROM card WHERE suspended=0 AND phase<>0 AND due<=?", arrayOf(now.toString()))
        val newTotal = count("SELECT COUNT(*) FROM card WHERE suspended=0 AND phase=0", emptyArray())
        val today = count("SELECT COUNT(*) FROM review_log WHERE ts>=?", arrayOf(startOfDay(now).toString()))
        val next = db.rawQuery("SELECT MIN(due) FROM card WHERE suspended=0 AND phase<>0", null).use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }
        return ReviewCounts(due, minOf(newTotal, newRemainingToday(now)), today, next)
    }

    /** Next card to study: due reviews (oldest due first), then new cards within the daily limit, then learning cards due within [learnAheadMs]. */
    fun next(now: Long = System.currentTimeMillis(), learnAheadMs: Long = 20 * 60_000L, excludeId: Long? = null): LocalCard? {
        val ex = excludeId ?: -1L
        query("suspended=0 AND phase<>0 AND due<=? AND id<>?", arrayOf(now.toString(), ex.toString()), "due ASC", 1).firstOrNull()?.let { return it }
        if (newRemainingToday(now) > 0) query("suspended=0 AND phase=0 AND id<>?", arrayOf(ex.toString()), "created ASC, id ASC", 1).firstOrNull()?.let { return it }
        return query("suspended=0 AND phase IN (1,3) AND due<=?", arrayOf((now + learnAheadMs).toString()), "due ASC", 1).firstOrNull()
    }

    /** Only reviews made on this device that Jiten has not received yet can be undone. */
    /** Active cards by projected status (dashboard tiles). */
    fun statusCounts(now: Long = System.currentTimeMillis()): Map<WordStatus, Int> =
        query("suspended=0 AND phase<>0", emptyArray()).groupingBy { project(it, now) }.eachCount()

    fun canUndo(): Boolean = count("SELECT COUNT(*) FROM review_log WHERE remote=0 AND synced=0", emptyArray()) > 0

    // ---------------------------------------------------------------------------------------- writes

    /** Creates the card if missing (keeping any existing context), un-suspends it, and returns it. */
    fun ensureCard(lemma: String, reading: String, ctx: CardContext?, now: Long = System.currentTimeMillis()): LocalCard {
        val existing = card(lemma, reading)
        if (existing != null) {
            val cv = ContentValues().apply { put("suspended", 0) }
            if (existing.sentence.isBlank() && ctx != null && ctx.sentence.isNotBlank()) cv.putContext(ctx)
            db.update("card", cv, "id=?", arrayOf(existing.id.toString()))
            return card(existing.id)!!
        }
        val surface = ctx?.surface?.takeIf { it.isNotBlank() } ?: lemma
        val cv = ContentValues().apply {
            put("lemma", lemma); put("reading", reading)
            if (ctx != null && ctx.sentence.isNotBlank()) putContext(ctx)
            else { put("sentence", surface); put("ctx_start", 0); put("ctx_end", surface.length); put("surface", surface); put("source", ctx?.source.orEmpty()) }
            put("phase", Phase.NEW.ordinal); put("due", now); put("created", now)
        }
        val id = db.insertWithOnConflict("card", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
        return (if (id > 0) card(id) else null) ?: card(lemma, reading)!!
    }

    private fun ContentValues.putContext(ctx: CardContext) {
        val s = ctx.start.coerceIn(0, ctx.sentence.length); val e = ctx.end.coerceIn(s, ctx.sentence.length)
        put("sentence", ctx.sentence); put("ctx_start", s); put("ctx_end", e); put("surface", ctx.surface); put("source", ctx.source)
    }

    fun setSuspended(lemma: String, reading: String, suspended: Boolean) {
        card(lemma, reading)?.let { db.update("card", ContentValues().apply { put("suspended", if (suspended) 1 else 0) }, "id=?", arrayOf(it.id.toString())) }
    }

    fun delete(lemma: String, reading: String) {
        card(lemma, reading)?.let { db.delete("card", "id=?", arrayOf(it.id.toString())) }
    }

    private fun ContentValues.putState(s: CardState) {
        put("phase", s.phase.ordinal); put("stability", s.stability); put("difficulty", s.difficulty)
        if (s.fastStability != null) put("fast_stability", s.fastStability) else putNull("fast_stability")
        put("due", s.due); if (s.lastReview != null) put("last_review", s.lastReview) else putNull("last_review")
        put("reps", s.reps); put("lapses", s.lapses); put("step", s.step)
    }

    /** Applies [rating] to [card]; the card update and log row are one transaction. */
    @Synchronized
    fun review(card: LocalCard, rating: Rating, now: Long = System.currentTimeMillis()): ReviewOutcome {
        val sch = scheduler()
        val prev = card.state
        val next = sch.review(prev, rating, now)
        val d = db
        d.beginTransaction()
        try {
            d.update("card", ContentValues().apply { putState(next); put("dirty", 1); putNull("sync_error") }, "id=?", arrayOf(card.id.toString()))
            d.insertOrThrow("review_log", null, ContentValues().apply {
                put("card_id", card.id); put("ts", now); put("rating", rating.value)
                put("prev_phase", prev.phase.ordinal); put("prev_stability", prev.stability); put("prev_difficulty", prev.difficulty)
                if (prev.fastStability != null) put("prev_fast_stability", prev.fastStability) else putNull("prev_fast_stability")
                put("prev_due", prev.due); if (prev.lastReview != null) put("prev_last_review", prev.lastReview) else putNull("prev_last_review")
                put("prev_reps", prev.reps); put("prev_lapses", prev.lapses); put("prev_step", prev.step)
                put("new_due", next.due); put("scheduler", sch.name)
            })
            d.setTransactionSuccessful()
        } finally { d.endTransaction() }
        val updated = card.copy(state = next)
        return ReviewOutcome(updated, rating, project(updated, now))
    }

    /** Undoes the most recent review: restores the card's previous state and removes the log row. Returns the restored card. */
    @Synchronized
    fun undo(): LocalCard? {
        val d = db
        d.beginTransaction()
        try {
            val row = d.rawQuery("SELECT * FROM review_log WHERE remote=0 AND synced=0 ORDER BY id DESC LIMIT 1", null).use { c ->
                if (!c.moveToFirst()) return null
                fun i(n: String) = c.getColumnIndexOrThrow(n)
                val st = CardState(
                    phase = Phase.entries[c.getInt(i("prev_phase"))], stability = c.getDouble(i("prev_stability")), difficulty = c.getDouble(i("prev_difficulty")),
                    fastStability = if (c.isNull(i("prev_fast_stability"))) null else c.getDouble(i("prev_fast_stability")),
                    due = c.getLong(i("prev_due")), lastReview = if (c.isNull(i("prev_last_review"))) null else c.getLong(i("prev_last_review")),
                    reps = c.getInt(i("prev_reps")), lapses = c.getInt(i("prev_lapses")), step = c.getInt(i("prev_step")),
                )
                Triple(c.getLong(i("id")), c.getLong(i("card_id")), st)
            }
            d.update("card", ContentValues().apply { putState(row.third) }, "id=?", arrayOf(row.second.toString()))
            d.delete("review_log", "id=?", arrayOf(row.first.toString()))
            d.setTransactionSuccessful()
            return card(row.second)
        } finally { d.endTransaction() }
    }

    // ------------------------------------------------------------------------------------- Jiten sync

    /** Cards with reviews Jiten hasn't received (only reviewed cards: Jiten's import ignores never-reviewed ones). */
    fun dirtyCards(): List<LocalCard> = query("dirty=1 AND last_review IS NOT NULL", emptyArray(), "id ASC")

    fun dirtyCount(): Int = count("SELECT COUNT(*) FROM card WHERE dirty=1 AND last_review IS NOT NULL", emptyArray())

    fun logs(cardId: Long): List<LogEntry> =
        db.rawQuery("SELECT ts, rating, remote, synced FROM review_log WHERE card_id=? ORDER BY ts ASC, id ASC", arrayOf(cardId.toString())).use { c ->
            buildList { while (c.moveToNext()) add(LogEntry(c.getLong(0), Rating.entries.first { it.value == c.getInt(1) }, c.getInt(2) != 0, c.getInt(3) != 0)) }
        }

    /** Jiten accepted these cards' histories. Reviews made since [upTo] keep the card dirty. */
    @Synchronized
    fun markSynced(cardIds: Collection<Long>, upTo: Long) {
        if (cardIds.isEmpty()) return
        val d = db
        d.beginTransaction()
        try {
            for (id in cardIds) {
                d.execSQL("UPDATE review_log SET synced=1 WHERE card_id=? AND ts<=?", arrayOf(id, upTo))
                val left = count("SELECT COUNT(*) FROM review_log WHERE card_id=? AND synced=0", arrayOf(id.toString()))
                if (left == 0) d.execSQL("UPDATE card SET dirty=0, sync_error=NULL WHERE id=?", arrayOf(id))
            }
            d.setTransactionSuccessful()
        } finally { d.endTransaction() }
    }

    /** Jiten could not match these cards (word/reading unknown there); they stay local until reviewed again. */
    fun markRejected(cardIds: Collection<Long>, reason: String) {
        for (id in cardIds) db.execSQL("UPDATE card SET dirty=0, sync_error=? WHERE id=?", arrayOf<Any>(reason, id))
    }

    data class ApplyResult(val added: Int, val updated: Int, val removed: Int, val kept: Int, val flags: List<Triple<String, String, Int>>)

    /**
     * Makes the local mirror match Jiten's export. Cards with un-uploaded local reviews are left alone (they are pushed first,
     * so this only happens for reviews made during the sync). Memory state (S/D) is rebuilt by replaying the history with the
     * mirrored parameters; phase, step and due come from Jiten so both sides agree on when the card is next shown.
     */
    @Synchronized
    fun applyRemote(remote: List<RemoteCard>, deleteMissing: Boolean): ApplyResult {
        val sch = scheduler()
        var added = 0; var updated = 0; var removed = 0; var kept = 0
        val flags = ArrayList<Triple<String, String, Int>>()
        val seen = HashSet<Long>()
        val d = db
        d.beginTransaction()
        try {
            for (r in remote) {
                val byId = query("jiten_word_id=? AND jiten_ri=?", arrayOf(r.wordId.toString(), r.readingIndex.toString())).firstOrNull()
                val local = byId ?: card(r.text, r.reading)?.takeIf { it.jitenWordId == null }
                if (local != null && local.dirty) { seen += local.id; kept++; continue }
                if (r.state >= 4) flags += Triple(r.text, r.reading, r.state)

                // replay to rebuild memory state + log rows (prev_* for undo/statistics)
                var st = CardState(phase = Phase.NEW, due = r.logs.firstOrNull()?.first ?: r.created)
                val rows = ArrayList<ContentValues>()
                for ((ts, rating) in r.logs.sortedBy { it.first }) {
                    val next = sch.review(st, rating, ts)
                    rows += ContentValues().apply {
                        put("ts", ts); put("rating", rating.value)
                        put("prev_phase", st.phase.ordinal); put("prev_stability", st.stability); put("prev_difficulty", st.difficulty)
                        if (st.fastStability != null) put("prev_fast_stability", st.fastStability) else putNull("prev_fast_stability")
                        put("prev_due", st.due); if (st.lastReview != null) put("prev_last_review", st.lastReview) else putNull("prev_last_review")
                        put("prev_reps", st.reps); put("prev_lapses", st.lapses); put("prev_step", st.step)
                        put("new_due", next.due); put("scheduler", sch.name); put("remote", 1); put("synced", 1)
                    }
                    st = next
                }
                val phase = Phase.entries.getOrNull(r.state) ?: st.phase
                val state = st.copy(
                    phase = if (r.logs.isEmpty()) Phase.NEW else phase,
                    due = if (r.logs.isEmpty()) r.created else r.due,
                    lastReview = r.lastReview ?: st.lastReview,
                    step = r.step ?: st.step,
                )
                val cv = ContentValues().apply {
                    putState(state)
                    put("jiten_word_id", r.wordId); put("jiten_ri", r.readingIndex); put("dirty", 0); putNull("sync_error")
                    put("suspended", if (r.state >= 4) 1 else 0)
                }
                val id = if (local != null) {
                    d.update("card", cv, "id=?", arrayOf(local.id.toString())); updated++; local.id
                } else {
                    cv.put("lemma", r.text); cv.put("reading", r.reading)
                    cv.put("sentence", r.text); cv.put("ctx_start", 0); cv.put("ctx_end", r.text.length); cv.put("surface", r.text)
                    cv.put("source", "Jiten"); cv.put("created", r.created)
                    val nid = d.insertWithOnConflict("card", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
                    if (nid <= 0) continue
                    added++; nid
                }
                seen += id
                d.delete("review_log", "card_id=?", arrayOf(id.toString()))
                for (row in rows) { row.put("card_id", id); d.insertOrThrow("review_log", null, row) }
            }
            if (deleteMissing) {
                val gone = query("jiten_word_id IS NOT NULL AND dirty=0", emptyArray()).filter { it.id !in seen }
                for (c in gone) { d.delete("card", "id=?", arrayOf(c.id.toString())); removed++ }
            }
            d.setTransactionSuccessful()
        } finally { d.endTransaction() }
        return ApplyResult(added, updated, removed, kept, flags)
    }
}
