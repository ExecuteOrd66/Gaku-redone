package app.gaku.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import app.gaku.dictionary.Dictionary
import app.gaku.model.CandidateSource
import app.gaku.model.OcrChar
import app.gaku.model.ParsedWord
import app.gaku.ui.Palette
import kotlin.math.max
import kotlin.math.min

private fun placeNear(ctx: Context, pw: Int, ph: Int, anchor: Rect, avoid: Rect?): Pair<Int, Int> {
    val (sw, sh) = Overlay.screenSize(ctx)
    val pad = ctx.dpi(8)
    val a = avoid ?: anchor
    val gaps = mapOf("top" to a.top, "bottom" to sh - a.bottom, "left" to a.left, "right" to sw - a.right)
    val fitsV = gaps.filterKeys { it == "top" || it == "bottom" }.filterValues { it >= ph + pad }
    val side = fitsV.maxByOrNull { it.value }?.key ?: gaps.maxBy { it.value }.key
    var x: Int; var y: Int
    when (side) {
        "top" -> { y = a.top - ph - pad; x = anchor.centerX() - pw / 2 }
        "bottom" -> { y = a.bottom + pad; x = anchor.centerX() - pw / 2 }
        "left" -> { x = a.left - pw - pad; y = anchor.centerY() - ph / 2 }
        else -> { x = a.right + pad; y = anchor.centerY() - ph / 2 }
    }
    val (insTop, insBottom) = systemBarInsets(ctx)
    x = x.coerceIn(0, max(0, sw - pw)); val lo = insTop; val hi = sh - ph - insBottom
    y = if (hi >= lo) y.coerceIn(lo, hi) else y.coerceIn(0, max(0, sh - ph))
    return x to y
}

/** Status/navigation bar heights so popups don't slide under the gesture bar or status bar. */
internal fun systemBarInsets(ctx: Context): Pair<Int, Int> {
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
        val i = ctx.getSystemService(WindowManager::class.java).maximumWindowMetrics.windowInsets
            .getInsetsIgnoringVisibility(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
        return i.top to i.bottom
    }
    val res = ctx.resources
    fun dim(n: String) = res.getIdentifier(n, "dimen", "android").takeIf { it != 0 }?.let { res.getDimensionPixelSize(it) } ?: 0
    return dim("status_bar_height") to dim("navigation_bar_height")
}

private fun measure(ctx: Context, v: View, maxW: Int, maxH: Int): Pair<Int, Int> {
    v.measure(View.MeasureSpec.makeMeasureSpec(maxW, View.MeasureSpec.AT_MOST), View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST))
    return v.measuredWidth to v.measuredHeight
}

/** Adds [v] above the scrim: if the scrim was just (re)added, the window must be re-added so it stacks on top. */
private fun addAboveScrim(wm: WindowManager, scrim: Scrim?, owner: Any, v: View, p: WindowManager.LayoutParams) {
    if (scrim != null && scrim.acquire(owner) && v.isAttachedToWindow) Overlay.remove(wm, v)
    if (v.isAttachedToWindow) Overlay.update(wm, v, p) else Overlay.add(wm, v, p)
}

// ------------------------------------------------------------------------------------------------ word popup

class WordPopup(
    private val ctx: Context,
    dict: Dictionary,
    actions: WordActions,
    private val scrim: Scrim? = null,
    private val onVisibilityChanged: (Boolean) -> Unit = {},
) {
    private val wm = ctx.getSystemService(WindowManager::class.java)
    val detail = WordDetailView(ctx, dict).apply { this.actions = actions; onContentChanged = { if (isShowing) position() } }
    private val params = Overlay.params(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    private var anchor = Rect(); private var avoid: Rect? = null
    val isShowing: Boolean get() = detail.isAttachedToWindow
    val word: ParsedWord? get() = detail.word

    private fun scale(): Float = runCatching { app.gaku.GakuApp.instance.settings.popupScale }.getOrDefault(1f)
    private fun maxW(): Int {
        val (sw, _) = Overlay.screenSize(ctx)
        val s = scale()
        return min(sw - ctx.dpi(12), (ctx.dpi(380) * s).toInt())
    }
    private fun maxH(): Int {
        val sh = Overlay.screenSize(ctx).second
        val sw = Overlay.screenSize(ctx).first
        val s = scale()
        val isLandscape = sw > sh
        val ratio = if (isLandscape) 0.86f else 0.78f
        return (sh * ratio * s).toInt().coerceAtMost(sh - ctx.dpi(16))
    }

    fun show(word: ParsedWord, anchorRect: Rect, avoidRect: Rect?) {
        val t0 = System.nanoTime()
        anchor = anchorRect; avoid = avoidRect
        val cached = runCatching { CardCache.peek(word) != null }.getOrNull()
        detail.scaleFactor = scale()
        val sh = Overlay.screenSize(ctx).second
        val sw = Overlay.screenSize(ctx).first
        val isLandscape = sw > sh
        val bodyLimitRatio = if (isLandscape) 0.72f else 0.65f
        detail.bind(word, (sh * bodyLimitRatio * scale()).toInt())
        TapLatency.bound(word.lemma, cached)
        val t1 = System.nanoTime()
        val wasShowing = isShowing
        position()
        TapLatency.shown(detail)
        if (!wasShowing) onVisibilityChanged(true)
        Log.d("GakuPerf", "popup show ${word.lemma}: bind=${(t1 - t0) / 1000}us measure+window=${(System.nanoTime() - t1) / 1000}us total=${(System.nanoTime() - t0) / 1000}us")
    }

    /** Status changed after mining/grading: keeps the back-stack. */
    fun refresh(word: ParsedWord, message: String?) {
        if (!isShowing) return
        detail.update(word)
        message?.let { detail.showMessage(it) }
        position()
    }

    fun message(m: String) { detail.showMessage(m); if (isShowing) position() }

    private fun position() {
        val (pw, ph) = measure(ctx, detail, maxW(), maxH())
        val (x, y) = placeNear(ctx, pw, ph, anchor, avoid)
        params.x = x; params.y = y; params.width = pw; params.height = ph
        addAboveScrim(wm, scrim, this, detail, params)
    }

    fun hide() {
        val wasShowing = isShowing
        Overlay.remove(wm, detail)
        scrim?.release(this)
        if (wasShowing) onVisibilityChanged(false)
    }
}

// ---------------------------------------------------------------------------------------- kanji candidates

class CandidateWindow(
    private val ctx: Context,
    private val onPick: (line: Int, index: Int, text: String) -> Unit,
    private val onEdit: () -> Unit,
    private val scrim: Scrim? = null,
    private val onVisibilityChanged: (Boolean) -> Unit = {},
) {
    private val wm = ctx.getSystemService(WindowManager::class.java)
    private val frame = FrameLayout(ctx)
    private val params = Overlay.params(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    val isShowing: Boolean get() = frame.isAttachedToWindow

    private fun cell(text: String, sub: String, highlight: Boolean, lookalike: Boolean, onClick: () -> Unit) = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
        val p = ctx.dpi(6); setPadding(p, p, p, p)
        background = GradientDrawable().apply {
            setColor(if (highlight) Palette.INDIGO else Palette.NIGHT_CARD)
            cornerRadius = ctx.dp(12f)
            setStroke(ctx.dpi(1), if (lookalike) Palette.NIGHT_INK_2 else Palette.NIGHT_HAIRLINE)
        }
        layoutParams = LinearLayout.LayoutParams(ctx.dpi(56), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = ctx.dpi(8); topMargin = ctx.dpi(8) }
        addView(TextView(ctx).apply { this.text = text; textSize = 26f; setTextColor(Palette.NIGHT_INK); gravity = Gravity.CENTER })
        addView(TextView(ctx).apply { this.text = sub; textSize = 10f; setTextColor(Palette.NIGHT_INK_2); gravity = Gravity.CENTER })
        setOnClickListener { onClick() }
    }

    fun show(line: Int, index: Int, c: OcrChar, anchor: Rect) {
        frame.removeAllViews()
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val p = ctx.dpi(16); setPadding(p, ctx.dpi(12), p, ctx.dpi(12))
            background = GradientDrawable().apply { setColor(Palette.NIGHT); cornerRadius = ctx.dp(18f); setStroke(ctx.dpi(1), Palette.NIGHT_HAIRLINE) }
        }
        root.addView(TextView(ctx).apply {
            text = buildString {
                append("「").append(c.text).append("」  ").append("%.0f%%".format(c.prob * 100)).append(" confidence")
                if (c.original != c.text) append("   (OCR read 「").append(c.original).append("」)")
            }
            setTextColor(Palette.NIGHT_INK); textSize = 14f; typeface = Typeface.DEFAULT_BOLD
        })
        root.addView(TextView(ctx).apply { text = "Tap the correct character · outlined = look-alike"; setTextColor(Palette.NIGHT_INK_2); textSize = 11.5f })
        val grid = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val all = buildList {
            if (c.original != c.text) add(app.gaku.model.Candidate(c.original, 0f, CandidateSource.MODEL))
            addAll(c.candidates)
        }.distinctBy { it.text }.take(15)
        all.chunked(5).forEach { rowItems ->
            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            rowItems.forEach { cand ->
                val sub = when (cand.source) {
                    CandidateSource.MODEL -> if (cand.prob > 0f) "%.1f%%".format(cand.prob * 100) else "original"
                    else -> "look-alike"
                }
                row.addView(cell(cand.text, sub, cand.text == c.text, cand.source != CandidateSource.MODEL) {
                    hide(); onPick(line, index, cand.text)
                })
            }
            grid.addView(row)
        }
        root.addView(HorizontalScrollView(ctx).apply { addView(grid); isHorizontalScrollBarEnabled = false })
        val actions = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, ctx.dpi(12), 0, 0) }
        fun act(t: String, f: () -> Unit) = TextView(ctx).apply {
            text = t; setTextColor(Palette.NIGHT_INK_2); textSize = 12.5f; typeface = Typeface.DEFAULT_BOLD
            setPadding(ctx.dpi(12), ctx.dpi(5), ctx.dpi(12), ctx.dpi(5))
            background = GradientDrawable().apply { cornerRadius = ctx.dp(999f); setStroke(ctx.dpi(1), Palette.NIGHT_HAIRLINE) }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = ctx.dpi(8) }
            setOnClickListener { hide(); f() }
        }
        if (c.original != c.text) actions.addView(act("↺ Restore 「${c.original}」") { onPick(line, index, c.original) })
        actions.addView(act("✎ Edit text") { onEdit() })
        actions.addView(act("Close") {})
        root.addView(actions)
        frame.addView(root)
        val (sw, sh) = Overlay.screenSize(ctx)
        val (pw, ph) = measure(ctx, frame, min(sw - ctx.dpi(16), ctx.dpi(360)), sh / 2)
        val (x, y) = placeNear(ctx, pw, ph, anchor, null)
        params.x = x; params.y = y; params.width = pw; params.height = ph
        val was = isShowing
        addAboveScrim(wm, scrim, this, frame, params)
        if (!was) onVisibilityChanged(true)
    }

    fun hide() {
        val was = isShowing
        Overlay.remove(wm, frame)
        scrim?.release(this)
        if (was) onVisibilityChanged(false)
    }
}

// ------------------------------------------------------------------------------------------------- editor

class EditWindow(private val ctx: Context, private val onApply: (String) -> Unit) {
    private val wm = ctx.getSystemService(WindowManager::class.java)
    private val edit = EditText(ctx).apply {
        setTextColor(Palette.NIGHT_INK); textSize = 20f; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        minLines = 2; maxLines = 6
        background = GradientDrawable().apply { setColor(Palette.NIGHT_CARD); cornerRadius = ctx.dp(10f); setStroke(ctx.dpi(1), Palette.NIGHT_HAIRLINE) }
        val p = ctx.dpi(10); setPadding(p, p, p, p)
    }
    private val root = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        val p = ctx.dpi(14); setPadding(p, p, p, p)
        background = GradientDrawable().apply { setColor(Palette.NIGHT); cornerRadius = ctx.dp(16f); setStroke(ctx.dpi(1), Palette.NIGHT_HAIRLINE) }
        addView(TextView(ctx).apply { text = "Edit recognised text (one line per OCR line)"; setTextColor(Palette.NIGHT_INK_2); textSize = 12f; setPadding(0, 0, 0, ctx.dpi(6)) })
        addView(edit)
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END; setPadding(0, ctx.dpi(8), 0, 0) }
        fun btn(t: String, c: Int, f: () -> Unit) = TextView(ctx).apply {
            text = t; setTextColor(c); textSize = 15f; typeface = Typeface.DEFAULT_BOLD
            setPadding(ctx.dpi(16), ctx.dpi(6), ctx.dpi(8), ctx.dpi(6)); setOnClickListener { f() }
        }
        row.addView(btn("Cancel", Palette.NIGHT_INK_2) { hide() })
        row.addView(btn("Apply", 0xFF8C9EFF.toInt()) { val t = edit.text.toString(); hide(); onApply(t) })
        addView(row)
    }
    private val params = Overlay.params(0, ViewGroup.LayoutParams.WRAP_CONTENT, focusable = true).apply {
        softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
    }

    fun show(text: String) {
        val (sw, sh) = Overlay.screenSize(ctx)
        params.width = min(sw - ctx.dpi(24), ctx.dpi(480))
        params.x = (sw - params.width) / 2; params.y = sh / 8
        edit.setText(text); edit.setSelection(text.length)
        Overlay.add(wm, root, params)
        edit.requestFocus()
        Handler(Looper.getMainLooper()).postDelayed({
            ctx.getSystemService(InputMethodManager::class.java).showSoftInput(edit, InputMethodManager.SHOW_IMPLICIT)
        }, 150)
    }

    fun hide() {
        ctx.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(edit.windowToken, 0)
        Overlay.remove(wm, root)
    }
}

// --------------------------------------------------------------------------------------------- preset bar

/**
 * Floating Sumi Ink preset pill bar shown on long-pressing empty capture box area.
 * Upgraded with Gaku's Sumi styling, systemBarInsets safety, Instant chip, Auto-Rescan chip,
 * Freeze chip, and quick presets (Line / Para / Sub / Bubble / Vertical).
 */
class PresetBar(
    private val ctx: Context,
    private val onPreset: (Int, Int) -> Unit,
    private val onDirection: () -> String,
    private val onInstantToggle: () -> Boolean = { false },
    private val onAutoRescanToggle: () -> Boolean = { false },
    private val onFreezeToggle: () -> Boolean = { false },
) {
    private val wm = ctx.getSystemService(WindowManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val hideRunnable = Runnable { hide() }
    private val presets = listOf(
        Triple("Line", 320, 52),
        Triple("Para", 260, 180),
        Triple("Sub", 380, 72),
        Triple("Bubble", 150, 150),
        Triple("Vertical", 120, 280),
    )
    private lateinit var dirChip: TextView
    private lateinit var instantChip: TextView
    private lateinit var autoChip: TextView
    private lateinit var freezeChip: TextView

    private val strip = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val p = ctx.dpi(6); setPadding(p, p, p, p)
        presets.forEach { (label, w, h) -> addView(chip(label) { onPreset(w, h); hide() }) }
        dirChip = chip("Dir: A") { dirChip.text = "Dir: ${onDirection().first()}"; schedule() }
        addView(dirChip)
        instantChip = chip("Instant") { updateToggleChip(instantChip, "Instant", onInstantToggle(), Palette.INDIGO); schedule() }
        addView(instantChip)
        autoChip = chip("Auto") { updateToggleChip(autoChip, "Auto", onAutoRescanToggle(), Palette.MATCHA); schedule() }
        addView(autoChip)
        freezeChip = chip("Freeze") { updateToggleChip(freezeChip, "Freeze", onFreezeToggle(), 0xFF1565C0.toInt()); schedule() }
        addView(freezeChip)
    }

    private val root = HorizontalScrollView(ctx).apply {
        isHorizontalScrollBarEnabled = false
        background = GradientDrawable().apply {
            setColor(Palette.NIGHT)
            cornerRadius = ctx.dp(20f)
            setStroke(ctx.dpi(1), Palette.NIGHT_HAIRLINE)
        }
        elevation = ctx.dp(8f)
        addView(strip)
    }

    private fun chip(t: String, f: () -> Unit) = TextView(ctx).apply {
        text = t; setTextColor(Palette.NIGHT_INK); textSize = 12.5f; typeface = Typeface.DEFAULT_BOLD
        val p = ctx.dpi(10); setPadding(p, ctx.dpi(6), p, ctx.dpi(6))
        background = GradientDrawable().apply {
            setColor(Palette.NIGHT_CARD)
            cornerRadius = ctx.dp(14f)
            setStroke(ctx.dpi(1), Palette.NIGHT_HAIRLINE)
        }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = ctx.dpi(4) }
        setOnClickListener { f() }
    }

    private fun updateToggleChip(view: TextView, label: String, active: Boolean, activeColor: Int) {
        view.text = if (active) "$label ✓" else label
        view.setTextColor(if (active) Color.WHITE else Palette.NIGHT_INK_2)
        view.background = GradientDrawable().apply {
            setColor(if (active) activeColor else Palette.NIGHT_CARD)
            cornerRadius = ctx.dp(14f)
            setStroke(ctx.dpi(1), if (active) Color.WHITE and 0x55FFFFFF else Palette.NIGHT_HAIRLINE)
        }
    }

    private val params = Overlay.params(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    fun show(
        capture: Rect,
        direction: String,
        instantEnabled: Boolean = false,
        autoRescanEnabled: Boolean = false,
        freezeEnabled: Boolean = false,
    ) {
        dirChip.text = "Dir: ${direction.firstOrNull() ?: 'A'}"
        updateToggleChip(instantChip, "Instant", instantEnabled, Palette.INDIGO)
        updateToggleChip(autoChip, "Auto", autoRescanEnabled, Palette.MATCHA)
        updateToggleChip(freezeChip, "Freeze", freezeEnabled, 0xFF1565C0.toInt())

        val (sw, sh) = Overlay.screenSize(ctx)
        val (insTop, insBottom) = systemBarInsets(ctx)
        val maxW = sw - ctx.dpi(16)
        val (pw, ph) = measure(ctx, root, maxW, ctx.dpi(80))
        val gap = ctx.dpi(8)
        params.width = min(pw, maxW)
        params.height = ph
        params.x = (capture.centerX() - params.width / 2).coerceIn(ctx.dpi(8), max(ctx.dpi(8), sw - params.width - ctx.dpi(8)))
        params.y = if (capture.top > ph + gap + insTop) {
            capture.top - ph - gap
        } else {
            (capture.bottom + gap).coerceAtMost(max(insTop, sh - ph - insBottom - gap))
        }
        if (!Overlay.add(wm, root, params)) Overlay.update(wm, root, params)
        schedule()
    }

    private fun schedule() { handler.removeCallbacks(hideRunnable); handler.postDelayed(hideRunnable, 6000) }
    fun hide() { handler.removeCallbacks(hideRunnable); Overlay.remove(wm, root) }
}
