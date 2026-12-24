package app.gaku.cards

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import app.gaku.ui.Palette

/** Shared pieces of the word card (popup, Look up and Review). */
object CardKit {
    private fun Context.dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    /** Conventional pitch colours (heiban blue, atamadaka red, nakadaka orange, odaka green), as on Jiten/Lapis. */
    fun patternColor(p: Hatsuon.Pattern, dark: Boolean): Int {
        val c = when (p) {
            Hatsuon.Pattern.HEIBAN -> if (dark) 0xFF8C9EFF.toInt() else Palette.INDIGO
            Hatsuon.Pattern.ATAMADAKA -> Palette.VERMILION
            Hatsuon.Pattern.NAKADAKA -> 0xFFE67E22.toInt()
            Hatsuon.Pattern.ODAKA -> Palette.MATCHA
            Hatsuon.Pattern.UNKNOWN -> if (dark) Palette.NIGHT_INK_2 else Palette.INK_2
        }
        return if (dark && p != Hatsuon.Pattern.HEIBAN) lighten(c) else c
    }

    fun lighten(c: Int): Int {
        fun m(v: Int) = v + (255 - v) * 30 / 100
        return (0xFF shl 24) or (m(c shr 16 and 0xFF) shl 16) or (m(c shr 8 and 0xFF) shl 8) or m(c and 0xFF)
    }

    /** Pitch graph plus a "中高 Nakadaka ③" label pill, coloured by pattern. */
    fun pitchBlock(ctx: Context, reading: String, accent: Int, dark: Boolean, bg: Int, scale: Float = 1f, center: Boolean = false): LinearLayout {
        val info = Hatsuon.info(reading, accent)
        val col = patternColor(info.pattern, dark)
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = if (center) Gravity.CENTER_HORIZONTAL else Gravity.START
            addView(PitchGraphView(ctx).apply { set(reading, accent, col, bg, scale) })
            if (info.pattern != Hatsuon.Pattern.UNKNOWN) addView(TextView(ctx).apply {
                text = "${info.pattern.ja}  ${info.pattern.en}  ·  $accent"
                textSize = 11f * minOf(scale, 1.1f); setTextColor(col); typeface = Typeface.DEFAULT_BOLD
                val h = ctx.dp(8f).toInt(); val v = ctx.dp(2f).toInt()
                setPadding(h, v, h, v)
                background = GradientDrawable().apply { setColor(col and 0x00FFFFFF or 0x24000000); cornerRadius = ctx.dp(99f) }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(4f).toInt() })
        }
    }

    const val KANJIVG_CREDIT = "Stroke order: KanjiVG © Ulrich Apel, CC BY-SA 3.0"
}
