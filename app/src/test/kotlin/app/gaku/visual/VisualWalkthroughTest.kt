package app.gaku.visual

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import androidx.appcompat.app.AppCompatDelegate
import androidx.recyclerview.widget.RecyclerView
import app.gaku.FuriganaMode
import app.gaku.GakuApp
import app.gaku.RescanSensitivity
import app.gaku.cards.CardKit
import app.gaku.cards.KanjiVg
import app.gaku.cards.StrokeOrderView
import app.gaku.capture.RescanState
import app.gaku.capture.RescanTelemetrySnapshot
import app.gaku.engine.ComprehensionSnapshot
import app.gaku.engine.ImmersionState
import app.gaku.engine.SessionLogEntry
import app.gaku.fsrs.Rating
import app.gaku.model.CardContext
import app.gaku.model.DictDefinition
import app.gaku.model.Grade
import app.gaku.model.KanjiInfo
import app.gaku.model.MiningAction
import app.gaku.model.ParsedWord
import app.gaku.model.Sense
import app.gaku.model.WordStatus
import app.gaku.ocr.ActiveBackendTier
import app.gaku.ocr.CpuIsaFeatures
import app.gaku.ocr.CpuTopologySummary
import app.gaku.ocr.DeviceCapabilities
import app.gaku.ocr.GpuProbeInfo
import app.gaku.ocr.GpuVendor
import app.gaku.ocr.KirinGeneration
import app.gaku.ocr.OcrBackendTelemetry
import app.gaku.overlay.CaptureListener
import app.gaku.overlay.CaptureWindow
import app.gaku.overlay.CardCache
import app.gaku.overlay.CardInfo
import app.gaku.overlay.Freq
import app.gaku.overlay.HeliumMarkdownRenderer
import app.gaku.overlay.HeliumSheetView
import app.gaku.overlay.Overlay
import app.gaku.overlay.OverlayChar
import app.gaku.overlay.OverlayToolbar
import app.gaku.overlay.OverlayToolbarCallbacks
import app.gaku.overlay.OverlayWord
import app.gaku.overlay.PresetBar
import app.gaku.overlay.SessionLogDrawer
import app.gaku.overlay.WordActions
import app.gaku.overlay.WordDetailView
import app.gaku.ui.DiagnosticsActivity
import app.gaku.ui.DictionariesActivity
import app.gaku.ui.MainActivity
import app.gaku.ui.Palette
import app.gaku.ui.ReviewActivity
import app.gaku.ui.SettingsActivity
import app.gaku.ui.TutorialActivity
import io.gaku.ai.ExplainCacheKey
import io.gaku.ai.ThinkingLevel
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSettings
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream

/**
 * Tier A Continual Visual QA Harness for Gaku-redone.
 *
 * Inflates real Activities & Overlay Views at Pixel 6 phone resolution (412×915dp @ 420dpi ≈ 1081×2402)
 * using Robolectric Native Graphics (Skia) and writes crisp PNG snapshots for automated visual audit
 * and ffmpeg walkthrough video synthesis.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-420dpi")
class VisualWalkthroughTest {

    private companion object {
        val QA_SCREENSHOTS_DIR = File(
            "/home/antigravity/.gemini/jetski/brain/v1/default/jetski_remote_agents_3p_devbox/916331bc-a671-48df-8d1f-05efe9b626da/qa/screenshots",
        )
        const val SAMPLE_SENTENCE = "彼女は静かに窓の外を見つめていた。"
    }

    private lateinit var app: GakuApp

    @Before
    fun setUp() {
        QA_SCREENSHOTS_DIR.mkdirs()
        app = RuntimeEnvironment.getApplication() as GakuApp
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
        ShadowSettings.setCanDrawOverlays(true)
        app.settings.onboarded = true
        app.settings.autoRescanEnabled = true
        app.settings.autoRescanStaticMs = 100
        app.settings.autoTtsEnabled = true
        app.settings.prefs.edit()
            .putString("furigana_mode", FuriganaMode.UNKNOWN_AND_LEARNING.prefValue)
            .putBoolean("show_1t_glow", true)
            .putBoolean("underline_words", true)
            .putString("helium_thinking_level", ThinkingLevel.LOW.wireValue)
            .commit()
    }

    // -----------------------------------------------------------------------------------------
    // 01 & 02: MainActivity (Washi Light & Sumi Night Dark)
    // -----------------------------------------------------------------------------------------

    @Test
    fun capture01_dashboardLight() {
        seedDashboardData()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        settleUi(activity)
        saveActivity(activity, "01_dashboard_light.png")

        // Also capture scrolled lower half (SRS sync + nav grid) for walkthrough video
        val sv = findFirst(activity.window.decorView, ScrollView::class.java)
        if (sv != null) {
            sv.scrollTo(0, (sv.getChildAt(0).height - sv.height).coerceAtLeast(0))
            settleUi(activity, rounds = 2)
            saveActivity(activity, "01b_dashboard_light_nav.png")
        }
        controller.pause().stop().destroy()
    }

    @Test
    @Config(sdk = [35], qualifiers = "w412dp-h915dp-night-420dpi")
    fun capture02_dashboardDark() {
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
        seedDashboardData()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        settleUi(activity)
        saveActivity(activity, "02_dashboard_dark.png")
        controller.pause().stop().destroy()
    }

    // -----------------------------------------------------------------------------------------
    // 03: TutorialActivity (Sumi Ink Walkthrough)
    // -----------------------------------------------------------------------------------------

    @Test
    fun capture03_tutorial() {
        val controller = Robolectric.buildActivity(TutorialActivity::class.java).setup()
        val activity = controller.get()
        settleUi(activity)
        saveActivity(activity, "03_tutorial.png")

        // Advance to Step 4 (Google Helium) & Step 5 (1T Mining) for video frames
        val nextBtn = findViewByText(activity.window.decorView, "Next")
        if (nextBtn != null) {
            nextBtn.performClick()
            nextBtn.performClick()
            nextBtn.performClick()
            settleUi(activity, rounds = 2)
            saveActivity(activity, "03b_tutorial_step4_helium.png")
            nextBtn.performClick()
            settleUi(activity, rounds = 2)
            saveActivity(activity, "03c_tutorial_step5_mining.png")
        }
        controller.pause().stop().destroy()
    }

    // -----------------------------------------------------------------------------------------
    // 04: CaptureWindow + OverlayToolbar (Auto-Rescan, 5-State Underlines, 1T Glow, Furigana)
    // -----------------------------------------------------------------------------------------

    @Test
    fun capture04_overlayAutoRescan1T() {
        val ctx = Overlay.themed(app)
        val (sw, sh) = phoneSizePx(ctx)
        val bmp = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        val (boxRect, textOrigin) = drawVnSceneBackdrop(canvas, sw, sh)
        val captureWindow = buildPopulatedCaptureWindow(ctx, boxRect, textOrigin)
        val toolbar = buildPopulatedToolbar(ctx, boxRect)

        // Draw CaptureWindow at boxRect
        drawViewAt(canvas, captureWindow, boxRect.left, boxRect.top, boxRect.width(), boxRect.height())

        // Draw OverlayToolbar docked cleanly above CaptureWindow
        val toolbarView = getField<View>(toolbar, "scroll")
        toolbarView.measure(
            View.MeasureSpec.makeMeasureSpec(sw - dp(ctx, 16), View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(dp(ctx, 64), View.MeasureSpec.AT_MOST),
        )
        val tw = toolbarView.measuredWidth
        val th = toolbarView.measuredHeight
        val tx = ((sw - tw) / 2).coerceAtLeast(dp(ctx, 8))
        val ty = boxRect.top - th - dp(ctx, 42)
        drawViewAt(canvas, toolbarView, tx, ty, tw, th)

        saveBitmap(bmp, "04_overlay_auto_rescan_1t.png")
    }

    @Test
    fun capture04b_overlayFuriganaKanjiAlign() {
        val ctx = Overlay.themed(app)
        val (sw, sh) = phoneSizePx(ctx)
        val bmp = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        // Enable ALL furigana mode so every kanji run is rendered and visually verifiable
        app.settings.prefs.edit()
            .putString("furigana_mode", FuriganaMode.ALL.prefValue)
            .commit()

        // Sumi dark showcase backdrop
        val bgPaint = Paint().apply {
            shader = LinearGradient(
                0f, 0f, 0f, sh.toFloat(),
                intArrayOf(0xFF0E1424.toInt(), 0xFF19223A.toInt(), 0xFF121622.toInt()),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, sw.toFloat(), sh.toFloat(), bgPaint)

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFF8FAFC.toInt()
            textSize = sw * 0.044f
            typeface = Typeface.DEFAULT_BOLD
        }
        val subtitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF94A3B8.toInt()
            textSize = sw * 0.029f
        }
        val sectionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFE2E8F0.toInt()
            textSize = sw * 0.032f
            typeface = Typeface.DEFAULT_BOLD
        }
        val cardBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE6121622.toInt() }
        val cardStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
            color = 0x559FA8DA
        }

        canvas.drawText("Precision Kanji-Aligned Furigana QA", sw * 0.055f, sh * 0.048f, titlePaint)
        canvas.drawText("Per-kanji OCR boxes • Okurigana stripped • Tategaki right-side ruby", sw * 0.055f, sh * 0.072f, subtitlePaint)

        val marginH = (sw * 0.05f).toInt()
        val noopListener = object : CaptureListener {
            override fun onDoubleTap() {}
            override fun onWordTap(w: OverlayWord) {}
            override fun onCharLongPress(c: OverlayChar) {}
            override fun onEmptyTap() {}
            override fun onLongPressEmpty() {}
            override fun onBoxChanged(fromUser: Boolean) {}
            override fun onThreeFingerTap() {}
        }

        // ---- Section 1: Horizontal Yokogaki (okurigana, conjugations, multi-kanji, pure kanji) ----
        val hCardTop = (sh * 0.095f).toInt()
        val hCardBottom = (sh * 0.445f).toInt()
        val hCardRect = RectF(marginH.toFloat(), hCardTop.toFloat(), (sw - marginH).toFloat(), hCardBottom.toFloat())
        canvas.drawRoundRect(hCardRect, 28f, 28f, cardBg)
        canvas.drawRoundRect(hCardRect, 28f, 28f, cardStroke)
        canvas.drawText("Horizontal (Yokogaki) — Ruby Centered Strictly Above Kanji", hCardRect.left + 28f, hCardRect.top + 54f, sectionPaint)

        val hRoi = Rect(
            (hCardRect.left + 16f).toInt(),
            (hCardRect.top + 80f).toInt(),
            (hCardRect.right - 16f).toInt(),
            (hCardRect.bottom - 20f).toInt(),
        )
        val hTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFF8FAFC.toInt()
            textSize = sw * 0.050f
        }
        val hFm = hTextPaint.fontMetrics
        val hLine1 = "静かに見つめていた"
        val hLine2 = "食べ物と図書館のお母さん"
        val hLine1X = hRoi.left + 52f
        val hLine1BaseY = hRoi.top + hRoi.height() * 0.34f
        val hLine2X = hRoi.left + 52f
        val hLine2BaseY = hRoi.top + hRoi.height() * 0.76f
        canvas.drawText(hLine1, hLine1X, hLine1BaseY, hTextPaint)
        canvas.drawText(hLine2, hLine2X, hLine2BaseY, hTextPaint)

        fun hCharBoxes(line: String, lineX: Float, baseY: Float, start: Int, end: Int): List<RectF> {
            val localOx = lineX - hRoi.left
            val topY = (baseY - hRoi.top) + hFm.ascent
            val botY = (baseY - hRoi.top) + hFm.descent
            return (start until end).map { idx ->
                val x0 = localOx + hTextPaint.measureText(line, 0, idx)
                val x1 = localOx + hTextPaint.measureText(line, 0, idx + 1)
                RectF(x0, topY, x1, botY)
            }
        }

        fun unionOf(boxes: List<RectF>): RectF = RectF(boxes.first()).apply { boxes.drop(1).forEach { union(it) } }

        val hWords = listOf(
            // Line 1: 静かに (静→しず), 見つめていた (見→み)
            run {
                val cb = hCharBoxes(hLine1, hLine1X, hLine1BaseY, 0, 3)
                OverlayWord(
                    word = ParsedWord("静かに", 0, 3, "静か", "しずか", senses = listOf(Sense(listOf("adv"), listOf("quietly"))), status = WordStatus.LEARNING),
                    boxes = listOf(unionOf(cb)),
                    vertical = false,
                    immersionState = ImmersionState.LEARNING,
                    isOneTarget = false,
                    charBoxes = cb,
                )
            },
            run {
                val cb = hCharBoxes(hLine1, hLine1X, hLine1BaseY, 3, 9)
                OverlayWord(
                    word = ParsedWord("見つめていた", 3, 9, "見つめる", "みつめる", senses = listOf(Sense(listOf("v1"), listOf("to gaze at"))), status = WordStatus.UNKNOWN),
                    boxes = listOf(unionOf(cb)),
                    vertical = false,
                    immersionState = ImmersionState.UNKNOWN,
                    isOneTarget = true,
                    charBoxes = cb,
                )
            },
            // Line 2: 食べ物 (食→た, 物→もの), 図書館 (図書館→としょかん), お母さん (母→かあ)
            run {
                val cb = hCharBoxes(hLine2, hLine2X, hLine2BaseY, 0, 3)
                OverlayWord(
                    word = ParsedWord("食べ物", 0, 3, "食べ物", "たべもの", senses = listOf(Sense(listOf("n"), listOf("food"))), status = WordStatus.LEARNING),
                    boxes = listOf(unionOf(cb)),
                    vertical = false,
                    immersionState = ImmersionState.LEARNING,
                    isOneTarget = false,
                    charBoxes = cb,
                )
            },
            run {
                val cb = hCharBoxes(hLine2, hLine2X, hLine2BaseY, 4, 7)
                OverlayWord(
                    word = ParsedWord("図書館", 4, 7, "図書館", "としょかん", senses = listOf(Sense(listOf("n"), listOf("library"))), status = WordStatus.KNOWN),
                    boxes = listOf(unionOf(cb)),
                    vertical = false,
                    immersionState = ImmersionState.KNOWN,
                    isOneTarget = false,
                    charBoxes = cb,
                )
            },
            run {
                val cb = hCharBoxes(hLine2, hLine2X, hLine2BaseY, 8, 12)
                OverlayWord(
                    word = ParsedWord("お母さん", 8, 12, "お母さん", "おかあさん", senses = listOf(Sense(listOf("n"), listOf("mother"))), status = WordStatus.DUE),
                    boxes = listOf(unionOf(cb)),
                    vertical = false,
                    immersionState = ImmersionState.TRACKED,
                    isOneTarget = false,
                    charBoxes = cb,
                )
            },
        )
        val hWindow = CaptureWindow(ctx, app.settings, noopListener).apply { setContent(hWords, emptyList()) }
        drawViewAt(canvas, hWindow, hRoi.left, hRoi.top, hRoi.width(), hRoi.height())

        // ---- Section 2: Vertical Tategaki (right-side stacked ruby) ----
        val vCardTop = (sh * 0.470f).toInt()
        val vCardBottom = (sh * 0.960f).toInt()
        val vCardRect = RectF(marginH.toFloat(), vCardTop.toFloat(), (sw - marginH).toFloat(), vCardBottom.toFloat())
        canvas.drawRoundRect(vCardRect, 28f, 28f, cardBg)
        canvas.drawRoundRect(vCardRect, 28f, 28f, cardStroke)
        canvas.drawText("Vertical (Tategaki) — Right-Side Stacked Kanji Ruby", vCardRect.left + 28f, vCardRect.top + 54f, sectionPaint)

        val vRoi = Rect(
            (vCardRect.left + 16f).toInt(),
            (vCardRect.top + 80f).toInt(),
            (vCardRect.right - 16f).toInt(),
            (vCardRect.bottom - 20f).toInt(),
        )
        val vTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFF8FAFC.toInt()
            textSize = sw * 0.052f
            textAlign = Paint.Align.CENTER
        }
        val vFm = vTextPaint.fontMetrics
        val vMidOffset = (vFm.ascent + vFm.descent) / 2f
        val cellSize = sw * 0.066f

        fun drawVerticalColumn(colText: String, colCenterX: Float, colStartY: Float): List<RectF> {
            val localBoxes = ArrayList<RectF>(colText.length)
            for (i in colText.indices) {
                val cellTop = colStartY + i * cellSize
                val cellCy = cellTop + cellSize / 2f
                canvas.drawText(colText, i, i + 1, colCenterX, cellCy - vMidOffset, vTextPaint)
                localBoxes.add(
                    RectF(
                        colCenterX - cellSize * 0.48f - vRoi.left,
                        cellTop - vRoi.top,
                        colCenterX + cellSize * 0.48f - vRoi.left,
                        cellTop + cellSize - vRoi.top,
                    ),
                )
            }
            return localBoxes
        }

        // Right column (primary tategaki reading order): 彼女が静かに見上げた
        val col1Text = "彼女が静かに見上げた"
        val col1CenterX = vRoi.left + vRoi.width() * 0.68f
        val col1StartY = vRoi.top + 78f
        val col1Boxes = drawVerticalColumn(col1Text, col1CenterX, col1StartY)

        // Left column (second tategaki column): 図書館の食べ物
        val col2Text = "図書館の食べ物"
        val col2CenterX = vRoi.left + vRoi.width() * 0.28f
        val col2StartY = vRoi.top + 114f
        val col2Boxes = drawVerticalColumn(col2Text, col2CenterX, col2StartY)

        val vWords = listOf(
            // Column 1: 彼女 (かのじょ), 静かに (静→しず), 見上げた (見上→みあ, 1T)
            OverlayWord(
                word = ParsedWord("彼女", 0, 2, "彼女", "かのじょ", senses = listOf(Sense(listOf("pn"), listOf("she"))), status = WordStatus.KNOWN),
                boxes = listOf(unionOf(col1Boxes.subList(0, 2))),
                vertical = true,
                immersionState = ImmersionState.KNOWN,
                isOneTarget = false,
                charBoxes = col1Boxes.subList(0, 2),
            ),
            OverlayWord(
                word = ParsedWord("静かに", 3, 6, "静か", "しずか", senses = listOf(Sense(listOf("adv"), listOf("quietly"))), status = WordStatus.LEARNING),
                boxes = listOf(unionOf(col1Boxes.subList(3, 6))),
                vertical = true,
                immersionState = ImmersionState.LEARNING,
                isOneTarget = false,
                charBoxes = col1Boxes.subList(3, 6),
            ),
            OverlayWord(
                word = ParsedWord("見上げた", 6, 10, "見上げる", "みあげる", senses = listOf(Sense(listOf("v1"), listOf("to look up at"))), status = WordStatus.UNKNOWN),
                boxes = listOf(unionOf(col1Boxes.subList(6, 10))),
                vertical = true,
                immersionState = ImmersionState.UNKNOWN,
                isOneTarget = true,
                charBoxes = col1Boxes.subList(6, 10),
            ),
            // Column 2: 図書館 (としょかん), 食べ物 (食→た, 物→もの)
            OverlayWord(
                word = ParsedWord("図書館", 0, 3, "図書館", "としょかん", senses = listOf(Sense(listOf("n"), listOf("library"))), status = WordStatus.KNOWN),
                boxes = listOf(unionOf(col2Boxes.subList(0, 3))),
                vertical = true,
                immersionState = ImmersionState.KNOWN,
                isOneTarget = false,
                charBoxes = col2Boxes.subList(0, 3),
            ),
            OverlayWord(
                word = ParsedWord("食べ物", 4, 7, "食べ物", "たべもの", senses = listOf(Sense(listOf("n"), listOf("food"))), status = WordStatus.LEARNING),
                boxes = listOf(unionOf(col2Boxes.subList(4, 7))),
                vertical = true,
                immersionState = ImmersionState.LEARNING,
                isOneTarget = false,
                charBoxes = col2Boxes.subList(4, 7),
            ),
        )
        val vWindow = CaptureWindow(ctx, app.settings, noopListener).apply { setContent(vWords, emptyList()) }
        drawViewAt(canvas, vWindow, vRoi.left, vRoi.top, vRoi.width(), vRoi.height())

        saveBitmap(bmp, "04b_overlay_furigana_kanji_align.png")
    }

    // -----------------------------------------------------------------------------------------
    // 05: WordDetailView (Pitch-colored headword, PitchGraphView, 5-Star Freq, 5-State, Anki, Span, Kanji, Helium)
    // -----------------------------------------------------------------------------------------

    @Test
    fun capture05_wordPopupPitchFreq() {
        val ctx = Overlay.themed(app)
        val (sw, sh) = phoneSizePx(ctx)
        val bmp = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        val (boxRect, textOrigin) = drawVnSceneBackdrop(canvas, sw, sh)
        val captureWindow = buildPopulatedCaptureWindow(ctx, boxRect, textOrigin)
        drawViewAt(canvas, captureWindow, boxRect.left, boxRect.top, boxRect.width(), boxRect.height())

        // Subtle overlay scrim
        canvas.drawColor(0x66000000)

        val word = sampleTargetWord()
        // Pre-seed ImmersionTracker with seenCount=4 and inAnki=true
        repeat(4) { app.immersion.recordLookup(word) }
        app.immersion.markInAnki(word.lemma, word.reading)

        // Pre-seed CardCache with 5-star frequency (#842) + KanjiInfo (見)
        seedCardCache(
            word,
            CardInfo(
                kanji = listOf(
                    KanjiInfo(
                        literal = "見",
                        onyomi = listOf("ケン"),
                        kunyomi = listOf("み.る", "み.える", "み.せる"),
                        meanings = listOf("see", "hopes", "chances", "idea", "opinion"),
                        strokes = 7,
                        grade = 1,
                        jlpt = 5,
                        freq = 22,
                    ),
                ),
                others = listOf(
                    ParsedWord(
                        surface = "見詰める",
                        start = 0,
                        end = 4,
                        lemma = "見詰める",
                        reading = "みつめる",
                        senses = listOf(Sense(listOf("v1", "vt"), listOf("to stare at", "to gaze at", "to fix one's eyes on"))),
                        status = WordStatus.UNKNOWN,
                    ),
                ),
                freq = Freq.ofRank(842, approximate = false),
            ),
        )

        val detail = WordDetailView(ctx, app.dictionary, dark = true).apply {
            actions = object : WordActions {
                override fun onMine(word: ParsedWord, action: MiningAction) {}
                override fun onGrade(word: ParsedWord, grade: Grade) {}
                override fun onAnki(word: ParsedWord) {}
                override fun onCopy(word: ParsedWord) {}
            }
            showEditButton = true
            showSpanNudge = true
            bind(word, (sh * 0.34f).toInt())
        }

        val maxW = minOf(sw - dp(ctx, 16), dp(ctx, 392))
        val maxH = (sh * 0.64f).toInt()
        detail.measure(
            View.MeasureSpec.makeMeasureSpec(maxW, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST),
        )
        val pw = detail.measuredWidth
        val ph = detail.measuredHeight
        val px = (sw - pw) / 2
        val py = (boxRect.top - ph - dp(ctx, 16)).coerceAtLeast(dp(ctx, 48))
        drawViewAt(canvas, detail, px, py, pw, ph)

        saveBitmap(bmp, "05_word_popup_pitch_freq.png")
    }

    // -----------------------------------------------------------------------------------------
    // 06: HeliumSheetView (5-section Japanese nuance Markdown + gemini-helium badge + actions)
    // -----------------------------------------------------------------------------------------

    @Test
    fun capture06_heliumExplainSheet() {
        val ctx = Overlay.themed(app)
        val (sw, sh) = phoneSizePx(ctx)
        val bmp = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        val (boxRect, textOrigin) = drawVnSceneBackdrop(canvas, sw, sh)
        val captureWindow = buildPopulatedCaptureWindow(ctx, boxRect, textOrigin)
        drawViewAt(canvas, captureWindow, boxRect.left, boxRect.top, boxRect.width(), boxRect.height())
        canvas.drawColor(0x88000000.toInt())

        val cropJpeg = createMiniThumbnailJpeg()
        app.settings.heliumSendCropImage = true
        app.settings.prefs.edit().putString("helium_thinking_level", ThinkingLevel.LOW.wireValue).commit()

        val markdown = """
            ## Natural Translation
            She was quietly gazing out the window.

            ## Literal Breakdown
            - **彼女（かのじょ）は** — As for her (topic)
            - **静かに（しずかに）** — quietly / calmly (adverbial na-adjective)
            - **窓の外（まどのそと）を** — the outside of the window (direct object)
            - **見つめていた（みつめていた）** — was staring intently at (ongoing past state)

            ## Grammar & Particles
            - `〜に` after the na-adjective **静か** turns it into an adverb ("quietly").
            - `〜ていた` (`見つめる` → `見つめて` + `いた`) marks a continuous, lingering gaze in the past rather than a single glance.

            ## Nuance & Register
            - Literary, third-person narrative register (plain past `〜ていた`), typical of light novels and visual novels.
            - **見つめる** carries deeper emotional focus than plain `見る` ("to look"), implying quiet pensiveness or longing.

            ## Key Vocabulary / Idioms
            - **見つめる（みつめる）** — to gaze intently at; to stare fixedly (ichidan verb, heiban `[0]`).
            - **窓の外（まどのそと）** — outside the window; a common scene-setting phrase.
        """.trimIndent()

        val cacheKey = ExplainCacheKey.compute(
            modelId = "gemini-helium",
            thinkingLevel = ThinkingLevel.LOW,
            sentence = SAMPLE_SENTENCE,
            selectedWord = "見つめる",
            targetLanguage = "English",
            cropJpegBytes = cropJpeg,
        )
        app.explainCache.put(cacheKey, "gemini-helium", ThinkingLevel.LOW, markdown)

        val sheet = HeliumSheetView(ctx)
        sheet.show(SAMPLE_SENTENCE, selectedWord = "見つめる", cropJpeg = cropJpeg)
        settleLooper(rounds = 6)

        val root = getField<View>(sheet, "root")
        val sheetW = minOf(sw - dp(ctx, 16), dp(ctx, 404))
        val sheetH = (sh * 0.64f).toInt()
        val sx = (sw - sheetW) / 2
        val sy = sh - sheetH - dp(ctx, 42)
        drawViewAt(canvas, root, sx, sy, sheetW, sheetH)

        saveBitmap(bmp, "06_helium_explain_sheet.png")
        sheet.destroy()
    }

    // -----------------------------------------------------------------------------------------
    // 07: PresetBar (Sumi style) + SessionLogDrawer (rolling lines & 1T badges)
    // -----------------------------------------------------------------------------------------

    @Test
    fun capture07_presetBarAndLog() {
        val ctx = Overlay.themed(app)
        val (sw, sh) = phoneSizePx(ctx)
        val bmp = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        val (boxRect, _) = drawVnSceneBackdrop(canvas, sw, sh)
        canvas.drawColor(0x7A000000)

        // PresetBar docked near top
        val presetBar = PresetBar(
            ctx = ctx,
            onPreset = { _, _ -> },
            onDirection = { "AUTO" },
            onInstantToggle = { false },
            onAutoRescanToggle = { true },
            onFreezeToggle = { false },
        )
        presetBar.show(
            capture = boxRect,
            direction = "AUTO",
            instantEnabled = false,
            autoRescanEnabled = true,
            freezeEnabled = false,
        )
        val presetRoot = getField<View>(presetBar, "root")
        presetRoot.measure(
            View.MeasureSpec.makeMeasureSpec(sw - dp(ctx, 16), View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(dp(ctx, 72), View.MeasureSpec.AT_MOST),
        )
        val pw = presetRoot.measuredWidth
        val ph = presetRoot.measuredHeight
        drawViewAt(canvas, presetRoot, (sw - pw) / 2, dp(ctx, 64), pw, ph)

        // SessionLogDrawer below
        val thumb = createMiniThumbnailJpeg()
        val now = System.currentTimeMillis()
        val entries = listOf(
            SessionLogEntry(
                id = 4,
                timestampMs = now - 8_000L,
                text = "彼女は静かに窓の外を見つめていた。",
                comprehensionPct = 88,
                isOneTarget = true,
                oneTargetLemma = "見つめる",
                thumbnailJpeg = thumb,
                backend = "LiteRT 2.5 • GPU",
            ),
            SessionLogEntry(
                id = 3,
                timestampMs = now - 35_000L,
                text = "雨の匂いが部屋の隅まで広がっていく。",
                comprehensionPct = 86,
                isOneTarget = true,
                oneTargetLemma = "隅",
                thumbnailJpeg = thumb,
                backend = "LiteRT 2.5 • GPU",
            ),
            SessionLogEntry(
                id = 2,
                timestampMs = now - 90_000L,
                text = "「もうすぐ夏休みが終わるね」と彼は呟いた。",
                comprehensionPct = 90,
                isOneTarget = true,
                oneTargetLemma = "呟く",
                thumbnailJpeg = thumb,
                backend = "LiteRT 2.5 • GPU",
            ),
            SessionLogEntry(
                id = 1,
                timestampMs = now - 160_000L,
                text = "古い時計の針がゆっくりと動いていた。",
                comprehensionPct = 100,
                isOneTarget = false,
                oneTargetLemma = null,
                thumbnailJpeg = thumb,
                backend = "LiteRT 2.5 • GPU",
            ),
        )

        val drawer = SessionLogDrawer(
            ctx = ctx,
            onSelectLine = {},
            onExplainLine = {},
            onSpeakLine = {},
        )
        drawer.show(entries, sessionAvgPct = 91, oneTargetTotal = 3)
        val drawerRoot = getField<View>(drawer, "root")
        val dw = minOf(sw - dp(ctx, 16), dp(ctx, 404))
        val dh = (sh * 0.68f).toInt()
        drawViewAt(canvas, drawerRoot, (sw - dw) / 2, dp(ctx, 140), dw, dh)

        saveBitmap(bmp, "07_preset_bar_and_log.png")
    }

    // -----------------------------------------------------------------------------------------
    // 08: SettingsActivity (OCR Model Tier, Auto-Rescan 100ms, Auto-TTS, Google Helium, Storage)
    // -----------------------------------------------------------------------------------------

    @Test
    fun capture08_settingsModelsStorage() {
        app.explainCache.put("demo-key", "gemini-helium", ThinkingLevel.LOW, "## Natural Translation\nDemo cached entry.")
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val activity = controller.get()
        settleUi(activity, rounds = 6)

        // Capture top view (OCR & Models + Auto-Rescan 100ms)
        saveActivity(activity, "08_settings_models_storage.png")

        // Scroll RecyclerView to show Auto-TTS + Google Helium + Storage Breakdown as additional frame
        val rv = findFirst(activity.window.decorView, RecyclerView::class.java)
        if (rv != null) {
            val adapterCount = rv.adapter?.itemCount ?: 0
            if (adapterCount > 24) {
                rv.scrollToPosition(35.coerceAtMost(adapterCount - 1))
                settleUi(activity, rounds = 3)
                saveActivity(activity, "08b_settings_helium_storage.png")
            }
        }
        controller.pause().stop().destroy()
    }

    // -----------------------------------------------------------------------------------------
    // 09: DiagnosticsActivity (LiteRT 2.5 / Kirin Hardware Telemetry Card + Auto-Rescan diff µs)
    // -----------------------------------------------------------------------------------------

    @Test
    fun capture09_diagnosticsKirinLitert() {
        // Seed realistic LiteRT 2.5 / Kirin 9010 hardware telemetry & Auto-Rescan diff µs telemetry
        val kirinCaps = DeviceCapabilities(
            manufacturer = "HUAWEI",
            hardware = "kirin9010",
            board = "kirin9010",
            platform = "kirin9010",
            socModel = "Kirin 9010",
            chipname = "HiSilicon Kirin 9010",
            emuiApiLevel = "31",
            harmonyVersion = "4.2.0",
            sdkInt = 35,
            isKirin = true,
            kirinGeneration = KirinGeneration.KIRIN_9010,
            gpu = GpuProbeInfo(
                renderer = "Maleoon 910",
                vendorString = "Huawei",
                version = "OpenGL ES 3.2",
                vendor = GpuVendor.MALEOON,
                isSoftwareGpu = false,
            ),
            topology = CpuTopologySummary(
                logicalCores = 12,
                physicalCores = 8,
                physicalBigCores = 4,
                recommendedThreads = 4,
                hasSmt = true,
            ),
            isa = CpuIsaFeatures(fp16 = true, dotprod = true, i8mm = true, sve2 = false),
            hasAiClient = true,
            hasHiai = true,
            hasHiaiHclRuntime = true,
            hasOpenCl = true,
            gmsFree = true,
            probedViaNative = true,
        )
        setField(app.engine, "capabilities", kirinCaps)
        val kirinTelemetry = OcrBackendTelemetry(
            engineVersion = "LiteRT 2.5",
            activeTier = ActiveBackendTier.LITERT_GPU,
            activeBadge = "LiteRT 2.5 • Maleoon 910 GPU (OpenCL)",
            detBackendDescription = "LiteRT 2.5 • ML Drift GPU OpenCL (FP16/32acc)",
            recBackendDescription = "LiteRT 2.5 • ML Drift GPU OpenCL (FP16/32acc)",
            socName = "HiSilicon Kirin 9010",
            gpuRenderer = "Maleoon 910",
            threadsUsed = 4,
            fullyAccelerated = true,
            fallbackReason = null,
            hiAiDetected = true,
            gmsFree = true,
            modelTierId = "balanced_fp16",
            modelTierDisplayName = "Balanced GPU-FP16 (Bundled)",
            modelTierSizeMb = 12.94,
            modelLoadMs = 148L,
            stageTimingsMs = linkedMapOf("det" to 19L, "crop" to 2L, "rec" to 24L, "total" to 45L),
        )
        setField(app.engine, "telemetry", kirinTelemetry)
        app.lastRescanTelemetry = RescanTelemetrySnapshot(
            usingNative = true,
            enabled = true,
            pausedReasons = emptySet(),
            state = RescanState.IDLE,
            staticMs = 100,
            sensitivity = RescanSensitivity.BALANCED,
            lastDiffUs = 3L,
            avgDiffUs = 4L,
            framesProcessed = 1482L,
            triggersFired = 24L,
            dedupsSkipped = 7L,
            recommendedPollMs = 40,
            oscTileCount = 1,
        )

        val controller = Robolectric.buildActivity(DiagnosticsActivity::class.java).setup()
        val activity = controller.get()
        settleUi(activity, rounds = 4)
        // Re-apply telemetry & Kirin capabilities after async JVM warmUp() settles
        setField(app.engine, "capabilities", kirinCaps)
        setField(app.engine, "telemetry", kirinTelemetry)
        val refreshMethod = DiagnosticsActivity::class.java.getDeclaredMethod("refreshInfo").apply { isAccessible = true }
        refreshMethod.invoke(activity)
        settleUi(activity, rounds = 2)

        saveActivity(activity, "09_diagnostics_kirin_litert.png")
        controller.pause().stop().destroy()
    }

    // -----------------------------------------------------------------------------------------
    // 10: ReviewActivity (Lapis FSRS-7 Review Card — front & revealed back)
    // -----------------------------------------------------------------------------------------

    @Test
    fun capture10_reviewLapisFsrs() {
        val now = System.currentTimeMillis()
        // Seed a couple of cards and review one so progress bar & FSRS-7 stats look realistic
        val c1 = app.review.local.ensureCard(
            lemma = "静か",
            reading = "しずか",
            ctx = CardContext("彼女は静かに窓の外を見つめていた。", 3, 5, "静か", "VN"),
            now = now - 86_400_000L,
        )
        app.review.local.review(c1, Rating.GOOD, now - 60_000L)

        app.review.local.ensureCard(
            lemma = "見つめる",
            reading = "みつめる",
            ctx = CardContext(SAMPLE_SENTENCE, 10, 16, "見つめていた", "VN"),
            now = now - 3_600_000L,
        )
        app.review.local.ensureCard(
            lemma = "呟く",
            reading = "つぶやく",
            ctx = CardContext("「もうすぐ夏休みが終わるね」と彼は呟いた。", 17, 20, "呟いた", "VN"),
            now = now - 1_800_000L,
        )

        val controller = Robolectric.buildActivity(ReviewActivity::class.java).setup()
        val activity = controller.get()
        settleUi(activity, rounds = 6)

        // Capture front side for walkthrough video
        saveActivity(activity, "10a_review_front.png")

        // Reveal the Lapis FSRS-7 answer card
        val showBtn = findViewByText(activity.window.decorView, "Show answer")
        showBtn?.performClick()
        settleUi(activity, rounds = 6)

        // Populate pitch/definitions if native .gdict isn't loaded on host JVM
        val renderDefs = ReviewActivity::class.java.getDeclaredMethod("renderDefinitions", ParsedWord::class.java).apply { isAccessible = true }
        renderDefs.invoke(activity, sampleTargetWord())
        val pitchBox = getField<android.widget.LinearLayout>(activity, "pitchBox")
        if (pitchBox.childCount == 0) {
            pitchBox.addView(
                CardKit.pitchBlock(activity, "みつめる", 0, dark = false, bg = Palette.CARD, scale = 1.1f, center = true),
            )
            pitchBox.visibility = View.VISIBLE
        }
        val renderKanji = ReviewActivity::class.java.getDeclaredMethod("renderKanji", List::class.java).apply { isAccessible = true }
        renderKanji.invoke(
            activity,
            listOf(
                KanjiInfo(
                    literal = "見",
                    onyomi = listOf("ケン"),
                    kunyomi = listOf("み.る", "み.える"),
                    meanings = listOf("see", "hopes", "chances"),
                    strokes = 7,
                    grade = 1,
                    jlpt = 5,
                    freq = 22,
                ),
            ),
        )
        settleUi(activity, rounds = 3)

        saveActivity(activity, "10_review_lapis_fsrs.png")
        controller.pause().stop().destroy()
    }

    // -----------------------------------------------------------------------------------------
    // 11: DictionariesActivity (.gdict compressed Yomitan dicts)
    // -----------------------------------------------------------------------------------------

    @Test
    fun capture11_dictionariesGdict() {
        val dictsDir = File(app.filesDir, "dicts").apply { mkdirs() }
        // Create sparse .gdict files with realistic compressed sizes for DictionariesActivity size display
        java.io.RandomAccessFile(File(dictsDir, "1.gdict"), "rw").use { it.setLength(14_889_779L) }
        java.io.RandomAccessFile(File(dictsDir, "2.gdict"), "rw").use { it.setLength(9_332_326L) }
        java.io.RandomAccessFile(File(dictsDir, "3.gdict"), "rw").use { it.setLength(6_710_886L) }
        val catalogJson = """
            {
              "nextId": 4,
              "dictionaries": [
                {
                  "id": 1,
                  "title": "大辞林 第三版",
                  "revision": "2026-01",
                  "format": 3,
                  "monolingual": true,
                  "enabled": true,
                  "priority": 0,
                  "termCount": 248310,
                  "hasTermMeta": false,
                  "importedAt": 1766500000000,
                  "sizeBytes": 14889779
                },
                {
                  "id": 2,
                  "title": "新明解国語辞典 第八版",
                  "revision": "2026-01",
                  "format": 3,
                  "monolingual": true,
                  "enabled": true,
                  "priority": 1,
                  "termCount": 79420,
                  "hasTermMeta": false,
                  "importedAt": 1766500100000,
                  "sizeBytes": 9332326
                },
                {
                  "id": 3,
                  "title": "JMnedict Proper Names",
                  "revision": "2026-01",
                  "format": 3,
                  "monolingual": false,
                  "enabled": true,
                  "priority": 2,
                  "termCount": 512840,
                  "hasTermMeta": false,
                  "importedAt": 1766500200000,
                  "sizeBytes": 6710886
                }
              ]
            }
        """.trimIndent()
        File(dictsDir, "catalog.json").writeText(catalogJson, Charsets.UTF_8)

        val controller = Robolectric.buildActivity(DictionariesActivity::class.java).setup()
        val activity = controller.get()
        settleUi(activity, rounds = 6)

        saveActivity(activity, "11_dictionaries_gdict.png")
        controller.pause().stop().destroy()
    }

    // -----------------------------------------------------------------------------------------
    // 12: Multi-frame Interaction & Animation Sequences (Layout-Jump / Clipping / Glitch Audit)
    // -----------------------------------------------------------------------------------------

    @Test
    fun capture12_interactionAnimations() {
        val ctx = Overlay.themed(app)
        val (sw, sh) = phoneSizePx(ctx)
        val animDir = File(QA_SCREENSHOTS_DIR, "sequences").apply { mkdirs() }

        // --- Sequence A: OverlayToolbar state transitions (check width jump / clipping on ❄ Frozen) ---
        run {
            val states = listOf(
                Triple("seq_tb_01_off.png", false, RescanState.PAUSED) to Pair(false, false),
                Triple("seq_tb_02_idle.png", true, RescanState.IDLE) to Pair(false, false),
                Triple("seq_tb_03_changing.png", true, RescanState.CHANGING) to Pair(false, false),
                Triple("seq_tb_04_settling.png", true, RescanState.STABILIZING) to Pair(false, false),
                Triple("seq_tb_05_frozen.png", true, RescanState.IDLE) to Pair(true, false),
                Triple("seq_tb_06_speaking.png", true, RescanState.IDLE) to Pair(false, true),
            )
            for ((tri, flags) in states) {
                val (fname, autoOn, rState) = tri
                val (frozen, speaking) = flags
                val bmp = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                val (boxRect, textOrigin) = drawVnSceneBackdrop(canvas, sw, sh)
                val cw = buildPopulatedCaptureWindow(ctx, boxRect, textOrigin).apply { setFrozen(frozen) }
                drawViewAt(canvas, cw, boxRect.left, boxRect.top, boxRect.width(), boxRect.height())

                val tb = buildPopulatedToolbar(ctx, boxRect)
                tb.updateAutoRescan(autoOn, rState)
                tb.updateFreeze(frozen)
                tb.updateSpeaking(speaking)
                val tbView = getField<View>(tb, "scroll")
                tbView.measure(
                    View.MeasureSpec.makeMeasureSpec(sw - dp(ctx, 16), View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(dp(ctx, 64), View.MeasureSpec.AT_MOST),
                )
                val tw = tbView.measuredWidth
                val th = tbView.measuredHeight
                drawViewAt(canvas, tbView, ((sw - tw) / 2).coerceAtLeast(dp(ctx, 8)), boxRect.top - th - dp(ctx, 42), tw, th)
                saveBitmapTo(bmp, File(animDir, fname))
            }
        }

        // --- Sequence B: WordPopup status cycle + animated StrokeOrderView progression ---
        run {
            val word = sampleTargetWord()
            seedCardCache(
                word,
                CardInfo(
                    kanji = listOf(
                        KanjiInfo(
                            literal = "見",
                            onyomi = listOf("ケン"),
                            kunyomi = listOf("み.る", "み.える"),
                            meanings = listOf("see", "hopes", "chances", "idea"),
                            strokes = 7,
                            grade = 1,
                            jlpt = 5,
                            freq = 22,
                        ),
                    ),
                    others = emptyList(),
                    freq = Freq.ofRank(842, approximate = false),
                ),
            )

            fun renderWordPopupFrame(fname: String, st: ImmersionState, expandStrokeProgress: Float?) {
                app.immersion.setState(word.lemma, word.reading, st)
                val bmp = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                val (boxRect, textOrigin) = drawVnSceneBackdrop(canvas, sw, sh)
                drawViewAt(canvas, buildPopulatedCaptureWindow(ctx, boxRect, textOrigin), boxRect.left, boxRect.top, boxRect.width(), boxRect.height())
                canvas.drawColor(0x66000000)

                val detail = WordDetailView(ctx, app.dictionary, dark = true).apply {
                    showEditButton = true
                    showSpanNudge = true
                    bind(word.copy(status = st.toWordStatus()), (sh * 0.34f).toInt())
                }
                if (expandStrokeProgress != null) {
                    val strokeToggle = findViewByText(detail, "筆順")
                    strokeToggle?.performClick()
                    settleLooper(rounds = 4)
                    val sv = findFirst(detail, StrokeOrderView::class.java)
                    if (sv != null) {
                        // Ensure glyph is loaded from real assets/kanjivg/kanjivg.bin and set animation progress
                        val glyph = KanjiVg.get(app, "見".codePointAt(0))
                        setField(sv, "glyph", glyph)
                        setField(sv, "progress", expandStrokeProgress)
                        sv.invalidate()
                    }
                    // Scroll detail body down so expanded StrokeOrderView is visible
                    val maxScroll = findFirst(detail, ScrollView::class.java)
                    maxScroll?.post { maxScroll.fullScroll(View.FOCUS_DOWN) }
                    settleLooper(rounds = 2)
                }

                val maxW = minOf(sw - dp(ctx, 16), dp(ctx, 392))
                val maxH = (sh * 0.64f).toInt()
                detail.measure(
                    View.MeasureSpec.makeMeasureSpec(maxW, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST),
                )
                val pw = detail.measuredWidth
                val ph = detail.measuredHeight
                detail.layout(0, 0, pw, ph)
                if (expandStrokeProgress != null) {
                    val maxScroll = findFirst(detail, ScrollView::class.java)
                    if (maxScroll != null && maxScroll.childCount > 0) {
                        val contentH = maxScroll.getChildAt(0).height
                        maxScroll.scrollTo(0, (contentH - maxScroll.height).coerceAtLeast(0))
                    }
                }
                canvas.save()
                canvas.translate(((sw - pw) / 2).toFloat(), (boxRect.top - ph - dp(ctx, 16)).coerceAtLeast(dp(ctx, 48)).toFloat())
                detail.draw(canvas)
                canvas.restore()
                saveBitmapTo(bmp, File(animDir, fname))
            }

            renderWordPopupFrame("seq_wp_01_unknown.png", ImmersionState.UNKNOWN, null)
            renderWordPopupFrame("seq_wp_02_known.png", ImmersionState.KNOWN, null)
            renderWordPopupFrame("seq_wp_03_stroke_1.png", ImmersionState.TRACKED, 1.4f)
            renderWordPopupFrame("seq_wp_04_stroke_4.png", ImmersionState.TRACKED, 4.5f)
            renderWordPopupFrame("seq_wp_05_stroke_7.png", ImmersionState.TRACKED, 7.0f)
        }

        // --- Sequence C: HeliumSheetView live streaming Markdown arrival ---
        run {
            val stages = listOf(
                Triple("seq_he_01_thinking.png", "gemini-helium • thinking…", ""),
                Triple(
                    "seq_he_02_stream1.png",
                    "gemini-helium • low",
                    "## Natural Translation\nShe was quietly gazing out the window.\n\n## Literal Breakdown\n- **彼女（かのじょ）は** — As for her",
                ),
                Triple(
                    "seq_he_03_stream2.png",
                    "gemini-helium • low",
                    "## Natural Translation\nShe was quietly gazing out the window.\n\n## Literal Breakdown\n- **彼女（かのじょ）は** — As for her (topic)\n- **静かに（しずかに）** — quietly / calmly\n- **窓の外（まどのそと）を** — outside the window\n- **見つめていた（みつめていた）** — was staring intently at\n\n## Grammar & Particles\n- `〜に` turns **静か** into an adverb.",
                ),
                Triple(
                    "seq_he_04_complete.png",
                    "gemini-helium • live",
                    "## Natural Translation\nShe was quietly gazing out the window.\n\n## Literal Breakdown\n- **彼女（かのじょ）は** — As for her (topic)\n- **静かに（しずかに）** — quietly / calmly\n- **窓の外（まどのそと）を** — outside the window\n- **見つめていた（みつめていた）** — was staring intently at\n\n## Grammar & Particles\n- `〜に` turns **静か** into an adverb.\n- `〜ていた` marks an ongoing, lingering past gaze.\n\n## Nuance & Register\n- Literary third-person narrative; **見つめる** implies quiet pensiveness.\n\n## Key Vocabulary / Idioms\n- **見つめる（みつめる）** — to gaze intently at (`[0]` heiban).",
                ),
            )
            for ((fname, badge, md) in stages) {
                val bmp = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                val (boxRect, textOrigin) = drawVnSceneBackdrop(canvas, sw, sh)
                drawViewAt(canvas, buildPopulatedCaptureWindow(ctx, boxRect, textOrigin), boxRect.left, boxRect.top, boxRect.width(), boxRect.height())
                canvas.drawColor(0x88000000.toInt())

                val sheet = HeliumSheetView(ctx)
                val root = getField<View>(sheet, "root")
                getField<android.widget.TextView>(sheet, "modelBadge").text = badge
                getField<android.widget.TextView>(sheet, "contextBanner").text = "Focus: 「見つめる」 · $SAMPLE_SENTENCE"
                getField<View>(sheet, "shimmerBar").visibility = if (md.isEmpty()) View.VISIBLE else View.GONE
                val mdView = getField<android.widget.TextView>(sheet, "markdownView")
                mdView.text = if (md.isEmpty()) "Analyzing nuance with Google Helium…" else HeliumMarkdownRenderer.render(md, dark = true)

                val sheetW = minOf(sw - dp(ctx, 16), dp(ctx, 404))
                val sheetH = (sh * 0.64f).toInt()
                drawViewAt(canvas, root, (sw - sheetW) / 2, sh - sheetH - dp(ctx, 42), sheetW, sheetH)
                saveBitmapTo(bmp, File(animDir, fname))
                sheet.destroy()
            }
        }
    }

    private fun saveBitmapTo(bmp: Bitmap, outFile: File) {
        FileOutputStream(outFile).use { fos ->
            assertTrue("PNG compression failed for ${outFile.name}", bmp.compress(Bitmap.CompressFormat.PNG, 100, fos))
        }
        assertTrue("Screenshot missing or empty: ${outFile.absolutePath}", outFile.length() > 1_000L)
    }

    // -----------------------------------------------------------------------------------------
    // 13: UI Frame-Budget & Native JNI Latency Benchmark (60fps = 16.67ms, 120fps = 8.33ms)
    // -----------------------------------------------------------------------------------------

    @Test
    fun benchmark13_uiFrameBudgets() {
        val ctx = Overlay.themed(app)
        val (sw, sh) = phoneSizePx(ctx)
        val report = StringBuilder()
        report.appendLine("=== Gaku-redone UI Frame-Budget & Native Latency Audit ===")
        report.appendLine("Viewport: ${sw}x${sh}px (412x915dp @ 420dpi) | Budgets: 60fps=16.67ms, 120fps=8.33ms")
        report.appendLine()

        fun benchUs(name: String, warmup: Int, iters: Int, block: () -> Unit): Triple<Double, Double, Double> {
            repeat(warmup) { block() }
            val samples = LongArray(iters)
            for (i in 0 until iters) {
                val t0 = System.nanoTime()
                block()
                samples[i] = System.nanoTime() - t0
            }
            samples.sort()
            val p50 = samples[iters / 2] / 1_000.0
            val p95 = samples[(iters * 95) / 100] / 1_000.0
            val max = samples[iters - 1] / 1_000.0
            val status = when {
                p95 < 8_330.0 -> "PASS (<120fps budget)"
                p95 < 16_670.0 -> "PASS (<60fps budget)"
                else -> "WARN (>16.67ms)"
            }
            report.appendLine(
                String.format(
                    java.util.Locale.US,
                    "%-44s p50=%8.1f us  p95=%8.1f us  max=%8.1f us  [%s]",
                    name, p50, p95, max, status,
                ),
            )
            return Triple(p50, p95, max)
        }

        val scratchBmp = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
        val scratchCanvas = Canvas(scratchBmp)
        val (boxRect, textOrigin) = drawVnSceneBackdrop(scratchCanvas, sw, sh)

        // 1. CaptureWindow onDraw (5-state underlines + 1T glow + Progressive Furigana)
        val cw = buildPopulatedCaptureWindow(ctx, boxRect, textOrigin)
        cw.measure(
            View.MeasureSpec.makeMeasureSpec(boxRect.width(), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(boxRect.height(), View.MeasureSpec.EXACTLY),
        )
        cw.layout(0, 0, boxRect.width(), boxRect.height())
        benchUs("CaptureWindow.onDraw (5-state+1T+Furigana)", 20, 150) {
            cw.draw(scratchCanvas)
        }

        // 2. OverlayToolbar state transition + re-measure + draw
        val tb = buildPopulatedToolbar(ctx, boxRect)
        val tbView = getField<View>(tb, "scroll")
        var toggleFlag = false
        benchUs("OverlayToolbar state flip+measure+draw", 15, 100) {
            toggleFlag = !toggleFlag
            tb.updateFreeze(toggleFlag)
            tbView.measure(
                View.MeasureSpec.makeMeasureSpec(sw - dp(ctx, 16), View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(dp(ctx, 64), View.MeasureSpec.AT_MOST),
            )
            tbView.layout(0, 0, tbView.measuredWidth, tbView.measuredHeight)
            tbView.draw(scratchCanvas)
        }

        // 3. WordDetailView bind + onMeasure (unclipped clamp) + layout + draw
        val word = sampleTargetWord()
        seedCardCache(
            word,
            CardInfo(
                kanji = listOf(KanjiInfo("見", listOf("ケン"), listOf("み.る"), listOf("see", "hopes"), 7, 1, 5, 22)),
                others = emptyList(),
                freq = Freq.ofRank(842, false),
            ),
        )
        val detail = WordDetailView(ctx, app.dictionary, dark = true)
        val maxW = minOf(sw - dp(ctx, 16), dp(ctx, 392))
        val maxH = (sh * 0.64f).toInt()
        benchUs("WordDetailView bind+measure+layout+draw", 10, 60) {
            detail.bind(word, (sh * 0.34f).toInt())
            detail.measure(
                View.MeasureSpec.makeMeasureSpec(maxW, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST),
            )
            detail.layout(0, 0, detail.measuredWidth, detail.measuredHeight)
            detail.draw(scratchCanvas)
        }

        // 4. HeliumMarkdownRenderer full 5-section Markdown parse
        val mdSample = """
            ## Natural Translation
            She was quietly gazing out the window.
            ## Literal Breakdown
            - **彼女（かのじょ）は** — As for her (topic)
            - **静かに（しずかに）** — quietly / calmly
            - **窓の外（まどのそと）を** — outside the window
            - **見つめていた（みつめていた）** — was staring intently at
            ## Grammar & Particles
            - `〜に` turns **静か** into an adverb.
            - `〜ていた` marks a lingering past state.
            ## Nuance & Register
            - Literary third-person narrative; **見つめる** implies quiet pensiveness.
            ## Key Vocabulary / Idioms
            - **見つめる（みつめる）** — to gaze intently at (`[0]` heiban).
        """.trimIndent()
        benchUs("HeliumMarkdownRenderer.render (5 sections)", 20, 150) {
            HeliumMarkdownRenderer.render(mdSample, dark = true)
        }

        // 5. StrokeOrderView animated frame onDraw (real KanjiVG 見)
        val sv = StrokeOrderView(ctx)
        val glyph = KanjiVg.get(app, "見".codePointAt(0))
        setField(sv, "glyph", glyph)
        val svSize = dp(ctx, 140)
        sv.measure(
            View.MeasureSpec.makeMeasureSpec(svSize, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(svSize, View.MeasureSpec.EXACTLY),
        )
        sv.layout(0, 0, svSize, svSize)
        var strokeStep = 0f
        benchUs("StrokeOrderView.onDraw (animated frame)", 20, 150) {
            strokeStep = (strokeStep + 0.25f) % 7f
            setField(sv, "progress", strokeStep)
            sv.draw(scratchCanvas)
        }

        // 6. Live Host JNI Benchmarks (libgaku_native.so: Auto-Rescan SIMD diff + mmap gaku.gdict)
        val hostSo = File("/home/antigravity/ExecuteOrd66/Gaku-redone/core/dictionary/build/host-jni/libgaku_native.so")
        val gdictFile = File("/home/antigravity/ExecuteOrd66/Gaku-redone/core/dictionary/src/main/assets/dict/gaku.gdict")
        if (hostSo.isFile) {
            val loaded = runCatching {
                System.load(hostSo.absolutePath)
                setField(io.gaku.nativebridge.GakuNative, "loaded", true)
                setField(io.gaku.nativebridge.GakuNative, "loadAttempted", true)
                true
            }.getOrDefault(false)

            if (loaded) {
                report.appendLine()
                report.appendLine("--- Live Host JNI (`libgaku_native.so`) ---")
                // 6a. Native SIMD Auto-Rescan frame diff (1080x360 RGBA8888 ROI)
                val rgba = java.nio.ByteBuffer.allocateDirect(1080 * 360 * 4)
                val metrics = FloatArray(8)
                val handle = io.gaku.nativebridge.GakuNative.nativeCreateRescanState(100, 150, 6)
                var ts = 1_000_000_000L
                io.gaku.nativebridge.GakuNative.nativeUpdateRescanBaseline(handle, rgba, 1080 * 4, 4, 1080, 360, 0, 0, 1080, 360, ts)
                benchUs("JNI nativeProcessRescanFrame (1080x360)", 30, 300) {
                    ts += 40_000_000L
                    io.gaku.nativebridge.GakuNative.nativeProcessRescanFrame(handle, rgba, 1080 * 4, 4, 1080, 360, 0, 0, 1080, 360, ts, metrics)
                }
                io.gaku.nativebridge.GakuNative.nativeDestroyRescanState(handle)

                // 6b. Live zero-copy mmap gaku.gdict (12.13 MiB) lookup
                if (gdictFile.isFile) {
                    val dh = io.gaku.nativebridge.GakuNative.nativeGDictOpenPath(gdictFile.absolutePath)
                    assertTrue("Failed to mmap gaku.gdict", dh != 0L)
                    val queries = arrayOf("見つめる", "静か", "彼女", "窓", "食べる", "図書館", "勉強")
                    var qi = 0
                    benchUs("JNI gaku.gdict mmap exact+JSON lookup", 50, 500) {
                        val q = queries[qi++ % queries.size]
                        val ids = io.gaku.nativebridge.GakuNative.nativeGDictLookupExact(dh, q)
                        if (ids.isNotEmpty()) {
                            io.gaku.nativebridge.GakuNative.nativeGDictGetEntryJson(dh, ids[0])
                        }
                    }
                    benchUs("JNI gaku.gdict mmap Kanji lookup (見/窓)", 50, 500) {
                        io.gaku.nativebridge.GakuNative.nativeGDictGetKanjiPayload(dh, if (qi++ % 2 == 0) '見'.code else '窓'.code)
                    }
                    io.gaku.nativebridge.GakuNative.nativeGDictClose(dh)
                }
            }
        }

        val outReport = File(QA_SCREENSHOTS_DIR.parentFile, "frame_budget_benchmark.txt")
        outReport.writeText(report.toString(), Charsets.UTF_8)
        println(report.toString())
        assertTrue("Benchmark report missing", outReport.length() > 100L)
    }

    // -----------------------------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------------------------

    private fun seedDashboardData() {
        val now = System.currentTimeMillis()
        val samples = listOf(
            Triple("静か", "しずか", "彼女は静かに窓の外を見つめていた。"),
            Triple("窓", "まど", "彼女は静かに窓の外を見つめていた。"),
            Triple("見つめる", "みつめる", "彼女は静かに窓の外を見つめていた。"),
            Triple("呟く", "つぶやく", "「もうすぐ夏休みが終わるね」と彼は呟いた。"),
            Triple("佇む", "たたずむ", "夕暮れの駅前に一人佇んでいた。"),
        )
        samples.forEachIndexed { i, (lemma, reading, sent) ->
            val card = app.review.local.ensureCard(
                lemma = lemma,
                reading = reading,
                ctx = CardContext(sent, 0, lemma.length.coerceAtMost(sent.length), lemma, "VN"),
                now = now - (i + 1) * 3_600_000L,
            )
            if (i < 2) {
                app.review.local.review(card, Rating.GOOD, now - (i + 1) * 60_000L)
            }
        }
        app.immersion.setState("彼女", "かのじょ", ImmersionState.KNOWN)
        app.immersion.setState("窓", "まど", ImmersionState.KNOWN)
        app.immersion.setState("外", "そと", ImmersionState.KNOWN)
        app.immersion.setState("静か", "しずか", ImmersionState.LEARNING)
        app.immersion.setState("見つめる", "みつめる", ImmersionState.TRACKED)
    }

    private fun sampleTargetWord() = ParsedWord(
        surface = "見つめていた",
        start = 10,
        end = 16,
        lemma = "見つめる",
        reading = "みつめる",
        senses = listOf(
            Sense(
                pos = listOf("v1", "vt"),
                glosses = listOf("to stare at", "to gaze at", "to look hard at", "to watch intently"),
            ),
            Sense(
                pos = listOf("v1", "vt"),
                glosses = listOf("to fix one's eyes on", "to face (reality, oneself)"),
                info = "often implies quiet focus or contemplation",
            ),
        ),
        status = WordStatus.UNKNOWN,
        pitchAccents = listOf(0),
        deinflection = "past continuous (ていた)",
        source = "JMdict",
        meta = mapOf("entries" to "1260670"),
        definitions = listOf(
            DictDefinition(
                dictionary = "大辞林 第三版",
                term = "見つめる",
                reading = "みつめる",
                glosses = listOf("じっと目を離さずに見る。凝視する。「遠くの水平線を―・める」"),
                tags = listOf("動マ下一"),
                monolingual = true,
            ),
        ),
    )

    /**
     * Draws an atmospheric visual-novel / anime scene with a bottom dialogue box rendering
     * SAMPLE_SENTENCE so real CaptureWindow underlines, 1T glow, and furigana align pixel-for-pixel.
     */
    private fun drawVnSceneBackdrop(canvas: Canvas, sw: Int, sh: Int): Pair<Rect, Pair<Float, Float>> {
        // Atmospheric twilight sky gradient (twilight indigo -> dusk violet -> warm horizon)
        val bgPaint = Paint().apply {
            shader = LinearGradient(
                0f, 0f, 0f, sh.toFloat(),
                intArrayOf(0xFF0E1424.toInt(), 0xFF1E2949.toInt(), 0xFF39325A.toInt(), 0xFF1A1D29.toInt()),
                floatArrayOf(0f, 0.45f, 0.72f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, sw.toFloat(), sh.toFloat(), bgPaint)

        // Subtle stylized window frame & moonlit silhouette in background
        val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x26FFE0B2 }
        canvas.drawCircle(sw * 0.74f, sh * 0.24f, sw * 0.16f, glowPaint)
        val moonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xAAFFF3E0.toInt() }
        canvas.drawCircle(sw * 0.74f, sh * 0.24f, sw * 0.065f, moonPaint)

        val sillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x33000000; strokeWidth = 6f }
        canvas.drawLine(sw * 0.12f, sh * 0.10f, sw * 0.12f, sh * 0.62f, sillPaint)
        canvas.drawLine(sw * 0.88f, sh * 0.10f, sw * 0.88f, sh * 0.62f, sillPaint)
        canvas.drawLine(sw * 0.12f, sh * 0.40f, sw * 0.88f, sh * 0.40f, sillPaint)

        // Scene top title chip (simulated game HUD)
        val hudPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x99CBD5E1.toInt()
            textSize = sw * 0.032f
            typeface = Typeface.DEFAULT_BOLD
        }
        canvas.drawText("第3話  夕暮れの窓辺", sw * 0.06f, sh * 0.065f, hudPaint)

        // Visual-novel translucent dialogue box
        val marginH = (sw * 0.055f).toInt()
        val boxTop = (sh * 0.67f).toInt()
        val boxBottom = (sh * 0.84f).toInt()
        val dialogueRect = RectF(marginH.toFloat(), boxTop.toFloat(), (sw - marginH).toFloat(), boxBottom.toFloat())
        val dlgBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xD9121622.toInt() }
        val dlgStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 3f; color = 0x559FA8DA
        }
        canvas.drawRoundRect(dialogueRect, 28f, 28f, dlgBg)
        canvas.drawRoundRect(dialogueRect, 28f, 28f, dlgStroke)

        // Speaker name badge cleanly aligned inside top-left of dialogue box, above the ROI capture box
        val nameRect = RectF(dialogueRect.left + 26f, dialogueRect.top + 18f, dialogueRect.left + 206f, dialogueRect.top + 72f)
        canvas.drawRoundRect(nameRect, 16f, 16f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xEE2B355C.toInt() })
        val namePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFF1F5F9.toInt()
            textSize = sw * 0.034f
            typeface = Typeface.DEFAULT_BOLD
        }
        canvas.drawText("語り手", nameRect.left + 32f, nameRect.bottom - 14f, namePaint)

        // Japanese sentence inside the VN dialogue box
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFF8FAFC.toInt()
            textSize = sw * 0.049f
        }
        val textX = dialogueRect.left + 44f
        val textBaselineY = dialogueRect.top + dialogueRect.height() * 0.72f
        canvas.drawText(SAMPLE_SENTENCE, textX, textBaselineY, textPaint)

        // CaptureWindow bounds tightly wrapping the dialogue text line below the speaker badge
        val roiRect = Rect(
            (dialogueRect.left + 14f).toInt(),
            (dialogueRect.top + 88f).toInt(),
            (dialogueRect.right - 14f).toInt(),
            (dialogueRect.bottom - 18f).toInt(),
        )
        return roiRect to (textX - roiRect.left to textBaselineY - roiRect.top)
    }

    private fun buildPopulatedCaptureWindow(
        ctx: Context,
        boxRect: Rect,
        textOriginInRoi: Pair<Float, Float>,
    ): CaptureWindow {
        val cw = CaptureWindow(
            context = ctx,
            settings = app.settings,
            listener = object : CaptureListener {
                override fun onDoubleTap() {}
                override fun onWordTap(w: OverlayWord) {}
                override fun onCharLongPress(c: OverlayChar) {}
                override fun onEmptyTap() {}
                override fun onLongPressEmpty() {}
                override fun onBoxChanged(fromUser: Boolean) {}
                override fun onThreeFingerTap() {}
            },
        )

        val sw = phoneSizePx(ctx).first
        val measurePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = sw * 0.049f }
        val fm = measurePaint.fontMetrics
        val (ox, baseY) = textOriginInRoi
        val topY = baseY + fm.ascent
        val botY = baseY + fm.descent

        fun spanBox(start: Int, end: Int): RectF {
            val x0 = ox + measurePaint.measureText(SAMPLE_SENTENCE, 0, start)
            val x1 = ox + measurePaint.measureText(SAMPLE_SENTENCE, 0, end)
            return RectF(x0, topY, x1, botY)
        }

        fun charBoxesFor(start: Int, end: Int): List<RectF> =
            (start until end).map { i -> spanBox(i, i + 1) }

        val words = listOf(
            OverlayWord(
                word = ParsedWord("彼女", 0, 2, "彼女", "かのじょ", senses = listOf(Sense(listOf("pn"), listOf("she"))), status = WordStatus.KNOWN),
                boxes = listOf(spanBox(0, 2)),
                vertical = false,
                immersionState = ImmersionState.KNOWN,
                isOneTarget = false,
                charBoxes = charBoxesFor(0, 2),
            ),
            OverlayWord(
                word = ParsedWord("静か", 3, 5, "静か", "しずか", senses = listOf(Sense(listOf("adj-na"), listOf("quiet"))), status = WordStatus.LEARNING),
                boxes = listOf(spanBox(3, 5)),
                vertical = false,
                immersionState = ImmersionState.LEARNING,
                isOneTarget = false,
                charBoxes = charBoxesFor(3, 5),
            ),
            OverlayWord(
                word = ParsedWord("窓", 6, 7, "窓", "まど", senses = listOf(Sense(listOf("n"), listOf("window"))), status = WordStatus.KNOWN),
                boxes = listOf(spanBox(6, 7)),
                vertical = false,
                immersionState = ImmersionState.KNOWN,
                isOneTarget = false,
                charBoxes = charBoxesFor(6, 7),
            ),
            OverlayWord(
                word = ParsedWord("外", 8, 9, "外", "そと", senses = listOf(Sense(listOf("n"), listOf("outside"))), status = WordStatus.KNOWN),
                boxes = listOf(spanBox(8, 9)),
                vertical = false,
                immersionState = ImmersionState.KNOWN,
                isOneTarget = false,
                charBoxes = charBoxesFor(8, 9),
            ),
            OverlayWord(
                word = sampleTargetWord(),
                boxes = listOf(spanBox(10, 16)),
                vertical = false,
                immersionState = ImmersionState.UNKNOWN,
                isOneTarget = true,
                charBoxes = charBoxesFor(10, 16),
            ),
        )

        val lowConfChar = OverlayChar(
            line = 0,
            index = 6,
            box = spanBox(6, 7),
            lowConfidence = true,
            corrected = false,
        )
        cw.setContent(words, listOf(lowConfChar))
        return cw
    }

    private fun buildPopulatedToolbar(ctx: Context, boxRect: Rect): OverlayToolbar {
        val tb = OverlayToolbar(
            ctx = ctx,
            callbacks = object : OverlayToolbarCallbacks {
                override fun onToggleAutoRescan() {}
                override fun onToggleFreeze() {}
                override fun onFocusOneTarget() {}
                override fun onSpeakSentence() {}
                override fun onExplainSentence() {}
                override fun onOpenSentenceLog() {}
            },
        )
        tb.updateAutoRescan(enabled = true, state = RescanState.IDLE)
        tb.updateFreeze(false)
        tb.updateSpeaking(false)
        tb.updateComprehension(
            ComprehensionSnapshot(
                totalLookupable = 8,
                knownOrIgnoredCount = 6,
                learningCount = 1,
                unknownCount = 1,
                comprehensionPct = 88,
                isOneTarget = true,
                oneTargetWord = sampleTargetWord(),
            ),
        )
        tb.updateLogCount(12)
        tb.show(boxRect)
        return tb
    }

    private fun createMiniThumbnailJpeg(): ByteArray {
        val b = Bitmap.createBitmap(160, 100, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawColor(0xFF1A2238.toInt())
        c.drawRect(8f, 56f, 152f, 92f, Paint().apply { color = 0xCC0D111A.toInt() })
        c.drawText("静かに窓の外を", 14f, 80f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 15f })
        val out = ByteArrayOutputStream()
        b.compress(Bitmap.CompressFormat.JPEG, 85, out)
        return out.toByteArray()
    }

    private fun seedCardCache(w: ParsedWord, info: CardInfo) {
        val field = CardCache::class.java.getDeclaredField("cache").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val lru = field.get(CardCache) as android.util.LruCache<String, CardInfo>
        val key = "${w.lemma}\u0000${w.reading}\u0000${w.meta["entries"].orEmpty()}"
        lru.put(key, info)
    }

    private fun phoneSizePx(ctx: Context): Pair<Int, Int> {
        val dm = ctx.resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    private fun dp(ctx: Context, value: Int): Int =
        (value * ctx.resources.displayMetrics.density).toInt()

    private fun settleUi(activity: Activity, rounds: Int = 5) {
        val (w, h) = phoneSizePx(activity)
        val decor = activity.window.decorView
        repeat(rounds) {
            Thread.sleep(60)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            decor.measure(
                View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
            )
            decor.layout(0, 0, w, h)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private fun settleLooper(rounds: Int = 5) {
        repeat(rounds) {
            Thread.sleep(50)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun saveActivity(activity: Activity, filename: String) {
        val (w, h) = phoneSizePx(activity)
        val decor = activity.window.decorView
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
        )
        decor.layout(0, 0, w, h)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val bgColor = if ((activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES) {
            0xFF15181D.toInt()
        } else {
            Palette.PAPER
        }
        canvas.drawColor(bgColor)
        decor.draw(canvas)
        saveBitmap(bmp, filename)
    }

    private fun drawViewAt(canvas: Canvas, view: View, left: Int, top: Int, width: Int, height: Int) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, width, height)
        canvas.save()
        canvas.translate(left.toFloat(), top.toFloat())
        view.draw(canvas)
        canvas.restore()
    }

    private fun saveBitmap(bmp: Bitmap, filename: String) {
        val outFile = File(QA_SCREENSHOTS_DIR, filename)
        FileOutputStream(outFile).use { fos ->
            assertTrue("PNG compression failed for $filename", bmp.compress(Bitmap.CompressFormat.PNG, 100, fos))
        }
        assertTrue("Screenshot missing or empty: ${outFile.absolutePath}", outFile.length() > 1_000L)
    }

    private fun <T : View> findFirst(root: View, clazz: Class<T>): T? {
        if (clazz.isInstance(root)) return clazz.cast(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findFirst(root.getChildAt(i), clazz)?.let { return it }
            }
        }
        return null
    }

    private fun findViewByText(root: View, text: String): View? {
        if (root is android.widget.TextView && root.text?.toString() == text) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findViewByText(root.getChildAt(i), text)?.let { return it }
            }
        }
        return null
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> getField(obj: Any, name: String): T {
        val f = obj.javaClass.getDeclaredField(name).apply { isAccessible = true }
        return f.get(obj) as T
    }

    private fun setField(obj: Any, name: String, value: Any?) {
        val f = obj.javaClass.getDeclaredField(name).apply { isAccessible = true }
        f.set(obj, value)
    }
}
