package app.gaku

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import androidx.preference.PreferenceManager
import app.gaku.model.TextDirection
import app.gaku.srs.SrsSettings
import io.gaku.ai.HeliumConfig
import io.gaku.ai.HeliumModelPreset
import io.gaku.ai.ThinkingLevel
import io.gaku.tts.CloudAudioEncoding
import io.gaku.tts.GeminiTtsModels
import io.gaku.tts.GeminiTtsVoices
import io.gaku.tts.GoogleCloudTtsVoices
import io.gaku.tts.TtsBackend
import io.gaku.tts.TtsConfig

enum class RescanSensitivity(val prefValue: String, val label: String, val deadband: Int) {
    SENSITIVE("sensitive", "Sensitive", 4),
    BALANCED("balanced", "Balanced (Default)", 6),
    STRICT("strict", "Strict", 10);

    companion object {
        fun fromPref(value: String?): RescanSensitivity =
            entries.firstOrNull { it.prefValue.equals(value?.trim(), ignoreCase = true) } ?: BALANCED
    }
}

enum class FuriganaMode(val prefValue: String, val label: String) {
    OFF("off", "Off"),
    UNKNOWN_AND_LEARNING("unknown_learning", "Unknown & Learning Only"),
    ALL("all", "All Kanji");

    companion object {
        fun fromPref(value: String?): FuriganaMode =
            entries.firstOrNull { it.prefValue.equals(value?.trim(), ignoreCase = true) } ?: UNKNOWN_AND_LEARNING
    }
}

/** Typed access to the default SharedPreferences (keys match res/xml/preferences.xml). */
class Settings(context: Context) : SrsSettings {
    val prefs: SharedPreferences = PreferenceManager.getDefaultSharedPreferences(context)

    private fun str(k: String, d: String) = prefs.getString(k, d)?.takeIf { it.isNotBlank() } ?: d
    private fun bool(k: String, d: Boolean) = prefs.getBoolean(k, d)

    // OCR
    val accelerator get() = str("ocr_accelerator", "auto")
    val threads get() = str("ocr_threads", "4").toIntOrNull()?.coerceIn(1, 8) ?: 4
    var textDirection: TextDirection
        get() = runCatching { TextDirection.valueOf(str("text_direction", "AUTO")) }.getOrDefault(TextDirection.AUTO)
        set(v) = prefs.edit().putString("text_direction", v.name).apply()
    val autoCorrect get() = bool("auto_correct", true)
    val stripFurigana get() = bool("strip_furigana", true)
    val correctThreshold get() = str("correct_threshold", "0.85").toFloatOrNull() ?: 0.85f

    // Auto-Rescan & Freeze Frame
    var autoRescanEnabled: Boolean
        get() = bool("auto_rescan_enabled", false)
        set(v) = prefs.edit().putBoolean("auto_rescan_enabled", v).apply()
    var autoRescanStaticMs: Int
        get() = prefs.getInt("auto_rescan_static_ms", 100).coerceIn(50, 500)
        set(v) = prefs.edit().putInt("auto_rescan_static_ms", v.coerceIn(50, 500)).apply()
    val autoRescanSensitivity: RescanSensitivity
        get() = RescanSensitivity.fromPref(str("auto_rescan_sensitivity", "balanced"))
    var freezeFrame: Boolean
        get() = bool("freeze_frame", false)
        set(v) = prefs.edit().putBoolean("freeze_frame", v).apply()

    // Overlay & Immersion
    var instantMode: Boolean
        get() = bool("instant_mode", false)
        set(v) = prefs.edit().putBoolean("instant_mode", v).apply()
    var hidden: Boolean
        get() = bool("overlay_hidden", false)
        set(v) = prefs.edit().putBoolean("overlay_hidden", v).apply()
    val snapEnabled get() = bool("snap_enabled", true)
    val showPresetBar get() = bool("show_preset_bar", true)
    val showFloatingToolbar get() = bool("show_floating_toolbar", true)
    val joyconEnabled get() = bool("joycon_enabled", true)
    val joyconEdge get() = str("joycon_edge", "right")
    val joyconPinLocked get() = bool("joycon_pin_locked", false)
    var joyconHintShown: Boolean
        get() = bool("joycon_hint_shown", false)
        set(v) = prefs.edit().putBoolean("joycon_hint_shown", v).apply()
    var joyconX: Int
        get() = prefs.getInt("joycon_x", -1)
        set(v) = prefs.edit().putInt("joycon_x", v).apply()
    var joyconY: Int
        get() = prefs.getInt("joycon_y", -1)
        set(v) = prefs.edit().putInt("joycon_y", v).apply()
    var joyconXPortPct: Float
        get() = prefs.getFloat("joycon_x_port_pct", -1f)
        set(v) = prefs.edit().putFloat("joycon_x_port_pct", v).apply()
    var joyconYPortPct: Float
        get() = prefs.getFloat("joycon_y_port_pct", -1f)
        set(v) = prefs.edit().putFloat("joycon_y_port_pct", v).apply()
    var joyconXLandPct: Float
        get() = prefs.getFloat("joycon_x_land_pct", -1f)
        set(v) = prefs.edit().putFloat("joycon_x_land_pct", v).apply()
    var joyconYLandPct: Float
        get() = prefs.getFloat("joycon_y_land_pct", -1f)
        set(v) = prefs.edit().putFloat("joycon_y_land_pct", v).apply()

    fun resetJoyconPosition() {
        prefs.edit()
            .putFloat("joycon_x_port_pct", -1f)
            .putFloat("joycon_y_port_pct", -1f)
            .putFloat("joycon_x_land_pct", -1f)
            .putFloat("joycon_y_land_pct", -1f)
            .putInt("joycon_x", -1)
            .putInt("joycon_y", -1)
            .apply()
    }
    val popupScalePct: Int
        get() = runCatching {
            prefs.getInt("popup_scale_pct", 100)
        }.getOrElse {
            prefs.getString("popup_scale_pct", "100")?.toIntOrNull() ?: 100
        }.coerceIn(70, 150)
    var popupScale: Float
        get() = popupScalePct / 100f
        set(v) = prefs.edit().putInt("popup_scale_pct", (v * 100).toInt().coerceIn(70, 150)).apply()
    val borderColor get() = runCatching { Color.parseColor(str("border_color", "#3949AB")) }.getOrDefault(0xFF3949AB.toInt())
    val borderThicknessDp get() = str("border_thickness", "2").toIntOrNull()?.coerceIn(1, 8) ?: 2
    val underlineWords get() = bool("underline_words", true)
    val furiganaMode: FuriganaMode
        get() = FuriganaMode.fromPref(str("furigana_mode", "off"))
    val furiganaScalePct: Int
        get() = runCatching {
            prefs.getInt("furigana_scale_pct", 50)
        }.getOrElse {
            prefs.getString("furigana_scale_pct", "50")?.toIntOrNull() ?: 50
        }.coerceIn(25, 75)
    val furiganaScale: Float
        get() = furiganaScalePct / 100f
    val furiganaPitchColors get() = bool("furigana_pitch_colors", true)
    val activeLineFuriganaFocus get() = bool("active_line_furigana_focus", true)
    val experimentalRasterPitchRecolor get() = bool("experimental_raster_pitch_recolor", false)
    val showOneTargetGlow get() = bool("show_1t_glow", true)

    var boxX: Int
        get() = prefs.getInt("box_x", -1)
        set(v) = prefs.edit().putInt("box_x", v).apply()
    var boxY: Int
        get() = prefs.getInt("box_y", -1)
        set(v) = prefs.edit().putInt("box_y", v).apply()
    var boxW: Int
        get() = prefs.getInt("box_w", -1)
        set(v) = prefs.edit().putInt("box_w", v).apply()
    var boxH: Int
        get() = prefs.getInt("box_h", -1)
        set(v) = prefs.edit().putInt("box_h", v).apply()

    // Auto-TTS & Voice
    var autoTtsEnabled: Boolean
        get() = bool("auto_tts_enabled", false)
        set(v) = prefs.edit().putBoolean("auto_tts_enabled", v).apply()
    val ttsBackend: TtsBackend
        get() = when (str("tts_backend", "local").lowercase()) {
            "gemini", "gemini_tts" -> TtsBackend.GEMINI_TTS
            "cloud", "google_cloud_tts" -> TtsBackend.GOOGLE_CLOUD_TTS
            else -> TtsBackend.LOCAL
        }
    var ttsLocalVoice: String?
        get() = prefs.getString("tts_local_voice", null)?.takeIf { it.isNotBlank() }
        set(v) = prefs.edit().putString("tts_local_voice", v.orEmpty()).apply()
    val ttsAllowNetworkLocalVoices get() = bool("tts_allow_network_local_voices", false)
    val ttsGeminiModel get() = str("tts_gemini_model", GeminiTtsModels.FLASH_LITE)
    var ttsGeminiVoice: String
        get() = str("tts_gemini_voice", GeminiTtsVoices.DEFAULT)
        set(v) = prefs.edit().putString("tts_gemini_voice", v).apply()
    var ttsCloudVoice: String
        get() = str("tts_cloud_voice", GoogleCloudTtsVoices.DEFAULT)
        set(v) = prefs.edit().putString("tts_cloud_voice", v).apply()
    val ttsSpeechRate: Float
        get() = (prefs.getInt("tts_speech_rate_pct", 100).coerceIn(50, 200)) / 100f
    val ttsPitch: Float
        get() = (prefs.getInt("tts_pitch_pct", 100).coerceIn(50, 200)) / 100f
    val ttsMonthlyCharSoftCap: Long
        get() = str("tts_monthly_char_cap", "950000").toLongOrNull()?.coerceAtLeast(0L) ?: 950_000L
    val ttsCacheMaxMb: Long
        get() = str("tts_cache_max_mb", "50").toLongOrNull()?.coerceIn(10L, 500L) ?: 50L

    fun toTtsConfig(): TtsConfig = TtsConfig(
        enabled = true,
        autoSpeakOnOcr = autoTtsEnabled,
        backend = ttsBackend,
        localVoiceName = ttsLocalVoice,
        allowNetworkLocalVoices = ttsAllowNetworkLocalVoices,
        geminiModel = ttsGeminiModel,
        geminiVoice = ttsGeminiVoice,
        cloudVoice = ttsCloudVoice,
        cloudAudioEncoding = CloudAudioEncoding.OGG_OPUS,
        speechRate = ttsSpeechRate,
        pitch = ttsPitch,
        autoFallbackToLocal = true,
        monthlyCharSoftCap = ttsMonthlyCharSoftCap,
    )

    // Google Helium AI ("Explain with Google Helium")
    val heliumModelPresetId get() = str("helium_model_preset", HeliumModelPreset.GEMINI_HELIUM.modelId)
    val heliumCustomModelId get() = prefs.getString("helium_custom_model_id", "").orEmpty().trim()
    val heliumThinkingLevel: ThinkingLevel
        get() = ThinkingLevel.fromWireValue(str("helium_thinking_level", ThinkingLevel.LOW.wireValue))
    var heliumSendCropImage: Boolean
        get() = bool("helium_send_crop_image", false)
        set(v) = prefs.edit().putBoolean("helium_send_crop_image", v).apply()
    val heliumTargetLanguage get() = str("helium_target_language", HeliumConfig.DEFAULT_TARGET_LANGUAGE)

    // Full screenshot capture & compression quality (5% to 90%)
    var captureFullScreenshot: Boolean
        get() = bool("capture_full_screenshot", true)
        set(v) = prefs.edit().putBoolean("capture_full_screenshot", v).apply()

    var screenshotQuality: Int
        get() = prefs.getInt("screenshot_quality", 30).coerceIn(5, 90)
        set(v) = prefs.edit().putInt("screenshot_quality", v.coerceIn(5, 90)).apply()

    var screenshotRetentionDays: Int
        get() = prefs.getString("screenshot_retention_days", "7")?.toIntOrNull() ?: 7
        set(v) = prefs.edit().putString("screenshot_retention_days", v.toString()).apply()

    fun toHeliumConfig(): HeliumConfig {
        val preset = HeliumModelPreset.fromModelId(heliumModelPresetId) ?: HeliumModelPreset.GEMINI_HELIUM
        return HeliumConfig(
            modelPreset = preset,
            customModelId = heliumCustomModelId,
            thinkingLevel = heliumThinkingLevel,
            targetLanguage = heliumTargetLanguage,
            attachOcrCropImage = heliumSendCropImage,
            includePreviousLines = true,
        )
    }

    // Parsing / SRS
    override val parserBackend get() = str("parser_backend", "offline")
    /** "sudachi" (default: bundled zero-copy GSD1 compact dictionary, or full downloaded dict) or "builtin" (DP matcher). */
    val offlineTokenizer get() = str("offline_tokenizer", "sudachi")
    val definitionLanguage get() = str("definition_language", "en")
    override val jitenUrl get() = str("jiten_api_url", "https://api.jiten.moe/api")
    override val jitenKey get() = prefs.getString("jiten_api_key", "").orEmpty().trim()
    override val jitenStudyDeck get() = prefs.getString("jiten_study_deck", "").orEmpty().trim()
    override val jpdbKey get() = prefs.getString("jpdb_api_key", "").orEmpty().trim()
    override val jpdbMiningDeck get() = prefs.getString("jpdb_mining_deck", "").orEmpty().trim()
    override val syncTarget get() = str("sync_target", "auto")
    override val youngThresholdDays get() = str("young_threshold", "21").toIntOrNull() ?: 21
    override val ankiTarget get() = str("anki_target", "none")
    override val ankiConnectUrl get() = str("anki_connect_url", "http://10.0.2.2:8765")
    override val ankiDeck get() = str("anki_deck", "Mining")
    override val ankiModel get() = str("anki_model", "Basic")

    // Review (local FSRS)
    override val srsMode get() = str("srs_mode", "auto")
    override val fsrsVersion get() = str("fsrs_version", "FSRS-7")
    override val desiredRetention get() = str("desired_retention", "0.90").toDoubleOrNull()?.coerceIn(0.80, 0.95) ?: 0.90
    // Updates
    var includePrereleases: Boolean
        get() = bool("include_prereleases", true)
        set(v) = prefs.edit().putBoolean("include_prereleases", v).apply()

    var onboarded: Boolean
        get() = bool("onboarded", false)
        set(v) = prefs.edit().putBoolean("onboarded", v).apply()
}
