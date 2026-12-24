package io.gaku.ai

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File
import java.security.MessageDigest
import java.util.Locale

data class ExplainCacheEntry(
    val cacheKey: String,
    val modelId: String,
    val thinkingLevel: ThinkingLevel,
    val markdown: String,
    val createdAtMs: Long,
    val lastAccessedAtMs: Long,
)

data class ExplainCacheStats(
    val entryCount: Int,
    val approximateBytes: Long,
)

/**
 * Local LRU cache contract for Helium explanations, enabling instant zero-token reopens.
 */
interface ExplainCache {
    val maxEntries: Int
    fun get(cacheKey: String): ExplainCacheEntry?
    fun put(cacheKey: String, modelId: String, thinkingLevel: ThinkingLevel, markdown: String)
    fun remove(cacheKey: String): Boolean
    fun clear()
    fun stats(): ExplainCacheStats
    fun close() {}
}

/**
 * Deterministic `SHA-256(model|thinkingLevel|sentence|selectedWord|targetLang)` key generator.
 *
 * When a multimodal image crop is attached, appends a hash of the JPEG bytes so image-corrected
 * explanations never collide with text-only cache entries.
 */
object ExplainCacheKey {
    private val WHITESPACE_REGEX = Regex("[\\s\\u3000]+")

    fun normalize(text: String?): String =
        text.orEmpty().trim().replace(WHITESPACE_REGEX, " ")

    fun compute(request: ExplainRequest): String = compute(
        modelId = request.modelId,
        thinkingLevel = request.thinkingLevel,
        sentence = request.sentence,
        selectedWord = request.selectedWord,
        targetLanguage = request.targetLanguage,
        cropJpegBytes = request.cropJpegBytes,
    )

    fun compute(
        modelId: String,
        thinkingLevel: ThinkingLevel,
        sentence: String,
        selectedWord: String?,
        targetLanguage: String,
        cropJpegBytes: ByteArray? = null,
    ): String {
        val basePayload = buildString {
            append(modelId.trim())
            append('|')
            append(thinkingLevel.wireValue)
            append('|')
            append(normalize(sentence))
            append('|')
            append(normalize(selectedWord))
            append('|')
            append(targetLanguage.trim().lowercase(Locale.US))
            if (cropJpegBytes != null && cropJpegBytes.isNotEmpty()) {
                append("|img:")
                append(sha256Hex(cropJpegBytes))
            }
        }
        return sha256Hex(basePayload.toByteArray(Charsets.UTF_8))
    }

    internal fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val chars = CharArray(digest.size * 2)
        val hex = "0123456789abcdef"
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            chars[i * 2] = hex[v ushr 4]
            chars[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(chars)
    }
}

/**
 * SQLite-backed 500-entry LRU cache (`gaku_explain_cache.db`) for instant zero-token reopens
 * across app restarts, with `stats()` & `clear()` hooks for the Settings Storage Breakdown card.
 */
class SqliteExplainCache(
    context: Context,
    override val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val dbName: String = DEFAULT_DB_NAME,
    private val clock: () -> Long = { System.currentTimeMillis() },
) : ExplainCache {

    private val appContext = context.applicationContext
    private val lock = Any()
    private val helper = DbHelper(appContext, dbName)

    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
    }

    override fun get(cacheKey: String): ExplainCacheEntry? = synchronized(lock) {
        val db = helper.writableDatabase
        val cursor = db.query(
            TABLE_NAME,
            arrayOf(COL_KEY, COL_MODEL, COL_THINKING, COL_MARKDOWN, COL_CREATED_AT, COL_ACCESSED_AT),
            "$COL_KEY = ?",
            arrayOf(cacheKey),
            null,
            null,
            null,
            "1",
        )
        val entry = cursor.use { c ->
            if (!c.moveToFirst()) return@use null
            val now = clock()
            ExplainCacheEntry(
                cacheKey = c.getString(0),
                modelId = c.getString(1),
                thinkingLevel = ThinkingLevel.fromWireValue(c.getString(2)),
                markdown = c.getString(3),
                createdAtMs = c.getLong(4),
                lastAccessedAtMs = now,
            )
        } ?: return null

        val touch = ContentValues().apply {
            put(COL_ACCESSED_AT, entry.lastAccessedAtMs)
        }
        db.update(TABLE_NAME, touch, "$COL_KEY = ?", arrayOf(cacheKey))
        entry
    }

    override fun put(
        cacheKey: String,
        modelId: String,
        thinkingLevel: ThinkingLevel,
        markdown: String,
    ) = synchronized(lock) {
        if (markdown.isBlank()) return
        val db = helper.writableDatabase
        val now = clock()
        db.beginTransaction()
        try {
            val values = ContentValues().apply {
                put(COL_KEY, cacheKey)
                put(COL_MODEL, modelId)
                put(COL_THINKING, thinkingLevel.wireValue)
                put(COL_MARKDOWN, markdown)
                put(COL_CREATED_AT, now)
                put(COL_ACCESSED_AT, now)
            }
            db.insertWithOnConflict(TABLE_NAME, null, values, SQLiteDatabase.CONFLICT_REPLACE)
            pruneExcessLocked(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun remove(cacheKey: String): Boolean = synchronized(lock) {
        val db = helper.writableDatabase
        db.delete(TABLE_NAME, "$COL_KEY = ?", arrayOf(cacheKey)) > 0
    }

    override fun clear() {
        synchronized(lock) {
            val db = helper.writableDatabase
            db.delete(TABLE_NAME, null, null)
        }
    }

    override fun stats(): ExplainCacheStats = synchronized(lock) {
        val db = helper.readableDatabase
        val count = db.rawQuery("SELECT COUNT(*) FROM $TABLE_NAME", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }
        val dbFile: File = appContext.getDatabasePath(dbName)
        val fileBytes = if (dbFile.isFile) dbFile.length() else 0L
        ExplainCacheStats(
            entryCount = count,
            approximateBytes = fileBytes,
        )
    }

    override fun close() = synchronized(lock) {
        helper.close()
    }

    private fun pruneExcessLocked(db: SQLiteDatabase) {
        db.execSQL(
            """
            DELETE FROM $TABLE_NAME
            WHERE $COL_KEY IN (
                SELECT $COL_KEY FROM $TABLE_NAME
                ORDER BY $COL_ACCESSED_AT DESC, rowid DESC
                LIMIT -1 OFFSET ?
            )
            """.trimIndent(),
            arrayOf(maxEntries),
        )
    }

    private class DbHelper(context: Context, dbName: String) :
        SQLiteOpenHelper(context, dbName, null, DB_VERSION) {

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE $TABLE_NAME (
                    $COL_KEY TEXT PRIMARY KEY NOT NULL,
                    $COL_MODEL TEXT NOT NULL,
                    $COL_THINKING TEXT NOT NULL,
                    $COL_MARKDOWN TEXT NOT NULL,
                    $COL_CREATED_AT INTEGER NOT NULL,
                    $COL_ACCESSED_AT INTEGER NOT NULL
                )
                """.trimIndent(),
            )
            db.execSQL(
                "CREATE INDEX idx_explain_cache_lru ON $TABLE_NAME ($COL_ACCESSED_AT DESC)",
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TABLE IF EXISTS $TABLE_NAME")
            onCreate(db)
        }
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 500
        const val DEFAULT_DB_NAME = "gaku_explain_cache.db"
        private const val DB_VERSION = 1
        private const val TABLE_NAME = "explain_cache"
        private const val COL_KEY = "cache_key"
        private const val COL_MODEL = "model_id"
        private const val COL_THINKING = "thinking_level"
        private const val COL_MARKDOWN = "markdown"
        private const val COL_CREATED_AT = "created_at"
        private const val COL_ACCESSED_AT = "last_accessed_at"
    }
}

/**
 * Pure-JVM in-memory LRU [ExplainCache] mirroring [SqliteExplainCache] semantics for fast unit
 * tests and ephemeral sessions.
 */
class InMemoryExplainCache(
    override val maxEntries: Int = SqliteExplainCache.DEFAULT_MAX_ENTRIES,
    private val clock: () -> Long = { System.currentTimeMillis() },
) : ExplainCache {

    private val lock = Any()
    private val map = object : LinkedHashMap<String, ExplainCacheEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ExplainCacheEntry>?): Boolean =
            size > maxEntries
    }

    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
    }

    override fun get(cacheKey: String): ExplainCacheEntry? = synchronized(lock) {
        val existing = map[cacheKey] ?: return null
        val updated = existing.copy(lastAccessedAtMs = clock())
        map[cacheKey] = updated
        updated
    }

    override fun put(
        cacheKey: String,
        modelId: String,
        thinkingLevel: ThinkingLevel,
        markdown: String,
    ) = synchronized(lock) {
        if (markdown.isBlank()) return
        val now = clock()
        map[cacheKey] = ExplainCacheEntry(
            cacheKey = cacheKey,
            modelId = modelId,
            thinkingLevel = thinkingLevel,
            markdown = markdown,
            createdAtMs = now,
            lastAccessedAtMs = now,
        )
    }

    override fun remove(cacheKey: String): Boolean = synchronized(lock) {
        map.remove(cacheKey) != null
    }

    override fun clear() = synchronized(lock) {
        map.clear()
    }

    override fun stats(): ExplainCacheStats = synchronized(lock) {
        val bytes = map.values.sumOf {
            (it.cacheKey.length + it.modelId.length + it.markdown.toByteArray(Charsets.UTF_8).size).toLong()
        }
        ExplainCacheStats(entryCount = map.size, approximateBytes = bytes)
    }
}
