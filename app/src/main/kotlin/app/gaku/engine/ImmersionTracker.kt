package app.gaku.engine

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Bitmap
import android.net.Uri
import app.gaku.cards.Hatsuon
import app.gaku.dictionary.UserDb
import app.gaku.model.Kana
import app.gaku.model.ParsedText
import app.gaku.model.ParsedWord
import app.gaku.model.WordStatus
import app.gaku.srs.ReviewService
import app.gaku.ui.Palette
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.roundToInt

/**
 * Migaku-style 5-state vocabulary tracking layered seamlessly on top of [WordStatus].
 */
enum class ImmersionState(val code: Int, val label: String, val underlineColor: Int) {
    UNKNOWN(0, "Unknown", Palette.VERMILION),
    LEARNING(1, "Learning", Palette.KIN),
    KNOWN(2, "Known", Palette.MATCHA),
    TRACKED(3, "Tracked", Palette.INDIGO),
    IGNORED(4, "Ignored", 0xFF8A909C.toInt());

    /** Single-tap cycle order matching Migaku's beloved workflow: Unknown -> Known -> Tracked -> Ignored -> Unknown. */
    fun nextCycle(): ImmersionState = when (this) {
        UNKNOWN -> KNOWN
        LEARNING -> KNOWN
        KNOWN -> TRACKED
        TRACKED -> IGNORED
        IGNORED -> UNKNOWN
    }

    fun toWordStatus(): WordStatus = when (this) {
        UNKNOWN -> WordStatus.UNKNOWN
        LEARNING -> WordStatus.LEARNING
        KNOWN -> WordStatus.KNOWN
        TRACKED -> WordStatus.UNKNOWN // tracked badge stored in ImmersionTracker
        IGNORED -> WordStatus.DISMISSED
    }

    companion object {
        fun fromCode(code: Int): ImmersionState = entries.firstOrNull { it.code == code } ?: UNKNOWN

        fun fromWordStatus(status: WordStatus, isTracked: Boolean = false): ImmersionState = when {
            isTracked -> TRACKED
            status == WordStatus.LEARNING || status == WordStatus.DUE -> LEARNING
            status == WordStatus.KNOWN || status == WordStatus.MATURE || status == WordStatus.MASTERED -> KNOWN
            status == WordStatus.DISMISSED -> IGNORED
            else -> UNKNOWN
        }
    }
}

data class WordImmersionMeta(
    val lemma: String,
    val reading: String,
    val state: ImmersionState,
    val seenCount: Int,
    val inAnki: Boolean,
    val updatedAtMs: Long,
) {
    val shouldNudgeMine: Boolean get() = seenCount >= 3 && state == ImmersionState.UNKNOWN && !inAnki
}

data class ComprehensionSnapshot(
    val totalLookupable: Int,
    val knownOrIgnoredCount: Int,
    val learningCount: Int,
    val unknownCount: Int,
    val comprehensionPct: Int,
    val isOneTarget: Boolean,
    val oneTargetWord: ParsedWord?,
)

data class SessionLogEntry(
    val id: Long,
    val timestampMs: Long,
    val text: String,
    val comprehensionPct: Int,
    val isOneTarget: Boolean,
    val oneTargetLemma: String?,
    val thumbnailJpeg: ByteArray?,
    val backend: String,
    val fullScreenshot: ByteArray? = null,
)

/**
 * 5-Star frequency badge helper (Migaku tiers):
 * 1–1.5k: ★★★★★, 1.5–5k: ★★★★, 5–15k: ★★★, 15–30k: ★★, 30k+: ★.
 */
data class FrequencyStars(val stars: Int, val glyph: String, val color: Int, val rank: Int?) {
    fun badgeText(): String = buildString {
        append(glyph)
        if (rank != null) append(" · #").append("%,d".format(rank))
    }

    companion object {
        fun fromRank(rank: Int?): FrequencyStars? {
            if (rank == null || rank <= 0) return null
            val stars = when {
                rank <= 1_500 -> 5
                rank <= 5_000 -> 4
                rank <= 15_000 -> 3
                rank <= 30_000 -> 2
                else -> 1
            }
            val color = when (stars) {
                5 -> Palette.KIN
                4 -> Palette.MATCHA
                3 -> Palette.INDIGO
                2 -> 0xFF7E57C2.toInt()
                else -> 0xFF8A909C.toInt()
            }
            return FrequencyStars(stars, "★".repeat(stars), color, rank)
        }
    }
}

/**
 * Lightweight app-local SQLite tracker (`gaku_immersion.db`) providing Migaku-beating immersion loops:
 * - 5-state Known-Word tracking (`Unknown / Learning / Known / Tracked / Ignored`)
 * - `"In Anki"` duplicate prevention flag
 * - Cross-session lookup `seenCount` smart nudges (`Seen 4× • ★★★★`)
 * - Live 1T / i+1 sentence radar + session comprehension %
 * - Rolling 50-line Session Sentence Log with JPEG thumbnails
 * - 1-tap AnkiDroid mature-card Known-Word sync (`>=21d`) + rich background AnkiDroid mining
 * - 100% user-owned JSON & CSV vocabulary export/import
 */
class ImmersionTracker(
    context: Context,
    dbName: String = "gaku_immersion.db",
) {
    private val appContext = context.applicationContext
    private val helper = DbHelper(appContext, dbName)
    private val cacheLock = Any()
    private val metaCache = HashMap<String, WordImmersionMeta>()

    // Rolling session log (in-memory, max 50 lines) + session comprehension counters
    private val sessionLock = Any()
    private val sessionLog = ArrayDeque<SessionLogEntry>(MAX_SESSION_LOG)
    private var nextLogId = 1L
    private var sessionTotalWords = 0
    private var sessionKnownWords = 0
    private var sessionOneTargetCount = 0

    private fun key(lemma: String, reading: String) = "$lemma\u0000$reading"

    fun getMeta(lemma: String, reading: String, fallbackStatus: WordStatus = WordStatus.UNKNOWN): WordImmersionMeta {
        val k = key(lemma, reading)
        synchronized(cacheLock) {
            metaCache[k]?.let { return it }
        }
        val db = helper.readableDatabase
        val row = db.rawQuery(
            "SELECT state, seen_count, in_anki, updated_at FROM word_meta WHERE lemma=? AND (reading=? OR reading='') ORDER BY updated_at DESC LIMIT 1",
            arrayOf(lemma, reading),
        ).use { c ->
            if (!c.moveToFirst()) null
            else WordImmersionMeta(
                lemma = lemma,
                reading = reading,
                state = ImmersionState.fromCode(c.getInt(0)),
                seenCount = c.getInt(1),
                inAnki = c.getInt(2) != 0,
                updatedAtMs = c.getLong(3),
            )
        }
        val resolved = row ?: WordImmersionMeta(
            lemma = lemma,
            reading = reading,
            state = ImmersionState.fromWordStatus(fallbackStatus),
            seenCount = 0,
            inAnki = false,
            updatedAtMs = 0L,
        )
        synchronized(cacheLock) { metaCache[k] = resolved }
        return resolved
    }

    fun effectiveState(word: ParsedWord): ImmersionState {
        val meta = getMeta(word.lemma.ifEmpty { word.surface }, word.reading, word.status)
        if (meta.updatedAtMs == 0L) return ImmersionState.fromWordStatus(word.status)
        // If SRS promoted word to Known/Mature/Mastered, reflect KNOWN unless explicitly Tracked
        return when {
            meta.state == ImmersionState.TRACKED -> ImmersionState.TRACKED
            word.status == WordStatus.KNOWN || word.status == WordStatus.MATURE || word.status == WordStatus.MASTERED -> ImmersionState.KNOWN
            word.status == WordStatus.DISMISSED -> ImmersionState.IGNORED
            word.status == WordStatus.LEARNING || word.status == WordStatus.DUE -> ImmersionState.LEARNING
            else -> meta.state
        }
    }

    fun setState(lemma: String, reading: String, state: ImmersionState, inAnki: Boolean? = null): WordImmersionMeta {
        val existing = getMeta(lemma, reading)
        val now = System.currentTimeMillis()
        val updated = existing.copy(
            state = state,
            inAnki = inAnki ?: existing.inAnki,
            updatedAtMs = now,
        )
        upsert(updated)
        return updated
    }

    fun cycleState(word: ParsedWord): WordImmersionMeta {
        val lemma = word.lemma.ifEmpty { word.surface }
        val current = effectiveState(word)
        return setState(lemma, word.reading, current.nextCycle())
    }

    fun markInAnki(lemma: String, reading: String): WordImmersionMeta {
        val existing = getMeta(lemma, reading)
        val nextState = if (existing.state == ImmersionState.UNKNOWN || existing.state == ImmersionState.TRACKED) {
            ImmersionState.LEARNING
        } else existing.state
        val updated = existing.copy(state = nextState, inAnki = true, updatedAtMs = System.currentTimeMillis())
        upsert(updated)
        return updated
    }

    /** Increments cross-session lookup count for a word and returns the updated metadata. */
    fun recordLookup(word: ParsedWord): WordImmersionMeta {
        val lemma = word.lemma.ifEmpty { word.surface }
        val existing = getMeta(lemma, word.reading, word.status)
        val updated = existing.copy(
            state = effectiveState(word),
            seenCount = existing.seenCount + 1,
            updatedAtMs = System.currentTimeMillis(),
        )
        upsert(updated)
        return updated
    }

    fun stateCounts(): Map<ImmersionState, Int> {
        val map = HashMap<ImmersionState, Int>()
        helper.readableDatabase.rawQuery("SELECT state, COUNT(*) FROM word_meta GROUP BY state", null).use { c ->
            while (c.moveToNext()) {
                map[ImmersionState.fromCode(c.getInt(0))] = c.getInt(1)
            }
        }
        return map
    }

    fun allTrackedWords(): List<WordImmersionMeta> = helper.readableDatabase.rawQuery(
        "SELECT lemma, reading, state, seen_count, in_anki, updated_at FROM word_meta ORDER BY updated_at DESC",
        null,
    ).use { c ->
        buildList {
            while (c.moveToNext()) {
                add(
                    WordImmersionMeta(
                        lemma = c.getString(0),
                        reading = c.getString(1),
                        state = ImmersionState.fromCode(c.getInt(2)),
                        seenCount = c.getInt(3),
                        inAnki = c.getInt(4) != 0,
                        updatedAtMs = c.getLong(5),
                    ),
                )
            }
        }
    }

    private fun upsert(meta: WordImmersionMeta) {
        val db = helper.writableDatabase
        db.insertWithOnConflict(
            "word_meta",
            null,
            ContentValues().apply {
                put("lemma", meta.lemma)
                put("reading", meta.reading)
                put("state", meta.state.code)
                put("seen_count", meta.seenCount)
                put("in_anki", if (meta.inAnki) 1 else 0)
                put("updated_at", meta.updatedAtMs)
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
        synchronized(cacheLock) {
            metaCache[key(meta.lemma, meta.reading)] = meta
        }
    }

    // ------------------------------------------------------------------------- 1T / Comprehension Radar

    fun analyzeSentence(parsed: ParsedText): ComprehensionSnapshot =
        analyzeWords(parsed.words) { w -> effectiveState(w) }

    // ------------------------------------------------------------------------- Rolling Session Sentence Log

    fun recordSessionLine(
        text: String,
        comprehension: ComprehensionSnapshot,
        cropBitmap: Bitmap?,
        backend: String,
        fullScreenshotBytes: ByteArray? = null,
    ): SessionLogEntry {
        val thumb = cropBitmap?.let { encodeThumbnailJpeg(it) } ?: fullScreenshotBytes
        return synchronized(sessionLock) {
            sessionTotalWords += comprehension.totalLookupable
            sessionKnownWords += comprehension.knownOrIgnoredCount
            if (comprehension.isOneTarget) sessionOneTargetCount++
            val entry = SessionLogEntry(
                id = nextLogId++,
                timestampMs = System.currentTimeMillis(),
                text = text.trim(),
                comprehensionPct = comprehension.comprehensionPct,
                isOneTarget = comprehension.isOneTarget,
                oneTargetLemma = comprehension.oneTargetWord?.let { it.lemma.ifEmpty { it.surface } },
                thumbnailJpeg = thumb,
                backend = backend,
                fullScreenshot = fullScreenshotBytes,
            )
            // Avoid exact back-to-back duplicate in log
            if (sessionLog.firstOrNull()?.text != entry.text) {
                sessionLog.addFirst(entry)
                while (sessionLog.size > MAX_SESSION_LOG) sessionLog.removeLast()
            }
            entry
        }
    }

    fun sessionLines(): List<SessionLogEntry> = synchronized(sessionLock) { sessionLog.toList() }

    fun sessionComprehensionPct(): Int = synchronized(sessionLock) {
        if (sessionTotalWords == 0) 0
        else ((sessionKnownWords.toFloat() / sessionTotalWords.toFloat()) * 100f).roundToInt().coerceIn(0, 100)
    }

    fun sessionOneTargetLinesCount(): Int = synchronized(sessionLock) { sessionOneTargetCount }

    fun clearSessionLog() = synchronized(sessionLock) {
        sessionLog.clear()
        sessionTotalWords = 0
        sessionKnownWords = 0
        sessionOneTargetCount = 0
    }

    // ------------------------------------------------------------------------- AnkiDroid Known-Word Sync & Rich Mining

    /**
     * Reads mature cards (`>= matureIntervalDays` interval) directly from AnkiDroid's ContentProvider
     * off the UI thread and promotes matching Japanese terms to [ImmersionState.KNOWN] + `inAnki = true`.
     */
    suspend fun syncMatureCardsFromAnkiDroid(
        review: ReviewService,
        userDb: UserDb,
        matureIntervalDays: Int = 21,
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            check(review.ankiDroidAvailable()) { "AnkiDroid is not installed" }
            check(review.ankiDroidPermissionGranted()) { "Grant AnkiDroid permission on the Main screen first" }
            val cr = appContext.contentResolver
            val authority = Uri.parse("content://com.ichi2.anki.flashcards")
            val notesUri = Uri.withAppendedPath(authority, "notes")
            var importedCount = 0
            cr.query(notesUri, arrayOf("_id", "flds"), null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val noteId = c.getLong(0)
                    val flds = c.getString(1).orEmpty()
                    val head = extractJapaneseHeadword(flds) ?: continue
                    val cardsUri = Uri.withAppendedPath(Uri.withAppendedPath(notesUri, noteId.toString()), "cards")
                    var isMature = false
                    cr.query(cardsUri, arrayOf("ord", "interval"), null, null, null)?.use { cc ->
                        while (cc.moveToNext()) {
                            val ivl = if (cc.columnCount > 1) cc.getInt(1) else 0
                            if (ivl >= matureIntervalDays) {
                                isMature = true
                                break
                            }
                        }
                    }
                    if (isMature) {
                        setState(head, "", ImmersionState.KNOWN, inAnki = true)
                        userDb.setStatus(head, "", WordStatus.MATURE)
                        importedCount++
                    } else {
                        // Still mark In Anki to prevent duplicate mining
                        val existing = getMeta(head, "")
                        if (!existing.inAnki) {
                            upsert(existing.copy(inAnki = true, updatedAtMs = System.currentTimeMillis()))
                        }
                    }
                }
            }
            importedCount
        }
    }

    /**
     * Builds rich Migaku-grade HTML (pitch accent color coding, 5-star frequency, bolded sentence,
     * cropped screenshot & cached TTS audio reference) for 1-tap background AnkiDroid mining.
     */
    fun buildRichAnkiHtml(
        word: ParsedWord,
        sentence: String,
        freqStars: FrequencyStars?,
        cropImageFile: File?,
        audioFile: File?,
    ): Pair<String, String> {
        val head = word.lemma.ifEmpty { word.surface }
        val pitchInfo = word.pitchAccents.firstOrNull()?.let { a ->
            if (word.reading.isNotEmpty()) Hatsuon.info(word.reading, a) to a else null
        }
        val pitchColorHex = when (pitchInfo?.first?.pattern) {
            Hatsuon.Pattern.HEIBAN -> "#3949AB"
            Hatsuon.Pattern.ATAMADAKA -> "#E5533D"
            Hatsuon.Pattern.NAKADAKA -> "#E67E22"
            Hatsuon.Pattern.ODAKA -> "#4E9A5B"
            else -> "#1F2328"
        }
        val front = buildString {
            append("<span style=\"color:$pitchColorHex;font-weight:bold;\">").append(escapeHtml(head)).append("</span>")
            if (word.reading.isNotEmpty() && word.reading != head) {
                append(" [").append(escapeHtml(word.reading)).append("]")
            }
            if (pitchInfo != null) {
                append(" <span style=\"color:$pitchColorHex;font-size:80%;\">[").append(pitchInfo.second).append("]</span>")
            }
            if (freqStars != null) {
                append(" <span style=\"color:#D4A017;font-size:80%;\">").append(freqStars.badgeText()).append("</span>")
            }
        }
        val back = buildString {
            if (word.reading.isNotEmpty()) {
                append("<b style=\"color:$pitchColorHex;\">").append(escapeHtml(word.reading)).append("</b>")
                if (pitchInfo != null) append(" · ").append(pitchInfo.first.pattern.en).append(" [").append(pitchInfo.second).append("]")
                append("<br>")
            }
            word.senses.take(6).forEachIndexed { i, s ->
                append(i + 1).append(". ")
                if (s.pos.isNotEmpty()) append("<i>(").append(escapeHtml(s.pos.joinToString(", "))).append(")</i> ")
                append(escapeHtml(s.glosses.joinToString("; "))).append("<br>")
            }
            if (sentence.isNotBlank()) {
                val safeSentence = escapeHtml(sentence)
                val safeSurface = escapeHtml(word.surface)
                val highlighted = if (safeSurface.isNotEmpty()) safeSentence.replace(safeSurface, "<b>$safeSurface</b>") else safeSentence
                append("<hr>").append(highlighted)
            }
            if (cropImageFile != null) {
                append("<br><img src=\"").append(cropImageFile.name).append("\">")
            }
            if (audioFile != null) {
                append("<br>[sound:").append(audioFile.name).append("]")
            }
        }
        return front to back
    }

    /**
     * Saves cropped ROI screenshot into `filesDir/mining_media/` for Anki card attachments.
     */
    fun saveCropMediaFile(bitmap: Bitmap, lemma: String): File? = runCatching {
        val dir = File(appContext.filesDir, "mining_media").apply { mkdirs() }
        val safe = lemma.filter { it.isLetterOrDigit() }.take(16).ifEmpty { "crop" }
        val file = File(dir, "gaku_${safe}_${System.currentTimeMillis()}.jpg")
        file.outputStream().use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out) }
        file
    }.getOrNull()

    // ------------------------------------------------------------------------- Portable JSON / CSV Export & Import

    fun exportJson(): String {
        val root = JSONObject().apply {
            put("format", "gaku-vocab-v1")
            put("exportedAtMs", System.currentTimeMillis())
            val arr = JSONArray()
            for (w in allTrackedWords()) {
                arr.put(JSONObject().apply {
                    put("lemma", w.lemma)
                    put("reading", w.reading)
                    put("state", w.state.name)
                    put("seenCount", w.seenCount)
                    put("inAnki", w.inAnki)
                    put("updatedAtMs", w.updatedAtMs)
                })
            }
            put("words", arr)
        }
        return root.toString()
    }

    fun exportCsv(): String = buildString {
        appendLine("lemma,reading,state,seen_count,in_anki,updated_at_ms")
        for (w in allTrackedWords()) {
            append(csvEscape(w.lemma)).append(',')
            append(csvEscape(w.reading)).append(',')
            append(w.state.name).append(',')
            append(w.seenCount).append(',')
            append(if (w.inAnki) "1" else "0").append(',')
            append(w.updatedAtMs).append('\n')
        }
    }

    fun importJsonOrCsv(raw: String, userDb: UserDb? = null): Int {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return 0
        return if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            importJson(trimmed, userDb)
        } else {
            importCsv(trimmed, userDb)
        }
    }

    private fun importJson(json: String, userDb: UserDb?): Int {
        val parsed = JSONTokener(json).nextValue()
        val arr = when (parsed) {
            is JSONArray -> parsed
            is JSONObject -> parsed.optJSONArray("words") ?: return 0
            else -> return 0
        }
        var count = 0
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val lemma = o.optString("lemma", "").trim().takeIf { it.isNotEmpty() } ?: continue
                val reading = o.optString("reading", "").trim()
                val st = runCatching { ImmersionState.valueOf(o.optString("state", "").uppercase()) }
                    .getOrDefault(ImmersionState.KNOWN)
                val seen = o.optInt("seenCount", 0)
                val inAnki = o.optBoolean("inAnki", false)
                val ts = o.optLong("updatedAtMs", System.currentTimeMillis())
                upsert(WordImmersionMeta(lemma, reading, st, seen, inAnki, ts))
                userDb?.setStatus(lemma, reading, st.toWordStatus())
                count++
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return count
    }

    private fun importCsv(csv: String, userDb: UserDb?): Int {
        var count = 0
        val lines = csv.lineSequence().filter { it.isNotBlank() }.toList()
        if (lines.isEmpty()) return 0
        val startIdx = if (lines.first().lowercase().startsWith("lemma,")) 1 else 0
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            for (i in startIdx until lines.size) {
                val cols = parseCsvLine(lines[i])
                if (cols.isEmpty()) continue
                val lemma = cols[0].trim()
                if (lemma.isEmpty()) continue
                val reading = cols.getOrNull(1)?.trim().orEmpty()
                val st = runCatching { ImmersionState.valueOf(cols.getOrNull(2)?.trim()?.uppercase().orEmpty()) }
                    .getOrDefault(ImmersionState.KNOWN)
                val seen = cols.getOrNull(3)?.trim()?.toIntOrNull() ?: 0
                val inAnki = cols.getOrNull(4)?.trim()?.let { it == "1" || it.equals("true", true) } ?: false
                val ts = cols.getOrNull(5)?.trim()?.toLongOrNull() ?: System.currentTimeMillis()
                upsert(WordImmersionMeta(lemma, reading, st, seen, inAnki, ts))
                userDb?.setStatus(lemma, reading, st.toWordStatus())
                count++
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return count
    }

    fun close() = helper.close()

    private class DbHelper(context: Context, dbName: String) :
        SQLiteOpenHelper(context, dbName, null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE word_meta (
                    lemma TEXT NOT NULL,
                    reading TEXT NOT NULL,
                    state INTEGER NOT NULL,
                    seen_count INTEGER NOT NULL DEFAULT 0,
                    in_anki INTEGER NOT NULL DEFAULT 0,
                    updated_at INTEGER NOT NULL,
                    PRIMARY KEY(lemma, reading)
                )""".trimIndent(),
            )
            db.execSQL("CREATE INDEX idx_word_meta_state ON word_meta(state)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }

    companion object {
        const val MAX_SESSION_LOG = 50

        fun analyzeWords(
            words: List<ParsedWord>,
            stateOf: (ParsedWord) -> ImmersionState,
        ): ComprehensionSnapshot {
            val lookupable = words.filter { it.isLookupable }
            if (lookupable.isEmpty()) {
                return ComprehensionSnapshot(0, 0, 0, 0, 100, false, null)
            }
            var knownOrIgnored = 0
            var learning = 0
            val unknownWords = ArrayList<ParsedWord>()
            val seenUnknownKeys = HashSet<String>()

            for (w in lookupable) {
                when (stateOf(w)) {
                    ImmersionState.KNOWN, ImmersionState.IGNORED -> knownOrIgnored++
                    ImmersionState.LEARNING -> learning++
                    ImmersionState.UNKNOWN, ImmersionState.TRACKED -> {
                        val k = "${w.lemma.ifEmpty { w.surface }}\u0000${w.reading}"
                        if (seenUnknownKeys.add(k)) unknownWords.add(w)
                    }
                }
            }
            val pct = (((knownOrIgnored + learning * 0.5f) / lookupable.size.toFloat()) * 100f)
                .roundToInt().coerceIn(0, 100)
            val is1T = unknownWords.size == 1
            return ComprehensionSnapshot(
                totalLookupable = lookupable.size,
                knownOrIgnoredCount = knownOrIgnored,
                learningCount = learning,
                unknownCount = unknownWords.size,
                comprehensionPct = pct,
                isOneTarget = is1T,
                oneTargetWord = if (is1T) unknownWords.first() else null,
            )
        }

        fun formatRichAnkiHtml(
            word: ParsedWord,
            sentence: String,
            freqStars: FrequencyStars?,
            cropImageFile: File?,
            audioFile: File?,
        ): Pair<String, String> {
            val head = word.lemma.ifEmpty { word.surface }
            val pitchInfo = word.pitchAccents.firstOrNull()?.let { a ->
                if (word.reading.isNotEmpty()) Hatsuon.info(word.reading, a) to a else null
            }
            val pitchColorHex = when (pitchInfo?.first?.pattern) {
                Hatsuon.Pattern.HEIBAN -> "#3949AB"
                Hatsuon.Pattern.ATAMADAKA -> "#E5533D"
                Hatsuon.Pattern.NAKADAKA -> "#E67E22"
                Hatsuon.Pattern.ODAKA -> "#4E9A5B"
                else -> "#1F2328"
            }
            val front = buildString {
                append("<span style=\"color:$pitchColorHex;font-weight:bold;\">").append(escapeHtml(head)).append("</span>")
                if (word.reading.isNotEmpty() && word.reading != head) {
                    append(" [").append(escapeHtml(word.reading)).append("]")
                }
                if (pitchInfo != null) {
                    append(" <span style=\"color:$pitchColorHex;font-size:80%;\">[").append(pitchInfo.second).append("]</span>")
                }
                if (freqStars != null) {
                    append(" <span style=\"color:#D4A017;font-size:80%;\">").append(freqStars.badgeText()).append("</span>")
                }
            }
            val back = buildString {
                if (word.reading.isNotEmpty()) {
                    append("<b style=\"color:$pitchColorHex;\">").append(escapeHtml(word.reading)).append("</b>")
                    if (pitchInfo != null) append(" · ").append(pitchInfo.first.pattern.en).append(" [").append(pitchInfo.second).append("]")
                    append("<br>")
                }
                word.senses.take(6).forEachIndexed { i, s ->
                    append(i + 1).append(". ")
                    if (s.pos.isNotEmpty()) append("<i>(").append(escapeHtml(s.pos.joinToString(", "))).append(")</i> ")
                    append(escapeHtml(s.glosses.joinToString("; "))).append("<br>")
                }
                if (sentence.isNotBlank()) {
                    val safeSentence = escapeHtml(sentence)
                    val safeSurface = escapeHtml(word.surface)
                    val highlighted = if (safeSurface.isNotEmpty()) safeSentence.replace(safeSurface, "<b>$safeSurface</b>") else safeSentence
                    append("<hr>").append(highlighted)
                }
                if (cropImageFile != null) {
                    append("<br><img src=\"").append(cropImageFile.name).append("\">")
                }
                if (audioFile != null) {
                    append("<br>[sound:").append(audioFile.name).append("]")
                }
            }
            return front to back
        }

        internal fun extractJapaneseHeadword(flds: String): String? {
            val firstField = flds.substringBefore('\u001f')
                .replace(Regex("<[^>]+>"), "")
                .replace(Regex("\\[[^\\]]+\\]"), "")
                .trim()
            val cleaned = firstField.takeWhile { !it.isWhitespace() && it != '・' && it != '(' && it != '（' }
            return cleaned.takeIf { it.isNotEmpty() && it.any { ch -> Kana.isJapanese(ch) } }
        }

        internal fun encodeThumbnailJpeg(bitmap: Bitmap, maxWidth: Int = 240): ByteArray? = runCatching {
            val scale = if (bitmap.width > maxWidth) maxWidth.toFloat() / bitmap.width else 1f
            val w = (bitmap.width * scale).roundToInt().coerceAtLeast(1)
            val h = (bitmap.height * scale).roundToInt().coerceAtLeast(1)
            val scaled = if (scale < 1f) Bitmap.createScaledBitmap(bitmap, w, h, true) else bitmap
            try {
                ByteArrayOutputStream().use { out ->
                    scaled.compress(Bitmap.CompressFormat.JPEG, 70, out)
                    out.toByteArray()
                }
            } finally {
                if (scaled !== bitmap) scaled.recycle()
            }
        }.getOrNull()

        private fun escapeHtml(s: String): String =
            s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

        internal fun csvEscape(s: String): String =
            if (s.contains(',') || s.contains('"') || s.contains('\n')) "\"${s.replace("\"", "\"\"")}\"" else s

        internal fun parseCsvLine(line: String): List<String> {
            val out = ArrayList<String>()
            val sb = StringBuilder()
            var inQuotes = false
            var i = 0
            while (i < line.length) {
                val ch = line[i]
                when {
                    inQuotes && ch == '"' && i + 1 < line.length && line[i + 1] == '"' -> { sb.append('"'); i++ }
                    ch == '"' -> inQuotes = !inQuotes
                    ch == ',' && !inQuotes -> { out.add(sb.toString()); sb.setLength(0) }
                    else -> sb.append(ch)
                }
                i++
            }
            out.add(sb.toString())
            return out
        }
    }
}
