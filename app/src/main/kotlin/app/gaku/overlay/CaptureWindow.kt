package app.gaku.overlay

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import app.gaku.FuriganaMode
import app.gaku.Settings
import app.gaku.engine.ImmersionState
import app.gaku.model.Box
import app.gaku.model.Kana
import app.gaku.model.ParsedWord
import app.gaku.ui.Palette
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** Word drawn on the overlay: boxes are in this window's local pixel coordinates. */
class OverlayWord(
    val word: ParsedWord,
    val boxes: List<RectF>,
    val vertical: Boolean,
    val immersionState: ImmersionState = ImmersionState.fromWordStatus(word.status),
    val isOneTarget: Boolean = false,
    val charBoxes: List<RectF> = emptyList(),
    val lineIndex: Int = 0,
)

class OverlayChar(val line: Int, val index: Int, val box: RectF, val lowConfidence: Boolean, val corrected: Boolean)

interface CaptureListener {
    fun onDoubleTap()
    fun onWordTap(w: OverlayWord)
    fun onCharLongPress(c: OverlayChar)
    fun onEmptyTap()
    fun onLongPressEmpty()
    fun onBoxChanged(fromUser: Boolean)
    fun onThreeFingerTap()
    fun onDragStateChanged(dragging: Boolean) {}
    fun onBoxMoved() {}
}

/**
 * The ROI box. A tight overlay window (never full-screen) so touches outside it reach the underlying app.
 * Top-left grip = move, bottom-right grip = resize, double tap = OCR, tap word = popup, long-press char = candidates,
 * long-press empty area = move mode + preset bar, three-finger tap = stop.
 *
 * Upgraded with:
 * - Migaku 5-State underline colors (Vermilion Unknown, Kin Learning, Matcha Known, Indigo Tracked, Grey Ignored)
 * - Subtle 1T (i+1) spotlight glow on the single unknown word in a 1T sentence
 * - Progressive Furigana overlay (Off / Unknown+Learning Only / All Kanji)
 */
@SuppressLint("ViewConstructor")
class CaptureWindow(context: Context, private val settings: Settings, private val listener: CaptureListener) : View(context) {

    private val wm = context.getSystemService(WindowManager::class.java)
    val params: WindowManager.LayoutParams
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fill = Paint()
    private val grip = Paint(Paint.ANTI_ALIAS_FLAG)
    private val wordPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = context.dp(2.5f); strokeCap = Paint.Cap.ROUND }
    private val oneTargetGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x33D4A017
    }
    private val oneTargetStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dp(1.5f)
        color = Palette.KIN
    }
    private val furiBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xCC15181D.toInt()
    }
    private val furiStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dp(1f)
    }
    private val furiTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Palette.NIGHT_INK
        textSize = context.dp(9.5f)
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }
    var activeLineIndex: Int = 0; private set
    var activeWordIndex: Int = 0; private set

    fun setActiveLine(line: Int) {
        if (activeLineIndex != line) {
            activeLineIndex = line
            activeWordIndex = 0
            invalidate()
        }
    }

    // Joycon & Word Cursor Navigation
    private var joyconCenterX = 0f
    private var joyconCenterY = 0f
    private val joyconRadius = context.dp(26f) // 52dp diameter
    private val joyconTouchReach = joyconRadius + context.dp(14f)
    private var joyconTouching = false
    private var joyconDownX = 0f
    private var joyconDownY = 0f
    private var joyconPuckX = 0f
    private var joyconPuckY = 0f
    private var joyconDragTotal = 0f
    private var joyconStepAccumulatorY = 0f
    private var joyconStepAccumulatorX = 0f

    // Joycon Paints
    private val joyconBasePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x44101423 // dark translucent glass
    }
    private val joyconStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dp(1.2f)
        color = 0x60FFFFFF
    }
    private val joyconPuckPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x883949AB.toInt() // indigo puck fill
    }
    private val joyconPuckStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dp(1.2f)
        color = 0xAAFFFFFF.toInt()
    }
    private val joyconTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xDDFFFFFF.toInt()
        textSize = context.dp(9f)
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }
    private val joyconSmallTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xDDFFFFFF.toInt()
        textSize = context.dp(7.5f)
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }
    private val cursorBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x2E3949AB // subtle cursor fill
    }
    private val cursorStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dp(2f)
        color = 0xD08C9EFF.toInt() // luminous cursor glow
    }
    private val cursorRect = RectF()

    fun getLines(): List<Int> {
        val lineList = words.map { it.lineIndex }.distinct().sorted()
        return if (lineList.isNotEmpty()) lineList else chars.map { it.line }.distinct().sorted()
    }

    fun getWordsOnLine(lineIdx: Int): List<OverlayWord> {
        val lineWords = words.filter { it.lineIndex == lineIdx && it.word.isLookupable && it.boxes.isNotEmpty() }
        val isVert = words.any { it.vertical }
        return if (isVert) {
            lineWords.sortedBy { it.boxes.first().top }
        } else {
            lineWords.sortedBy { it.boxes.first().left }
        }
    }

    fun getFocusedWord(): OverlayWord? {
        val onLine = getWordsOnLine(activeLineIndex)
        return onLine.getOrNull(activeWordIndex) ?: onLine.firstOrNull() ?: words.firstOrNull { it.word.isLookupable }
    }

    fun stepActiveLine(delta: Int) {
        val lines = getLines()
        if (lines.isEmpty()) return
        val currentPos = lines.indexOf(activeLineIndex).coerceAtLeast(0)
        val nextPos = (currentPos + delta).coerceIn(0, lines.size - 1)
        if (nextPos != currentPos) {
            activeLineIndex = lines[nextPos]
            activeWordIndex = 0
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            invalidate()
        }
    }

    fun stepActiveWord(delta: Int) {
        val onLine = getWordsOnLine(activeLineIndex)
        if (onLine.isEmpty()) return
        val nextWordIdx = (activeWordIndex + delta).coerceIn(0, onLine.size - 1)
        if (nextWordIdx != activeWordIndex) {
            activeWordIndex = nextWordIdx
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            invalidate()
        }
    }

    private val lowConf = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = context.dp(1.2f); color = 0xFFFFC107.toInt()
        pathEffect = DashPathEffect(floatArrayOf(context.dp(2f), context.dp(2f)), 0f)
    }
    private val corrected = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = context.dp(1.2f); color = 0xFF00E5FF.toInt() }
    private val guide = Paint().apply { color = 0x80FF4081.toInt(); strokeWidth = context.dp(1f) }

    var words: List<OverlayWord> = emptyList(); private set
    var chars: List<OverlayChar> = emptyList(); private set
    private var wordRubySegments: List<List<RubySegment>> = emptyList()
    private var capturing = false
    private var frozen = false
    private var busyAlpha = 1f
    private var busyAnim: ValueAnimator? = null
    private var mode = 0 // 0 none, 1 move, 2 resize
    private var downRawX = 0f; private var downRawY = 0f
    private var startX = 0; private var startY = 0; private var startW = 0; private var startH = 0
    private var snappedV = false; private var snappedH = false
    private var snapGuideX = 0f; private var snapGuideY = 0f
    private val minSize = context.dpi(40)

    // Sleek, minimal corner handles that do not obstruct text or game content
    private val cornerHandleRadius = context.dp(3.5f)
    private val cornerHandlePad = context.dp(4.5f)
    private val touchReach = context.dp(22f)

    // Detected text bounding boxes from previous scan for edge snapping
    private val lastScanWordBoxes = ArrayList<RectF>()
    private val lastScanLineBoxes = ArrayList<RectF>()

    // Snappy tap-and-hold timeout (reduced from Android default 500ms to feel responsive)
    private val snappyLongPressMs = 230L
    private var longPressTriggered = false
    private var lastDownX = 0f
    private var lastDownY = 0f
    private var lastDownEvent: MotionEvent? = null
    private val longPressRunnable = Runnable {
        longPressTriggered = true
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        val c = charAt(lastDownX, lastDownY)
        if (c != null) {
            listener.onCharLongPress(c)
        } else {
            lastDownEvent?.let { beginDrag(1, it) }
            listener.onLongPressEmpty()
        }
    }

    private val furiRect = RectF()
    private val kanjiRect = RectF()
    private val rubyRectPool = ArrayList<RectF>(16)
    private var drawnRubyCount = 0

    init {
        val (sw, sh) = Overlay.screenSize(context)
        val w = if (settings.boxW > 0) settings.boxW else context.dpi(320)
        val h = if (settings.boxH > 0) settings.boxH else context.dpi(90)
        params = Overlay.params(w, h)
        params.x = if (settings.boxX >= 0) settings.boxX else sw / 2 - w / 2
        params.y = if (settings.boxY >= 0) settings.boxY else sh / 4 - h / 2
        clampToScreen()
        applyStyle()
    }

    fun applyStyle() {
        val baseColor = if (frozen) 0xFF42A5F5.toInt() else settings.borderColor
        border.color = baseColor
        border.strokeWidth = context.dp(settings.borderThicknessDp.toFloat())
        fill.color = (baseColor and 0x00FFFFFF) or 0x14000000
        grip.color = baseColor
        invalidate()
    }

    fun setFrozen(f: Boolean) {
        if (frozen == f) return
        frozen = f
        applyStyle()
    }

    val borderInset: Int get() = (border.strokeWidth).toInt() + 1

    fun show() { if (!suppressed) Overlay.add(wm, this, params) }
    /** True while one of Gaku's own screens is in front: the box would only get in the way. */
    var suppressed = false
        set(v) { field = v; if (v) { clearContent(); hide() } }
    fun hide() { Overlay.remove(wm, this) }

    /** Inner (content) rect in screen coordinates, excluding the border. */
    fun innerScreenRect(): Rect {
        val r = Overlay.screenRect(this)
        val i = borderInset
        return Rect(r.left + i, r.top + i, r.right - i, r.bottom - i)
    }

    fun setCapturing(c: Boolean) { capturing = c; invalidate() }

    fun setBusy(b: Boolean) {
        busyAnim?.cancel(); busyAlpha = 1f
        if (b) busyAnim = ValueAnimator.ofFloat(1f, 0.45f).apply {
            duration = 450; repeatMode = ValueAnimator.REVERSE; repeatCount = ValueAnimator.INFINITE
            addUpdateListener { busyAlpha = it.animatedValue as Float; invalidate() }
            start()
        }
        invalidate()
    }

    fun setContent(words: List<OverlayWord>, chars: List<OverlayChar>) {
        this.words = words
        this.chars = chars
        this.wordRubySegments = words.map { ow ->
            if (ow.word.reading.isNotEmpty() && Kana.hasKanji(ow.word.surface)) {
                RubyAligner.align(ow.word.surface, ow.word.lemma, ow.word.reading, ow.word.pitchAccents, dark = true)
            } else {
                emptyList()
            }
        }
        // Record screen-coordinate bounding boxes of detected words and lines for snap grid logic
        if (words.isNotEmpty()) {
            val lines = words.map { it.lineIndex }.distinct().sorted()
            if (activeLineIndex !in lines) {
                activeLineIndex = lines.firstOrNull() ?: 0
            }
            activeWordIndex = 0
            lastScanWordBoxes.clear()
            lastScanLineBoxes.clear()
            val winRect = Overlay.screenRect(this)
            for (ow in words) {
                for (b in ow.boxes) {
                    lastScanWordBoxes.add(RectF(b.left + winRect.left, b.top + winRect.top, b.right + winRect.left, b.bottom + winRect.top))
                }
            }
            val isVert = words.any { it.vertical }
            val sorted = if (isVert) {
                lastScanWordBoxes.sortedWith(compareBy({ it.centerX() }, { it.top }))
            } else {
                lastScanWordBoxes.sortedWith(compareBy({ it.centerY() }, { it.left }))
            }
            val clusters = ArrayList<RectF>()
            for (b in sorted) {
                val match = clusters.firstOrNull { line ->
                    if (isVert) abs(line.centerX() - b.centerX()) < context.dp(14f)
                    else abs(line.centerY() - b.centerY()) < context.dp(14f)
                }
                if (match != null) match.union(b) else clusters.add(RectF(b))
            }
            lastScanLineBoxes.addAll(clusters)
        }
        invalidate()
    }

    fun clearContent() = setContent(emptyList(), emptyList())

    // ---------------------------------------------------------------------------------------------- drawing

    private fun drawCornerHandles(canvas: Canvas, w: Float, h: Float) {
        grip.alpha = (busyAlpha * 255).toInt().coerceAtLeast(180)
        val pad = cornerHandlePad
        val r = cornerHandleRadius
        // Top-left (move grip) & Bottom-right (resize grip)
        canvas.drawCircle(pad, pad, r, grip)
        canvas.drawCircle(w - pad, h - pad, r, grip)
        // Subtle accent corner dots at top-right and bottom-left to frame the crop region cleanly
        grip.alpha = (grip.alpha * 0.5f).toInt()
        canvas.drawCircle(w - pad, pad, r * 0.85f, grip)
        canvas.drawCircle(pad, h - pad, r * 0.85f, grip)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val half = border.strokeWidth / 2

        // Keep crop frame and corners visible during active OCR scan
        border.alpha = (busyAlpha * 255).toInt().coerceAtLeast(120)
        canvas.drawRect(half, half, w - half, h - half, border)

        // Sleek, shrunk corner handles/circles
        drawCornerHandles(canvas, w, h)

        // Do not draw chrome fills, guides, or text overlays into media projection capture
        if (capturing) return

        canvas.drawRect(0f, 0f, w, h, fill)

        // Edge guide lines aligned to text lines / regions
        if (snappedV) canvas.drawLine(snapGuideX, 0f, snapGuideX, h, guide)
        if (snappedH) canvas.drawLine(0f, snapGuideY, w, snapGuideY, guide)

        // characters needing attention
        for (c in chars) {
            if (c.corrected) canvas.drawRect(c.box, corrected)
            else if (c.lowConfidence) canvas.drawRect(c.box, lowConf)
        }
        val showUnderlines = settings.underlineWords
        val furiMode = settings.furiganaMode
        val show1TGlow = settings.showOneTargetGlow
        val gap = context.dp(1.5f)
        val glowPad = context.dp(2f)

        // Pass 1: 1T spotlight glow and 5-state underlines
        for (ow in words) {
            if (!ow.word.isLookupable || ow.boxes.isEmpty()) continue
            if (show1TGlow && ow.isOneTarget) {
                for (b in ow.boxes) {
                    furiRect.set(b.left - glowPad, b.top - glowPad, b.right + glowPad, b.bottom + glowPad)
                    canvas.drawRoundRect(furiRect, context.dp(4f), context.dp(4f), oneTargetGlowPaint)
                    canvas.drawRoundRect(furiRect, context.dp(4f), context.dp(4f), oneTargetStrokePaint)
                }
            }
            if (showUnderlines) {
                wordPaint.color = ow.immersionState.underlineColor
                wordPaint.alpha = when (ow.immersionState) {
                    ImmersionState.KNOWN -> 110
                    ImmersionState.IGNORED -> 85
                    else -> 240
                }
                for (b in ow.boxes) {
                    // In tategaki, keep status underline on the left so right-side ruby never collides.
                    if (ow.vertical) canvas.drawLine(b.left - gap, b.top + gap, b.left - gap, b.bottom - gap, wordPaint)
                    else canvas.drawLine(b.left + gap, b.bottom + gap, b.right - gap, b.bottom + gap, wordPaint)
                }
            }
        }

        // Pass 1.5: Experimental raster text pitch accent recoloring with glyph shrink
        if (settings.experimentalRasterPitchRecolor) {
            RubyAligner.drawRasterPitchRecoloring(canvas, words, furiTextPaint)
        }

        // Pass 1.8: Luminous cursor highlight for the active Joycon focused word
        val focusedWord = getFocusedWord()
        if (focusedWord != null && focusedWord.boxes.isNotEmpty()) {
            val cPad = context.dp(2f)
            for (b in focusedWord.boxes) {
                cursorRect.set(b.left - cPad, b.top - cPad, b.right + cPad, b.bottom + cPad)
                canvas.drawRoundRect(cursorRect, context.dp(4f), context.dp(4f), cursorBoxPaint)
                canvas.drawRoundRect(cursorRect, context.dp(4f), context.dp(4f), cursorStrokePaint)
            }
        }

        // Pass 2: Precision kanji-aligned furigana on top of chrome/underlines with anti-collision & pitch accent
        if (furiMode != FuriganaMode.OFF) {
            drawnRubyCount = 0
            val lineBounds = chars.groupBy { it.line }.mapValues { (_, cl) ->
                RectF(cl.minOf { it.box.left }, cl.minOf { it.box.top }, cl.maxOf { it.box.right }, cl.maxOf { it.box.bottom })
            }
            val isMultiLine = lineBounds.size > 1
            for (idx in words.indices) {
                val ow = words[idx]
                if (!ow.word.isLookupable || ow.boxes.isEmpty()) continue
                if (!shouldDrawFurigana(ow, furiMode)) continue
                // Single active-line furigana focus: only the line selected via joycon / tap displays furigana
                if (settings.activeLineFuriganaFocus && isMultiLine && ow.lineIndex != activeLineIndex) continue
                val segs = wordRubySegments.getOrElse(idx) {
                    RubyAligner.align(ow.word.surface, ow.word.lemma, ow.word.reading, ow.word.pitchAccents, dark = true)
                }
                if (segs.isNotEmpty()) {
                    val lineIdx = ow.lineIndex
                    val lineAbove = if (isMultiLine) {
                        lineBounds.filter { (li, b) -> li != lineIdx && b.bottom <= ow.boxes.first().top + context.dp(4f) }
                            .values.maxByOrNull { it.bottom }
                    } else null
                    val lineRight = if (isMultiLine && ow.vertical) {
                        lineBounds.filter { (li, b) -> li != lineIdx && b.left >= ow.boxes.first().right - context.dp(4f) }
                            .values.minByOrNull { it.left }
                    } else null

                    val constraint = SpacingConstraint(
                        hasLineAbove = lineAbove != null,
                        lineAboveBottom = lineAbove?.bottom ?: Float.NEGATIVE_INFINITY,
                        hasLineRight = lineRight != null,
                        lineRightLeft = lineRight?.left ?: Float.POSITIVE_INFINITY,
                        isActiveLine = (!isMultiLine || lineIdx == activeLineIndex || !settings.activeLineFuriganaFocus),
                        isDense = isMultiLine,
                    )
                    drawFurigana(canvas, ow, segs, show1TGlow && ow.isOneTarget, constraint)
                }
            }
        }

        // Pass 3: Edge-docked Virtual Joycon / Digital Scroll Wheel
        drawJoycon(canvas, w, h)
    }

    private fun shouldDrawFurigana(ow: OverlayWord, mode: FuriganaMode): Boolean {
        val rd = ow.word.reading
        if (rd.isEmpty() || rd == ow.word.surface || !Kana.hasKanji(ow.word.surface)) return false
        return when (mode) {
            FuriganaMode.OFF -> false
            FuriganaMode.ALL -> true
            FuriganaMode.UNKNOWN_AND_LEARNING ->
                ow.immersionState == ImmersionState.UNKNOWN ||
                    ow.immersionState == ImmersionState.LEARNING ||
                    ow.immersionState == ImmersionState.TRACKED
        }
    }

    private fun drawFurigana(
        canvas: Canvas,
        ow: OverlayWord,
        segments: List<RubySegment>,
        hasOneTargetGlow: Boolean,
        constraint: SpacingConstraint,
    ) {
        val wordBox = ow.boxes.firstOrNull() ?: return
        for (seg in segments) {
            if (!resolveKanjiRect(ow, wordBox, seg, kanjiRect)) continue
            if (ow.vertical) {
                drawVerticalRuby(canvas, kanjiRect, seg, hasOneTargetGlow, constraint)
            } else {
                drawHorizontalRuby(canvas, kanjiRect, seg, hasOneTargetGlow, constraint)
            }
        }
    }

    /**
     * Resolves the exact target kanji bounding rect in local view coordinates for [seg].
     * Unions exact per-character OCR boxes when available; otherwise slices [wordBox] proportionally
     * along the text axis using `[seg.startCharIdx, seg.endCharIdxExclusive)`.
     */
    private fun resolveKanjiRect(
        ow: OverlayWord,
        wordBox: RectF,
        seg: RubySegment,
        out: RectF,
    ): Boolean {
        val start = seg.startCharIdx
        val end = seg.endCharIdxExclusive
        if (start < 0 || end <= start) return false

        val cb = ow.charBoxes
        if (cb.size >= end) {
            val first = cb[start]
            out.set(first)
            for (i in start + 1 until end) {
                val c = cb[i]
                // Guard against line-wrapped kanji runs spanning two separate visual lines
                val sameLine = if (ow.vertical) {
                    abs(c.centerX() - first.centerX()) <= max(first.width(), 1f) * 0.85f
                } else {
                    abs(c.centerY() - first.centerY()) <= max(first.height(), 1f) * 0.85f
                }
                if (sameLine) out.union(c) else break
            }
            return true
        }

        val totalChars = ow.word.surface.length.coerceAtLeast(1)
        val f0 = (start.toFloat() / totalChars).coerceIn(0f, 1f)
        val f1 = (end.toFloat() / totalChars).coerceIn(f0, 1f)
        if (f1 <= f0) return false
        if (ow.vertical) {
            out.set(
                wordBox.left,
                wordBox.top + wordBox.height() * f0,
                wordBox.right,
                wordBox.top + wordBox.height() * f1,
            )
        } else {
            out.set(
                wordBox.left + wordBox.width() * f0,
                wordBox.top,
                wordBox.left + wordBox.width() * f1,
                wordBox.bottom,
            )
        }
        return true
    }

    private fun drawHorizontalRuby(
        canvas: Canvas,
        target: RectF,
        seg: RubySegment,
        hasOneTargetGlow: Boolean,
        constraint: SpacingConstraint,
    ) {
        val reading = seg.ruby.take(12)
        if (reading.isEmpty()) return

        // User-controlled character font size calculation (typically 33% to 50%)
        val charHeight = max(target.height(), context.dp(12f))
        val targetTextSize = (charHeight * settings.furiganaScale).coerceIn(context.dp(5.5f), context.dp(16f))
        furiTextPaint.textSize = targetTextSize

        // Color ruby text and pill outline according to pitch accent category
        val pColor = if (seg.pitchColor != 0 && settings.furiganaPitchColors) seg.pitchColor else Palette.NIGHT_INK
        furiTextPaint.color = pColor
        furiStrokePaint.color = if (seg.pitchColor != 0 && settings.furiganaPitchColors) {
            (seg.pitchColor and 0x00FFFFFF) or 0x66000000
        } else 0

        val tw = furiTextPaint.measureText(reading)
        val fm = furiTextPaint.fontMetrics
        val th = fm.descent - fm.ascent
        val padH = context.dp(2.5f)
        val padV = context.dp(0.8f)
        val pillW = tw + padH * 2f
        val pillH = th + padV * 2f

        // Prevent ruby badges from blocking text line above in multi-line dense sentences
        if (!RubyAligner.shouldRenderRuby(target, false, constraint, pillH, pillW, context.dp(2f))) {
            return
        }

        val margin = borderInset.toFloat() + context.dp(1.5f)
        val minLeft = margin
        val maxLeft = (width - margin - pillW).coerceAtLeast(minLeft)

        val extraGlowGap = if (hasOneTargetGlow) context.dp(2f) else 0f
        val effectiveTargetTop = target.top - extraGlowGap
        val (top, bottom) = RubyAligner.clampHorizontalRubyTop(effectiveTargetTop, pillH, constraint, context.dp(1.2f))

        var left = (target.centerX() - pillW / 2f).coerceIn(minLeft, maxLeft)
        val minGap = context.dp(2f)
        // Horizontal anti-collision against previously drawn pills on the same row
        var adjusted = true
        var guard = 0
        while (adjusted && guard < 8) {
            adjusted = false
            guard++
            for (i in 0 until drawnRubyCount) {
                val prev = rubyRectPool[i]
                val verticalOverlap = top < prev.bottom && bottom > prev.top
                if (verticalOverlap && left < prev.right + minGap && left + pillW > prev.left - minGap) {
                    val shifted = (prev.right + minGap).coerceAtMost(maxLeft)
                    if (shifted > left + 0.5f) {
                        left = shifted
                        adjusted = true
                    }
                }
            }
        }

        val right = left + pillW
        furiRect.set(left, top, right, bottom)
        canvas.drawRoundRect(furiRect, context.dp(3.5f), context.dp(3.5f), furiBgPaint)
        if (furiStrokePaint.color != 0) {
            canvas.drawRoundRect(furiRect, context.dp(3.5f), context.dp(3.5f), furiStrokePaint)
        }
        canvas.drawText(reading, (left + right) / 2f, bottom - padV - fm.descent, furiTextPaint)
        recordDrawnRuby(left, top, right, bottom)
    }

    private fun drawVerticalRuby(
        canvas: Canvas,
        target: RectF,
        seg: RubySegment,
        hasOneTargetGlow: Boolean,
        constraint: SpacingConstraint,
    ) {
        val reading = seg.ruby.take(12)
        if (reading.isEmpty()) return

        // User-controlled character font size calculation (typically 33% to 50%)
        val charWidth = max(target.width(), context.dp(12f))
        val targetTextSize = (charWidth * settings.furiganaScale).coerceIn(context.dp(5.5f), context.dp(16f))
        furiTextPaint.textSize = targetTextSize

        // Color ruby text and pill outline according to pitch accent category
        val pColor = if (seg.pitchColor != 0 && settings.furiganaPitchColors) seg.pitchColor else Palette.NIGHT_INK
        furiTextPaint.color = pColor
        furiStrokePaint.color = if (seg.pitchColor != 0 && settings.furiganaPitchColors) {
            (seg.pitchColor and 0x00FFFFFF) or 0x66000000
        } else 0

        val fm = furiTextPaint.fontMetrics
        val charStep = furiTextPaint.textSize * 1.08f
        var maxCharW = 0f
        for (i in reading.indices) {
            val w = furiTextPaint.measureText(reading, i, i + 1)
            if (w > maxCharW) maxCharW = w
        }
        val padH = context.dp(1.8f)
        val padV = context.dp(1.8f)
        val pillW = maxCharW + padH * 2f
        val pillH = charStep * reading.length + padV * 2f

        // Prevent ruby badges from blocking adjacent line in vertical dense text
        if (!RubyAligner.shouldRenderRuby(target, true, constraint, pillH, pillW, context.dp(2f))) {
            return
        }

        val margin = borderInset.toFloat() + context.dp(1.5f)
        val extraGlowGap = if (hasOneTargetGlow) context.dp(2f) else 0f
        val effectiveTargetRight = target.right + extraGlowGap
        val (left, right) = RubyAligner.clampVerticalRubyLeft(effectiveTargetRight, pillW, constraint, context.dp(1.2f))

        val minTop = margin
        val maxTop = (height - margin - pillH).coerceAtLeast(minTop)
        var top = (target.centerY() - pillH / 2f).coerceIn(minTop, maxTop)
        val minGap = context.dp(2f)
        // Vertical anti-collision against previously drawn pills in the same column
        var adjusted = true
        var guard = 0
        while (adjusted && guard < 8) {
            adjusted = false
            guard++
            for (i in 0 until drawnRubyCount) {
                val prev = rubyRectPool[i]
                val horizontalOverlap = left < prev.right && right > prev.left
                if (horizontalOverlap && top < prev.bottom + minGap && top + pillH > prev.top - minGap) {
                    val shifted = (prev.bottom + minGap).coerceAtMost(maxTop)
                    if (shifted > top + 0.5f) {
                        top = shifted
                        adjusted = true
                    }
                }
            }
        }

        val bottom = top + pillH
        furiRect.set(left, top, right, bottom)
        canvas.drawRoundRect(furiRect, context.dp(3.5f), context.dp(3.5f), furiBgPaint)
        if (furiStrokePaint.color != 0) {
            canvas.drawRoundRect(furiRect, context.dp(3.5f), context.dp(3.5f), furiStrokePaint)
        }

        val cx = (left + right) / 2f
        val midOffset = (fm.ascent + fm.descent) / 2f
        for (i in reading.indices) {
            val ch = reading[i]
            val cellCy = top + padV + charStep * (i + 0.5f)
            val baseline = cellCy - midOffset
            if (ch == 'ー' || ch == '〜') {
                canvas.save()
                canvas.rotate(90f, cx, cellCy)
                canvas.drawText(reading, i, i + 1, cx, baseline, furiTextPaint)
                canvas.restore()
            } else {
                canvas.drawText(reading, i, i + 1, cx, baseline, furiTextPaint)
            }
        }
        recordDrawnRuby(left, top, right, bottom)
    }

    private fun drawJoycon(canvas: Canvas, w: Float, h: Float) {
        if (!settings.joyconEnabled) return
        val margin = context.dp(8f)
        val cx = if (settings.joyconEdge == "left") joyconRadius + margin else w - joyconRadius - margin
        val cy = (h * 0.5f).coerceIn(joyconRadius + margin, h - joyconRadius - margin)
        joyconCenterX = cx
        joyconCenterY = cy

        val alpha = if (joyconTouching) 220 else if (words.isNotEmpty()) 110 else 55
        joyconBasePaint.alpha = (alpha * 0.5f).toInt()
        joyconStrokePaint.alpha = alpha
        joyconPuckPaint.alpha = (alpha * 0.85f).toInt()
        joyconPuckStrokePaint.alpha = alpha
        joyconTextPaint.alpha = alpha

        // Base dial
        canvas.drawCircle(cx, cy, joyconRadius, joyconBasePaint)
        canvas.drawCircle(cx, cy, joyconRadius, joyconStrokePaint)

        // Directional arrows
        val arrOffset = joyconRadius * 0.65f
        canvas.drawText("▲", cx, cy - arrOffset + context.dp(3f), joyconTextPaint)
        canvas.drawText("▼", cx, cy + arrOffset + context.dp(3f), joyconTextPaint)
        canvas.drawText("◀", cx - arrOffset, cy + context.dp(3f), joyconTextPaint)
        canvas.drawText("▶", cx + arrOffset, cy + context.dp(3f), joyconTextPaint)

        // Active line badge if multi-line text
        val lines = getLines()
        if (lines.size > 1) {
            val lineNum = (lines.indexOf(activeLineIndex) + 1).coerceAtLeast(1)
            val lineBadge = "L$lineNum/${lines.size}"
            joyconSmallTextPaint.alpha = alpha
            canvas.drawText(lineBadge, cx, cy - joyconRadius - context.dp(2f), joyconSmallTextPaint)
        }

        // Dynamic deflecting center puck
        val px = cx + joyconPuckX
        val py = cy + joyconPuckY
        canvas.drawCircle(px, py, context.dp(9.5f), joyconPuckPaint)
        canvas.drawCircle(px, py, context.dp(9.5f), joyconPuckStrokePaint)
        canvas.drawText("⌖", px, py + context.dp(3f), joyconTextPaint)
    }

    private fun recordDrawnRuby(left: Float, top: Float, right: Float, bottom: Float) {
        if (drawnRubyCount < rubyRectPool.size) {
            rubyRectPool[drawnRubyCount].set(left, top, right, bottom)
        } else {
            rubyRectPool.add(RectF(left, top, right, bottom))
        }
        drawnRubyCount++
    }

    // ---------------------------------------------------------------------------------------------- touch

    private val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onDoubleTap(e: MotionEvent): Boolean { listener.onDoubleTap(); return true }
        // Word taps fire on finger-up: waiting for onSingleTapConfirmed adds the double-tap timeout (300 ms+, longer on
        // some OEM builds) to every lookup. A double-tap on a word still runs OCR (which closes the popup).
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            val w = wordAt(e.x, e.y) ?: return false
            TapLatency.tap(e.downTime, e.eventTime)
            setActiveLine(w.lineIndex)
            val onLine = getWordsOnLine(w.lineIndex)
            val idx = onLine.indexOf(w)
            if (idx >= 0) activeWordIndex = idx
            listener.onWordTap(w)
            return true
        }
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (wordAt(e.x, e.y) == null) listener.onEmptyTap()
            return true
        }
    }).apply {
        // Disabled standard 500ms longpress in favor of snappy 230ms tap-and-hold
        setIsLongpressEnabled(false)
    }

    fun wordAt(x: Float, y: Float): OverlayWord? {
        val slop = context.dp(4f)
        return words.firstOrNull { ow -> ow.word.isLookupable && ow.boxes.any { RectF(it).apply { inset(-slop, -slop) }.contains(x, y) } }
    }

    fun charAt(x: Float, y: Float): OverlayChar? =
        chars.firstOrNull { it.box.contains(x, y) } ?: chars.minByOrNull { hypot(it.box.centerX() - x, it.box.centerY() - y) }
            ?.takeIf { hypot(it.box.centerX() - x, it.box.centerY() - y) < context.dp(24f) }

    private fun beginDrag(m: Int, e: MotionEvent) {
        mode = m; downRawX = e.rawX; downRawY = e.rawY
        startX = params.x; startY = params.y; startW = params.width; startH = params.height
        clearContent()
        onDragStateChangedListener?.invoke(true)
        listener.onDragStateChanged(true)
        listener.onBoxChanged(false)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.pointerCount >= 3 && e.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            removeCallbacks(longPressRunnable)
            listener.onThreeFingerTap(); return true
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                mode = 0
                longPressTriggered = false
                lastDownX = e.x; lastDownY = e.y
                lastDownEvent?.recycle()
                lastDownEvent = MotionEvent.obtain(e)

                val joyconDist = hypot(e.x - joyconCenterX, e.y - joyconCenterY)
                if (settings.joyconEnabled && joyconDist <= joyconTouchReach) {
                    mode = 3 // Joycon Mode
                    joyconTouching = true
                    joyconDownX = e.x; joyconDownY = e.y
                    joyconPuckX = 0f; joyconPuckY = 0f
                    joyconDragTotal = 0f
                    joyconStepAccumulatorY = 0f
                    joyconStepAccumulatorX = 0f
                    invalidate()
                    return true
                }

                if (hypot(e.x, e.y) < touchReach) beginDrag(1, e)
                else if (hypot(width - e.x, height - e.y) < touchReach) beginDrag(2, e)
                else {
                    postDelayed(longPressRunnable, snappyLongPressMs)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (mode == 3) {
                    val dx = e.x - joyconDownX
                    val dy = e.y - joyconDownY
                    joyconDragTotal += hypot(e.x - lastDownX, e.y - lastDownY)
                    lastDownX = e.x; lastDownY = e.y

                    joyconPuckX = dx.coerceIn(-context.dp(12f), context.dp(12f))
                    joyconPuckY = dy.coerceIn(-context.dp(12f), context.dp(12f))

                    val isVert = words.any { it.vertical }
                    val stepY = context.dp(18f)
                    val stepX = context.dp(16f)

                    joyconStepAccumulatorY += dy
                    joyconDownY = e.y
                    if (joyconStepAccumulatorY <= -stepY) {
                        if (isVert) stepActiveWord(-1) else stepActiveLine(-1)
                        joyconStepAccumulatorY = 0f
                    } else if (joyconStepAccumulatorY >= stepY) {
                        if (isVert) stepActiveWord(+1) else stepActiveLine(+1)
                        joyconStepAccumulatorY = 0f
                    }

                    joyconStepAccumulatorX += dx
                    joyconDownX = e.x
                    if (joyconStepAccumulatorX >= stepX) {
                        if (isVert) stepActiveLine(-1) else stepActiveWord(+1)
                        joyconStepAccumulatorX = 0f
                    } else if (joyconStepAccumulatorX <= -stepX) {
                        if (isVert) stepActiveLine(+1) else stepActiveWord(-1)
                        joyconStepAccumulatorX = 0f
                    }
                    invalidate()
                    return true
                }

                if (hypot(e.x - lastDownX, e.y - lastDownY) > context.dp(6f)) {
                    removeCallbacks(longPressRunnable)
                }
                if (mode != 0) {
                    val dx = (e.rawX - downRawX).toInt(); val dy = (e.rawY - downRawY).toInt()
                    if (mode == 1) {
                        params.x = startX + dx; params.y = startY + dy
                        snap()
                    } else if (mode == 2) {
                        params.width = max(minSize, startW + dx); params.height = max(minSize, startH + dy)
                        snapResize()
                    }
                    clampToScreen()
                    Overlay.update(wm, this, params)
                    listener.onBoxMoved()
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressRunnable)
                lastDownEvent?.recycle()
                lastDownEvent = null

                if (mode == 3) {
                    mode = 0
                    joyconTouching = false
                    joyconPuckX = 0f; joyconPuckY = 0f
                    if (joyconDragTotal < context.dp(8f)) {
                        // Instant lookup of focused word on quick tap
                        val focused = getFocusedWord()
                        if (focused != null) {
                            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            listener.onWordTap(focused)
                        }
                    }
                    invalidate()
                    return true
                }

                if (mode != 0) {
                    val moved = abs(e.rawX - downRawX) + abs(e.rawY - downRawY) > context.dp(6f)
                    mode = 0; snappedV = false; snappedH = false
                    persist()
                    invalidate()
                    onDragStateChangedListener?.invoke(false)
                    listener.onDragStateChanged(false)
                    listener.onBoxMoved()
                    if (moved) listener.onBoxChanged(true)
                    return true
                }
                if (longPressTriggered) return true
            }
        }
        if (mode != 0) return true
        return detector.onTouchEvent(e)
    }

    /**
     * Aligns scan box edges to detected text lines / bounding boxes from previous scan with padding.
     * Replaces center-snapping with text edge snapping.
     */
    private fun snap() {
        snappedV = false; snappedH = false
        if (!settings.snapEnabled) return

        val (sw, sh) = Overlay.screenSize(context)
        val threshold = context.dp(16f)
        val pad = context.dp(7f)

        val boxLeft = params.x.toFloat()
        val boxRight = (params.x + params.width).toFloat()
        val boxTop = params.y.toFloat()
        val boxBottom = (params.y + params.height).toFloat()

        val targets = if (lastScanLineBoxes.isNotEmpty()) lastScanLineBoxes else lastScanWordBoxes

        var bestSnapX: Int? = null
        var bestDiffX = threshold
        var guideX = 0f

        var bestSnapY: Int? = null
        var bestDiffY = threshold
        var guideY = 0f

        for (target in targets) {
            val targetLeft = target.left - pad
            val targetRight = target.right + pad
            val targetTop = target.top - pad
            val targetBottom = target.bottom + pad

            // Left edge alignment
            val dL = abs(boxLeft - targetLeft)
            if (dL < bestDiffX) {
                bestDiffX = dL
                bestSnapX = targetLeft.toInt()
                guideX = 0f
            }
            // Right edge alignment
            val dR = abs(boxRight - targetRight)
            if (dR < bestDiffX) {
                bestDiffX = dR
                bestSnapX = (targetRight - params.width).toInt()
                guideX = width.toFloat()
            }

            // Top edge alignment
            val dT = abs(boxTop - targetTop)
            if (dT < bestDiffY) {
                bestDiffY = dT
                bestSnapY = targetTop.toInt()
                guideY = 0f
            }
            // Bottom edge alignment
            val dB = abs(boxBottom - targetBottom)
            if (dB < bestDiffY) {
                bestDiffY = dB
                bestSnapY = (targetBottom - params.height).toInt()
                guideY = height.toFloat()
            }
        }

        if (bestSnapX != null) {
            params.x = bestSnapX
            snappedV = true
            snapGuideX = guideX
        }
        if (bestSnapY != null) {
            params.y = bestSnapY
            snappedH = true
            snapGuideY = guideY
        }

        // Screen edge snapping
        if (abs(params.x) < threshold) { params.x = 0; snappedV = true; snapGuideX = 0f }
        if (abs(params.x + params.width - sw) < threshold) { params.x = sw - params.width; snappedV = true; snapGuideX = width.toFloat() }
        if (abs(params.y) < threshold) { params.y = 0; snappedH = true; snapGuideY = 0f }
    }

    private fun snapResize() {
        snappedV = false; snappedH = false
        if (!settings.snapEnabled) return

        val threshold = context.dp(16f)
        val pad = context.dp(7f)

        val boxRight = (params.x + params.width).toFloat()
        val boxBottom = (params.y + params.height).toFloat()

        val targets = if (lastScanLineBoxes.isNotEmpty()) lastScanLineBoxes else lastScanWordBoxes

        for (target in targets) {
            val targetRight = target.right + pad
            val targetBottom = target.bottom + pad

            if (abs(boxRight - targetRight) < threshold) {
                params.width = (targetRight - params.x).toInt().coerceAtLeast(minSize)
                snappedV = true
                snapGuideX = width.toFloat()
            }
            if (abs(boxBottom - targetBottom) < threshold) {
                params.height = (targetBottom - params.y).toInt().coerceAtLeast(minSize)
                snappedH = true
                snapGuideY = height.toFloat()
            }
        }
    }

    fun clampToScreen() {
        val (sw, sh) = Overlay.screenSize(context)
        params.width = min(max(minSize, params.width), sw)
        params.height = min(max(minSize, params.height), sh)
        params.x = params.x.coerceIn(0, max(0, sw - params.width))
        params.y = params.y.coerceIn(0, max(0, sh - params.height))
    }

    fun applyPreset(wDp: Int, hDp: Int) {
        val (sw, sh) = Overlay.screenSize(context)
        params.width = context.dpi(wDp); params.height = context.dpi(hDp)
        params.x = sw / 2 - params.width / 2; params.y = sh / 2 - params.height / 2
        clampToScreen(); clearContent()
        Overlay.update(wm, this, params); persist()
        animate().alpha(0.3f).setDuration(150).withEndAction { animate().alpha(1f).setDuration(150) }
        listener.onBoxMoved()
        listener.onBoxChanged(true)
    }

    private fun persist() {
        settings.boxX = params.x; settings.boxY = params.y; settings.boxW = params.width; settings.boxH = params.height
    }

    companion object {
        var onDragStateChangedListener: ((Boolean) -> Unit)? = null

        /** Converts an OCR box (crop pixel coords) to local view coords given the crop's screen origin. */
        fun toLocal(b: Box, cropLeft: Int, cropTop: Int, view: Rect, scaleX: Float = 1f, scaleY: Float = 1f) =
            RectF(b.left / scaleX + cropLeft - view.left, b.top / scaleY + cropTop - view.top, b.right / scaleX + cropLeft - view.left, b.bottom / scaleY + cropTop - view.top)
    }
}
