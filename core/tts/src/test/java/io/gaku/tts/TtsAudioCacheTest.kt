package io.gaku.tts

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TtsAudioCacheTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `SHA-256 key is deterministic and normalizes whitespace`() {
        val k1 = TtsAudioCache.computeKey(
            backend = TtsBackend.GEMINI_TTS,
            voiceOrModel = "gemini-3.8-flash-lite-tts:Kore",
            rate = 1.0f,
            pitch = 1.0f,
            text = "  今日は　\n  いい天気ですね。 ",
        )
        val k2 = TtsAudioCache.computeKey(
            backend = TtsBackend.GEMINI_TTS,
            voiceOrModel = "gemini-3.8-flash-lite-tts:Kore",
            rate = 1.0f,
            pitch = 1.0f,
            text = "今日は いい天気ですね。",
        )
        val kDifferentVoice = TtsAudioCache.computeKey(
            backend = TtsBackend.GEMINI_TTS,
            voiceOrModel = "gemini-3.8-flash-lite-tts:Leda",
            rate = 1.0f,
            pitch = 1.0f,
            text = "今日は いい天気ですね。",
        )
        val kDifferentRate = TtsAudioCache.computeKey(
            backend = TtsBackend.GEMINI_TTS,
            voiceOrModel = "gemini-3.8-flash-lite-tts:Kore",
            rate = 1.25f,
            pitch = 1.0f,
            text = "今日は いい天気ですね。",
        )

        assertEquals(64, k1.length)
        assertEquals(k1, k2)
        assertNotEquals(k1, kDifferentVoice)
        assertNotEquals(k1, kDifferentRate)
    }

    @Test
    fun `LRU eviction by maxFiles retains recently accessed entry`() {
        val cache = TtsAudioCache(
            cacheRootDir = tempFolder.newFolder("cache_files"),
            maxBytes = 1024 * 1024,
            maxFiles = 3,
        )

        val k1 = TtsAudioCache.computeKey(TtsBackend.GEMINI_TTS, "Kore", 1f, 1f, "一")
        val k2 = TtsAudioCache.computeKey(TtsBackend.GEMINI_TTS, "Kore", 1f, 1f, "二")
        val k3 = TtsAudioCache.computeKey(TtsBackend.GEMINI_TTS, "Kore", 1f, 1f, "三")
        val k4 = TtsAudioCache.computeKey(TtsBackend.GEMINI_TTS, "Kore", 1f, 1f, "四")

        cache.put(k1, byteArrayOf(1, 2, 3, 4), "wav")
        cache.put(k2, byteArrayOf(5, 6, 7, 8), "wav")
        cache.put(k3, byteArrayOf(9, 10, 11, 12), "wav")

        // Touch k1 so k2 becomes least-recently-used
        assertNotNull(cache.get(k1))

        // Inserting k4 must evict k2 (not k1!)
        cache.put(k4, byteArrayOf(13, 14, 15, 16), "wav")

        assertEquals(3, cache.stats().fileCount)
        assertNotNull("k1 was recently touched and must survive", cache.get(k1))
        assertNull("k2 was LRU and must be evicted", cache.get(k2))
        assertNotNull(cache.get(k3))
        assertNotNull(cache.get(k4))
    }

    @Test
    fun `LRU eviction by maxBytes stays within byte budget`() {
        val cache = TtsAudioCache(
            cacheRootDir = tempFolder.newFolder("cache_bytes"),
            maxBytes = 250,
            maxFiles = 500,
        )

        val k1 = TtsAudioCache.computeKey(TtsBackend.GOOGLE_CLOUD_TTS, "Leda", 1f, 1f, "一番")
        val k2 = TtsAudioCache.computeKey(TtsBackend.GOOGLE_CLOUD_TTS, "Leda", 1f, 1f, "二番")
        val k3 = TtsAudioCache.computeKey(TtsBackend.GOOGLE_CLOUD_TTS, "Leda", 1f, 1f, "三番")

        cache.put(k1, ByteArray(100) { 1 }, "ogg")
        cache.put(k2, ByteArray(100) { 2 }, "ogg")
        assertEquals(200L, cache.stats().totalBytes)

        // Touch k1 so k2 is evicted when adding 120 bytes (total would be 320 > 250)
        assertNotNull(cache.get(k1))
        cache.put(k3, ByteArray(120) { 3 }, "ogg")

        val stats = cache.stats()
        assertTrue("Total bytes ${stats.totalBytes} must be <= 250", stats.totalBytes <= 250L)
        assertNotNull(cache.get(k1))
        assertNull(cache.get(k2))
        val f3 = cache.get(k3)
        assertNotNull(f3)
        assertTrue(f3!!.name.endsWith(".ogg"))
        assertArrayEquals(ByteArray(120) { 3 }, f3.readBytes())

        cache.clear()
        assertEquals(0, cache.stats().fileCount)
        assertEquals(0L, cache.stats().totalBytes)
    }
}
