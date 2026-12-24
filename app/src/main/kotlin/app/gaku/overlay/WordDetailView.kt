package app.gaku.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.ReplacementSpan
import android.text.style.StyleSpan
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.gaku.GakuApp
import app.gaku.cards.CardKit
import app.gaku.cards.Hatsuon
import app.gaku.cards.StrokeOrderView
import app.gaku.dictionary.Dictionary
import app.gaku.engine.FrequencyStars
import app.gaku.engine.ImmersionState
import app.gaku.model.DictDefinition
import app.gaku.model.Grade
import app.gaku.model.Kana
import app.gaku.model.KanjiInfo
import app.gaku.model.MiningAction
import app.gaku.model.ParsedWord
import app.gaku.ui.Palette
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.math.hypot

interface WordActions {
    fun onMine(word: ParsedWord, action: MiningAction)
    fun onGrade(word: ParsedWord, grade: Grade)
    fun onAnki(word: ParsedWord)
    fun onCopy(word: ParsedWord)
    fun onEditText() {}
    fun onClose() {}
    fun onSpeak(word: ParsedWord, speakSentence: Boolean = false) {}
    fun onExplainWord(word: ParsedWord) {}
    fun onCycleStatus(word: ParsedWord) {}
    fun onNudgeSpan(word: ParsedWord, deltaStart: Int) {}
}

/** ScrollView that wraps its content up to [maxHeight] in a single measure pass. */
private class MaxHeightScrollView(context: Context) : ScrollView(context) {
    var maxHeight = Int.MAX_VALUE
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val mode = MeasureSpec.getMode(heightMeasureSpec)
        val size = MeasureSpec.getSize(heightMeasureSpec)
        val cap = if (mode == MeasureSpec.UNSPECIFIED) maxHeight else minOf(size, maxHeight)
        super.onMeasure(widthMeasureSpec, if (cap == Int.MAX_VALUE) heightMeasureSpec else MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST))
    }
}

/** Small rounded "chip" drawn inline in text (POS tags, dictionary tags). */
private class ChipSpan(private val bg: Int, private val fg: Int, private val sizePx: Float, private val padH: Float, private val gap: Float) : ReplacementSpan() {
    private val rect = RectF()
    override fun getSize(p: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
        val old = p.textSize; p.textSize = sizePx
        val w = p.measureText(text, start, end)
        p.textSize = old
        return (w + 2 * padH + gap).toInt()
    }

    override fun draw(c: Canvas, text: CharSequence, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, p: Paint) {
        val center = y + (p.ascent() + p.descent()) / 2
        val oldSize = p.textSize; val oldColor = p.color
        p.textSize = sizePx
        val w = p.measureText(text, start, end)
        val h = p.descent() - p.ascent()
        rect.set(x, center - h / 2 - padH * 0.35f, x + w + 2 * padH, center + h / 2 + padH * 0.35f)
        p.color = bg
        c.drawRoundRect(rect, rect.height() / 2, rect.height() / 2, p)
        p.color = fg
        c.drawText(text, start, end, x + padH, center - (p.ascent() + p.descent()) / 2, p)
        p.textSize = oldSize; p.color = oldColor
    }
}

/**
 * Definition card used by the overlay popup (dark, translucent) and LookupActivity (light).
 * Upgraded with Migaku-beating immersion ergonomics:
 * - Pitch-accent colored headword + PitchGraphView
 * - 5-Star Frequency badge (`★★★★★ · #842`)
 * - 1-tap 5-State Status Cycle pill (`Unknown -> Known -> Tracked -> Ignored`), "In Anki ✓", Seen-Count smart nudge
 * - Tap-anywhere / Span-Nudge (`‹` / `›`) controls to adjust tokenizer spans cleanly
 * - Tappable Kanji quick-chips jumping to KANJIDIC2 + animated StrokeOrderView
 * - 1-tap Speak (`🔊`), Helium "✦ In this sentence", and background 1-tap AnkiDroid mining (`+ Anki`)
 */
class WordDetailView(context: Context, @Suppress("unused") private val dict: Dictionary?, private val dark: Boolean = true) : LinearLayout(context) {

    // tokens
    private val ink = if (dark) Palette.NIGHT_INK else Palette.INK
    private val ink2 = if (dark) Palette.NIGHT_INK_2 else Palette.INK_2
    private val hair = if (dark) Palette.NIGHT_HAIRLINE else Palette.HAIRLINE
    private val surface = if (dark) Palette.NIGHT_CARD else Palette.PAPER
    private val accent = if (dark) 0xFF8C9EFF.toInt() else Palette.INDIGO
    private val g = context.dpi(8) // grid

    var actions: WordActions? = null
    var showEditButton = true
    var showSpanNudge = true
    /** Called after the content changed size (push/pop) so a popup window can re-measure and re-place itself. */
    var onContentChanged: (() -> Unit)? = null
    val word: ParsedWord? get() = stack.lastOrNull()

    private val stack = ArrayList<ParsedWord>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var lookupJob: Job? = null
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    // persistent views (reused across binds)
    private val crumbs = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val crumbScroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; addView(crumbs) }
    private val readingTv = tv("", 13f, ink2)
    private val headTv = tv("", 30f, ink, bold = true).apply { includeFontPadding = false }
    private val freqTv = tv("", 11f, ink, bold = true)
    private val statusTv = tv("", 11f, ink, bold = true)
    private val inAnkiTv = tv("✓ Anki", 10.5f, Palette.MATCHA, bold = true).apply { visibility = GONE }
    private val seenNudgeTv = tv("", 10.5f, Palette.KIN, bold = true).apply { visibility = GONE }
    private val metaRow = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
    private val metaStrip = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val kanjiChipsScroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; visibility = GONE }
    private val kanjiChipsRow = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val subTv = tv("", 12f, ink2)
    private val pitchRow = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.TOP }
    private val body = LinearLayout(context).apply { orientation = VERTICAL }
    private val scroll = MaxHeightScrollView(context).apply { isVerticalScrollBarEnabled = true; isFillViewport = false; addView(body) }
    private val primaryRow = LinearLayout(context).apply { orientation = HORIZONTAL }
    private val secondaryScroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
    private val secondaryRow = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val message = tv("", 12f, Palette.KIN).apply { visibility = GONE }

    init {
        orientation = VERTICAL
        background = GradientDrawable().apply {
            setColor(if (dark) (Palette.NIGHT or 0xFF000000.toInt()) else Palette.CARD); cornerRadius = context.dp(18f); setStroke(context.dpi(1), hair)
        }
        setPadding(2 * g, (1.5f * g).toInt(), 2 * g, (1.5f * g).toInt())
        elevation = context.dp(if (dark) 10f else 2f)

        addView(crumbScroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = g })
        val header = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.BOTTOM }
        val headCol = LinearLayout(context).apply { orientation = VERTICAL; addView(readingTv); addView(headTv) }
        header.addView(headCol, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        val topBtns = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        // 1-tap audio button right in header
        topBtns.addView(tv("🔊", 16f, ink).apply {
            setPadding(g, g / 3, g, g / 3)
            background = pill(surface, hair)
            contentDescription = "Speak word"
            setOnClickListener { word?.let { actions?.onSpeak(it, speakSentence = false) } }
            setOnLongClickListener { word?.let { actions?.onSpeak(it, speakSentence = true) }; true }
        }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = g / 2 })
        topBtns.addView(statusTv, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = g / 2 })
        topBtns.addView(tv("✕", 18f, ink2).apply {
            setPadding(g, 0, g / 2, 0); setOnClickListener { actions?.onClose() }; contentDescription = "Close"
        })
        header.addView(topBtns, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = g / 2 })
        addView(header)

        // Meta strip: 5-star frequency + In Anki + Seen count nudge + Span Nudge (< / >)
        metaRow.addView(metaStrip)
        addView(metaRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = g / 2 })

        // Quick Kanji chips strip (tap any kanji to inspect / animate strokes)
        kanjiChipsScroll.addView(kanjiChipsRow)
        addView(kanjiChipsScroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = g / 2 })

        addView(subTv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = g / 4 })
        addView(pitchRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = g / 2 })
        addView(View(context).apply { setBackgroundColor(hair) }, LayoutParams(LayoutParams.MATCH_PARENT, context.dpi(1)).apply { topMargin = g; bottomMargin = g / 2 })
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(primaryRow, LayoutParams(LayoutParams.MATCH_PARENT, context.dpi(40)).apply { topMargin = g + g / 2 })
        secondaryScroll.addView(secondaryRow)
        addView(secondaryScroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = g })
        addView(message, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = g })
    }

    private var configuredMaxBodyHeight = Int.MAX_VALUE

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val hMode = MeasureSpec.getMode(heightMeasureSpec)
        if (hMode != MeasureSpec.UNSPECIFIED) {
            val totalAvail = MeasureSpec.getSize(heightMeasureSpec)
            val wMode = MeasureSpec.getMode(widthMeasureSpec)
            val wSize = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
            val childWSpec = MeasureSpec.makeMeasureSpec(wSize, if (wMode == MeasureSpec.UNSPECIFIED) MeasureSpec.UNSPECIFIED else MeasureSpec.AT_MOST)
            val unspecH = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            var fixedH = paddingTop + paddingBottom
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.visibility == GONE) continue
                val lp = child.layoutParams as LayoutParams
                fixedH += lp.topMargin + lp.bottomMargin
                if (child === scroll) continue
                val cWSpec = if (lp.width == LayoutParams.MATCH_PARENT && wMode != MeasureSpec.UNSPECIFIED) {
                    MeasureSpec.makeMeasureSpec(wSize, MeasureSpec.EXACTLY)
                } else childWSpec
                val cHSpec = if (lp.height > 0) MeasureSpec.makeMeasureSpec(lp.height, MeasureSpec.EXACTLY) else unspecH
                child.measure(cWSpec, cHSpec)
                fixedH += child.measuredHeight
            }
            val remaining = (totalAvail - fixedH).coerceAtLeast(context.dpi(64))
            scroll.maxHeight = minOf(configuredMaxBodyHeight, remaining)
        } else {
            scroll.maxHeight = configuredMaxBodyHeight
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    // ------------------------------------------------------------------------------------------------ API

    /** Shows [w] as a new root (clears the back-stack). */
    fun bind(w: ParsedWord, maxBodyHeightPx: Int) {
        lookupJob?.cancel()
        configuredMaxBodyHeight = maxBodyHeightPx
        scroll.maxHeight = maxBodyHeightPx
        stack.clear(); stack.add(w)
        render()
    }

    /** Replaces [w] in the stack (status change after mining/grading) without losing the back-stack. */
    fun update(w: ParsedWord) {
        val i = stack.indexOfLast { it.lemma == w.lemma && it.reading == w.reading }
        if (i < 0) { bind(w, configuredMaxBodyHeight); return }
        for (j in stack.indices) if (stack[j].lemma == w.lemma && stack[j].reading == w.reading) stack[j] = stack[j].copy(status = w.status)
        stack[i] = w
        render()
    }

    fun push(w: ParsedWord) {
        if (stack.size >= 12) stack.removeAt(1)
        stack.add(w); render(); onContentChanged?.invoke()
    }

    fun back(): Boolean {
        if (stack.size <= 1) return false
        stack.removeAt(stack.lastIndex); render(); onContentChanged?.invoke()
        return true
    }

    fun showMessage(m: String) { message.text = m; message.visibility = VISIBLE }

    // ------------------------------------------------------------------------------------------------ render

    private fun render() {
        val t0 = System.nanoTime()
        val w = stack.last()
        val cached = CardCache.peek(w)
        val info = cached ?: CardCache.get(w)
        message.visibility = GONE
        renderCrumbs()

        val head = w.lemma.ifEmpty { w.surface }
        headTv.text = head
        // Migaku pitch-accent coloring on the headword when pitch accent is known
        val primaryPitch = w.pitchAccents.firstOrNull()?.let { a ->
            if (w.reading.isNotEmpty()) Hatsuon.info(w.reading, a) else null
        }
        val headColor = if (primaryPitch != null && primaryPitch.pattern != Hatsuon.Pattern.UNKNOWN) {
            CardKit.patternColor(primaryPitch.pattern, dark)
        } else ink
        headTv.setTextColor(headColor)

        readingTv.text = if (w.reading.isNotEmpty() && w.reading != head) w.reading else ""
        readingTv.visibility = if (readingTv.text.isEmpty()) GONE else VISIBLE

        // Immersion metadata (5-state, In Anki, seen count)
        val immersion = runCatching { GakuApp.instance.immersion }.getOrNull()
        val imMeta = immersion?.getMeta(head, w.reading, w.status)
        val effectiveState = immersion?.effectiveState(w) ?: ImmersionState.fromWordStatus(w.status)

        // 1-tap Status Cycle pill
        val sc = effectiveState.underlineColor or 0xFF000000.toInt()
        statusTv.text = "${effectiveState.label} ↻"
        statusTv.setTextColor(if (dark) sc.lighten() else sc)
        statusTv.background = pill(sc and 0x00FFFFFF or 0x33000000, sc and 0x00FFFFFF or 0x66000000)
        statusTv.setPadding(g, g / 4, g, g / 4)
        statusTv.visibility = if (w.isLookupable) VISIBLE else GONE
        statusTv.setOnClickListener { actions?.onCycleStatus(w) }

        // Meta strip: 5-star frequency + In Anki + Seen-count smart nudge + Span Nudge (< / >)
        metaStrip.removeAllViews()
        val stars = FrequencyStars.fromRank(info.freq?.rank)
        if (stars != null) {
            freqTv.text = stars.badgeText()
            freqTv.setTextColor(stars.color.lighten())
            freqTv.background = pill(stars.color and 0x00FFFFFF or 0x2E000000, stars.color and 0x00FFFFFF or 0x80000000.toInt())
            freqTv.setPadding(g, g / 4, g, g / 4)
            metaStrip.addView(freqTv, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = g / 2 })
        } else if (info.freq != null) {
            val f = info.freq
            freqTv.text = f.label
            freqTv.setTextColor(f.color.lighten())
            freqTv.background = pill(f.color and 0x00FFFFFF or 0x2E000000, f.color and 0x00FFFFFF or 0x80000000.toInt())
            freqTv.setPadding(g, g / 4, g, g / 4)
            metaStrip.addView(freqTv, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = g / 2 })
        }

        if (imMeta?.inAnki == true) {
            inAnkiTv.visibility = VISIBLE
            inAnkiTv.setTextColor(if (dark) Palette.MATCHA.lighten() else Palette.MATCHA)
            inAnkiTv.background = pill(0x2E4E9A5B, 0x804E9A5B.toInt())
            inAnkiTv.setPadding(g, g / 4, g, g / 4)
            metaStrip.addView(inAnkiTv, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = g / 2 })
        }

        if (imMeta != null && imMeta.seenCount > 0) {
            seenNudgeTv.visibility = VISIBLE
            val nudgeText = if (imMeta.shouldNudgeMine) "Seen ${imMeta.seenCount}× · Mine?" else "Seen ${imMeta.seenCount}×"
            seenNudgeTv.text = nudgeText
            val c = if (imMeta.shouldNudgeMine) Palette.KIN else ink2
            seenNudgeTv.setTextColor(if (dark && imMeta.shouldNudgeMine) c.lighten() else c)
            seenNudgeTv.background = pill(
                if (imMeta.shouldNudgeMine) 0x33D4A017 else (surface and 0x00FFFFFF or 0x99000000.toInt()),
                if (imMeta.shouldNudgeMine) Palette.KIN else hair,
            )
            seenNudgeTv.setPadding(g, g / 4, g, g / 4)
            metaStrip.addView(seenNudgeTv, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = g / 2 })
        }

        // Span-nudge controls (< / >) for root sentence words — defeats rigid tokenizer splits!
        if (showSpanNudge && w.meta[CardCache.NESTED] == null && stack.size == 1 && w.surface.isNotEmpty()) {
            fun nudgeBtn(lbl: String, delta: Int) = tv(lbl, 11f, accent, bold = true).apply {
                setPadding(g, g / 4, g, g / 4)
                background = pill(surface, hair)
                setOnClickListener { actions?.onNudgeSpan(w, delta) }
            }
            metaStrip.addView(nudgeBtn("‹ Span", -1), LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = g / 3 })
            metaStrip.addView(nudgeBtn("Span ›", +1), LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        }
        metaRow.visibility = if (metaStrip.childCount > 0) VISIBLE else GONE

        // Quick Kanji chips right below header
        kanjiChipsRow.removeAllViews()
        if (info.kanji.isNotEmpty()) {
            kanjiChipsScroll.visibility = VISIBLE
            info.kanji.forEach { k ->
                val chip = tv("${k.literal} ${k.meanings.firstOrNull().orEmpty().take(12)}", 11.5f, ink, bold = false).apply {
                    setPadding(g, g / 3, g, g / 3)
                    background = pill(surface, hair)
                    setOnClickListener { lookupFrom(k.literal, 0) }
                }
                kanjiChipsRow.addView(chip, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = g / 2 })
            }
        } else {
            kanjiChipsScroll.visibility = GONE
        }

        val sub = buildString {
            if (w.surface != w.lemma && w.surface.isNotEmpty()) append(w.surface).append(" → ").append(w.lemma)
            if (w.deinflection.isNotEmpty()) { if (isNotEmpty()) append("  ·  "); append(w.deinflection) }
        }
        subTv.text = sub; subTv.visibility = if (sub.isEmpty()) GONE else VISIBLE

        pitchRow.removeAllViews()
        if (w.pitchAccents.isNotEmpty() && w.reading.isNotEmpty()) {
            val bg = if (dark) (Palette.NIGHT or 0xFF000000.toInt()) else Palette.CARD
            w.pitchAccents.distinct().take(3).forEach { a ->
                pitchRow.addView(CardKit.pitchBlock(context, w.reading, a, dark, bg, scale = 0.9f),
                    LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = 2 * g })
            }
            pitchRow.visibility = VISIBLE
        } else pitchRow.visibility = GONE

        body.removeAllViews()
        val lang = runCatching { GakuApp.instance.settings.definitionLanguage }.getOrDefault("en")
        val (mono, bi) = w.definitions.partition { it.monolingual }
        if (lang == "en") { addSenses(w, labelled = w.definitions.isNotEmpty()); addImported(bi + mono) }
        else { addImported(mono); addSenses(w, labelled = true); addImported(bi) }
        if (w.senses.isEmpty() && w.definitions.isEmpty() && info.kanji.isEmpty()) body.addView(tv("No dictionary entry.", 14f, ink2))
        addKanji(info.kanji)
        addOthers(info.others)
        scroll.scrollTo(0, 0)

        renderActions(w)
        Log.d("GakuPerf", "card render ${w.lemma}: ${(System.nanoTime() - t0) / 1000}us cache=${if (cached != null) "hit" else "MISS"}")
    }

    private fun renderCrumbs() {
        crumbs.removeAllViews()
        if (stack.size <= 1) { crumbScroll.visibility = GONE; return }
        crumbScroll.visibility = VISIBLE
        crumbs.addView(tv("‹", 22f, accent, bold = true).apply {
            setPadding(0, 0, g, context.dpi(2)); setOnClickListener { back() }; contentDescription = "Back"
        })
        stack.forEachIndexed { i, s ->
            if (i > 0) crumbs.addView(tv(" › ", 12f, ink2))
            val last = i == stack.lastIndex
            crumbs.addView(tv(s.lemma.ifEmpty { s.surface }, 13f, if (last) ink else accent, bold = last).apply {
                if (!last) setOnClickListener { while (stack.size > i + 1) stack.removeAt(stack.lastIndex); render(); onContentChanged?.invoke() }
            })
        }
        crumbScroll.post { crumbScroll.fullScroll(FOCUS_RIGHT) }
    }

    private fun section(title: String) {
        body.addView(tv(title.uppercase(), 10.5f, ink2, bold = true).apply {
            letterSpacing = 0.08f
            setPadding(0, if (body.childCount == 0) 0 else g + g / 2, 0, g / 2)
        })
    }

    private fun addSenses(w: ParsedWord, labelled: Boolean) {
        if (w.senses.isEmpty()) return
        if (labelled) section("JMdict · English")
        val chipSize = context.dp(10.5f)
        w.senses.take(12).forEachIndexed { i, s ->
            val sb = SpannableStringBuilder()
            sb.append("${i + 1}", ForegroundColorSpan(accent), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(StyleSpan(Typeface.BOLD), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.append("  ")
            (s.pos + s.misc).distinct().take(4).forEach { p ->
                sb.append(p, ChipSpan(surface, ink2, chipSize, g * 0.6f, g / 2f), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            sb.append(s.glosses.joinToString("; "))
            if (s.info.isNotEmpty()) sb.append("  — ", ForegroundColorSpan(ink2), 0).append(s.info, ForegroundColorSpan(ink2), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            body.addView(tv(sb, 14.5f).apply { setLineSpacing(0f, 1.15f); setPadding(0, g / 4, 0, g / 2); tapLookup() })
        }
    }

    private fun addImported(defs: List<DictDefinition>) {
        defs.groupBy { it.dictionary }.forEach { (name, list) ->
            section(name)
            list.take(6).forEach { d ->
                val headSb = SpannableStringBuilder()
                headSb.append(d.term, StyleSpan(Typeface.BOLD), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                if (d.reading.isNotEmpty() && d.reading != d.term) headSb.append("【${d.reading}】")
                d.tags.take(4).forEach { t -> headSb.append(" "); headSb.append(t, ChipSpan(surface, ink2, context.dp(10f), g * 0.6f, 0f), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
                body.addView(tv(headSb, 13f, ink2).apply { tapLookup() })
                d.glosses.take(8).forEach { gl ->
                    body.addView(tv(gl, if (d.monolingual) 15f else 14.5f).apply {
                        setLineSpacing(0f, if (d.monolingual) 1.3f else 1.15f); setPadding(0, g / 4, 0, g / 2); tapLookup()
                    })
                }
            }
        }
    }

    private fun addKanji(kanji: List<KanjiInfo>) {
        if (kanji.isEmpty()) return
        section("Kanji")
        kanji.forEach { k ->
            val tile = LinearLayout(context).apply {
                orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(g, g, g, g)
                isClickable = true
                setOnClickListener { lookupFrom(k.literal, 0) }
            }
            tile.addView(tv(k.literal, 30f, ink).apply {
                gravity = Gravity.CENTER; includeFontPadding = false
            }, LayoutParams(context.dpi(48), context.dpi(48)))
            val col = LinearLayout(context).apply { orientation = VERTICAL; setPadding(g + g / 2, 0, 0, 0) }
            col.addView(tv(k.meanings.take(4).joinToString(", "), 14f, ink, bold = true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
            val rd = buildString {
                if (k.onyomi.isNotEmpty()) append("音 ").append(k.onyomi.take(3).joinToString("・"))
                if (k.kunyomi.isNotEmpty()) { if (isNotEmpty()) append("   "); append("訓 ").append(k.kunyomi.take(3).joinToString("・")) }
            }
            if (rd.isNotEmpty()) col.addView(tv(rd, 12.5f, ink2).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
            val meta = listOfNotNull(k.jlpt?.let { "N$it" }, k.strokes?.let { "${it}画" }, k.grade?.let { if (it <= 6) "Grade $it" else "Jōyō" }, k.freq?.let { "#$it" }).joinToString("  ·  ")
            if (meta.isNotEmpty()) col.addView(tv(meta, 11f, ink2))
            tile.addView(col, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            // stroke order: built (and KanjiVG loaded off-thread) only when expanded, so popup open stays fast
            val panel = LinearLayout(context).apply { orientation = VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; visibility = GONE }
            val toggle = tv("筆順", 11.5f, accent, bold = true).apply {
                setPadding(g, g / 4, g, g / 4); background = pill(0, accent and 0x00FFFFFF or 0x66000000)
                contentDescription = "Stroke order"
                setOnClickListener {
                    if (panel.visibility == VISIBLE) { panel.visibility = GONE; return@setOnClickListener }
                    if (panel.childCount == 0) buildStrokePanel(panel, k.literal)
                    panel.visibility = VISIBLE
                    (panel.getChildAt(0) as? StrokeOrderView)?.play()
                    onContentChanged?.invoke()
                }
            }
            tile.addView(toggle, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = g / 2; marginEnd = g / 2 })
            tile.addView(tv("›", 18f, ink2))
            val wrap = LinearLayout(context).apply {
                orientation = VERTICAL
                background = GradientDrawable().apply { setColor(surface); cornerRadius = context.dp(12f) }
                addView(tile); addView(panel)
            }
            body.addView(wrap, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = g / 2 })
        }
    }

    private fun buildStrokePanel(panel: LinearLayout, literal: String) {
        val so = StrokeOrderView(context).apply {
            fromColor = accent; toColor = if (dark) Palette.VERMILION.lighten() else Palette.VERMILION
            gridColor = hair; numberColor = ink2
        }
        val note = tv("Tap to replay", 11f, ink2).apply { gravity = Gravity.CENTER }
        so.onLoaded = { ok -> if (!ok) { so.visibility = GONE; note.text = "No stroke-order data for $literal" } }
        panel.addView(so, LayoutParams(context.dpi(140), context.dpi(140)).apply { topMargin = g / 2 })
        panel.addView(note)
        panel.addView(tv(CardKit.KANJIVG_CREDIT, 9.5f, ink2).apply { gravity = Gravity.CENTER; alpha = 0.7f; setPadding(0, 0, 0, g) })
        so.setChar(literal)
    }

    private fun addOthers(others: List<ParsedWord>) {
        if (others.isEmpty()) return
        section("Other entries")
        others.forEach { o ->
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, g / 2, 0, g / 2)
                isClickable = true
                setOnClickListener { lookupJob?.cancel(); lookupJob = scope.launch { push(CardCache.complete(o)) } }
            }
            val sb = SpannableStringBuilder()
            sb.append(o.lemma, StyleSpan(Typeface.BOLD), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (o.reading.isNotEmpty() && o.reading != o.lemma) sb.append("【${o.reading}】", ForegroundColorSpan(ink2), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.append("  ")
            sb.append(o.senses.take(2).joinToString("; ") { it.glosses.take(3).joinToString(", ") }, ForegroundColorSpan(ink2), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            row.addView(tv(sb, 13.5f).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            row.addView(tv("›", 18f, ink2).apply { setPadding(g, 0, 0, 0) })
            body.addView(row)
        }
    }

    private fun renderActions(w: ParsedWord) {
        primaryRow.removeAllViews(); secondaryRow.removeAllViews()
        primaryRow.background = GradientDrawable().apply { setColor(surface); cornerRadius = context.dp(12f); setStroke(context.dpi(1), hair) }
        primaryRow.clipToOutline = true
        if (w.status.isNew) {
            segment("＋ Add", Palette.INDIGO, filled = true, weight = 1.8f) { actions?.onMine(w, MiningAction.ADD) }
            segment("Known", Palette.MATCHA) { actions?.onMine(w, MiningAction.NEVER_FORGET) }
            segment("Ignore", ink2) { actions?.onMine(w, MiningAction.BLACKLIST) }
        } else {
            val labels = mapOf(Grade.NOTHING to "Again", Grade.SOMETHING to "Barely", Grade.HARD to "Hard", Grade.GOOD to "Good", Grade.EASY to "Easy")
            val colors = mapOf(Grade.NOTHING to Palette.VERMILION, Grade.SOMETHING to 0xFFE67E22.toInt(), Grade.HARD to Palette.KIN, Grade.GOOD to Palette.MATCHA, Grade.EASY to accent)
            Grade.entries.forEach { gr -> segment(labels[gr] ?: gr.label, colors[gr]!!) { actions?.onGrade(w, gr) } }
        }
        // Highlighted Helium "In this sentence" + 1-tap Anki + Speak Sentence + Copy + Edit + Reset
        secondaryChip("✦ In this sentence", fg = Color.WHITE, fill = Palette.INDIGO) { actions?.onExplainWord(w) }
        secondaryChip("＋ Anki", fg = if (dark) Palette.VERMILION.lighten() else Palette.VERMILION) { actions?.onAnki(w) }
        secondaryChip("🔊 Sentence") { actions?.onSpeak(w, speakSentence = true) }
        secondaryChip("⧉ Copy") { actions?.onCopy(w) }
        if (showEditButton && w.meta[CardCache.NESTED] == null) secondaryChip("✎ Edit") { actions?.onEditText() }
        if (!w.status.isNew) secondaryChip("↺ Reset") { actions?.onMine(w, MiningAction.RESET) }
    }

    private fun segment(label: String, color: Int, filled: Boolean = false, weight: Float = 1f, onClick: () -> Unit) {
        if (primaryRow.childCount > 0) primaryRow.addView(View(context).apply { setBackgroundColor(hair) }, LayoutParams(context.dpi(1), LayoutParams.MATCH_PARENT))
        primaryRow.addView(tv(label, 13f, if (filled) 0xFFFFFFFF.toInt() else (if (dark) color.lighten() else color), bold = true).apply {
            gravity = Gravity.CENTER; maxLines = 1
            if (filled) background = GradientDrawable().apply { setColor(color); cornerRadius = context.dp(11f) }
            setOnClickListener { onClick() }
        }, LayoutParams(0, LayoutParams.MATCH_PARENT, weight))
    }

    private fun secondaryChip(label: String, fg: Int = ink2, fill: Int = 0, onClick: () -> Unit) {
        secondaryRow.addView(tv(label, 12f, fg, bold = true).apply {
            setPadding(g + g / 2, g / 2 + 1, g + g / 2, g / 2 + 1)
            background = pill(fill, if (fill != 0) 0 else hair)
            setOnClickListener { onClick() }
        }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = g * 3 / 4 })
    }

    // ------------------------------------------------------------------------------------------------ recursion

    private fun lookupFrom(text: String, offset: Int) {
        lookupJob?.cancel()
        lookupJob = scope.launch {
            val t0 = System.nanoTime()
            val w = CardCache.lookupAt(text, offset) ?: return@launch
            Log.d("GakuPerf", "nested lookup ${w.lemma}: ${(System.nanoTime() - t0) / 1000}us")
            val top = stack.lastOrNull()
            if (top != null && top.lemma == w.lemma && top.reading == w.reading) return@launch
            push(w)
        }
    }

    /** Tap on a character of this text → longest dictionary word starting there. Drags still scroll the parent. */
    @SuppressLint("ClickableViewAccessibility")
    private fun TextView.tapLookup() {
        var dx = 0f; var dy = 0f; var t = 0L
        setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { dx = e.x; dy = e.y; t = e.eventTime }
                MotionEvent.ACTION_UP -> if (hypot(e.x - dx, e.y - dy) < slop && e.eventTime - t < ViewConfiguration.getLongPressTimeout()) {
                    val off = offsetAt(this, e.x, e.y)
                    val s = text.toString()
                    if (off in s.indices && Kana.isJapanese(s[off])) lookupFrom(s, off)
                }
            }
            true
        }
    }

    private fun offsetAt(v: TextView, x: Float, y: Float): Int {
        val l = v.layout ?: return -1
        val line = l.getLineForVertical((y - v.totalPaddingTop + v.scrollY).toInt())
        val xx = x - v.totalPaddingLeft + v.scrollX
        if (xx < l.getLineLeft(line) || xx > l.getLineRight(line)) return -1
        var off = l.getOffsetForHorizontal(line, xx)
        if (off > l.getLineStart(line) && l.getPrimaryHorizontal(off) > xx) off--
        if (off >= l.getLineEnd(line)) off = l.getLineEnd(line) - 1
        return off
    }

    // ------------------------------------------------------------------------------------------------ helpers

    private fun tv(text: CharSequence, size: Float, color: Int = ink, bold: Boolean = false) = TextView(context).apply {
        this.text = text; textSize = size; setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun pill(fill: Int, stroke: Int) = GradientDrawable().apply {
        setColor(fill); cornerRadius = context.dp(999f)
        if (stroke != 0) setStroke(context.dpi(1), stroke)
    }

    /** Brighter variant for text on the dark card. */
    private fun Int.lighten(): Int {
        if (!dark) return this
        val r = (this shr 16 and 0xFF); val gg = (this shr 8 and 0xFF); val b = (this and 0xFF)
        fun m(c: Int) = c + (255 - c) * 35 / 100
        return (0xFF shl 24) or (m(r) shl 16) or (m(gg) shl 8) or m(b)
    }
}
