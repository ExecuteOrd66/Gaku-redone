package app.gaku.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import app.gaku.R
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView

// ---- tokens ---------------------------------------------------------------------------------------------------

fun Context.px(dp: Int): Int = (dp * resources.displayMetrics.density + 0.5f).toInt()
fun Context.color(@ColorRes id: Int): Int = ContextCompat.getColor(this, id)
fun Context.ink() = color(R.color.gaku_ink)
fun Context.ink2() = color(R.color.gaku_ink2)
fun withAlpha(c: Int, a: Float) = (c and 0x00FFFFFF) or ((a * 255).toInt().coerceIn(0, 255) shl 24)

val MEDIUM: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
val MONO: Typeface = Typeface.MONOSPACE

fun rounded(fill: Int, radius: Float, stroke: Int = 0, strokePx: Int = 0) = GradientDrawable().apply {
    setColor(fill); cornerRadius = radius; if (strokePx > 0) setStroke(strokePx, stroke)
}

fun lp(w: Int = LinearLayout.LayoutParams.MATCH_PARENT, h: Int = LinearLayout.LayoutParams.WRAP_CONTENT, weight: Float = 0f, block: LinearLayout.LayoutParams.() -> Unit = {}) =
    LinearLayout.LayoutParams(w, h, weight).apply(block)

// ---- widgets ---------------------------------------------------------------------------------------------------

/** Pill-shaped label, e.g. "● Capturing" or "Jiten · 3 queued". */
fun Context.chip(t: CharSequence, fg: Int, bg: Int = withAlpha(fg, 0.14f)) = TextView(this).apply {
    text = t; textSize = 12f; typeface = MEDIUM; setTextColor(fg)
    setPadding(px(10), px(4), px(10), px(4)); background = rounded(bg, px(100).toFloat())
}

/** Card without content padding, for screens that lay out their own interior. */
fun Context.plainCard(fill: Int = color(R.color.gaku_card), stroke: Boolean = true) = MaterialCardView(this).apply {
    setCardBackgroundColor(fill); if (!stroke) strokeWidth = 0
}

fun Context.icon(@DrawableRes res: Int, tint: Int, sizeDp: Int = 24) = ImageView(this).apply {
    setImageResource(res); imageTintList = ColorStateList.valueOf(tint)
    layoutParams = LinearLayout.LayoutParams(px(sizeDp), px(sizeDp))
}

fun Context.filledButton(t: String, fill: Int, fg: Int, @DrawableRes iconRes: Int? = null, onClick: () -> Unit) = MaterialButton(this).apply {
    text = t; isAllCaps = false; textSize = 16f; typeface = MEDIUM
    backgroundTintList = ColorStateList.valueOf(fill); setTextColor(fg)
    cornerRadius = px(16); minHeight = px(56); insetTop = 0; insetBottom = 0
    iconRes?.let { setIconResource(it); iconTint = ColorStateList.valueOf(fg); iconPadding = px(8); iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START }
    setOnClickListener { onClick() }
}

fun Context.outlinedButton(t: String, onClick: () -> Unit) =
    MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
        text = t; isAllCaps = false; cornerRadius = px(14); setOnClickListener { onClick() }
    }

fun Context.textButton(t: String, onClick: () -> Unit) =
    MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
        text = t; isAllCaps = false; setOnClickListener { onClick() }
    }

/** Inline warning/permission banner: tinted card, icon, message and one action. */
fun Col.banner(message: String, action: String, onAction: () -> Unit): View {
    val ctx = context
    val accent = ctx.color(R.color.gaku_accent)
    val card = MaterialCardView(ctx).apply {
        setCardBackgroundColor(ctx.color(R.color.gaku_accent_soft)); strokeColor = withAlpha(accent, 0.35f)
    }
    val row = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        setPadding(ctx.px(16), ctx.px(12), ctx.px(8), ctx.px(12))
        addView(ctx.icon(R.drawable.ic_gaku_warn, accent, 20))
        addView(TextView(ctx).apply {
            text = message; textSize = 14f; setTextColor(ctx.ink()); setLineSpacing(0f, 1.25f)
        }, lp(0, weight = 1f) { marginStart = ctx.px(12); marginEnd = ctx.px(8) })
        addView(ctx.textButton(action, onAction).apply { setTextColor(accent) })
    }
    card.addView(row)
    addView(card, lp { topMargin = ctx.px(12) })
    return card
}

/** Monospace, selectable block on a tinted background (Diagnostics). */
fun Col.mono(t: CharSequence = ""): TextView = TextView(context).apply {
    text = t; textSize = 12f; typeface = MONO; setTextColor(context.ink()); setTextIsSelectable(true)
    setLineSpacing(0f, 1.3f)
    val p = context.px(12); setPadding(p, p, p, p)
    background = rounded(context.color(R.color.gaku_card_alt), context.px(12).toFloat())
}.also { addView(it, lp { topMargin = context.px(8) }) }

/** Big number with a small caption beneath. */
fun Context.stat(value: String, caption: String, tint: Int, size: Float = 28f): Pair<LinearLayout, TextView> {
    val v = TextView(this).apply { text = value; textSize = size; typeface = MEDIUM; setTextColor(tint); includeFontPadding = false }
    val box = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(v)
        addView(TextView(context).apply { text = caption; textSize = 12f; setTextColor(ink2()); setPadding(0, px(4), 0, 0) })
    }
    return box to v
}

/** Circular progress ring with centred label, drawn on canvas (no binary assets). */
class ProgressRing(ctx: Context) : View(ctx) {
    var progress = 0f; set(v) { field = v.coerceIn(0f, 1f); invalidate() }
    var ringColor = ctx.color(R.color.gaku_primary); set(v) { field = v; invalidate() }
    var label = ""; set(v) { field = v; invalidate() }
    var sub = ""; set(v) { field = v; invalidate() }
    private val stroke = ctx.px(8).toFloat()
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = stroke; color = ctx.color(R.color.gaku_hairline) }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = stroke; strokeCap = Paint.Cap.ROUND }
    private val big = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; typeface = MEDIUM; color = ctx.ink() }
    private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; color = ctx.ink2() }
    private val r = RectF()

    override fun onDraw(c: Canvas) {
        val s = minOf(width, height).toFloat(); val h = stroke / 2
        r.set((width - s) / 2 + h, (height - s) / 2 + h, (width + s) / 2 - h, (height + s) / 2 - h)
        c.drawArc(r, 0f, 360f, false, track)
        arc.color = ringColor
        if (progress > 0f) c.drawArc(r, -90f, 360f * progress, false, arc)
        big.textSize = s * 0.24f; small.textSize = s * 0.11f
        c.drawText(label, width / 2f, height / 2f + big.textSize * 0.3f - (if (sub.isNotEmpty()) small.textSize * 0.5f else 0f), big)
        if (sub.isNotEmpty()) c.drawText(sub, width / 2f, height / 2f + big.textSize * 0.3f + small.textSize * 1.2f, small)
    }
}
