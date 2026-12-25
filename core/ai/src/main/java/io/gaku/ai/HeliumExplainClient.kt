package io.gaku.ai

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedReader
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Direct OkHttp SSE client for Google Helium (`gemini-helium`) and Gemini 3.5 / 4 models via
 * `POST https://generativelanguage.googleapis.com/v1beta/interactions`.
 *
 * Critical Helium API invariants enforced by this client:
 * 1. Exact default model ID: `gemini-helium` (never `gemini-4-helium`).
 * 2. STRICTLY omits `temperature`, `top_p`, and `top_k` from `generation_config` (Helium returns
 *    HTTP 400 on `top_k` and ignores in-range `temperature`/`top_p`).
 * 3. Always sends an explicit `thinking_level` (`low` default) and `store: false`.
 * 4. STRICTLY omits the deprecated `Api-Revision` header (steps schema is the sole schema).
 * 5. Authenticates via `x-goog-api-key` header (never query string).
 */
class HeliumExplainClient(
    private val apiKeyProvider: suspend () -> String?,
    private val cache: ExplainCache? = null,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val baseUrl: String = DEFAULT_BASE_URL,
) {

    /**
     * Streams Japanese explanation events for [request].
     *
     * Checks [cache] first (unless [bypassCache] is true) for instant zero-token reopens.
     * Cancelling the collecting coroutine immediately cancels the underlying OkHttp SSE call.
     */
    fun explain(
        request: ExplainRequest,
        bypassCache: Boolean = false,
    ): Flow<ExplainStreamEvent> = callbackFlow {
        val cleanSentence = request.sentence.trim()
        if (cleanSentence.isEmpty()) {
            trySend(
                ExplainStreamEvent.Error(
                    code = HeliumErrorCode.EMPTY_INPUT,
                    message = "No Japanese sentence provided to explain.",
                    needsApiKey = false,
                ),
            )
            close()
            return@callbackFlow
        }

        val resolvedModel = request.modelId.trim().ifEmpty { HeliumModelPreset.GEMINI_HELIUM.modelId }
        val normalizedRequest = request.copy(
            sentence = cleanSentence,
            modelId = resolvedModel,
        )
        val cacheKey = ExplainCacheKey.compute(normalizedRequest)

        if (!bypassCache && cache != null) {
            val cached = cache.get(cacheKey)
            if (cached != null && cached.markdown.isNotBlank()) {
                trySend(
                    ExplainStreamEvent.Completed(
                        fullMarkdown = cached.markdown,
                        fromCache = true,
                        modelId = cached.modelId,
                        thinkingLevel = cached.thinkingLevel,
                    ),
                )
                close()
                return@callbackFlow
            }
        }

        val apiKey = apiKeyProvider()?.trim()
        if (apiKey.isNullOrEmpty()) {
            trySend(
                ExplainStreamEvent.Error(
                    code = HeliumErrorCode.MISSING_API_KEY,
                    message = "Add your free Google AI Studio API key to explain sentences with Google Helium.",
                    needsApiKey = true,
                ),
            )
            close()
            return@callbackFlow
        }

        trySend(ExplainStreamEvent.Thinking)

        val payload = buildExplainRequestJson(normalizedRequest)
        val httpRequest = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/v1beta/interactions")
            .header("x-goog-api-key", apiKey)
            .header("Content-Type", "application/json")
            .header("Accept", "text/event-stream")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val call = httpClient.newCall(httpRequest)
        var completedOrErrored = false

        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    val errBody = response.body?.string().orEmpty()
                    trySend(mapHttpError(response.code, errBody))
                    completedOrErrored = true
                } else {
                    val reader = response.body?.charStream()?.buffered()
                    if (reader == null) {
                        trySend(
                            ExplainStreamEvent.Error(
                                code = HeliumErrorCode.STREAM_FAILED,
                                message = "Empty SSE response body from Helium API.",
                                needsApiKey = false,
                                httpCode = response.code,
                            ),
                        )
                        completedOrErrored = true
                    } else {
                        val outcome = parseSseStream(
                            reader = reader,
                            onTextDelta = { chunk ->
                                trySend(ExplainStreamEvent.Delta(chunk))
                            },
                            onError = { err ->
                                trySend(err)
                                completedOrErrored = true
                            },
                        )
                        if (!completedOrErrored) {
                            val finalMarkdown = outcome.fullText.trim()
                            if (finalMarkdown.isNotEmpty()) {
                                cache?.put(
                                    cacheKey = cacheKey,
                                    modelId = resolvedModel,
                                    thinkingLevel = normalizedRequest.thinkingLevel,
                                    markdown = finalMarkdown,
                                )
                                trySend(
                                    ExplainStreamEvent.Completed(
                                        fullMarkdown = finalMarkdown,
                                        fromCache = false,
                                        modelId = resolvedModel,
                                        thinkingLevel = normalizedRequest.thinkingLevel,
                                    ),
                                )
                            } else {
                                trySend(
                                    ExplainStreamEvent.Error(
                                        code = HeliumErrorCode.STREAM_FAILED,
                                        message = "Helium stream completed without returning explanation text.",
                                        needsApiKey = false,
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        } catch (ce: CancellationException) {
            call.cancel()
            throw ce
        } catch (io: IOException) {
            if (!call.isCanceled()) {
                trySend(
                    ExplainStreamEvent.Error(
                        code = HeliumErrorCode.NETWORK_ERROR,
                        message = io.message ?: "Network error connecting to Google Helium.",
                        needsApiKey = false,
                    ),
                )
            }
        } catch (t: Throwable) {
            trySend(
                ExplainStreamEvent.Error(
                    code = HeliumErrorCode.UNKNOWN,
                    message = t.message ?: "Unexpected error during Helium explanation.",
                    needsApiKey = false,
                ),
            )
        } finally {
            close()
        }

        awaitClose {
            call.cancel()
        }
    }.flowOn(Dispatchers.IO)

    /**
     * Performs a tiny non-streaming verification request to validate a user-entered API key
     * during zero-key onboarding.
     */
    suspend fun verifyApiKey(
        apiKey: String,
        modelId: String = HeliumModelPreset.GEMINI_HELIUM.modelId,
    ): ApiKeyVerificationResult = withContext(Dispatchers.IO) {
        val trimmedKey = apiKey.trim()
        val resolvedModel = modelId.trim().ifEmpty { HeliumModelPreset.GEMINI_HELIUM.modelId }
        if (trimmedKey.isEmpty()) {
            return@withContext ApiKeyVerificationResult(
                valid = false,
                modelId = resolvedModel,
                message = "API key cannot be empty.",
            )
        }

        val payload = buildVerifyRequestJson(resolvedModel)
        val httpRequest = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/v1beta/interactions")
            .header("x-goog-api-key", trimmedKey)
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val verifyClient = httpClient.newBuilder()
            .callTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()

        try {
            verifyClient.newCall(httpRequest).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    ApiKeyVerificationResult(
                        valid = true,
                        modelId = resolvedModel,
                        message = "API key verified with $resolvedModel.",
                        httpCode = response.code,
                    )
                } else {
                    val mapped = mapHttpError(response.code, body)
                    ApiKeyVerificationResult(
                        valid = false,
                        modelId = resolvedModel,
                        message = mapped.message,
                        httpCode = response.code,
                    )
                }
            }
        } catch (io: IOException) {
            ApiKeyVerificationResult(
                valid = false,
                modelId = resolvedModel,
                message = io.message ?: "Network error while verifying API key.",
            )
        }
    }

    /**
     * Builds the exact `/v1beta/interactions` request JSON payload.
     *
     * Guarantees NO `temperature`, `top_p`, or `top_k` keys are emitted.
     */
    internal fun buildExplainRequestJson(request: ExplainRequest): JsonObject {
        val systemInstruction = HeliumPromptBuilder.buildSystemInstruction(request.targetLanguage)
        val userPrompt = HeliumPromptBuilder.buildUserPrompt(request)

        val generationConfig = JsonObject().apply {
            addProperty("thinking_level", request.thinkingLevel.wireValue)
            addProperty("max_output_tokens", request.maxOutputTokens.coerceIn(128, 8192))
        }

        return JsonObject().apply {
            addProperty("model", request.modelId.trim().ifEmpty { HeliumModelPreset.GEMINI_HELIUM.modelId })
            addProperty("system_instruction", systemInstruction)

            val cropBytes = request.cropJpegBytes
            if (cropBytes != null && cropBytes.isNotEmpty()) {
                val textPart = JsonObject().apply {
                    addProperty("type", "text")
                    addProperty("text", userPrompt)
                }
                val mime = when {
                    cropBytes.size >= 12 && cropBytes[0] == 'R'.code.toByte() && cropBytes[1] == 'I'.code.toByte() &&
                        cropBytes[8] == 'W'.code.toByte() && cropBytes[9] == 'E'.code.toByte() -> "image/webp"
                    cropBytes.size >= 12 && cropBytes[4] == 'f'.code.toByte() && cropBytes[5] == 't'.code.toByte() &&
                        cropBytes[8] == 'a'.code.toByte() && cropBytes[9] == 'v'.code.toByte() -> "image/avif"
                    cropBytes.size >= 4 && (cropBytes[0].toInt() and 0xFF == 0x89) -> "image/png"
                    else -> "image/jpeg"
                }
                val imagePart = JsonObject().apply {
                    addProperty("type", "image")
                    addProperty("mime_type", mime)
                    addProperty("data", Base64.getEncoder().encodeToString(cropBytes))
                }
                val content = JsonArray().apply {
                    add(textPart)
                    add(imagePart)
                }
                val userInput = JsonObject().apply {
                    addProperty("type", "user_input")
                    add("content", content)
                }
                val inputArray = JsonArray().apply { add(userInput) }
                add("input", inputArray)
            } else {
                addProperty("input", userPrompt)
            }

            addProperty("store", false)
            addProperty("stream", true)
            add("generation_config", generationConfig)
        }
    }

    internal fun buildVerifyRequestJson(modelId: String): JsonObject {
        val generationConfig = JsonObject().apply {
            addProperty("thinking_level", ThinkingLevel.MINIMAL.wireValue)
            addProperty("max_output_tokens", 16)
        }
        return JsonObject().apply {
            addProperty("model", modelId)
            addProperty("input", "Reply with OK.")
            addProperty("store", false)
            addProperty("stream", false)
            add("generation_config", generationConfig)
        }
    }

    private data class SseOutcome(
        val fullText: String,
    )

    /**
     * Parses Server-Sent Events (`event:` + multi-line `data:`) from `/v1beta/interactions`.
     *
     * Safely ignores `thought_signature`, `thought_summary`, SSE comments (`:`), and any unknown
     * event or delta types.
     */
    private fun parseSseStream(
        reader: BufferedReader,
        onTextDelta: (String) -> Unit,
        onError: (ExplainStreamEvent.Error) -> Unit,
    ): SseOutcome {
        val accumulated = StringBuilder()
        var currentEvent: String? = null
        val dataBuffer = StringBuilder()
        var halted = false

        fun dispatchFrame() {
            if (halted) return
            val eventName = currentEvent?.trim()
            val payloadText = dataBuffer.toString().trim()
            currentEvent = null
            dataBuffer.setLength(0)

            if (payloadText.isEmpty() || payloadText == "[DONE]") return

            val root = runCatching { JsonParser.parseString(payloadText).asJsonObject }.getOrNull()
                ?: return

            val effectiveEvent = eventName
                ?: root.get("event_type")?.asString
                ?: root.get("type")?.asString
                ?: ""

            when (effectiveEvent) {
                "step.delta" -> {
                    val delta = root.getAsJsonObject("delta") ?: return
                    val deltaType = delta.get("type")?.asString ?: return
                    when (deltaType) {
                        "text" -> {
                            val chunk = delta.get("text")?.asString
                            if (!chunk.isNullOrEmpty()) {
                                accumulated.append(chunk)
                                onTextDelta(chunk)
                            }
                        }
                        // Explicitly ignore thought metadata & unknown delta types
                        "thought_summary", "thought_signature", "thought" -> Unit
                        else -> Unit
                    }
                }

                "interaction.completed" -> {
                    // Fallback extraction if server sent final text only in completion payload
                    if (accumulated.isEmpty()) {
                        val fallback = extractCompletedText(root)
                        if (!fallback.isNullOrEmpty()) {
                            accumulated.append(fallback)
                            onTextDelta(fallback)
                        }
                    }
                }

                "interaction.failed", "error" -> {
                    halted = true
                    onError(parseStreamError(root))
                }

                else -> {
                    // Safely ignore lifecycle events (interaction.started, step.started,
                    // step.completed, ping, etc.)
                }
            }
        }

        while (!halted) {
            val line = reader.readLine() ?: break
            when {
                line.isEmpty() -> dispatchFrame()
                line.startsWith(":") -> {
                    // SSE comment / keep-alive heartbeat — ignore
                }
                line.startsWith("event:") -> {
                    currentEvent = line.substringAfter("event:").trim()
                }
                line.startsWith("data:") -> {
                    val chunk = line.substringAfter("data:").let {
                        if (it.startsWith(" ")) it.substring(1) else it
                    }
                    if (dataBuffer.isNotEmpty()) dataBuffer.append('\n')
                    dataBuffer.append(chunk)
                }
                else -> {
                    // Ignore id:, retry:, or unrecognized SSE fields
                }
            }
        }

        // Flush trailing frame if stream closed without final blank line
        if (!halted && dataBuffer.isNotEmpty()) {
            dispatchFrame()
        }

        return SseOutcome(fullText = accumulated.toString())
    }

    private fun extractCompletedText(root: JsonObject): String? {
        val interaction = root.getAsJsonObject("interaction") ?: root
        val sb = StringBuilder()

        interaction.getAsJsonArray("steps")?.forEach { stepEl ->
            if (!stepEl.isJsonObject) return@forEach
            val content = stepEl.asJsonObject.getAsJsonArray("content") ?: return@forEach
            for (partEl in content) {
                if (!partEl.isJsonObject) continue
                val part = partEl.asJsonObject
                if (part.get("type")?.asString == "text") {
                    part.get("text")?.asString?.let { sb.append(it) }
                }
            }
        }

        if (sb.isEmpty()) {
            interaction.getAsJsonArray("outputs")?.forEach { outEl ->
                if (!outEl.isJsonObject) return@forEach
                val part = outEl.asJsonObject
                if (part.get("type")?.asString == "text") {
                    part.get("text")?.asString?.let { sb.append(it) }
                }
            }
        }

        return sb.toString().takeIf { it.isNotEmpty() }
    }

    private fun parseStreamError(root: JsonObject): ExplainStreamEvent.Error {
        val errObj = root.getAsJsonObject("error")
            ?: root.getAsJsonObject("interaction")?.getAsJsonObject("error")
        val rawCode = errObj?.get("code")?.asString
            ?: errObj?.get("status")?.asString
            ?: ""
        val message = errObj?.get("message")?.asString
            ?: root.get("message")?.asString
            ?: "Helium explanation failed."

        val lower = "$rawCode $message".lowercase()
        val (code, needsKey) = when {
            lower.contains("quota_exceeded") -> HeliumErrorCode.QUOTA_EXHAUSTED to false
            lower.contains("rate_limit") || lower.contains("resource_exhausted") ->
                HeliumErrorCode.RATE_LIMITED to false
            lower.contains("api_key") || lower.contains("unauthenticated") ->
                HeliumErrorCode.INVALID_API_KEY to true
            lower.contains("permission") -> HeliumErrorCode.PERMISSION_DENIED to true
            else -> HeliumErrorCode.STREAM_FAILED to false
        }
        return ExplainStreamEvent.Error(
            code = code,
            message = message,
            needsApiKey = needsKey,
        )
    }

    private fun mapHttpError(httpCode: Int, bodyText: String): ExplainStreamEvent.Error {
        val parsed = runCatching {
            val root = JsonParser.parseString(bodyText).asJsonObject
            val errObj = root.getAsJsonObject("error") ?: root
            val status = errObj.get("status")?.asString
                ?: errObj.get("code")?.asString
                ?: ""
            val message = errObj.get("message")?.asString
            status to message
        }.getOrNull()

        val rawStatus = parsed?.first.orEmpty()
        val apiMessage = parsed?.second
        val lower = "$rawStatus ${apiMessage.orEmpty()} $bodyText".lowercase()

        return when (httpCode) {
            401 -> ExplainStreamEvent.Error(
                code = HeliumErrorCode.INVALID_API_KEY,
                message = apiMessage ?: "Invalid Gemini API key (HTTP 401). Please check your key in Settings.",
                needsApiKey = true,
                httpCode = 401,
            )
            403 -> ExplainStreamEvent.Error(
                code = HeliumErrorCode.PERMISSION_DENIED,
                message = apiMessage ?: "API key does not have access to this model (HTTP 403).",
                needsApiKey = true,
                httpCode = 403,
            )
            429 -> {
                val isQuota = lower.contains("quota_exceeded") || lower.contains("quota")
                ExplainStreamEvent.Error(
                    code = if (isQuota) HeliumErrorCode.QUOTA_EXHAUSTED else HeliumErrorCode.RATE_LIMITED,
                    message = apiMessage ?: if (isQuota) {
                        "Gemini API quota exceeded (HTTP 429). Try again later or switch models."
                    } else {
                        "Rate limit reached (HTTP 429). Wait a moment and retry."
                    },
                    needsApiKey = false,
                    httpCode = 429,
                )
            }
            400 -> ExplainStreamEvent.Error(
                code = HeliumErrorCode.BAD_REQUEST,
                message = apiMessage ?: "Invalid request to Helium API (HTTP 400).",
                needsApiKey = false,
                httpCode = 400,
            )
            in 500..599 -> ExplainStreamEvent.Error(
                code = HeliumErrorCode.SERVER_ERROR,
                message = apiMessage ?: "Google Helium service temporarily unavailable (HTTP $httpCode).",
                needsApiKey = false,
                httpCode = httpCode,
            )
            else -> ExplainStreamEvent.Error(
                code = HeliumErrorCode.UNKNOWN,
                message = apiMessage ?: "Helium request failed (HTTP $httpCode).",
                needsApiKey = false,
                httpCode = httpCode,
            )
        }
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }
}
