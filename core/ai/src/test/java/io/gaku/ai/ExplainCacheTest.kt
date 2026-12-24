package io.gaku.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExplainCacheTest {

    @Test
    fun `ExplainCacheKey produces deterministic SHA-256 and distinguishes model, thinking level, word, language, and image`() {
        val base = ExplainRequest(
            sentence = "  彼は もう  帰ったよ。 ",
            selectedWord = "帰った",
            targetLanguage = "English",
            modelId = HeliumModelPreset.GEMINI_HELIUM.modelId,
            thinkingLevel = ThinkingLevel.LOW,
        )
        val normalizedSame = base.copy(sentence = "彼は もう 帰ったよ。", targetLanguage = "english")

        val kBase = ExplainCacheKey.compute(base)
        assertEquals(64, kBase.length)
        assertEquals(kBase, ExplainCacheKey.compute(normalizedSame))
        assertNotEquals(kBase, ExplainCacheKey.compute(base.copy(thinkingLevel = ThinkingLevel.MEDIUM)))
        assertNotEquals(kBase, ExplainCacheKey.compute(base.copy(modelId = HeliumModelPreset.GEMINI_3_5_FLASH_LITE.modelId)))
        assertNotEquals(kBase, ExplainCacheKey.compute(base.copy(selectedWord = null)))
        assertNotEquals(kBase, ExplainCacheKey.compute(base.copy(targetLanguage = "Spanish")))
        assertNotEquals(kBase, ExplainCacheKey.compute(base.copy(cropJpegBytes = byteArrayOf(1, 2, 3))))
    }

    @Test
    fun `InMemoryExplainCache enforces LRU eviction and updates recency on get`() {
        var now = 1_000L
        val cache = InMemoryExplainCache(maxEntries = 3, clock = { now++ })

        cache.put("k1", "gemini-helium", ThinkingLevel.LOW, "m1")
        cache.put("k2", "gemini-helium", ThinkingLevel.LOW, "m2")
        cache.put("k3", "gemini-helium", ThinkingLevel.LOW, "m3")

        // Touch k1 so k2 becomes least-recently-used
        assertEquals("m1", cache.get("k1")?.markdown)

        // Adding k4 must evict k2
        cache.put("k4", "gemini-helium", ThinkingLevel.MEDIUM, "m4")

        assertEquals(3, cache.stats().entryCount)
        assertTrue(cache.stats().approximateBytes > 0L)
        assertNotNull(cache.get("k1"))
        assertNull(cache.get("k2"))
        assertNotNull(cache.get("k3"))
        assertNotNull(cache.get("k4"))

        cache.clear()
        assertEquals(0, cache.stats().entryCount)
    }

    @Test
    fun `RecentLinesRingBuffer keeps last 2 distinct lines and excludes current sentence`() {
        val ring = RecentLinesRingBuffer(capacity = 2)
        ring.record("一行目")
        ring.record("二行目")
        ring.record("二行目") // dedup consecutive
        assertEquals(listOf("一行目"), ring.previousLinesFor("二行目"))
        assertEquals(listOf("一行目", "二行目"), ring.previousLinesFor("三行目"))

        ring.record("三行目")
        assertEquals(listOf("二行目"), ring.previousLinesFor("三行目"))
        assertEquals(listOf("二行目", "三行目"), ring.previousLinesFor("四行目"))
    }

    @Test
    fun `HeliumConfig resolves custom model override when set, otherwise preset`() {
        val defaultCfg = HeliumConfig()
        assertEquals("gemini-helium", defaultCfg.resolvedModelId())

        val presetCfg = HeliumConfig(modelPreset = HeliumModelPreset.GEMINI_4_NEON)
        assertEquals("gemini-4-neon", presetCfg.resolvedModelId())

        val customCfg = HeliumConfig(
            modelPreset = HeliumModelPreset.GEMINI_4_NEON,
            customModelId = "  gemini-custom-preview  ",
        )
        assertEquals("gemini-custom-preview", customCfg.resolvedModelId())
    }
}
