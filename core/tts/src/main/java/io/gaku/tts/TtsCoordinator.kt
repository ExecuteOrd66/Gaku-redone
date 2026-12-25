package io.gaku.tts

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.File
import java.time.YearMonth
import java.time.ZoneId

/**
 * Persistence interface for monthly cloud TTS character & call counters.
 */
interface TtsUsageTracker {
    suspend fun getCurrentUsage(): TtsMonthlyUsage
    fun usageFlow(): Flow<TtsMonthlyUsage>
    suspend fun recordUsage(backend: TtsBackend, chars: Int)
    suspend fun resetCurrentMonth()
}

/**
 * In-memory [TtsUsageTracker] suitable for JVM unit tests.
 */
class InMemoryTtsUsageTracker(
    private val monthProvider: () -> String = { currentYearMonth() },
) : TtsUsageTracker {
    private val state = MutableStateFlow(TtsMonthlyUsage(yearMonth = monthProvider()))

    override suspend fun getCurrentUsage(): TtsMonthlyUsage {
        val month = monthProvider()
        val current = state.value
        return if (current.yearMonth == month) {
            current
        } else {
            TtsMonthlyUsage(yearMonth = month).also { state.value = it }
        }
    }

    override fun usageFlow(): Flow<TtsMonthlyUsage> = state.asStateFlow()

    override suspend fun recordUsage(backend: TtsBackend, chars: Int) {
        if (backend == TtsBackend.LOCAL || chars <= 0) return
        val current = getCurrentUsage()
        state.value = when (backend) {
            TtsBackend.GEMINI_TTS -> current.copy(
                geminiChars = current.geminiChars + chars,
                geminiCalls = current.geminiCalls + 1,
            )
            TtsBackend.GOOGLE_CLOUD_TTS -> current.copy(
                cloudChars = current.cloudChars + chars,
                cloudCalls = current.cloudCalls + 1,
            )
            TtsBackend.LOCAL -> current
        }
    }

    override suspend fun resetCurrentMonth() {
        state.value = TtsMonthlyUsage(yearMonth = monthProvider())
    }
}

/**
 * Jetpack DataStore-backed [TtsUsageTracker] with automatic monthly rollover (America/Los_Angeles,
 * matching Google Cloud TTS quota reset timezone).
 */
class DataStoreTtsUsageTracker(
    private val dataStore: DataStore<Preferences>,
    private val monthProvider: () -> String = { currentYearMonth() },
) : TtsUsageTracker {

    override suspend fun getCurrentUsage(): TtsMonthlyUsage {
        val prefs = dataStore.data.first()
        return parseUsage(prefs, monthProvider())
    }

    override fun usageFlow(): Flow<TtsMonthlyUsage> = dataStore.data.map { prefs ->
        parseUsage(prefs, monthProvider())
    }

    override suspend fun recordUsage(backend: TtsBackend, chars: Int) {
        if (backend == TtsBackend.LOCAL || chars <= 0) return
        val month = monthProvider()
        dataStore.edit { prefs ->
            val storedMonth = prefs[KEY_YEAR_MONTH]
            if (storedMonth != month) {
                prefs[KEY_YEAR_MONTH] = month
                prefs[KEY_GEMINI_CHARS] = 0L
                prefs[KEY_GEMINI_CALLS] = 0L
                prefs[KEY_CLOUD_CHARS] = 0L
                prefs[KEY_CLOUD_CALLS] = 0L
            }
            when (backend) {
                TtsBackend.GEMINI_TTS -> {
                    prefs[KEY_GEMINI_CHARS] = (prefs[KEY_GEMINI_CHARS] ?: 0L) + chars
                    prefs[KEY_GEMINI_CALLS] = (prefs[KEY_GEMINI_CALLS] ?: 0L) + 1L
                }
                TtsBackend.GOOGLE_CLOUD_TTS -> {
                    prefs[KEY_CLOUD_CHARS] = (prefs[KEY_CLOUD_CHARS] ?: 0L) + chars
                    prefs[KEY_CLOUD_CALLS] = (prefs[KEY_CLOUD_CALLS] ?: 0L) + 1L
                }
                TtsBackend.LOCAL -> Unit
            }
        }
    }

    override suspend fun resetCurrentMonth() {
        val month = monthProvider()
        dataStore.edit { prefs ->
            prefs[KEY_YEAR_MONTH] = month
            prefs[KEY_GEMINI_CHARS] = 0L
            prefs[KEY_GEMINI_CALLS] = 0L
            prefs[KEY_CLOUD_CHARS] = 0L
            prefs[KEY_CLOUD_CALLS] = 0L
        }
    }

    private fun parseUsage(prefs: Preferences, expectedMonth: String): TtsMonthlyUsage {
        val storedMonth = prefs[KEY_YEAR_MONTH]
        if (storedMonth != expectedMonth) {
            return TtsMonthlyUsage(yearMonth = expectedMonth)
        }
        return TtsMonthlyUsage(
            yearMonth = expectedMonth,
            geminiChars = prefs[KEY_GEMINI_CHARS] ?: 0L,
            geminiCalls = prefs[KEY_GEMINI_CALLS] ?: 0L,
            cloudChars = prefs[KEY_CLOUD_CHARS] ?: 0L,
            cloudCalls = prefs[KEY_CLOUD_CALLS] ?: 0L,
        )
    }

    companion object {
        private val KEY_YEAR_MONTH = stringPreferencesKey("usage_year_month")
        private val KEY_GEMINI_CHARS = longPreferencesKey("usage_gemini_chars")
        private val KEY_GEMINI_CALLS = longPreferencesKey("usage_gemini_calls")
        private val KEY_CLOUD_CHARS = longPreferencesKey("usage_cloud_chars")
        private val KEY_CLOUD_CALLS = longPreferencesKey("usage_cloud_calls")

        fun create(context: Context): DataStoreTtsUsageTracker {
            val file = File(File(context.applicationContext.filesDir, "datastore"), "gaku_tts_usage.preferences_pb")
            val ds = PreferenceDataStoreFactory.create(
                produceFile = {
                    file.parentFile?.mkdirs()
                    file
                },
            )
            return DataStoreTtsUsageTracker(ds)
        }
    }
}

private fun currentYearMonth(): String =
    YearMonth.now(ZoneId.of("America/Los_Angeles")).toString()

/**
 * Central orchestrator for Auto-TTS on OCR change, manual speak/stop, Anki audio export,
 * monthly usage tracking + soft-cap enforcement, and seamless automatic fallback to
 * [TtsBackend.LOCAL] on cloud error, timeout, missing key, or quota exhaustion.
 */
class TtsCoordinator(
    private val localProvider: TtsProvider,
    private val geminiProvider: TtsProvider,
    private val cloudProvider: TtsProvider,
    private val audioCache: TtsAudioCache,
    private val usageTracker: TtsUsageTracker = InMemoryTtsUsageTracker(),
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val _status = MutableStateFlow<TtsStatus>(TtsStatus.Idle)
    val status: StateFlow<TtsStatus> = _status.asStateFlow()

    val usageFlow: Flow<TtsMonthlyUsage> = usageTracker.usageFlow()

    private val jobLock = Any()
    private var autoSpeakJob: Job? = null
    private var activeSpeakJob: Job? = null
    @Volatile
    private var lastAutoSpokenText: String? = null

    /**
     * Triggered when OCR text updates in the overlay. Debounces rapid updates, deduplicates
     * identical normalized text, interrupts any stale speech, and enforces the tighter
     * [TtsConfig.autoSpeakCloudTimeoutMs] (3s default) with automatic local fallback.
     */
    fun onOcrTextChanged(
        rawText: String,
        config: TtsConfig,
        onCompleted: ((TtsResult) -> Unit)? = null,
    ) {
        if (!config.enabled || !config.autoSpeakOnOcr) return
        val normalized = TtsAudioCache.normalizeText(rawText)
        if (normalized.isEmpty()) return
        if (normalized == lastAutoSpokenText) return

        synchronized(jobLock) {
            autoSpeakJob?.cancel()
            autoSpeakJob = scope.launch {
                val debounceMs = config.autoSpeakDebounceMs.coerceAtLeast(0L)
                if (debounceMs > 0L) {
                    delay(debounceMs)
                }
                if (normalized == lastAutoSpokenText) return@launch
                lastAutoSpokenText = normalized
                val result = speakInternal(normalized, config, isAuto = true)
                onCompleted?.invoke(result)
            }
        }
    }

    /**
     * Speaks [rawText] immediately (interrupting any active utterance).
     */
    suspend fun speak(
        rawText: String,
        config: TtsConfig,
        isAuto: Boolean = false,
    ): TtsResult {
        val normalized = TtsAudioCache.normalizeText(rawText)
        if (normalized.isEmpty()) {
            return TtsResult(
                success = false,
                backendUsed = config.backend,
                errorMessage = "Text is empty",
            )
        }
        synchronized(jobLock) {
            autoSpeakJob?.cancel()
            activeSpeakJob?.cancel()
        }
        return speakInternal(normalized, config, isAuto = isAuto)
    }

    /**
     * Launches a fire-and-forget manual speak request on the coordinator's coroutine scope.
     */
    fun speakAsync(
        rawText: String,
        config: TtsConfig,
        onCompleted: ((TtsResult) -> Unit)? = null,
    ): Job {
        val normalized = TtsAudioCache.normalizeText(rawText)
        synchronized(jobLock) {
            autoSpeakJob?.cancel()
            activeSpeakJob?.cancel()
            val job = scope.launch {
                val result = speakInternal(normalized, config, isAuto = false)
                onCompleted?.invoke(result)
            }
            activeSpeakJob = job
            return job
        }
    }

    /**
     * Synthesizes [rawText] to a cached audio file without speaking aloud — ideal for 1-tap
     * AnkiDroid note creation with attached audio.
     */
    suspend fun synthesizeForExport(rawText: String, config: TtsConfig): TtsResult {
        val normalized = TtsAudioCache.normalizeText(rawText)
        if (normalized.isEmpty()) {
            return TtsResult(
                success = false,
                backendUsed = config.backend,
                errorMessage = "Text is empty",
            )
        }
        return executeWithFallback(
            normalizedText = normalized,
            config = config,
            timeoutMs = config.manualCloudTimeoutMs,
            playAudio = false,
        )
    }

    /**
     * Immediately stops active playback and cancels any pending Auto-TTS debounce timer.
     */
    fun stop() {
        synchronized(jobLock) {
            autoSpeakJob?.cancel()
            autoSpeakJob = null
            activeSpeakJob?.cancel()
            activeSpeakJob = null
        }
        stopAllProviders()
        _status.value = TtsStatus.Idle
    }

    /**
     * Clears Auto-TTS deduplication memory (call when overlay hides or user moves capture box).
     */
    fun resetAutoSpeakDedup() {
        lastAutoSpokenText = null
    }

    suspend fun getMonthlyUsage(): TtsMonthlyUsage = usageTracker.getCurrentUsage()

    fun cacheStats(): TtsAudioCache.CacheStats = audioCache.stats()

    fun clearCache() = audioCache.clear()

    fun release() {
        stop()
        localProvider.release()
        geminiProvider.release()
        cloudProvider.release()
        scope.cancel()
    }

    private suspend fun speakInternal(
        normalizedText: String,
        config: TtsConfig,
        isAuto: Boolean,
    ): TtsResult {
        if (normalizedText.isEmpty()) {
            return TtsResult(
                success = false,
                backendUsed = config.backend,
                errorMessage = "Text is empty",
            )
        }
        stopAllProviders()
        val timeoutMs = if (isAuto) config.autoSpeakCloudTimeoutMs else config.manualCloudTimeoutMs
        return executeWithFallback(
            normalizedText = normalizedText,
            config = config,
            timeoutMs = timeoutMs,
            playAudio = true,
        )
    }

    private suspend fun executeWithFallback(
        normalizedText: String,
        config: TtsConfig,
        timeoutMs: Long,
        playAudio: Boolean,
    ): TtsResult {
        val preferred = config.backend
        if (preferred == TtsBackend.LOCAL) {
            return runLocalProvider(
                normalizedText = normalizedText,
                config = config,
                timeoutMs = timeoutMs.coerceAtLeast(LOCAL_MIN_TIMEOUT_MS),
                playAudio = playAudio,
                fallbackFrom = null,
                fallbackReason = null,
            )
        }

        // Check if already cached on disk — cache hits incur zero billing and bypass monthly cap!
        val cacheKey = computeCloudCacheKey(preferred, config, normalizedText)
        val hasCachedHit = audioCache.get(cacheKey) != null

        if (!hasCachedHit && config.monthlyCharSoftCap > 0L) {
            val usage = usageTracker.getCurrentUsage()
            val projected = usage.charsFor(preferred) + normalizedText.length
            if (projected > config.monthlyCharSoftCap) {
                val reason = "Monthly cloud TTS soft cap (${config.monthlyCharSoftCap} chars) reached"
                return handleCloudFailure(
                    normalizedText = normalizedText,
                    config = config,
                    timeoutMs = timeoutMs,
                    playAudio = playAudio,
                    fromBackend = preferred,
                    reason = reason,
                    httpCode = null,
                )
            }
        }

        if (playAudio) {
            _status.value = if (hasCachedHit) {
                TtsStatus.Speaking(preferred, normalizedText)
            } else {
                TtsStatus.Synthesizing(preferred)
            }
        }

        val provider = providerFor(preferred)
        val cloudResult = try {
            if (playAudio) {
                provider.speak(normalizedText, config, timeoutMs)
            } else {
                provider.synthesizeToFile(normalizedText, config, timeoutMs)
            }
        } catch (ce: CancellationException) {
            if (playAudio) _status.value = TtsStatus.Idle
            throw ce
        } catch (t: Throwable) {
            TtsResult(
                success = false,
                backendUsed = preferred,
                errorMessage = t.message ?: "Unexpected cloud TTS error",
            )
        }

        if (cloudResult.success) {
            if (!cloudResult.fromCache) {
                usageTracker.recordUsage(preferred, normalizedText.length)
            }
            if (playAudio) _status.value = TtsStatus.Idle
            return cloudResult
        }

        val reason = buildFallbackReason(preferred, cloudResult)
        return handleCloudFailure(
            normalizedText = normalizedText,
            config = config,
            timeoutMs = timeoutMs,
            playAudio = playAudio,
            fromBackend = preferred,
            reason = reason,
            httpCode = cloudResult.httpCode,
        )
    }

    private suspend fun handleCloudFailure(
        normalizedText: String,
        config: TtsConfig,
        timeoutMs: Long,
        playAudio: Boolean,
        fromBackend: TtsBackend,
        reason: String,
        httpCode: Int?,
    ): TtsResult {
        if (!config.autoFallbackToLocal) {
            if (playAudio) {
                _status.value = TtsStatus.Error(
                    backend = fromBackend,
                    message = reason,
                    httpCode = httpCode,
                )
            }
            return TtsResult(
                success = false,
                backendUsed = fromBackend,
                httpCode = httpCode,
                errorMessage = reason,
            )
        }

        if (playAudio) {
            _status.value = TtsStatus.FallbackNotice(
                fromBackend = fromBackend,
                toBackend = TtsBackend.LOCAL,
                reason = reason,
            )
        }

        return runLocalProvider(
            normalizedText = normalizedText,
            config = config,
            timeoutMs = timeoutMs.coerceAtLeast(LOCAL_MIN_TIMEOUT_MS),
            playAudio = playAudio,
            fallbackFrom = fromBackend,
            fallbackReason = reason,
        )
    }

    private suspend fun runLocalProvider(
        normalizedText: String,
        config: TtsConfig,
        timeoutMs: Long,
        playAudio: Boolean,
        fallbackFrom: TtsBackend?,
        fallbackReason: String?,
    ): TtsResult {
        if (playAudio && fallbackFrom == null) {
            _status.value = TtsStatus.Speaking(TtsBackend.LOCAL, normalizedText)
        }

        val localResult = try {
            if (playAudio) {
                localProvider.speak(normalizedText, config, timeoutMs)
            } else {
                localProvider.synthesizeToFile(normalizedText, config, timeoutMs)
            }
        } catch (ce: CancellationException) {
            if (playAudio) _status.value = TtsStatus.Idle
            throw ce
        } catch (t: Throwable) {
            TtsResult(
                success = false,
                backendUsed = TtsBackend.LOCAL,
                errorMessage = t.message ?: "Local TTS failed",
            )
        }

        if (playAudio) {
            _status.value = when {
                localResult.missingVoiceData -> TtsStatus.MissingVoiceData(
                    localResult.errorMessage ?: "Japanese voice data is not installed.",
                )
                !localResult.success -> TtsStatus.Error(
                    backend = TtsBackend.LOCAL,
                    message = localResult.errorMessage ?: "Local TTS playback failed",
                )
                fallbackFrom != null && fallbackReason != null -> TtsStatus.FallbackNotice(
                    fromBackend = fallbackFrom,
                    toBackend = TtsBackend.LOCAL,
                    reason = fallbackReason,
                )
                else -> TtsStatus.Idle
            }
        }

        return localResult.copy(
            fallbackFrom = fallbackFrom,
            fallbackReason = fallbackReason,
        )
    }

    private fun computeCloudCacheKey(
        backend: TtsBackend,
        config: TtsConfig,
        normalizedText: String,
    ): String {
        val voiceOrModel = when (backend) {
            TtsBackend.GEMINI_TTS -> {
                val model = config.geminiModel.trim().ifEmpty { GeminiTtsModels.FLASH_LITE }
                val voice = config.geminiVoice.trim().ifEmpty { GeminiTtsVoices.DEFAULT }
                "$model:$voice"
            }
            TtsBackend.GOOGLE_CLOUD_TTS -> {
                val voice = config.cloudVoice.trim().ifEmpty { GoogleCloudTtsVoices.DEFAULT }
                "$voice:${config.cloudAudioEncoding.wireName}"
            }
            TtsBackend.LOCAL -> config.localVoiceName?.takeIf { it.isNotBlank() } ?: "default_ja"
        }
        return TtsAudioCache.computeKey(
            backend = backend,
            voiceOrModel = voiceOrModel,
            rate = config.clampedSpeechRate(),
            pitch = config.clampedPitch(),
            text = normalizedText,
        )
    }

    private fun buildFallbackReason(backend: TtsBackend, result: TtsResult): String {
        val label = when (backend) {
            TtsBackend.GEMINI_TTS -> "Gemini TTS"
            TtsBackend.GOOGLE_CLOUD_TTS -> "Google Cloud TTS"
            TtsBackend.LOCAL -> "Local TTS"
        }
        return when (result.httpCode) {
            401 -> "$label key invalid (401); switched to on-device voice"
            403 -> "$label access denied (403); switched to on-device voice"
            429 -> "$label rate/quota limit reached (429); switched to on-device voice"
            in 500..599 -> "$label server error (${result.httpCode}); switched to on-device voice"
            else -> {
                val detail = result.errorMessage?.takeIf { it.isNotBlank() } ?: "unavailable"
                "$label $detail; switched to on-device voice"
            }
        }
    }

    private fun providerFor(backend: TtsBackend): TtsProvider = when (backend) {
        TtsBackend.LOCAL -> localProvider
        TtsBackend.GEMINI_TTS -> geminiProvider
        TtsBackend.GOOGLE_CLOUD_TTS -> cloudProvider
    }

    private fun stopAllProviders() {
        runCatching { localProvider.stop() }
        runCatching { geminiProvider.stop() }
        runCatching { cloudProvider.stop() }
    }

    companion object {
        private const val LOCAL_MIN_TIMEOUT_MS = 10_000L

        /**
         * Production factory wiring Android [LocalSystemTtsProvider], [GeminiTtsProvider],
         * [GoogleCloudTtsProvider], [SecretStore], [TtsAudioCache], and [DataStoreTtsUsageTracker].
         */
        fun create(
            context: Context,
            secretStore: SecretStore = SecretStore.getInstance(context),
            audioCache: TtsAudioCache = TtsAudioCache(context.applicationContext.cacheDir),
        ): TtsCoordinator {
            val appContext = context.applicationContext
            val audioPlayer = AndroidAudioPlayer(appContext)
            val local = LocalSystemTtsProvider(appContext, audioCache)
            val gemini = GeminiTtsProvider(
                apiKeyProvider = { secretStore.getGeminiApiKey() },
                audioCache = audioCache,
                audioPlayer = audioPlayer,
            )
            val cloud = GoogleCloudTtsProvider(
                apiKeyProvider = { secretStore.getGoogleCloudTtsApiKey() },
                audioCache = audioCache,
                audioPlayer = audioPlayer,
            )
            val usage = DataStoreTtsUsageTracker.create(appContext)
            return TtsCoordinator(
                localProvider = local,
                geminiProvider = gemini,
                cloudProvider = cloud,
                audioCache = audioCache,
                usageTracker = usage,
            )
        }
    }
}
