package app.gaku.ocr

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.security.MessageDigest

/**
 * Verified PP-OCRv6 model quality/size tiers from `models/model_tiers.json`.
 */
enum class OcrModelTierId(val id: String, val jsonAliases: Set<String>) {
    ULTRA_LITE("ultra_lite", setOf("ultra_lite")),
    COMPACT_W8("compact_w8", setOf("compact_w8", "balanced")),
    BALANCED_FP16("balanced_fp16", setOf("balanced_fp16")),
    HIGH_ACCURACY("high_accuracy", setOf("high_accuracy"));

    companion object {
        fun fromId(raw: String?): OcrModelTierId {
            if (raw.isNullOrBlank()) return BALANCED_FP16
            val norm = raw.trim().lowercase()
            return entries.firstOrNull { it.id == norm || norm in it.jsonAliases } ?: BALANCED_FP16
        }
    }
}

data class OcrModelFileSpec(
    val fileName: String,
    val sizeBytes: Long,
    val sha256: String,
    val inputShape: IntArray,
    val outputShape: IntArray,
    val layout: TensorLayout,
) {
    val sizeMb: Double get() = sizeBytes / 1_000_000.0
}

data class OcrDictFileSpec(
    val fileName: String,
    val sizeBytes: Long,
    val sha256: String,
    val lines: Int,
    val classes: Int,
)

data class OcrTierMetrics(
    val fixtures: Int,
    val totalChars: Int,
    val cerPct: Double,
    val cerDeltaPpVsBaseline: Double,
    val exactMatchCount: Int,
    val top5CharRecallPct: Double,
    val detBoxRecallPct: Double,
    val detMeanBoxIou: Double,
    val strictNonRegressionPass: Boolean,
)

data class OcrModelTierSpec(
    val tierId: OcrModelTierId,
    val rawId: String,
    val displayName: String,
    val description: String,
    val bundledDefault: Boolean,
    val downloadable: Boolean,
    val totalSizeBytes: Long,
    val savingsVsBaselinePct: Double,
    val gpuFp16Native: Boolean,
    val xnnpackCpuSupported: Boolean,
    val kirinCompatible: Boolean,
    val det: OcrModelFileSpec,
    val rec: OcrModelFileSpec,
    val dict: OcrDictFileSpec,
    val metrics: OcrTierMetrics,
) {
    val totalSizeMb: Double get() = totalSizeBytes / 1_000_000.0
    val detInputSize: Int get() = if (det.layout == TensorLayout.NHWC) det.inputShape[1] else det.inputShape[2]
}

data class ResolvedOcrModelFiles(
    val tier: OcrModelTierSpec,
    val detFile: File,
    val recFile: File,
    val dictFile: File,
    val fromBundledAssets: Boolean,
) {
    val combinedModelHash: String
        get() = "${tier.det.sha256.take(12)}_${tier.rec.sha256.take(12)}"
}

data class TierStorageStatus(
    val tierId: OcrModelTierId,
    val displayName: String,
    val description: String,
    val expectedSizeBytes: Long,
    val installedOnDiskBytes: Long,
    val isBundled: Boolean,
    val isInstalled: Boolean,
    val isActive: Boolean,
    val gpuFp16Native: Boolean,
    val strictNonRegressionPass: Boolean,
    val cerDeltaPpVsBaseline: Double,
    val savingsVsBaselinePct: Double,
)

data class OcrStorageSummary(
    val activeTier: OcrModelTierId,
    val bundledAssetsBytes: Long,
    val downloadedTiersBytes: Long,
    val stagedCacheBytes: Long,
    val totalOnDiskBytes: Long,
    val tiers: List<TierStorageStatus>,
)

interface TierPreferenceStore {
    fun getString(key: String, defaultValue: String): String
    fun putString(key: String, value: String)
}

class SharedPrefsTierStore(private val prefs: SharedPreferences) : TierPreferenceStore {
    override fun getString(key: String, defaultValue: String): String =
        prefs.getString(key, defaultValue)?.takeIf { it.isNotBlank() } ?: defaultValue

    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }
}

class InMemoryTierStore(initial: Map<String, String> = emptyMap()) : TierPreferenceStore {
    private val map = HashMap(initial)
    override fun getString(key: String, defaultValue: String): String = map[key] ?: defaultValue
    override fun putString(key: String, value: String) {
        map[key] = value
    }
}

/**
 * Manages PP-OCRv6 model tiers (`ULTRA_LITE`, `COMPACT_W8`, `BALANCED_FP16` [bundled default], `HIGH_ACCURACY`),
 * atomic asset staging to `noBackupFilesDir`, SHA-256 verified optional pack installation, exact storage
 * accounting, and 1-tap uninstall/reset to reclaim disk space.
 */
class OcrModelTierManager(
    private val noBackupRoot: File,
    private val prefs: TierPreferenceStore,
    private val registryJsonProvider: () -> String?,
    private val assetOpener: (assetPath: String) -> InputStream,
) {
    constructor(context: Context) : this(
        noBackupRoot = context.noBackupFilesDir,
        prefs = SharedPrefsTierStore(
            context.getSharedPreferences(OcrModelTierManager.PREFS_NAME, Context.MODE_PRIVATE)
        ),
        registryJsonProvider = {
            try {
                context.assets.open(OcrModelTierManager.REGISTRY_ASSET_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() }
            } catch (_: Throwable) {
                null
            }
        },
        assetOpener = { assetPath -> context.assets.open(assetPath) },
    )

    private val modelsRoot: File get() = File(noBackupRoot, "ocr_models")
    private val stagedRoot: File get() = File(modelsRoot, "staged")

    private val tiersById: Map<OcrModelTierId, OcrModelTierSpec> by lazy {
        val parsed = registryJsonProvider()?.let { runCatching { parseRegistryJson(it) }.getOrNull() }
        val list = if (!parsed.isNullOrEmpty()) parsed else defaultVerifiedSpecs()
        list.associateBy { it.tierId }
    }

    /** Returns all 4 verified tiers in display order (Ultra-Lite -> Compact W8 -> Balanced FP16 -> High Accuracy). */
    fun availableTiers(): List<OcrModelTierSpec> =
        OcrModelTierId.entries.mapNotNull { tiersById[it] }

    fun getSpec(tierId: OcrModelTierId): OcrModelTierSpec =
        tiersById[tierId] ?: error("Unknown OCR model tier: $tierId")

    fun bundledDefaultTier(): OcrModelTierSpec =
        availableTiers().firstOrNull { it.bundledDefault } ?: getSpec(OcrModelTierId.BALANCED_FP16)

    fun getActiveTierId(): OcrModelTierId {
        val stored = OcrModelTierId.fromId(prefs.getString(KEY_ACTIVE_TIER, bundledDefaultTier().tierId.id))
        return if (isTierAvailable(stored)) stored else bundledDefaultTier().tierId
    }

    fun getActiveTierSpec(): OcrModelTierSpec = getSpec(getActiveTierId())

    /**
     * Switches the active OCR tier. Succeeds immediately if [tierId] is the bundled default or has
     * already been installed on disk; returns false if the optional pack is not installed yet.
     */
    fun setActiveTier(tierId: OcrModelTierId): Boolean {
        if (!isTierAvailable(tierId)) return false
        prefs.putString(KEY_ACTIVE_TIER, tierId.id)
        return true
    }

    /** True if [tierId] is either the bundled default tier or installed on disk with all 3 files present. */
    fun isTierAvailable(tierId: OcrModelTierId): Boolean {
        val spec = tiersById[tierId] ?: return false
        if (spec.bundledDefault) return true
        val dir = downloadedTierDir(tierId)
        return File(dir, spec.det.fileName).isFile &&
            File(dir, spec.rec.fileName).isFile &&
            File(dir, spec.dict.fileName).isFile
    }

    /** Returns the directory where an optional (non-bundled) tier is stored under `noBackupFilesDir/ocr_models/<tier>/`. */
    fun downloadedTierDir(tierId: OcrModelTierId): File = File(modelsRoot, tierId.id)

    /**
     * Resolves the active (or specified) tier to mmap-ready files on disk.
     * For the bundled default tier, stages assets atomically (`.tmp` -> rename) into
     * `noBackupFilesDir/ocr_models/staged/<tier>/` keyed by SHA-256 stamp.
     */
    fun resolveModelFiles(tierId: OcrModelTierId = getActiveTierId()): ResolvedOcrModelFiles {
        val spec = getSpec(tierId)
        if (!spec.bundledDefault && isTierAvailable(tierId)) {
            val dir = downloadedTierDir(tierId)
            return ResolvedOcrModelFiles(
                tier = spec,
                detFile = File(dir, spec.det.fileName),
                recFile = File(dir, spec.rec.fileName),
                dictFile = File(dir, spec.dict.fileName),
                fromBundledAssets = false,
            )
        }
        val effective = if (spec.bundledDefault) spec else bundledDefaultTier()
        val stageDir = File(stagedRoot, effective.tierId.id).apply { mkdirs() }
        val detFile = stageAssetAtomically(
            assetPath = "models/${effective.det.fileName}",
            targetFile = File(stageDir, effective.det.fileName),
            expectedSha256 = effective.det.sha256,
        )
        val recFile = stageAssetAtomically(
            assetPath = "models/${effective.rec.fileName}",
            targetFile = File(stageDir, effective.rec.fileName),
            expectedSha256 = effective.rec.sha256,
        )
        val dictFile = stageAssetAtomically(
            assetPath = "models/${effective.dict.fileName}",
            targetFile = File(stageDir, effective.dict.fileName),
            expectedSha256 = effective.dict.sha256,
        )
        return ResolvedOcrModelFiles(
            tier = effective,
            detFile = detFile,
            recFile = recFile,
            dictFile = dictFile,
            fromBundledAssets = true,
        )
    }

    /**
     * Installs an optional tier pack from input streams into `noBackupFilesDir/ocr_models/<tier>/`
     * with atomic `.tmp` -> rename writes and mandatory SHA-256 verification (when [verifySha256] is true).
     *
     * Throws [SecurityException] and cleans up temporary files if any SHA-256 checksum fails.
     */
    fun installTierFromStreams(
        tierId: OcrModelTierId,
        detStream: InputStream,
        recStream: InputStream,
        dictStream: InputStream,
        verifySha256: Boolean = true,
        activateImmediately: Boolean = true,
    ): ResolvedOcrModelFiles {
        val spec = getSpec(tierId)
        val tierDir = downloadedTierDir(tierId).apply { mkdirs() }
        val detTmp = File(tierDir, "${spec.det.fileName}.tmp")
        val recTmp = File(tierDir, "${spec.rec.fileName}.tmp")
        val dictTmp = File(tierDir, "${spec.dict.fileName}.tmp")

        try {
            val detHash = detStream.use { copyAndSha256(it, detTmp) }
            if (verifySha256 && !detHash.equals(spec.det.sha256, ignoreCase = true)) {
                throw SecurityException(
                    "SHA-256 mismatch for ${spec.det.fileName}: expected ${spec.det.sha256}, got $detHash"
                )
            }
            val recHash = recStream.use { copyAndSha256(it, recTmp) }
            if (verifySha256 && !recHash.equals(spec.rec.sha256, ignoreCase = true)) {
                throw SecurityException(
                    "SHA-256 mismatch for ${spec.rec.fileName}: expected ${spec.rec.sha256}, got $recHash"
                )
            }
            val dictHash = dictStream.use { copyAndSha256(it, dictTmp) }
            if (verifySha256 && !dictHash.equals(spec.dict.sha256, ignoreCase = true)) {
                throw SecurityException(
                    "SHA-256 mismatch for ${spec.dict.fileName}: expected ${spec.dict.sha256}, got $dictHash"
                )
            }

            val detFinal = atomicReplace(detTmp, File(tierDir, spec.det.fileName))
            val recFinal = atomicReplace(recTmp, File(tierDir, spec.rec.fileName))
            val dictFinal = atomicReplace(dictTmp, File(tierDir, spec.dict.fileName))

            File(tierDir, ".verified.sha256").writeText(
                "${spec.det.fileName}=$detHash\n${spec.rec.fileName}=$recHash\n${spec.dict.fileName}=$dictHash\n",
                Charsets.UTF_8,
            )

            if (activateImmediately) {
                prefs.putString(KEY_ACTIVE_TIER, tierId.id)
            }
            return ResolvedOcrModelFiles(spec, detFinal, recFinal, dictFinal, fromBundledAssets = false)
        } catch (t: Throwable) {
            detTmp.delete()
            recTmp.delete()
            dictTmp.delete()
            throw t
        }
    }

    /** Imports an optional tier pack from a local directory containing its det, rec, and dict files. */
    fun installTierFromDirectory(
        tierId: OcrModelTierId,
        sourceDir: File,
        verifySha256: Boolean = true,
        activateImmediately: Boolean = true,
    ): ResolvedOcrModelFiles {
        val spec = getSpec(tierId)
        val detSrc = File(sourceDir, spec.det.fileName)
        val recSrc = File(sourceDir, spec.rec.fileName)
        val dictSrc = File(sourceDir, spec.dict.fileName)
        require(detSrc.isFile && recSrc.isFile && dictSrc.isFile) {
            "Missing tier files in ${sourceDir.absolutePath} for $tierId"
        }
        return installTierFromStreams(
            tierId = tierId,
            detStream = FileInputStream(detSrc),
            recStream = FileInputStream(recSrc),
            dictStream = FileInputStream(dictSrc),
            verifySha256 = verifySha256,
            activateImmediately = activateImmediately,
        )
    }

    /**
     * Downloads and installs an optional tier pack via a caller-provided [downloader]
     * (e.g. OkHttp streaming download) with SHA-256 verification.
     */
    fun installTierFromBaseUrl(
        tierId: OcrModelTierId,
        baseUrl: String,
        downloader: (url: String) -> InputStream,
        verifySha256: Boolean = true,
        activateImmediately: Boolean = true,
    ): ResolvedOcrModelFiles {
        val spec = getSpec(tierId)
        val base = baseUrl.trimEnd('/')
        return installTierFromStreams(
            tierId = tierId,
            detStream = downloader("$base/${spec.det.fileName}"),
            recStream = downloader("$base/${spec.rec.fileName}"),
            dictStream = downloader("$base/${spec.dict.fileName}"),
            verifySha256 = verifySha256,
            activateImmediately = activateImmediately,
        )
    }

    /**
     * Removes a downloaded optional tier from disk to reclaim storage.
     * If [tierId] is currently active, automatically falls back to the bundled default tier.
     * Returns total bytes reclaimed.
     */
    fun uninstallTier(tierId: OcrModelTierId): Long {
        val dir = downloadedTierDir(tierId)
        val bytes = directorySizeBytes(dir)
        if (dir.exists()) {
            dir.deleteRecursively()
        }
        if (getActiveTierId() == tierId || prefs.getString(KEY_ACTIVE_TIER, "") == tierId.id) {
            prefs.putString(KEY_ACTIVE_TIER, bundledDefaultTier().tierId.id)
        }
        return bytes
    }

    /**
     * 1-tap reset: deletes all downloaded optional tier packs (leaving bundled default intact),
     * activates the bundled default tier, and returns total bytes reclaimed.
     */
    fun resetToBundledDefault(clearStagedCache: Boolean = false): Long {
        var reclaimed = 0L
        for (tier in availableTiers()) {
            val dir = downloadedTierDir(tier.tierId)
            if (dir.exists()) {
                reclaimed += directorySizeBytes(dir)
                dir.deleteRecursively()
            }
        }
        if (clearStagedCache && stagedRoot.exists()) {
            reclaimed += directorySizeBytes(stagedRoot)
            stagedRoot.deleteRecursively()
        }
        prefs.putString(KEY_ACTIVE_TIER, bundledDefaultTier().tierId.id)
        return reclaimed
    }

    /** Computes exact storage bytes for all OCR model tiers (for Settings Storage Breakdown UI). */
    fun storageSummary(): OcrStorageSummary {
        val active = getActiveTierId()
        val bundled = bundledDefaultTier()
        var downloadedTotal = 0L
        val statuses = availableTiers().map { spec ->
            val diskBytes = if (spec.bundledDefault) {
                directorySizeBytes(File(stagedRoot, spec.tierId.id))
            } else {
                val b = directorySizeBytes(downloadedTierDir(spec.tierId))
                downloadedTotal += b
                b
            }
            TierStorageStatus(
                tierId = spec.tierId,
                displayName = spec.displayName,
                description = spec.description,
                expectedSizeBytes = spec.totalSizeBytes,
                installedOnDiskBytes = diskBytes,
                isBundled = spec.bundledDefault,
                isInstalled = isTierAvailable(spec.tierId),
                isActive = active == spec.tierId,
                gpuFp16Native = spec.gpuFp16Native,
                strictNonRegressionPass = spec.metrics.strictNonRegressionPass,
                cerDeltaPpVsBaseline = spec.metrics.cerDeltaPpVsBaseline,
                savingsVsBaselinePct = spec.savingsVsBaselinePct,
            )
        }
        val stagedBytes = directorySizeBytes(stagedRoot)
        return OcrStorageSummary(
            activeTier = active,
            bundledAssetsBytes = bundled.totalSizeBytes,
            downloadedTiersBytes = downloadedTotal,
            stagedCacheBytes = stagedBytes,
            totalOnDiskBytes = downloadedTotal + stagedBytes,
            tiers = statuses,
        )
    }

    /** Stages a single bundled asset atomically (`.tmp` -> rename) using a SHA-256 stamp file. */
    fun stageAssetAtomically(
        assetPath: String,
        targetFile: File,
        expectedSha256: String? = null,
    ): File {
        val stampFile = File("${targetFile.path}.sha256")
        if (targetFile.isFile && stampFile.isFile) {
            val stamped = runCatching { stampFile.readText(Charsets.UTF_8).trim() }.getOrNull()
            if (!stamped.isNullOrEmpty() && (expectedSha256 == null || stamped.equals(expectedSha256, ignoreCase = true))) {
                return targetFile
            }
        }
        targetFile.parentFile?.mkdirs()
        val tmp = File("${targetFile.path}.tmp")
        try {
            val actualHash = assetOpener(assetPath).use { copyAndSha256(it, tmp) }
            if (expectedSha256 != null && !actualHash.equals(expectedSha256, ignoreCase = true)) {
                throw SecurityException(
                    "Bundled asset $assetPath SHA-256 mismatch: expected $expectedSha256, got $actualHash"
                )
            }
            atomicReplace(tmp, targetFile)
            stampFile.writeText(actualHash, Charsets.UTF_8)
            return targetFile
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    companion object {
        const val PREFS_NAME = "gaku_ocr_model_tiers"
        const val KEY_ACTIVE_TIER = "ocr_active_model_tier"
        const val REGISTRY_ASSET_PATH = "models/model_tiers.json"

        fun sha256Hex(file: File): String = FileInputStream(file).use { input ->
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
            md.digest().toHex()
        }

        internal fun copyAndSha256(input: InputStream, dest: File): String {
            dest.parentFile?.mkdirs()
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(1 shl 16)
            dest.outputStream().use { out ->
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                    out.write(buf, 0, n)
                }
                out.flush()
            }
            return md.digest().toHex()
        }

        internal fun atomicReplace(tmp: File, dest: File): File {
            if (dest.exists() && !dest.delete()) {
                // On POSIX renameTo overwrites atomically; continue if delete wasn't necessary.
            }
            check(tmp.renameTo(dest)) { "Atomic rename failed: ${tmp.path} -> ${dest.path}" }
            return dest
        }

        internal fun directorySizeBytes(dir: File): Long {
            if (!dir.exists()) return 0L
            if (dir.isFile) return dir.length()
            var total = 0L
            dir.walkTopDown().forEach { f ->
                if (f.isFile) total += f.length()
            }
            return total
        }

        private fun ByteArray.toHex(): String = buildString(size * 2) {
            for (b in this@toHex) {
                val v = b.toInt() and 0xFF
                append(HEX_CHARS[v ushr 4])
                append(HEX_CHARS[v and 0x0F])
            }
        }

        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        private fun JsonObject.str(key: String, def: String = ""): String =
            get(key)?.takeIf { !it.isJsonNull }?.asString ?: def

        private fun JsonObject.bool(key: String, def: Boolean): Boolean =
            get(key)?.takeIf { !it.isJsonNull }?.asBoolean ?: def

        private fun JsonObject.intVal(key: String, def: Int): Int =
            get(key)?.takeIf { !it.isJsonNull }?.asInt ?: def

        private fun JsonObject.longVal(key: String, def: Long = 0L): Long =
            get(key)?.takeIf { !it.isJsonNull }?.asLong ?: def

        private fun JsonObject.dbl(key: String, def: Double): Double =
            get(key)?.takeIf { !it.isJsonNull }?.asDouble ?: def

        fun parseRegistryJson(jsonText: String): List<OcrModelTierSpec> {
            val root = JsonParser.parseString(jsonText).asJsonObject
            val arr = root.getAsJsonArray("tiers") ?: return emptyList()
            val out = ArrayList<OcrModelTierSpec>(arr.size())
            for (i in 0 until arr.size()) {
                val obj = arr[i].asJsonObject
                val rawId = obj.str("id")
                val tierId = OcrModelTierId.fromId(rawId)
                val detObj = obj.getAsJsonObject("det")
                val recObj = obj.getAsJsonObject("rec")
                val dictObj = obj.getAsJsonObject("dict")
                val metObj = obj.get("verified_metrics")?.takeIf { it.isJsonObject }?.asJsonObject

                out.add(
                    OcrModelTierSpec(
                        tierId = tierId,
                        rawId = rawId,
                        displayName = obj.str("display_name", tierId.id),
                        description = obj.str("description", ""),
                        bundledDefault = obj.bool("bundled_default", tierId == OcrModelTierId.BALANCED_FP16),
                        downloadable = obj.bool("downloadable", tierId != OcrModelTierId.BALANCED_FP16),
                        totalSizeBytes = obj.longVal("total_size_bytes"),
                        savingsVsBaselinePct = obj.dbl("savings_vs_gaku_next_pct", 0.0),
                        gpuFp16Native = obj.bool("gpu_fp16_native", false),
                        xnnpackCpuSupported = obj.bool("xnnpack_cpu_supported", true),
                        kirinCompatible = obj.bool("kirin_compatible", true),
                        det = parseModelSpec(detObj),
                        rec = parseModelSpec(recObj),
                        dict = OcrDictFileSpec(
                            fileName = dictObj.str("file"),
                            sizeBytes = dictObj.longVal("size_bytes"),
                            sha256 = dictObj.str("sha256"),
                            lines = dictObj.intVal("lines", 0),
                            classes = dictObj.intVal("classes", 0),
                        ),
                        metrics = OcrTierMetrics(
                            fixtures = metObj?.intVal("fixtures", 32) ?: 32,
                            totalChars = metObj?.intVal("total_chars", 638) ?: 638,
                            cerPct = metObj?.dbl("cer_pct", 0.784) ?: 0.784,
                            cerDeltaPpVsBaseline = metObj?.dbl("cer_delta_pp_vs_baseline", 0.0) ?: 0.0,
                            exactMatchCount = metObj?.intVal("exact_match_count", 30) ?: 30,
                            top5CharRecallPct = metObj?.dbl("top5_char_recall_pct", 98.9) ?: 98.9,
                            detBoxRecallPct = metObj?.dbl("det_box_recall_pct", 100.0) ?: 100.0,
                            detMeanBoxIou = metObj?.dbl("det_mean_box_iou", 0.999) ?: 0.999,
                            strictNonRegressionPass = metObj?.bool("strict_non_regression_pass", true) ?: true,
                        ),
                    )
                )
            }
            return out
        }

        private fun parseModelSpec(obj: JsonObject): OcrModelFileSpec {
            val inArr = obj.getAsJsonArray("input_shape")
            val outArr = obj.getAsJsonArray("output_shape")
            val inShape = IntArray(inArr.size()) { inArr[it].asInt }
            val outShape = IntArray(outArr.size()) { outArr[it].asInt }
            val layout = when (obj.str("layout", "NHWC").uppercase()) {
                "NCHW" -> TensorLayout.NCHW
                "NHWC" -> TensorLayout.NHWC
                else -> inferLayout(inShape)
            }
            return OcrModelFileSpec(
                fileName = obj.str("file"),
                sizeBytes = obj.longVal("size_bytes"),
                sha256 = obj.str("sha256"),
                inputShape = inShape,
                outputShape = outShape,
                layout = layout,
            )
        }

        /** Verified fallback registry matching `tools/ocr_optimizer/out/model_tiers.json`. */
        fun defaultVerifiedSpecs(): List<OcrModelTierSpec> = listOf(
            OcrModelTierSpec(
                tierId = OcrModelTierId.ULTRA_LITE,
                rawId = "ultra_lite",
                displayName = "Ultra-Lite (Fastest / Smallest)",
                description = "PP-OCRv6_tiny_det (640, FP16) + JP-pruned PP-OCRv6_small_rec (W8A32). 5.32 MB (-74.2%).",
                bundledDefault = false,
                downloadable = true,
                totalSizeBytes = 5_320_458L,
                savingsVsBaselinePct = 74.2,
                gpuFp16Native = false,
                xnnpackCpuSupported = true,
                kirinCompatible = true,
                det = OcrModelFileSpec(
                    fileName = "ppocrv6_tiny_det_640_fp16.tflite",
                    sizeBytes = 932_960L,
                    sha256 = "6bbbcc249ab656a74f29291047db8124e0111e2ad20181a1e5cacf0f40916fc2",
                    inputShape = intArrayOf(1, 640, 640, 3),
                    outputShape = intArrayOf(1, 640, 640, 1),
                    layout = TensorLayout.NHWC,
                ),
                rec = OcrModelFileSpec(
                    fileName = "ppocrv6_small_rec_640_jp_w8a32.tflite",
                    sizeBytes = 4_356_880L,
                    sha256 = "4bd44473bee4a090b6288b414883f6c0e70f1b360b5958fbee330b99c10a3686",
                    inputShape = intArrayOf(1, 48, 640, 3),
                    outputShape = intArrayOf(1, 80, 7732),
                    layout = TensorLayout.NHWC,
                ),
                dict = OcrDictFileSpec(
                    fileName = "ppocrv6_dict_jp.txt",
                    sizeBytes = 30_618L,
                    sha256 = "88f89a23b3bdc501e20fdc83fe2fcc260262231a0847325bbb71bc8af49ec1b8",
                    lines = 7730,
                    classes = 7732,
                ),
                metrics = OcrTierMetrics(32, 638, 2.194, 1.41, 29, 96.55, 100.0, 0.9147, false),
            ),
            OcrModelTierSpec(
                tierId = OcrModelTierId.COMPACT_W8,
                rawId = "balanced",
                displayName = "Compact W8 (7.12 MB Storage Saver)",
                description = "PP-OCRv6_small_det (736, W8A32) + JP-pruned PP-OCRv6_small_rec (W8A32). 7.12 MB (-65.5%), +0.00 pp ΔCER.",
                bundledDefault = false,
                downloadable = true,
                totalSizeBytes = 7_124_514L,
                savingsVsBaselinePct = 65.5,
                gpuFp16Native = false,
                xnnpackCpuSupported = true,
                kirinCompatible = true,
                det = OcrModelFileSpec(
                    fileName = "ppocrv6_small_det_736_w8a32.tflite",
                    sizeBytes = 2_737_016L,
                    sha256 = "acf726aec4a5056b78cb2f6a3922fbf81fb63971a3993c0c4be49c72dbf737ad",
                    inputShape = intArrayOf(1, 736, 736, 3),
                    outputShape = intArrayOf(1, 736, 736, 1),
                    layout = TensorLayout.NHWC,
                ),
                rec = OcrModelFileSpec(
                    fileName = "ppocrv6_small_rec_640_jp_w8a32.tflite",
                    sizeBytes = 4_356_880L,
                    sha256 = "4bd44473bee4a090b6288b414883f6c0e70f1b360b5958fbee330b99c10a3686",
                    inputShape = intArrayOf(1, 48, 640, 3),
                    outputShape = intArrayOf(1, 80, 7732),
                    layout = TensorLayout.NHWC,
                ),
                dict = OcrDictFileSpec(
                    fileName = "ppocrv6_dict_jp.txt",
                    sizeBytes = 30_618L,
                    sha256 = "88f89a23b3bdc501e20fdc83fe2fcc260262231a0847325bbb71bc8af49ec1b8",
                    lines = 7730,
                    classes = 7732,
                ),
                metrics = OcrTierMetrics(32, 638, 0.784, 0.0, 30, 98.9, 100.0, 0.9813, true),
            ),
            OcrModelTierSpec(
                tierId = OcrModelTierId.BALANCED_FP16,
                rawId = "balanced_fp16",
                displayName = "Balanced FP16 (Default Bundled)",
                description = "PP-OCRv6_small_det (736, FP16) + JP-pruned PP-OCRv6_small_rec (640, FP16, 7,732 classes). 13.03 MB (-36.9%), 100% ML Drift GPU FP16 native, +0.00 pp ΔCER.",
                bundledDefault = true,
                downloadable = false,
                totalSizeBytes = 13_027_306L,
                savingsVsBaselinePct = 36.9,
                gpuFp16Native = true,
                xnnpackCpuSupported = true,
                kirinCompatible = true,
                det = OcrModelFileSpec(
                    fileName = "ppocrv6_small_det_736_fp16.tflite",
                    sizeBytes = 5_012_352L,
                    sha256 = "e1ee1a08658db79e8132621dc409a8f626502b55224f3c722c2bed8948925f99",
                    inputShape = intArrayOf(1, 736, 736, 3),
                    outputShape = intArrayOf(1, 736, 736, 1),
                    layout = TensorLayout.NHWC,
                ),
                rec = OcrModelFileSpec(
                    fileName = "ppocrv6_small_rec_640_jp_fp16.tflite",
                    sizeBytes = 7_984_336L,
                    sha256 = "d4bfa48ace7aec981a8d2de45da4784140d87521457bf1ed9b6a94d6ce7c930c",
                    inputShape = intArrayOf(1, 48, 640, 3),
                    outputShape = intArrayOf(1, 80, 7732),
                    layout = TensorLayout.NHWC,
                ),
                dict = OcrDictFileSpec(
                    fileName = "ppocrv6_dict_jp.txt",
                    sizeBytes = 30_618L,
                    sha256 = "88f89a23b3bdc501e20fdc83fe2fcc260262231a0847325bbb71bc8af49ec1b8",
                    lines = 7730,
                    classes = 7732,
                ),
                metrics = OcrTierMetrics(32, 638, 0.784, 0.0, 30, 98.9, 100.0, 0.9994, true),
            ),
            OcrModelTierSpec(
                tierId = OcrModelTierId.HIGH_ACCURACY,
                rawId = "high_accuracy",
                displayName = "High Accuracy (Full 18.7k Multilingual)",
                description = "PP-OCRv6_small_det (736, FP16) + unpruned 18,710-class PP-OCRv6_small_rec (640, FP16). 15.74 MB (-23.7%).",
                bundledDefault = false,
                downloadable = true,
                totalSizeBytes = 15_736_231L,
                savingsVsBaselinePct = 23.7,
                gpuFp16Native = true,
                xnnpackCpuSupported = true,
                kirinCompatible = true,
                det = OcrModelFileSpec(
                    fileName = "ppocrv6_small_det_736_fp16.tflite",
                    sizeBytes = 5_012_352L,
                    sha256 = "e1ee1a08658db79e8132621dc409a8f626502b55224f3c722c2bed8948925f99",
                    inputShape = intArrayOf(1, 736, 736, 3),
                    outputShape = intArrayOf(1, 736, 736, 1),
                    layout = TensorLayout.NHWC,
                ),
                rec = OcrModelFileSpec(
                    fileName = "ppocrv6_small_rec_640_full_fp16.tflite",
                    sizeBytes = 10_648_932L,
                    sha256 = "a13d9d680aff8403490c865a82238f0ec37e52d953e258adab23e9155a953e18",
                    inputShape = intArrayOf(1, 48, 640, 3),
                    outputShape = intArrayOf(1, 80, 18710),
                    layout = TensorLayout.NHWC,
                ),
                dict = OcrDictFileSpec(
                    fileName = "ppocrv6_dict_full.txt",
                    sizeBytes = 74_947L,
                    sha256 = "b5f2bfe2bdd9448429e3e82b51c789775d9b42f2403d082b00662eb77e401c5d",
                    lines = 18708,
                    classes = 18710,
                ),
                metrics = OcrTierMetrics(32, 638, 0.784, 0.0, 30, 98.9, 100.0, 0.9994, true),
            ),
        )
    }
}
