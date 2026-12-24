package app.gaku.ocr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceCapabilityProbeAndSelectorTest {

    private class FakeBackend(
        override val description: String,
        override val inputShape: IntArray,
        override val outputShape: IntArray,
        override val isNonCpuFullyAccelerated: Boolean = false,
        private val outProducer: (FloatArray) -> FloatArray = {
            val n = outputShape.fold(1) { a, b -> a * b }
            FloatArray(n) { i -> ((i % 7) + 1) * 0.1f }
        },
    ) : InferenceBackend {
        override val inputLayout: TensorLayout = inferLayout(inputShape)
        var runCount = 0
        var closed = false
        override fun run(input: FloatArray): FloatArray {
            runCount++
            return outProducer(input)
        }
        override fun close() { closed = true }
    }

    private fun kirin9010Caps(hiAi: Boolean = false, gpuRenderer: String = "Maleoon 910"): DeviceCapabilities {
        // Kirin 9010: 1+3 Taishan V121 (2-way SMT = 8 logical) + 4 Cortex-A510 = 12 logical CPUs
        val cores = listOf(
            CpuCoreTopologyEntry(0, 0, 0, 1530000),
            CpuCoreTopologyEntry(1, 0, 1, 1530000),
            CpuCoreTopologyEntry(2, 0, 2, 1530000),
            CpuCoreTopologyEntry(3, 0, 3, 1530000),
            // 3 mid Taishan cores with 2-way SMT (core_id 4,5,6 duplicated)
            CpuCoreTopologyEntry(4, 0, 4, 2180000),
            CpuCoreTopologyEntry(5, 0, 4, 2180000),
            CpuCoreTopologyEntry(6, 0, 5, 2180000),
            CpuCoreTopologyEntry(7, 0, 5, 2180000),
            CpuCoreTopologyEntry(8, 0, 6, 2180000),
            CpuCoreTopologyEntry(9, 0, 6, 2180000),
            // 1 prime Taishan core with 2-way SMT (core_id 7 duplicated)
            CpuCoreTopologyEntry(10, 0, 7, 2300000),
            CpuCoreTopologyEntry(11, 0, 7, 2300000),
        )
        val topo = DeviceCapabilityProbe.analyzeCpuTopology(cores, isKirin = true)
        return DeviceCapabilities(
            manufacturer = "HUAWEI",
            hardware = "kirin9010",
            board = "kirin9010",
            platform = "kirin9010",
            socModel = "Kirin 9010",
            chipname = "hi36b0",
            emuiApiLevel = "",
            harmonyVersion = "4.2.0",
            sdkInt = 31,
            isKirin = true,
            kirinGeneration = KirinGeneration.KIRIN_9010,
            gpu = DeviceCapabilityProbe.classifyGpu(gpuRenderer, "Huawei", "OpenGL ES 3.2"),
            topology = topo,
            isa = CpuIsaFeatures(fp16 = true, dotprod = true, i8mm = true),
            hasAiClient = hiAi,
            hasHiai = hiAi,
            hasHiaiHclRuntime = false,
            hasOpenCl = true,
            gmsFree = true,
            probedViaNative = false,
        )
    }

    private val testTier = OcrModelTierManager.defaultVerifiedSpecs()
        .first { it.tierId == OcrModelTierId.BALANCED_FP16 }

    @Test
    fun kirinSocClassificationAndTaishanSmtDeduplication() {
        assertEquals(KirinGeneration.KIRIN_980, DeviceCapabilityProbe.classifyKirinSoc(platform = "hi3680"))
        assertEquals(KirinGeneration.KIRIN_990, DeviceCapabilityProbe.classifyKirinSoc(platform = "kirin990"))
        assertEquals(KirinGeneration.KIRIN_9000, DeviceCapabilityProbe.classifyKirinSoc(board = "baltimore"))
        assertEquals(KirinGeneration.KIRIN_9000S, DeviceCapabilityProbe.classifyKirinSoc(hardware = "charlotte"))
        assertEquals(KirinGeneration.KIRIN_9010, DeviceCapabilityProbe.classifyKirinSoc(chipname = "hi36b0"))
        assertEquals(KirinGeneration.KIRIN_9020, DeviceCapabilityProbe.classifyKirinSoc(socModel = "Kirin 9020"))
        assertEquals(KirinGeneration.KIRIN_9030, DeviceCapabilityProbe.classifyKirinSoc(platform = "kirin9030"))
        assertEquals(KirinGeneration.NON_KIRIN, DeviceCapabilityProbe.classifyKirinSoc(platform = "taro", socModel = "SM8450"))

        val caps = kirin9010Caps()
        assertEquals(12, caps.topology.logicalCores)
        assertEquals(8, caps.topology.physicalCores)
        assertEquals(4, caps.topology.physicalBigCores)
        assertEquals(4, caps.topology.recommendedThreads)
        assertTrue(caps.topology.hasSmt)
        // Must NEVER oversubscribe Taishan SMT to 8 or 12 even if user requests 8!
        assertEquals(4, caps.optimalCpuThreads(8))
        assertEquals(4, caps.optimalCpuThreads(12))
        assertEquals(2, caps.optimalCpuThreads(2))
    }

    @Test
    fun cpuInfoIsaAndGpuClassifierAndGmsFreeCheck() {
        val isa = DeviceCapabilityProbe.parseCpuInfoIsaFeatures(
            "Features\t: fp asimd evtstrm aes pmull sha1 sha2 crc32 atomics fphp asimdhp cpuid asimdrdm jscvt fcma lrcpc dcpop sha3 asimddp i8mm sve2"
        )
        assertTrue(isa.fp16)
        assertTrue(isa.dotprod)
        assertTrue(isa.i8mm)
        assertTrue(isa.sve2)

        val maleoon = DeviceCapabilityProbe.classifyGpu("Maleoon 910", "Huawei")
        assertEquals(GpuVendor.MALEOON, maleoon.vendor)
        assertFalse(maleoon.isSoftwareGpu)

        val mali = DeviceCapabilityProbe.classifyGpu("Mali-G78", "ARM")
        assertEquals(GpuVendor.MALI, mali.vendor)
        assertFalse(mali.isSoftwareGpu)

        val swift = DeviceCapabilityProbe.classifyGpu("Android Emulator OpenGL ES Translator (Google SwiftShader)", "Google")
        assertEquals(GpuVendor.SOFTWARE, swift.vendor)
        assertTrue(swift.isSoftwareGpu)

        val llvmpipe = DeviceCapabilityProbe.classifyGpu("llvmpipe (LLVM 15.0.7, 256 bits)", "Mesa")
        assertTrue(llvmpipe.isSoftwareGpu)

        assertTrue("Zero GMS classes must be present in core:ocr", DeviceCapabilityProbe.checkGmsFree())
    }

    @Test
    fun parsesNativeKirinProbeJson() {
        val json = """
            {"platform":"kirin9010","socModel":"Kirin 9010","chipname":"hi36b0","emuiApiLevel":"","harmonyVersion":"4.2.0",
             "isKirin":true,"kirinGen":"KIRIN_9010","logicalCores":12,"physicalCores":8,"physicalBigCores":4,
             "recommendedThreads":4,"hasSmt":true,"isaFp16":true,"isaDotprod":true,"isaI8mm":true,"isaSve2":false,
             "hasAiClient":true,"hasHiai":true,"hasHiaiHclRuntime":false,"hasOpenCl":true}
        """.trimIndent()
        val caps = DeviceCapabilityProbe.parseNativeProbeJson(json, gpu = DeviceCapabilityProbe.classifyGpu("Maleoon 910"))
        assertNotNull(caps)
        assertTrue(caps!!.isKirin)
        assertTrue(caps.probedViaNative)
        assertEquals(KirinGeneration.KIRIN_9010, caps.kirinGeneration)
        assertEquals(4, caps.topology.physicalBigCores)
        assertTrue(caps.hiAiDetected)
    }

    @Test
    fun huaweiKirinTier1NpuActiveWhenHiAiHealthy() {
        val caps = kirin9010Caps(hiAi = true)
        val cache = InMemoryGpuDecisionCache()
        val selector = KirinBackendSelector(caps, cache)

        val provider = object : TieredBackendProvider {
            override val supportsKirinNpu = true
            override fun createKirinNpuPair(threads: Int) = SelectedBackendPair(
                det = FakeBackend("MindSpore-HiAI Kirin NPU", intArrayOf(1, 3, 16, 16), intArrayOf(1, 1, 16, 16), isNonCpuFullyAccelerated = true),
                rec = FakeBackend("MindSpore-HiAI Kirin NPU", intArrayOf(1, 3, 4, 16), intArrayOf(1, 4, 6), isNonCpuFullyAccelerated = true),
                charsetLines = listOf("あ", "い", "う", "え"),
            )
            override fun createLiteRtGpu(kind: ModelKind, config: GpuAttemptConfig, caps: DeviceCapabilities) = error("Should not fall back")
            override fun createLiteRtCpu(kind: ModelKind, threads: Int, caps: DeviceCapabilities) = error("Should not fall back")
            override fun loadLiteRtCharsetLines() = listOf("あ", "い")
        }

        val bundle = selector.select(provider, BackendOptions(accelerator = "auto", threads = 8), testTier, "hash1")
        assertEquals(ActiveBackendTier.KIRIN_NPU, bundle.telemetry.activeTier)
        assertTrue(bundle.telemetry.fullyAccelerated)
        assertTrue(bundle.telemetry.hiAiDetected)
        assertEquals(4, bundle.telemetry.threadsUsed)
        assertEquals(6, bundle.charset.size)
        assertNull(bundle.telemetry.fallbackReason)
    }

    @Test
    fun maleoonGpuDisablesShaderCacheAndFallsBackToXnnpackOnNanDrift() {
        val caps = kirin9010Caps(hiAi = false, gpuRenderer = "Maleoon 910")
        val cache = InMemoryGpuDecisionCache()
        val selector = KirinBackendSelector(caps, cache)

        val attemptedConfigs = ArrayList<GpuAttemptConfig>()
        val createdGpuBackends = ArrayList<FakeBackend>()
        val provider = object : TieredBackendProvider {
            override val supportsKirinNpu = true
            override fun createKirinNpuPair(threads: Int) = error("HiAI absent, must skip Tier 1")
            override fun createLiteRtGpu(kind: ModelKind, config: GpuAttemptConfig, caps: DeviceCapabilities): InferenceBackend {
                attemptedConfigs.add(config)
                // Simulate Maleoon NaN drift on GPU
                return FakeBackend(
                    "LiteRT 2.5 GPU ${config.backend}",
                    intArrayOf(1, 8, 8, 3),
                    intArrayOf(1, 8, 8, 1),
                    isNonCpuFullyAccelerated = true,
                    outProducer = { FloatArray(64) { Float.NaN } },
                ).also { createdGpuBackends.add(it) }
            }
            override fun createLiteRtCpu(kind: ModelKind, threads: Int, caps: DeviceCapabilities): InferenceBackend =
                FakeBackend("LiteRT 2.5 XNNPACK-FP16 (${threads}T)", intArrayOf(1, 8, 8, 3), intArrayOf(1, 8, 8, 1))
            override fun loadLiteRtCharsetLines() = listOf("あ", "い")
        }

        val bundle = selector.select(provider, BackendOptions(accelerator = "auto", threads = 12), testTier, "hash_maleoon")

        // Verify Maleoon shader cache was disabled on EVERY attempt!
        assertTrue(attemptedConfigs.isNotEmpty())
        assertTrue(attemptedConfigs.all { !it.allowShaderCache })
        // Verify failed GPU backends were cleanly closed
        assertTrue(createdGpuBackends.all { it.closed })
        // Verify fallback to XNNPACK-FP16 with 4T big-core cap
        assertEquals(ActiveBackendTier.LITERT_CPU_XNNPACK, bundle.telemetry.activeTier)
        assertEquals(4, bundle.telemetry.threadsUsed)
        assertTrue(bundle.telemetry.activeBadge.contains("LiteRT 2.5 • Kirin 9010 • XNNPACK-FP16 (4T)"))
        assertNotNull(bundle.telemetry.fallbackReason)
        assertTrue(bundle.telemetry.fallbackReason!!.contains("NaN"))

        // Second selection should hit cached rejection and skip GPU probing completely!
        val beforeAttempts = attemptedConfigs.size
        val bundle2 = selector.select(provider, BackendOptions(accelerator = "auto", threads = 12), testTier, "hash_maleoon")
        assertEquals(beforeAttempts, attemptedConfigs.size)
        assertEquals(ActiveBackendTier.LITERT_CPU_XNNPACK, bundle2.telemetry.activeTier)
    }

    @Test
    fun softwareGpuRejectedImmediatelyWithoutGpuCreation() {
        val caps = kirin9010Caps(hiAi = false, gpuRenderer = "Google SwiftShader")
        val cache = InMemoryGpuDecisionCache()
        val selector = KirinBackendSelector(caps, cache)
        var gpuTried = false

        val provider = object : TieredBackendProvider {
            override val supportsKirinNpu = false
            override fun createLiteRtGpu(kind: ModelKind, config: GpuAttemptConfig, caps: DeviceCapabilities): InferenceBackend {
                gpuTried = true
                error("Should never be called on SwiftShader")
            }
            override fun createLiteRtCpu(kind: ModelKind, threads: Int, caps: DeviceCapabilities) =
                FakeBackend("LiteRT 2.5 XNNPACK-FP16 (${threads}T)", intArrayOf(1, 8, 8, 3), intArrayOf(1, 8, 8, 1))
            override fun loadLiteRtCharsetLines() = listOf("漢", "字")
        }

        val bundle = selector.select(provider, BackendOptions(accelerator = "auto", threads = 4), testTier, "hash_sw")
        assertFalse(gpuTried)
        assertEquals(ActiveBackendTier.LITERT_CPU_XNNPACK, bundle.telemetry.activeTier)
        assertTrue(bundle.telemetry.fallbackReason!!.contains("Software GPU rejected"))
    }

    @Test
    fun maliGpuPassesSanityCachesDecisionAndSkipsRedundantSanityOnSecondLaunch() {
        val caps = kirin9010Caps(hiAi = false, gpuRenderer = "Mali-G78").copy(
            kirinGeneration = KirinGeneration.KIRIN_9000,
            socModel = "Kirin 9000",
        )
        val cache = InMemoryGpuDecisionCache()
        val selector = KirinBackendSelector(caps, cache)
        val gpuBackends = ArrayList<FakeBackend>()

        val provider = object : TieredBackendProvider {
            override val supportsKirinNpu = false
            override fun createLiteRtGpu(kind: ModelKind, config: GpuAttemptConfig, caps: DeviceCapabilities): InferenceBackend {
                assertTrue("Mali GPU should permit shader cache", config.allowShaderCache)
                val outShape = if (kind == ModelKind.DET) intArrayOf(1, 8, 8, 1) else intArrayOf(1, 4, 6)
                val inShape = if (kind == ModelKind.DET) intArrayOf(1, 8, 8, 3) else intArrayOf(1, 4, 8, 3)
                return FakeBackend("LiteRT 2.5 GPU ${config.backend}", inShape, outShape, isNonCpuFullyAccelerated = true)
                    .also { gpuBackends.add(it) }
            }
            override fun createLiteRtCpu(kind: ModelKind, threads: Int, caps: DeviceCapabilities) = error("Should use GPU")
            override fun loadLiteRtCharsetLines() = listOf("漢", "字", "語", "学")
        }

        val first = selector.select(provider, BackendOptions(accelerator = "auto"), testTier, "hash_mali")
        assertEquals(ActiveBackendTier.LITERT_GPU, first.telemetry.activeTier)
        assertTrue(first.telemetry.fullyAccelerated)
        assertTrue(first.telemetry.activeBadge.contains("Mali-G78 GPU"))
        // Sanity check ran once per model
        assertEquals(1, gpuBackends[0].runCount)
        assertEquals(1, gpuBackends[1].runCount)

        // Second launch uses cached Verified decision -> zero extra sanity check runs!
        val second = selector.select(provider, BackendOptions(accelerator = "auto"), testTier, "hash_mali")
        assertEquals(ActiveBackendTier.LITERT_GPU, second.telemetry.activeTier)
        assertEquals(0, gpuBackends[2].runCount)
        assertEquals(0, gpuBackends[3].runCount)
    }
}
