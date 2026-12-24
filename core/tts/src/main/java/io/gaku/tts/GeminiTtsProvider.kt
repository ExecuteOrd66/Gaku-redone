package io.gaku.tts

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Gemini Native TTS provider calling `POST https://generativelanguage.googleapis.com/v1beta/interactions`
 * with `x-goog-api-key` (shared with Google Helium AI!).
 *
 * Supports `gemini-3.8-flash-lite-tts` (default) and `gemini-3.8-flash-tts`, decodes WAV / L16 PCM
 * audio responses, writes directly to [TtsAudioCache] to prevent duplicate billing, and plays via
 * [AudioPlayer].
 */
class GeminiTtsProvider(
    private val apiKeyProvider: suspend () -> String?,
    private val audioCache: TtsAudioCache,
    private val audioPlayer: AudioPlayer,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val baseUrl: String = DEFAULT_BASE_URL,
) : TtsProvider {

    override val backend: TtsBackend = TtsBackend.GEMINI_TTS

    data class GeminiVoiceCatalogEntry(
        val name: String,
        val languageCodes: List<String>,
    )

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
                backendUsed = TtsBackend.GEMINI_TTS,
                errorMessage = "Text is empty",
            )
        }

        val model = config.geminiModel.trim().ifEmpty { GeminiTtsModels.FLASH_LITE }
        val voice = config.geminiVoice.trim().ifEmpty { GeminiTtsVoices.DEFAULT }
        val rate = config.clampedSpeechRate()
        val pitch = config.clampedPitch()
        val cacheKey = TtsAudioCache.computeKey(
            backend = TtsBackend.GEMINI_TTS,
            voiceOrModel = "$model:$voice",
            rate = rate,
            pitch = pitch,
            text = normalized,
        )

        audioCache.get(cacheKey)?.let { cachedFile ->
            return@withContext TtsResult(
                success = true,
                backendUsed = TtsBackend.GEMINI_TTS,
                fromCache = true,
                cachedAudioFile = cachedFile,
                mimeType = "audio/wav",
            )
        }

        val apiKey = apiKeyProvider()?.trim()
        if (apiKey.isNullOrEmpty()) {
            return@withContext TtsResult(
                success = false,
                backendUsed = TtsBackend.GEMINI_TTS,
                errorMessage = "Gemini API key is not configured",
            )
        }

        val requestBodyJson = buildRequestJson(
            text = normalized,
            model = model,
            voice = voice,
            stylePrompt = buildStylePrompt(config.geminiStylePrompt, rate),
        )

        val url = "${baseUrl.trimEnd('/')}/v1beta/interactions"
        val request = Request.Builder()
            .url(url)
            .header("x-goog-api-key", apiKey)
            .header("Content-Type", "application/json")
            .post(requestBodyJson.toString().toRequestBody(JSON_MEDIA_TYPE))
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
                        backendUsed = TtsBackend.GEMINI_TTS,
                        httpCode = response.code,
                        errorMessage = parseErrorMessage(response.code, bodyText),
                    )
                }

                val extracted = extractAudioPayload(bodyText)
                    ?: return@withContext TtsResult(
                        success = false,
                        backendUsed = TtsBackend.GEMINI_TTS,
                        errorMessage = "Gemini TTS response did not contain audio data",
                    )

                val decoded = try {
                    Base64.getDecoder().decode(extracted.base64Data)
                } catch (e: IllegalArgumentException) {
                    return@withContext TtsResult(
                        success = false,
                        backendUsed = TtsBackend.GEMINI_TTS,
                        errorMessage = "Invalid base64 audio payload: ${e.message}",
                    )
                }

                val wavBytes = ensureWavContainer(decoded, extracted.mimeType)
                val cached = audioCache.put(cacheKey, wavBytes, "wav")
                TtsResult(
                    success = true,
                    backendUsed = TtsBackend.GEMINI_TTS,
                    fromCache = false,
                    cachedAudioFile = cached,
                    mimeType = "audio/wav",
                )
            }
        } catch (e: IOException) {
            TtsResult(
                success = false,
                backendUsed = TtsBackend.GEMINI_TTS,
                errorMessage = e.message ?: "Network error contacting Gemini TTS",
            )
        }
    }

    /**
     * Queries `GET /v1beta/voices?language_code=ja-JP` for dynamically updated voice metadata.
     */
    suspend fun listAvailableVoices(languageCode: String = "ja-JP"): List<GeminiVoiceCatalogEntry> =
        withContext(Dispatchers.IO) {
            val apiKey = apiKeyProvider()?.trim()
            if (apiKey.isNullOrEmpty()) return@withContext emptyList()
            val url = "${baseUrl.trimEnd('/')}/v1beta/voices?language_code=$languageCode"
            val request = Request.Builder()
                .url(url)
                .header("x-goog-api-key", apiKey)
                .get()
                .build()
            try {
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@withContext emptyList()
                    val body = response.body?.string().orEmpty()
                    val root = JsonParser.parseString(body).asJsonObject
                    val voices = root.getAsJsonArray("voices") ?: return@withContext emptyList()
                    voices.mapNotNull { el ->
                        val obj = el.asJsonObject
                        val name = obj.get("name")?.asString ?: return@mapNotNull null
                        val langs = obj.getAsJsonArray("language_codes")
                            ?.mapNotNull { it.asString }
                            ?: emptyList()
                        GeminiVoiceCatalogEntry(name = name, languageCodes = langs)
                    }
                }
            } catch (_: Throwable) {
                emptyList()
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
        model: String,
        voice: String,
        stylePrompt: String,
    ): JsonObject {
        val annotation = JsonObject().apply {
            addProperty("type", "speech_metadata")
            addProperty("style", stylePrompt)
        }
        val annotations = JsonArray().apply { add(annotation) }

        val textPart = JsonObject().apply {
            addProperty("type", "text")
            addProperty("text", text)
            add("annotations", annotations)
        }
        val content = JsonArray().apply { add(textPart) }

        val userInput = JsonObject().apply {
            addProperty("type", "user_input")
            add("content", content)
        }
        val inputArray = JsonArray().apply { add(userInput) }

        val responseFormat = JsonObject().apply {
            addProperty("type", "audio")
        }

        val voiceEntry = JsonObject().apply {
            addProperty("voice", voice)
        }
        val speechConfig = JsonArray().apply { add(voiceEntry) }

        val generationConfig = JsonObject().apply {
            add("speech_config", speechConfig)
        }

        return JsonObject().apply {
            addProperty("model", model)
            add("input", inputArray)
            add("response_format", responseFormat)
            add("generation_config", generationConfig)
            addProperty("store", false)
        }
    }

    private fun buildStylePrompt(baseStyle: String, speechRate: Float): String {
        val clean = baseStyle.trim().ifEmpty { "natural clear Japanese" }
        return if (kotlin.math.abs(speechRate - 1.0f) < 0.05f) {
            clean
        } else {
            val pace = String.format(Locale.US, "%.2fx", speechRate)
            "$clean, speaking pace $pace"
        }
    }

    private data class ExtractedAudio(
        val base64Data: String,
        val mimeType: String,
    )

    private fun extractAudioPayload(bodyText: String): ExtractedAudio? {
        if (bodyText.isBlank()) return null
        val root = runCatching { JsonParser.parseString(bodyText).asJsonObject }.getOrNull()
            ?: return null

        // Primary Interactions API steps schema: steps[].content[].{type:"audio", data, mime_type}
        root.getAsJsonArray("steps")?.forEach { stepEl ->
            if (!stepEl.isJsonObject) return@forEach
            val contentArray = stepEl.asJsonObject.getAsJsonArray("content") ?: return@forEach
            for (partEl in contentArray) {
                if (!partEl.isJsonObject) continue
                val part = partEl.asJsonObject
                val type = part.get("type")?.asString
                val data = part.get("data")?.asString
                val mime = part.get("mime_type")?.asString ?: "audio/wav"
                if (!data.isNullOrBlank() && (type == "audio" || mime.startsWith("audio/"))) {
                    return ExtractedAudio(base64Data = data, mimeType = mime)
                }
            }
        }

        // Compatibility fallback: outputs[].{type:"audio", data, mime_type}
        root.getAsJsonArray("outputs")?.forEach { outEl ->
            if (!outEl.isJsonObject) return@forEach
            val part = outEl.asJsonObject
            val data = part.get("data")?.asString
            val mime = part.get("mime_type")?.asString ?: "audio/wav"
            if (!data.isNullOrBlank()) {
                return ExtractedAudio(base64Data = data, mimeType = mime)
            }
        }

        return null
    }

    private fun parseErrorMessage(httpCode: Int, bodyText: String): String {
        val parsed = runCatching {
            val root = JsonParser.parseString(bodyText).asJsonObject
            root.getAsJsonObject("error")?.get("message")?.asString
                ?: root.get("message")?.asString
        }.getOrNull()
        return when (httpCode) {
            401 -> parsed ?: "Invalid Gemini API key (HTTP 401)"
            403 -> parsed ?: "Gemini TTS permission denied (HTTP 403)"
            429 -> parsed ?: "Gemini TTS rate limit or quota exceeded (HTTP 429)"
            else -> parsed ?: "Gemini TTS request failed (HTTP $httpCode)"
        }
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val DEFAULT_PCM_SAMPLE_RATE = 24_000
        private const val DEFAULT_PCM_CHANNELS = 1
        private const val DEFAULT_PCM_BITS_PER_SAMPLE = 16

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()

        /**
         * Ensures the audio buffer is a valid RIFF/WAV container. If the API returned headerless
         * `audio/l16` 24 kHz mono PCM, prepends a standard 44-byte RIFF WAVE header.
         */
        internal fun ensureWavContainer(rawBytes: ByteArray, mimeType: String): ByteArray {
            if (rawBytes.size >= 4 &&
                rawBytes[0] == 'R'.code.toByte() &&
                rawBytes[1] == 'I'.code.toByte() &&
                rawBytes[2] == 'F'.code.toByte() &&
                rawBytes[3] == 'F'.code.toByte()
            ) {
                return rawBytes
            }
            val sampleRate = parseSampleRateFromMime(mimeType) ?: DEFAULT_PCM_SAMPLE_RATE
            val byteRate = sampleRate * DEFAULT_PCM_CHANNELS * (DEFAULT_PCM_BITS_PER_SAMPLE / 8)
            val blockAlign = (DEFAULT_PCM_CHANNELS * (DEFAULT_PCM_BITS_PER_SAMPLE / 8)).toShort()
            val dataSize = rawBytes.size
            val chunkSize = 36 + dataSize

            val out = ByteArrayOutputStream(44 + dataSize)
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII))
                putInt(chunkSize)
                put("WAVE".toByteArray(Charsets.US_ASCII))
                put("fmt ".toByteArray(Charsets.US_ASCII))
                putInt(16) // PCM subchunk size
                putShort(1) // AudioFormat = 1 (PCM)
                putShort(DEFAULT_PCM_CHANNELS.toShort())
                putInt(sampleRate)
                putInt(byteRate)
                putShort(blockAlign)
                putShort(DEFAULT_PCM_BITS_PER_SAMPLE.toShort())
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(dataSize)
            }
            out.write(header.array())
            out.write(rawBytes)
            return out.toByteArray()
        }

        private fun parseSampleRateFromMime(mimeType: String): Int? {
            val match = Regex("rate=(\\d+)").find(mimeType) ?: return null
            return match.groupValues[1].toIntOrNull()
        }
    }
}
