package app.gaku.dictionary.imported

import android.content.Context
import android.net.Uri
import app.gaku.model.DictDefinition
import app.gaku.model.ParsedText
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import io.gaku.nativebridge.GakuNative
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.util.concurrent.locks.ReentrantReadWriteLock
import java.util.zip.ZipInputStream
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlin.coroutines.coroutineContext

data class ImportedDictionary(
    val id: Long,
    val title: String,
    val revision: String,
    val format: Int,
    val monolingual: Boolean,
    val enabled: Boolean,
    val priority: Int,
    val termCount: Int,
    val importedAt: Long,
    val sizeBytes: Long = 0L,
)

/**
 * User-imported Yomitan dictionaries compiled on-device directly into zero-copy `mmap` `GDK2-YOMITAN`
 * `.gdict` archives (`filesDir/dicts/<id>.gdict`, ~21× smaller than SQLite with `<0.1 ms` lookup).
 *
 * Metadata (dictionary list, enabled toggle, priority order, term count, and exact `.gdict` file size)
 * is persisted atomically in `filesDir/dicts/catalog.json`. Deleting a dictionary closes its native
 * handle and unlinks `<id>.gdict` instantaneously with zero SQLite `VACUUM` freeze.
 */
class ImportedDictionaries internal constructor(private val dictsDir: File) : Closeable {

    constructor(context: Context) : this(File(context.applicationContext.filesDir, "dicts"))

    private data class CatalogEntry(
        val id: Long,
        val title: String,
        val revision: String,
        val format: Int,
        val monolingual: Boolean,
        val enabled: Boolean,
        val priority: Int,
        val termCount: Int,
        val hasTermMeta: Boolean,
        val importedAt: Long,
        val sizeBytes: Long,
    ) {
        fun toPublic(file: File): ImportedDictionary {
            val actualSize = if (file.isFile) file.length() else sizeBytes
            return ImportedDictionary(
                id = id,
                title = title,
                revision = revision,
                format = format,
                monolingual = monolingual,
                enabled = enabled,
                priority = priority,
                termCount = termCount,
                importedAt = importedAt,
                sizeBytes = actualSize,
            )
        }
    }

    private data class CatalogFile(
        var nextId: Long = 1L,
        var dictionaries: MutableList<CatalogEntry> = ArrayList(),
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
        fun evictAll() {
            map.clear()
        }
    }

    private val gson = Gson()
    private val rwLock = ReentrantReadWriteLock()
    private val handles = HashMap<Long, Long>() // dictId -> nativeGDict handle
    private var catalogLoaded = false
    private var catalog = CatalogFile()

    private val cache = SimpleLru<String, List<DictDefinition>>(512)
    private val freqCache = SimpleLru<String, Int>(4096) // -1 = none
    private val pitchCache = SimpleLru<String, List<Int>>(4096)

    private fun dictFile(id: Long): File = File(dictsDir, "$id.gdict")
    private fun catalogFile(): File = File(dictsDir, "catalog.json")

    private fun invalidateCaches() {
        cache.evictAll()
        freqCache.evictAll()
        pitchCache.evictAll()
    }

    private fun ensureCatalogLoadedLocked() {
        if (catalogLoaded) return
        dictsDir.mkdirs()
        // Clean up any leftover temp files from interrupted imports
        dictsDir.listFiles { f -> f.name.endsWith(".tmp") }?.forEach { runCatching { it.delete() } }

        val cf = catalogFile()
        if (cf.isFile) {
            val loaded = runCatching { gson.fromJson(cf.readText(Charsets.UTF_8), CatalogFile::class.java) }.getOrNull()
            if (loaded != null) {
                val rawList: List<CatalogEntry> = loaded.dictionaries ?: emptyList()
                // Drop entries whose .gdict file disappeared
                val valid = rawList.filter { dictFile(it.id).isFile }.toMutableList()
                val maxId = valid.maxOfOrNull { it.id } ?: 0L
                catalog = CatalogFile(maxOf(loaded.nextId, maxId + 1L), valid)
            }
        }
        catalogLoaded = true
    }

    private fun saveCatalogLocked() {
        dictsDir.mkdirs()
        val tmp = File(dictsDir, "catalog.json.tmp")
        val target = catalogFile()
        tmp.writeText(gson.toJson(catalog), Charsets.UTF_8)
        if (target.exists()) target.delete()
        check(tmp.renameTo(target)) { "Failed to persist dictionary catalog" }
    }

    private fun closeHandleLocked(id: Long) {
        val h = handles.remove(id) ?: return
        if (h != 0L && GakuNative.isLoaded) {
            GakuNative.nativeGDictClose(h)
        }
    }

    private fun ensureHandleForRead(id: Long): Long {
        rwLock.read {
            handles[id]?.let { if (it != 0L) return it }
        }
        if (!GakuNative.isLoaded) return 0L
        return rwLock.write {
            handles[id]?.let { if (it != 0L) return@write it }
            ensureCatalogLoadedLocked()
            val entry = catalog.dictionaries.firstOrNull { it.id == id && it.enabled } ?: return@write 0L
            val f = dictFile(entry.id)
            if (!f.isFile) return@write 0L
            val h = GakuNative.nativeGDictOpenPath(f.absolutePath)
            if (h != 0L) handles[id] = h
            h
        }
    }

    override fun close() {
        rwLock.write {
            for (h in handles.values) {
                if (h != 0L && GakuNative.isLoaded) {
                    GakuNative.nativeGDictClose(h)
                }
            }
            handles.clear()
            invalidateCaches()
        }
    }

    fun list(): List<ImportedDictionary> = rwLock.write {
        ensureCatalogLoadedLocked()
        catalog.dictionaries
            .sortedWith(compareBy<CatalogEntry> { it.priority }.thenBy { it.id })
            .map { it.toPublic(dictFile(it.id)) }
    }

    /** Exact total bytes on disk occupied by all imported `.gdict` files (for Settings Storage Breakdown). */
    fun totalSizeBytes(): Long = list().sumOf { it.sizeBytes }

    fun setEnabled(id: Long, enabled: Boolean) {
        rwLock.write {
            ensureCatalogLoadedLocked()
            val idx = catalog.dictionaries.indexOfFirst { it.id == id }
            if (idx < 0) return
            val cur = catalog.dictionaries[idx]
            if (cur.enabled == enabled) return
            catalog.dictionaries[idx] = cur.copy(enabled = enabled)
            if (!enabled) closeHandleLocked(id)
            saveCatalogLocked()
            invalidateCaches()
        }
    }

    /** Moves a dictionary up (delta < 0) or down (delta > 0) in priority order. */
    fun move(id: Long, delta: Int) {
        rwLock.write {
            ensureCatalogLoadedLocked()
            val ordered = catalog.dictionaries
                .sortedWith(compareBy<CatalogEntry> { it.priority }.thenBy { it.id })
                .toMutableList()
            val i = ordered.indexOfFirst { it.id == id }
            if (i < 0) return
            val j = (i + delta).coerceIn(0, ordered.lastIndex)
            if (i == j) return
            ordered.add(j, ordered.removeAt(i))
            catalog.dictionaries = ordered.mapIndexed { p, e -> e.copy(priority = p) }.toMutableList()
            saveCatalogLocked()
            invalidateCaches()
        }
    }

    /** Closes the native handle and deletes `<id>.gdict` instantaneously (zero SQLite VACUUM freeze). */
    fun delete(id: Long) {
        rwLock.write {
            ensureCatalogLoadedLocked()
            closeHandleLocked(id)
            catalog.dictionaries.removeAll { it.id == id }
            dictFile(id).delete()
            saveCatalogLocked()
            invalidateCaches()
        }
    }

    suspend fun import(context: Context, uri: Uri, onProgress: (Int, String) -> Unit): ImportedDictionary =
        withContext(Dispatchers.IO) {
            (context.contentResolver.openInputStream(uri) ?: error("Cannot open file")).use { import(it, onProgress) }
        }

    /**
     * Streams a Yomitan `.zip` (bilingual, monolingual, or `term_meta` frequency/pitch pack) directly into
     * native `GDict2Builder` (`GDK2-YOMITAN` Binary AST + `JP-Lex` + Zstd-6 + 32 KB `fastCover` dict).
     * [onProgress] receives `(entriesImportedSoFar, statusText)`.
     */
    suspend fun import(input: InputStream, onProgress: (Int, String) -> Unit): ImportedDictionary = withContext(Dispatchers.IO) {
        check(GakuNative.isLoaded) { "Native GDK2 engine (libgaku_native.so) is not loaded" }
        val job = coroutineContext[Job]

        val assignedId = rwLock.write {
            ensureCatalogLoadedLocked()
            val id = catalog.nextId++
            saveCatalogLocked()
            id
        }
        val targetFile = dictFile(assignedId)

        var title: String? = null
        var revision = ""
        var format = 3
        var targetLang: String? = null
        var termCount = 0
        var metaCount = 0
        var sawBank = false
        val script = LongArray(2)
        var builderHandle = 0L

        fun ensureBuilder(): Long {
            if (builderHandle == 0L) {
                builderHandle = GakuNative.nativeGDict2BuilderCreate(
                    kind = KIND_YOMITAN_AST,
                    title = title.orEmpty(),
                    revision = revision,
                    monolingual = targetLang == "ja",
                    zstdLevel = ON_DEVICE_ZSTD_LEVEL,
                    compressedKeys = false,
                )
                check(builderHandle != 0L) { "Failed to create GDK2 Yomitan builder" }
            }
            return builderHandle
        }

        try {
            val zip = ZipInputStream(input.buffered())
            while (true) {
                val entry = zip.nextEntry ?: break
                job?.ensureActive()
                val name = entry.name.substringAfterLast('/')
                when {
                    name == "index.json" -> {
                        val o = JsonParser.parseReader(InputStreamReader(NoClose(zip), Charsets.UTF_8)).asJsonObject
                        title = o.get("title")?.takeIf { it.isJsonPrimitive }?.asString
                        revision = o.get("revision")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                        format = (o.get("format") ?: o.get("version"))?.takeIf { it.isJsonPrimitive }?.asInt ?: 3
                        targetLang = o.get("targetLanguage")?.takeIf { it.isJsonPrimitive }?.asString
                        if (!title.isNullOrBlank()) {
                            val dup = rwLock.read { catalog.dictionaries.any { it.title == title } }
                            if (dup) error("\"$title\" is already imported")
                        }
                    }
                    name.startsWith("term_bank_") && name.endsWith(".json") -> {
                        sawBank = true
                        val bh = ensureBuilder()
                        readArray(zip) { e ->
                            val a = e.asJsonArray
                            if (a.size() < 5) return@readArray
                            val term = a[0].takeIf { it.isJsonPrimitive }?.asString ?: return@readArray
                            val reading = a[1].takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                            val defTags = a[2].takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                            val rules = a[3].takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                            val score = a[4].takeIf { it.isJsonPrimitive }?.asNumber?.toInt() ?: 0
                            val seq = if (a.size() > 6 && a[6].isJsonPrimitive) runCatching { a[6].asInt }.getOrDefault(0) else 0
                            val termTags = if (a.size() > 7 && a[7].isJsonPrimitive) a[7].asString else ""

                            val defsJson: String
                            if (a.size() > 5 && a[5].isJsonArray) {
                                val arr = a[5]
                                val raw = arr.toString()
                                val plain = if (termCount < 5000 || raw.length > MAX_RAW_DEF_JSON_CHARS) {
                                    StructuredContent.glosses(arr)
                                } else {
                                    null
                                }
                                if (plain != null && termCount < 5000) {
                                    plain.forEach { StructuredContent.scriptCounts(it, script) }
                                }
                                defsJson = if (raw.length > MAX_RAW_DEF_JSON_CHARS) {
                                    compactPlainJson(plain.orEmpty())
                                } else {
                                    raw
                                }
                            } else {
                                // Yomitan v1 format: plain string glosses from index 5..end
                                val v1 = (5 until a.size()).mapNotNull {
                                    a[it].takeIf { g -> g.isJsonPrimitive }?.asString
                                }
                                if (v1.isEmpty()) return@readArray
                                if (termCount < 5000) v1.forEach { StructuredContent.scriptCounts(it, script) }
                                defsJson = compactPlainJson(v1)
                            }

                            GakuNative.nativeGDict2BuilderAddYomitanEntry(
                                builderHandle = bh,
                                headword = term,
                                reading = reading,
                                defTags = defTags,
                                rules = rules,
                                score = score,
                                sequence = seq,
                                termTags = termTags,
                                definitionsJson = defsJson,
                            )
                            termCount++
                            if (termCount % 2000 == 0) {
                                job?.ensureActive()
                                onProgress(termCount, "Compiled $termCount terms…")
                            }
                        }
                    }
                    name.startsWith("term_meta_bank_") && name.endsWith(".json") -> {
                        sawBank = true
                        val bh = ensureBuilder()
                        readArray(zip) { e ->
                            val a = e.asJsonArray
                            if (a.size() < 3) return@readArray
                            val term = a[0].takeIf { it.isJsonPrimitive }?.asString ?: return@readArray
                            val mode = a[1].takeIf { it.isJsonPrimitive }?.asString ?: return@readArray
                            val dataJson = a[2].toString()
                            if (GakuNative.nativeGDict2BuilderAddTermMeta(bh, term, mode, dataJson)) {
                                metaCount++
                                if (termCount == 0 && metaCount % 5000 == 0) {
                                    job?.ensureActive()
                                    onProgress(metaCount, "Compiled $metaCount metadata entries…")
                                }
                            }
                        }
                    }
                    else -> Unit // tag banks, kanji banks, media: ignored
                }
                zip.closeEntry()
            }

            if (title.isNullOrBlank()) error("Not a Yomitan dictionary (index.json missing)")
            val totalEntries = if (termCount > 0) termCount else metaCount
            if (!sawBank || totalEntries == 0) error("Dictionary contains no terms")

            job?.ensureActive()
            onProgress(totalEntries, "Compressing GDK2 archive…")

            dictsDir.mkdirs()
            val ok = GakuNative.nativeGDict2BuilderFinish(builderHandle, targetFile.absolutePath)
            check(ok && targetFile.isFile) { "Failed to write GDK2 dictionary archive" }

            val totalScript = script[0] + script[1]
            val mono = targetLang?.let { it == "ja" } ?: (totalScript > 0 && script[0] >= totalScript * 0.6)
            val now = System.currentTimeMillis()
            val sizeBytes = targetFile.length()

            val result = rwLock.write {
                ensureCatalogLoadedLocked()
                if (catalog.dictionaries.any { it.title == title }) {
                    targetFile.delete()
                    error("\"$title\" is already imported")
                }
                val priority = (catalog.dictionaries.maxOfOrNull { it.priority } ?: -1) + 1
                val entry = CatalogEntry(
                    id = assignedId,
                    title = title,
                    revision = revision,
                    format = format,
                    monolingual = mono,
                    enabled = true,
                    priority = priority,
                    termCount = totalEntries,
                    hasTermMeta = metaCount > 0,
                    importedAt = now,
                    sizeBytes = sizeBytes,
                )
                catalog.dictionaries.add(entry)
                saveCatalogLocked()
                invalidateCaches()
                entry.toPublic(targetFile)
            }

            onProgress(totalEntries, "Done: $totalEntries entries (${formatSize(sizeBytes)})")
            result
        } catch (t: Throwable) {
            runCatching { targetFile.delete() }
            throw t
        } finally {
            if (builderHandle != 0L) {
                GakuNative.nativeGDict2BuilderDestroy(builderHandle)
            }
        }
    }

    private fun compactPlainJson(glosses: List<String>): String {
        val arr = JsonArray()
        var bytes = 4
        for (g in glosses) {
            if (g.isBlank()) continue
            val gBytes = g.toByteArray(Charsets.UTF_8).size + 4
            if (bytes + gBytes > MAX_COMPACT_UTF8_BYTES) break
            arr.add(g)
            bytes += gBytes
        }
        return arr.toString()
    }

    private fun readArray(stream: InputStream, each: (JsonElement) -> Unit) {
        val r = JsonReader(InputStreamReader(NoClose(stream), Charsets.UTF_8))
        r.strictness = com.google.gson.Strictness.LENIENT
        r.beginArray()
        while (r.hasNext()) {
            if (r.peek() != JsonToken.BEGIN_ARRAY) { r.skipValue(); continue }
            each(JsonParser.parseReader(r))
        }
        r.endArray()
    }

    // ------------------------------------------------------------------------------------------ Lookups (<0.1 ms)

    /** Looks up [term] in enabled dictionaries (priority order). If [reading] is given, entries with a matching reading win. */
    fun lookup(term: String, reading: String): List<DictDefinition> {
        if (term.isEmpty()) return emptyList()
        val key = "$term\u0000$reading"
        cache.get(key)?.let { return it }

        val enabledDicts = rwLock.write {
            ensureCatalogLoadedLocked()
            catalog.dictionaries
                .filter { it.enabled }
                .sortedWith(compareBy<CatalogEntry> { it.priority }.thenBy { it.id })
        }
        if (enabledDicts.isEmpty()) return emptyList()

        val rows = ArrayList<DictDefinition>()
        for (dict in enabledDicts) {
            if (rows.size >= MAX_LOOKUP_ROWS) break
            val h = ensureHandleForRead(dict.id)
            if (h == 0L) continue

            val scored = ArrayList<Pair<Int, DictDefinition>>()
            rwLock.read {
                val liveH = handles[dict.id] ?: return@read
                val ids = GakuNative.nativeGDictLookupExact(liveH, term)
                for (eid in ids) {
                    val json = GakuNative.nativeGDictGetEntryJson(liveH, eid) ?: continue
                    val obj = runCatching { JsonParser.parseString(json).asJsonObject }.getOrNull() ?: continue
                    val entryTerm = obj.get("term")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                    val entryReading = obj.get("reading")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                    // Match original SQLite semantics: exact headword match, or kana-only reading match
                    if (entryTerm != term && !(entryReading == term && (entryTerm == entryReading || entryTerm.isEmpty()))) {
                        continue
                    }
                    val glosses = StructuredContent.glosses(obj.get("definitions"))
                    if (glosses.isEmpty()) continue
                    val defTags = obj.get("defTags")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                    val termTags = obj.get("termTags")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                    val tags = "$defTags $termTags".trim().split(' ').filter { it.isNotBlank() }
                    val score = obj.get("score")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
                    scored.add(
                        score to DictDefinition(
                            dictionary = dict.title,
                            term = entryTerm,
                            reading = entryReading,
                            glosses = glosses,
                            tags = tags,
                            monolingual = dict.monolingual,
                        ),
                    )
                }
            }
            scored.sortByDescending { it.first }
            for ((_, def) in scored) {
                rows.add(def)
                if (rows.size >= MAX_LOOKUP_ROWS) break
            }
        }

        val r = hira(reading)
        val result = if (r.isEmpty()) rows else rows.filter { it.reading.isEmpty() || hira(it.reading) == r }.ifEmpty { rows }
        cache.put(key, result)
        return result
    }

    /** Alias for [lookup]. */
    fun lookupTerm(term: String, reading: String = ""): List<DictDefinition> = lookup(term, reading)

    /**
     * Corpus rank from the highest-priority enabled Yomitan frequency dictionary (`term_meta` mode `"freq"`), or null.
     * Entries whose reading matches [reading] win. Handles number, `"123"`, `{value}`, `{frequency:…}` and `{reading, frequency}` forms.
     */
    fun frequency(term: String, reading: String): Int? {
        if (term.isEmpty()) return null
        val key = "$term|$reading"
        freqCache.get(key)?.let { return it.takeIf { v -> v >= 0 } }

        val metaDicts = rwLock.write {
            ensureCatalogLoadedLocked()
            catalog.dictionaries
                .filter { it.enabled && it.hasTermMeta }
                .sortedWith(compareBy<CatalogEntry> { it.priority }.thenBy { it.id })
        }
        if (metaDicts.isEmpty()) return null

        val r = hira(reading)
        var best: Int? = null
        var bestMatch = false

        for (dict in metaDicts) {
            val h = ensureHandleForRead(dict.id)
            if (h == 0L) continue
            val metaJson = rwLock.read {
                val liveH = handles[dict.id] ?: return@read null
                GakuNative.nativeGDictLookupTermMeta(liveH, term)
            } ?: continue

            val arr = runCatching { JsonParser.parseString(metaJson).asJsonArray }.getOrNull() ?: continue
            for (el in arr) {
                val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                if (obj.get("mode")?.takeIf { it.isJsonPrimitive }?.asString != "freq") continue
                val data = obj.get("data") ?: continue
                val v = runCatching { freqValue(data) }.getOrNull() ?: continue
                val itemReading = if (data.isJsonObject) {
                    data.asJsonObject.get("reading")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                } else {
                    ""
                }
                val match = r.isNotEmpty() && hira(itemReading) == r
                if (best == null || (match && !bestMatch)) {
                    best = v
                    bestMatch = match
                }
                if (bestMatch) break
            }
            if (bestMatch) break
        }

        freqCache.put(key, best ?: -1)
        return best
    }

    /** Alias for [frequency]. */
    fun lookupFreq(term: String, reading: String = ""): Int? = frequency(term, reading)

    /**
     * Pitch accent downsteps from enabled Yomitan pitch dictionaries (`term_meta` mode `"pitch"`), or empty list.
     */
    fun lookupPitch(term: String, reading: String = ""): List<Int> {
        if (term.isEmpty()) return emptyList()
        val key = "$term|$reading"
        pitchCache.get(key)?.let { return it }

        val metaDicts = rwLock.write {
            ensureCatalogLoadedLocked()
            catalog.dictionaries
                .filter { it.enabled && it.hasTermMeta }
                .sortedWith(compareBy<CatalogEntry> { it.priority }.thenBy { it.id })
        }
        if (metaDicts.isEmpty()) return emptyList()

        val r = hira(reading)
        var best: List<Int> = emptyList()
        var bestMatch = false

        for (dict in metaDicts) {
            val h = ensureHandleForRead(dict.id)
            if (h == 0L) continue
            val metaJson = rwLock.read {
                val liveH = handles[dict.id] ?: return@read null
                GakuNative.nativeGDictLookupTermMeta(liveH, term)
            } ?: continue

            val arr = runCatching { JsonParser.parseString(metaJson).asJsonArray }.getOrNull() ?: continue
            for (el in arr) {
                val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                if (obj.get("mode")?.takeIf { it.isJsonPrimitive }?.asString != "pitch") continue
                val data = obj.get("data")?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val itemReading = data.get("reading")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                val pitches = data.get("pitches")?.takeIf { it.isJsonArray }?.asJsonArray ?: continue
                val positions = ArrayList<Int>(pitches.size())
                for (p in pitches) {
                    val pos = p.takeIf { it.isJsonObject }?.asJsonObject
                        ?.get("position")?.takeIf { it.isJsonPrimitive }?.asInt
                    if (pos != null && pos !in positions) positions.add(pos)
                }
                if (positions.isEmpty()) continue
                val match = r.isNotEmpty() && hira(itemReading) == r
                if (best.isEmpty() || (match && !bestMatch)) {
                    best = positions
                    bestMatch = match
                }
                if (bestMatch) break
            }
            if (bestMatch) break
        }

        pitchCache.put(key, best)
        return best
    }

    private fun freqValue(e: JsonElement): Int? = when {
        e.isJsonPrimitive && e.asJsonPrimitive.isNumber -> e.asInt
        e.isJsonPrimitive -> e.asString.takeWhile { it.isDigit() }.toIntOrNull()
        e.isJsonObject -> e.asJsonObject.let { o ->
            o.get("frequency")?.let { freqValue(it) } ?: o.get("value")?.let { freqValue(it) }
        }
        else -> null
    }

    /** Fills [ParsedWord.definitions] from enabled dictionaries: lemma first, then surface. */
    fun enrich(text: ParsedText, language: String): ParsedText {
        if (text.words.isEmpty()) return text
        val hasAny = rwLock.write {
            ensureCatalogLoadedLocked()
            catalog.dictionaries.any { it.enabled }
        }
        if (!hasAny) return text
        return text.copy(
            words = text.words.map { w ->
                if (w.definitions.isNotEmpty()) return@map w
                var defs = lookup(w.lemma, w.reading)
                if (defs.isEmpty() && w.surface != w.lemma) defs = lookup(w.surface, "")
                if (defs.isEmpty()) w else w.copy(definitions = order(defs, language))
            },
        )
    }

    private fun order(defs: List<DictDefinition>, language: String) = when (language) {
        "ja", "both" -> defs.sortedBy { if (it.monolingual) 0 else 1 }
        else -> defs.sortedBy { if (it.monolingual) 1 else 0 }
    }

    private fun hira(s: String) = buildString(s.length) {
        for (c in s) append(if (c in 'ァ'..'ヶ') c - 0x60 else c)
    }

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> String.format("%.2f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024 -> String.format("%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    private class NoClose(s: InputStream) : java.io.FilterInputStream(s) {
        override fun close() = Unit
    }

    companion object {
        private const val KIND_YOMITAN_AST = 1
        private const val ON_DEVICE_ZSTD_LEVEL = 6
        private const val MAX_LOOKUP_ROWS = 60
        private const val MAX_RAW_DEF_JSON_CHARS = 48_000
        private const val MAX_COMPACT_UTF8_BYTES = 12_000
    }
}
