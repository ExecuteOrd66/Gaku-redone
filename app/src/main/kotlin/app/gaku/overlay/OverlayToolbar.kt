package app.gaku.overlay

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.gaku.capture.RescanState
import app.gaku.engine.ComprehensionSnapshot
import app.gaku.engine.SessionLogEntry
import app.gaku.ui.Palette
import kotlin.math.max
import kotlin.math.min

interface OverlayToolbarCallbacks {
    fun onToggleAutoRescan()
    fun onToggleFreeze()
    fun onFocusOneTarget()
    fun onSpeakSentence()
    fun onExplainSentence()
    fun onOpenSentenceLog()
}

/**
 * Compact, thumb-reachable Sumi Ink floating toolbar docked cleanly outside the capture box.
 * Hidden automatically during screenshot capture so chrome never leaks into OCR frames.
 *
 * Exposes:
 * - Auto-Rescan live status dot + toggle (`● Auto`)
 * - Freeze Frame chip (`❄`) for fast subtitles
 * - Live Comprehension % & 1T radar pill (`88% • 1T`)
 * - 1-tap Speak (`🔊`)
 * - 1-tap Google Helium (`✦ Explain`)
 * - Rolling 50-line Sentence Log (`≡`)
 */
class OverlayToolbar(
    private val ctx: Context,
    private val callbacks: OverlayToolbarCallbacks,
) {
    private val wm = ctx.getSystemService(WindowManager::class.java)
    private val g = ctx.dpi(6)

    private val statusDot = View(ctx).apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Palette.NIGHT_INK_2)
        }
    }
    private val autoLabel = TextView(ctx).apply {
        text = "Auto"
        textSize = 11.5f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Palette.NIGHT_INK_2)
    }
    private val autoChip = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(ctx.dpi(8), ctx.dpi(5), ctx.dpi(9), ctx.dpi(5))
        background = chipBg(Palette.NIGHT_CARD, Palette.NIGHT_HAIRLINE)
        addView(statusDot, LinearLayout.LayoutParams(ctx.dpi(7), ctx.dpi(7)).apply { marginEnd = ctx.dpi(5) })
        addView(autoLabel)
        setOnClickListener { callbacks.onToggleAutoRescan() }
    }

    private val freezeChip = pillChip("❄") { callbacks.onToggleFreeze() }
    private val hudChip = pillChip("") { callbacks.onFocusOneTarget() }.apply { visibility = View.GONE }
    private val speakChip = pillChip("🔊") { callbacks.onSpeakSentence() }
    private val explainChip = pillChip("✦ Explain", fg = Color.WHITE, bg = Palette.INDIGO) { callbacks.onExplainSentence() }
    private val logChip = pillChip("≡ 0") { callbacks.onOpenSentenceLog() }

    private val strip = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(g, ctx.dpi(5), g, ctx.dpi(5))
        addView(autoChip, chipLp())
        addView(freezeChip, chipLp())
        addView(hudChip, chipLp())
        addView(speakChip, chipLp())
        addView(explainChip, chipLp())
        addView(logChip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private val scroll = HorizontalScrollView(ctx).apply {
        isHorizontalScrollBarEnabled = false
        background = GradientDrawable().apply {
            setColor(Palette.NIGHT)
            cornerRadius = ctx.dp(18f)
            setStroke(ctx.dpi(1), Palette.NIGHT_HAIRLINE)
        }
        elevation = ctx.dp(6f)
        addView(strip)
    }

    private val params = Overlay.params(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    private var lastAnchor = Rect()
    private var visible = false

    val isShowing: Boolean get() = scroll.isAttachedToWindow

    fun updateAnchor(captureRect: Rect) {
        lastAnchor = Rect(captureRect)
        if (visible) reposition()
    }

    fun show(captureRect: Rect) {
        lastAnchor = Rect(captureRect)
        visible = true
        reposition()
    }

    fun setTemporarilyHidden(hidden: Boolean) {
        if (!visible) return
        if (hidden) Overlay.remove(wm, scroll) else reposition()
    }

    fun hide() {
        visible = false
        Overlay.remove(wm, scroll)
    }

    fun updateAutoRescan(enabled: Boolean, state: RescanState) {
        val dotColor = when {
            !enabled -> 0xFF6E7681.toInt()
            state == RescanState.IDLE -> Palette.MATCHA
            state == RescanState.CHANGING -> Palette.KIN
            state == RescanState.STABILIZING || state == RescanState.TRIGGER_OCR -> 0xFF8C9EFF.toInt()
            state == RescanState.COOLDOWN -> Palette.MATCHA
            else -> 0xFF8A909C.toInt()
        }
        (statusDot.background as? GradientDrawable)?.setColor(dotColor)
        autoLabel.text = if (enabled) "Auto" else "Auto"
        autoLabel.setTextColor(if (enabled) Palette.NIGHT_INK else Palette.NIGHT_INK_2)
        autoChip.background = chipBg(
            fill = if (enabled) 0x334E9A5B else Palette.NIGHT_CARD,
            stroke = if (enabled) 0x884E9A5B.toInt() else Palette.NIGHT_HAIRLINE,
        )
    }

    fun updateFreeze(frozen: Boolean) {
        freezeChip.text = if (frozen) "❄ Frozen" else "❄"
        freezeChip.setTextColor(if (frozen) Color.WHITE else Palette.NIGHT_INK_2)
        freezeChip.background = chipBg(
            fill = if (frozen) 0xFF1565C0.toInt() else Palette.NIGHT_CARD,
            stroke = if (frozen) 0xFF64B5F6.toInt() else Palette.NIGHT_HAIRLINE,
        )
        if (isShowing) reposition()
    }

    fun updateSpeaking(speaking: Boolean) {
        speakChip.text = if (speaking) "■" else "🔊"
        speakChip.setTextColor(if (speaking) Palette.VERMILION else Palette.NIGHT_INK)
        speakChip.background = chipBg(
            fill = if (speaking) 0x33E5533D else Palette.NIGHT_CARD,
            stroke = if (speaking) Palette.VERMILION else Palette.NIGHT_HAIRLINE,
        )
    }

    fun updateComprehension(snapshot: ComprehensionSnapshot?) {
        if (snapshot == null || snapshot.totalLookupable == 0) {
            hudChip.visibility = View.GONE
            if (isShowing) reposition()
            return
        }
        hudChip.visibility = View.VISIBLE
        if (snapshot.isOneTarget) {
            hudChip.text = "${snapshot.comprehensionPct}% • 1T"
            hudChip.setTextColor(Palette.NIGHT_INK)
            hudChip.background = chipBg(0x44D4A017, Palette.KIN)
        } else {
            hudChip.text = "${snapshot.comprehensionPct}%"
            hudChip.setTextColor(Palette.NIGHT_INK_2)
            hudChip.background = chipBg(Palette.NIGHT_CARD, Palette.NIGHT_HAIRLINE)
        }
        if (isShowing) reposition()
    }

    fun updateLogCount(count: Int) {
        logChip.text = "≡ $count"
        if (isShowing) reposition()
    }

    private fun reposition() {
        val (sw, sh) = Overlay.screenSize(ctx)
        val maxW = sw - ctx.dpi(16)
        scroll.measure(
            View.MeasureSpec.makeMeasureSpec(maxW, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(ctx.dpi(56), View.MeasureSpec.AT_MOST),
        )
        val pw = min(scroll.measuredWidth, maxW)
        val ph = scroll.measuredHeight
        val gap = ctx.dpi(6)
        params.width = pw
        params.height = ph
        params.x = (lastAnchor.centerX() - pw / 2).coerceIn(ctx.dpi(8), max(ctx.dpi(8), sw - pw - ctx.dpi(8)))
        // Prefer above the box; if too close to status bar, place below the box
        val topSpace = lastAnchor.top - ctx.dpi(28)
        params.y = if (topSpace >= ph + gap) {
            lastAnchor.top - ph - gap
        } else {
            min(sh - ph - ctx.dpi(28), lastAnchor.bottom + gap).coerceAtLeast(ctx.dpi(24))
        }
        if (scroll.isAttachedToWindow) Overlay.update(wm, scroll, params) else Overlay.add(wm, scroll, params)
    }

    private fun pillChip(label: String, fg: Int = Palette.NIGHT_INK, bg: Int = Palette.NIGHT_CARD, onClick: () -> Unit) =
        TextView(ctx).apply {
            text = label
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(fg)
            setPadding(ctx.dpi(9), ctx.dpi(5), ctx.dpi(9), ctx.dpi(5))
            background = chipBg(bg, Palette.NIGHT_HAIRLINE)
            setOnClickListener { onClick() }
        }

    private fun chipBg(fill: Int, stroke: Int) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = ctx.dp(13f)
        setStroke(ctx.dpi(1), stroke)
    }

    private fun chipLp() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply { marginEnd = ctx.dpi(4) }
}

/**
 * Rolling Session Sentence Log Drawer showing up to 50 recent OCRed lines with cropped thumbnails,
 * comprehension %, and 1T badges so learners can stay in flow during fast cutscenes and batch-mine after.
 */
class SessionLogDrawer(
    private val ctx: Context,
    private val scrim: Scrim? = null,
    private val onSelectLine: (SessionLogEntry) -> Unit,
    private val onExplainLine: (SessionLogEntry) -> Unit,
    private val onSpeakLine: (SessionLogEntry) -> Unit,
    private val onDismissed: () -> Unit = {},
) {
    private val wm = ctx.getSystemService(WindowManager::class.java)
    private val g = ctx.dpi(8)
    private val listContainer = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private val headerSub = TextView(ctx).apply {
        textSize = 11.5f
        setTextColor(Palette.NIGHT_INK_2)
    }
    private val root = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(2 * g, g + g / 2, 2 * g, g + g / 2)
        background = GradientDrawable().apply {
            setColor(Palette.NIGHT or 0xFF000000.toInt())
            cornerRadius = ctx.dp(20f)
            setStroke(ctx.dpi(1), Palette.NIGHT_HAIRLINE)
        }
        elevation = ctx.dp(12f)
        val top = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val titleCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(ctx).apply {
                    text = "Session Sentence Log"
                    textSize = 16f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Palette.NIGHT_INK)
                })
                addView(headerSub)
            }
            addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(TextView(ctx).apply {
                text = "✕"
                textSize = 18f
                setTextColor(Palette.NIGHT_INK_2)
                setPadding(g, g / 4, g / 2, g / 4)
                setOnClickListener { hide() }
            })
        }
        addView(top)
        addView(View(ctx).apply { setBackgroundColor(Palette.NIGHT_HAIRLINE) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctx.dpi(1)).apply {
                topMargin = g; bottomMargin = g
            })
        addView(ScrollView(ctx).apply { addView(listContainer) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private val params = Overlay.params(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    val isShowing: Boolean get() = root.isAttachedToWindow

    fun show(entries: List<SessionLogEntry>, sessionAvgPct: Int, oneTargetTotal: Int) {
        headerSub.text = "${entries.size} lines · avg $sessionAvgPct% known · $oneTargetTotal 1T lines"
        listContainer.removeAllViews()
        if (entries.isEmpty()) {
            listContainer.addView(TextView(ctx).apply {
                text = "No lines captured yet this session. Double-tap the box or turn on Auto-Rescan."
                textSize = 13.5f
                setTextColor(Palette.NIGHT_INK_2)
                setPadding(0, g * 2, 0, g * 2)
            })
        } else {
            for (entry in entries) {
                listContainer.addView(buildRow(entry), LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = g })
            }
        }
        val (sw, sh) = Overlay.screenSize(ctx)
        val w = min(sw - ctx.dpi(16), ctx.dpi(440))
        val h = (sh * 0.58f).toInt().coerceAtLeast(ctx.dpi(280))
        params.width = w
        params.height = h
        params.x = (sw - w) / 2
        params.y = (sh - h - ctx.dpi(36)).coerceAtLeast(ctx.dpi(24))
        if (scrim != null && scrim.acquire(this) && root.isAttachedToWindow) Overlay.remove(wm, root)
        if (root.isAttachedToWindow) Overlay.update(wm, root, params) else Overlay.add(wm, root, params)
    }

    private fun buildRow(entry: SessionLogEntry): View {
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(g + g / 2, g, g + g / 2, g)
            background = GradientDrawable().apply {
                setColor(Palette.NIGHT_CARD)
                cornerRadius = ctx.dp(14f)
                setStroke(ctx.dpi(1), if (entry.isOneTarget) Palette.KIN else Palette.NIGHT_HAIRLINE)
            }
            setOnClickListener { hide(); onSelectLine(entry) }
        }
        val topRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (entry.thumbnailJpeg != null) {
            val bmp = runCatching {
                BitmapFactory.decodeByteArray(entry.thumbnailJpeg, 0, entry.thumbnailJpeg.size)
            }.getOrNull()
            if (bmp != null) {
                topRow.addView(ImageView(ctx).apply {
                    setImageBitmap(bmp)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    clipToOutline = true
                    background = GradientDrawable().apply { cornerRadius = ctx.dp(8f) }
                }, LinearLayout.LayoutParams(ctx.dpi(64), ctx.dpi(40)).apply { marginEnd = g })
            }
        }
        val textCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        textCol.addView(TextView(ctx).apply {
            text = entry.text
            textSize = 14.5f
            setTextColor(Palette.NIGHT_INK)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        val ago = DateUtils.getRelativeTimeSpanString(entry.timestampMs, System.currentTimeMillis(), DateUtils.SECOND_IN_MILLIS)
        val badge = buildString {
            append(entry.comprehensionPct).append("%")
            if (entry.isOneTarget) {
                append(" · 1T")
                entry.oneTargetLemma?.let { append(" (").append(it).append(')') }
            }
            append(" · ").append(ago)
        }
        textCol.addView(TextView(ctx).apply {
            text = badge
            textSize = 11f
            setTextColor(if (entry.isOneTarget) Palette.KIN else Palette.NIGHT_INK_2)
        })
        topRow.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(topRow)

        val actRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, g / 2, 0, 0)
        }
        fun miniBtn(label: String, fg: Int, onClick: () -> Unit) = TextView(ctx).apply {
            text = label
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(fg)
            setPadding(g, g / 3, g, g / 3)
            setOnClickListener { onClick() }
        }
        actRow.addView(miniBtn("🔊 Speak", Palette.NIGHT_INK_2) { onSpeakLine(entry) })
        actRow.addView(miniBtn("✦ Explain", 0xFF9FA8DA.toInt()) { hide(); onExplainLine(entry) })
        actRow.addView(miniBtn("↗ Mine / Lookup", Palette.KIN) { hide(); onSelectLine(entry) })
        card.addView(actRow)
        return card
    }

    fun hide() {
        val was = isShowing
        Overlay.remove(wm, root)
        scrim?.release(this)
        if (was) onDismissed()
    }
}
