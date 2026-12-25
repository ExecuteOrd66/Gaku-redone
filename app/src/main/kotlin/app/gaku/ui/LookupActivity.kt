package app.gaku.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.UnderlineSpan
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import app.gaku.GakuApp
import app.gaku.R
import app.gaku.cards.CardKit
import app.gaku.cards.Hatsuon
import app.gaku.dictionary.ReverseSearchResult
import app.gaku.engine.ImmersionState
import app.gaku.model.CardContext
import app.gaku.model.Grade
import app.gaku.model.Kana
import app.gaku.model.MiningAction
import app.gaku.model.ParsedText
import app.gaku.model.ParsedWord
import app.gaku.overlay.CardCache
import app.gaku.overlay.HeliumMarkdownRenderer
import app.gaku.overlay.WordActions
import app.gaku.overlay.WordDetailView
import app.gaku.overlay.dpi
import app.gaku.overlay.resolveWordSpeakText
import io.gaku.ai.ExplainRequest
import io.gaku.ai.ExplainStreamEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Manual lookup: typed text, "Look up in Gaku" (PROCESS_TEXT) and shared text. Same parser + card + TTS + Helium as the overlay. */
class LookupActivity : BaseActivity(), WordActions {

    private val app get() = GakuApp.instance
    private lateinit var input: EditText
    private lateinit var tokens: TextView
    private lateinit var reverseListHost: Col
    private lateinit var detailHost: FrameLayout
    private lateinit var detail: WordDetailView
    private var parsed: ParsedText? = null
    private var currentFocusedWord: ParsedWord? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Look up"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        val initial = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
            ?: intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        scrollPage {
            input = add(EditText(context).apply {
                hint = "Japanese text or English keyword"
                setText(initial)
                minLines = 2
                textSize = 18f
                imeOptions = EditorInfo.IME_ACTION_SEARCH
                setRawInputType(InputType.TYPE_CLASS_TEXT)
                setOnEditorActionListener { _, actionId, _ ->
                    if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_GO) {
                        parse()
                        true
                    } else false
                }
            }) as EditText
            row {
                addView(context.filledButton("Look up", color(R.color.gaku_primary), color(R.color.gaku_on_primary)) { parse() }.apply {
                    textSize = 14f; minHeight = px(44)
                }, lp(0, weight = 1.2f) { marginEnd = px(6) })
                addView(context.outlinedButton("🔊 Speak") {
                    val t = sentence().ifBlank { input.text.toString().trim() }
                    if (t.isNotEmpty()) app.tts.speakAsync(t, app.settings.toTtsConfig())
                }, lp(0, weight = 0.9f) { marginEnd = px(6) })
                addView(context.outlinedButton("✦ Explain") {
                    val currentWord = currentFocusedWord?.lemma?.ifEmpty { currentFocusedWord?.surface }
                    val t = currentFocusedWord?.let { "${it.lemma} 【${it.reading}】" } ?: input.text.toString().trim()
                    if (t.isNotEmpty()) openHeliumDialog(t, currentWord)
                }, lp(0, weight = 1f))
            }
            tokens = text("", 22f).apply { movementMethod = LinkMovementMethod.getInstance(); setLineSpacing(0f, 1.4f) }
            reverseListHost = add(Col(context)) as Col
            detailHost = add(FrameLayout(context)) as FrameLayout
        }
        detail = WordDetailView(this, app.dictionary, dark = false).apply { actions = this@LookupActivity; showEditButton = false }
        if (initial.isNotBlank()) parse()
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    private fun parse() {
        val t = input.text.toString().trim()
        if (t.isEmpty()) return
        val hasJapanese = t.any { Kana.isJapanese(it) }
        if (hasJapanese) {
            reverseListHost.removeAllViews()
            tokens.visibility = View.VISIBLE
            lifecycleScope.launch {
                tokens.text = "…"
                val p = app.parse(t)
                parsed = p
                runCatching { CardCache.prefetch(p.words) }
                renderTokens()
                p.error?.let { detail.showMessage(it) }
                p.words.firstOrNull { it.isLookupable }?.let { show(it) }
            }
        } else {
            // English-to-Japanese Reverse Lookup (like Takaboto)
            tokens.visibility = View.GONE
            reverseListHost.removeAllViews()
            detailHost.removeAllViews()
            lifecycleScope.launch {
                val searchingTv = TextView(this@LookupActivity).apply {
                    text = "Searching English definitions for \"$t\"…"
                    setTextColor(ink2())
                    setPadding(0, px(12), 0, px(12))
                }
                reverseListHost.addView(searchingTv)
                val results = withContext(Dispatchers.IO) {
                    app.dictionary.reverseSearch(t, maxResults = 30)
                }
                reverseListHost.removeView(searchingTv)
                if (results.isEmpty()) {
                    reverseListHost.addView(TextView(this@LookupActivity).apply {
                        text = "No Japanese dictionary matches found for \"$t\"."
                        setTextColor(ink2())
                        setPadding(0, px(12), 0, px(12))
                    })
                    return@launch
                }
                val headerTv = TextView(this@LookupActivity).apply {
                    text = "Reverse lookup · ${results.size} matches:"
                    textSize = 13f
                    setTextColor(ink2())
                    setPadding(0, px(8), 0, px(6))
                }
                reverseListHost.addView(headerTv)

                results.forEach { res ->
                    val parsedWord = toParsedWord(res)
                    reverseListHost.card {
                        (parent as? View)?.setOnClickListener { show(parsedWord) }
                        row {
                            gravity = Gravity.CENTER_VERTICAL
                            addView(TextView(context).apply {
                                text = res.term
                                textSize = 18f
                                setTypeface(null, Typeface.BOLD)
                                setTextColor(context.ink())
                            })
                            if (res.reading.isNotEmpty() && res.reading != res.term) {
                                addView(TextView(context).apply {
                                    text = " 【${res.reading}】"
                                    textSize = 14f
                                    setTextColor(context.ink2())
                                })
                            }
                            if (res.isCommon) {
                                addView(TextView(context).apply {
                                    text = " common "
                                    textSize = 10f
                                    setTextColor(color(R.color.gaku_on_primary))
                                    background = rounded(color(R.color.gaku_primary), px(4).toFloat())
                                }.apply {
                                    (layoutParams as? LinearLayout.LayoutParams)?.marginStart = px(8)
                                })
                            }
                        }
                        if (res.pos.isNotEmpty()) {
                            text(res.pos.joinToString(", "), 11.5f, color = color(R.color.gaku_accent))
                        }
                        text(res.glosses.take(3).joinToString("; "), 13.5f)
                    }
                }

                val firstWord = toParsedWord(results.first())
                show(firstWord)
            }
        }
    }

    private fun toParsedWord(res: ReverseSearchResult): ParsedWord {
        val entry = app.dictionary.entry(res.entryId)
        return ParsedWord(
            surface = res.term,
            start = 0,
            end = res.term.length,
            lemma = res.term,
            reading = res.reading,
            senses = entry.senses,
            status = app.userDb.status(res.term, res.reading),
            pitchAccents = app.dictionary.pitch(res.term, res.reading),
            deinflection = "",
            source = "JMdict",
            meta = mapOf("entries" to "${res.entryId}"),
        )
    }

    private fun renderTokens() {
        val p = parsed ?: return
        val sb = SpannableStringBuilder(p.text)
        val isDark = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
        val defaultInk = if (isDark) Palette.NIGHT_INK else Palette.INK

        for (w in p.words) {
            if (!w.isLookupable || w.end > sb.length) continue
            val stColor = app.immersion.effectiveState(w).underlineColor

            val term = w.lemma.ifEmpty { w.surface }
            val rd = w.reading.ifEmpty { term }
            val pitches = if (w.pitchAccents.isNotEmpty()) w.pitchAccents else runCatching { app.dictionary.pitch(term, rd) }.getOrDefault(emptyList())
            val pattern = if (pitches.isNotEmpty()) {
                Hatsuon.info(rd, pitches.first()).pattern
            } else Hatsuon.Pattern.UNKNOWN

            val tokenColor = if (pattern != Hatsuon.Pattern.UNKNOWN) {
                CardKit.patternColor(pattern, isDark)
            } else defaultInk

            val wordWithPitch = if (w.pitchAccents.isEmpty() && pitches.isNotEmpty()) w.copy(pitchAccents = pitches) else w

            sb.setSpan(object : ClickableSpan() {
                override fun onClick(v: View) = show(wordWithPitch)
                override fun updateDrawState(ds: TextPaint) {
                    ds.color = tokenColor
                    ds.isUnderlineText = false
                }
            }, w.start, w.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(object : UnderlineSpan() {
                override fun updateDrawState(ds: TextPaint) {
                    ds.isUnderlineText = true
                    ds.underlineColor = stColor
                    ds.underlineThickness = dpi(3).toFloat()
                }
            }, w.start, w.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        tokens.text = sb
        tokens.typeface = Typeface.DEFAULT
    }

    private fun show(w: ParsedWord) {
        currentFocusedWord = w
        lifecycleScope.launch(Dispatchers.IO) { runCatching { app.immersion.recordLookup(w) } }
        detail.bind(w, Int.MAX_VALUE)
        if (detail.parent == null) detailHost.addView(detail, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(16) })
    }

    private fun sentence() = parsed?.text.orEmpty()

    private fun contextFor(w: ParsedWord): CardContext? {
        val t = parsed?.text ?: return null
        if (w.meta[CardCache.NESTED] != null) return null
        if (w.start < 0 || w.end > t.length || w.start > w.end) return null
        return CardContext(t, w.start, w.end, w.surface, "lookup")
    }

    private fun update(w: ParsedWord, status: app.gaku.model.WordStatus, msg: String) {
        val p = parsed ?: return
        parsed = p.copy(words = p.words.map { if (it.lemma == w.lemma && it.reading == w.reading) it.copy(status = status) else it })
        renderTokens()
        detail.update(w.copy(status = status)); detail.showMessage(msg)
    }

    override fun onMine(word: ParsedWord, action: MiningAction) {
        lifecycleScope.launch {
            val r = app.review.mine(word, action, contextFor(word))
            val imState = when (action) {
                MiningAction.ADD -> ImmersionState.LEARNING
                MiningAction.NEVER_FORGET -> ImmersionState.KNOWN
                MiningAction.BLACKLIST -> ImmersionState.IGNORED
                MiningAction.RESET -> ImmersionState.UNKNOWN
            }
            withContext(Dispatchers.IO) { app.immersion.setState(word.lemma.ifEmpty { word.surface }, word.reading, imState) }
            update(word, r.status, r.message)
        }
    }

    override fun onGrade(word: ParsedWord, grade: Grade) {
        lifecycleScope.launch {
            val r = app.review.grade(word, grade, contextFor(word))
            withContext(Dispatchers.IO) { app.immersion.setState(word.lemma.ifEmpty { word.surface }, word.reading, ImmersionState.fromWordStatus(r.status)) }
            update(word, r.status, r.message)
        }
    }

    override fun onCycleStatus(word: ParsedWord) {
        lifecycleScope.launch {
            val meta = withContext(Dispatchers.IO) {
                val u = app.immersion.cycleState(word)
                app.userDb.setStatus(word.lemma.ifEmpty { word.surface }, word.reading, u.state.toWordStatus())
                u
            }
            update(word, meta.state.toWordStatus(), "Status → ${meta.state.label}")
        }
    }

    override fun onNudgeSpan(word: ParsedWord, deltaStart: Int) {
        val text = parsed?.text ?: return
        val nextStart = (word.start + deltaStart).coerceIn(0, (text.length - 1).coerceAtLeast(0))
        if (nextStart == word.start) return
        lifecycleScope.launch {
            val nudged = CardCache.lookupAt(text, nextStart) ?: return@launch
            detail.bind(nudged.copy(meta = nudged.meta - CardCache.NESTED), Int.MAX_VALUE)
        }
    }

    override fun onSpeak(word: ParsedWord, speakSentence: Boolean) {
        val sent = if (speakSentence) {
            sentence().ifBlank { input.text.toString().trim() }
        } else {
            ""
        }
        val text = resolveWordSpeakText(word, sent, speakSentence)
        if (text.isNotEmpty()) app.tts.speakAsync(text, app.settings.toTtsConfig())
    }

    override fun onExplainWord(word: ParsedWord) {
        val s = sentence().ifBlank { input.text.toString().trim() }
        if (s.isNotEmpty()) openHeliumDialog(s, word.lemma.ifEmpty { word.surface })
    }

    override fun onAnki(word: ParsedWord) {
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching { app.tts.synthesizeForExport(word.reading.ifEmpty { word.lemma }, app.settings.toTtsConfig()) }
                val r = app.review.sendToAnki(word, sentence())
                if (r.ok) app.immersion.markInAnki(word.lemma.ifEmpty { word.surface }, word.reading)
                r
            }
            detail.showMessage(res.message)
        }
    }

    override fun onCopy(word: ParsedWord) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Gaku", word.lemma))
        detail.showMessage("Copied 「${word.lemma}」")
    }

    override fun onClose() { detailHost.removeAllViews() }

    private fun openHeliumDialog(sentenceText: String, focusWord: String?) {
        val bodyTv = TextView(this).apply {
            text = "Thinking with Google Helium…"
            textSize = 14.5f
            setTextColor(ink())
            setLineSpacing(0f, 1.35f)
            setPadding(px(20), px(14), px(20), px(14))
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(this).apply { addView(bodyTv) }
        val cfg = app.settings.toHeliumConfig()
        val dialog = AlertDialog.Builder(this)
            .setTitle("✦ Explain (${cfg.resolvedModelId()})")
            .setView(scroll)
            .setPositiveButton("Close", null)
            .setNeutralButton("Settings") { _, _ -> startActivity(Intent(this, SettingsActivity::class.java)) }
            .create()
        val job = lifecycleScope.launch {
            val sb = StringBuilder()
            val req = ExplainRequest(
                sentence = sentenceText,
                selectedWord = focusWord,
                modelId = cfg.resolvedModelId(),
                thinkingLevel = cfg.thinkingLevel,
                targetLanguage = cfg.targetLanguage,
            )
            app.heliumClient.explain(req).collect { ev ->
                when (ev) {
                    is ExplainStreamEvent.Thinking -> bodyTv.text = "Thinking with ${cfg.resolvedModelId()}…"
                    is ExplainStreamEvent.Delta -> {
                        sb.append(ev.text)
                        bodyTv.text = HeliumMarkdownRenderer.render(sb.toString(), dark = Palette.isDark(this@LookupActivity))
                    }
                    is ExplainStreamEvent.Completed -> {
                        bodyTv.text = HeliumMarkdownRenderer.render(ev.fullMarkdown, dark = Palette.isDark(this@LookupActivity))
                    }
                    is ExplainStreamEvent.Error -> {
                        bodyTv.text = ev.message + if (ev.needsApiKey) "\n\nOpen Settings → Google Helium AI to add your free Google AI Studio key." else ""
                    }
                }
            }
        }
        dialog.setOnDismissListener { job.cancel() }
        dialog.show()
    }
}
