package app.gaku.ocr

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.os.Build
import io.gaku.nativebridge.GakuNative
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File

enum class GpuVendor(val displayName: String) {
    MALI("Mali"),
    MALEOON("Maleoon"),
    ADRENO("Adreno"),
    POWERVR("PowerVR"),
    SOFTWARE("Software"),
    OTHER("GPU"),
    UNKNOWN("Unknown"),
}

enum class KirinGeneration(
    val displayName: String,
    val hasTaishanSmt: Boolean,
    val defaultGpuVendor: GpuVendor,
) {
    NON_KIRIN("Non-Kirin", false, GpuVendor.UNKNOWN),
    KIRIN_980("Kirin 980", false, GpuVendor.MALI),
    KIRIN_990("Kirin 990", false, GpuVendor.MALI),
    KIRIN_9000("Kirin 9000", false, GpuVendor.MALI),
    KIRIN_9000S("Kirin 9000S", true, GpuVendor.MALEOON),
    KIRIN_9010("Kirin 9010", true, GpuVendor.MALEOON),
    KIRIN_9020("Kirin 9020", true, GpuVendor.MALEOON),
    KIRIN_9030("Kirin 9030", true, GpuVendor.MALEOON),
    KIRIN_OTHER("Kirin", false, GpuVendor.UNKNOWN);

    companion object {
        fun fromNativeName(name: String?): KirinGeneration = when (name?.uppercase()) {
            "KIRIN_980" -> KIRIN_980
            "KIRIN_990" -> KIRIN_990
            "KIRIN_9000" -> KIRIN_9000
            "KIRIN_9000S" -> KIRIN_9000S
            "KIRIN_9010" -> KIRIN_9010
            "KIRIN_9020" -> KIRIN_9020
            "KIRIN_9030" -> KIRIN_9030
            "KIRIN_OTHER" -> KIRIN_OTHER
            else -> NON_KIRIN
        }
    }
}

data class CpuCoreTopologyEntry(
    val cpuId: Int,
    val physicalPackageId: Int = 0,
    val coreId: Int = -1,
    val maxFreqKhz: Long = 0L,
)

data class CpuTopologySummary(
    val logicalCores: Int,
    val physicalCores: Int,
    val physicalBigCores: Int,
    val recommendedThreads: Int,
    val hasSmt: Boolean,
)

data class CpuIsaFeatures(
    val fp16: Boolean = false,
    val dotprod: Boolean = false,
    val i8mm: Boolean = false,
    val sve2: Boolean = false,
)

data class GpuProbeInfo(
    val renderer: String = "",
    val vendorString: String = "",
    val version: String = "",
    val vendor: GpuVendor = GpuVendor.UNKNOWN,
    val isSoftwareGpu: Boolean = false,
)

data class DeviceCapabilities(
    val manufacturer: String,
    val hardware: String,
    val board: String,
    val platform: String,
    val socModel: String,
    val chipname: String,
    val emuiApiLevel: String,
    val harmonyVersion: String,
    val sdkInt: Int,
    val isKirin: Boolean,
    val kirinGeneration: KirinGeneration,
    val gpu: GpuProbeInfo,
    val topology: CpuTopologySummary,
    val isa: CpuIsaFeatures,
    val hasAiClient: Boolean,
    val hasHiai: Boolean,
    val hasHiaiHclRuntime: Boolean,
    val hasOpenCl: Boolean,
    val gmsFree: Boolean,
    val probedViaNative: Boolean,
) {
    val hiAiDetected: Boolean get() = hasAiClient || hasHiai || hasHiaiHclRuntime

    val isMaleoonGpu: Boolean get() = gpu.vendor == GpuVendor.MALEOON
    val isMaliGpu: Boolean get() = gpu.vendor == GpuVendor.MALI

    val socDisplayName: String
        get() = when {
            isKirin -> kirinGeneration.displayName
            socModel.isNotBlank() -> socModel
            platform.isNotBlank() -> platform
            hardware.isNotBlank() -> hardware
            else -> "Android"
        }

    /** Stable sanitized key for caching GPU probe decisions across launches. */
    val gpuRendererFingerprint: String
        get() {
            val raw = "${gpu.vendor.name}_${gpu.renderer}_${gpu.version}".lowercase()
            return raw.replace(Regex("[^a-z0-9._-]+"), "_").trim('_').take(64).ifEmpty { "unknown_gpu" }
        }

    /** Optimal XNNPACK thread count: caps to physical big cores [2, 4] so Taishan 2-way SMT is never oversubscribed. */
    fun optimalCpuThreads(requested: Int = topology.recommendedThreads): Int {
        val cap = if (isKirin || topology.hasSmt) {
            topology.physicalBigCores.coerceIn(2, 4)
        } else {
            topology.physicalBigCores.coerceIn(2, 4)
        }
        return requested.coerceIn(1, cap)
    }
}

/**
 * Hardware capability probe for Android and Huawei Kirin devices (EMUI & HarmonyOS, zero GMS).
 *
 * Bridges to `native/gaku-native` (`kirin_probe.cpp`) when `libgaku_native.so` is loaded,
 * with a full pure-Kotlin fallback reading `Build.*`, `SystemProperties`, `/proc/cpuinfo`,
 * `/sys/devices/system/cpu`, EGL `GL_RENDERER`, HiAI vendor libraries, and GMS-absence check.
 */
object DeviceCapabilityProbe {

    @Volatile
    private var cached: DeviceCapabilities? = null

    fun probe(forceRefresh: Boolean = false): DeviceCapabilities {
        if (!forceRefresh) cached?.let { return it }
        val result = probeUncached()
        cached = result
        return result
    }

    internal fun clearCacheForTest() {
        cached = null
    }

    private fun probeUncached(): DeviceCapabilities {
        val manufacturer = safeBuild { Build.MANUFACTURER }
        val hardware = safeBuild { Build.HARDWARE }
        val board = safeBuild { Build.BOARD }
        val sdkInt = safeBuildInt { Build.VERSION.SDK_INT }
        val buildSoc = if (sdkInt >= 31) safeBuild { Build.SOC_MODEL } else ""

        val nativeJson = GakuNative.probeHardwareJsonOrNull()
        val gpu = probeEglGpu()
        val gmsFree = checkGmsFree()

        if (!nativeJson.isNullOrBlank()) {
            parseNativeProbeJson(
                jsonText = nativeJson,
                manufacturer = manufacturer,
                hardware = hardware,
                board = board,
                buildSocModel = buildSoc,
                sdkInt = sdkInt,
                gpu = gpu,
                gmsFree = gmsFree,
            )?.let { return it }
        }

        val platform = getSystemProperty("ro.board.platform")
        val socModel = getSystemProperty("ro.soc.model").ifBlank { buildSoc }
        val chipname = getSystemProperty("ro.hardware.chipname")
        val emuiApiLevel = getSystemProperty("ro.build.hw_emui_api_level")
        val harmonyVersion = getSystemProperty("hw_sc.build.platform.version")

        val kirinGen = classifyKirinSoc(
            platform = platform,
            socModel = socModel,
            chipname = chipname,
            hardware = hardware,
            board = board,
        )
        val isKirin = kirinGen != KirinGeneration.NON_KIRIN

        val cpuInfoText = runCatching { File("/proc/cpuinfo").readText(Charsets.UTF_8) }.getOrDefault("")
        val isa = parseCpuInfoIsaFeatures(cpuInfoText)
        val topoEntries = readSysfsCpuTopology()
        val topology = if (topoEntries.isNotEmpty()) {
            analyzeCpuTopology(topoEntries, isKirin)
        } else {
            val avail = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
            val big = if (isKirin) 4 else avail.coerceIn(2, 4)
            CpuTopologySummary(
                logicalCores = avail,
                physicalCores = if (kirinGen.hasTaishanSmt && avail >= 12) 8 else avail,
                physicalBigCores = big,
                recommendedThreads = big.coerceIn(2, 4),
                hasSmt = kirinGen.hasTaishanSmt && avail >= 12,
            )
        }

        val hasAiClient = anyFileExists(
            "/vendor/lib64/libai_client.so",
            "/system/vendor/lib64/libai_client.so",
        )
        val hasHiai = anyFileExists(
            "/vendor/lib64/libhiai.so",
            "/system/vendor/lib64/libhiai.so",
        )
        val hasHiaiHcl = anyFileExists(
            "/vendor/lib64/libhiai_hcl_model_runtime.so",
            "/system/vendor/lib64/libhiai_hcl_model_runtime.so",
        )
        val hasOpenCl = anyFileExists(
            "/vendor/lib64/libOpenCL.so",
            "/system/vendor/lib64/libOpenCL.so",
            "/vendor/lib64/egl/libGLES_mali.so",
        )

        return DeviceCapabilities(
            manufacturer = manufacturer,
            hardware = hardware,
            board = board,
            platform = platform,
            socModel = socModel,
            chipname = chipname,
            emuiApiLevel = emuiApiLevel,
            harmonyVersion = harmonyVersion,
            sdkInt = sdkInt,
            isKirin = isKirin,
            kirinGeneration = kirinGen,
            gpu = gpu,
            topology = topology,
            isa = isa,
            hasAiClient = hasAiClient,
            hasHiai = hasHiai,
            hasHiaiHclRuntime = hasHiaiHcl,
            hasOpenCl = hasOpenCl,
            gmsFree = gmsFree,
            probedViaNative = false,
        )
    }

    private fun JsonObject.str(key: String, def: String = ""): String =
        get(key)?.takeIf { !it.isJsonNull }?.asString ?: def

    private fun JsonObject.bool(key: String, def: Boolean = false): Boolean =
        get(key)?.takeIf { !it.isJsonNull }?.asBoolean ?: def

    private fun JsonObject.intVal(key: String, def: Int = 0): Int =
        get(key)?.takeIf { !it.isJsonNull }?.asInt ?: def

    /** Parses the JSON returned by `native/gaku-native/src/kirin_probe.cpp`. */
    fun parseNativeProbeJson(
        jsonText: String,
        manufacturer: String = "",
        hardware: String = "",
        board: String = "",
        buildSocModel: String = "",
        sdkInt: Int = 0,
        gpu: GpuProbeInfo = GpuProbeInfo(),
        gmsFree: Boolean = true,
    ): DeviceCapabilities? = runCatching {
        val j = JsonParser.parseString(jsonText).asJsonObject
        val platform = j.str("platform", "")
        val socModel = j.str("socModel", "").ifBlank { buildSocModel }
        val chipname = j.str("chipname", "")
        val emui = j.str("emuiApiLevel", "")
        val harmony = j.str("harmonyVersion", "")

        var gen = KirinGeneration.fromNativeName(j.str("kirinGen", "NON_KIRIN"))
        if (gen == KirinGeneration.NON_KIRIN) {
            gen = classifyKirinSoc(platform, socModel, chipname, hardware, board)
        }
        val isKirin = j.bool("isKirin", false) || gen != KirinGeneration.NON_KIRIN

        val logical = j.intVal("logicalCores", 4)
        val physical = j.intVal("physicalCores", logical)
        val physicalBig = j.intVal("physicalBigCores", 4)
        val recThreads = j.intVal("recommendedThreads", physicalBig.coerceIn(2, 4)).coerceIn(2, 4)
        val hasSmt = j.bool("hasSmt", false)

        DeviceCapabilities(
            manufacturer = manufacturer,
            hardware = hardware,
            board = board,
            platform = platform,
            socModel = socModel,
            chipname = chipname,
            emuiApiLevel = emui,
            harmonyVersion = harmony,
            sdkInt = sdkInt,
            isKirin = isKirin,
            kirinGeneration = gen,
            gpu = gpu,
            topology = CpuTopologySummary(
                logicalCores = logical,
                physicalCores = physical,
                physicalBigCores = physicalBig,
                recommendedThreads = recThreads,
                hasSmt = hasSmt,
            ),
            isa = CpuIsaFeatures(
                fp16 = j.bool("isaFp16", false),
                dotprod = j.bool("isaDotprod", false),
                i8mm = j.bool("isaI8mm", false),
                sve2 = j.bool("isaSve2", false),
            ),
            hasAiClient = j.bool("hasAiClient", false),
            hasHiai = j.bool("hasHiai", false),
            hasHiaiHclRuntime = j.bool("hasHiaiHclRuntime", false),
            hasOpenCl = j.bool("hasOpenCl", false),
            gmsFree = gmsFree,
            probedViaNative = true,
        )
    }.getOrNull()

    /** Classifies Huawei Kirin SoC generation from Android/EMUI/HarmonyOS identifiers. */
    fun classifyKirinSoc(
        platform: String = "",
        socModel: String = "",
        chipname: String = "",
        hardware: String = "",
        board: String = "",
    ): KirinGeneration {
        val combined = "$platform $socModel $chipname $hardware $board".lowercase()
        fun has(needle: String) = combined.contains(needle)
        return when {
            has("kirin9030") || has("kirin 9030") || has("hi36d0") -> KirinGeneration.KIRIN_9030
            has("kirin9020") || has("kirin 9020") || has("hi36c0") -> KirinGeneration.KIRIN_9020
            has("kirin9010") || has("kirin 9010") || has("hi36b0") -> KirinGeneration.KIRIN_9010
            has("kirin9000s") || has("kirin 9000s") || has("kirin9000w") || has("charlotte") -> KirinGeneration.KIRIN_9000S
            has("kirin9000") || has("kirin 9000") || has("hi36a0") || has("baltimore") -> KirinGeneration.KIRIN_9000
            has("kirin990") || has("kirin 990") || has("hi3690") -> KirinGeneration.KIRIN_990
            has("kirin980") || has("kirin 980") || has("hi3680") -> KirinGeneration.KIRIN_980
            Regex("\\b(kirin|hi36|hi62)\\w*").containsMatchIn(combined) -> KirinGeneration.KIRIN_OTHER
            else -> KirinGeneration.NON_KIRIN
        }
    }

    /** Classifies GPU renderer string (Mali vs Maleoon vs Adreno vs software SwiftShader/llvmpipe). */
    fun classifyGpu(renderer: String, vendor: String = "", version: String = ""): GpuProbeInfo {
        val r = renderer.trim()
        val v = vendor.trim()
        val ver = version.trim()
        if (r.isEmpty() && v.isEmpty()) {
            return GpuProbeInfo(r, v, ver, GpuVendor.UNKNOWN, isSoftwareGpu = false)
        }
        val combined = "$r $v".lowercase()
        val isSoftware = combined.contains("swiftshader") ||
            combined.contains("llvmpipe") ||
            combined.contains("softpipe") ||
            combined.contains("lavapipe") ||
            combined.contains("android emulator") ||
            combined.contains("goldfish") ||
            combined.contains("ranchu") ||
            combined.contains("virgl") ||
            combined.contains("subzero")
        if (isSoftware) {
            return GpuProbeInfo(r, v, ver, GpuVendor.SOFTWARE, isSoftwareGpu = true)
        }
        val gpuVendor = when {
            combined.contains("maleoon") -> GpuVendor.MALEOON
            combined.contains("mali") -> GpuVendor.MALI
            combined.contains("adreno") -> GpuVendor.ADRENO
            combined.contains("powervr") || combined.contains("imagination") -> GpuVendor.POWERVR
            else -> GpuVendor.OTHER
        }
        return GpuProbeInfo(r, v, ver, gpuVendor, isSoftwareGpu = false)
    }

    /** Parses ARM64 ISA features (`asimdhp`/`fphp`, `asimddp`, `i8mm`, `sve2`) from `/proc/cpuinfo`. */
    fun parseCpuInfoIsaFeatures(cpuinfoText: String): CpuIsaFeatures {
        var fp16 = false
        var dotprod = false
        var i8mm = false
        var sve2 = false
        for (line in cpuinfoText.lineSequence()) {
            val low = line.lowercase()
            if (!low.contains("features") && !low.contains("flags")) continue
            val colon = low.indexOf(':')
            if (colon < 0) continue
            for (tok in low.substring(colon + 1).trim().split(Regex("\\s+"))) {
                when (tok) {
                    "asimdhp", "fphp" -> fp16 = true
                    "asimddp" -> dotprod = true
                    "i8mm" -> i8mm = true
                    "sve2" -> sve2 = true
                }
            }
        }
        return CpuIsaFeatures(fp16 = fp16, dotprod = dotprod, i8mm = i8mm, sve2 = sve2)
    }

    /**
     * Deduplicates 2-way SMT sibling threads (e.g. Kirin 9000S/9010/9020 Taishan 12-thread CPUs)
     * by `(physicalPackageId, coreId)` and counts physical big/mid cores by `maxFreqKhz`.
     * Always reports `physicalBigCores = 4` (never 12!) on 1+3 Taishan SMT + 4 A510 silicon.
     */
    fun analyzeCpuTopology(cores: List<CpuCoreTopologyEntry>, isKirin: Boolean = false): CpuTopologySummary {
        if (cores.isEmpty()) {
            return CpuTopologySummary(
                logicalCores = 0,
                physicalCores = 0,
                physicalBigCores = 4,
                recommendedThreads = 4,
                hasSmt = false,
            )
        }
        val physCoreMaxFreq = LinkedHashMap<Pair<Int, Int>, Long>()
        var hasSmt = false
        var validCoreIds = false
        for (c in cores) {
            if (c.coreId >= 0) {
                val key = c.physicalPackageId to c.coreId
                if (key in physCoreMaxFreq) hasSmt = true
                validCoreIds = true
                val prev = physCoreMaxFreq[key] ?: 0L
                if (c.maxFreqKhz >= prev) physCoreMaxFreq[key] = c.maxFreqKhz
            }
        }
        // Guard against kernels that report core_id=0 for all CPUs.
        if (!validCoreIds || (physCoreMaxFreq.size == 1 && cores.size >= 4)) {
            physCoreMaxFreq.clear()
            hasSmt = false
            for (c in cores) {
                physCoreMaxFreq[0 to c.cpuId] = c.maxFreqKhz
            }
        }
        val physicalCores = physCoreMaxFreq.size
        var minFreq = Long.MAX_VALUE
        var maxFreq = 0L
        for (f in physCoreMaxFreq.values) {
            if (f > 0L) {
                if (f < minFreq) minFreq = f
                if (f > maxFreq) maxFreq = f
            }
        }
        val physicalBigCores = if (maxFreq == 0L || maxFreq == minFreq) {
            minOf(physicalCores, 4)
        } else {
            val bigThreshold = minFreq + (minFreq / 10L)
            val bigCount = physCoreMaxFreq.values.count { it > bigThreshold }
            if (bigCount > 0) bigCount else minOf(physicalCores, 4)
        }
        // Suppress unused warning while keeping API aligned with kirin_probe.cpp
        @Suppress("UNUSED_VARIABLE")
        val kirinHint = isKirin
        return CpuTopologySummary(
            logicalCores = cores.size,
            physicalCores = physicalCores,
            physicalBigCores = physicalBigCores,
            recommendedThreads = physicalBigCores.coerceIn(2, 4),
            hasSmt = hasSmt,
        )
    }

    /** Verifies zero Google Mobile Services (`com.google.android.gms.*`) classes are present in the APK. */
    fun checkGmsFree(classLoader: ClassLoader? = DeviceCapabilityProbe::class.java.classLoader): Boolean {
        val forbidden = listOf(
            "com.google.android.gms.common.GoogleApiAvailability",
            "com.google.android.gms.tflite.java.TfLite",
            "com.google.mlkit.vision.text.TextRecognition",
        )
        for (cls in forbidden) {
            val present = try {
                Class.forName(cls, false, classLoader)
                true
            } catch (_: Throwable) {
                false
            }
            if (present) return false
        }
        return true
    }

    private fun readSysfsCpuTopology(): List<CpuCoreTopologyEntry> {
        val out = ArrayList<CpuCoreTopologyEntry>(16)
        for (cpu in 0 until 64) {
            val base = "/sys/devices/system/cpu/cpu$cpu"
            val coreId = readSysfsInt("$base/topology/core_id")
            val pkgId = readSysfsInt("$base/topology/physical_package_id") ?: 0
            val maxFreq = readSysfsLong("$base/cpufreq/cpuinfo_max_freq")
            if (coreId == null && maxFreq == null) {
                if (cpu > 0) break
                continue
            }
            out.add(CpuCoreTopologyEntry(cpu, pkgId, coreId ?: -1, maxFreq ?: 0L))
        }
        return out
    }

    private fun readSysfsInt(path: String): Int? =
        runCatching { File(path).takeIf { it.isFile }?.readText(Charsets.UTF_8)?.trim()?.toInt() }.getOrNull()

    private fun readSysfsLong(path: String): Long? =
        runCatching { File(path).takeIf { it.isFile }?.readText(Charsets.UTF_8)?.trim()?.toLong() }.getOrNull()

    private fun anyFileExists(vararg paths: String): Boolean =
        paths.any { runCatching { File(it).exists() }.getOrDefault(false) }

    private fun getSystemProperty(key: String): String = runCatching {
        val cls = Class.forName("android.os.SystemProperties")
        val method = cls.getMethod("get", String::class.java, String::class.java)
        (method.invoke(null, key, "") as? String).orEmpty().trim()
    }.getOrDefault("")

    private fun safeBuild(block: () -> String?): String =
        runCatching { block().orEmpty().trim() }.getOrDefault("")

    private fun safeBuildInt(block: () -> Int): Int =
        runCatching { block() }.getOrDefault(0)

    /** Queries offscreen 1x1 EGL PBuffer for `GL_RENDERER` / `GL_VENDOR` / `GL_VERSION`. */
    private fun probeEglGpu(): GpuProbeInfo = runCatching {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == null || display == EGL14.EGL_NO_DISPLAY) return@runCatching GpuProbeInfo()
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) return@runCatching GpuProbeInfo()

        val prevDisplay = EGL14.eglGetCurrentDisplay()
        val prevDraw = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
        val prevRead = EGL14.eglGetCurrentSurface(EGL14.EGL_READ)
        val prevCtx = EGL14.eglGetCurrentContext()

        val attribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
            return@runCatching GpuProbeInfo()
        }
        val config = configs[0] ?: return@runCatching GpuProbeInfo()
        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        val ctx = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        if (ctx == null || ctx == EGL14.EGL_NO_CONTEXT) return@runCatching GpuProbeInfo()

        val surfAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        val surf = EGL14.eglCreatePbufferSurface(display, config, surfAttribs, 0)
        if (surf == null || surf == EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroyContext(display, ctx)
            return@runCatching GpuProbeInfo()
        }

        try {
            if (!EGL14.eglMakeCurrent(display, surf, surf, ctx)) {
                return@runCatching GpuProbeInfo()
            }
            val renderer = GLES20.glGetString(GLES20.GL_RENDERER).orEmpty()
            val vendor = GLES20.glGetString(GLES20.GL_VENDOR).orEmpty()
            val glVersion = GLES20.glGetString(GLES20.GL_VERSION).orEmpty()
            classifyGpu(renderer, vendor, glVersion)
        } finally {
            if (prevDisplay != null && prevDisplay != EGL14.EGL_NO_DISPLAY && prevCtx != null && prevCtx != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglMakeCurrent(prevDisplay, prevDraw, prevRead, prevCtx)
            } else {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            }
            EGL14.eglDestroySurface(display, surf)
            EGL14.eglDestroyContext(display, ctx)
        }
    }.getOrDefault(GpuProbeInfo())
}
