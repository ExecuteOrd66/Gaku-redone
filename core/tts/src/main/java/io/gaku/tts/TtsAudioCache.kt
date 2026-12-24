package io.gaku.tts

import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Bounded disk LRU cache for synthesized TTS audio under `<cacheDir>/tts_cache/`.
 *
 * Keyed by `SHA-256(backend|voiceOrModel|rate|pitch|normalizedText)` so replays and Anki exports
 * incur zero duplicate cloud TTS billing.
 */
class TtsAudioCache(
    cacheRootDir: File,
    val maxBytes: Long = DEFAULT_MAX_BYTES,
    val maxFiles: Int = DEFAULT_MAX_FILES,
) {
    val cacheDir: File = File(cacheRootDir, CACHE_SUBDIR)

    private val lock = Any()
    private val accessCounter = AtomicLong(0L)
    private val accessOrder = LinkedHashMap<String, Long>(64, 0.75f, true)

    data class CacheStats(
        val fileCount: Int,
        val totalBytes: Long,
    )

    init {
        require(maxBytes > 0L) { "maxBytes must be positive" }
        require(maxFiles > 0) { "maxFiles must be positive" }
        cacheDir.mkdirs()
        hydrateExistingOrder()
    }

    /**
     * Looks up a cached audio file for [cacheKey] and updates its LRU recency on hit.
     */
    fun get(cacheKey: String): File? = synchronized(lock) {
        val file = findFileLocked(cacheKey) ?: return null
        if (!file.isFile || file.length() <= 0L) {
            file.delete()
            accessOrder.remove(file.name)
            return null
        }
        touchLocked(file)
        file
    }

    /**
     * Atomically writes [audioBytes] under [cacheKey] with file extension [extension] (e.g. `"wav"`, `"ogg"`, `"mp3"`),
     * then enforces [maxBytes] and [maxFiles] LRU eviction.
     */
    fun put(cacheKey: String, audioBytes: ByteArray, extension: String): File = synchronized(lock) {
        require(audioBytes.isNotEmpty()) { "audioBytes must not be empty" }
        cacheDir.mkdirs()
        val ext = sanitizeExtension(extension)
        removeExistingForKeyLocked(cacheKey)

        val target = File(cacheDir, "$cacheKey.$ext")
        val tmp = File(cacheDir, "$cacheKey.$ext.tmp.${System.nanoTime()}")
        try {
            tmp.writeBytes(audioBytes)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }

        touchLocked(target)
        evictIfNeededLocked(protectFileName = target.name)
        target
    }

    /**
     * Moves or copies an already-synthesized [sourceFile] into the cache under [cacheKey].
     */
    fun putFile(cacheKey: String, sourceFile: File, extension: String): File = synchronized(lock) {
        require(sourceFile.isFile && sourceFile.length() > 0L) { "sourceFile must exist and be non-empty" }
        cacheDir.mkdirs()
        val ext = sanitizeExtension(extension)
        removeExistingForKeyLocked(cacheKey)

        val target = File(cacheDir, "$cacheKey.$ext")
        val tmp = File(cacheDir, "$cacheKey.$ext.tmp.${System.nanoTime()}")
        try {
            sourceFile.copyTo(tmp, overwrite = true)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }

        touchLocked(target)
        evictIfNeededLocked(protectFileName = target.name)
        target
    }

    fun remove(cacheKey: String): Boolean = synchronized(lock) {
        removeExistingForKeyLocked(cacheKey)
    }

    fun clear() = synchronized(lock) {
        cacheDir.listFiles()?.forEach { file ->
            if (file.isFile) file.delete()
        }
        accessOrder.clear()
    }

    fun stats(): CacheStats = synchronized(lock) {
        val files = listDataFilesLocked()
        CacheStats(
            fileCount = files.size,
            totalBytes = files.sumOf { it.length() },
        )
    }

    private fun hydrateExistingOrder() = synchronized(lock) {
        val files = listDataFilesLocked().sortedBy { it.lastModified() }
        for (file in files) {
            accessOrder[file.name] = accessCounter.incrementAndGet()
        }
        evictIfNeededLocked(protectFileName = null)
    }

    private fun findFileLocked(cacheKey: String): File? {
        for (ext in KNOWN_EXTENSIONS) {
            val candidate = File(cacheDir, "$cacheKey.$ext")
            if (candidate.isFile) return candidate
        }
        return cacheDir.listFiles()?.firstOrNull { file ->
            file.isFile && !file.name.contains(".tmp.") && file.name.startsWith("$cacheKey.")
        }
    }

    private fun removeExistingForKeyLocked(cacheKey: String): Boolean {
        var removed = false
        cacheDir.listFiles()?.forEach { file ->
            if (file.isFile && !file.name.contains(".tmp.") && file.name.startsWith("$cacheKey.")) {
                if (file.delete()) removed = true
                accessOrder.remove(file.name)
            }
        }
        return removed
    }

    private fun touchLocked(file: File) {
        val now = System.currentTimeMillis()
        file.setLastModified(now)
        accessOrder[file.name] = accessCounter.incrementAndGet()
    }

    private fun listDataFilesLocked(): List<File> =
        cacheDir.listFiles()
            ?.filter { it.isFile && !it.name.contains(".tmp.") }
            ?: emptyList()

    private fun evictIfNeededLocked(protectFileName: String?) {
        val files = listDataFilesLocked()
        var totalBytes = files.sumOf { it.length() }
        var count = files.size
        if (totalBytes <= maxBytes && count <= maxFiles) return

        // Sort oldest-accessed first using in-memory monotonic sequence, falling back to mtime.
        val sorted = files.sortedWith(
            compareBy<File>(
                { accessOrder[it.name] ?: Long.MIN_VALUE },
                { it.lastModified() },
                { it.name },
            ),
        )
        for (file in sorted) {
            if (totalBytes <= maxBytes && count <= maxFiles) break
            if (file.name == protectFileName && count <= 1) continue
            val size = file.length()
            if (file.delete()) {
                totalBytes -= size
                count -= 1
                accessOrder.remove(file.name)
            }
        }
    }

    private fun sanitizeExtension(extension: String): String {
        val clean = extension.trim().lowercase(Locale.US).removePrefix(".")
        return clean.filter { it in 'a'..'z' || it in '0'..'9' }.ifEmpty { "bin" }
    }

    companion object {
        const val CACHE_SUBDIR = "tts_cache"
        const val DEFAULT_MAX_BYTES = 50L * 1024L * 1024L // 50 MB
        const val DEFAULT_MAX_FILES = 500
        private val KNOWN_EXTENSIONS = listOf("wav", "ogg", "mp3", "bin")
        private val WHITESPACE_REGEX = Regex("[\\s\\u3000]+")

        /**
         * Normalizes Japanese/general OCR text for cache-key deduplication.
         */
        fun normalizeText(text: String): String =
            text.trim().replace(WHITESPACE_REGEX, " ")

        /**
         * Computes deterministic `SHA-256(backend|voiceOrModel|rate|pitch|normalizedText)` hex key.
         */
        fun computeKey(
            backend: TtsBackend,
            voiceOrModel: String,
            rate: Float,
            pitch: Float,
            text: String,
        ): String {
            val normalized = normalizeText(text)
            val rateStr = String.format(Locale.US, "%.2f", rate)
            val pitchStr = String.format(Locale.US, "%.2f", pitch)
            val payload = "${backend.name}|$voiceOrModel|$rateStr|$pitchStr|$normalized"
            return sha256Hex(payload)
        }

        internal fun sha256Hex(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(input.toByteArray(Charsets.UTF_8))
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
}
