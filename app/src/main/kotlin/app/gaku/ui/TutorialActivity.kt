package app.gaku.ui

import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import app.gaku.GakuApp
import app.gaku.R
import com.google.android.material.button.MaterialButton

/**
 * Interactive Sumi Ink & Washi Paper quick-start walkthrough covering:
 * 1. Screen Overlay & Gestures
 * 2. Auto-Rescan & Freeze Frame
 * 3. Auto-TTS (On-Device & Cloud)
 * 4. One-Tap Explain with Google Helium
 * 5. 1-Tap Mining & 5-State Known-Word Tracking
 */
class TutorialActivity : BaseActivity() {

    private data class Step(
        val kanji: String,
        val badge: String,
        val title: String,
        val summary: String,
        val bullets: List<String>,
        val accentColor: Int,
    )

    private val steps = listOf(
        Step(
            kanji = "読",
            badge = "STEP 1 OF 5 · OVERLAY",
            title = "Live Screen Overlay — Any App",
            summary = "Position the translucent reading box over visual novels, manga, RPGs, YouTube, or subtitles without leaving your app.",
            bullets = listOf(
                "Drag the top-left dot to move and the bottom-right dot to resize with magnetic snap guides.",
                "Double-tap inside the box for instant offline PP-OCRv6 + JMdict/Sudachi parsing.",
                "Long-press an uncertain character for top-k OCR candidates & look-alikes; long-press empty space for the Preset Bar.",
                "Three-finger tap anywhere on the box stops capture immediately.",
            ),
            accentColor = Palette.INDIGO,
        ),
        Step(
            kanji = "自",
            badge = "STEP 2 OF 5 · AUTO-RESCAN",
            title = "Hands-Free Auto-Rescan & Freeze",
            summary = "Read dialogue boxes and subtitles effortlessly without double-tap spam.",
            bullets = listOf(
                "Tap ● Auto on the floating toolbar (or notification) to detect text changes and trigger OCR automatically once text settles (100 ms default).",
                "Blinking visual-novel cursors are filtered out automatically, and duplicate lines are skipped.",
                "Tap ❄ Freeze anytime during fast anime subtitles to lock the current line for calm lookup & mining.",
            ),
            accentColor = Palette.MATCHA,
        ),
        Step(
            kanji = "声",
            badge = "STEP 3 OF 5 · AUTO-TTS",
            title = "Instant Japanese Audio & Auto-TTS",
            summary = "Hear every line spoken naturally with zero APK bloat and automatic ducking.",
            bullets = listOf(
                "Tap 🔊 on the toolbar for the full sentence or in any word card for headword audio (long-press for sentence).",
                "Enable Auto-TTS in Settings to speak each new line automatically with instant interrupt on the next line.",
                "Works 100% offline with Android Japanese TTS, or optionally upgrade to Gemini Native TTS / Google Cloud Chirp3-HD with your own key.",
            ),
            accentColor = Palette.KIN,
        ),
        Step(
            kanji = "星",
            badge = "STEP 4 OF 5 · GOOGLE HELIUM",
            title = "One-Tap Explain with Google Helium",
            summary = "Understand idioms, particles, keigo, and polysemous words right in context.",
            bullets = listOf(
                "Tap ✦ Explain on the toolbar (or ✦ In this sentence in a word popup) for a live streaming 5-part breakdown.",
                "Includes Natural Translation, Literal Breakdown, Grammar & Particles, Nuance & Register, and Key Vocabulary.",
                "Toggle 🖼 Crop to let multimodal Google Helium cross-check the screenshot if stylized fonts caused an OCR typo.",
                "Uses your free Google AI Studio key (encrypted in Android Keystore) and caches every explanation locally.",
            ),
            accentColor = Palette.INDIGO,
        ),
        Step(
            kanji = "学",
            badge = "STEP 5 OF 5 · IMMERSION & MINING",
            title = "1-Tap Mining, 5-State Tracking & 1T Radar",
            summary = "Stay in immersion flow with zero lag and 100% ownership of your vocabulary.",
            bullets = listOf(
                "Every word is underlined by status: Unknown (vermilion), Learning (gold), Known (matcha), Tracked (indigo), or Ignored (grey).",
                "When a line has exactly 1 unknown word, the 1T radar pill glows — tap it to focus and mine in 1 tap.",
                "Tap ＋ Anki to create a card in the background with sentence, pitch accent, frequency stars, screenshot & cached audio — zero UI freeze.",
                "Open ≡ Log after fast cutscenes to batch-mine the last 50 lines, or use built-in FSRS-7/6 reviews.",
            ),
            accentColor = Palette.VERMILION,
        ),
    )

    private var index = 0
    private lateinit var badgeTv: TextView
    private lateinit var kanjiTv: TextView
    private lateinit var titleTv: TextView
    private lateinit var summaryTv: TextView
    private lateinit var bulletsBox: LinearLayout
    private lateinit var dotsRow: LinearLayout
    private lateinit var prevBtn: MaterialButton
    private lateinit var nextBtn: MaterialButton

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Quick-start guide"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        scrollPage {
            // Hero card displaying the active walkthrough step
            card {
                row {
                    gravity = Gravity.CENTER_VERTICAL
                    badgeTv = context.chip("", color(R.color.gaku_primary)).also { addView(it) }
                    addView(View(context), lp(0, 1, 1f))
                    kanjiTv = TextView(context).apply {
                        textSize = 42f
                        typeface = MEDIUM
                        includeFontPadding = false
                    }.also { addView(it) }
                }
                titleTv = text("", 22f, bold = true).apply { setPadding(0, px(10), 0, px(4)) }
                summaryTv = text("", 14.5f, color = context.ink2()).apply { setPadding(0, 0, 0, px(12)) }
                bulletsBox = Col(context).also { add(it) }
            }

            // Step indicator dots
            dotsRow = row {
                gravity = Gravity.CENTER
                setPadding(0, px(16), 0, px(12))
            }

            // Navigation row
            row {
                prevBtn = context.outlinedButton("Previous") {
                    if (index > 0) { index--; renderStep() }
                }
                nextBtn = context.filledButton("Next", color(R.color.gaku_primary), color(R.color.gaku_on_primary)) {
                    if (index < steps.lastIndex) {
                        index++
                        renderStep()
                    } else {
                        GakuApp.instance.settings.onboarded = true
                        finish()
                    }
                }
                addView(prevBtn, lp(0, weight = 1f) { marginEnd = px(8) })
                addView(nextBtn, lp(0, weight = 1.4f))
            }
        }
        renderStep()
    }

    private fun renderStep() {
        val s = steps[index]
        badgeTv.text = s.badge
        badgeTv.setTextColor(s.accentColor)
        badgeTv.background = rounded(withAlpha(s.accentColor, 0.14f), px(100).toFloat())

        kanjiTv.text = s.kanji
        kanjiTv.setTextColor(withAlpha(s.accentColor, 0.35f))

        titleTv.text = s.title
        summaryTv.text = s.summary

        bulletsBox.removeAllViews()
        s.bullets.forEachIndexed { i, b ->
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, px(7), 0, px(7))
                addView(TextView(context).apply {
                    text = "${i + 1}"
                    textSize = 12f
                    typeface = MEDIUM
                    gravity = Gravity.CENTER
                    setTextColor(Color.WHITE)
                    background = rounded(s.accentColor, px(12).toFloat())
                }, lp(px(24), px(24)))
                addView(TextView(context).apply {
                    text = b
                    textSize = 14f
                    setTextColor(context.ink())
                    setLineSpacing(0f, 1.35f)
                }, lp(0, weight = 1f) { marginStart = px(12) })
            }
            bulletsBox.addView(item)
        }

        dotsRow.removeAllViews()
        steps.forEachIndexed { i, _ ->
            val active = i == index
            dotsRow.addView(View(this).apply {
                background = rounded(
                    if (active) s.accentColor else color(R.color.gaku_hairline),
                    px(6).toFloat(),
                )
                setOnClickListener { index = i; renderStep() }
            }, lp(px(if (active) 24 else 8), px(8)) { marginStart = px(4); marginEnd = px(4) })
        }

        prevBtn.isEnabled = index > 0
        prevBtn.alpha = if (index > 0) 1f else 0.4f
        nextBtn.text = if (index == steps.lastIndex) "Done — Start reading" else "Next"
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }
}
