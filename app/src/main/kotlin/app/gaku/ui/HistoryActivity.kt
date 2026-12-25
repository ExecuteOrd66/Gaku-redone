package app.gaku.ui

import android.content.Intent
import android.os.Bundle
import android.text.format.DateUtils
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import app.gaku.GakuApp
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import app.gaku.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** OCR history, the local word list (statuses) and the sync outbox. */
class HistoryActivity : BaseActivity() {
    private val app get() = GakuApp.instance

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "History & words"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        load()
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    private fun ago(ts: Long) = DateUtils.getRelativeTimeSpanString(ts, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)

    private fun load() {
        lifecycleScope.launch {
            val (history, words, outbox) = withContext(Dispatchers.IO) {
                app.userDb.pruneOldScreenshots(app.settings.screenshotRetentionDays)
                Triple(app.userDb.history(200), app.userDb.words(), app.userDb.pending(includeFailed = true))
            }
            scrollPage {
                header("Sync queue · ${outbox.size}")
                card {
                    if (outbox.isEmpty()) text("Nothing waiting to sync.", 14f, color = context.ink2())
                    outbox.take(100).forEach { a ->
                        text("${a.lemma}【${a.reading}】", 16f)
                        text("${a.kind}:${a.action} → ${a.target}" +
                            (if (a.failed) "  ✗ ${a.lastError}" else if (a.attempts > 0) "  (retry ${a.attempts}: ${a.lastError})" else "  · ${ago(a.timestamp)}"), 12f,
                            color = if (a.failed) color(R.color.gaku_accent) else context.ink2()).apply { setPadding(0, 0, 0, px(8)) }
                    }
                }
                header("Words · ${words.size}")
                card {
                    setPadding(px(8), px(8), px(8), px(8))
                    if (words.isEmpty()) text("No words mined or graded yet.", 14f, color = context.ink2()).apply { setPadding(px(8), px(8), px(8), px(8)) }
                    words.take(300).forEach { w ->
                        row {
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(px(8), px(10), px(8), px(10))
                            background = android.util.TypedValue().let { tv ->
                                context.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
                                androidx.core.content.ContextCompat.getDrawable(context, tv.resourceId)
                            }
                            val tint = w.status.color or 0xFF000000.toInt()
                            addView(View(context).apply { background = rounded(tint, px(5).toFloat()) }, lp(px(10), px(10)))
                            addView(TextView(context).apply {
                                text = if (w.reading.isNotBlank() && w.reading != w.text) "${w.text}【${w.reading}】" else w.text
                                textSize = 17f; setTextColor(context.ink())
                            }, lp(0, weight = 1f) { marginStart = px(12) })
                            addView(context.chip(w.status.label.lowercase(), tint))
                            addView(TextView(context).apply { text = ago(w.timestamp); textSize = 11f; setTextColor(context.ink2()) },
                                lp(LinearLayout.LayoutParams.WRAP_CONTENT) { marginStart = px(8) })
                            setOnClickListener { startActivity(Intent(this@HistoryActivity, LookupActivity::class.java).putExtra(Intent.EXTRA_TEXT, w.text)) }
                        }
                    }
                }
                header("OCR history · ${history.size}")
                if (history.isEmpty()) card { text("Nothing read yet.", 14f, color = context.ink2()) }
                history.forEach { h ->
                    card {
                        val bytes = h.screenshotBytes
                        if (bytes != null && bytes.isNotEmpty()) {
                            val bmp = runCatching {
                                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            }.getOrNull()
                            if (bmp != null) {
                                val iv = android.widget.ImageView(context).apply {
                                    setImageBitmap(bmp)
                                    adjustViewBounds = true
                                    maxHeight = px(220)
                                    scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                                    clipToOutline = true
                                    setPadding(0, 0, 0, px(8))
                                }
                                addView(iv)
                            }
                        }
                        text(h.text, 18f).apply { setLineSpacing(0f, 1.45f) }
                        val sizeTag = if (bytes != null) " · ${bytes.size / 1024} KB" else ""
                        text("${ago(h.timestamp)} · ${h.backend} · ${h.ms} ms$sizeTag", 11f, color = context.ink2())
                    }.apply {
                        (parent as View).setOnClickListener { startActivity(Intent(this@HistoryActivity, LookupActivity::class.java).putExtra(Intent.EXTRA_TEXT, h.text)) }
                    }
                }
                button("Clear history, words and queue", outlined = true) {
                    AlertDialog.Builder(this@HistoryActivity).setMessage("Delete all local history, word statuses and unsynced actions?")
                        .setPositiveButton("Delete") { _, _ -> app.userDb.clearAll(); load() }
                        .setNegativeButton("Cancel", null).show()
                }.apply { (layoutParams as LinearLayout.LayoutParams).topMargin = px(24); setTextColor(color(R.color.gaku_accent)) }
            }
        }
    }
}
