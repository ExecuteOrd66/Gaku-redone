package io.gaku.tts

import com.google.gson.JsonParser
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64
import java.util.concurrent.TimeUnit

class TtsProvidersAndCoordinatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var audioCache: TtsAudioCache
    private lateinit var fakePlayer: FakeAudioPlayer
    private lateinit var fakeLocalProvider: FakeLocalTtsProvider

    private class FakeAudioPlayer : AudioPlayer {
        val playedFiles = mutableListOf<File>()
        var stopCalls = 0
        var shouldSucceed = true

        override suspend fun playFile(file: File): Boolean {
            playedFiles.add(file)
            return shouldSucceed
        }

        override fun stop() {
            stopCalls++
        }

        override fun release() = Unit
    }

    private class FakeLocalTtsProvider(private val cache: TtsAudioCache) : TtsProvider {
        override val backend: TtsBackend = TtsBackend.LOCAL
        val spokenTexts = mutableListOf<String>()
        var missingData = false
        var stopCalls = 0

        override suspend fun speak(text: String, config: TtsConfig, timeoutMs: Long): TtsResult {
            spokenTexts.add(text)
            if (missingData) {
                return TtsResult(
                    success = false,
                    backendUsed = TtsBackend.LOCAL,
                    missingVoiceData = true,
                    errorMessage = "Missing JP data",
                )
            }
            return TtsResult(success = true, backendUsed = TtsBackend.LOCAL)
        }

        override suspend fun synthesizeToFile(text: String, config: TtsConfig, timeoutMs: Long): TtsResult {
            val key = TtsAudioCache.computeKey(TtsBackend.LOCAL, "local", config.clampedSpeechRate(), config.clampedPitch(), text)
            val file = cache.put(key, byteArrayOf('R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte(), 1, 2), "wav")
            return TtsResult(success = true, backendUsed = TtsBackend.LOCAL, cachedAudioFile = file, mimeType = "audio/wav")
        }

        override fun stop() {
            stopCalls++
        }

        override fun release() = Unit
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        audioCache = TtsAudioCache(tempFolder.newFolder("tts_cache_root"))
        fakePlayer = FakeAudioPlayer()
        fakeLocalProvider = FakeLocalTtsProvider(audioCache)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `GeminiTtsProvider sends verified v1beta interactions payload, wraps L16 PCM to WAV, and caches replays`() = runTest {
        // Raw 16-bit PCM bytes (headerless audio/l16) -> must be wrapped in valid RIFF/WAVE header
        val rawPcm = ByteArray(160) { it.toByte() }
        val encodedPcm = Base64.getEncoder().encodeToString(rawPcm)
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "id": "int_tts_1",
                      "steps": [
                        {
                          "type": "model_output",
                          "content": [
                            {
                              "type": "audio",
                              "mime_type": "audio/l16;rate=24000",
                              "data": "$encodedPcm"
                            }
                          ]
                        }
                      ]
                    }
                    """.trimIndent(),
                ),
        )

        val provider = GeminiTtsProvider(
            apiKeyProvider = { "test-gemini-key" },
            audioCache = audioCache,
            audioPlayer = fakePlayer,
            baseUrl = server.url("/").toString(),
        )
        val config = TtsConfig(
            backend = TtsBackend.GEMINI_TTS,
            geminiModel = GeminiTtsModels.FLASH_LITE,
            geminiVoice = GeminiTtsVoices.DEFAULT,
        )

        // First call hits network
        val first = provider.speak("おはようございます。", config, timeoutMs = 5_000L)
        assertTrue(first.success)
        assertFalse(first.fromCache)
        assertEquals(TtsBackend.GEMINI_TTS, first.backendUsed)
        assertNotNull(first.cachedAudioFile)
        assertTrue(first.cachedAudioFile!!.name.endsWith(".wav"))

        // Verify valid RIFF/WAVE header was prepended (44 + 160 bytes)
        val savedBytes = first.cachedAudioFile!!.readBytes()
        assertEquals(44 + rawPcm.size, savedBytes.size)
        assertEquals("RIFF", String(savedBytes, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(savedBytes, 8, 4, Charsets.US_ASCII))

        // Verify wire request format & auth header
        val recorded = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("/v1beta/interactions", recorded.path)
        assertEquals("test-gemini-key", recorded.getHeader("x-goog-api-key"))
        assertNull("Api-Revision header must NOT be sent", recorded.getHeader("Api-Revision"))

        val bodyJson = JsonParser.parseString(recorded.body.readUtf8()).asJsonObject
        assertEquals("gemini-3.8-flash-lite-tts", bodyJson.get("model").asString)
        assertEquals(false, bodyJson.get("store").asBoolean)
        assertEquals("audio", bodyJson.getAsJsonObject("response_format").get("type").asString)
        assertEquals(
            "Kore",
            bodyJson.getAsJsonObject("generation_config")
                .getAsJsonArray("speech_config")[0].asJsonObject
                .get("voice").asString,
        )
        val annotation = bodyJson.getAsJsonArray("input")[0].asJsonObject
            .getAsJsonArray("content")[0].asJsonObject
            .getAsJsonArray("annotations")[0].asJsonObject
        assertEquals("speech_metadata", annotation.get("type").asString)

        // Second call hits cache with zero extra HTTP calls
        val second = provider.speak("おはようございます。", config, timeoutMs = 5_000L)
        assertTrue(second.success)
        assertTrue(second.fromCache)
        assertEquals(1, server.requestCount)
        assertEquals(2, fakePlayer.playedFiles.size)
    }

    @Test
    fun `GoogleCloudTtsProvider synthesizes OGG_OPUS for Chirp3-HD without pitch and MP3 with pitch for Neural2`() = runTest {
        val fakeOgg = "OggS-fake-opus-audio".toByteArray()
        val fakeMp3 = "ID3-fake-mp3-audio".toByteArray()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"audioContent":"${Base64.getEncoder().encodeToString(fakeOgg)}"}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"audioContent":"${Base64.getEncoder().encodeToString(fakeMp3)}"}"""),
        )

        val provider = GoogleCloudTtsProvider(
            apiKeyProvider = { "test-gcp-key" },
            audioCache = audioCache,
            audioPlayer = fakePlayer,
            baseUrl = server.url("/").toString(),
        )

        // 1) Chirp3-HD with OGG_OPUS (must omit pitch)
        val chirpConfig = TtsConfig(
            backend = TtsBackend.GOOGLE_CLOUD_TTS,
            cloudVoice = "ja-JP-Chirp3-HD-Leda",
            cloudAudioEncoding = CloudAudioEncoding.OGG_OPUS,
            speechRate = 1.2f,
            pitch = 1.5f,
        )
        val res1 = provider.speak("ありがとう", chirpConfig, timeoutMs = 5_000L)
        assertTrue(res1.success)
        assertFalse(res1.fromCache)
        assertTrue(res1.cachedAudioFile!!.name.endsWith(".ogg"))

        val req1 = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("/v1/text:synthesize", req1.path)
        assertEquals("test-gcp-key", req1.getHeader("X-Goog-Api-Key"))
        val json1 = JsonParser.parseString(req1.body.readUtf8()).asJsonObject
        val audioCfg1 = json1.getAsJsonObject("audioConfig")
        assertEquals("OGG_OPUS", audioCfg1.get("audioEncoding").asString)
        assertFalse("Chirp3-HD must omit pitch", audioCfg1.has("pitch"))

        // Replay hits cache (zero network)
        val res1Cached = provider.speak("ありがとう", chirpConfig, timeoutMs = 5_000L)
        assertTrue(res1Cached.fromCache)
        assertEquals(1, server.requestCount)

        // 2) Neural2 with MP3 (includes semitone pitch)
        val neuralConfig = TtsConfig(
            backend = TtsBackend.GOOGLE_CLOUD_TTS,
            cloudVoice = "ja-JP-Neural2-B",
            cloudAudioEncoding = CloudAudioEncoding.MP3,
            speechRate = 0.9f,
            pitch = 2.0f, // +12.0 semitones
        )
        val res2 = provider.synthesizeToFile("こんばんは", neuralConfig, timeoutMs = 5_000L)
        assertTrue(res2.success)
        assertTrue(res2.cachedAudioFile!!.name.endsWith(".mp3"))
        assertEquals(2, fakePlayer.playedFiles.size) // synthesizeToFile does NOT play audio

        val req2 = server.takeRequest(2, TimeUnit.SECONDS)!!
        val audioCfg2 = JsonParser.parseString(req2.body.readUtf8()).asJsonObject
            .getAsJsonObject("audioConfig")
        assertEquals("MP3", audioCfg2.get("audioEncoding").asString)
        assertEquals(12.0, audioCfg2.get("pitch").asDouble, 0.01)
    }

    @Test
    fun `TtsCoordinator seamlessly falls back to LocalSystemTts on HTTP 429 and tracks usage only on cache misses`() = runTest {
        // Enqueue 429 rate-limit response
        server.enqueue(
            MockResponse()
                .setResponseCode(429)
                .setBody("""{"error":{"message":"RESOURCE_EXHAUSTED"}}"""),
        )

        val usageTracker = InMemoryTtsUsageTracker { "2026-12" }
        val geminiProvider = GeminiTtsProvider(
            apiKeyProvider = { "valid-key" },
            audioCache = audioCache,
            audioPlayer = fakePlayer,
            baseUrl = server.url("/").toString(),
        )
        val cloudProvider = GoogleCloudTtsProvider(
            apiKeyProvider = { null },
            audioCache = audioCache,
            audioPlayer = fakePlayer,
            baseUrl = server.url("/").toString(),
        )

        val coordinator = TtsCoordinator(
            localProvider = fakeLocalProvider,
            geminiProvider = geminiProvider,
            cloudProvider = cloudProvider,
            audioCache = audioCache,
            usageTracker = usageTracker,
        )

        val config = TtsConfig(
            backend = TtsBackend.GEMINI_TTS,
            autoFallbackToLocal = true,
        )

        val result = coordinator.speak("日本語のテスト", config)
        assertTrue(result.success)
        assertEquals(TtsBackend.LOCAL, result.backendUsed)
        assertEquals(TtsBackend.GEMINI_TTS, result.fallbackFrom)
        assertNotNull(result.fallbackReason)
        assertTrue(result.fallbackReason!!.contains("429"))
        assertEquals(listOf("日本語のテスト"), fakeLocalProvider.spokenTexts)
        assertTrue(coordinator.status.value is TtsStatus.FallbackNotice)

        // Failed cloud call must NOT increment monthly usage
        assertEquals(0L, coordinator.getMonthlyUsage().geminiChars)
        coordinator.release()
    }

    @Test
    fun `TtsCoordinator enforces monthly character soft cap while allowing cached audio replays`() = runTest {
        val wavBytes = GeminiTtsProvider.ensureWavContainer(ByteArray(64), "audio/l16")
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """{"steps":[{"content":[{"type":"audio","mime_type":"audio/wav","data":"${Base64.getEncoder().encodeToString(wavBytes)}"}]}]}""",
                ),
        )

        val usageTracker = InMemoryTtsUsageTracker { "2026-12" }
        val geminiProvider = GeminiTtsProvider(
            apiKeyProvider = { "valid-key" },
            audioCache = audioCache,
            audioPlayer = fakePlayer,
            baseUrl = server.url("/").toString(),
        )
        val cloudProvider = GoogleCloudTtsProvider(
            apiKeyProvider = { null },
            audioCache = audioCache,
            audioPlayer = fakePlayer,
            baseUrl = server.url("/").toString(),
        )
        val coordinator = TtsCoordinator(
            localProvider = fakeLocalProvider,
            geminiProvider = geminiProvider,
            cloudProvider = cloudProvider,
            audioCache = audioCache,
            usageTracker = usageTracker,
        )

        // Cap at 6 chars: first 5-char line succeeds via Gemini, next 5-char new line trips cap -> falls back to local
        val config = TtsConfig(
            backend = TtsBackend.GEMINI_TTS,
            monthlyCharSoftCap = 6L,
            autoFallbackToLocal = true,
        )

        val r1 = coordinator.speak("こんにちは", config)
        assertTrue(r1.success)
        assertEquals(TtsBackend.GEMINI_TTS, r1.backendUsed)
        assertEquals(5L, coordinator.getMonthlyUsage().geminiChars)

        // Replaying cached "こんにちは" works even if it would exceed cap, and does NOT double-count chars!
        val r1Replay = coordinator.speak("こんにちは", config)
        assertTrue(r1Replay.success)
        assertTrue(r1Replay.fromCache)
        assertEquals(TtsBackend.GEMINI_TTS, r1Replay.backendUsed)
        assertEquals(5L, coordinator.getMonthlyUsage().geminiChars)

        // New uncached text ("さようなら" = 5 chars -> 10 > 6) triggers soft-cap fallback with zero HTTP call
        val r2 = coordinator.speak("さようなら", config)
        assertTrue(r2.success)
        assertEquals(TtsBackend.LOCAL, r2.backendUsed)
        assertEquals(TtsBackend.GEMINI_TTS, r2.fallbackFrom)
        assertTrue(r2.fallbackReason!!.contains("soft cap"))
        assertEquals(1, server.requestCount)
        coordinator.release()
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `TtsCoordinator Auto-TTS debounces rapid OCR changes and deduplicates identical text`() = runTest {
        val testDispatcher = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler)
        val coordinator = TtsCoordinator(
            localProvider = fakeLocalProvider,
            geminiProvider = GeminiTtsProvider({ null }, audioCache, fakePlayer, baseUrl = server.url("/").toString()),
            cloudProvider = GoogleCloudTtsProvider({ null }, audioCache, fakePlayer, baseUrl = server.url("/").toString()),
            audioCache = audioCache,
            dispatcher = testDispatcher,
        )

        val config = TtsConfig(
            enabled = true,
            autoSpeakOnOcr = true,
            backend = TtsBackend.LOCAL,
            autoSpeakDebounceMs = 300L,
        )

        coordinator.onOcrTextChanged("最初", config)
        testScheduler.advanceTimeBy(100L)
        testScheduler.runCurrent()
        coordinator.onOcrTextChanged("二番目", config)
        testScheduler.advanceTimeBy(100L)
        testScheduler.runCurrent()
        coordinator.onOcrTextChanged("最終テキスト", config)

        // Before 300ms debounce elapses, nothing has been spoken yet
        testScheduler.advanceTimeBy(250L)
        testScheduler.runCurrent()
        assertTrue(fakeLocalProvider.spokenTexts.isEmpty())

        // After 300ms elapses, only the final sentence is spoken
        testScheduler.advanceTimeBy(100L)
        testScheduler.runCurrent()
        assertEquals(listOf("最終テキスト"), fakeLocalProvider.spokenTexts)

        // Identical text (with extra whitespace) is deduplicated
        coordinator.onOcrTextChanged("  最終テキスト  ", config)
        testScheduler.advanceTimeBy(400L)
        testScheduler.runCurrent()
        assertEquals(listOf("最終テキスト"), fakeLocalProvider.spokenTexts)

        // After reset, same text can be spoken again
        coordinator.resetAutoSpeakDedup()
        coordinator.onOcrTextChanged("最終テキスト", config)
        testScheduler.advanceTimeBy(400L)
        testScheduler.runCurrent()
        assertEquals(listOf("最終テキスト", "最終テキスト"), fakeLocalProvider.spokenTexts)
        coordinator.release()
    }

    @Test
    fun `TtsCoordinator falls back to local on missing API key and on cloud timeout`() = runTest {
        // 1) Missing key fallback
        val noKeyCoordinator = TtsCoordinator(
            localProvider = fakeLocalProvider,
            geminiProvider = GeminiTtsProvider({ null }, audioCache, fakePlayer, baseUrl = server.url("/").toString()),
            cloudProvider = GoogleCloudTtsProvider({ null }, audioCache, fakePlayer, baseUrl = server.url("/").toString()),
            audioCache = audioCache,
        )
        val noKeyRes = noKeyCoordinator.speak(
            "鍵なしテスト",
            TtsConfig(backend = TtsBackend.GEMINI_TTS, autoFallbackToLocal = true),
        )
        assertTrue(noKeyRes.success)
        assertEquals(TtsBackend.LOCAL, noKeyRes.backendUsed)
        assertEquals(TtsBackend.GEMINI_TTS, noKeyRes.fallbackFrom)
        assertEquals(0, server.requestCount)
        noKeyCoordinator.release()

        // 2) Timeout fallback (>1000ms Auto-TTS timeout)
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBodyDelay(2, TimeUnit.SECONDS)
                .setBody("{}"),
        )
        val timeoutCoordinator = TtsCoordinator(
            localProvider = fakeLocalProvider,
            geminiProvider = GeminiTtsProvider({ "key" }, audioCache, fakePlayer, baseUrl = server.url("/").toString()),
            cloudProvider = GoogleCloudTtsProvider({ null }, audioCache, fakePlayer, baseUrl = server.url("/").toString()),
            audioCache = audioCache,
        )
        val timeoutRes = timeoutCoordinator.speak(
            "タイムアウト",
            TtsConfig(
                backend = TtsBackend.GEMINI_TTS,
                autoFallbackToLocal = true,
                autoSpeakCloudTimeoutMs = 1_000L,
            ),
            isAuto = true,
        )
        assertTrue(timeoutRes.success)
        assertEquals(TtsBackend.LOCAL, timeoutRes.backendUsed)
        assertEquals(TtsBackend.GEMINI_TTS, timeoutRes.fallbackFrom)
        timeoutCoordinator.release()
    }

    @Test
    fun `voice catalogs expose all 30 Gemini voices and accurate Cloud TTS free quotas`() {
        assertEquals(30, GeminiTtsVoices.ALL.size)
        assertEquals(30, GeminiTtsVoices.ALL.toSet().size)
        assertTrue(GeminiTtsVoices.ALL.contains(GeminiTtsVoices.DEFAULT))
        assertEquals(1_000_000L, GoogleCloudTtsVoices.freeMonthlyQuotaChars("ja-JP-Chirp3-HD-Leda"))
        assertEquals(1_000_000L, GoogleCloudTtsVoices.freeMonthlyQuotaChars("ja-JP-Neural2-B"))
        assertEquals(4_000_000L, GoogleCloudTtsVoices.freeMonthlyQuotaChars("ja-JP-Wavenet-A"))
    }
}
