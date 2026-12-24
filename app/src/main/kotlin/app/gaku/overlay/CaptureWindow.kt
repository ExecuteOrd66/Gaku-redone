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
    private val furiTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Palette.NIGHT_INK
        textSize = context.dp(9.5f)
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }
    private val lowConf = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = context.dp(1.2f); color = 0xFFFFC107.toInt()
        pathEffect = DashPathEffect(floatArrayOf(context.dp(2f), context.dp(2f)), 0f)
    }
    private val corrected = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = context.dp(1.2f); color = 0xFF00E5FF.toInt() }
    private val guide = Paint().apply { color = 0x80FF4081.toInt(); strokeWidth = context.dp(1f) }

    var words: List<OverlayWord> = emptyList(); private set
    var chars: List<OverlayChar> = emptyList(); private set
    private var capturing = false
    private var frozen = false
    private var busyAlpha = 1f
    private var busyAnim: ValueAnimator? = null
    private var mode = 0 // 0 none, 1 move, 2 resize
    private var downRawX = 0f; private var downRawY = 0f
    private var startX = 0; private var startY = 0; private var startW = 0; private var startH = 0
    private var snappedV = false; private var snappedH = false
    private val minSize = context.dpi(40)
    private val gripR = context.dp(14f)
    private val furiRect = RectF()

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
        if (b) busyAnim = ValueAnimator.ofFloat(1f, 0.25f).apply {
            duration = 450; repeatMode = ValueAnimator.REVERSE; repeatCount = ValueAnimator.INFINITE
            addUpdateListener { busyAlpha = it.animatedValue as Float; invalidate() }
            start()
        }
        invalidate()
    }

    fun setContent(words: List<OverlayWord>, chars: List<OverlayChar>) {
        this.words = words; this.chars = chars; invalidate()
    }

    fun clearContent() = setContent(emptyList(), emptyList())

    // ---------------------------------------------------------------------------------------------- drawing

    override fun onDraw(canvas: Canvas) {
        if (capturing) return // the screenshot must not contain our chrome
        val w = width.toFloat(); val h = height.toFloat()
        val half = border.strokeWidth / 2
        canvas.drawRect(0f, 0f, w, h, fill)
        border.alpha = (busyAlpha * 255).toInt()
        canvas.drawRect(half, half, w - half, h - half, border)
        // grips
        grip.alpha = 200
        val gi = gripR * 0.75f
        canvas.drawCircle(gi, gi, gripR * 0.6f, grip)
        canvas.drawCircle(w - gi, h - gi, gripR * 0.6f, grip)
        if (snappedV) canvas.drawLine(w / 2, 0f, w / 2, h, guide)
        if (snappedH) canvas.drawLine(0f, h / 2, w, h / 2, guide)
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
                    if (ow.vertical) canvas.drawLine(b.right + gap, b.top + gap, b.right + gap, b.bottom - gap, wordPaint)
                    else canvas.drawLine(b.left + gap, b.bottom + gap, b.right - gap, b.bottom + gap, wordPaint)
                }
            }
            if (furiMode != FuriganaMode.OFF && shouldDrawFurigana(ow, furiMode)) {
                drawFurigana(canvas, ow)
            }
        }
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

    private fun drawFurigana(canvas: Canvas, ow: OverlayWord) {
        val b = ow.boxes.firstOrNull() ?: return
        val reading = ow.word.reading.take(10)
        val tw = furiTextPaint.measureText(reading)
        val fm = furiTextPaint.fontMetrics
        val th = fm.descent - fm.ascent
        val padH = context.dp(3f)
        val padV = context.dp(1f)
        val cx = b.centerX().coerceIn(tw / 2f + padH + 2f, max(tw / 2f + padH + 2f, width - tw / 2f - padH - 2f))
        val bottom = (b.top - context.dp(1.5f)).coerceAtLeast(th + padV * 2f + 2f)
        val top = bottom - th - padV * 2f
        furiRect.set(cx - tw / 2f - padH, top, cx + tw / 2f + padH, bottom)
        canvas.drawRoundRect(furiRect, context.dp(4f), context.dp(4f), furiBgPaint)
        canvas.drawText(reading, cx, bottom - padV - fm.descent, furiTextPaint)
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
            listener.onWordTap(w)
            return true
        }
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (wordAt(e.x, e.y) == null) listener.onEmptyTap()
            return true
        }
        override fun onLongPress(e: MotionEvent) {
            val c = charAt(e.x, e.y)
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            if (c != null) listener.onCharLongPress(c)
            else { beginDrag(1, e); listener.onLongPressEmpty() }
        }
    })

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
        listener.onDragStateChanged(true)
        listener.onBoxChanged(false)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.pointerCount >= 3 && e.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            listener.onThreeFingerTap(); return true
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                mode = 0
                val reach = gripR * 2.2f
                if (hypot(e.x, e.y) < reach) beginDrag(1, e)
                else if (hypot(width - e.x, height - e.y) < reach) beginDrag(2, e)
            }
            MotionEvent.ACTION_MOVE -> if (mode != 0) {
                val dx = (e.rawX - downRawX).toInt(); val dy = (e.rawY - downRawY).toInt()
                if (mode == 1) { params.x = startX + dx; params.y = startY + dy; snap() }
                else { params.width = max(minSize, startW + dx); params.height = max(minSize, startH + dy) }
                clampToScreen()
                Overlay.update(wm, this, params)
                listener.onBoxMoved()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (mode != 0) {
                val moved = abs(e.rawX - downRawX) + abs(e.rawY - downRawY) > context.dp(6f)
                mode = 0; snappedV = false; snappedH = false
                persist()
                invalidate()
                listener.onDragStateChanged(false)
                listener.onBoxMoved()
                if (moved) listener.onBoxChanged(true)
                return true
            }
        }
        if (mode != 0) return true
        return detector.onTouchEvent(e)
    }

    private fun snap() {
        snappedV = false; snappedH = false
        if (!settings.snapEnabled) return
        val (sw, sh) = Overlay.screenSize(context)
        val t = context.dpi(14)
        val cx = params.x + params.width / 2; val cy = params.y + params.height / 2
        if (abs(cx - sw / 2) < t) { params.x = sw / 2 - params.width / 2; snappedV = true }
        if (abs(cy - sh / 2) < t) { params.y = sh / 2 - params.height / 2; snappedH = true }
        if (abs(params.x) < t) params.x = 0
        if (abs(params.x + params.width - sw) < t) params.x = sw - params.width
        if (abs(params.y) < t) params.y = 0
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
        /** Converts an OCR box (crop pixel coords) to local view coords given the crop's screen origin. */
        fun toLocal(b: Box, cropLeft: Int, cropTop: Int, view: Rect, scaleX: Float = 1f, scaleY: Float = 1f) =
            RectF(b.left / scaleX + cropLeft - view.left, b.top / scaleY + cropTop - view.top, b.right / scaleX + cropLeft - view.left, b.bottom / scaleY + cropTop - view.top)
    }
}
