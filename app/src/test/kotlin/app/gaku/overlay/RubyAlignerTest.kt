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

    @Test
    fun pitchAccentCategories_assignCorrectPatternsAndColors() {
        // Atamadaka (accent 1) -> Red
        val atamadaka = RubyAligner.align("命", "命", "いのち", pitchAccents = listOf(1), dark = true)
        assertEquals(1, atamadaka.size)
        assertEquals(app.gaku.cards.Hatsuon.Pattern.ATAMADAKA, atamadaka[0].pitchPattern)
        assertEquals(RubyAligner.pitchColor(app.gaku.cards.Hatsuon.Pattern.ATAMADAKA, dark = true), atamadaka[0].pitchColor)

        // Nakadaka (accent 2 on 3-mora word) -> Orange
        val nakadaka = RubyAligner.align("心", "心", "こころ", pitchAccents = listOf(2), dark = true)
        assertEquals(1, nakadaka.size)
        assertEquals(app.gaku.cards.Hatsuon.Pattern.NAKADAKA, nakadaka[0].pitchPattern)
        assertEquals(RubyAligner.pitchColor(app.gaku.cards.Hatsuon.Pattern.NAKADAKA, dark = true), nakadaka[0].pitchColor)

        // Odaka (accent 2 on 2-mora word) -> Green
        val odaka = RubyAligner.align("花", "花", "はな", pitchAccents = listOf(2), dark = true)
        assertEquals(1, odaka.size)
        assertEquals(app.gaku.cards.Hatsuon.Pattern.ODAKA, odaka[0].pitchPattern)
        assertEquals(RubyAligner.pitchColor(app.gaku.cards.Hatsuon.Pattern.ODAKA, dark = true), odaka[0].pitchColor)

        // Heiban (accent 0) -> Blue
        val heiban = RubyAligner.align("桜", "桜", "さくら", pitchAccents = listOf(0), dark = true)
        assertEquals(1, heiban.size)
        assertEquals(app.gaku.cards.Hatsuon.Pattern.HEIBAN, heiban[0].pitchPattern)
        assertEquals(RubyAligner.pitchColor(app.gaku.cards.Hatsuon.Pattern.HEIBAN, dark = true), heiban[0].pitchColor)
    }

    @Test
    fun multiLineSpacingConstraints_preservesFullPillHeightAndSuppressesInactiveLines() {
        val target = android.graphics.RectF(100f, 120f, 140f, 150f).apply {
            left = 100f; top = 120f; right = 140f; bottom = 150f
        }
        // Line above ends at Y=115, available gap is 120 - 115 = 5px (tight VN spacing!)
        val tightConstraint = SpacingConstraint(
            hasLineAbove = true,
            lineAboveBottom = 115f,
            isActiveLine = false,
            isDense = true,
        )
        // When badge needs 16px height, clearance of 5px is insufficient -> non-active line is suppressed
        org.junit.Assert.assertFalse(
            RubyAligner.shouldRenderRuby(
                targetRect = target,
                vertical = false,
                constraint = tightConstraint,
                estimatedPillHeight = 16f,
                estimatedPillWidth = 30f,
                minClearance = 2f,
            )
        )

        // When focused on active line, ruby is allowed and preserves FULL pill height (never squashed!)
        val activeConstraint = tightConstraint.copy(isActiveLine = true)
        org.junit.Assert.assertTrue(
            RubyAligner.shouldRenderRuby(
                targetRect = target,
                vertical = false,
                constraint = activeConstraint,
                estimatedPillHeight = 16f,
                estimatedPillWidth = 30f,
                minClearance = 2f,
            )
        )

        val (clampedTop, clampedBottom) = RubyAligner.clampHorizontalRubyTop(
            targetTop = target.top,
            pillH = 16f,
            constraint = activeConstraint,
            minMargin = 1.5f,
        )
        assertEquals("Bottom must sit cleanly above active target kanji", 118.5f, clampedBottom, 0.001f)
        assertEquals("Pill height must never collapse below pillH (16px)", 16f, clampedBottom - clampedTop, 0.001f)
        assertEquals("Full-height top sits at bottom - pillH", 102.5f, clampedTop, 0.001f)
        assertTrue("Tight VN pill must be detected as overlapping line above", clampedTop < activeConstraint.lineAboveBottom + 1.5f)

        // Inverted space protection: when lineAboveBottom is lower than target.top, never invert or squash
        val invertedConstraint = SpacingConstraint(hasLineAbove = true, lineAboveBottom = 200f, isActiveLine = true)
        val (safeT, safeB) = RubyAligner.clampHorizontalRubyTop(
            targetTop = target.top,
            pillH = 16f,
            constraint = invertedConstraint,
            minMargin = 1.5f,
        )
        assertEquals("Inverted constraint must still preserve full pillH", 16f, safeB - safeT, 0.001f)
        assertTrue("Top ($safeT) must be <= bottom - minMargin (${safeB - 1.5f})", safeT <= safeB - 1.5f)
    }

    @Test
    fun tightVnMultiLine_andTopCanvasEdge_neverCollapseOrClipHorizontalPill() {
        // Dense VN 2-line textbox: Line 1 bottom = 70px, Line 2 top = 76px (6px gap), pillH = 22px
        val denseVn = SpacingConstraint(hasLineAbove = true, lineAboveBottom = 70f, isActiveLine = true, isDense = true)
        val (top, bottom) = RubyAligner.clampHorizontalRubyTop(
            targetTop = 76f,
            pillH = 22f,
            constraint = denseVn,
            minMargin = 3.6f,
            minTop = 3f,
        )
        assertEquals(72.4f, bottom, 0.001f)
        assertEquals(50.4f, top, 0.001f)
        assertEquals("Dense VN pill must keep full 22px height", 22f, bottom - top, 0.001f)
        assertTrue("Pill stays inside canvas top edge", top >= 3f)

        // Generous gap: Line 1 bottom = 40px, Line 2 top = 90px, pillH = 22px -> no overlap with Line 1
        val spacious = SpacingConstraint(hasLineAbove = true, lineAboveBottom = 40f, isActiveLine = true, isDense = true)
        val (sTop, sBottom) = RubyAligner.clampHorizontalRubyTop(
            targetTop = 90f,
            pillH = 22f,
            constraint = spacious,
            minMargin = 3.6f,
            minTop = 3f,
        )
        assertEquals(22f, sBottom - sTop, 0.001f)
        assertTrue("Spacious gap pill must clear line above", sTop >= 40f + 3.6f)

        // Top canvas edge guard when no line is above (Line 1 close to y = 0)
        val noLineAbove = SpacingConstraint(hasLineAbove = false, isActiveLine = true, isDense = false)
        val (edgeTop, edgeBottom) = RubyAligner.clampHorizontalRubyTop(
            targetTop = 10f,
            pillH = 18f,
            constraint = noLineAbove,
            minMargin = 3.6f,
            minTop = 3f,
        )
        assertEquals("Top-edge clamped pill must not clip above minTop", 3f, edgeTop, 0.001f)
        assertEquals("Top-edge clamped pill must preserve full 18px height", 18f, edgeBottom - edgeTop, 0.001f)
    }

    @Test
    fun verticalTategakiTightColumns_andRightCanvasEdge_neverCollapseOrClipPill() {
        // Tight vertical columns: active column right = 170px, adjacent column left = 176px (6px gap), pillW = 20px
        val tightCol = SpacingConstraint(hasLineRight = true, lineRightLeft = 176f, isActiveLine = true, isDense = true)
        val (left, right) = RubyAligner.clampVerticalRubyLeft(
            targetRight = 170f,
            pillW = 20f,
            constraint = tightCol,
            minMargin = 3.6f,
            maxRight = 260f,
        )
        assertEquals("Left must sit cleanly to the right of active kanji", 173.6f, left, 0.001f)
        assertEquals("Vertical pill width must never collapse below pillW", 20f, right - left, 0.001f)
        assertTrue("Tight column pill must be detected as overlapping adjacent column", right > tightCol.lineRightLeft - 3.6f)

        // Inverted vertical constraint: lineRightLeft < targetRight
        val invertedCol = SpacingConstraint(hasLineRight = true, lineRightLeft = 50f, isActiveLine = true)
        val (invL, invR) = RubyAligner.clampVerticalRubyLeft(
            targetRight = 170f,
            pillW = 20f,
            constraint = invertedCol,
            minMargin = 3.6f,
        )
        assertEquals(20f, invR - invL, 0.001f)
        assertTrue(invR >= invL + 3.6f)

        // Right canvas edge guard when no column is to the right
        val noRightCol = SpacingConstraint(hasLineRight = false, isActiveLine = true)
        val (edgeL, edgeR) = RubyAligner.clampVerticalRubyLeft(
            targetRight = 210f,
            pillW = 18f,
            constraint = noRightCol,
            minMargin = 3.6f,
            maxRight = 217f,
        )
        assertEquals("Right-edge clamped pill must stay inside maxRight", 217f, edgeR, 0.001f)
        assertEquals("Right-edge clamped pill must preserve full 18px width", 18f, edgeR - edgeL, 0.001f)
    }

    @Test
    fun resolveCompactTextSize_compactsOnlyWhenReadableFloorFitsOtherwisePreservesFullSize() {
        // Linear font model: pillThickness = textSize * 1.2 + padTotal (padTotal = 4px)
        val padTotal = 4f
        val measure: (Float) -> Float = { sz -> sz * 1.2f + padTotal }
        val baseSize = 30f // basePill = 40px, floor = max(19.5, 21.6) = 21.6 -> minPill = 29.92px
        val minReadable = 19.5f // e.g. 6.5dp @ 3x

        // 1. Plenty of room (50px >= 40px) -> keeps full baseSize
        assertEquals(
            baseSize,
            RubyAligner.resolveCompactTextSize(baseSize, measure(baseSize), padTotal, 50f, minReadable, measurePillThickness = measure),
            0.001f,
        )

        // 2. Moderately tight gap (34px: between minPill 29.92 and basePill 40) -> compacts smoothly to fit <= 34px
        val compacted = RubyAligner.resolveCompactTextSize(
            baseTextSize = baseSize,
            basePillThickness = measure(baseSize),
            padTotal = padTotal,
            availableSpace = 34f,
            minReadableTextSize = minReadable,
            keepCompactedIfStillOverflowing = false,
            measurePillThickness = measure,
        )
        assertTrue("Compacted size ($compacted) must be smaller than base ($baseSize)", compacted < baseSize)
        assertTrue("Compacted size ($compacted) must respect 0.72 floor (21.6)", compacted >= 21.6f - 0.01f)
        assertTrue("Compacted pill (${measure(compacted)}) must fit inside 34px gap", measure(compacted) <= 34f + 0.01f)

        // 3. Dense VN gap (6px < minPill 29.92px) with adjacent line -> restores full baseSize (no unreadable shrink!)
        val denseChoice = RubyAligner.resolveCompactTextSize(
            baseTextSize = baseSize,
            basePillThickness = measure(baseSize),
            padTotal = padTotal,
            availableSpace = 6f,
            minReadableTextSize = minReadable,
            keepCompactedIfStillOverflowing = false,
            measurePillThickness = measure,
        )
        assertEquals("Dense VN gap must keep full baseSize for solid masking pill", baseSize, denseChoice, 0.001f)

        // 4. Canvas edge with tiny space (6px) and keepCompactedIfStillOverflowing=true -> uses readable floor
        val edgeChoice = RubyAligner.resolveCompactTextSize(
            baseTextSize = baseSize,
            basePillThickness = measure(baseSize),
            padTotal = padTotal,
            availableSpace = 6f,
            minReadableTextSize = minReadable,
            keepCompactedIfStillOverflowing = true,
            measurePillThickness = measure,
        )
        assertEquals("Canvas edge fallback should use compact floor (21.6)", 21.6f, edgeChoice, 0.01f)

        // 5. Base text size already smaller than minReadableTextSize -> never grows!
        val alreadySmall = 16.5f // 5.5dp @ 3x < 6.5dp @ 3x
        val smallChoice = RubyAligner.resolveCompactTextSize(
            baseTextSize = alreadySmall,
            basePillThickness = measure(alreadySmall),
            padTotal = padTotal,
            availableSpace = 10f,
            minReadableTextSize = minReadable,
            keepCompactedIfStillOverflowing = true,
            measurePillThickness = measure,
        )
        assertEquals("Compaction must never enlarge already-small text", alreadySmall, smallChoice, 0.001f)
    }
}
