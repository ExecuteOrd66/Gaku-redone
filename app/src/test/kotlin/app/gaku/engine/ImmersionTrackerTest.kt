package app.gaku.engine

import app.gaku.model.ParsedWord
import app.gaku.model.Sense
import app.gaku.model.WordStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ImmersionTrackerTest {

    private fun word(surface: String, lemma: String = surface, reading: String = "", status: WordStatus = WordStatus.UNKNOWN) =
        ParsedWord(
            surface = surface,
            start = 0,
            end = surface.length,
            lemma = lemma,
            reading = reading,
            senses = listOf(Sense(listOf("n"), listOf("meaning"))),
            status = status,
        )

    @Test
    fun fiveStateCycleAndSeenCountSmartNudge() {
        assertEquals(ImmersionState.KNOWN, ImmersionState.UNKNOWN.nextCycle())
        assertEquals(ImmersionState.TRACKED, ImmersionState.KNOWN.nextCycle())
        assertEquals(ImmersionState.IGNORED, ImmersionState.TRACKED.nextCycle())
        assertEquals(ImmersionState.UNKNOWN, ImmersionState.IGNORED.nextCycle())
        assertEquals(ImmersionState.KNOWN, ImmersionState.LEARNING.nextCycle())

        assertEquals(WordStatus.DISMISSED, ImmersionState.IGNORED.toWordStatus())
        assertEquals(WordStatus.LEARNING, ImmersionState.LEARNING.toWordStatus())
        assertEquals(WordStatus.KNOWN, ImmersionState.KNOWN.toWordStatus())

        val seenTwice = WordImmersionMeta("食べる", "たべる", ImmersionState.UNKNOWN, seenCount = 2, inAnki = false, updatedAtMs = 1L)
        assertFalse(seenTwice.shouldNudgeMine)
        val seenThrice = seenTwice.copy(seenCount = 3)
        assertTrue(seenThrice.shouldNudgeMine)
        val alreadyInAnki = seenThrice.copy(inAnki = true)
        assertFalse(alreadyInAnki.shouldNudgeMine)
        val alreadyKnown = seenThrice.copy(state = ImmersionState.KNOWN)
        assertFalse(alreadyKnown.shouldNudgeMine)
    }

    @Test
    fun oneTargetRadarComprehensionAndFiveStarFrequency() {
        val stateMap = mapOf(
            "今日" to ImmersionState.KNOWN,
            "図書館" to ImmersionState.KNOWN,
            "行く" to ImmersionState.KNOWN,
            "珍しい" to ImmersionState.UNKNOWN,
        )
        val words = listOf(
            word("今日", "今日", "きょう"),
            word("図書館", "図書館", "としょかん"),
            word("珍しい", "珍しい", "めずらしい"),
            word("行く", "行く", "いく"),
        )
        val snap = ImmersionTracker.analyzeWords(words) { w -> stateMap[w.lemma] ?: ImmersionState.UNKNOWN }
        assertEquals(4, snap.totalLookupable)
        assertEquals(3, snap.knownOrIgnoredCount)
        assertEquals(1, snap.unknownCount)
        assertEquals(75, snap.comprehensionPct)
        assertTrue(snap.isOneTarget)
        assertEquals("珍しい", snap.oneTargetWord?.lemma)

        // 5-star frequency badges
        assertEquals("★★★★★", FrequencyStars.fromRank(800)?.glyph)
        assertEquals("★★★★", FrequencyStars.fromRank(3200)?.glyph)
        assertEquals("★★★", FrequencyStars.fromRank(9500)?.glyph)
        assertEquals("★★", FrequencyStars.fromRank(22000)?.glyph)
        assertEquals("★", FrequencyStars.fromRank(45000)?.glyph)
        assertNull(FrequencyStars.fromRank(null))
        assertNull(FrequencyStars.fromRank(0))
    }

    @Test
    fun richAnkiHtmlHeadwordExtractionAndCsvEscaping() {
        val w = word("桜", "桜", "さくら").copy(pitchAccents = listOf(0))
        val (front, back) = ImmersionTracker.formatRichAnkiHtml(
            word = w,
            sentence = "桜が咲いた。",
            freqStars = FrequencyStars.fromRank(1200),
            cropImageFile = File("gaku_crop.jpg"),
            audioFile = File("gaku_audio.ogg"),
        )
        assertTrue("Front includes Heiban indigo color", front.contains("#3949AB"))
        assertTrue("Front includes 5-star badge", front.contains("★★★★★"))
        assertTrue("Back bolds surface word", back.contains("<b>桜</b>"))
        assertTrue("Back attaches image tag", back.contains("gaku_crop.jpg"))
        assertTrue("Back attaches sound tag", back.contains("[sound:gaku_audio.ogg]"))

        assertEquals("食べる", ImmersionTracker.extractJapaneseHeadword("<b>食べる</b>[たべる]\u001fback"))
        assertNull(ImmersionTracker.extractJapaneseHeadword("English only\u001fback"))

        val escaped = ImmersionTracker.csvEscape("a, \"b\"")
        val parsed = ImmersionTracker.parseCsvLine("桜,さくら,KNOWN,4,1,$escaped")
        assertEquals(6, parsed.size)
        assertEquals("桜", parsed[0])
        assertEquals("a, \"b\"", parsed[5])
    }
}
