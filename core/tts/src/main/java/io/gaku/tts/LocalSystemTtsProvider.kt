package io.gaku.tts

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/**
 * Zero-bloat on-device Japanese TTS provider powered by Android's native [TextToSpeech] engine.
 *
 * Features:
 * - Offline-first Japanese (`ja`) voice ranking (`!isNetworkConnectionRequired` prioritized)
 * - Immediate interrupt (`TextToSpeech.QUEUE_FLUSH`) on new OCR sentences
 * - Clean audio ducking (`AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`) released on done/error/stop
 * - `synthesizeToFile` into [TtsAudioCache] so 1-tap AnkiDroid mining can attach spoken audio
 * - Non-blocking [TtsResult.missingVoiceData] reporting with helper intents for installing JP data
 */
class LocalSystemTtsProvider(
    context: Context,
    private val audioCache: TtsAudioCache,
) : TtsProvider {

    override val backend: TtsBackend = TtsBackend.LOCAL

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val audioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private val initLock = Any()
    @Volatile
    private var tts: TextToSpeech? = null
    @Volatile
    private var initDeferred: CompletableDeferred<Int>? = null

    private val pendingUtterances = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val focusLock = Any()
    private var activeFocusRequest: AudioFocusRequest? = null

    private fun checkJapaneseAvailability(engine: TextToSpeech): Int {
        val direct = engine.isLanguageAvailable(Locale.JAPANESE)
        if (direct >= 0) return direct
        val japan = engine.isLanguageAvailable(Locale.JAPAN)
        if (japan >= 0) return japan
        val ja = engine.isLanguageAvailable(Locale("ja"))
        if (ja >= 0) return ja
        return direct
    }

    /**
     * Returns available Japanese voices ranked offline-first, then highest quality, then name.
     */
    suspend fun listJapaneseVoices(includeNetworkVoices: Boolean = true): List<LocalVoiceInfo> {
        val engine = ensureInitialized() ?: return emptyList()
        val rawVoices = runCatching { engine.voices }.getOrNull().orEmpty()
        return rankVoices(
            voices = rawVoices.filter { it.locale?.language.equals("ja", ignoreCase = true) },
            includeNetworkVoices = includeNetworkVoices,
        ).map { voice ->
            LocalVoiceInfo(
                name = voice.name,
                displayName = formatVoiceDisplayName(voice),
                localeTag = voice.locale.toLanguageTag(),
                isNetworkRequired = voice.isNetworkConnectionRequired,
                quality = voice.quality,
            )
        }
    }

    /**
     * Checks whether Japanese speech data is currently installed and ready.
     */
    suspend fun isJapaneseVoiceAvailable(): Boolean {
        val engine = ensureInitialized() ?: return false
        val status = checkJapaneseAvailability(engine)
        return status != TextToSpeech.LANG_MISSING_DATA &&
            status != TextToSpeech.LANG_NOT_SUPPORTED
    }

    override suspend fun speak(text: String, config: TtsConfig, timeoutMs: Long): TtsResult {
        val normalized = TtsAudioCache.normalizeText(text)
        if (normalized.isEmpty()) {
            return TtsResult(
                success = false,
                backendUsed = TtsBackend.LOCAL,
                errorMessage = "Text is empty",
            )
        }

        val engine = ensureInitialized()
            ?: return TtsResult(
                success = false,
                backendUsed = TtsBackend.LOCAL,
                errorMessage = "Android TextToSpeech initialization failed",
            )

        val langStatus = checkJapaneseAvailability(engine)
        if (langStatus == TextToSpeech.LANG_MISSING_DATA ||
            langStatus == TextToSpeech.LANG_NOT_SUPPORTED
        ) {
            return TtsResult(
                success = false,
                backendUsed = TtsBackend.LOCAL,
                missingVoiceData = true,
                errorMessage = "Japanese TTS voice data is not installed on this device.",
            )
        }

        configureEngine(engine, config)

        val utteranceId = "gaku_speak_${UUID.randomUUID()}"
        val completion = CompletableDeferred<Boolean>()
        cancelAllPendingUtterances()
        pendingUtterances[utteranceId] = completion

        requestAudioFocus()
        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utteranceId)
        }

        val queued = engine.speak(normalized, TextToSpeech.QUEUE_FLUSH, params, utteranceId)
        if (queued != TextToSpeech.SUCCESS) {
            pendingUtterances.remove(utteranceId)
            abandonAudioFocus()
            return TtsResult(
                success = false,
                backendUsed = TtsBackend.LOCAL,
                errorMessage = "Android TTS speak() failed with code $queued",
            )
        }

        val effectiveTimeout = maxOf(timeoutMs.coerceAtLeast(1_000L), (normalized.length * 400L) + 15_000L)
        val completed: Boolean = withTimeoutOrNull(effectiveTimeout) {
            suspendCancellableCoroutine<Boolean> { cont ->
                cont.invokeOnCancellation {
                    if (pendingUtterances.remove(utteranceId) != null) {
                        runCatching { engine.stop() }
                        abandonAudioFocus()
                    }
                }
                completion.invokeOnCompletion {
                    if (cont.isActive) {
                        cont.resume(runCatching { completion.getCompleted() }.getOrDefault(false))
                    }
                }
            }
        } ?: run {
            pendingUtterances.remove(utteranceId)
            runCatching { engine.stop() }
            abandonAudioFocus()
            return TtsResult(
                success = false,
                backendUsed = TtsBackend.LOCAL,
                errorMessage = "Local TTS timed out after ${effectiveTimeout}ms",
            )
        }

        return TtsResult(
            success = completed,
            backendUsed = TtsBackend.LOCAL,
            errorMessage = if (completed) null else "Local TTS utterance interrupted or failed",
        )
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
                backendUsed = TtsBackend.LOCAL,
                errorMessage = "Text is empty",
            )
        }

        val voiceTag = config.localVoiceName?.takeIf { it.isNotBlank() } ?: "default_ja"
        val cacheKey = TtsAudioCache.computeKey(
            backend = TtsBackend.LOCAL,
            voiceOrModel = voiceTag,
            rate = config.clampedSpeechRate(),
            pitch = config.clampedPitch(),
            text = normalized,
        )
        audioCache.get(cacheKey)?.let { cached ->
            return@withContext TtsResult(
                success = true,
                backendUsed = TtsBackend.LOCAL,
                fromCache = true,
                cachedAudioFile = cached,
                mimeType = "audio/wav",
            )
        }

        val engine = ensureInitialized()
            ?: return@withContext TtsResult(
                success = false,
                backendUsed = TtsBackend.LOCAL,
                errorMessage = "Android TextToSpeech initialization failed",
            )

        val langStatus = engine.isLanguageAvailable(Locale.JAPANESE)
        if (langStatus == TextToSpeech.LANG_MISSING_DATA ||
            langStatus == TextToSpeech.LANG_NOT_SUPPORTED
        ) {
            return@withContext TtsResult(
                success = false,
                backendUsed = TtsBackend.LOCAL,
                missingVoiceData = true,
                errorMessage = "Japanese TTS voice data is not installed on this device.",
            )
        }

        configureEngine(engine, config)

        val utteranceId = "gaku_synth_${UUID.randomUUID()}"
        val tmpFile = File(audioCache.cacheDir, "$utteranceId.tmp.wav")
        audioCache.cacheDir.mkdirs()

        val completion = CompletableDeferred<Boolean>()
        pendingUtterances[utteranceId] = completion

        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utteranceId)
        }

        val queued = engine.synthesizeToFile(normalized, params, tmpFile, utteranceId)
        if (queued != TextToSpeech.SUCCESS) {
            pendingUtterances.remove(utteranceId)
            tmpFile.delete()
            return@withContext TtsResult(
                success = false,
                backendUsed = TtsBackend.LOCAL,
                errorMessage = "Android TTS synthesizeToFile() failed with code $queued",
            )
        }

        val ok = withTimeoutOrNull(timeoutMs.coerceAtLeast(1_000L)) {
            completion.await()
        } ?: false

        pendingUtterances.remove(utteranceId)
        if (!ok || !tmpFile.isFile || tmpFile.length() <= 0L) {
            tmpFile.delete()
            return@withContext TtsResult(
                success = false,
                backendUsed = TtsBackend.LOCAL,
                errorMessage = "Local TTS audio export failed or timed out",
            )
        }

        val cached = try {
            audioCache.putFile(cacheKey, tmpFile, "wav")
        } finally {
            tmpFile.delete()
        }

        TtsResult(
            success = true,
            backendUsed = TtsBackend.LOCAL,
            fromCache = false,
            cachedAudioFile = cached,
            mimeType = "audio/wav",
        )
    }

    override fun stop() {
        cancelAllPendingUtterances()
        runCatching { tts?.stop() }
        abandonAudioFocus()
    }

    override fun release() {
        stop()
        synchronized(initLock) {
            runCatching { tts?.shutdown() }
            tts = null
            initDeferred = null
        }
    }

    private suspend fun ensureInitialized(): TextToSpeech? {
        val deferred: CompletableDeferred<Int>
        synchronized(initLock) {
            val existing = initDeferred
            if (existing != null) {
                deferred = existing
            } else {
                val created = CompletableDeferred<Int>()
                initDeferred = created
                deferred = created
                val engine = TextToSpeech(appContext) { status ->
                    created.complete(status)
                }
                engine.setAudioAttributes(audioAttributes)
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) = Unit

                    override fun onDone(utteranceId: String?) {
                        if (utteranceId != null) {
                            pendingUtterances.remove(utteranceId)?.complete(true)
                        }
                        if (utteranceId?.startsWith("gaku_speak_") == true) {
                            abandonAudioFocus()
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        if (utteranceId != null) {
                            pendingUtterances.remove(utteranceId)?.complete(false)
                        }
                        if (utteranceId?.startsWith("gaku_speak_") == true) {
                            abandonAudioFocus()
                        }
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        if (utteranceId != null) {
                            pendingUtterances.remove(utteranceId)?.complete(false)
                        }
                        if (utteranceId?.startsWith("gaku_speak_") == true) {
                            abandonAudioFocus()
                        }
                    }

                    override fun onStop(utteranceId: String?, interrupted: Boolean) {
                        if (utteranceId != null) {
                            pendingUtterances.remove(utteranceId)?.complete(false)
                        }
                        if (utteranceId?.startsWith("gaku_speak_") == true) {
                            abandonAudioFocus()
                        }
                    }
                })
                tts = engine
            }
        }

        val status = withTimeoutOrNull(INIT_TIMEOUT_MS) { deferred.await() }
        if (status != TextToSpeech.SUCCESS) {
            synchronized(initLock) {
                if (initDeferred === deferred) {
                    initDeferred = null
                    runCatching { tts?.shutdown() }
                    tts = null
                }
            }
            return null
        }
        return tts
    }

    private fun configureEngine(engine: TextToSpeech, config: TtsConfig) {
        val targetLocale = if (engine.isLanguageAvailable(Locale.JAPANESE) >= 0) Locale.JAPANESE else Locale.JAPAN
        runCatching { engine.language = targetLocale }
        engine.setSpeechRate(config.clampedSpeechRate())
        engine.setPitch(config.clampedPitch())

        val rawVoices = runCatching { engine.voices }.getOrNull().orEmpty()
        val jpVoices = rawVoices.filter { it.locale?.language.equals("ja", ignoreCase = true) }
        val selected = config.localVoiceName?.let { preferred ->
            jpVoices.firstOrNull { it.name == preferred }
        } ?: rankVoices(jpVoices, includeNetworkVoices = config.allowNetworkLocalVoices).firstOrNull()

        if (selected != null) {
            runCatching { engine.voice = selected }
        }
    }

    private fun rankVoices(voices: List<Voice>, includeNetworkVoices: Boolean): List<Voice> {
        val filtered = if (includeNetworkVoices) {
            voices
        } else {
            voices.filter { !it.isNetworkConnectionRequired }.ifEmpty { voices }
        }
        return filtered.sortedWith(
            compareBy<Voice>(
                { it.isNetworkConnectionRequired }, // offline first
                { -it.quality },
                { it.name },
            ),
        )
    }

    private fun formatVoiceDisplayName(voice: Voice): String {
        val mode = if (voice.isNetworkConnectionRequired) "Network" else "Offline"
        return "${voice.name} ($mode)"
    }

    private fun requestAudioFocus() {
        synchronized(focusLock) {
            activeFocusRequest?.let { old ->
                runCatching { audioManager.abandonAudioFocusRequest(old) }
            }
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(audioAttributes)
                .setOnAudioFocusChangeListener { change ->
                    if (change == AudioManager.AUDIOFOCUS_LOSS ||
                        change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                    ) {
                        stop()
                    }
                }
                .build()
            audioManager.requestAudioFocus(request)
            activeFocusRequest = request
        }
    }

    private fun abandonAudioFocus() {
        synchronized(focusLock) {
            activeFocusRequest?.let { req ->
                runCatching { audioManager.abandonAudioFocusRequest(req) }
                activeFocusRequest = null
            }
        }
    }

    private fun cancelAllPendingUtterances() {
        val keys = pendingUtterances.keys.toList()
        for (key in keys) {
            pendingUtterances.remove(key)?.complete(false)
        }
    }

    companion object {
        private const val INIT_TIMEOUT_MS = 5_000L

        /**
         * Launches the system TTS voice-data installer when [TtsResult.missingVoiceData] is true.
         */
        fun createInstallVoiceDataIntent(): Intent =
            Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        /**
         * Fallback intent opening Android's Text-to-Speech settings screen.
         */
        fun createTtsSettingsIntent(): Intent =
            Intent("com.android.settings.TTS_SETTINGS")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
