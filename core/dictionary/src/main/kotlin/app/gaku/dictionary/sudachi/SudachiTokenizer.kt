package app.gaku.dictionary.sudachi

import android.content.Context
import android.util.Log
import com.google.gson.JsonParser
import java.io.File
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/** One Sudachi word unit (after merging): offsets are UTF-16 indices into the tokenized text. */
data class SudachiToken(
    val surface: String,
    val begin: Int,
    val end: Int,
    /** Dictionary form of the head (食べさせられなかった → 食べる), or the fixed expression for merged special cases. */
    val lemma: String,
    /** Katakana reading of [lemma] (best effort). */
    val lemmaReading: String,
    /** Katakana reading of [surface]. */
    val reading: String,
    val normalized: String,
    val pos: List<String>,
    /** Raw Sudachi surfaces merged into this token. */
    val parts: List<String>,
    /** "" (single morpheme), "infl", "suru" or "expr". */
    val merge: String,
    val oov: Boolean,
) {
    val pos0 get() = pos.firstOrNull().orEmpty()
}

/**
 * On-device Sudachi (sudachi.rs over JNI) with the downloadable SudachiDict "small" system dictionary.
 *
 * Thread-safe: tokenization runs under a read lock, (re)loading and closing under the write lock. Loading is lazy and
 * meant to happen off the main thread ([warmUp] / first [tokenize]). Every failure (missing .so for this ABI, missing or
 * corrupt dictionary) degrades to "not available" so callers fall back to the built-in parser.
 */
class SudachiTokenizer(private val context: Context) {

    val installer = SudachiDictInstaller(context)
    private val lock = ReentrantReadWriteLock()
    private var handle = 0L
    @Volatile var lastError: String? = null
        private set
    @Volatile var loadTimeMs: Long = -1
        private set

    /** The native library is present for this device's ABI. */
    val libraryAvailable: Boolean get() = SudachiNative.loadError == null

    /** Library present and the dictionary downloaded (it may still be unloaded). */
    val isInstalled: Boolean get() = libraryAvailable && installer.isInstalled

    val isLoaded: Boolean get() = lock.read { handle != 0L }

    /** Loads the dictionary if installed; safe to call repeatedly from any background thread. */
    fun warmUp(): Boolean = ensureLoaded()

    private fun ensureLoaded(): Boolean {
        if (lock.read { handle != 0L }) return true
        if (!libraryAvailable) { lastError = "native library unavailable: ${SudachiNative.loadError}"; return false }
        if (!installer.isInstalled) return false
        return lock.write {
            if (handle != 0L) return@write true
            try {
                val t0 = System.currentTimeMillis()
                val res = prepareResources()
                handle = SudachiNative.open(File(res, "sudachi.json").path, res.path, installer.dicFile.path)
                loadTimeMs = System.currentTimeMillis() - t0
                lastError = null
                true
            } catch (t: Throwable) {
                lastError = "load failed: ${t.message}"
                Log.w(TAG, "Sudachi load failed", t)
                false
            }
        }
    }

    /**
     * Copies char.def/unk.def/rewrite.def from assets and writes sudachi.json pointing at the downloaded dictionary.
     * Rewritten every load so an app update's resources and the current dictionary path always apply.
     */
    private fun prepareResources(): File {
        val dir = File(context.filesDir, "sudachi/res").apply { mkdirs() }
        for (name in listOf("char.def", "unk.def", "rewrite.def")) {
            context.assets.open("sudachi/$name").use { i -> File(dir, name).outputStream().use { o -> i.copyTo(o) } }
        }
        val cfg = context.assets.open("sudachi/sudachi.json").bufferedReader().use { JsonParser.parseReader(it).asJsonObject }
        cfg.addProperty("systemDict", installer.dicFile.absolutePath)
        File(dir, "sudachi.json").writeText(cfg.toString())
        return dir
    }

    /** Merged (Jiten-style) word units, or null when Sudachi is unavailable or failed. */
    fun tokenize(text: String, mode: Char = 'B', merged: Boolean = true): List<SudachiToken>? {
        if (text.isEmpty()) return emptyList()
        if (!ensureLoaded()) return null
        val raw = try {
            lock.read { if (handle == 0L) null else SudachiNative.tokenize(handle, text, mode.code, merged) }
        } catch (t: Throwable) {
            lastError = "tokenize failed: ${t.message}"; Log.w(TAG, "Sudachi tokenize failed", t); null
        } ?: return null
        return decode(raw)
    }

    /** Unloads the dictionary (before removing it, or to free memory). */
    fun close() = lock.write {
        if (handle != 0L) { runCatching { SudachiNative.close(handle) }; handle = 0L }
    }

    /** Unloads and deletes the downloaded dictionary. */
    fun uninstall() { close(); installer.remove() }

    companion object {
        private const val TAG = "SudachiTokenizer"
        private const val REC = '\u001E'
        private const val FLD = '\u001F'

        internal fun decode(raw: String): List<SudachiToken> {
            if (raw.isEmpty()) return emptyList()
            return raw.split(REC).mapNotNull { rec ->
                val f = rec.split(FLD)
                if (f.size < 11) return@mapNotNull null
                SudachiToken(
                    surface = f[0], begin = f[1].toIntOrNull() ?: return@mapNotNull null, end = f[2].toIntOrNull() ?: return@mapNotNull null,
                    lemma = f[3], lemmaReading = f[4], reading = f[5], normalized = f[6],
                    pos = f[7].split(','), parts = f[8].split('|'), merge = f[9], oov = f[10] == "1",
                )
            }
        }
    }
}
