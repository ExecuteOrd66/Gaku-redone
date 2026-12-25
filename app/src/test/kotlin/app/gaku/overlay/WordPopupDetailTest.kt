package app.gaku.overlay

import app.gaku.cards.Hatsuon
import app.gaku.cards.KanjiEtymology
import app.gaku.model.ParsedWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WordPopupDetailTest {

    @Test
    fun testPopupScaleCalculationAndClamping() {
        fun computeScale(pct: Int): Float = pct.coerceIn(70, 150) / 100f

        assertEquals(1.0f, computeScale(100), 0.001f)
        assertEquals(0.7f, computeScale(70), 0.001f)
        assertEquals(1.3f, computeScale(130), 0.001f)
        // Clamping checks
        assertEquals(0.7f, computeScale(50), 0.001f)
        assertEquals(1.5f, computeScale(200), 0.001f)
    }

    @Test
    fun testKanjiEtymologyAndRadicals() {
        // Radical lookup for fundamental radicals
        val radSee = KanjiEtymology.findRadical("見")
        assertNotNull(radSee)
        assertEquals(147, radSee!!.number)
        assertEquals("見", radSee.glyph)
        assertEquals("みる", radSee.jaName)
        assertEquals("See / Look", radSee.enMeaning)

        val radWater = KanjiEtymology.findRadical("水")
        assertNotNull(radWater)
        assertEquals(85, radWater!!.number)

        val radSanZui = KanjiEtymology.findRadical("海")
        assertNotNull(radSanZui)
        assertEquals(85, radSanZui!!.number)

        // Curated etymology
        val etymSee = KanjiEtymology.getEtymology("見")
        assertTrue(etymSee.category.contains("象形") || etymSee.category.contains("Pictograph"))
        assertTrue(etymSee.components.contains("目"))

        val etymWord = KanjiEtymology.getEtymology("語")
        assertTrue(etymWord.category.contains("形声") || etymWord.category.contains("Phono-semantic"))
        assertTrue(etymWord.components.contains("言"))

        val etymCat = KanjiEtymology.getEtymology("猫")
        assertTrue(etymCat.explanation.contains("mew") || etymCat.components.contains("犭"))

        val etymEat = KanjiEtymology.getEtymology("食")
        assertTrue(etymEat.category.contains("会意") || etymEat.category.contains("Compound ideograph"))

        val etymRest = KanjiEtymology.getEtymology("休")
        assertTrue(etymRest.category.contains("会意"))
        assertTrue(etymRest.components.contains("木"))

        // Automatic fallback for uncurated kanji with component detection
        val etymMisc = KanjiEtymology.getEtymology("清", listOf("pure", "clean"))
        assertTrue(etymMisc.category.contains("形声"))
        assertEquals(85, etymMisc.radical?.number)
        assertEquals("水 / 氵", etymMisc.radical?.let { "${it.glyph} / ${it.variants.firstOrNull() ?: it.glyph}" })

        // Radicals table complete coverage check
        assertEquals(214, KanjiEtymology.RADICALS.size)
        assertEquals("一", KanjiEtymology.RADICALS[1]?.glyph)
        assertEquals("龠", KanjiEtymology.RADICALS[214]?.glyph)
    }

    @Test
    fun testPitchAccentHatsuonPatterns() {
        assertEquals(Hatsuon.Pattern.HEIBAN, Hatsuon.info("さくら", 0).pattern)
        assertEquals(Hatsuon.Pattern.ATAMADAKA, Hatsuon.info("いのち", 1).pattern)
        assertEquals(Hatsuon.Pattern.NAKADAKA, Hatsuon.info("こころ", 2).pattern)
        assertEquals(Hatsuon.Pattern.ODAKA, Hatsuon.info("はな", 2).pattern)
    }

    @Test
    fun testWordVsSentenceTtsTargetSelection() {
        val word = ParsedWord(
            surface = "食べた",
            start = 5,
            end = 8,
            lemma = "食べる",
            reading = "たべる",
        )
        val sentence = "昨日りんごを食べた。"

        // Popup audio button (speakSentence = false) speaks ONLY the specific word
        assertEquals("たべる", resolveWordSpeakText(word, sentence, speakSentence = false))

        // Reading -> lemma -> surface fallback chain for word-only TTS
        val noReading = word.copy(reading = "")
        assertEquals("食べる", resolveWordSpeakText(noReading, sentence, speakSentence = false))
        val surfaceOnly = word.copy(reading = "  ", lemma = "")
        assertEquals("食べた", resolveWordSpeakText(surfaceOnly, sentence, speakSentence = false))

        // Top speak button (speakSentence = true) speaks the sentence, falling back to word only if blank
        assertEquals(sentence, resolveWordSpeakText(word, "  $sentence  ", speakSentence = true))
        assertEquals("たべる", resolveWordSpeakText(word, "   ", speakSentence = true))
        assertEquals("たべる", resolveWordSpeakText(word, null, speakSentence = true))
    }
}
