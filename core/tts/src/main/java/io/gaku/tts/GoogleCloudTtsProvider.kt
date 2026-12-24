package io.gaku.tts

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.math.ln

/**
 * Optional Google Cloud Text-to-Speech REST API provider (`POST /v1/text:synthesize`) using
 * `X-Goog-Api-Key`. Supports `ja-JP` Chirp 3: HD, Neural2, WaveNet, and Standard voices with
 * compact `OGG_OPUS` or `MP3` encoding and disk LRU caching.
 */
class GoogleCloudTtsProvider(
    private val apiKeyProvider: suspend () -> String?,
    private val audioCache: TtsAudioCache,
    private val audioPlayer: AudioPlayer,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val baseUrl: String = DEFAULT_BASE_URL,
) : TtsProvider {

    override val backend: TtsBackend = TtsBackend.GOOGLE_CLOUD_TTS

    override suspend fun speak(text: String, config: TtsConfig, timeoutMs: Long): TtsResult {
        val synth = synthesizeToFile(text, config, timeoutMs)
        if (!synth.success || synth.cachedAudioFile == null) {
            return synth
        }
        val played = audioPlayer.playFile(synth.cachedAudioFile)
        return if (played) {
            synth
        } else {
            synth.copy(
                success = false,
                errorMessage = "Audio playback failed or was interrupted",
            )
        }
    }

    override suspend fun synthesizeToFile(
        text: String,
        config: TtsConfig,
        timeoutMs: Long,
    ): TtsResult = withContext(Dispatchers.IO) {
        val normalized = TtsAudioCache.normalizeText(text)
        if (normalized.isEmpty()) {
            return@withContext TtsResult(
                success = false,
                backendUsed = TtsBackend.GOOGLE_CLOUD_TTS,
                errorMessage = "Text is empty",
            )
        }

        val voiceName = config.cloudVoice.trim().ifEmpty { GoogleCloudTtsVoices.DEFAULT }
        val encoding = config.cloudAudioEncoding
        val rate = config.clampedSpeechRate()
        val pitch = config.clampedPitch()
        val cacheKey = TtsAudioCache.computeKey(
            backend = TtsBackend.GOOGLE_CLOUD_TTS,
            voiceOrModel = "$voiceName:${encoding.wireName}",
            rate = rate,
            pitch = pitch,
            text = normalized,
        )

        audioCache.get(cacheKey)?.let { cachedFile ->
            return@withContext TtsResult(
                success = true,
                backendUsed = TtsBackend.GOOGLE_CLOUD_TTS,
                fromCache = true,
                cachedAudioFile = cachedFile,
                mimeType = encoding.mimeType,
            )
        }

        val apiKey = apiKeyProvider()?.trim()
        if (apiKey.isNullOrEmpty()) {
            return@withContext TtsResult(
                success = false,
                backendUsed = TtsBackend.GOOGLE_CLOUD_TTS,
                errorMessage = "Google Cloud TTS API key is not configured",
            )
        }

        val requestJson = buildRequestJson(
            text = normalized,
            voiceName = voiceName,
            encoding = encoding,
            speakingRate = rate,
            pitchMultiplier = pitch,
        )

        val url = "${baseUrl.trimEnd('/')}/v1/text:synthesize"
        val request = Request.Builder()
            .url(url)
            .header("X-Goog-Api-Key", apiKey)
            .header("Content-Type", "application/json")
            .post(requestJson.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val callClient = httpClient.newBuilder()
            .callTimeout(timeoutMs.coerceAtLeast(1_000L), TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs.coerceAtLeast(1_000L), TimeUnit.MILLISECONDS)
            .build()

        try {
            callClient.newCall(request).execute().use { response ->
                val bodyText = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext TtsResult(
                        success = false,
                        backendUsed = TtsBackend.GOOGLE_CLOUD_TTS,
                        httpCode = response.code,
                        errorMessage = parseErrorMessage(response.code, bodyText),
                    )
                }

                val root = runCatching { JsonParser.parseString(bodyText).asJsonObject }.getOrNull()
                val audioContent = root?.get("audioContent")?.asString
                if (audioContent.isNullOrBlank()) {
                    return@withContext TtsResult(
                        success = false,
                        backendUsed = TtsBackend.GOOGLE_CLOUD_TTS,
                        errorMessage = "Google Cloud TTS response missing audioContent",
                    )
                }

                val audioBytes = try {
                    Base64.getDecoder().decode(audioContent)
                } catch (e: IllegalArgumentException) {
                    return@withContext TtsResult(
                        success = false,
                        backendUsed = TtsBackend.GOOGLE_CLOUD_TTS,
                        errorMessage = "Invalid base64 audioContent: ${e.message}",
                    )
                }

                val cached = audioCache.put(cacheKey, audioBytes, encoding.extension)
                TtsResult(
                    success = true,
                    backendUsed = TtsBackend.GOOGLE_CLOUD_TTS,
                    fromCache = false,
                    cachedAudioFile = cached,
                    mimeType = encoding.mimeType,
                )
            }
        } catch (e: IOException) {
            TtsResult(
                success = false,
                backendUsed = TtsBackend.GOOGLE_CLOUD_TTS,
                errorMessage = e.message ?: "Network error contacting Google Cloud TTS",
            )
        }
    }

    override fun stop() {
        audioPlayer.stop()
    }

    override fun release() {
        audioPlayer.release()
    }

    internal fun buildRequestJson(
        text: String,
        voiceName: String,
        encoding: CloudAudioEncoding,
        speakingRate: Float,
        pitchMultiplier: Float,
    ): JsonObject {
        val input = JsonObject().apply {
            addProperty("text", text)
        }
        val voice = JsonObject().apply {
            addProperty("languageCode", "ja-JP")
            addProperty("name", voiceName)
        }
        val audioConfig = JsonObject().apply {
            addProperty("audioEncoding", encoding.wireName)
            addProperty("speakingRate", speakingRate.toDouble().coerceIn(0.25, 4.0))
            // Chirp 3: HD voices reject the pitch field in Cloud TTS; include pitch for Neural2/WaveNet/Standard.
            if (!GoogleCloudTtsVoices.isChirp3Hd(voiceName)) {
                addProperty("pitch", multiplierToSemitones(pitchMultiplier))
            }
        }
        return JsonObject().apply {
            add("input", input)
            add("voice", voice)
            add("audioConfig", audioConfig)
        }
    }

    private fun parseErrorMessage(httpCode: Int, bodyText: String): String {
        val parsed = runCatching {
            val root = JsonParser.parseString(bodyText).asJsonObject
            root.getAsJsonObject("error")?.get("message")?.asString
        }.getOrNull()
        return when (httpCode) {
            401 -> parsed ?: "Invalid Google Cloud TTS API key (HTTP 401)"
            403 -> parsed ?: "Google Cloud TTS API not enabled or key restricted (HTTP 403)"
            429 -> parsed ?: "Google Cloud TTS quota/rate limit exceeded (HTTP 429)"
            else -> parsed ?: "Google Cloud TTS request failed (HTTP $httpCode)"
        }
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://texttospeech.googleapis.com"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val LN2 = 0.6931471805599453

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()

        /**
         * Converts Gaku's pitch multiplier (`0.5..2.0`, `1.0` default) to Google Cloud TTS
         * semitones (`-20.0..20.0`, `0.0` default).
         */
        internal fun multiplierToSemitones(pitchMultiplier: Float): Double {
            val clamped = pitchMultiplier.toDouble().coerceIn(0.5, 2.0)
            val semitones = 12.0 * (ln(clamped) / LN2)
            // Avoid -0.0 and round to 2 decimals for clean payloads
            val rounded = kotlin.math.round(semitones * 100.0) / 100.0
            return if (rounded == 0.0) 0.0 else rounded.coerceIn(-20.0, 20.0)
        }
    }
}
