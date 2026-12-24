package app.gaku.dictionary

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import app.gaku.model.WordStatus

data class HistoryItem(val id: Long, val timestamp: Long, val text: String, val backend: String, val ms: Long)
data class UserWord(val text: String, val reading: String, val status: WordStatus, val timestamp: Long)

/** A review/mining action waiting to be pushed to a remote SRS (offline-first sync outbox). */
data class PendingAction(
    val id: Long, val timestamp: Long, val target: String, val kind: String, val action: String,
    val lemma: String, val reading: String, val surface: String, val sentence: String,
    val meta: Map<String, String>, val attempts: Int, val failed: Boolean, val lastError: String?,
)

/** Local user data: word statuses (mined / blacklisted / graded) and OCR history. */
class UserDb(context: Context) : SQLiteOpenHelper(context, "gaku_user.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE user_word(text TEXT NOT NULL, reading TEXT NOT NULL, status INTEGER NOT NULL, ts INTEGER NOT NULL, PRIMARY KEY(text, reading))")
        db.execSQL("CREATE TABLE history(id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER, text TEXT, backend TEXT, ms INTEGER)")
        db.execSQL("CREATE TABLE outbox(id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER, target TEXT, kind TEXT, action TEXT, lemma TEXT, reading TEXT, surface TEXT, sentence TEXT, meta TEXT, attempts INTEGER DEFAULT 0, failed INTEGER DEFAULT 0, last_error TEXT)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    private companion object { const val SEP = "\u0001" }

    private val cache = HashMap<String, WordStatus>()

    @Synchronized
    fun status(text: String, reading: String): WordStatus {
        val key = "$text\u0000$reading"
        cache[key]?.let { return it }
        val s = readableDatabase.rawQuery(
            "SELECT status FROM user_word WHERE text=? AND (reading=? OR reading='') ORDER BY ts DESC LIMIT 1", arrayOf(text, reading),
        ).use { if (it.moveToFirst()) WordStatus.of(it.getInt(0)) else WordStatus.UNKNOWN }
        cache[key] = s
        return s
    }

    @Synchronized
    fun setStatus(text: String, reading: String, status: WordStatus) {
        cache.clear()
        writableDatabase.insertWithOnConflict("user_word", null, ContentValues().apply {
            put("text", text); put("reading", reading); put("status", status.code); put("ts", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun words(): List<UserWord> = readableDatabase.rawQuery("SELECT text, reading, status, ts FROM user_word ORDER BY ts DESC", null).use { c ->
        buildList { while (c.moveToNext()) add(UserWord(c.getString(0), c.getString(1), WordStatus.of(c.getInt(2)), c.getLong(3))) }
    }

    fun addHistory(text: String, backend: String, ms: Long) {
        if (text.isBlank()) return
        writableDatabase.insert("history", null, ContentValues().apply {
            put("ts", System.currentTimeMillis()); put("text", text); put("backend", backend); put("ms", ms)
        })
        writableDatabase.execSQL("DELETE FROM history WHERE id NOT IN (SELECT id FROM history ORDER BY id DESC LIMIT 500)")
    }

    fun history(limit: Int = 200): List<HistoryItem> = readableDatabase.rawQuery(
        "SELECT id, ts, text, backend, ms FROM history ORDER BY id DESC LIMIT $limit", null,
    ).use { c -> buildList { while (c.moveToNext()) add(HistoryItem(c.getLong(0), c.getLong(1), c.getString(2), c.getString(3), c.getLong(4))) } }

    // ------------------------------------------------------------------------------------------- outbox

    fun enqueue(target: String, kind: String, action: String, lemma: String, reading: String, surface: String, sentence: String, meta: Map<String, String>): Long =
        writableDatabase.insert("outbox", null, ContentValues().apply {
            put("ts", System.currentTimeMillis()); put("target", target); put("kind", kind); put("action", action)
            put("lemma", lemma); put("reading", reading); put("surface", surface); put("sentence", sentence)
            put("meta", meta.entries.joinToString(SEP) { "${it.key}=${it.value}" })
        })

    fun pending(includeFailed: Boolean = false): List<PendingAction> = readableDatabase.rawQuery(
        "SELECT id, ts, target, kind, action, lemma, reading, surface, sentence, meta, attempts, failed, last_error FROM outbox" +
            (if (includeFailed) "" else " WHERE failed=0") + " ORDER BY id", null,
    ).use { c ->
        buildList {
            while (c.moveToNext()) add(PendingAction(
                c.getLong(0), c.getLong(1), c.getString(2), c.getString(3), c.getString(4), c.getString(5), c.getString(6),
                c.getString(7), c.getString(8),
                c.getString(9).orEmpty().split(SEP).filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') },
                c.getInt(10), c.getInt(11) != 0, c.getString(12),
            ))
        }
    }

    fun pendingCount(): Int = readableDatabase.rawQuery("SELECT COUNT(*) FROM outbox WHERE failed=0", null).use { it.moveToFirst(); it.getInt(0) }
    fun failedCount(): Int = readableDatabase.rawQuery("SELECT COUNT(*) FROM outbox WHERE failed=1", null).use { it.moveToFirst(); it.getInt(0) }
    fun removePending(id: Long) { writableDatabase.delete("outbox", "id=?", arrayOf(id.toString())) }
    fun markAttempt(id: Long, error: String, failed: Boolean) {
        writableDatabase.execSQL("UPDATE outbox SET attempts=attempts+1, last_error=?, failed=? WHERE id=?", arrayOf<Any>(error, if (failed) 1 else 0, id))
    }
    fun retryFailed() { writableDatabase.execSQL("UPDATE outbox SET failed=0, attempts=0") }

    @Synchronized
    fun clearAll() {
        cache.clear()
        writableDatabase.execSQL("DELETE FROM user_word")
        writableDatabase.execSQL("DELETE FROM history")
        writableDatabase.execSQL("DELETE FROM outbox")
    }
}
