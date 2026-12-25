package app.gaku

import android.app.Application
import app.gaku.capture.RescanTelemetrySnapshot
import app.gaku.dictionary.Dictionary
import app.gaku.dictionary.UserDb
import app.gaku.engine.ImmersionTracker
import app.gaku.engine.OcrEngine
import app.gaku.model.OcrResult
import app.gaku.model.ParsedText
import app.gaku.ocr.OcrModelTierManager
import app.gaku.srs.JitenParser
import app.gaku.srs.JpdbParser
import app.gaku.srs.LocalParser
import app.gaku.srs.ReviewService
import app.gaku.srs.SentenceParser
import io.gaku.ai.HeliumExplainClient
import io.gaku.ai.RecentLinesRingBuffer
import io.gaku.ai.SqliteExplainCache
import io.gaku.tts.LocalSystemTtsProvider
import io.gaku.tts.SecretStore
import io.gaku.tts.TtsAudioCache
import io.gaku.tts.TtsCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

data class StorageBreakdown(
    val ocrBundledBytes: Long,
    val ocrOnDiskBytes: Long,
    val bundledDictBytes: Long,
    val importedDictBytes: Long,
    val sudachiBytes: Long,
    val ttsCacheBytes: Long,
    val ttsCacheFiles: Int,
    val heliumCacheBytes: Long,
    val heliumCacheEntries: Int,
) {
    val totalOnDiskBytes: Long
        get() = ocrOnDiskBytes + bundledDictBytes + importedDictBytes + sudachiBytes + ttsCacheBytes + heliumCacheBytes
}

/** Application + manual dependency graph. */
class GakuApp : Application() {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val settings by lazy { Settings(this) }
    val sudachi by lazy { app.gaku.dictionary.sudachi.SudachiTokenizer(this) }
    val dictionary by lazy {
        Dictionary(this).also { d -> d.sudachi = sudachi; d.preferSudachi = { settings.offlineTokenizer == "sudachi" } }
    }
    val userDb by lazy { UserDb(this) }
    val ocrTierManager by lazy { OcrModelTierManager(this) }
    val engine by lazy { OcrEngine(this, settings, dictionary, ocrTierManager) }
    val review by lazy { ReviewService(this, settings, userDb).also { it.onLocalChange = { if (it.isJitenSync()) SyncWorker.scheduleSoon(this) } } }
    val imported by lazy { app.gaku.dictionary.imported.ImportedDictionaries(this) }
    val immersion by lazy { ImmersionTracker(this) }
    val updateManager by lazy { app.gaku.updater.UpdateManager(this) }

    // Secure Keystore API keys + Auto-TTS + Google Helium AI
    val secretStore by lazy { SecretStore.getInstance(this) }
    val ttsAudioCache by lazy { TtsAudioCache(cacheDir, maxBytes = settings.ttsCacheMaxMb * 1024L * 1024L) }
    val localTtsProvider by lazy { LocalSystemTtsProvider(this, ttsAudioCache) }
    val tts by lazy { TtsCoordinator.create(this, secretStore, ttsAudioCache) }
    val explainCache by lazy { SqliteExplainCache(this) }
    val recentLines by lazy { RecentLinesRingBuffer(capacity = 2) }
    val heliumClient by lazy {
        HeliumExplainClient(
            apiKeyProvider = { secretStore.getGeminiApiKey() },
            cache = explainCache,
        )
    }

    private val local by lazy { LocalParser(dictionary, userDb, review.local, settings) }
    private val jiten by lazy { JitenParser(settings, userDb, review.local) }
    private val jpdb by lazy { JpdbParser(settings, userDb, review.local) }

    /** Last OCR, parse, and Auto-Rescan telemetry for the diagnostics screen. */
    @Volatile var lastOcr: OcrResult? = null
    @Volatile var lastParse: ParsedText? = null
    @Volatile var lastRescanTelemetry: RescanTelemetrySnapshot? = null

    fun parser(): SentenceParser = when (settings.parserBackend) {
        "jiten" -> jiten
        "jpdb" -> jpdb
        else -> local
    }

    /** Parses with the configured backend; remote failures fall back to the offline parser with an error note. */
    suspend fun parse(text: String, enrichImported: Boolean = true): ParsedText {
        val result = parseBackend(text)
        if (!enrichImported) return result
        return enrichImported(result)
    }

    suspend fun enrichImported(parsed: ParsedText): ParsedText =
        runCatching { kotlinx.coroutines.withContext(Dispatchers.IO) { imported.enrich(parsed, settings.definitionLanguage) } }.getOrDefault(parsed)

    private suspend fun parseBackend(text: String): ParsedText {
        val p = parser()
        if (p === local) return local.parse(text)
        return try {
            p.parse(text)
        } catch (e: Exception) {
            local.parse(text).copy(error = "${p.name} failed (${e.message}); using offline dictionary")
        }
    }

    fun computeStorageBreakdown(): StorageBreakdown {
        val ocrSummary = runCatching { ocrTierManager.storageSummary() }.getOrNull()
        val bundledDictDisk = File(noBackupFilesDir, "gaku_dict.db").takeIf { it.isFile }?.length() ?: 0L
        val bundledGdictAsset = runCatching { assets.openFd("dict/gaku.gdict").use { it.length } }.getOrDefault(0L)
        val bundledDict = if (bundledDictDisk > 0L) bundledDictDisk else bundledGdictAsset
        val importedSqlBytes = getDatabasePath("gaku_dicts.db").let { f ->
            (if (f.isFile) f.length() else 0L) +
                (File(f.path + "-wal").takeIf { it.isFile }?.length() ?: 0L) +
                (File(f.path + "-shm").takeIf { it.isFile }?.length() ?: 0L)
        }
        val importedGdictBytes = File(filesDir, "dicts").takeIf { it.isDirectory }
            ?.walkTopDown()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
        val importedDict = importedSqlBytes + importedGdictBytes
        val sudachiBytes = runCatching { app.gaku.dictionary.sudachi.SudachiDictInstaller(this).installedBytes }.getOrDefault(0L)
        val ttsStats = runCatching { ttsAudioCache.stats() }.getOrNull()
        val heliumStats = runCatching { explainCache.stats() }.getOrNull()
        return StorageBreakdown(
            ocrBundledBytes = ocrSummary?.bundledAssetsBytes ?: 0L,
            ocrOnDiskBytes = ocrSummary?.totalOnDiskBytes ?: 0L,
            bundledDictBytes = bundledDict,
            importedDictBytes = importedDict,
            sudachiBytes = sudachiBytes,
            ttsCacheBytes = ttsStats?.totalBytes ?: 0L,
            ttsCacheFiles = ttsStats?.fileCount ?: 0,
            heliumCacheBytes = heliumStats?.approximateBytes ?: 0L,
            heliumCacheEntries = heliumStats?.entryCount ?: 0,
        )
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        appScope.launch(Dispatchers.IO) {
            runCatching { dictionary.ensureReady() }
            // Lazy-load the Sudachi dictionary off the main thread so the first parse doesn't pay for it.
            if (settings.offlineTokenizer == "sudachi") runCatching { sudachi.warmUp() }
        }
        // Jiten-synced reviews: upload anything left from last time and refresh the mirror once online.
        if (review.isJitenSync()) runCatching { SyncWorker.schedule(this) }
    }

    companion object {
        lateinit var instance: GakuApp
            private set
    }
}
