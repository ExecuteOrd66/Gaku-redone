package app.gaku.cards

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.util.TypedValue
import android.view.View
import android.view.animation.LinearInterpolator
import java.util.concurrent.Executors

/**
 * KanjiVG stroke-order diagram. Strokes are tinted along a gradient by order with numbered starts; tapping plays the
 * strokes back one by one. Glyph data loads on a background thread and is cached, so binding never blocks the UI.
 */
class StrokeOrderView(context: Context) : View(context) {
    companion object {
        private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "kanjivg").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
        /** Warm the cache for [chars] without a view (e.g. while a card is being shown). */
        fun prefetch(ctx: Context, chars: String) {
            val app = ctx.applicationContext
            io.execute { chars.codePoints().forEach { KanjiVg.get(app, it) } }
        }
    }

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    private var cp = 0
    private var glyph: KanjiVg.Glyph? = null
    var fromColor = 0xFF3949AB.toInt()
    var toColor = 0xFFE5533D.toInt()
    var gridColor = 0x1F1F2328
    var numberColor = 0xFF5B6270.toInt()
    var showNumbers = true
    /** Called once data is known: true = has diagram, false = character not in KanjiVG. */
    var onLoaded: ((Boolean) -> Unit)? = null

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val ghost = Paint(stroke)
    private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val num = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; isFakeBoldText = true }
    private val startDot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val seg = Path()
    private val measure = PathMeasure()
    private var anim: ValueAnimator? = null
    private var progress = -1f // <0 = static; else strokes played (fractional)

    init {
        isClickable = true
        contentDescription = "Stroke order. Tap to animate."
        setOnClickListener { play() }
    }

    fun setChar(ch: String) {
        val c = ch.codePointAt(0)
        if (c == cp && glyph != null) return
        cp = c; glyph = KanjiVg.peek(c); stop()
        if (glyph != null) { invalidate(); onLoaded?.invoke(true); return }
        invalidate()
        val app = context.applicationContext
        io.execute {
            val g = KanjiVg.get(app, c)
            post { if (cp == c) { glyph = g; invalidate(); onLoaded?.invoke(g != null) } }
        }
    }

    fun play() {
        val g = glyph ?: return
        stop()
        val n = g.strokes.size
        anim = ValueAnimator.ofFloat(0f, n.toFloat()).apply {
            duration = (n * 480L).coerceIn(600L, 9000L); interpolator = LinearInterpolator()
            addUpdateListener { progress = it.animatedValue as Float; invalidate() }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) { progress = -1f; invalidate() }
            })
            start()
        }
    }

    private fun stop() { anim?.cancel(); anim = null; progress = -1f }

    override fun onDetachedFromWindow() { stop(); super.onDetachedFromWindow() }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val s = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) dp(96f).toInt() else w
        setMeasuredDimension(s, s)
    }

    private fun lerp(a: Int, b: Int, t: Float): Int {
        fun ch(sh: Int) = (((a shr sh) and 0xFF) + (((b shr sh) and 0xFF) - ((a shr sh) and 0xFF)) * t).toInt().coerceIn(0, 255) shl sh
        return (0xFF shl 24) or ch(16) or ch(8) or ch(0)
    }

    override fun onDraw(c: Canvas) {
        val s = minOf(width, height).toFloat()
        // dashed guide cross
        grid.color = gridColor; grid.strokeWidth = dp(1f); grid.pathEffect = DashPathEffect(floatArrayOf(dp(4f), dp(4f)), 0f)
        c.drawLine(s / 2, 0f, s / 2, s, grid); c.drawLine(0f, s / 2, s, s / 2, grid)
        val g = glyph ?: return
        val k = s / KanjiVg.SIZE
        c.save(); c.scale(k, k)
        val w = 3f
        stroke.strokeWidth = w; ghost.strokeWidth = w
        ghost.color = gridColor
        val n = g.strokes.size
        val animating = progress >= 0f
        g.strokes.forEachIndexed { i, st ->
            val t = if (n <= 1) 0f else i / (n - 1f)
            stroke.color = lerp(fromColor, toColor, t)
            if (!animating) c.drawPath(st.path, stroke)
            else {
                c.drawPath(st.path, ghost)
                when {
                    progress >= i + 1 -> c.drawPath(st.path, stroke)
                    progress > i -> {
                        measure.setPath(st.path, false); seg.reset()
                        measure.getSegment(0f, measure.length * (progress - i), seg, true)
                        c.drawPath(seg, stroke)
                    }
                }
            }
        }
        if (showNumbers) {
            num.textSize = 8.5f; num.color = numberColor
            g.strokes.forEachIndexed { i, st ->
                if (animating && progress < i) return@forEachIndexed
                val t = if (n <= 1) 0f else i / (n - 1f)
                startDot.color = lerp(fromColor, toColor, t)
                c.drawCircle(st.startX, st.startY, w * 0.62f, startDot)
                if (st.numX != 0f || st.numY != 0f) c.drawText((i + 1).toString(), st.numX + 2.2f, st.numY, num)
            }
        }
        c.restore()
    }
}
