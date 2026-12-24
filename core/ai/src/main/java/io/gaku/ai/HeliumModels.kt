package io.gaku.ai

/**
 * Curated Gemini model presets for the 1-tap "Explain with Google Helium" feature.
 *
 * Note: The official GA model ID for Google Helium (launched Dec 18, 2026) is `gemini-helium`.
 */
enum class HeliumModelPreset(
    val modelId: String,
    val displayName: String,
    val subtitle: String,
    val freeTierAvailable: Boolean,
) {
    GEMINI_HELIUM(
        modelId = "gemini-helium",
        displayName = "Gemini Helium",
        subtitle = "Default • Free & Paid • Best speed/nuance balance",
        freeTierAvailable = true,
    ),
    GEMINI_3_5_FLASH_LITE(
        modelId = "gemini-3.5-flash-lite",
        displayName = "Gemini 3.5 Flash-Lite",
        subtitle = "Ultra-fast • Free & Paid • Budget",
        freeTierAvailable = true,
    ),
    GEMINI_4_NEON(
        modelId = "gemini-4-neon",
        displayName = "Gemini Neon",
        subtitle = "Paid tier • Frontier fast reasoning",
        freeTierAvailable = false,
    ),
    GEMINI_4_CARBON(
        modelId = "gemini-4-carbon",
        displayName = "Gemini Carbon",
        subtitle = "Paid tier • Deepest literary & keigo reasoning",
        freeTierAvailable = false,
    ),
    ;

    companion object {
        fun fromModelId(modelId: String): HeliumModelPreset? =
            entries.firstOrNull { it.modelId.equals(modelId.trim(), ignoreCase = true) }
    }
}

/**
 * Explicit thinking depth sent in `generation_config.thinking_level`.
 *
 * Helium defaults to `high` server-side if omitted, so Gaku always sends an explicit level
 * (defaulting to [LOW] for snappy overlay explanations).
 */
enum class ThinkingLevel(
    val wireValue: String,
    val displayName: String,
) {
    MINIMAL("minimal", "Minimal (Instant)"),
    LOW("low", "Low (Default)"),
    MEDIUM("medium", "Medium (Deeper)"),
    HIGH("high", "High (Deepest)"),
    ;

    companion object {
        fun fromWireValue(value: String?): ThinkingLevel =
            entries.firstOrNull { it.wireValue.equals(value?.trim(), ignoreCase = true) } ?: LOW
    }
}

/**
 * Persisted user preferences for Google Helium AI explanations.
 */
data class HeliumConfig(
    val modelPreset: HeliumModelPreset = HeliumModelPreset.GEMINI_HELIUM,
    val customModelId: String = "",
    val thinkingLevel: ThinkingLevel = ThinkingLevel.LOW,
    val maxOutputTokens: Int = DEFAULT_MAX_OUTPUT_TOKENS,
    val targetLanguage: String = DEFAULT_TARGET_LANGUAGE,
    val attachOcrCropImage: Boolean = false,
    val includePreviousLines: Boolean = true,
) {
    fun resolvedModelId(): String =
        customModelId.trim().ifEmpty { modelPreset.modelId }

    companion object {
        const val DEFAULT_MAX_OUTPUT_TOKENS = 1200
        const val DEFAULT_TARGET_LANGUAGE = "English"
        const val AI_STUDIO_API_KEYS_URL = "https://aistudio.google.com/api-keys"
    }
}

/**
 * Input payload for a single 1-tap Japanese explanation request.
 */
data class ExplainRequest(
    val sentence: String,
    val selectedWord: String? = null,
    val previousLines: List<String> = emptyList(),
    val cropJpegBytes: ByteArray? = null,
    val targetLanguage: String = HeliumConfig.DEFAULT_TARGET_LANGUAGE,
    val modelId: String = HeliumModelPreset.GEMINI_HELIUM.modelId,
    val thinkingLevel: ThinkingLevel = ThinkingLevel.LOW,
    val maxOutputTokens: Int = HeliumConfig.DEFAULT_MAX_OUTPUT_TOKENS,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ExplainRequest) return false
        return sentence == other.sentence &&
            selectedWord == other.selectedWord &&
            previousLines == other.previousLines &&
            cropJpegBytes.contentEquals(other.cropJpegBytes) &&
            targetLanguage == other.targetLanguage &&
            modelId == other.modelId &&
            thinkingLevel == other.thinkingLevel &&
            maxOutputTokens == other.maxOutputTokens
    }

    override fun hashCode(): Int {
        var result = sentence.hashCode()
        result = 31 * result + (selectedWord?.hashCode() ?: 0)
        result = 31 * result + previousLines.hashCode()
        result = 31 * result + (cropJpegBytes?.contentHashCode() ?: 0)
        result = 31 * result + targetLanguage.hashCode()
        result = 31 * result + modelId.hashCode()
        result = 31 * result + thinkingLevel.hashCode()
        result = 31 * result + maxOutputTokens
        return result
    }
}

/**
 * Structured error codes mapped from HTTP responses, SSE error events, and local validation.
 */
enum class HeliumErrorCode {
    MISSING_API_KEY,
    INVALID_API_KEY,
    PERMISSION_DENIED,
    RATE_LIMITED,
    QUOTA_EXHAUSTED,
    BAD_REQUEST,
    SERVER_ERROR,
    NETWORK_ERROR,
    STREAM_FAILED,
    EMPTY_INPUT,
    UNKNOWN,
}

/**
 * Streaming lifecycle events emitted by [HeliumExplainClient.explain].
 */
sealed class ExplainStreamEvent {
    /** Request is in flight or model is generating internal reasoning tokens. */
    data object Thinking : ExplainStreamEvent()

    /** Incremental Markdown chunk streamed from `event: step.delta` (`delta.type == "text"`). */
    data class Delta(val text: String) : ExplainStreamEvent()

    /** Full Markdown response completed (either freshly streamed or served instantly from cache). */
    data class Completed(
        val fullMarkdown: String,
        val fromCache: Boolean,
        val modelId: String,
        val thinkingLevel: ThinkingLevel = ThinkingLevel.LOW,
    ) : ExplainStreamEvent()

    /** Terminal error with actionable messaging and [needsApiKey] hint for zero-key onboarding. */
    data class Error(
        val code: HeliumErrorCode,
        val message: String,
        val needsApiKey: Boolean,
        val httpCode: Int? = null,
    ) : ExplainStreamEvent()
}

/**
 * Outcome of [HeliumExplainClient.verifyApiKey] for the 1-tap key onboarding card.
 */
data class ApiKeyVerificationResult(
    val valid: Boolean,
    val modelId: String,
    val message: String,
    val httpCode: Int? = null,
)
