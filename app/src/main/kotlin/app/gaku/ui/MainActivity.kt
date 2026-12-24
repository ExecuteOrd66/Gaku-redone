package app.gaku.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings as SysSettings
import android.text.format.DateUtils
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import app.gaku.BuildConfig
import app.gaku.GakuApp
import app.gaku.R
import app.gaku.SyncWorker
import app.gaku.capture.CaptureService
import app.gaku.engine.ImmersionState
import app.gaku.model.WordStatus
import app.gaku.srs.ReviewService.Companion.ANKIDROID_PERMISSION
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : BaseActivity() {

    private val app get() = GakuApp.instance

    private lateinit var stateChip: TextView
    private lateinit var heroHint: TextView
    private lateinit var startBtn: MaterialButton
    private lateinit var overlayBanner: View
    private lateinit var notifBanner: View
    private lateinit var ankiBanner: View
    private lateinit var ring: ProgressRing
    private lateinit var dueNum: TextView
    private lateinit var newNum: TextView
    private lateinit var reviewNote: TextView
    private lateinit var learningNum: TextView
    private lateinit var knownNum: TextView
    private lateinit var matureNum: TextView
    private lateinit var immersionSummary: TextView
    private lateinit var syncChip: TextView
    private lateinit var syncStatus: TextView
    private lateinit var retryBtn: MaterialButton
    private lateinit var engineStatus: TextView

    private val projectionLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK && r.data != null) {
            CaptureService.start(this, r.resultCode, r.data!!)
            if (app.settings.onboarded) moveTaskToBack(true)
            app.settings.onboarded = true
        } else Toast.makeText(this, "Screen capture permission denied", Toast.LENGTH_SHORT).show()
        window.decorView.postDelayed({ refresh() }, 500)
    }

    private val notifLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { refresh() }
    private val ankiLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Gaku"
        scrollPage {
            hero()
            overlayBanner = banner("Gaku needs permission to draw over other apps to show the reading box.", "Grant") {
                startActivity(Intent(SysSettings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }
            notifBanner = banner("Allow notifications to get capture controls (stop, pause, Auto-Rescan) in the shade.", "Allow") {
                if (Build.VERSION.SDK_INT >= 33) notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            ankiBanner = banner("AnkiDroid is installed. Grant access so Gaku can mine cards & sync mature words.", "Grant") {
                ankiLauncher.launch(ANKIDROID_PERMISSION)
            }
            lookupCard()
            reviewCard()
            statsRow()
            immersionSummary = text("", 12.5f, color = context.ink2()).apply {
                setPadding(px(4), px(6), px(4), 0)
            }
            syncCard()
            header("Explore")
            navGrid()
            howTo()
            engineStatus = text("", 11f, color = context.ink2()).apply { gravity = Gravity.CENTER_HORIZONTAL; setPadding(0, px(24), 0, 0) }
        }
    }

    // ---- sections -------------------------------------------------------------------------------------------

    private fun Col.hero() {
        val onHero = color(R.color.gaku_on_hero)
        val frame = FrameLayout(context).apply { background = rounded(color(R.color.gaku_hero), px(24).toFloat()); clipToOutline = true }
        frame.addView(TextView(context).apply {
            text = "学"; textSize = 168f; setTextColor(withAlpha(onHero, 0.08f)); includeFontPadding = false
        }, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.BOTTOM).apply { marginEnd = -px(12); bottomMargin = -px(28) })
        val inner = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL; setPadding(px(20), px(20), px(20), px(20))
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(context).apply { text = "Gaku"; textSize = 30f; typeface = MEDIUM; setTextColor(onHero) }, lp(0, weight = 1f))
                stateChip = context.chip("", onHero, withAlpha(onHero, 0.16f)).also { addView(it) }
            })
            addView(TextView(context).apply {
                text = "Read Japanese anywhere on screen. Auto-Rescan, Auto-TTS, Google Helium AI & 1-tap mining."
                textSize = 14.5f; setTextColor(withAlpha(onHero, 0.85f)); setLineSpacing(0f, 1.3f); setPadding(0, px(4), px(48), 0)
            })
            startBtn = context.filledButton("Start reading", color(R.color.gaku_accent), 0xFFFFFFFF.toInt(), R.drawable.ic_gaku_play) { toggleCapture() }
            addView(startBtn, lp { topMargin = px(20) })
            heroHint = TextView(context).apply { textSize = 12f; setTextColor(withAlpha(onHero, 0.7f)); setPadding(0, px(8), 0, 0); gravity = Gravity.CENTER_HORIZONTAL }
            addView(heroHint)
        }
        frame.addView(inner)
        addView(frame, lp { topMargin = px(8) })
    }

    private fun Col.reviewCard() {
        val c = card {
            row {
                gravity = Gravity.CENTER_VERTICAL
                ring = ProgressRing(context).also { addView(it, lp(px(96), px(96))) }
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL; setPadding(px(20), 0, 0, 0)
                    addView(TextView(context).apply { text = "Today's review"; textSize = 17f; typeface = MEDIUM; setTextColor(context.ink()) })
                    addView(LinearLayout(context).apply {
                        setPadding(0, px(8), 0, 0)
                        val (d, dv) = context.stat("–", "due", color(R.color.gaku_accent), 32f); dueNum = dv
                        val (n, nv) = context.stat("–", "new", color(R.color.gaku_primary), 32f); newNum = nv
                        addView(d, lp(0, weight = 1f)); addView(n, lp(0, weight = 1f))
                    })
                }, lp(0, weight = 1f))
            }
            reviewNote = text("", 12f, color = context.ink2()).apply { visibility = View.GONE }
            add(context.filledButton("Start review", color(R.color.gaku_primary), color(R.color.gaku_on_primary)) {
                startActivity(Intent(this@MainActivity, ReviewActivity::class.java))
            }).apply { (layoutParams as LinearLayout.LayoutParams).topMargin = px(16) }
        }
        (c.parent as View).setOnClickListener { startActivity(Intent(this@MainActivity, ReviewActivity::class.java)) }
    }

    private fun Col.statsRow() {
        row {
            fun tile(caption: String, tint: Int): TextView {
                val card = MaterialCardView(context)
                val (box, v) = context.stat("–", caption, tint, 24f)
                box.setPadding(px(16), px(14), px(12), px(14))
                card.addView(box)
                addView(card, lp(0, weight = 1f) { marginEnd = px(4); marginStart = px(4) })
                return v
            }
            learningNum = tile("learning", Palette.KIN)
            knownNum = tile("known", Palette.MATCHA)
            matureNum = tile("mature", color(R.color.gaku_primary))
        }.apply { (layoutParams as LinearLayout.LayoutParams).apply { topMargin = px(12); marginStart = -px(4); marginEnd = -px(4) } }
    }

    private fun Col.lookupCard() {
        card {
            row {
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(context).apply { text = "Quick lookup"; textSize = 17f; typeface = MEDIUM; setTextColor(context.ink()) }, lp(0, weight = 1f))
                addView(context.chip("JMdict · Helium · TTS", color(R.color.gaku_primary)))
            }
            lateinit var input: TextInputEditText
            val til = TextInputLayout(context, null, com.google.android.material.R.attr.textInputOutlinedStyle).apply {
                hint = "Type or paste Japanese word or sentence…"
                setBoxCornerRadii(px(14).toFloat(), px(14).toFloat(), px(14).toFloat(), px(14).toFloat())
                endIconMode = TextInputLayout.END_ICON_CUSTOM
                setEndIconDrawable(R.drawable.ic_gaku_search)
                setEndIconContentDescription("Look up")
            }
            input = TextInputEditText(til.context).apply {
                textSize = 17f; minLines = 1; maxLines = 3; imeOptions = EditorInfo.IME_ACTION_SEARCH
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            }
            til.addView(input)
            val go = {
                val q = input.text.toString().trim()
                if (q.isNotEmpty()) {
                    startActivity(Intent(this@MainActivity, LookupActivity::class.java).putExtra(Intent.EXTRA_TEXT, q))
                } else {
                    startActivity(Intent(this@MainActivity, LookupActivity::class.java))
                }
            }
            til.setEndIconOnClickListener { go() }
            input.setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_SEARCH) { go(); true } else false }
            add(til).apply { (layoutParams as LinearLayout.LayoutParams).topMargin = px(8) }
        }
    }

    private fun Col.syncCard() {
        card {
            row {
                gravity = Gravity.CENTER_VERTICAL
                addView(context.icon(R.drawable.ic_gaku_sync, color(R.color.gaku_primary), 20))
                addView(TextView(context).apply { text = "SRS sync"; textSize = 17f; typeface = MEDIUM; setTextColor(context.ink()) },
                    lp(0, weight = 1f) { marginStart = px(10) })
                syncChip = context.chip("", color(R.color.gaku_primary)).also { addView(it) }
            }
            syncStatus = text("", 13f, color = context.ink2()).apply { setPadding(0, px(8), 0, px(4)) }
            row {
                addView(context.filledButton("Sync now", color(R.color.gaku_primary_soft), color(R.color.gaku_on_primary_soft)) { syncNow() }.apply {
                    textSize = 14f; minHeight = px(44)
                }, lp(0, weight = 1f))
                retryBtn = context.outlinedButton("Retry failed") { app.userDb.retryFailed(); syncNow() }
                addView(retryBtn, lp(0, weight = 1f) { marginStart = px(8) })
            }
        }
    }

    private fun Col.navGrid() {
        data class Nav(val label: String, val icon: Int, val target: Class<*>)
        val items = listOf(
            Nav("Settings", R.drawable.ic_gaku_settings, SettingsActivity::class.java),
            Nav("History & words", R.drawable.ic_gaku_history, HistoryActivity::class.java),
            Nav("Dictionaries", R.drawable.ic_gaku_book, DictionariesActivity::class.java),
            Nav("Diagnostics", R.drawable.ic_gaku_pulse, DiagnosticsActivity::class.java),
            Nav("Quick-start guide", R.drawable.ic_gaku_play, TutorialActivity::class.java),
            Nav("Manual lookup", R.drawable.ic_gaku_search, LookupActivity::class.java),
        )
        items.chunked(2).forEachIndexed { i, pair ->
            row {
                for (n in pair) {
                    val card = MaterialCardView(context).apply { isClickable = true; isFocusable = true; setOnClickListener { startActivity(Intent(this@MainActivity, n.target)) } }
                    card.addView(LinearLayout(context).apply {
                        gravity = Gravity.CENTER_VERTICAL; setPadding(px(16), px(16), px(12), px(16))
                        addView(FrameLayout(context).apply {
                            background = rounded(color(R.color.gaku_primary_soft), px(12).toFloat())
                            addView(context.icon(n.icon, color(R.color.gaku_on_primary_soft), 20), FrameLayout.LayoutParams(px(20), px(20), Gravity.CENTER))
                        }, lp(px(40), px(40)))
                        addView(TextView(context).apply { text = n.label; textSize = 14f; typeface = MEDIUM; setTextColor(context.ink()) },
                            lp(0, weight = 1f) { marginStart = px(12) })
                    })
                    addView(card, lp(0, weight = 1f) { marginStart = px(4); marginEnd = px(4) })
                }
            }.apply { (layoutParams as LinearLayout.LayoutParams).apply { topMargin = px(if (i == 0) 4 else 8); marginStart = -px(4); marginEnd = -px(4) } }
        }
    }

    private fun Col.howTo() {
        val steps = listOf(
            "Start reading and accept the screen-capture prompt.",
            "Drag the top-left dot to move the box, the bottom-right dot to resize. Long-press empty space for presets (Line / Para / Sub / Bubble / Vertical), Auto-Rescan, Instant & Freeze.",
            "Double-tap inside the box to read — or toggle ● Auto on the toolbar for hands-free Auto-Rescan after 100 ms settle.",
            "Tap a word for its pitch-colored card, 5-star frequency, kanji stroke order, 🔊 Speak, ✦ Helium Explain, or 1-tap background ＋ Anki mining.",
            "Dashed yellow boxes mark uncertain characters (long-press for candidates). Tap ≡ Log on the toolbar for the last 50 session lines.",
            "Three-finger tap or the notification's Stop ends capture. Reviews made offline sync automatically.",
        )
        card {
            lateinit var body: Col
            lateinit var chevron: ImageView
            val head = row {
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(context).apply { text = "How to use"; textSize = 17f; typeface = MEDIUM; setTextColor(context.ink()) }, lp(0, weight = 1f))
                addView(context.textButton("Walkthrough") { startActivity(Intent(this@MainActivity, TutorialActivity::class.java)) })
                chevron = context.icon(R.drawable.ic_gaku_expand, context.ink2()).also { addView(it) }
            }
            body = Col(context).apply {
                visibility = View.GONE; setPadding(0, px(8), 0, 0)
                steps.forEachIndexed { i, s ->
                    row {
                        setPadding(0, px(6), 0, px(6))
                        addView(TextView(context).apply {
                            text = "${i + 1}"; textSize = 12f; typeface = MEDIUM; gravity = Gravity.CENTER
                            setTextColor(color(R.color.gaku_on_primary_soft)); background = rounded(color(R.color.gaku_primary_soft), px(12).toFloat())
                        }, lp(px(24), px(24)))
                        addView(TextView(context).apply { text = s; textSize = 14f; setTextColor(context.ink()); setLineSpacing(0f, 1.35f) },
                            lp(0, weight = 1f) { marginStart = px(12) })
                    }
                }
            }
            add(body)
            head.setOnClickListener {
                val open = body.visibility != View.VISIBLE
                body.visibility = if (open) View.VISIBLE else View.GONE
                chevron.animate().rotation(if (open) 180f else 0f).setDuration(180).start()
            }
            // open by default until the user has completed onboarding
            if (!app.settings.onboarded) head.performClick()
        }
    }

    // ---- state ----------------------------------------------------------------------------------------------

    override fun onResume() { super.onResume(); refresh() }

    private fun refresh() {
        val overlayOk = SysSettings.canDrawOverlays(this)
        val running = CaptureService.running
        stateChip.text = when { running -> "● Capturing"; overlayOk -> "○ Ready"; else -> "! Setup needed" }
        heroHint.text = when {
            running -> "Double-tap or use Auto-Rescan · three-finger tap to stop"
            overlayOk -> "Captures the whole screen; works over games, manga & video"
            else -> "Grant the overlay permission below to begin"
        }
        startBtn.text = if (running) "Stop reading" else "Start reading"
        startBtn.setIconResource(if (running) R.drawable.ic_gaku_stop else R.drawable.ic_gaku_play)
        val fill = if (running) withAlpha(color(R.color.gaku_on_hero), 0.18f) else color(R.color.gaku_accent)
        startBtn.backgroundTintList = android.content.res.ColorStateList.valueOf(fill)
        startBtn.isEnabled = overlayOk || running
        startBtn.alpha = if (startBtn.isEnabled) 1f else 0.5f
        overlayBanner.visibility = if (overlayOk) View.GONE else View.VISIBLE
        val notifOk = Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        notifBanner.visibility = if (notifOk) View.GONE else View.VISIBLE
        ankiBanner.visibility = if (app.review.ankiDroidAvailable() && !app.review.ankiDroidPermissionGranted()) View.VISIBLE else View.GONE

        val target = app.review.syncTarget()
        val pending = app.review.pendingCount(); val failed = app.userDb.failedCount()
        syncChip.text = (target?.replaceFirstChar { it.uppercase() } ?: "Local") + if (pending > 0) " · $pending to upload" else " · up to date"
        syncStatus.text = buildString {
            append("Parser: ").append(app.parser().name)
            if (app.review.isJitenSync()) {
                append("\nReviews run offline with your Jiten FSRS settings and upload with their real times.")
                val last = app.review.jiten.lastSync()
                append("\nLast sync: ").append(if (last == null) "never" else DateUtils.getRelativeTimeSpanString(last, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS))
            }
            if (target == null) append("\nLocal only — add a Jiten or JPDB API key in Settings to sync.")
            if (failed > 0) append("\n$failed failed")
        }
        retryBtn.visibility = if (failed > 0) View.VISIBLE else View.GONE
        refreshReview()
        engineStatus.text = "Gaku ${BuildConfig.VERSION_NAME} · ${BuildConfig.FLAVOR} · ${app.engine.description}"
    }

    private fun refreshReview() {
        lifecycleScope.launch {
            val (c, words, imCounts) = withContext(Dispatchers.IO) {
                Triple(
                    runCatching { app.review.local.counts() }.getOrNull(),
                    runCatching { app.userDb.words() }.getOrDefault(emptyList()),
                    runCatching { app.immersion.stateCounts() }.getOrDefault(emptyMap()),
                )
            }
            if (c == null) {
                dueNum.text = "–"; newNum.text = "–"; ring.label = "–"; ring.progress = 0f
                reviewNote.text = "Review data unavailable"; reviewNote.visibility = View.VISIBLE
            } else {
                dueNum.text = "${c.due}"; newNum.text = "${c.newAvailable}"
                val total = c.reviewedToday + c.due + c.newAvailable
                ring.progress = if (total == 0) 1f else c.reviewedToday.toFloat() / total
                ring.ringColor = if (c.due + c.newAvailable == 0) Palette.MATCHA else color(R.color.gaku_primary)
                ring.label = "${c.reviewedToday}"; ring.sub = "done today"
                val notes = mutableListOf<String>()
                if (c.due + c.newAvailable == 0) c.nextDue?.let {
                    notes += "All caught up · next review " + DateUtils.getRelativeTimeSpanString(it, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
                }
                if (!app.review.isLocalMode()) notes += "Local cards. Your schedule is owned by your remote SRS (Settings → Review)."
                else if (app.review.isJitenSync() && app.review.jiten.lastSync() == null) notes += "Your Jiten cards appear here after the first sync."
                reviewNote.text = notes.joinToString("\n"); reviewNote.visibility = if (notes.isEmpty()) View.GONE else View.VISIBLE
            }
            var learning = 0; var known = 0; var mature = 0
            // Gaku schedules (local or Jiten-synced): count the review cards; otherwise the remote-mirrored word statuses.
            val srsCounts = if (app.review.isLocalMode()) withContext(Dispatchers.IO) { runCatching { app.review.local.statusCounts() }.getOrNull() } else null
            if (srsCounts != null) {
                learning = (srsCounts[WordStatus.LEARNING] ?: 0) + (srsCounts[WordStatus.DUE] ?: 0)
                known = srsCounts[WordStatus.KNOWN] ?: 0
                mature = srsCounts[WordStatus.MATURE] ?: 0
                mature += words.count { it.status == WordStatus.MASTERED }
            } else for (w in words) when (w.status) {
                WordStatus.LEARNING, WordStatus.DUE -> learning++
                WordStatus.KNOWN -> known++
                WordStatus.MATURE, WordStatus.MASTERED -> mature++
                else -> {}
            }
            val imKnown = imCounts[ImmersionState.KNOWN] ?: 0
            val imTracked = imCounts[ImmersionState.TRACKED] ?: 0
            learningNum.text = "$learning"
            knownNum.text = "${maxOf(known, imKnown)}"
            matureNum.text = "$mature"
            val sessPct = app.immersion.sessionComprehensionPct()
            val sessLines = app.immersion.sessionLines().size
            immersionSummary.text = buildString {
                if (imTracked > 0) append("$imTracked tracked watchlist · ")
                if (sessLines > 0) append("Session: $sessPct% comprehension across $sessLines lines (${app.immersion.sessionOneTargetLinesCount()} 1T)")
                else append("Auto-Rescan: ${if (app.settings.autoRescanEnabled) "ON (${app.settings.autoRescanStaticMs}ms)" else "OFF"} · Auto-TTS: ${if (app.settings.autoTtsEnabled) "ON" else "OFF"} · Helium: ${app.settings.toHeliumConfig().resolvedModelId()}")
            }
        }
    }

    private fun toggleCapture() {
        if (CaptureService.running) { CaptureService.send(this, CaptureService.ACTION_STOP); window.decorView.postDelayed({ refresh() }, 300); return }
        if (!SysSettings.canDrawOverlays(this)) { refresh(); return }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        // Android 14+: preselect "Entire screen" (a single-app capture can't follow you between apps)
        val intent = if (Build.VERSION.SDK_INT >= 34) mpm.createScreenCaptureIntent(android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay())
            else mpm.createScreenCaptureIntent()
        projectionLauncher.launch(intent)
    }

    private fun syncNow() {
        lifecycleScope.launch {
            syncChip.text = "Syncing…"
            val r = app.review.flush()
            Toast.makeText(this@MainActivity, r.message, Toast.LENGTH_LONG).show()
            if (r.remaining > 0) SyncWorker.schedule(this@MainActivity)
            refresh()
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 2, 0, "History & words").setIcon(R.drawable.ic_gaku_history).setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        menu.add(0, 1, 1, "Settings").setIcon(R.drawable.ic_gaku_settings).setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        menu.add(0, 10, 2, "Dictionaries")
        menu.add(0, 3, 3, "Diagnostics")
        menu.add(0, 11, 4, "Quick-start guide")
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            1 -> startActivity(Intent(this, SettingsActivity::class.java))
            2 -> startActivity(Intent(this, HistoryActivity::class.java))
            3 -> startActivity(Intent(this, DiagnosticsActivity::class.java))
            10 -> startActivity(Intent(this, DictionariesActivity::class.java))
            11 -> startActivity(Intent(this, TutorialActivity::class.java))
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }
}
