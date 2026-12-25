package app.gaku.cards

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.TypedValue
import android.view.View

/**
 * Yomitan/Jiten-style pitch graph built from [Hatsuon]: one dot per mora on a high or low line, joined by segments, with
 * the following particle drawn as a hollow dot. Kana are drawn beneath their dots when [showKana] is true.
 */
class PitchGraphView(context: Context) : View(context) {
    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    var info: Hatsuon.Info? = null; private set
    var showKana: Boolean = true; private set
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val hollow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private var scale = 1f

    /** [bg] fills the hollow particle dot so the line behind it doesn't show through. */
    fun set(reading: String, accent: Int, color: Int, bg: Int, scale: Float = 1f, showKana: Boolean = true) {
        this.scale = scale
        this.showKana = showKana
        text.color = color; text.textSize = dp(14f * scale)
        val inf = Hatsuon.info(reading, accent)
        info = inf
        slot = if (showKana) {
            maxOf(dp(16f * scale), (inf.morae.maxOfOrNull { text.measureText(it) } ?: 0f) + dp(3.5f * scale))
        } else {
            dp(12f * scale)
        }
        line.color = color; line.strokeWidth = dp(1.8f * scale)
        fill.color = color
        hollow.color = bg
        contentDescription = "Pitch accent: ${inf.pattern.en} ($accent)"
        requestLayout(); invalidate()
    }

    private var slot = 0f
    private val graphH get() = dp(14f * scale)
    private val r get() = dp(2.8f * scale)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val n = (info?.morae?.size ?: 0) + 1
        val want = (slot * n + 2 * r).toInt() + paddingLeft + paddingRight
        val h = if (showKana) {
            (graphH + 2 * r + dp(3.5f * scale) + text.textSize * 1.15f).toInt() + paddingTop + paddingBottom
        } else {
            (graphH + 2 * r + dp(2f * scale)).toInt() + paddingTop + paddingBottom
        }
        setMeasuredDimension(resolveSize(want, widthMeasureSpec), resolveSize(h, heightMeasureSpec))
    }

    override fun onDraw(c: Canvas) {
        val i = info ?: return
        val n = i.morae.size
        if (n == 0) return
        val top = paddingTop + r + dp(1f)
        // Fit the given width (never clip the first mora or the particle dot) and centre the graph in it.
        val avail = width - paddingLeft - paddingRight - 2 * r
        val s = minOf(slot, avail / (n + 1)).coerceAtLeast(1f)
        val left = paddingLeft + r + (avail - s * (n + 1)) / 2
        fun x(k: Int) = left + s * k + s / 2
        fun y(k: Int) = if (i.highLow[k] == 1) top else top + graphH
        path.reset()
        for (k in 0..n) if (k == 0) path.moveTo(x(k), y(k)) else path.lineTo(x(k), y(k))
        c.drawPath(path, line)
        for (k in 0 until n) c.drawCircle(x(k), y(k), r, fill)
        c.drawCircle(x(n), y(n), r, hollow)
        c.drawCircle(x(n), y(n), r - line.strokeWidth / 2, line)
        if (showKana) {
            val base = top + graphH + r + dp(3.5f * scale) - text.ascent() * 0.92f
            for (k in 0 until n) c.drawText(i.morae[k], x(k), base, text)
        }
    }
}
