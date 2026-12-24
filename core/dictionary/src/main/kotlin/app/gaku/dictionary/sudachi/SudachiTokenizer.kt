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
 * On-device Sudachi (sudachi.rs over JNI) backed by:
 *  1. Optional user-downloaded full `system_small.dic` ([SudachiDictInstaller]) when installed, or
 *  2. Bundled compact `GSD1` dictionary (`assets/sudachi/system_compact.gsd`) opened directly from the APK via
 *     `AssetManager.openFd` -> `SudachiNative.openFd` (0 ms extraction, 0 bytes copied to disk!).
 *
 * Thread-safe: tokenization runs under a read lock, (re)loading and closing under the write lock. Loading is lazy and
 * meant to happen off the main thread ([warmUp] / first [tokenize]). Every failure (missing .so for this ABI, missing or
 * corrupt dictionary) degrades to "not available" so callers fall back to the built-in parser.
 */
class SudachiTokenizer private constructor(
    private val context: Context?,
    private val standaloneDicFile: File?,
) {

    constructor(context: Context) : this(context.applicationContext, null)

    val installer: SudachiDictInstaller by lazy {
        SudachiDictInstaller(checkNotNull(context) { "SudachiDictInstaller requires an Android Context" })
    }
    private val lock = ReentrantReadWriteLock()
    private var handle = 0L
    @Volatile var lastError: String? = null
        private set
    @Volatile var loadTimeMs: Long = -1
        private set
    @Volatile var activeSource: String = "none"
        private set

    /** The native library is present for this device's ABI. */
    val libraryAvailable: Boolean get() = SudachiNative.loadError == null

    /** True when the bundled compact `system_compact.gsd` asset is packaged in this APK. */
    val hasBundledCompactDict: Boolean by lazy {
        val ctx = context ?: return@lazy false
        runCatching { ctx.assets.list("sudachi")?.contains(BUNDLED_COMPACT_NAME) == true }.getOrDefault(false)
    }

    /** True when the optional full downloadable `system_small.dic` is installed. */
    val hasFullDict: Boolean get() = context != null && installer.isInstalled

    /** Library present and either full downloaded dict, bundled compact dict, or standalone file is available. */
    val isInstalled: Boolean
        get() = libraryAvailable && (
            (standaloneDicFile?.isFile == true) ||
                hasFullDict ||
                hasBundledCompactDict
            )

    val isLoaded: Boolean get() = lock.read { handle != 0L }

    /** Loads the dictionary if available; safe to call repeatedly from any background thread. */
    fun warmUp(): Boolean = ensureLoaded()

    private fun ensureLoaded(): Boolean {
        if (lock.read { handle != 0L }) return true
        if (!libraryAvailable) { lastError = "native library unavailable: ${SudachiNative.loadError}"; return false }
        if (!isInstalled) return false
        return lock.write {
            if (handle != 0L) return@write true
            try {
                val t0 = System.currentTimeMillis()
                val (opened, source) = openBestDictionary()
                handle = opened
                activeSource = source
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

    private fun openBestDictionary(): Pair<Long, String> {
        // 0. Standalone file mode (JVM unit tests / CLI tools)
        if (standaloneDicFile != null) {
            return SudachiNative.open(null, null, standaloneDicFile.absolutePath) to "file:${standaloneDicFile.name}"
        }
        val ctx = checkNotNull(context)
        val inst = checkNotNull(installer)

        // 1. Prefer user-downloaded full system_small.dic when installed
        if (inst.isInstalled) {
            val res = prepareResources(ctx, inst.dicFile)
            val h = SudachiNative.open(File(res, "sudachi.json").path, res.path, inst.dicFile.path)
            return h to "full"
        }

        // 2. Default zero-download, zero-extraction bundled compact GSD1 directly from APK via mmap(fd)
        val fastHandle = runCatching {
            ctx.assets.openFd(BUNDLED_COMPACT_ASSET).use { afd ->
                SudachiNative.openFd(
                    null,
                    null,
                    afd.parcelFileDescriptor.fd,
                    afd.startOffset,
                    afd.length,
                )
            }
        }.getOrNull()
        if (fastHandle != null && fastHandle != 0L) {
            return fastHandle to "compact-mmap"
        }

        // 3. Graceful fallback when asset is compressed (e.g. instrumentation/test APK without noCompress)
        val fallbackFile = File(ctx.noBackupFilesDir, "sudachi/$BUNDLED_COMPACT_NAME")
        val stampFile = File(ctx.noBackupFilesDir, "sudachi/$BUNDLED_COMPACT_NAME.stamp")
        val stamp = app.gaku.dictionary.AssetStamp.of(ctx)
        if (!fallbackFile.isFile || runCatching { stampFile.readText() }.getOrNull() != stamp) {
            fallbackFile.parentFile?.mkdirs()
            val tmp = File(fallbackFile.path + ".tmp")
            ctx.assets.open(BUNDLED_COMPACT_ASSET).use { i ->
                tmp.outputStream().use { o -> i.copyTo(o, 1 shl 16) }
            }
            fallbackFile.delete()
            check(tmp.renameTo(fallbackFile)) { "could not unpack $BUNDLED_COMPACT_NAME" }
            stampFile.writeText(stamp)
        }
        return SudachiNative.open(null, null, fallbackFile.absolutePath) to "compact-file"
    }

    /**
     * Copies char.def/unk.def/rewrite.def from assets and writes sudachi.json pointing at the downloaded dictionary.
     * Rewritten every load so an app update's resources and the current dictionary path always apply.
     */
    private fun prepareResources(ctx: Context, dicFile: File): File {
        val dir = File(ctx.filesDir, "sudachi/res").apply { mkdirs() }
        for (name in listOf("char.def", "unk.def", "rewrite.def")) {
            ctx.assets.open("sudachi/$name").use { i -> File(dir, name).outputStream().use { o -> i.copyTo(o) } }
        }
        val cfg = ctx.assets.open("sudachi/sudachi.json").bufferedReader().use { JsonParser.parseReader(it).asJsonObject }
        cfg.addProperty("systemDict", dicFile.absolutePath)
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

    /** Unloads the dictionary (before removing/switching it, or to free memory). */
    fun close() = lock.write {
        if (handle != 0L) { runCatching { SudachiNative.close(handle) }; handle = 0L; activeSource = "none" }
    }

    /** Unloads and deletes the optional downloaded full dictionary (falls back cleanly to bundled compact dict). */
    fun uninstall() { close(); if (context != null) installer.remove() }

    companion object {
        private const val TAG = "SudachiTokenizer"
        const val BUNDLED_COMPACT_NAME = "system_compact.gsd"
        const val BUNDLED_COMPACT_ASSET = "sudachi/$BUNDLED_COMPACT_NAME"
        private const val REC = '\u001E'
        private const val FLD = '\u001F'

        /** Opens a standalone `.gsd` or `.dic` file directly (for JVM unit tests and host tooling). */
        fun openFile(dicFile: File): SudachiTokenizer = SudachiTokenizer(null, dicFile)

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
