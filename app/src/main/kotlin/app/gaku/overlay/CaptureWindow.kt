package app.gaku.overlay

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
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
import app.gaku.cards.Hatsuon
import app.gaku.engine.ImmersionState
import app.gaku.model.Box
import app.gaku.model.Kana
import app.gaku.model.ParsedWord
import app.gaku.ui.Palette
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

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

    // Raster text pitch accent recoloring layer
    private var rasterRecolorBitmap: Bitmap? = null
    private var rasterDestRect: RectF? = null
    private val rasterFallbackDestRect = RectF()
    private val rasterBitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    val hasRasterRecolor: Boolean
        get() = rasterRecolorBitmap?.let { !it.isRecycled } == true
    var backgroundBitmap: Bitmap? = null
        set(value) {
            if (field !== value) {
                field = value
                clearFuriStyleCache()
            }
        }

    // Reusable scratch buffers and per-content caches so repeated onDraw frames
    // (e.g. Joycon cursor movement) perform zero bitmap.getPixels() calls or allocations.
    private val furiFontMetrics = Paint.FontMetrics()
    private val mappedSampleBounds = IntArray(4)
    private val ovSampleBounds = IntArray(4)
    private var bgPixelScratch = IntArray(0)
    private var ovPixelScratch = IntArray(0)
    private var cachedLineBounds: Map<Int, RectF> = emptyMap()

    private val analysisCacheOccupied = BooleanArray(ANALYSIS_CACHE_CAPACITY)
    private val analysisCacheKeys = LongArray(ANALYSIS_CACHE_CAPACITY)
    private val analysisCacheValues = arrayOfNulls<OklabContrastEngine.CompositeAnalysis>(ANALYSIS_CACHE_CAPACITY)
    private var analysisCacheCount = 0

    private val styleCacheOccupied = BooleanArray(STYLE_CACHE_CAPACITY)
    private val styleCacheRx0 = IntArray(STYLE_CACHE_CAPACITY)
    private val styleCacheRy0 = IntArray(STYLE_CACHE_CAPACITY)
    private val styleCacheRx1 = IntArray(STYLE_CACHE_CAPACITY)
    private val styleCacheRy1 = IntArray(STYLE_CACHE_CAPACITY)
    private val styleCachePitchColor = IntArray(STYLE_CACHE_CAPACITY)
    private val styleCacheFlags = IntArray(STYLE_CACHE_CAPACITY)
    private val styleCacheValues = arrayOfNulls<OklabContrastEngine.PillStyle>(STYLE_CACHE_CAPACITY)
    private var styleCacheCount = 0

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

    fun getActiveLinePosition(): Int {
        val lines = getLines()
        val pos = lines.indexOf(activeLineIndex)
        return if (pos >= 0) pos + 1 else 1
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

    fun setContent(
        words: List<OverlayWord>,
        chars: List<OverlayChar>,
        recolorBmp: Bitmap? = null,
        backgroundBmp: Bitmap? = null,
        cropDestRect: RectF? = null,
    ) {
        this.words = words
        this.chars = chars
        if (this.rasterRecolorBitmap !== recolorBmp) {
            this.rasterRecolorBitmap?.let { if (!it.isRecycled) it.recycle() }
        }
        this.rasterRecolorBitmap = recolorBmp
        this.backgroundBitmap = backgroundBmp
        this.rasterDestRect = if (recolorBmp != null || backgroundBmp != null) cropDestRect?.let { RectF(it) } else null
        clearFuriStyleCache()
        this.wordRubySegments = words.map { ow ->
            if (ow.word.reading.isNotEmpty() && Kana.hasKanji(ow.word.surface)) {
                RubyAligner.align(ow.word.surface, ow.word.lemma, ow.word.reading, ow.word.pitchAccents, dark = true)
            } else {
                emptyList()
            }
        }
        this.cachedLineBounds = if (chars.isNotEmpty()) {
            val map = LinkedHashMap<Int, RectF>(4)
            for (c in chars) {
                val existing = map[c.line]
                if (existing != null) existing.union(c.box) else map[c.line] = RectF(c.box)
            }
            map
        } else if (words.isNotEmpty()) {
            val map = LinkedHashMap<Int, RectF>(4)
            for (ow in words) {
                for (b in ow.boxes) {
                    val existing = map[ow.lineIndex]
                    if (existing != null) existing.union(b) else map[ow.lineIndex] = RectF(b)
                }
            }
            map
        } else {
            emptyMap()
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

    /**
     * Replaces [words] in-place (e.g. after asynchronous imported-dictionary enrichment fills in
     * `word.definitions`) without resetting Joycon cursor state (`activeLineIndex`/`activeWordIndex`),
     * touching `rasterRecolorBitmap`/`backgroundBitmap`, clearing furigana caches, or triggering an
     * unnecessary redraw (`onDraw` does not render `word.definitions`).
     */
    fun updateWordsInPlace(words: List<OverlayWord>) {
        this.words = words
    }

    fun clearContent() {
        rasterRecolorBitmap?.let { if (!it.isRecycled) it.recycle() }
        rasterRecolorBitmap = null
        rasterDestRect = null
        backgroundBitmap = null
        clearFuriStyleCache()
        setContent(emptyList(), emptyList(), null, null, null)
    }

    /**
     * Immediately clears only the raster word pitch-recolor layer (leaving words, chars,
     * backgroundBitmap, underlines, and furigana intact) and invalidates cached furigana
     * background/pill styles so stale word pitch colours disappear on the next frame.
     */
    fun clearRasterRecolor() {
        val bmp = rasterRecolorBitmap ?: return
        rasterRecolorBitmap = null
        if (!bmp.isRecycled) bmp.recycle()
        clearFuriStyleCache()
        invalidate()
    }

    private fun clearFuriStyleCache() {
        if (analysisCacheCount > 0) {
            analysisCacheOccupied.fill(false)
            analysisCacheValues.fill(null)
            analysisCacheCount = 0
        }
        if (styleCacheCount > 0) {
            styleCacheOccupied.fill(false)
            styleCacheValues.fill(null)
            styleCacheCount = 0
        }
    }

    private fun packAnalysisKey(x0: Int, y0: Int, x1: Int, y1: Int, includeRecolor: Boolean): Long =
        (x0.toLong() and 0x7FFFL) or
            ((y0.toLong() and 0x7FFFL) shl 15) or
            ((x1.toLong() and 0x7FFFL) shl 30) or
            ((y1.toLong() and 0x7FFFL) shl 45) or
            (if (includeRecolor) 1L shl 60 else 0L)

    private fun analysisHash(key: Long): Int {
        var h = key xor (key ushr 33)
        h *= -49064778989728563L
        h = h xor (h ushr 33)
        return h.toInt() and (ANALYSIS_CACHE_CAPACITY - 1)
    }

    private fun lookupAnalysisCache(key: Long): OklabContrastEngine.CompositeAnalysis? {
        if (analysisCacheCount == 0) return null
        var slot = analysisHash(key)
        for (probe in 0 until ANALYSIS_CACHE_CAPACITY) {
            if (!analysisCacheOccupied[slot]) return null
            if (analysisCacheKeys[slot] == key) return analysisCacheValues[slot]
            slot = (slot + 1) and (ANALYSIS_CACHE_CAPACITY - 1)
        }
        return null
    }

    private fun storeAnalysisCache(key: Long, value: OklabContrastEngine.CompositeAnalysis) {
        if (analysisCacheCount >= ANALYSIS_CACHE_MAX_LOAD) {
            analysisCacheOccupied.fill(false)
            analysisCacheValues.fill(null)
            analysisCacheCount = 0
        }
        var slot = analysisHash(key)
        for (probe in 0 until ANALYSIS_CACHE_CAPACITY) {
            if (!analysisCacheOccupied[slot]) {
                analysisCacheOccupied[slot] = true
                analysisCacheKeys[slot] = key
                analysisCacheValues[slot] = value
                analysisCacheCount++
                return
            }
            if (analysisCacheKeys[slot] == key) {
                analysisCacheValues[slot] = value
                return
            }
            slot = (slot + 1) and (ANALYSIS_CACHE_CAPACITY - 1)
        }
    }

    private fun styleHash(rx0: Int, ry0: Int, rx1: Int, ry1: Int, pitchColor: Int, flags: Int): Int {
        var h = (rx0 * 73856093) xor (ry0 * 19349663) xor (rx1 * 83492791) xor (ry1 * 297121507)
        h = h xor (pitchColor * 31 + flags * 1315423911)
        h = h xor (h ushr 16)
        return h and (STYLE_CACHE_CAPACITY - 1)
    }

    private fun lookupStyleCache(
        rx0: Int,
        ry0: Int,
        rx1: Int,
        ry1: Int,
        pitchColor: Int,
        flags: Int,
    ): OklabContrastEngine.PillStyle? {
        if (styleCacheCount == 0) return null
        var slot = styleHash(rx0, ry0, rx1, ry1, pitchColor, flags)
        for (probe in 0 until STYLE_CACHE_CAPACITY) {
            if (!styleCacheOccupied[slot]) return null
            if (styleCacheRx0[slot] == rx0 &&
                styleCacheRy0[slot] == ry0 &&
                styleCacheRx1[slot] == rx1 &&
                styleCacheRy1[slot] == ry1 &&
                styleCachePitchColor[slot] == pitchColor &&
                styleCacheFlags[slot] == flags
            ) {
                return styleCacheValues[slot]
            }
            slot = (slot + 1) and (STYLE_CACHE_CAPACITY - 1)
        }
        return null
    }

    private fun storeStyleCache(
        rx0: Int,
        ry0: Int,
        rx1: Int,
        ry1: Int,
        pitchColor: Int,
        flags: Int,
        style: OklabContrastEngine.PillStyle,
    ) {
        if (styleCacheCount >= STYLE_CACHE_MAX_LOAD) {
            styleCacheOccupied.fill(false)
            styleCacheValues.fill(null)
            styleCacheCount = 0
        }
        var slot = styleHash(rx0, ry0, rx1, ry1, pitchColor, flags)
        for (probe in 0 until STYLE_CACHE_CAPACITY) {
            if (!styleCacheOccupied[slot]) {
                styleCacheOccupied[slot] = true
                styleCacheRx0[slot] = rx0
                styleCacheRy0[slot] = ry0
                styleCacheRx1[slot] = rx1
                styleCacheRy1[slot] = ry1
                styleCachePitchColor[slot] = pitchColor
                styleCacheFlags[slot] = flags
                styleCacheValues[slot] = style
                styleCacheCount++
                return
            }
            if (styleCacheRx0[slot] == rx0 &&
                styleCacheRy0[slot] == ry0 &&
                styleCacheRx1[slot] == rx1 &&
                styleCacheRy1[slot] == ry1 &&
                styleCachePitchColor[slot] == pitchColor &&
                styleCacheFlags[slot] == flags
            ) {
                styleCacheValues[slot] = style
                return
            }
            slot = (slot + 1) and (STYLE_CACHE_CAPACITY - 1)
        }
    }

    private fun resolveRasterDestRect(bmp: Bitmap): RectF {
        rasterDestRect?.let { return it }
        val inset = borderInset.toFloat()
        rasterFallbackDestRect.set(inset, inset, inset + bmp.width, inset + bmp.height)
        return rasterFallbackDestRect
    }

    private fun analyzeFuriBackground(region: RectF): OklabContrastEngine.CompositeAnalysis {
        val bgBmp = backgroundBitmap?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
        val ovBmp = if (settings.experimentalRasterPitchRecolor) {
            rasterRecolorBitmap?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
        } else {
            null
        }
        if (bgBmp == null && ovBmp == null) return DEFAULT_COMPOSITE_ANALYSIS

        val refBmp = bgBmp ?: ovBmp!!
        val dst = resolveRasterDestRect(refBmp)
        if (!mapViewRectToBitmapRect(
                viewLeft = region.left,
                viewTop = region.top,
                viewRight = region.right,
                viewBottom = region.bottom,
                destLeft = dst.left,
                destTop = dst.top,
                destRight = dst.right,
                destBottom = dst.bottom,
                bmpWidth = refBmp.width,
                bmpHeight = refBmp.height,
                out = mappedSampleBounds,
            )
        ) {
            return DEFAULT_COMPOSITE_ANALYSIS
        }

        val x0 = mappedSampleBounds[0]
        val y0 = mappedSampleBounds[1]
        val x1 = mappedSampleBounds[2]
        val y1 = mappedSampleBounds[3]
        val w = x1 - x0
        val h = y1 - y0
        val count = w * h
        if (count <= 0) return DEFAULT_COMPOSITE_ANALYSIS

        val includeRecolor = ovBmp != null
        val canCache = x1 <= 0x7FFF && y1 <= 0x7FFF
        val cacheKey = if (canCache) packAnalysisKey(x0, y0, x1, y1, includeRecolor) else 0L
        if (canCache) {
            lookupAnalysisCache(cacheKey)?.let { return it }
        }

        val result = if (bgBmp != null) {
            if (bgPixelScratch.size < count) bgPixelScratch = IntArray(count)
            bgBmp.getPixels(bgPixelScratch, 0, w, x0, y0, w, h)

            if (ovBmp != null) {
                if (ovBmp.width == bgBmp.width && ovBmp.height == bgBmp.height) {
                    if (ovPixelScratch.size < count) ovPixelScratch = IntArray(count)
                    ovBmp.getPixels(ovPixelScratch, 0, w, x0, y0, w, h)
                    OklabContrastEngine.analyzeCompositedPixels(bgPixelScratch, ovPixelScratch, 0, count)
                } else {
                    val ovDst = resolveRasterDestRect(ovBmp)
                    if (mapViewRectToBitmapRect(
                            viewLeft = region.left,
                            viewTop = region.top,
                            viewRight = region.right,
                            viewBottom = region.bottom,
                            destLeft = ovDst.left,
                            destTop = ovDst.top,
                            destRight = ovDst.right,
                            destBottom = ovDst.bottom,
                            bmpWidth = ovBmp.width,
                            bmpHeight = ovBmp.height,
                            out = ovSampleBounds,
                        )
                    ) {
                        val ox0 = ovSampleBounds[0]
                        val oy0 = ovSampleBounds[1]
                        val ow = ovSampleBounds[2] - ox0
                        val oh = ovSampleBounds[3] - oy0
                        val oCount = ow * oh
                        if (oCount > 0) {
                            if (ovPixelScratch.size < oCount) ovPixelScratch = IntArray(oCount)
                            ovBmp.getPixels(ovPixelScratch, 0, ow, ox0, oy0, ow, oh)
                            OklabContrastEngine.analyzeCompositedRegions(
                                bgPixels = bgPixelScratch,
                                bgW = w,
                                bgH = h,
                                overlayPixels = ovPixelScratch,
                                ovW = ow,
                                ovH = oh,
                            )
                        } else {
                            OklabContrastEngine.analyzeCompositedPixels(bgPixelScratch, null, 0, count)
                        }
                    } else {
                        OklabContrastEngine.analyzeCompositedPixels(bgPixelScratch, null, 0, count)
                    }
                }
            } else {
                OklabContrastEngine.analyzeCompositedPixels(bgPixelScratch, null, 0, count)
            }
        } else {
            if (ovPixelScratch.size < count) ovPixelScratch = IntArray(count)
            ovBmp!!.getPixels(ovPixelScratch, 0, w, x0, y0, w, h)
            if (bgPixelScratch.size < count) bgPixelScratch = IntArray(count)
            bgPixelScratch.fill(OklabContrastEngine.DEFAULT_DARK_PILL_BG, 0, count)
            OklabContrastEngine.analyzeCompositedPixels(bgPixelScratch, ovPixelScratch, 0, count)
        }

        if (canCache) {
            storeAnalysisCache(cacheKey, result)
        }
        return result
    }

    private fun resolvePillStyle(
        region: RectF,
        seg: RubySegment,
        forceComplex: Boolean,
    ): OklabContrastEngine.PillStyle {
        val pColor = if (settings.furiganaPitchColors) seg.pitchColor else 0
        val pPattern = if (settings.furiganaPitchColors) seg.pitchPattern else Hatsuon.Pattern.UNKNOWN
        val includeRecolor = settings.experimentalRasterPitchRecolor && hasRasterRecolor
        val flags = (pPattern.ordinal shl 2) or
            (if (includeRecolor) 2 else 0) or
            (if (forceComplex) 1 else 0)

        val rx0 = region.left.roundToInt()
        val ry0 = region.top.roundToInt()
        val rx1 = region.right.roundToInt()
        val ry1 = region.bottom.roundToInt()

        lookupStyleCache(rx0, ry0, rx1, ry1, pColor, flags)?.let { return it }

        val analysis = analyzeFuriBackground(region)
        val effectiveStats = if (forceComplex || analysis.hasOverlayPixels) {
            analysis.stats.copy(
                sigma = max(analysis.stats.sigma, OklabContrastEngine.COMPLEXITY_SIGMA_THRESHOLD),
            )
        } else {
            analysis.stats
        }
        val style = OklabContrastEngine.computePillStyle(
            stats = effectiveStats,
            pitchColor = pColor,
            pitchPattern = pPattern,
            dark = true,
            density = context.resources.displayMetrics.density,
        )
        storeStyleCache(rx0, ry0, rx1, ry1, pColor, flags, style)
        return style
    }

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

        // Pass 1.5: Experimental pure raster text pitch accent recoloring on captured pixels
        if (settings.experimentalRasterPitchRecolor) {
            rasterRecolorBitmap?.let { bmp ->
                if (!bmp.isRecycled) {
                    canvas.drawBitmap(bmp, null, resolveRasterDestRect(bmp), rasterBitmapPaint)
                }
            }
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
            val lineBounds = cachedLineBounds
            val isMultiLine = lineBounds.size > 1
            val adjacentSlop = context.dp(4f)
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
                    val firstBox = ow.boxes.first()
                    var lineAboveBottom = Float.NEGATIVE_INFINITY
                    var hasLineAbove = false
                    var lineRightLeft = Float.POSITIVE_INFINITY
                    var hasLineRight = false
                    if (isMultiLine) {
                        if (!ow.vertical) {
                            val topLimit = firstBox.top + adjacentSlop
                            for ((li, b) in lineBounds) {
                                if (li != lineIdx && b.bottom <= topLimit && (!hasLineAbove || b.bottom > lineAboveBottom)) {
                                    hasLineAbove = true
                                    lineAboveBottom = b.bottom
                                }
                            }
                        } else {
                            val rightLimit = firstBox.right - adjacentSlop
                            for ((li, b) in lineBounds) {
                                if (li != lineIdx && b.left >= rightLimit && (!hasLineRight || b.left < lineRightLeft)) {
                                    hasLineRight = true
                                    lineRightLeft = b.left
                                }
                            }
                        }
                    }

                    val constraint = SpacingConstraint(
                        hasLineAbove = hasLineAbove,
                        lineAboveBottom = lineAboveBottom,
                        hasLineRight = hasLineRight,
                        lineRightLeft = lineRightLeft,
                        isActiveLine = (!isMultiLine || lineIdx == activeLineIndex || !settings.activeLineFuriganaFocus),
                        isDense = isMultiLine,
                    )
                    drawFurigana(canvas, ow, segs, show1TGlow && ow.isOneTarget, constraint)
                }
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
        val baseTextSize = (charHeight * settings.furiganaScale).coerceIn(context.dp(5.5f), context.dp(16f))
        val padH = context.dp(2.5f)
        val padV = context.dp(0.8f)
        val minMargin = context.dp(1.2f)
        val topEdgePad = context.dp(1f)
        val extraGlowGap = if (hasOneTargetGlow) context.dp(2f) else 0f
        val effectiveTargetTop = target.top - extraGlowGap

        furiTextPaint.textSize = baseTextSize
        furiTextPaint.getFontMetrics(furiFontMetrics)
        val basePillH = (furiFontMetrics.descent - furiFontMetrics.ascent) + padV * 2f

        // Modestly compact only if the readable floor fits cleanly inside the gap without touching
        // the line above; otherwise keep full size & full pillH so active-line furigana has a full
        // solid backing cleanly masking the overlapped edge of the inactive line above.
        val minReadableTextSize = context.dp(6.5f)
        val resolvedTextSize = if (constraint.hasLineAbove) {
            val avail = (effectiveTargetTop - minMargin) - (constraint.lineAboveBottom + minMargin)
            RubyAligner.resolveCompactTextSize(
                baseTextSize = baseTextSize,
                basePillThickness = basePillH,
                padTotal = padV * 2f,
                availableSpace = avail,
                minReadableTextSize = minReadableTextSize,
                compactRatio = 0.72f,
                keepCompactedIfStillOverflowing = false,
            ) { size ->
                furiTextPaint.textSize = size
                furiTextPaint.getFontMetrics(furiFontMetrics)
                (furiFontMetrics.descent - furiFontMetrics.ascent) + padV * 2f
            }
        } else {
            // Top canvas edge guard: compact slightly if it fits above target without clipping y < 0.
            val availTop = (effectiveTargetTop - minMargin) - topEdgePad
            RubyAligner.resolveCompactTextSize(
                baseTextSize = baseTextSize,
                basePillThickness = basePillH,
                padTotal = padV * 2f,
                availableSpace = availTop,
                minReadableTextSize = minReadableTextSize,
                compactRatio = 0.72f,
                keepCompactedIfStillOverflowing = true,
            ) { size ->
                furiTextPaint.textSize = size
                furiTextPaint.getFontMetrics(furiFontMetrics)
                (furiFontMetrics.descent - furiFontMetrics.ascent) + padV * 2f
            }
        }

        furiTextPaint.textSize = resolvedTextSize
        furiTextPaint.getFontMetrics(furiFontMetrics)
        val tw = furiTextPaint.measureText(reading)
        val th = furiFontMetrics.descent - furiFontMetrics.ascent
        val pillW = tw + padH * 2f
        val pillH = th + padV * 2f

        // Prevent ruby badges from blocking text line above in multi-line dense sentences
        if (!RubyAligner.shouldRenderRuby(target, false, constraint, pillH, pillW, context.dp(2f))) {
            return
        }

        val margin = borderInset.toFloat() + context.dp(1.5f)
        val minLeft = margin
        val maxLeft = (width - margin - pillW).coerceAtLeast(minLeft)

        val (top, bottom) = RubyAligner.clampHorizontalRubyTop(
            targetTop = effectiveTargetTop,
            pillH = pillH,
            constraint = constraint,
            minMargin = minMargin,
            minTop = topEdgePad,
        )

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

        // Adaptive high-contrast styling via OklabContrastEngine (compositing pitch recolor layer
        // and elevating complexity whenever the pill overlaps an adjacent line or target strokes).
        val overlapsAdjacentLine = constraint.hasLineAbove && top < constraint.lineAboveBottom + minMargin
        val overlapsTarget = bottom > target.top
        val pillStyle = resolvePillStyle(
            region = furiRect,
            seg = seg,
            forceComplex = overlapsAdjacentLine || overlapsTarget,
        )

        furiBgPaint.color = pillStyle.bgColor
        furiStrokePaint.color = pillStyle.borderColor
        furiStrokePaint.strokeWidth = pillStyle.borderWidth
        furiTextPaint.color = pillStyle.textColor
        if (pillStyle.hasHalo) {
            furiTextPaint.setShadowLayer(pillStyle.haloRadius, 0f, 0f, pillStyle.haloColor)
        } else {
            furiTextPaint.clearShadowLayer()
        }

        canvas.drawRoundRect(furiRect, context.dp(3.5f), context.dp(3.5f), furiBgPaint)
        if (pillStyle.borderColor != 0) {
            canvas.drawRoundRect(furiRect, context.dp(3.5f), context.dp(3.5f), furiStrokePaint)
        }
        canvas.drawText(reading, (left + right) / 2f, bottom - padV - furiFontMetrics.descent, furiTextPaint)
        furiTextPaint.clearShadowLayer()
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
        val baseTextSize = (charWidth * settings.furiganaScale).coerceIn(context.dp(5.5f), context.dp(16f))
        val padH = context.dp(1.8f)
        val padV = context.dp(1.8f)
        val minMargin = context.dp(1.2f)
        val rightEdgePad = context.dp(1f)
        val extraGlowGap = if (hasOneTargetGlow) context.dp(2f) else 0f
        val effectiveTargetRight = target.right + extraGlowGap

        furiTextPaint.textSize = baseTextSize
        var baseMaxCharW = 0f
        for (i in reading.indices) {
            val cw = furiTextPaint.measureText(reading, i, i + 1)
            if (cw > baseMaxCharW) baseMaxCharW = cw
        }
        val basePillW = baseMaxCharW + padH * 2f

        val minReadableTextSize = context.dp(6.5f)
        val resolvedTextSize = if (constraint.hasLineRight) {
            val avail = (constraint.lineRightLeft - minMargin) - (effectiveTargetRight + minMargin)
            RubyAligner.resolveCompactTextSize(
                baseTextSize = baseTextSize,
                basePillThickness = basePillW,
                padTotal = padH * 2f,
                availableSpace = avail,
                minReadableTextSize = minReadableTextSize,
                compactRatio = 0.72f,
                keepCompactedIfStillOverflowing = false,
            ) { size ->
                furiTextPaint.textSize = size
                var maxW = 0f
                for (i in reading.indices) {
                    val cw = furiTextPaint.measureText(reading, i, i + 1)
                    if (cw > maxW) maxW = cw
                }
                maxW + padH * 2f
            }
        } else if (width > 0) {
            val availRight = (width - rightEdgePad) - (effectiveTargetRight + minMargin)
            RubyAligner.resolveCompactTextSize(
                baseTextSize = baseTextSize,
                basePillThickness = basePillW,
                padTotal = padH * 2f,
                availableSpace = availRight,
                minReadableTextSize = minReadableTextSize,
                compactRatio = 0.72f,
                keepCompactedIfStillOverflowing = true,
            ) { size ->
                furiTextPaint.textSize = size
                var maxW = 0f
                for (i in reading.indices) {
                    val cw = furiTextPaint.measureText(reading, i, i + 1)
                    if (cw > maxW) maxW = cw
                }
                maxW + padH * 2f
            }
        } else {
            baseTextSize
        }

        furiTextPaint.textSize = resolvedTextSize
        furiTextPaint.getFontMetrics(furiFontMetrics)
        val charStep = resolvedTextSize * 1.08f
        var maxCharW = 0f
        for (i in reading.indices) {
            val cw = furiTextPaint.measureText(reading, i, i + 1)
            if (cw > maxCharW) maxCharW = cw
        }
        val pillW = maxCharW + padH * 2f
        val pillH = charStep * reading.length + padV * 2f

        // Prevent ruby badges from blocking adjacent line in vertical dense text
        if (!RubyAligner.shouldRenderRuby(target, true, constraint, pillH, pillW, context.dp(2f))) {
            return
        }

        val margin = borderInset.toFloat() + context.dp(1.5f)
        val maxCanvasRight = if (width > 0) width - rightEdgePad else Float.POSITIVE_INFINITY
        val (left, right) = RubyAligner.clampVerticalRubyLeft(
            targetRight = effectiveTargetRight,
            pillW = pillW,
            constraint = constraint,
            minMargin = minMargin,
            maxRight = maxCanvasRight,
        )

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

        // Adaptive high-contrast styling via OklabContrastEngine (compositing pitch recolor layer
        // and elevating complexity whenever the pill overlaps an adjacent column or target strokes).
        val overlapsAdjacentColumn = constraint.hasLineRight && right > constraint.lineRightLeft - minMargin
        val overlapsTarget = left < target.right
        val pillStyle = resolvePillStyle(
            region = furiRect,
            seg = seg,
            forceComplex = overlapsAdjacentColumn || overlapsTarget,
        )

        furiBgPaint.color = pillStyle.bgColor
        furiStrokePaint.color = pillStyle.borderColor
        furiStrokePaint.strokeWidth = pillStyle.borderWidth
        furiTextPaint.color = pillStyle.textColor
        if (pillStyle.hasHalo) {
            furiTextPaint.setShadowLayer(pillStyle.haloRadius, 0f, 0f, pillStyle.haloColor)
        } else {
            furiTextPaint.clearShadowLayer()
        }

        canvas.drawRoundRect(furiRect, context.dp(3.5f), context.dp(3.5f), furiBgPaint)
        if (pillStyle.borderColor != 0) {
            canvas.drawRoundRect(furiRect, context.dp(3.5f), context.dp(3.5f), furiStrokePaint)
        }

        val cx = (left + right) / 2f
        val midOffset = (furiFontMetrics.ascent + furiFontMetrics.descent) / 2f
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
        furiTextPaint.clearShadowLayer()
        recordDrawnRuby(left, top, right, bottom)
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

                if (hypot(e.x, e.y) < touchReach) beginDrag(1, e)
                else if (hypot(width - e.x, height - e.y) < touchReach) beginDrag(2, e)
                else {
                    postDelayed(longPressRunnable, snappyLongPressMs)
                }
            }
            MotionEvent.ACTION_MOVE -> {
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
        private const val ANALYSIS_CACHE_CAPACITY = 128
        private const val ANALYSIS_CACHE_MAX_LOAD = 96
        private const val STYLE_CACHE_CAPACITY = 256
        private const val STYLE_CACHE_MAX_LOAD = 192

        private val DEFAULT_COMPOSITE_ANALYSIS = OklabContrastEngine.CompositeAnalysis(
            stats = OklabContrastEngine.BackgroundStats(0.208f, 0f, true),
            hasOverlayPixels = false,
        )

        var onDragStateChangedListener: ((Boolean) -> Unit)? = null

        /** Converts an OCR box (crop pixel coords) to local view coords given the crop's exact float screen origin. */
        fun toLocal(b: Box, cropLeft: Float, cropTop: Float, view: Rect, scaleX: Float = 1f, scaleY: Float = 1f) =
            RectF(
                b.left / scaleX + cropLeft - view.left,
                b.top / scaleY + cropTop - view.top,
                b.right / scaleX + cropLeft - view.left,
                b.bottom / scaleY + cropTop - view.top,
            )

        /** Converts an OCR box (crop pixel coords) to local view coords given the crop's screen origin. */
        fun toLocal(b: Box, cropLeft: Int, cropTop: Int, view: Rect, scaleX: Float = 1f, scaleY: Float = 1f) =
            toLocal(b, cropLeft.toFloat(), cropTop.toFloat(), view, scaleX, scaleY)
    }
}

/**
 * Computes the clipped capture-bitmap crop bounds `[left, top, right, bottom]` from a CaptureWindow's
 * screen bounds, its border inset, capture scale `(scaleX, scaleY)`, and full capture frame dimensions.
 */
internal fun computeCropBounds(
    viewLeft: Int,
    viewTop: Int,
    viewRight: Int,
    viewBottom: Int,
    borderInset: Int,
    scaleX: Float,
    scaleY: Float,
    fullWidth: Int,
    fullHeight: Int,
): IntArray {
    val cLeft = ((viewLeft + borderInset) * scaleX).roundToInt().coerceIn(0, fullWidth)
    val cTop = ((viewTop + borderInset) * scaleY).roundToInt().coerceIn(0, fullHeight)
    val cRight = ((viewRight - borderInset) * scaleX).roundToInt().coerceIn(0, fullWidth)
    val cBottom = ((viewBottom - borderInset) * scaleY).roundToInt().coerceIn(0, fullHeight)
    return intArrayOf(cLeft, cTop, cRight, cBottom)
}

/**
 * Computes the view-local destination rectangle `[left, top, right, bottom]` where a crop bitmap
 * (and its 1:1 raster pitch overlay) must be drawn inside `CaptureWindow` so every pixel lands
 * back on its exact physical screen coordinate.
 */
internal fun computeCropDestInView(
    cropLeft: Int,
    cropTop: Int,
    cropRight: Int,
    cropBottom: Int,
    viewLeft: Int,
    viewTop: Int,
    scaleX: Float,
    scaleY: Float,
): FloatArray = floatArrayOf(
    cropLeft / scaleX - viewLeft,
    cropTop / scaleY - viewTop,
    cropRight / scaleX - viewLeft,
    cropBottom / scaleY - viewTop,
)

/**
 * Pure JVM equivalent of [CaptureWindow.toLocal]: maps an OCR box in crop bitmap pixels to
 * CaptureWindow local view coordinates `[left, top, right, bottom]`.
 */
internal fun cropBoxToLocalCoords(
    boxLeft: Float,
    boxTop: Float,
    boxRight: Float,
    boxBottom: Float,
    cropOriginX: Float,
    cropOriginY: Float,
    viewLeft: Int,
    viewTop: Int,
    scaleX: Float = 1f,
    scaleY: Float = 1f,
): FloatArray = floatArrayOf(
    boxLeft / scaleX + cropOriginX - viewLeft,
    boxTop / scaleY + cropOriginY - viewTop,
    boxRight / scaleX + cropOriginX - viewLeft,
    boxBottom / scaleY + cropOriginY - viewTop,
)

/**
 * Inverse of [cropBoxToLocalCoords] matching `RasterPitchRecolorEngine.generateOverlay`:
 * maps a view-local box back to crop bitmap pixel bounds `[bx0, by0, bx1, by1]` using floor/ceil.
 */
internal fun localBoxToCropPixelBounds(
    localLeft: Float,
    localTop: Float,
    localRight: Float,
    localBottom: Float,
    cropOriginX: Float,
    cropOriginY: Float,
    viewLeft: Int,
    viewTop: Int,
    scaleX: Float,
    scaleY: Float,
    bmpWidth: Int,
    bmpHeight: Int,
): IntArray {
    val bx0 = floor(((localLeft + viewLeft - cropOriginX) * scaleX).toDouble()).toInt().coerceIn(0, bmpWidth - 1)
    val by0 = floor(((localTop + viewTop - cropOriginY) * scaleY).toDouble()).toInt().coerceIn(0, bmpHeight - 1)
    val bx1 = ceil(((localRight + viewLeft - cropOriginX) * scaleX).toDouble()).toInt().coerceIn(bx0 + 1, bmpWidth)
    val by1 = ceil(((localBottom + viewTop - cropOriginY) * scaleY).toDouble()).toInt().coerceIn(by0 + 1, bmpHeight)
    return intArrayOf(bx0, by0, bx1, by1)
}

/**
 * Projects a crop/overlay bitmap pixel coordinate `(px, py)` through `CaptureWindow`'s view-local
 * destination rect `(destLeft, destTop, destRight, destBottom)` back to physical screen coordinates.
 */
internal fun mapCropPixelToScreen(
    px: Float,
    py: Float,
    viewLeft: Int,
    viewTop: Int,
    destLeft: Float,
    destTop: Float,
    destRight: Float,
    destBottom: Float,
    bmpWidth: Int,
    bmpHeight: Int,
): FloatArray {
    val destW = destRight - destLeft
    val destH = destBottom - destTop
    val viewX = destLeft + px * (destW / bmpWidth)
    val viewY = destTop + py * (destH / bmpHeight)
    return floatArrayOf(viewLeft + viewX, viewTop + viewY)
}

/**
 * Allocation-free variant of [mapViewRectToBitmapRect] that writes `[x0, y0, x1, y1]` into [out]
 * and returns `true` when the clamped intersection is non-empty.
 */
internal fun mapViewRectToBitmapRect(
    viewLeft: Float,
    viewTop: Float,
    viewRight: Float,
    viewBottom: Float,
    destLeft: Float,
    destTop: Float,
    destRight: Float,
    destBottom: Float,
    bmpWidth: Int,
    bmpHeight: Int,
    out: IntArray,
): Boolean {
    val destW = destRight - destLeft
    val destH = destBottom - destTop
    if (bmpWidth <= 0 || bmpHeight <= 0 || destW <= 0f || destH <= 0f) return false
    val scaleX = bmpWidth / destW
    val scaleY = bmpHeight / destH
    val x0 = floor(((viewLeft - destLeft) * scaleX).toDouble()).toInt().coerceIn(0, bmpWidth)
    val y0 = floor(((viewTop - destTop) * scaleY).toDouble()).toInt().coerceIn(0, bmpHeight)
    val x1 = ceil(((viewRight - destLeft) * scaleX).toDouble()).toInt().coerceIn(0, bmpWidth)
    val y1 = ceil(((viewBottom - destTop) * scaleY).toDouble()).toInt().coerceIn(0, bmpHeight)
    if (x1 <= x0 || y1 <= y0) return false
    out[0] = x0
    out[1] = y0
    out[2] = x1
    out[3] = y1
    return true
}

/**
 * Maps a view-local rectangle (e.g. furigana pill `furiRect`) into clamped pixel coordinates
 * `[x0, y0, x1, y1]` inside a crop bitmap whose view-local destination rectangle is
 * `(destLeft, destTop, destRight, destBottom)`. Returns `null` if the bitmap/destination rect is
 * invalid or the clamped intersection is empty.
 */
internal fun mapViewRectToBitmapRect(
    viewLeft: Float,
    viewTop: Float,
    viewRight: Float,
    viewBottom: Float,
    destLeft: Float,
    destTop: Float,
    destRight: Float,
    destBottom: Float,
    bmpWidth: Int,
    bmpHeight: Int,
): IntArray? {
    val out = IntArray(4)
    return if (mapViewRectToBitmapRect(
            viewLeft, viewTop, viewRight, viewBottom,
            destLeft, destTop, destRight, destBottom,
            bmpWidth, bmpHeight,
            out,
        )
    ) out else null
}
