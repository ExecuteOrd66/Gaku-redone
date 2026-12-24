package app.gaku.ui

import app.gaku.FuriganaMode
import app.gaku.RescanSensitivity
import app.gaku.cards.Hatsuon
import app.gaku.ocr.OcrModelTierId
import io.gaku.ai.HeliumConfig
import io.gaku.ai.HeliumModelPreset
import io.gaku.ai.ThinkingLevel
import io.gaku.tts.TtsBackend
import io.gaku.tts.TtsConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayAndUiWiringTest {

    @Test
    fun preferenceEnumsAndModelConfigsMatchSpec() {
        assertEquals(RescanSensitivity.BALANCED, RescanSensitivity.fromPref(null))
        assertEquals(6, RescanSensitivity.BALANCED.deadband)
        assertEquals(4, RescanSensitivity.SENSITIVE.deadband)
        assertEquals(10, RescanSensitivity.STRICT.deadband)

        assertEquals(FuriganaMode.OFF, FuriganaMode.fromPref("off"))
        assertEquals(FuriganaMode.UNKNOWN_AND_LEARNING, FuriganaMode.fromPref("unknown_learning"))
        assertEquals(FuriganaMode.ALL, FuriganaMode.fromPref("all"))

        val defaultHelium = HeliumConfig()
        assertEquals("gemini-helium", defaultHelium.resolvedModelId())
        assertEquals(HeliumModelPreset.GEMINI_HELIUM, defaultHelium.modelPreset)
        assertEquals(ThinkingLevel.LOW, defaultHelium.thinkingLevel)
        assertEquals("custom-model-v9", defaultHelium.copy(customModelId = "custom-model-v9").resolvedModelId())

        val tts = TtsConfig(speechRate = 5.0f, pitch = 0.1f)
        assertEquals(TtsBackend.LOCAL, tts.backend)
        assertEquals(TtsConfig.MAX_RATE, tts.clampedSpeechRate(), 0.001f)
        assertEquals(TtsConfig.MIN_PITCH, tts.clampedPitch(), 0.001f)

        assertEquals(OcrModelTierId.BALANCED_FP16, OcrModelTierId.fromId("balanced_fp16"))
        assertEquals(OcrModelTierId.ULTRA_LITE, OcrModelTierId.fromId("ultra_lite"))
        assertEquals(OcrModelTierId.COMPACT_W8, OcrModelTierId.fromId("balanced"))
        assertEquals(OcrModelTierId.HIGH_ACCURACY, OcrModelTierId.fromId("high_accuracy"))
    }

    @Test
    fun hatsuonPitchCategoriesMatchMigakuColorScheme() {
        assertEquals(Hatsuon.Pattern.HEIBAN, Hatsuon.info("さくら", 0).pattern)
        assertEquals(Hatsuon.Pattern.ATAMADAKA, Hatsuon.info("いのち", 1).pattern)
        assertEquals(Hatsuon.Pattern.NAKADAKA, Hatsuon.info("こころ", 2).pattern)
        assertEquals(Hatsuon.Pattern.ODAKA, Hatsuon.info("はな", 2).pattern)
        assertTrue(Palette.INDIGO != Palette.VERMILION)
    }
}
