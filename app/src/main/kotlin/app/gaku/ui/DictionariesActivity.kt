package app.gaku.ui

import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import androidx.lifecycle.lifecycleScope
import app.gaku.GakuApp
import app.gaku.dictionary.imported.ImportedDictionary
import app.gaku.R
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Built-in dictionaries (JMdict + Sudachi.rs GSD1) and user-imported Yomitan dictionaries. */
class DictionariesActivity : BaseActivity() {

    private val imported get() = GakuApp.instance.imported
    private lateinit var listCol: Col
    private lateinit var progress: ProgressBar
    private lateinit var status: TextView
    private lateinit var importBtn: android.widget.Button
    private var importJob: Job? = null
    private val sudachi get() = GakuApp.instance.sudachi
    private lateinit var sudachiStatus: TextView

    private val pick = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { startImport(it) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Dictionaries"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        scrollPage {
            card {
                text("Built in: JMdict (English)", 16f, true)
                text("Always used for Japanese word lookups and definitions. Imported Yomitan dictionaries add extra definitions; " +
                    "set \"Definition language\" in Settings to show Japanese (monolingual) definitions first.", 13f, color = context.ink2())
            }
            card {
                text("Built in: Sudachi.rs Tokenizer (GSD1)", 16f, true)
                text("Splits sentences into words with full morphological analysis and Jiten.moe parity, powered by the bundled zero-copy compact GSD1 dictionary (16.2 MB, zero storage extracted). Always active offline.", 13f, color = context.ink2())
                sudachiStatus = text("Checking Sudachi status…", 13f).apply {
                    setPadding(0, px(4), 0, 0)
                }
            }
            importBtn = button("Import Yomitan dictionary (.zip)") {
                if (importJob?.isActive == true) importJob?.cancel()
                else pick.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
            }
            progress = com.google.android.material.progressindicator.LinearProgressIndicator(context).apply { isIndeterminate = true; visibility = View.GONE; trackCornerRadius = px(4) }
            add(progress)
            status = text("", 13f).apply { visibility = View.GONE }
            header("Imported dictionaries")
            listCol = Col(context).also { add(it) }
        }
        refresh()
        refreshSudachi()
    }

    private fun refreshSudachi() {
        val loaded = sudachi.libraryAvailable && sudachi.isInstalled
        sudachiStatus.text = when {
            !sudachi.libraryAvailable -> "Native library missing (${android.os.Build.SUPPORTED_ABIS.firstOrNull()}): ${sudachi.lastError ?: "unsupported ABI"}"
            loaded -> "Active · Bundled compact GSD1 (Sudachi.rs) · Ready offline" +
                (if (sudachi.loadTimeMs > 0) " (${sudachi.loadTimeMs} ms)" else "") +
                (if (GakuApp.instance.settings.offlineTokenizer == "sudachi") " · default tokenizer" else " · off (Settings → Offline tokenizer)") +
                (sudachi.lastError?.let { "\n$it" } ?: "")
            else -> "Not available"
        }
        if (loaded) {
            sudachiStatus.setTextColor(color(R.color.gaku_primary))
        }
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    private fun startImport(uri: Uri) {
        progress.visibility = View.VISIBLE; status.visibility = View.VISIBLE
        status.text = "Importing…"; importBtn.text = "Cancel import"
        importJob = lifecycleScope.launch {
            val r = runCatching {
                withContext(Dispatchers.IO) {
                    imported.import(applicationContext, uri) { _, msg -> runOnUiThread { status.text = msg } }
                }
            }
            progress.visibility = View.GONE; importBtn.text = "Import Yomitan dictionary (.zip)"
            r.onSuccess { status.text = "Imported \"${it.title}\" (${it.termCount} terms, ${if (it.monolingual) "Japanese" else "bilingual"})" }
            r.onFailure { status.text = if (it is kotlinx.coroutines.CancellationException) "Import cancelled" else "Import failed: ${it.message}" }
            refresh()
        }
    }

    private fun refresh() {
        lifecycleScope.launch {
            val dicts = withContext(Dispatchers.IO) { runCatching { imported.list() }.getOrDefault(emptyList()) }
            listCol.removeAllViews()
            if (dicts.isEmpty()) listCol.card { text("No dictionaries imported yet.", 14f, color = context.ink2()) }
            dicts.forEachIndexed { i, d -> listCol.card { item(this, d, i, dicts.size) } }
        }
    }

    private fun item(c: Col, d: ImportedDictionary, index: Int, size: Int) {
        c.row {
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(context).apply {
                text = d.title; textSize = 16f; typeface = MEDIUM; setTextColor(context.ink())
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(context.chip(if (d.monolingual) "日本語" else "EN", color(if (d.monolingual) R.color.gaku_accent else R.color.gaku_primary)))
            addView(SwitchCompat(context).apply {
                isChecked = d.enabled
                setOnCheckedChangeListener { _, on -> io { imported.setEnabled(d.id, on) } }
            })
        }
        val sizeTag = when {
            d.sizeBytes >= 1024L * 1024L -> " · ${"%.2f MB".format(java.util.Locale.US, d.sizeBytes / (1024.0 * 1024.0))} .gdict"
            d.sizeBytes > 0L -> " · ${"%.0f KB".format(java.util.Locale.US, d.sizeBytes / 1024.0)} .gdict"
            else -> ""
        }
        c.text("${d.termCount} terms$sizeTag" + (if (d.revision.isNotEmpty()) " · rev ${d.revision}" else ""), 13f, color = ink2())
        c.row {
            fun small(t: String, enabled: Boolean, click: () -> Unit) = addView(MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = t; isAllCaps = false; isEnabled = enabled; cornerRadius = px(12); setOnClickListener { click() }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = px(6) })
            small("▲ Up", index > 0) { io(true) { imported.move(d.id, -1) } }
            small("▼ Down", index < size - 1) { io(true) { imported.move(d.id, 1) } }
            small("Delete", true) {
                AlertDialog.Builder(this@DictionariesActivity).setTitle("Delete \"${d.title}\"?")
                    .setMessage("This removes ${d.termCount} terms. You can re-import the zip later.")
                    .setPositiveButton("Delete") { _, _ -> io(true) { imported.delete(d.id) } }
                    .setNegativeButton("Cancel", null).show()
            }
        }
    }

    private fun io(refreshAfter: Boolean = false, block: () -> Unit) =
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) { runCatching(block) }
            r.onFailure { Toast.makeText(this@DictionariesActivity, "Error: ${it.message}", Toast.LENGTH_SHORT).show() }
            if (refreshAfter) refresh()
        }
}
