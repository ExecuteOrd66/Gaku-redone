package app.gaku.ui

import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.format.DateUtils
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import app.gaku.GakuApp
import app.gaku.R
import app.gaku.fsrs.Rating
import app.gaku.model.ParsedWord
import app.gaku.cards.CardKit
import app.gaku.cards.StrokeOrderView
import app.gaku.model.KanjiInfo
import app.gaku.model.Kana
import app.gaku.srs.local.LocalCard
import app.gaku.srs.local.formatInterval
import app.gaku.srs.local.label
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Focused sentence-context review of local FSRS cards: sentence front, reading/pitch/definitions on the back, four grade buttons. */
class ReviewActivity : BaseActivity() {

    private val app get() = GakuApp.instance
    private val accent get() = color(R.color.gaku_accent)

    private lateinit var progressText: TextView
    private lateinit var modeChip: TextView
    private lateinit var progressBar: LinearProgressIndicator
    private lateinit var header: TextView
    private lateinit var cardView: MaterialCardView
    private lateinit var sentence: TextView
    private lateinit var tapHint: TextView
    private lateinit var answer: Col
    private lateinit var lemmaView: TextView
    private lateinit var readingView: TextView
    private lateinit var pitchBox: LinearLayout
    private lateinit var defsHeader: TextView
    private lateinit var defsBox: Col
    private lateinit var sentHeader: TextView
    private lateinit var backSentence: TextView
    private lateinit var kanjiHeader: TextView
    private lateinit var kanjiBox: Col
    private lateinit var scroller: ScrollView
    private val dark get() = Palette.isDark(this)
    private lateinit var bottomBar: LinearLayout
    private lateinit var showBtn: MaterialButton
    private lateinit var gradeRow: LinearLayout
    private lateinit var empty: LinearLayout
    private lateinit var emptySub: TextView
    private val gradeBtns = LinkedHashMap<Rating, MaterialButton>()
    private var canUndo = false

    private var current: LocalCard? = null
    private var revealed = false
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Review"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(color(R.color.gaku_paper)) }

        // top: progress
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(px(20), px(4), px(20), px(8))
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                progressText = TextView(context).apply { textSize = 13f; typeface = MEDIUM; setTextColor(ink2()) }
                addView(progressText, lp(0, weight = 1f))
                modeChip = chip("Remote SRS mode", color(R.color.gaku_kin)).apply { visibility = View.GONE }
                addView(modeChip)
            })
            progressBar = LinearProgressIndicator(context).apply {
                max = 1000; trackCornerRadius = px(4); trackThickness = px(6)
                setIndicatorColor(color(R.color.gaku_primary)); trackColor = color(R.color.gaku_hairline)
            }
            addView(progressBar, lp { topMargin = px(8) })
        })

        // middle: card / empty state — Lapis-style: front = target (sentence with word highlighted, or the word), back =
        // word with reading, pitch graph + pattern, definitions with POS chips, the sentence, then a kanji breakdown.
        val body = Col(this).apply {
            setPadding(px(16), px(8), px(16), px(24))
            header = text("", 13f, color = ink2()).apply { visibility = View.GONE }
            val inner = Col(context).apply {
                setPadding(px(22), px(36), px(22), px(28))
                sentence = text("", 26f).apply { setLineSpacing(px(4).toFloat(), 1.45f); gravity = Gravity.CENTER_HORIZONTAL }
                tapHint = text("Tap to reveal", 12f, color = ink2()).apply { gravity = Gravity.CENTER_HORIZONTAL; setPadding(0, px(24), 0, 0) }
                answer = Col(context).apply { visibility = View.GONE }
                addView(answer, lp())
            }
            cardView = MaterialCardView(context).apply {
                addView(inner); isClickable = true; isFocusable = true
                setOnClickListener { if (!revealed) reveal() }
            }
            addView(cardView, lp { topMargin = px(4) })
            answer.apply {
                readingView = text("", 16f, color = ink2()).apply { gravity = Gravity.CENTER_HORIZONTAL; letterSpacing = 0.08f; setPadding(0, 0, 0, 0) }
                lemmaView = text("", 40f, true).apply { gravity = Gravity.CENTER_HORIZONTAL; includeFontPadding = false; setPadding(0, 0, 0, px(4)) }
                pitchBox = LinearLayout(context).apply { gravity = Gravity.CENTER_HORIZONTAL }
                addView(pitchBox, lp { topMargin = px(10) })
                defsHeader = sectionLabel(this, "Definitions")
                defsBox = Col(context).also { addView(it, lp()) }
                sentHeader = sectionLabel(this, "Sentence")
                backSentence = text("", 18f).apply { setLineSpacing(px(2).toFloat(), 1.35f) }
                kanjiHeader = sectionLabel(this, "Kanji")
                kanjiBox = Col(context).also { addView(it, lp()) }
            }
            empty = emptyState().also { addView(it, lp { topMargin = px(48) }) }
        }
        scroller = ScrollView(this).apply { addView(body); isFillViewport = true }
        root.addView(scroller, lp(h = 0, weight = 1f))

        // bottom: action bar
        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(px(12), px(10), px(12), px(12))
            setBackgroundColor(color(R.color.gaku_card))
            showBtn = filledButton("Show answer", color(R.color.gaku_primary), color(R.color.gaku_on_primary)) { reveal() }
            addView(showBtn)
            gradeRow = LinearLayout(context).apply {
                for (r in Rating.entries) {
                    val b = MaterialButton(context).apply {
                        isAllCaps = false; textSize = 13f; typeface = MEDIUM
                        backgroundTintList = ColorStateList.valueOf(colorFor(r)); setTextColor(0xFFFFFFFF.toInt())
                        cornerRadius = px(14); minHeight = px(60); insetTop = 0; insetBottom = 0
                        setPadding(px(4), px(6), px(4), px(6))
                        setOnClickListener { grade(r) }
                    }
                    gradeBtns[r] = b
                    addView(b, lp(0, weight = 1f) { marginStart = px(3); marginEnd = px(3) })
                }
            }
            addView(gradeRow)
        }
        bottomBar.addView(View(this).apply { setBackgroundColor(color(R.color.gaku_hairline)) }, 0, lp(h = px(1)) { bottomMargin = px(10); marginStart = -px(12); marginEnd = -px(12) })
        bottomBar.setPadding(px(12), 0, px(12), px(12))
        root.addView(bottomBar)
        setContentView(root)
        load()
    }

    private fun emptyState() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; visibility = View.GONE
        addView(FrameLayout(context).apply {
            background = rounded(withAlpha(Palette.MATCHA, 0.15f), px(60).toFloat())
            addView(TextView(context).apply { text = "済"; textSize = 52f; setTextColor(color(R.color.gaku_matcha)); gravity = Gravity.CENTER },
                FrameLayout.LayoutParams(-1, -1))
        }, lp(px(120), px(120)))
        addView(TextView(context).apply { text = "All done"; textSize = 26f; typeface = MEDIUM; gravity = Gravity.CENTER; setTextColor(ink()); setPadding(0, px(24), 0, 0) })
        emptySub = TextView(context).apply { textSize = 15f; setTextColor(ink2()); gravity = Gravity.CENTER; setPadding(px(24), px(8), px(24), px(24)); setLineSpacing(0f, 1.35f) }
        addView(emptySub)
        addView(outlinedButton("Back to dashboard") { finish() })
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, "Undo").setIcon(R.drawable.ic_gaku_undo).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        menu.findItem(1)?.apply { isEnabled = canUndo; icon?.alpha = if (canUndo) 255 else 80 }
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == 1) { undo(); return true }
        return super.onOptionsItemSelected(item)
    }

    private fun colorFor(r: Rating) = when (r) {
        Rating.AGAIN -> Palette.VERMILION; Rating.HARD -> Palette.KIN
        Rating.GOOD -> Palette.MATCHA; Rating.EASY -> Palette.INDIGO
    }

    private fun load(excludeId: Long? = null, forced: LocalCard? = null) {
        lifecycleScope.launch {
            val (counts, next, undoable) = withContext(Dispatchers.IO) {
                val now = System.currentTimeMillis()
                Triple(app.review.local.counts(now), forced ?: app.review.local.next(now, excludeId = excludeId) ?: app.review.local.next(now), app.review.local.canUndo())
            }
            val remaining = counts.due + counts.newAvailable
            progressText.text = "${counts.reviewedToday} done  ·  ${counts.due} due  ·  ${counts.newAvailable} new"
            val total = counts.reviewedToday + remaining
            progressBar.setProgressCompat(if (total == 0) 1000 else counts.reviewedToday * 1000 / total, true)
            modeChip.visibility = if (app.review.isLocalMode()) View.GONE else View.VISIBLE
            header.visibility = View.GONE
            canUndo = undoable; invalidateOptionsMenu()
            current = next; revealed = false
            if (next == null) {
                cardView.visibility = View.GONE; bottomBar.visibility = View.GONE
                progressBar.setIndicatorColor(Palette.MATCHA)
                empty.visibility = View.VISIBLE
                emptySub.text = counts.nextDue?.let {
                    "Next review " + DateUtils.getRelativeTimeSpanString(it, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS) +
                        ".\nReviewed ${counts.reviewedToday} today."
                } ?: "No cards yet. Mine words with ADD while reading to create cards."
                return@launch
            }
            progressBar.setIndicatorColor(color(R.color.gaku_primary))
            empty.visibility = View.GONE; cardView.visibility = View.VISIBLE; bottomBar.visibility = View.VISIBLE
            showBtn.visibility = View.VISIBLE; gradeRow.visibility = View.GONE; answer.visibility = View.GONE; tapHint.visibility = View.VISIBLE
            sentence.visibility = View.VISIBLE
            if (next.sentence.isBlank() || next.sentence.trim() == next.lemma || next.sentence.trim() == next.surface) { sentence.text = next.lemma; sentence.textSize = 44f; sentence.typeface = MEDIUM }
            else { sentence.text = sentenceText(next, false); sentence.textSize = 26f; sentence.typeface = android.graphics.Typeface.DEFAULT }
            scroller.scrollTo(0, 0)
            StrokeOrderView.prefetch(this@ReviewActivity, next.lemma.filter { Kana.isKanji(it) })
        }
    }

    private fun sentenceText(c: LocalCard, withReading: Boolean): CharSequence {
        val sb = SpannableStringBuilder(c.sentence)
        val s = c.ctxStart.coerceIn(0, sb.length); val e = c.ctxEnd.coerceIn(s, sb.length)
        if (e > s) {
            sb.setSpan(StyleSpan(Typeface.BOLD), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(ForegroundColorSpan(accent), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(BackgroundColorSpan(withAlpha(accent, 0.12f)), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (withReading && c.reading.isNotBlank() && c.reading != c.surface) {
                val r = "（${c.reading}）"
                sb.insert(e, r)
                sb.setSpan(RelativeSizeSpan(0.6f), e, e + r.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(ForegroundColorSpan(accent), e, e + r.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        return sb
    }

    private fun reveal() {
        val c = current ?: return
        if (revealed) return
        revealed = true
        sentence.visibility = View.GONE
        answer.visibility = View.VISIBLE; tapHint.visibility = View.GONE
        showBtn.visibility = View.GONE; gradeRow.visibility = View.VISIBLE
        val showReading = c.reading.isNotBlank() && c.reading != c.lemma
        readingView.text = if (showReading) c.reading else ""; readingView.visibility = if (showReading) View.VISIBLE else View.GONE
        lemmaView.text = c.lemma
        pitchBox.removeAllViews(); pitchBox.visibility = View.GONE
        defsBox.removeAllViews(); defsBox.addView(TextView(this).apply { text = "…"; setTextColor(ink2()) })
        val hasSentence = c.sentence.isNotBlank() && c.sentence.trim() != c.lemma && c.sentence.trim() != c.surface
        sentHeader.visibility = if (hasSentence) View.VISIBLE else View.GONE
        backSentence.visibility = sentHeader.visibility
        if (hasSentence) backSentence.text = sentenceText(c, true)
        kanjiBox.removeAllViews(); kanjiHeader.visibility = View.GONE
        scroller.scrollTo(0, 0)
        val now = System.currentTimeMillis()
        val preview = runCatching { app.review.local.scheduler().preview(c.state, now) }.getOrNull()
        for ((r, b) in gradeBtns) {
            val due = preview?.get(r)?.due
            b.text = if (due != null) {
                val iv = formatInterval(due - now)
                SpannableString("${r.label()}\n$iv").apply {
                    setSpan(RelativeSizeSpan(0.85f), length - iv.length, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    setSpan(ForegroundColorSpan(0xD9FFFFFF.toInt()), length - iv.length, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            } else r.label()
        }
        lifecycleScope.launch {
            data class Back(val word: ParsedWord?, val accents: List<Int>, val kanji: List<KanjiInfo>)
            val back = withContext(Dispatchers.IO) {
                val w = runCatching { lookup(c) }.getOrNull()
                val p = w?.pitchAccents?.takeIf { it.isNotEmpty() } ?: runCatching { app.dictionary.pitch(c.lemma, c.reading) }.getOrDefault(emptyList())
                val chars = c.lemma.filter { Kana.isKanji(it) && it != '々' }.map { it.toString() }.distinct()
                val k = runCatching { app.dictionary.kanjiBatch(chars) }.getOrDefault(emptyMap())
                Back(w, p, chars.mapNotNull { k[it] })
            }
            if (current?.id != c.id) return@launch
            val reading = c.reading.ifBlank { back.word?.reading.orEmpty() }
            if (!showReading && reading.isNotBlank() && reading != c.lemma) { readingView.text = reading; readingView.visibility = View.VISIBLE }
            if (back.accents.isNotEmpty() && reading.isNotBlank()) {
                back.accents.distinct().take(3).forEach { a ->
                    pitchBox.addView(CardKit.pitchBlock(this@ReviewActivity, reading, a, dark, color(R.color.gaku_card), scale = 1.1f, center = true),
                        lp(LinearLayout.LayoutParams.WRAP_CONTENT) { marginStart = px(10); marginEnd = px(10) })
                }
                pitchBox.visibility = View.VISIBLE
            }
            renderDefinitions(back.word)
            renderKanji(back.kanji)
        }
    }

    private suspend fun lookup(c: LocalCard): ParsedWord? {
        val p = app.parse(c.lemma)
        return p.words.firstOrNull { it.lemma == c.lemma && (c.reading.isBlank() || it.reading == c.reading) && it.isLookupable }
            ?: p.words.firstOrNull { it.lemma == c.lemma && it.isLookupable }
            ?: p.words.firstOrNull { it.isLookupable }
    }

    private fun sectionLabel(parent: Col, t: String) = parent.text(t.uppercase(), 11f, true, ink2()).apply {
        letterSpacing = 0.14f; setPadding(0, px(22), 0, px(6))
    }

    private fun posChip(t: String) = TextView(this).apply {
        text = t; textSize = 11f; typeface = MEDIUM; setTextColor(color(R.color.gaku_primary))
        setPadding(px(8), px(2), px(8), px(2))
        background = rounded(withAlpha(color(R.color.gaku_primary), if (dark) 0.22f else 0.10f), px(99).toFloat())
    }

    private fun renderDefinitions(w: ParsedWord?) {
        defsBox.removeAllViews()
        if (w == null || (w.senses.isEmpty() && w.definitions.isEmpty())) {
            defsBox.text(if (w == null) "No dictionary entry found." else "No definitions.", 15f, color = ink2()); return
        }
        var lastPos: List<String>? = null
        w.senses.take(8).forEachIndexed { i, s ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(TextView(this).apply {
                text = "${i + 1}"; textSize = 13f; typeface = MEDIUM; gravity = Gravity.CENTER
                setTextColor(color(R.color.gaku_on_primary)); background = rounded(color(R.color.gaku_primary), px(11).toFloat())
            }, lp(px(22), px(22)) { topMargin = px(3); marginEnd = px(10) })
            val col = Col(this)
            val tags = (s.pos + s.misc).distinct().take(4)
            if (tags.isNotEmpty() && tags != lastPos) {
                col.addView(LinearLayout(this).apply { tags.forEach { t -> addView(posChip(t), lp(LinearLayout.LayoutParams.WRAP_CONTENT) { marginEnd = px(4) }) } },
                    lp { bottomMargin = px(2) })
            }
            lastPos = tags.takeIf { it.isNotEmpty() } ?: lastPos
            val sb = SpannableStringBuilder(s.glosses.joinToString("; "))
            if (s.info.isNotEmpty()) { val st = sb.length; sb.append("  — ${s.info}"); sb.setSpan(ForegroundColorSpan(ink2()), st, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
            col.text(sb, 16f).apply { setPadding(0, px(1), 0, 0) }
            row.addView(col, lp(0, weight = 1f))
            defsBox.addView(row, lp { bottomMargin = px(8) })
        }
        for (d in w.definitions.take(4)) {
            defsBox.text(d.dictionary, 12f, true, ink2()).apply { setPadding(0, px(10), 0, px(2)) }
            defsBox.text(d.glosses.joinToString("\n"), 15f)
        }
    }

    private fun renderKanji(list: List<KanjiInfo>) {
        kanjiBox.removeAllViews()
        kanjiHeader.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
        val alt = color(R.color.gaku_card_alt)
        for (k in list) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(px(10), px(10), px(14), px(10)); background = rounded(alt, px(14).toFloat())
            }
            val so = StrokeOrderView(this).apply {
                fromColor = color(R.color.gaku_primary).let { if (dark) CardKit.lighten(CardKit.lighten(it)) else it }
                toColor = if (dark) CardKit.lighten(Palette.VERMILION) else Palette.VERMILION
                gridColor = color(R.color.gaku_hairline); numberColor = ink2()
                background = rounded(color(R.color.gaku_card), px(10).toFloat())
            }
            so.onLoaded = { ok -> if (!ok) so.visibility = View.GONE }
            so.setChar(k.literal)
            row.addView(so, lp(px(96), px(96)) { marginEnd = px(14) })
            val col = Col(this)
            col.addView(LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(context).apply { text = k.literal; textSize = 24f; typeface = MEDIUM; setTextColor(ink()); includeFontPadding = false })
                addView(TextView(context).apply {
                    text = k.meanings.take(3).joinToString(", "); textSize = 15f; typeface = MEDIUM; setTextColor(ink())
                    maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
                }, lp(0, weight = 1f) { marginStart = px(10) })
            })
            if (k.onyomi.isNotEmpty()) col.text("音  " + k.onyomi.take(3).joinToString("・"), 13f, color = ink2())
            if (k.kunyomi.isNotEmpty()) col.text("訓  " + k.kunyomi.take(3).joinToString("・"), 13f, color = ink2())
            val meta = listOfNotNull(k.strokes?.let { "${it} strokes" }, k.jlpt?.let { "N$it" }, k.grade?.let { if (it <= 6) "Grade $it" else "Jōyō" }).joinToString("  ·  ")
            if (meta.isNotEmpty()) col.text(meta, 11.5f, color = ink2())
            row.addView(col, lp(0, weight = 1f))
            kanjiBox.addView(row, lp { bottomMargin = px(8) })
        }
        if (list.isNotEmpty()) kanjiBox.text("Tap a diagram to animate · " + CardKit.KANJIVG_CREDIT, 10.5f, color = ink2()).apply { gravity = Gravity.CENTER_HORIZONTAL; alpha = 0.75f }
    }

    private fun grade(r: Rating) {
        val c = current ?: return
        if (busy || !revealed) return
        busy = true
        lifecycleScope.launch {
            val out = withContext(Dispatchers.IO) {
                runCatching {
                    val o = app.review.local.review(c, r)
                    app.userDb.setStatus(c.lemma, c.reading, o.status)
                    o
                }
            }
            busy = false
            out.exceptionOrNull()?.let { header.text = "Review failed: ${it.message}"; header.visibility = View.VISIBLE; return@launch }
            load(excludeId = c.id)
        }
    }

    private fun undo() {
        if (busy || !canUndo) return
        lifecycleScope.launch {
            val restored = withContext(Dispatchers.IO) { app.review.local.undo() }
            if (restored != null) withContext(Dispatchers.IO) { app.userDb.setStatus(restored.lemma, restored.reading, app.review.local.project(restored)) }
            load(forced = restored)
        }
    }
}
