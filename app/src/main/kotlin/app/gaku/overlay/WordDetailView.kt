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
import app.gaku.R
import app.gaku.cards.CardKit
import app.gaku.cards.Hatsuon
import app.gaku.cards.KanjiEtymology
import app.gaku.cards.PitchGraphView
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

/**
 * Resolves the TTS utterance text for word-popup vs sentence speak buttons:
 * - `speakSentence == false` -> specific word only (`reading`, falling back to `lemma`, then `surface`).
 * - `speakSentence == true` -> sentence context, falling back to the specific word only when blank.
 */
internal fun resolveWordSpeakText(
    word: ParsedWord,
    sentence: String?,
    speakSentence: Boolean,
): String {
    val wordText = word.reading.ifBlank { word.lemma.ifBlank { word.surface } }.trim()
    if (!speakSentence) return wordText
    return sentence?.trim().orEmpty().ifBlank { wordText }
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
 * Ergonomic, compact, and highly readable:
 * - Scalable popup card sizing (70% - 130%) configured in Settings
 * - Compact layout with reduced padding and clean vertical density
 * - Compact pitch accent graph repositioned directly left of the audio button in the header
 * - Recursive lookups: tapping words/kanji in definitions or example sentences pushes onto breadcrumb navigation
 * - Complete Kanji etymology, classical Kangxi radicals, stroke count & animated KanjiVG diagrams
 */
class WordDetailView(
    context: Context,
    @Suppress("unused") private val dict: Dictionary?,
    private val dark: Boolean = true,
) : LinearLayout(context) {

    // tokens
    private val ink = if (dark) Palette.NIGHT_INK else Palette.INK
    private val ink2 = if (dark) Palette.NIGHT_INK_2 else Palette.INK_2
    private val hair = if (dark) Palette.NIGHT_HAIRLINE else Palette.HAIRLINE
    private val surface = if (dark) Palette.NIGHT_CARD else Palette.PAPER
    private val accent = if (dark) 0xFF8C9EFF.toInt() else Palette.INDIGO

    // Scaling
    var scaleFactor: Float = runCatching { GakuApp.instance.settings.popupScale }.getOrDefault(1f)
        set(value) {
            val clamped = value.coerceIn(0.6f, 1.6f)
            if (field != clamped) {
                field = clamped
                applyScale()
                render()
                onContentChanged?.invoke()
            }
        }

    private val baseG = context.dpi(8)
    private val g get() = (baseG * scaleFactor).toInt().coerceAtLeast(context.dpi(4))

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
    private val readingTv = tv("", 12f, ink2)
    private val headTv = tv("", 24f, ink, bold = true).apply { includeFontPadding = false }
    private val headerPitchView = PitchGraphView(context).apply { visibility = GONE }
    private val audioBtn = tv("🔊", 14f, ink)
    private val freqTv = tv("", 10.5f, ink, bold = true)
    private val statusTv = tv("", 10.5f, ink, bold = true)
    private val inAnkiTv = tv("✓ Anki", 10f, Palette.MATCHA, bold = true).apply { visibility = GONE }
    private val seenNudgeTv = tv("", 10f, Palette.KIN, bold = true).apply { visibility = GONE }
    private val metaRow = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
    private val metaStrip = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val kanjiChipsScroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; visibility = GONE }
    private val kanjiChipsRow = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val subTv = tv("", 11.5f, ink2)
    private val body = LinearLayout(context).apply { orientation = VERTICAL }
    private val scroll = MaxHeightScrollView(context).apply { isVerticalScrollBarEnabled = true; isFillViewport = false; addView(body) }
    private val primaryRow = LinearLayout(context).apply { orientation = HORIZONTAL }
    private val secondaryScroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
    private val secondaryRow = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val message = tv("", 11.5f, Palette.KIN).apply { visibility = GONE }

    init {
        orientation = VERTICAL
        applyScale()
        elevation = context.dp(if (dark) 8f else 2f)

        // Breadcrumbs bar (only shown when stack.size > 1 in recursive mode)
        addView(crumbScroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = (g * 0.2f).toInt() })

        // Sticky Header (~10% vertical space): Headword + Reading + Pitch Accent graph + Audio + Status + Close
        val header = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val headCol = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(headTv)
            addView(readingTv.apply { setPadding((g * 0.4f).toInt(), 0, 0, 0) })
            addView(headerPitchView.apply { setPadding((g * 0.4f).toInt(), 0, 0, 0) })
        }
        header.addView(headCol, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = (g * 0.4f).toInt() })

        val topBtns = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }

        // Audio button (specific word TTS; sentence TTS lives on the top Speak button)
        audioBtn.apply {
            setPadding((g * 0.65f).toInt(), (g * 0.2f).toInt(), (g * 0.65f).toInt(), (g * 0.2f).toInt())
            background = pill(surface, hair)
            contentDescription = "Speak word"
            setOnClickListener { word?.let { actions?.onSpeak(it, speakSentence = false) } }
        }
        topBtns.addView(audioBtn, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            marginEnd = (g * 0.35f).toInt()
        })

        // Status Cycle pill
        topBtns.addView(statusTv.apply {
            setPadding((g * 0.65f).toInt(), (g * 0.2f).toInt(), (g * 0.65f).toInt(), (g * 0.2f).toInt())
        }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            marginEnd = (g * 0.35f).toInt()
        })

        // Close button
        topBtns.addView(tv("✕", 15f, ink2).apply {
            setPadding((g * 0.4f).toInt(), 0, (g * 0.2f).toInt(), 0)
            setOnClickListener { actions?.onClose() }
            contentDescription = "Close"
        })

        header.addView(topBtns, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(header)

        // Subtle divider separating sticky header from scrollable definitions
        addView(View(context).apply { setBackgroundColor(hair) }, LayoutParams(LayoutParams.MATCH_PARENT, context.dpi(1)).apply {
            topMargin = (g * 0.35f).toInt()
            bottomMargin = (g * 0.25f).toInt()
        })

        // Scrollable Definitions Body (~80% vertical space) - takes layout_weight = 1f
        metaRow.addView(metaStrip)
        kanjiChipsScroll.addView(kanjiChipsRow)
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        // Message banner
        addView(message, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = (g * 0.2f).toInt() })

        // Sticky Footer (~10% vertical space): Single consolidated action bar
        val bottomBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        bottomBar.addView(primaryRow, LayoutParams(0, (context.dpi(30) * scaleFactor).toInt(), 1.4f).apply {
            marginEnd = (g * 0.4f).toInt()
        })
        secondaryScroll.addView(secondaryRow)
        bottomBar.addView(secondaryScroll, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(bottomBar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = (g * 0.35f).toInt()
        })
    }

    private fun applyScale() {
        val padH = runCatching { (context.resources.getDimensionPixelSize(R.dimen.gaku_popup_padding_h) * scaleFactor).toInt() }.getOrDefault((context.dpi(10) * scaleFactor).toInt())
        val padV = runCatching { (context.resources.getDimensionPixelSize(R.dimen.gaku_popup_padding_v) * scaleFactor).toInt() }.getOrDefault((context.dpi(7) * scaleFactor).toInt())
        setPadding(padH, padV, padH, padV)
        background = GradientDrawable().apply {
            setColor(if (dark) (Palette.NIGHT or 0xFF000000.toInt()) else Palette.CARD)
            cornerRadius = context.dp(14f * scaleFactor)
            setStroke(context.dpi(1), hair)
        }
        readingTv.textSize = 11.5f * scaleFactor
        headTv.textSize = 21f * scaleFactor
        audioBtn.textSize = 13f * scaleFactor
        statusTv.textSize = 10f * scaleFactor
        subTv.textSize = 11f * scaleFactor
        (primaryRow.layoutParams as? LayoutParams)?.height = (context.dpi(30) * scaleFactor).toInt()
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
            val remaining = (totalAvail - fixedH).coerceAtLeast(context.dpi(60))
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

        val effectiveReading = w.reading.ifEmpty { head }
        val effectivePitches: List<Int> = if (w.pitchAccents.isNotEmpty()) {
            w.pitchAccents
        } else {
            runCatching { dict?.pitch(head, effectiveReading) }.getOrNull() ?: emptyList()
        }

        // Migaku pitch-accent coloring on the headword when pitch accent is known
        val primaryPitch = effectivePitches.firstOrNull()?.let { a ->
            Hatsuon.info(effectiveReading, a)
        }
        val headColor = if (primaryPitch != null && primaryPitch.pattern != Hatsuon.Pattern.UNKNOWN) {
            CardKit.patternColor(primaryPitch.pattern, dark)
        } else ink
        headTv.setTextColor(headColor)

        // Tapping headword kanji allows direct lookup
        headTv.setOnClickListener {
            if (head.length > 1 && head.any { Kana.isKanji(it) }) {
                val idx = head.indexOfFirst { Kana.isKanji(it) }
                if (idx >= 0) lookupFrom(head, idx)
            }
        }

        // Reading line: if standalone kanji, show on/kun readings from KanjiInfo if word reading is empty
        val kanjiReading = if (w.reading.isEmpty() && info.kanji.isNotEmpty()) {
            val k = info.kanji.first()
            (k.onyomi + k.kunyomi).take(3).joinToString(" · ")
        } else ""
        val displayedReading = if (w.reading.isNotEmpty() && w.reading != head) w.reading else kanjiReading
        readingTv.text = displayedReading
        readingTv.visibility = if (displayedReading.isEmpty()) GONE else VISIBLE

        // 1. Pitch Accent Graph directly to the left of the audio button in header
        val headerAccent = effectivePitches.firstOrNull()
        if (headerAccent != null && effectiveReading.isNotEmpty()) {
            val rd = effectiveReading
            val bg = if (dark) (Palette.NIGHT or 0xFF000000.toInt()) else Palette.CARD
            val pInfo = Hatsuon.info(rd, headerAccent)
            val col = CardKit.patternColor(pInfo.pattern, dark)
            headerPitchView.set(rd, headerAccent, col, bg, scale = 0.52f * scaleFactor, showKana = true)
            headerPitchView.visibility = VISIBLE
            var accentIdx = 0
            headerPitchView.isClickable = true
            headerPitchView.setOnClickListener {
                if (effectivePitches.size > 1) {
                    accentIdx = (accentIdx + 1) % effectivePitches.size
                    val acc = effectivePitches[accentIdx]
                    val inf = Hatsuon.info(rd, acc)
                    val c = CardKit.patternColor(inf.pattern, dark)
                    headerPitchView.set(rd, acc, c, bg, scale = 0.52f * scaleFactor, showKana = true)
                    headTv.setTextColor(c)
                    showMessage("${inf.pattern.ja} ${inf.pattern.en} ($acc) [${accentIdx + 1}/${effectivePitches.size}]")
                } else {
                    showMessage("${pInfo.pattern.ja} ${pInfo.pattern.en} ($headerAccent)")
                }
            }
        } else {
            headerPitchView.visibility = GONE
        }

        // Immersion metadata (5-state, In Anki, seen count)
        val immersion = runCatching { GakuApp.instance.immersion }.getOrNull()
        val imMeta = immersion?.getMeta(head, w.reading, w.status)
        val effectiveState = immersion?.effectiveState(w) ?: ImmersionState.fromWordStatus(w.status)

        // 1-tap Status Cycle pill
        val sc = effectiveState.underlineColor or 0xFF000000.toInt()
        statusTv.text = "${effectiveState.label} ↻"
        statusTv.setTextColor(if (dark) sc.lighten() else sc)
        statusTv.background = pill(sc and 0x00FFFFFF or 0x33000000, sc and 0x00FFFFFF or 0x66000000)
        statusTv.setPadding((g * 0.75f).toInt(), (g * 0.25f).toInt(), (g * 0.75f).toInt(), (g * 0.25f).toInt())
        statusTv.visibility = if (w.isLookupable) VISIBLE else GONE
        statusTv.setOnClickListener { actions?.onCycleStatus(w) }

        // Meta strip: 5-star frequency + In Anki + Seen-count smart nudge + Span Nudge (< / >)
        metaStrip.removeAllViews()
        val stars = FrequencyStars.fromRank(info.freq?.rank)
        if (stars != null) {
            freqTv.text = stars.badgeText()
            freqTv.setTextColor(stars.color.lighten())
            freqTv.background = pill(stars.color and 0x00FFFFFF or 0x2E000000, stars.color and 0x00FFFFFF or 0x80000000.toInt())
            freqTv.setPadding((g * 0.75f).toInt(), (g * 0.25f).toInt(), (g * 0.75f).toInt(), (g * 0.25f).toInt())
            metaStrip.addView(freqTv, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = (g * 0.4f).toInt() })
        } else if (info.freq != null) {
            val f = info.freq
            freqTv.text = f.label
            freqTv.setTextColor(f.color.lighten())
            freqTv.background = pill(f.color and 0x00FFFFFF or 0x2E000000, f.color and 0x00FFFFFF or 0x80000000.toInt())
            freqTv.setPadding((g * 0.75f).toInt(), (g * 0.25f).toInt(), (g * 0.75f).toInt(), (g * 0.25f).toInt())
            metaStrip.addView(freqTv, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = (g * 0.4f).toInt() })
        }

        if (imMeta?.inAnki == true) {
            inAnkiTv.visibility = VISIBLE
            inAnkiTv.setTextColor(if (dark) Palette.MATCHA.lighten() else Palette.MATCHA)
            inAnkiTv.background = pill(0x2E4E9A5B, 0x804E9A5B.toInt())
            inAnkiTv.setPadding((g * 0.75f).toInt(), (g * 0.25f).toInt(), (g * 0.75f).toInt(), (g * 0.25f).toInt())
            metaStrip.addView(inAnkiTv, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = (g * 0.4f).toInt() })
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
            seenNudgeTv.setPadding((g * 0.75f).toInt(), (g * 0.25f).toInt(), (g * 0.75f).toInt(), (g * 0.25f).toInt())
            metaStrip.addView(seenNudgeTv, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = (g * 0.4f).toInt() })
        }

        // Span-nudge controls (< / >)
        if (showSpanNudge && w.meta[CardCache.NESTED] == null && stack.size == 1 && w.surface.isNotEmpty()) {
            fun nudgeBtn(lbl: String, delta: Int) = tv(lbl, 10.5f, accent, bold = true).apply {
                setPadding((g * 0.75f).toInt(), (g * 0.25f).toInt(), (g * 0.75f).toInt(), (g * 0.25f).toInt())
                background = pill(surface, hair)
                setOnClickListener { actions?.onNudgeSpan(w, delta) }
            }
            metaStrip.addView(nudgeBtn("‹ Span", -1), LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = (g * 0.3f).toInt() })
            metaStrip.addView(nudgeBtn("Span ›", +1), LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        }
        metaRow.visibility = if (metaStrip.childCount > 0) VISIBLE else GONE

        // Quick Kanji chips strip
        kanjiChipsRow.removeAllViews()
        if (info.kanji.isNotEmpty()) {
            kanjiChipsScroll.visibility = VISIBLE
            info.kanji.forEach { k ->
                val chip = tv("${k.literal} ${k.meanings.firstOrNull().orEmpty().take(10)}", 11f, ink, bold = false).apply {
                    setPadding((g * 0.75f).toInt(), (g * 0.25f).toInt(), (g * 0.75f).toInt(), (g * 0.25f).toInt())
                    background = pill(surface, hair)
                    setOnClickListener { lookupFrom(k.literal, 0) }
                }
                kanjiChipsRow.addView(chip, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = (g * 0.4f).toInt() })
            }
        } else {
            kanjiChipsScroll.visibility = GONE
        }

        val sub = buildString {
            if (w.surface != w.lemma && w.surface.isNotEmpty()) append(w.surface).append(" → ").append(w.lemma)
            if (w.deinflection.isNotEmpty()) { if (isNotEmpty()) append("  ·  "); append(w.deinflection) }
        }
        subTv.text = sub; subTv.visibility = if (sub.isEmpty()) GONE else VISIBLE
        subTv.tapLookup()

        body.removeAllViews()

        // 1. Deinflections inside scrollable body
        if (sub.isNotEmpty()) {
            (subTv.parent as? android.view.ViewGroup)?.removeView(subTv)
            body.addView(subTv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = (g * 0.25f).toInt()
            })
        }

        // 2. Meta strip (Frequency + In Anki + Seen Nudge + Span Nudge) inside scrollable body
        if (metaStrip.childCount > 0) {
            (metaRow.parent as? android.view.ViewGroup)?.removeView(metaRow)
            body.addView(metaRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = (g * 0.3f).toInt()
            })
        }

        // 3. Quick Kanji chips strip inside scrollable body
        if (info.kanji.isNotEmpty()) {
            (kanjiChipsScroll.parent as? android.view.ViewGroup)?.removeView(kanjiChipsScroll)
            body.addView(kanjiChipsScroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = (g * 0.3f).toInt()
            })
        }

        // 4. Example sentence / context if available
        val sentenceText = w.meta["sentence"] ?: w.meta["context"]
        if (!sentenceText.isNullOrBlank()) {
            addSentenceContext(sentenceText, head)
        }

        // 2. Definitions or Kanji breakdown
        val lang = runCatching { GakuApp.instance.settings.definitionLanguage }.getOrDefault("en")
        val (mono, bi) = w.definitions.partition { it.monolingual }
        if (lang == "en") { addSenses(w, labelled = w.definitions.isNotEmpty()); addImported(bi + mono) }
        else { addImported(mono); addSenses(w, labelled = true); addImported(bi) }

        // If it's a kanji-focused lookup with no senses, show full rich kanji detail!
        if (w.senses.isEmpty() && w.definitions.isEmpty() && info.kanji.isNotEmpty()) {
            addKanjiDetail(info.kanji.first())
        } else {
            addKanji(info.kanji)
        }

        if (w.senses.isEmpty() && w.definitions.isEmpty() && info.kanji.isEmpty()) {
            body.addView(tv("No dictionary entry.", 13.5f, ink2))
        }

        addOthers(info.others)
        scroll.scrollTo(0, 0)

        renderActions(w)
        Log.d("GakuPerf", "card render ${w.lemma}: ${(System.nanoTime() - t0) / 1000}us cache=${if (cached != null) "hit" else "MISS"}")
    }

    private fun renderCrumbs() {
        crumbs.removeAllViews()
        if (stack.size <= 1) { crumbScroll.visibility = GONE; return }
        crumbScroll.visibility = VISIBLE
        crumbs.addView(tv("‹", 20f, accent, bold = true).apply {
            setPadding(0, 0, (g * 0.8f).toInt(), context.dpi(2)); setOnClickListener { back() }; contentDescription = "Back"
        })
        stack.forEachIndexed { i, s ->
            if (i > 0) crumbs.addView(tv(" › ", 11.5f, ink2))
            val last = i == stack.lastIndex
            crumbs.addView(tv(s.lemma.ifEmpty { s.surface }, 12f, if (last) ink else accent, bold = last).apply {
                if (!last) setOnClickListener { while (stack.size > i + 1) stack.removeAt(stack.lastIndex); render(); onContentChanged?.invoke() }
            })
        }
        crumbScroll.post { crumbScroll.fullScroll(FOCUS_RIGHT) }
    }

    private fun section(title: String) {
        body.addView(tv(title.uppercase(), 10f, ink2, bold = true).apply {
            letterSpacing = 0.08f
            setPadding(0, if (body.childCount == 0) 0 else (g * 0.8f).toInt(), 0, (g * 0.25f).toInt())
        })
    }

    private fun addSentenceContext(sentence: String, target: String) {
        section("Sentence Context")
        val sb = SpannableStringBuilder(sentence)
        val idx = sentence.indexOf(target)
        if (idx >= 0) {
            sb.setSpan(ForegroundColorSpan(accent), idx, idx + target.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(StyleSpan(Typeface.BOLD), idx, idx + target.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val sentTv = tv(sb, 13f, ink).apply {
            setLineSpacing(0f, 1.25f)
            setPadding(g, (g * 0.6f).toInt(), g, (g * 0.6f).toInt())
            background = GradientDrawable().apply {
                setColor(surface)
                cornerRadius = context.dp(10f * scaleFactor)
                setStroke(context.dpi(1), hair)
            }
            tapLookup()
        }
        body.addView(sentTv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = (g * 0.4f).toInt()
        })
    }

    private fun addSenses(w: ParsedWord, labelled: Boolean) {
        if (w.senses.isEmpty()) return
        if (labelled) section("JMdict · English")
        val chipSize = context.dp(10f * scaleFactor)
        w.senses.take(12).forEachIndexed { i, s ->
            val sb = SpannableStringBuilder()
            sb.append("${i + 1}", ForegroundColorSpan(accent), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(StyleSpan(Typeface.BOLD), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.append("  ")
            (s.pos + s.misc).distinct().take(4).forEach { p ->
                sb.append(p, ChipSpan(surface, ink2, chipSize, g * 0.5f, g * 0.4f), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            sb.append(s.glosses.joinToString("; "))
            if (s.info.isNotEmpty()) sb.append("  — ", ForegroundColorSpan(ink2), 0).append(s.info, ForegroundColorSpan(ink2), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            body.addView(tv(sb, 13.5f).apply { setLineSpacing(0f, 1.15f); setPadding(0, g / 6, 0, g / 3); tapLookup() })
        }
    }

    private fun addImported(defs: List<DictDefinition>) {
        defs.groupBy { it.dictionary }.forEach { (name, list) ->
            section(name)
            list.take(6).forEach { d ->
                val headSb = SpannableStringBuilder()
                headSb.append(d.term, StyleSpan(Typeface.BOLD), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                if (d.reading.isNotEmpty() && d.reading != d.term) headSb.append("【${d.reading}】")
                d.tags.take(4).forEach { t -> headSb.append(" "); headSb.append(t, ChipSpan(surface, ink2, context.dp(9.5f * scaleFactor), g * 0.5f, 0f), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
                body.addView(tv(headSb, 12.5f, ink2).apply { tapLookup() })
                d.glosses.take(8).forEach { gl ->
                    body.addView(tv(gl, if (d.monolingual) 14f else 13.5f).apply {
                        setLineSpacing(0f, if (d.monolingual) 1.25f else 1.15f); setPadding(0, g / 6, 0, g / 3); tapLookup()
                    })
                }
            }
        }
    }

    private fun addKanji(kanji: List<KanjiInfo>) {
        if (kanji.isEmpty()) return
        section("Kanji (${kanji.size})")
        kanji.forEach { k ->
            val tile = LinearLayout(context).apply {
                orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(g, (g * 0.75f).toInt(), g, (g * 0.75f).toInt())
                isClickable = true
                setOnClickListener { lookupFrom(k.literal, 0) }
            }

            // Left: Glyph + stroke count
            val glyphCol = LinearLayout(context).apply { orientation = VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
            glyphCol.addView(tv(k.literal, 26f, ink).apply {
                gravity = Gravity.CENTER; includeFontPadding = false
            }, LayoutParams((context.dpi(40) * scaleFactor).toInt(), (context.dpi(34) * scaleFactor).toInt()))
            k.strokes?.let {
                glyphCol.addView(tv("${it}画", 9.5f, ink2).apply { gravity = Gravity.CENTER })
            }
            tile.addView(glyphCol, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

            // Center: Meanings, Readings, Radical, Etymology, Meta
            val col = LinearLayout(context).apply { orientation = VERTICAL; setPadding((g * 1.25f).toInt(), 0, 0, 0) }
            val meaningsStr = k.meanings.joinToString(", ")
            col.addView(tv(meaningsStr, 13f, ink, bold = true).apply {
                maxLines = 2; ellipsize = TextUtils.TruncateAt.END; tapLookup()
            })

            val rd = buildString {
                if (k.onyomi.isNotEmpty()) append("音 ").append(k.onyomi.joinToString("・"))
                if (k.kunyomi.isNotEmpty()) { if (isNotEmpty()) append("   "); append("訓 ").append(k.kunyomi.joinToString("・")) }
            }
            if (rd.isNotEmpty()) col.addView(tv(rd, 11.5f, ink2).apply {
                maxLines = 2; ellipsize = TextUtils.TruncateAt.END; tapLookup()
            })

            // Radical & Etymology
            val rad = KanjiEtymology.findRadical(k.literal)
            val etym = KanjiEtymology.getEtymology(k.literal, k.meanings)
            val radEtym = buildString {
                if (rad != null) append("部首: ").append(rad.glyph).append(" (").append(rad.jaName).append(" · ").append(rad.enMeaning).append(")")
                else if (!k.radical.isNullOrBlank()) append("部首: ").append(k.radical)
                if (isNotEmpty()) append("  ·  ")
                append(etym.category)
            }
            if (radEtym.isNotEmpty()) {
                col.addView(tv(radEtym, 10.5f, accent).apply {
                    maxLines = 1; ellipsize = TextUtils.TruncateAt.END; tapLookup()
                })
            }

            // JLPT / Grade / Freq
            val meta = listOfNotNull(
                k.jlpt?.let { "N$it" },
                k.grade?.let { if (it <= 6) "Grade $it" else "Jōyō" },
                k.freq?.let { "#$it" }
            ).joinToString("  ·  ")
            if (meta.isNotEmpty()) col.addView(tv(meta, 10.5f, ink2))

            tile.addView(col, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

            // Stroke order button
            val panel = LinearLayout(context).apply { orientation = VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; visibility = GONE }
            val toggle = tv("筆順", 10.5f, accent, bold = true).apply {
                setPadding((g * 0.75f).toInt(), (g * 0.25f).toInt(), (g * 0.75f).toInt(), (g * 0.25f).toInt())
                background = pill(0, accent and 0x00FFFFFF or 0x66000000)
                contentDescription = "Stroke order"
                setOnClickListener {
                    if (panel.visibility == VISIBLE) { panel.visibility = GONE; onContentChanged?.invoke(); return@setOnClickListener }
                    if (panel.childCount == 0) buildStrokePanel(panel, k.literal, k)
                    panel.visibility = VISIBLE
                    (panel.getChildAt(0) as? StrokeOrderView)?.play()
                    onContentChanged?.invoke()
                }
            }
            tile.addView(toggle, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = (g * 0.4f).toInt(); marginEnd = (g * 0.4f).toInt() })
            tile.addView(tv("›", 16f, ink2))

            val wrap = LinearLayout(context).apply {
                orientation = VERTICAL
                background = GradientDrawable().apply { setColor(surface); cornerRadius = context.dp(10f * scaleFactor) }
                addView(tile); addView(panel)
            }
            body.addView(wrap, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = (g * 0.4f).toInt() })
        }
    }

    private fun addKanjiDetail(k: KanjiInfo) {
        section("Kanji Etymology & Stroke")
        val rad = KanjiEtymology.findRadical(k.literal)
        val etym = KanjiEtymology.getEtymology(k.literal, k.meanings)

        // Top card: Stroke order animation directly displayed!
        val strokeCard = LinearLayout(context).apply {
            orientation = VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply { setColor(surface); cornerRadius = context.dp(12f * scaleFactor) }
            setPadding(g, g, g, g)
        }
        val so = StrokeOrderView(context).apply {
            fromColor = accent; toColor = if (dark) Palette.VERMILION.lighten() else Palette.VERMILION
            gridColor = hair; numberColor = ink2
        }
        val strokeSize = (context.dpi(130) * scaleFactor).toInt()
        strokeCard.addView(so, LayoutParams(strokeSize, strokeSize))
        so.onLoaded = { ok -> if (ok) so.play() }
        strokeCard.addView(tv("${k.strokes ?: "?"}画 (strokes) · Tap diagram to replay", 11f, ink2).apply {
            gravity = Gravity.CENTER; setPadding(0, g / 2, 0, g / 4)
        })
        so.setChar(k.literal)
        body.addView(strokeCard, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = (g * 0.5f).toInt() })

        // Radical & Etymology Card
        val etymCard = LinearLayout(context).apply {
            orientation = VERTICAL
            background = GradientDrawable().apply { setColor(surface); cornerRadius = context.dp(10f * scaleFactor) }
            setPadding(g, (g * 0.75f).toInt(), g, (g * 0.75f).toInt())
        }
        val radTitle = if (rad != null) "部首: ${rad.glyph} (${rad.jaName} · ${rad.enMeaning}) · #${rad.number}"
                       else if (!k.radical.isNullOrBlank()) "部首: ${k.radical}" else ""
        if (radTitle.isNotEmpty()) {
            etymCard.addView(tv(radTitle, 12f, accent, bold = true).apply { tapLookup() })
        }
        etymCard.addView(tv("六書: ${etym.category}", 11.5f, ink, bold = true).apply {
            setPadding(0, g / 4, 0, 0); tapLookup()
        })
        if (etym.components.isNotEmpty()) {
            etymCard.addView(tv("構成: ${etym.components}", 11f, ink2).apply {
                setPadding(0, g / 4, 0, 0); tapLookup()
            })
        }
        if (etym.explanation.isNotEmpty()) {
            etymCard.addView(tv(etym.explanation, 12f, ink).apply {
                setLineSpacing(0f, 1.2f)
                setPadding(0, g / 3, 0, 0)
                tapLookup()
            })
        }
        body.addView(etymCard, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = (g * 0.5f).toInt() })

        // Definitions Card
        section("Definitions")
        val defCard = LinearLayout(context).apply {
            orientation = VERTICAL
            background = GradientDrawable().apply { setColor(surface); cornerRadius = context.dp(10f * scaleFactor) }
            setPadding(g, (g * 0.75f).toInt(), g, (g * 0.75f).toInt())
        }
        k.meanings.forEachIndexed { i, m ->
            val sb = SpannableStringBuilder()
            sb.append("${i + 1}.  ", ForegroundColorSpan(accent), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.append(m)
            defCard.addView(tv(sb, 13.5f, ink).apply {
                setPadding(0, g / 6, 0, g / 4); tapLookup()
            })
        }
        body.addView(defCard, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = (g * 0.5f).toInt() })

        // Readings
        val rdSb = StringBuilder()
        if (k.onyomi.isNotEmpty()) rdSb.append("音読み (On): ").append(k.onyomi.joinToString("、"))
        if (k.kunyomi.isNotEmpty()) {
            if (rdSb.isNotEmpty()) rdSb.append("\n")
            rdSb.append("訓読み (Kun): ").append(k.kunyomi.joinToString("、"))
        }
        if (rdSb.isNotEmpty()) {
            section("Readings")
            body.addView(tv(rdSb.toString(), 12.5f, ink2).apply {
                setLineSpacing(0f, 1.25f)
                setPadding(g, (g * 0.5f).toInt(), g, (g * 0.5f).toInt())
                background = GradientDrawable().apply { setColor(surface); cornerRadius = context.dp(10f * scaleFactor) }
                tapLookup()
            }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = (g * 0.5f).toInt() })
        }
    }

    private fun buildStrokePanel(panel: LinearLayout, literal: String, kanjiInfo: KanjiInfo? = null) {
        val so = StrokeOrderView(context).apply {
            fromColor = accent; toColor = if (dark) Palette.VERMILION.lighten() else Palette.VERMILION
            gridColor = hair; numberColor = ink2
        }
        val note = tv("Tap to replay", 10.5f, ink2).apply { gravity = Gravity.CENTER }
        so.onLoaded = { ok -> if (!ok) { so.visibility = GONE; note.text = "No stroke-order data for $literal" } }
        val size = (context.dpi(120) * scaleFactor).toInt()
        panel.addView(so, LayoutParams(size, size).apply { topMargin = (g * 0.4f).toInt() })
        panel.addView(note)

        // Show etymology explanation inside stroke panel if available
        val etym = KanjiEtymology.getEtymology(literal, kanjiInfo?.meanings.orEmpty())
        if (etym.explanation.isNotEmpty()) {
            val expTv = tv(etym.explanation, 11f, ink2).apply {
                gravity = Gravity.CENTER
                setPadding(g, (g * 0.3f).toInt(), g, 0)
                tapLookup()
            }
            panel.addView(expTv)
        }

        panel.addView(tv(CardKit.KANJIVG_CREDIT, 9f, ink2).apply { gravity = Gravity.CENTER; alpha = 0.7f; setPadding(0, (g * 0.2f).toInt(), 0, (g * 0.6f).toInt()) })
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
            row.addView(tv(sb, 13f).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END; tapLookup() }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            row.addView(tv("›", 16f, ink2).apply { setPadding(g, 0, 0, 0) })
            body.addView(row)
        }
    }

    private fun renderActions(w: ParsedWord) {
        primaryRow.removeAllViews(); secondaryRow.removeAllViews()
        primaryRow.background = GradientDrawable().apply { setColor(surface); cornerRadius = context.dp(8f * scaleFactor); setStroke(context.dpi(1), hair) }
        primaryRow.clipToOutline = true
        if (w.status.isNew) {
            segment("＋ Add", Palette.INDIGO, filled = true, weight = 1.5f) { actions?.onMine(w, MiningAction.ADD) }
            segment("Known", Palette.MATCHA) { actions?.onMine(w, MiningAction.NEVER_FORGET) }
            segment("Ignore", ink2) { actions?.onMine(w, MiningAction.BLACKLIST) }
        } else {
            val labels = mapOf(Grade.NOTHING to "Again", Grade.SOMETHING to "Barely", Grade.HARD to "Hard", Grade.GOOD to "Good", Grade.EASY to "Easy")
            val colors = mapOf(Grade.NOTHING to Palette.VERMILION, Grade.SOMETHING to 0xFFE67E22.toInt(), Grade.HARD to Palette.KIN, Grade.GOOD to Palette.MATCHA, Grade.EASY to accent)
            Grade.entries.forEach { gr -> segment(labels[gr] ?: gr.label, colors[gr]!!) { actions?.onGrade(w, gr) } }
        }
        secondaryChip("✦ Explain", fg = Color.WHITE, fill = Palette.INDIGO) { actions?.onExplainWord(w) }
        secondaryChip("⧉ Copy") { actions?.onCopy(w) }
        secondaryChip("＋ Anki", fg = if (dark) Palette.MATCHA.lighten() else Palette.MATCHA) { actions?.onAnki(w) }
        if (showEditButton && w.meta[CardCache.NESTED] == null) secondaryChip("✎ Edit") { actions?.onEditText() }
        if (!w.status.isNew) secondaryChip("↺ Reset") { actions?.onMine(w, MiningAction.RESET) }
    }

    private fun segment(label: String, color: Int, filled: Boolean = false, weight: Float = 1f, onClick: () -> Unit) {
        if (primaryRow.childCount > 0) primaryRow.addView(View(context).apply { setBackgroundColor(hair) }, LayoutParams(context.dpi(1), LayoutParams.MATCH_PARENT))
        primaryRow.addView(tv(label, 11.5f, if (filled) 0xFFFFFFFF.toInt() else (if (dark) color.lighten() else color), bold = true).apply {
            gravity = Gravity.CENTER; maxLines = 1
            if (filled) background = GradientDrawable().apply { setColor(color); cornerRadius = context.dp(7f * scaleFactor) }
            setOnClickListener { onClick() }
        }, LayoutParams(0, LayoutParams.MATCH_PARENT, weight))
    }

    private fun secondaryChip(label: String, fg: Int = ink2, fill: Int = 0, onClick: () -> Unit) {
        secondaryRow.addView(tv(label, 11f, fg, bold = true).apply {
            setPadding((g * 0.7f).toInt(), (g * 0.3f).toInt(), (g * 0.7f).toInt(), (g * 0.3f).toInt())
            background = pill(fill, if (fill != 0) 0 else hair)
            setOnClickListener { onClick() }
        }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = (g * 0.35f).toInt() })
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
        var isDragging = false
        setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dx = e.x; dy = e.y; t = e.eventTime
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!isDragging && hypot(e.x - dx, e.y - dy) > slop) {
                        isDragging = true
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!isDragging && hypot(e.x - dx, e.y - dy) < slop && e.eventTime - t < ViewConfiguration.getLongPressTimeout()) {
                        val off = offsetAt(this, e.x, e.y)
                        val s = text.toString()
                        if (off in s.indices && Kana.isJapanese(s[off])) {
                            lookupFrom(s, off)
                        }
                    }
                    true
                }
                else -> false
            }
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
        this.text = text; textSize = size * scaleFactor; setTextColor(color)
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
