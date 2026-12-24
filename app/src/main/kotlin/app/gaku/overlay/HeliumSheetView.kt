package app.gaku.overlay

import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.gaku.GakuApp
import app.gaku.ui.Palette
import io.gaku.ai.ExplainRequest
import io.gaku.ai.ExplainStreamEvent
import io.gaku.ai.HeliumConfig
import io.gaku.ai.ThinkingLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlin.math.min

/**
 * Lightweight Markdown-to-Spannable formatter tuned for Google Helium's 5 structured Japanese
 * explanation sections inside the Sumi Ink overlay bottom sheet.
 */
object HeliumMarkdownRenderer {
    fun render(markdown: String, dark: Boolean = true): CharSequence {
        val ink = if (dark) Palette.NIGHT_INK else Palette.INK
        val ink2 = if (dark) Palette.NIGHT_INK_2 else Palette.INK_2
        val headerColor = if (dark) 0xFF9FA8DA.toInt() else Palette.INDIGO
        val codeBg = if (dark) 0x33FFFFFF else 0x161F2328
        val bulletAccent = if (dark) 0xFFE8C468.toInt() else Palette.KIN

        val sb = SpannableStringBuilder()
        val lines = markdown.replace("\r\n", "\n").split('\n')
        lines.forEachIndexed { idx, rawLine ->
            val trimmed = rawLine.trimEnd()
            when {
                trimmed.startsWith("## ") -> {
                    if (sb.isNotEmpty() && sb.last() != '\n') sb.append('\n')
                    if (sb.isNotEmpty()) sb.append('\n')
                    val title = trimmed.removePrefix("## ").trim()
                    val start = sb.length
                    sb.append(title.uppercase())
                    sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(ForegroundColorSpan(headerColor), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(RelativeSizeSpan(0.84f), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.append('\n')
                }
                trimmed.startsWith("### ") -> {
                    val title = trimmed.removePrefix("### ").trim()
                    val start = sb.length
                    sb.append(title)
                    sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(ForegroundColorSpan(ink), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.append('\n')
                }
                trimmed.startsWith("- ") || trimmed.startsWith("* ") -> {
                    val bulletStart = sb.length
                    sb.append("• ")
                    sb.setSpan(ForegroundColorSpan(bulletAccent), bulletStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(StyleSpan(Typeface.BOLD), bulletStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    appendInline(sb, trimmed.substring(2), ink, codeBg)
                    sb.append('\n')
                }
                trimmed.isBlank() -> {
                    if (sb.isNotEmpty() && !sb.endsWith("\n\n")) sb.append('\n')
                }
                else -> {
                    appendInline(sb, trimmed, ink, codeBg)
                    if (idx < lines.lastIndex) sb.append('\n')
                }
            }
        }
        return sb.trimEnd()
    }

    private fun appendInline(sb: SpannableStringBuilder, text: String, ink: Int, codeBg: Int) {
        var i = 0
        while (i < text.length) {
            when {
                text.startsWith("**", i) -> {
                    val close = text.indexOf("**", i + 2)
                    if (close > i + 2) {
                        val s = sb.length
                        sb.append(text.substring(i + 2, close))
                        sb.setSpan(StyleSpan(Typeface.BOLD), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        sb.setSpan(ForegroundColorSpan(ink), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        i = close + 2
                    } else {
                        sb.append(text[i++])
                    }
                }
                text[i] == '`' -> {
                    val close = text.indexOf('`', i + 1)
                    if (close > i + 1) {
                        val s = sb.length
                        sb.append(' ').append(text.substring(i + 1, close)).append(' ')
                        sb.setSpan(TypefaceSpan("monospace"), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        sb.setSpan(BackgroundColorSpan(codeBg), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        i = close + 1
                    } else {
                        sb.append(text[i++])
                    }
                }
                else -> sb.append(text[i++])
            }
        }
    }
}

/**
 * Sumi Ink overlay bottom sheet for 1-tap "Explain with Google Helium" (`gemini-helium`).
 * Supports:
 * - Live SSE Markdown streaming + subtle thinking shimmer
 * - Cache / live model badge (`gemini-helium • cached` / `live`)
 * - Multimodal toggle to attach cropped OCR image (recovers visual kanji errors)
 * - Speak, Copy, and Deeper (`medium`) re-run actions
 * - Inline zero-key onboarding card linking to AI Studio (`aistudio.google.com/api-keys`) with 1-tap Verify & Save
 */
class HeliumSheetView(
    private val ctx: Context,
    private val scrim: Scrim? = null,
    private val onSpeak: (String) -> Unit = {},
    private val onDismissed: () -> Unit = {},
) {
    private val wm = ctx.getSystemService(WindowManager::class.java)
    private val app get() = GakuApp.instance
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var explainJob: Job? = null
    private var shimmerAnim: ValueAnimator? = null

    private var currentSentence: String = ""
    private var currentWord: String? = null
    private var currentCropJpeg: ByteArray? = null
    private var includeCrop: Boolean = false
    private var currentMarkdown: String = ""
    private var currentThinking: ThinkingLevel = ThinkingLevel.LOW
    private var currentFocusable: Boolean = false

    val isShowing: Boolean get() = root.isAttachedToWindow

    private val g = ctx.dpi(8)
    private val accent = 0xFF8C9EFF.toInt()

    private val modelBadge = pillText("gemini-helium", 0xFFCFD8FF.toInt(), 0x333949AB)
    private val cropToggleChip = pillText("🖼 Crop: Off", Palette.NIGHT_INK_2, Palette.NIGHT_CARD)
    private val contextBanner = TextView(ctx).apply {
        textSize = 13f
        setTextColor(Palette.NIGHT_INK_2)
        maxLines = 2
        setPadding(0, g / 2, 0, g / 2)
    }
    private val shimmerBar = View(ctx).apply {
        background = GradientDrawable().apply {
            setColor(Palette.INDIGO)
            cornerRadius = ctx.dp(4f)
        }
        visibility = View.GONE
    }
    private val statusLine = TextView(ctx).apply {
        textSize = 12f
        setTextColor(Palette.KIN)
        setPadding(0, g / 2, 0, g / 2)
        visibility = View.GONE
    }
    private val markdownView = TextView(ctx).apply {
        textSize = 14.5f
        setTextColor(Palette.NIGHT_INK)
        setLineSpacing(0f, 1.38f)
        setTextIsSelectable(true)
    }
    private val contentScroll = ScrollView(ctx).apply {
        isVerticalScrollBarEnabled = true
        addView(markdownView)
    }
    private val onboardingCard = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(g + g / 2, g + g / 2, g + g / 2, g + g / 2)
        background = GradientDrawable().apply {
            setColor(Palette.NIGHT_CARD)
            cornerRadius = ctx.dp(14f)
            setStroke(ctx.dpi(1), 0x663949AB)
        }
        visibility = View.GONE
    }
    private val apiKeyInput = EditText(ctx).apply {
        hint = "Paste Google AI Studio key (AIza…)"
        setHintTextColor(Palette.NIGHT_INK_2)
        setTextColor(Palette.NIGHT_INK)
        textSize = 14f
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        setSingleLine(true)
        setPadding(g + g / 2, g, g + g / 2, g)
        background = GradientDrawable().apply {
            setColor(0xFF15181D.toInt())
            cornerRadius = ctx.dp(10f)
            setStroke(ctx.dpi(1), Palette.NIGHT_HAIRLINE)
        }
    }
    private val verifyBtn = actionChip("✓ Verify & Save Key", Color.WHITE, Palette.INDIGO)
    private val onboardingStatus = TextView(ctx).apply {
        textSize = 12f
        setTextColor(Palette.NIGHT_INK_2)
        setPadding(0, g / 2, 0, 0)
    }

    private val deeperChip = actionChip("✦ Deeper (medium)", Palette.NIGHT_INK, Palette.NIGHT_CARD)
    private val speakChip = actionChip("🔊 Speak", Palette.NIGHT_INK, Palette.NIGHT_CARD)
    private val copyChip = actionChip("⧉ Copy", Palette.NIGHT_INK, Palette.NIGHT_CARD)
    private val actionRow = HorizontalScrollView(ctx).apply {
        isHorizontalScrollBarEnabled = false
        addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(speakChip, marginEndLp(g))
            addView(copyChip, marginEndLp(g))
            addView(deeperChip, marginEndLp(g))
        })
    }

    private val root: LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(2 * g, g + g / 2, 2 * g, g + g / 2)
        background = GradientDrawable().apply {
            setColor(Palette.NIGHT or 0xFF000000.toInt())
            cornerRadius = ctx.dp(20f)
            setStroke(ctx.dpi(1), Palette.NIGHT_HAIRLINE)
        }
        elevation = ctx.dp(12f)

        // Header
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(ctx).apply {
                text = "✦ Explain"
                textSize = 16.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Palette.NIGHT_INK)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = g
            })
            addView(modelBadge, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = g / 2
            })
            addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))
            addView(cropToggleChip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = g / 2
            })
            addView(TextView(ctx).apply {
                text = "✕"
                textSize = 18f
                setTextColor(Palette.NIGHT_INK_2)
                setPadding(g, g / 4, g / 2, g / 4)
                setOnClickListener { hide() }
            })
        }
        addView(header)
        addView(contextBanner)
        addView(shimmerBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctx.dpi(3)).apply {
            topMargin = g / 2; bottomMargin = g / 2
        })
        addView(statusLine)

        // Zero-key inline onboarding card
        onboardingCard.addView(TextView(ctx).apply {
            text = "Connect Google Helium (Free Tier available)"
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Palette.NIGHT_INK)
        })
        onboardingCard.addView(TextView(ctx).apply {
            text = "Get a free Gemini API key from Google AI Studio. Stored encrypted in Android Keystore and shared with Gemini Native TTS."
            textSize = 12.5f
            setTextColor(Palette.NIGHT_INK_2)
            setLineSpacing(0f, 1.3f)
            setPadding(0, g / 2, 0, g)
        })
        val getKeyBtn = actionChip("↗ Open aistudio.google.com/api-keys", accent, 0x263949AB).apply {
            setOnClickListener {
                runCatching {
                    ctx.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse(HeliumConfig.AI_STUDIO_API_KEYS_URL))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }
            }
        }
        onboardingCard.addView(getKeyBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = g
        })
        onboardingCard.addView(apiKeyInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = g
        })
        onboardingCard.addView(verifyBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        onboardingCard.addView(onboardingStatus)
        addView(onboardingCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = g / 2; bottomMargin = g / 2
        })

        addView(contentScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
            topMargin = g / 2; bottomMargin = g
        })
        addView(View(ctx).apply { setBackgroundColor(Palette.NIGHT_HAIRLINE) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctx.dpi(1)).apply { bottomMargin = g })
        addView(actionRow)
    }

    private var params = Overlay.params(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, focusable = false)

    init {
        cropToggleChip.setOnClickListener {
            if (currentCropJpeg == null) {
                showStatus("No image crop available for this line.")
                return@setOnClickListener
            }
            includeCrop = !includeCrop
            app.settings.heliumSendCropImage = includeCrop
            updateCropChip()
            startExplain(thinking = currentThinking, bypassCache = false)
        }
        speakChip.setOnClickListener {
            val target = currentWord?.takeIf { it.isNotBlank() } ?: currentSentence
            if (target.isNotBlank()) onSpeak(target)
        }
        copyChip.setOnClickListener {
            val toCopy = currentMarkdown.ifBlank { currentSentence }
            ctx.getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("Gaku Helium", toCopy))
            showStatus("Copied explanation to clipboard")
        }
        deeperChip.setOnClickListener {
            val nextLevel = if (currentThinking == ThinkingLevel.MEDIUM) ThinkingLevel.HIGH else ThinkingLevel.MEDIUM
            startExplain(thinking = nextLevel, bypassCache = true)
        }
        verifyBtn.setOnClickListener { verifyAndSaveKey() }
    }

    fun show(sentence: String, selectedWord: String? = null, cropJpeg: ByteArray? = null) {
        currentSentence = sentence.trim()
        currentWord = selectedWord?.trim()?.takeIf { it.isNotEmpty() }
        currentCropJpeg = cropJpeg
        includeCrop = app.settings.heliumSendCropImage && cropJpeg != null
        currentThinking = app.settings.heliumThinkingLevel
        currentMarkdown = ""

        contextBanner.text = buildString {
            if (currentWord != null) append("Focus: 「").append(currentWord).append("」 · ")
            append(currentSentence)
        }
        updateCropChip()
        attachWindow(focusable = false)
        startExplain(thinking = currentThinking, bypassCache = false)
    }

    private fun startExplain(thinking: ThinkingLevel, bypassCache: Boolean) {
        explainJob?.cancel()
        currentThinking = thinking
        currentMarkdown = ""
        onboardingCard.visibility = View.GONE
        contentScroll.visibility = View.VISIBLE
        statusLine.visibility = View.GONE
        markdownView.text = ""
        val cfg = app.settings.toHeliumConfig()
        val modelId = cfg.resolvedModelId()
        modelBadge.text = "$modelId • thinking…"
        deeperChip.text = if (thinking == ThinkingLevel.MEDIUM) "✦ Deepest (high)" else "✦ Deeper (medium)"
        setShimmer(true)

        val request = ExplainRequest(
            sentence = currentSentence,
            selectedWord = currentWord,
            previousLines = if (cfg.includePreviousLines) app.recentLines.previousLinesFor(currentSentence) else emptyList(),
            cropJpegBytes = if (includeCrop) currentCropJpeg else null,
            targetLanguage = cfg.targetLanguage,
            modelId = modelId,
            thinkingLevel = thinking,
            maxOutputTokens = cfg.maxOutputTokens,
        )

        val sb = StringBuilder()
        explainJob = scope.launch {
            app.heliumClient.explain(request, bypassCache = bypassCache).collect { event ->
                when (event) {
                    is ExplainStreamEvent.Thinking -> {
                        setShimmer(true)
                        modelBadge.text = "$modelId • ${thinking.wireValue}"
                    }
                    is ExplainStreamEvent.Delta -> {
                        setShimmer(false)
                        sb.append(event.text)
                        currentMarkdown = sb.toString()
                        markdownView.text = HeliumMarkdownRenderer.render(currentMarkdown, dark = true)
                    }
                    is ExplainStreamEvent.Completed -> {
                        setShimmer(false)
                        currentMarkdown = event.fullMarkdown
                        markdownView.text = HeliumMarkdownRenderer.render(currentMarkdown, dark = true)
                        val tag = if (event.fromCache) "cached" else "live"
                        modelBadge.text = "${event.modelId} • $tag"
                        if (includeCrop) modelBadge.text = "${modelBadge.text} • img"
                    }
                    is ExplainStreamEvent.Error -> {
                        setShimmer(false)
                        if (event.needsApiKey) {
                            showOnboarding(event.message)
                        } else {
                            showStatus(event.message)
                            modelBadge.text = "$modelId • error"
                        }
                    }
                }
            }
        }
    }

    private fun showOnboarding(msg: String) {
        onboardingCard.visibility = View.VISIBLE
        contentScroll.visibility = View.GONE
        onboardingStatus.text = msg
        onboardingStatus.setTextColor(Palette.KIN)
        modelBadge.text = "Setup API Key"
        attachWindow(focusable = true)
        apiKeyInput.requestFocus()
    }

    private fun verifyAndSaveKey() {
        val raw = apiKeyInput.text.toString().trim()
        if (raw.isEmpty()) {
            onboardingStatus.text = "Paste your Google AI Studio API key first."
            onboardingStatus.setTextColor(Palette.VERMILION)
            return
        }
        verifyBtn.isEnabled = false
        onboardingStatus.text = "Verifying with Google Helium…"
        onboardingStatus.setTextColor(Palette.NIGHT_INK_2)
        val modelId = app.settings.toHeliumConfig().resolvedModelId()
        scope.launch {
            val res = app.heliumClient.verifyApiKey(raw, modelId)
            verifyBtn.isEnabled = true
            if (res.valid) {
                app.secretStore.setGeminiApiKey(raw)
                onboardingStatus.text = "✓ ${res.message}"
                onboardingStatus.setTextColor(Palette.MATCHA)
                apiKeyInput.setText("")
                hideKeyboard()
                attachWindow(focusable = false)
                startExplain(thinking = currentThinking, bypassCache = false)
            } else {
                onboardingStatus.text = "✗ ${res.message}"
                onboardingStatus.setTextColor(Palette.VERMILION)
            }
        }
    }

    private fun updateCropChip() {
        val hasCrop = currentCropJpeg != null
        cropToggleChip.visibility = if (hasCrop) View.VISIBLE else View.GONE
        cropToggleChip.text = if (includeCrop) "🖼 Crop: On" else "🖼 Crop: Off"
        cropToggleChip.setTextColor(if (includeCrop) Color.WHITE else Palette.NIGHT_INK_2)
        cropToggleChip.background = GradientDrawable().apply {
            setColor(if (includeCrop) Palette.INDIGO else Palette.NIGHT_CARD)
            cornerRadius = ctx.dp(99f)
            setStroke(ctx.dpi(1), if (includeCrop) accent else Palette.NIGHT_HAIRLINE)
        }
    }

    private fun setShimmer(active: Boolean) {
        shimmerAnim?.cancel()
        if (!active) {
            shimmerBar.visibility = View.GONE
            return
        }
        shimmerBar.visibility = View.VISIBLE
        shimmerAnim = ValueAnimator.ofFloat(0.25f, 1f).apply {
            duration = 650
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { shimmerBar.alpha = it.animatedValue as Float }
            start()
        }
    }

    private fun showStatus(msg: String) {
        statusLine.text = msg
        statusLine.visibility = View.VISIBLE
    }

    private fun attachWindow(focusable: Boolean) {
        val (sw, sh) = Overlay.screenSize(ctx)
        val sheetW = min(sw - ctx.dpi(16), ctx.dpi(440))
        val sheetH = (sh * 0.56f).toInt().coerceAtLeast(ctx.dpi(280))
        val needsRecreate = root.isAttachedToWindow && currentFocusable != focusable
        currentFocusable = focusable
        params = Overlay.params(sheetW, sheetH, focusable = focusable).apply {
            x = (sw - sheetW) / 2
            y = (sh - sheetH - ctx.dpi(36)).coerceAtLeast(ctx.dpi(24))
            if (focusable) {
                softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            }
        }
        if (needsRecreate) Overlay.remove(wm, root)
        if (scrim != null && scrim.acquire(this) && root.isAttachedToWindow) {
            Overlay.remove(wm, root)
        }
        if (root.isAttachedToWindow) Overlay.update(wm, root, params) else Overlay.add(wm, root, params)
    }

    private fun hideKeyboard() {
        runCatching {
            ctx.getSystemService(InputMethodManager::class.java)
                .hideSoftInputFromWindow(apiKeyInput.windowToken, 0)
        }
    }

    fun hide() {
        explainJob?.cancel()
        setShimmer(false)
        hideKeyboard()
        val wasShowing = isShowing
        Overlay.remove(wm, root)
        scrim?.release(this)
        if (wasShowing) onDismissed()
    }

    fun destroy() {
        hide()
        scope.cancel()
    }

    private fun pillText(label: String, fg: Int, bg: Int) = TextView(ctx).apply {
        text = label
        textSize = 11f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(fg)
        setPadding(g, g / 3, g, g / 3)
        background = GradientDrawable().apply {
            setColor(bg)
            cornerRadius = ctx.dp(99f)
        }
    }

    private fun actionChip(label: String, fg: Int, bg: Int) = TextView(ctx).apply {
        text = label
        textSize = 12.5f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(fg)
        setPadding(g + g / 2, g / 2 + 2, g + g / 2, g / 2 + 2)
        background = GradientDrawable().apply {
            setColor(bg)
            cornerRadius = ctx.dp(14f)
            setStroke(ctx.dpi(1), Palette.NIGHT_HAIRLINE)
        }
    }

    private fun marginEndLp(m: Int) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply { marginEnd = m }
}
