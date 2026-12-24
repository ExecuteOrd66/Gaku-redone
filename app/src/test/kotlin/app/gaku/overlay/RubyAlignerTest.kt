package app.gaku.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RubyAlignerTest {

    @Test
    fun conjugatedVerbsAndAdjectives_alignStrictlyToKanjiStem() {
        assertEquals(
            listOf(RubySegment(0, 1, "み")),
            RubyAligner.align("見つめていた", "見つめる", "みつめる"),
        )
        assertEquals(
            listOf(RubySegment(0, 1, "た")),
            RubyAligner.align("食べられなかった", "食べる", "たべる"),
        )
        assertEquals(
            listOf(RubySegment(0, 1, "い")),
            RubyAligner.align("行ってしまった", "行く", "いく"),
        )
        assertEquals(
            listOf(RubySegment(0, 1, "しず")),
            RubyAligner.align("静かに", "静か", "しずか"),
        )
        assertEquals(
            listOf(RubySegment(0, 1, "しず")),
            RubyAligner.align("静かだった", "静か", "しずか"),
        )
        assertEquals(
            listOf(RubySegment(0, 2, "みあ")),
            RubyAligner.align("見上げた", "見上げる", "みあげる"),
        )
        assertEquals(
            listOf(RubySegment(0, 1, "と"), RubySegment(2, 3, "もど")),
            RubyAligner.align("取り戻した", "取り戻す", "とりもどす"),
        )
        assertEquals(
            listOf(RubySegment(0, 1, "うつく")),
            RubyAligner.align("美しかった", "美しい", "うつくしい"),
        )
    }

    @Test
    fun mixedMultiKanjiRuns_anchorCleanlyOnInnerAndOuterKana() {
        assertEquals(
            listOf(RubySegment(0, 1, "た"), RubySegment(2, 3, "もの")),
            RubyAligner.align("食べ物", "食べ物", "たべもの"),
        )
        assertEquals(
            listOf(RubySegment(0, 1, "と"), RubySegment(2, 3, "もど")),
            RubyAligner.align("取り戻す", "取り戻す", "とりもどす"),
        )
        assertEquals(
            listOf(RubySegment(1, 2, "かあ")),
            RubyAligner.align("お母さん", "お母さん", "おかあさん"),
        )
        assertEquals(
            listOf(RubySegment(0, 1, "し"), RubySegment(2, 3, "き")),
            RubyAligner.align("締め切り", "締め切り", "しめきり"),
        )
        assertEquals(
            listOf(RubySegment(0, 1, "もう"), RubySegment(2, 3, "こ")),
            RubyAligner.align("申し込み", "申し込み", "もうしこみ"),
        )
        assertEquals(
            listOf(RubySegment(0, 1, "い"), RubySegment(2, 3, "あ")),
            RubyAligner.align("言い合い", "言い合い", "いいあい"),
        )
        assertEquals(
            listOf(RubySegment(0, 1, "き"), RubySegment(2, 3, "き")),
            RubyAligner.align("聞き切る", "聞き切る", "きききる"),
        )
    }

    @Test
    fun pureKanjiCompoundsAndJukujikun_coverEntireKanjiRun() {
        assertEquals(
            listOf(RubySegment(0, 3, "としょかん")),
            RubyAligner.align("図書館", "図書館", "としょかん"),
        )
        assertEquals(
            listOf(RubySegment(0, 2, "きょう")),
            RubyAligner.align("今日", "今日", "きょう"),
        )
        assertEquals(
            listOf(RubySegment(0, 2, "おとな")),
            RubyAligner.align("大人", "大人", "おとな"),
        )
        assertEquals(
            listOf(RubySegment(0, 2, "かのじょ")),
            RubyAligner.align("彼女", "彼女", "かのじょ"),
        )
    }

    @Test
    fun iterationAndCounterMarkersInsideKanjiRuns_stayGrouped() {
        assertEquals(
            listOf(RubySegment(0, 2, "ひとびと")),
            RubyAligner.align("人々", "人々", "ひとびと"),
        )
        assertEquals(
            listOf(RubySegment(0, 3, "いっかげつ")),
            RubyAligner.align("一ヶ月", "一ヶ月", "いっかげつ"),
        )
        assertEquals(
            listOf(RubySegment(0, 3, "さんかげつ")),
            RubyAligner.align("三ヵ月", "三ヵ月", "さんかげつ"),
        )
        assertEquals(
            listOf(RubySegment(0, 3, "せきがはら")),
            RubyAligner.align("関ヶ原", "関ヶ原", "せきがはら"),
        )
    }

    @Test
    fun katakanaNormalizationAndSurfaceReadings_workSeamlessly() {
        assertEquals(
            listOf(RubySegment(2, 3, "ばこ")),
            RubyAligner.align("ゴミ箱", "ゴミ箱", "ごみばこ"),
        )
        assertEquals(
            listOf(RubySegment(0, 1, "かん")),
            RubyAligner.align("缶ビール", "缶ビール", "かんびーる"),
        )
        assertEquals(
            listOf(RubySegment(0, 1, "シズ")),
            RubyAligner.align("静か", "静か", "シズカ"),
        )
        // Parser outputs conjugated surface reading directly (e.g. MeCab/Sudachi)
        assertEquals(
            listOf(RubySegment(0, 1, "み")),
            RubyAligner.align("見つめていた", "見つめる", "みつめていた"),
        )
        assertEquals(
            listOf(RubySegment(0, 1, "しず")),
            RubyAligner.align("静かに", "静か", "しずかに"),
        )
    }

    @Test
    fun orthographicVariantLemma_stillAlignsToSurfaceKanji() {
        // JMdict primary kanji spelling 見詰める paired with surface 見つめていた
        assertEquals(
            listOf(RubySegment(0, 1, "み")),
            RubyAligner.align("見つめていた", "見詰める", "みつめる"),
        )
    }

    @Test
    fun fallbackSafety_neverExtendsOverTrailingOrLeadingKana() {
        // Unanchorable foreign prefix + kanji + trailing kana
        val segs = RubyAligner.align("X線検査の", "", "エックスせんけんさ")
        assertEquals(1, segs.size)
        assertEquals(1, segs[0].startCharIdx)
        assertEquals(4, segs[0].endCharIdxExclusive) // strictly 線検査, never trailing の

        // Irregular mismatch where lemma cannot match reading
        val irregular = RubyAligner.align("お食事だった", "別語", "しょくじ")
        assertEquals(1, irregular.size)
        assertEquals(1, irregular[0].startCharIdx)
        assertEquals(3, irregular[0].endCharIdxExclusive) // strictly 食事, never お or だった
        assertEquals("しょくじ", irregular[0].ruby)
    }

    @Test
    fun kanaOnlyOrEmptyInputs_returnEmptyList() {
        assertTrue(RubyAligner.align("ひらがな", "ひらがな", "ひらがな").isEmpty())
        assertTrue(RubyAligner.align("カタカナ", "カタカナ", "かたかな").isEmpty())
        assertTrue(RubyAligner.align("静か", "静か", "").isEmpty())
        assertTrue(RubyAligner.align("", "", "しずか").isEmpty())
    }
}
