package io.gaku.tts

import java.io.File

/**
 * Available TTS synthesis backends.
 */
enum class TtsBackend {
    /** Zero-bloat on-device Android TextToSpeech (Locale.JAPANESE). */
    LOCAL,

    /** Gemini Native TTS (`v1beta/interactions`) sharing the Google AI Studio key with Helium. */
    GEMINI_TTS,

    /** Optional Google Cloud Text-to-Speech REST API (Chirp 3: HD, Neural2, WaveNet, Standard). */
    GOOGLE_CLOUD_TTS,
}

/**
 * GA Gemini Native TTS models verified for Japanese.
 */
object GeminiTtsModels {
    const val FLASH_LITE = "gemini-3.8-flash-lite-tts"
    const val FLASH = "gemini-3.8-flash-tts"

    val ALL: List<String> = listOf(FLASH_LITE, FLASH)
}

/**
 * All 30 prebuilt Gemini Native TTS voices (Japanese supported).
 */
object GeminiTtsVoices {
    const val DEFAULT = "Kore"

    val ALL: List<String> = listOf(
        "Zephyr",
        "Puck",
        "Charon",
        "Kore",
        "Fenrir",
        "Leda",
        "Orus",
        "Aoede",
        "Callirrhoe",
        "Autonoe",
        "Enceladus",
        "Iapetus",
        "Umbriel",
        "Algieba",
        "Despina",
        "Erinome",
        "Algenib",
        "Rasalgethi",
        "Laomedeia",
        "Achernar",
        "Alnilam",
        "Schedar",
        "Gacrux",
        "Pulcherrima",
        "Achird",
        "Zubenelgenubi",
        "Vindemiatrix",
        "Sadachbia",
        "Sadaltager",
        "Sulafat",
    )
}

/**
 * Recommended Japanese (`ja-JP`) voices for Google Cloud Text-to-Speech.
 */
object GoogleCloudTtsVoices {
    const val DEFAULT = "ja-JP-Chirp3-HD-Leda"

    val CHIRP3_HD: List<String> = listOf(
        "ja-JP-Chirp3-HD-Leda",
        "ja-JP-Chirp3-HD-Kore",
        "ja-JP-Chirp3-HD-Aoede",
        "ja-JP-Chirp3-HD-Charon",
        "ja-JP-Chirp3-HD-Fenrir",
        "ja-JP-Chirp3-HD-Puck",
        "ja-JP-Chirp3-HD-Achernar",
        "ja-JP-Chirp3-HD-Sulafat",
        "ja-JP-Chirp3-HD-Zephyr",
        "ja-JP-Chirp3-HD-Orus",
    )

    val NEURAL2: List<String> = listOf(
        "ja-JP-Neural2-B",
        "ja-JP-Neural2-C",
        "ja-JP-Neural2-D",
    )

    val WAVENET: List<String> = listOf(
        "ja-JP-Wavenet-A",
        "ja-JP-Wavenet-B",
        "ja-JP-Wavenet-C",
        "ja-JP-Wavenet-D",
    )

    val STANDARD: List<String> = listOf(
        "ja-JP-Standard-A",
        "ja-JP-Standard-B",
        "ja-JP-Standard-C",
        "ja-JP-Standard-D",
    )

    val ALL: List<String> = CHIRP3_HD + NEURAL2 + WAVENET + STANDARD

    fun isChirp3Hd(voiceName: String): Boolean =
        voiceName.contains("Chirp3-HD", ignoreCase = true)

    /**
     * Monthly free-tier character quota per GCP billing account.
     */
    fun freeMonthlyQuotaChars(voiceName: String): Long = when {
        voiceName.contains("Chirp3", ignoreCase = true) -> 1_000_000L
        voiceName.contains("Neural2", ignoreCase = true) -> 1_000_000L
        else -> 4_000_000L
    }
}

enum class CloudAudioEncoding(val wireName: String, val extension: String, val mimeType: String) {
    OGG_OPUS("OGG_OPUS", "ogg", "audio/ogg"),
    MP3("MP3", "mp3", "audio/mpeg"),
}

/**
 * Metadata for an on-device Android TTS Japanese voice.
 */
data class LocalVoiceInfo(
    val name: String,
    val displayName: String,
    val localeTag: String,
    val isNetworkRequired: Boolean,
    val quality: Int,
)

/**
 * Complete user configuration for Auto-TTS and manual speech playback.
 */
data class TtsConfig(
    val enabled: Boolean = true,
    val autoSpeakOnOcr: Boolean = false,
    val backend: TtsBackend = TtsBackend.LOCAL,
    val localVoiceName: String? = null,
    val allowNetworkLocalVoices: Boolean = false,
    val geminiModel: String = GeminiTtsModels.FLASH_LITE,
    val geminiVoice: String = GeminiTtsVoices.DEFAULT,
    val geminiStylePrompt: String = "natural clear Japanese",
    val cloudVoice: String = GoogleCloudTtsVoices.DEFAULT,
    val cloudAudioEncoding: CloudAudioEncoding = CloudAudioEncoding.OGG_OPUS,
    val speechRate: Float = 1.0f,
    val pitch: Float = 1.0f,
    val autoFallbackToLocal: Boolean = true,
    /** Monthly soft cap for cloud TTS characters; 0 disables soft-cap enforcement. */
    val monthlyCharSoftCap: Long = 950_000L,
    val autoSpeakDebounceMs: Long = 300L,
    val autoSpeakCloudTimeoutMs: Long = 3_000L,
    val manualCloudTimeoutMs: Long = 10_000L,
) {
    fun clampedSpeechRate(): Float = speechRate.coerceIn(MIN_RATE, MAX_RATE)
    fun clampedPitch(): Float = pitch.coerceIn(MIN_PITCH, MAX_PITCH)

    companion object {
        const val MIN_RATE = 0.5f
        const val MAX_RATE = 2.0f
        const val MIN_PITCH = 0.5f
        const val MAX_PITCH = 2.0f
    }
}

/**
 * Live playback & synthesis status emitted by [TtsCoordinator] for the overlay chip and UI.
 */
sealed class TtsStatus {
    data object Idle : TtsStatus()
    data object Initializing : TtsStatus()
    data class Synthesizing(val backend: TtsBackend) : TtsStatus()
    data class Speaking(val backend: TtsBackend, val text: String) : TtsStatus()
    data class MissingVoiceData(
        val message: String = "Japanese voice data is missing. Install Japanese speech data in Android TTS settings.",
    ) : TtsStatus()

    data class FallbackNotice(
        val fromBackend: TtsBackend,
        val toBackend: TtsBackend,
        val reason: String,
    ) : TtsStatus()

    data class Error(
        val backend: TtsBackend,
        val message: String,
        val httpCode: Int? = null,
    ) : TtsStatus()
}

/**
 * Outcome of a speak or synthesizeToFile request.
 *
 * [cachedAudioFile] points to the locally cached audio file (WAV/OGG/MP3) when available so
 * 1-tap AnkiDroid mining can directly attach spoken audio without re-synthesizing.
 */
data class TtsResult(
    val success: Boolean,
    val backendUsed: TtsBackend,
    val fromCache: Boolean = false,
    val cachedAudioFile: File? = null,
    val mimeType: String? = null,
    val fallbackFrom: TtsBackend? = null,
    val fallbackReason: String? = null,
    val errorMessage: String? = null,
    val httpCode: Int? = null,
    val missingVoiceData: Boolean = false,
)

/**
 * Monthly cloud TTS usage counters tracked locally for soft-cap enforcement and user visibility.
 */
data class TtsMonthlyUsage(
    val yearMonth: String,
    val geminiChars: Long = 0L,
    val geminiCalls: Long = 0L,
    val cloudChars: Long = 0L,
    val cloudCalls: Long = 0L,
) {
    fun charsFor(backend: TtsBackend): Long = when (backend) {
        TtsBackend.GEMINI_TTS -> geminiChars
        TtsBackend.GOOGLE_CLOUD_TTS -> cloudChars
        TtsBackend.LOCAL -> 0L
    }

    fun callsFor(backend: TtsBackend): Long = when (backend) {
        TtsBackend.GEMINI_TTS -> geminiCalls
        TtsBackend.GOOGLE_CLOUD_TTS -> cloudCalls
        TtsBackend.LOCAL -> 0L
    }
}

/**
 * Common provider contract implemented by [LocalSystemTtsProvider], [GeminiTtsProvider], and
 * [GoogleCloudTtsProvider].
 */
interface TtsProvider {
    val backend: TtsBackend

    /**
     * Speaks [text] aloud using [config] and returns the result (including [TtsResult.cachedAudioFile]
     * when audio was cached on disk).
     */
    suspend fun speak(text: String, config: TtsConfig, timeoutMs: Long): TtsResult

    /**
     * Synthesizes [text] to a cached audio file without playing audio aloud (e.g., for Anki export).
     */
    suspend fun synthesizeToFile(text: String, config: TtsConfig, timeoutMs: Long): TtsResult

    /**
     * Immediately interrupts any active playback.
     */
    fun stop()

    /**
     * Releases native/system audio resources.
     */
    fun release()
}

/**
 * Playback abstraction for synthesized audio files (`WAV`, `OGG_OPUS`, `MP3`) so cloud TTS
 * providers can be unit-tested on the JVM without Android `MediaPlayer` / `AudioTrack`.
 */
interface AudioPlayer {
    suspend fun playFile(file: File): Boolean
    fun stop()
    fun release()
}
