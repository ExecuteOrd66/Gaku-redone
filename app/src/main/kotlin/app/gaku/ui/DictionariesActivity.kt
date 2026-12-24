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
import app.gaku.dictionary.sudachi.SudachiDictInstaller
import app.gaku.R
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Sudachi tokenizer dictionary download + user-imported Yomitan dictionaries. */
class DictionariesActivity : BaseActivity() {

    private val imported get() = GakuApp.instance.imported
    private lateinit var listCol: Col
    private lateinit var progress: ProgressBar
    private lateinit var status: TextView
    private lateinit var importBtn: android.widget.Button
    private var importJob: Job? = null
    private val sudachi get() = GakuApp.instance.sudachi
    private lateinit var sudachiStatus: TextView
    private lateinit var sudachiProgress: com.google.android.material.progressindicator.LinearProgressIndicator
    private lateinit var sudachiBtn: MaterialButton
    private lateinit var sudachiRemove: MaterialButton
    private var sudachiJob: Job? = null

    private val pick = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { startImport(it) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Dictionaries"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        scrollPage {
            card {
                text("Built in: JMdict (English)", 16f, true)
                text("Always used. Imported Yomitan dictionaries add extra definitions; " +
                    "set \"Definition language\" in Settings to show Japanese (monolingual) definitions first.", 13f, color = context.ink2())
            }
            card {
                text("Sudachi tokenizer", 16f, true)
                text("Splits sentences into words the way Jiten.moe does (Sudachi + JMdict), offline. Needs a one-time " +
                    "download of SudachiDict small (%.0f MB download, %.0f MB on device; Apache-2.0)."
                        .format(SudachiDictInstaller.DOWNLOAD_BYTES / 1e6, SudachiDictInstaller.EXPECTED_DIC_BYTES / 1e6), 13f, color = context.ink2())
                sudachiStatus = text("", 13f)
                sudachiProgress = com.google.android.material.progressindicator.LinearProgressIndicator(context).apply {
                    max = 1000; visibility = View.GONE; trackCornerRadius = px(4)
                }
                add(sudachiProgress)
                row {
                    fun btn(t: String, click: () -> Unit) = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                        text = t; isAllCaps = false; cornerRadius = px(12); setOnClickListener { click() }
                    }.also { addView(it, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = px(6) }) }
                    sudachiBtn = btn("Download") { if (sudachiJob?.isActive == true) sudachiJob?.cancel() else downloadSudachi() }
                    sudachiRemove = btn("Remove") {
                        AlertDialog.Builder(this@DictionariesActivity).setTitle("Remove Sudachi dictionary?")
                            .setMessage("The built-in parser is used until you download it again.")
                            .setPositiveButton("Remove") { _, _ -> io { sudachi.uninstall() }.invokeOnCompletion { runOnUiThread { refreshSudachi() } } }
                            .setNegativeButton("Cancel", null).show()
                    }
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
        val busy = sudachiJob?.isActive == true
        val inst = sudachi.installer
        sudachiStatus.text = when {
            !sudachi.libraryAvailable -> "Not supported on this device (${android.os.Build.SUPPORTED_ABIS.firstOrNull()}): ${sudachi.lastError ?: "native library missing"}"
            busy -> sudachiStatus.text
            inst.isInstalled -> "Installed · SudachiDict ${inst.installedVersion} · %.0f MB".format(inst.installedBytes / 1e6) +
                (if (GakuApp.instance.settings.offlineTokenizer == "sudachi") " · active" else " · off (Settings → Offline tokenizer)") +
                (sudachi.lastError?.let { "\n$it" } ?: "")
            else -> "Not installed"
        }
        sudachiBtn.isEnabled = sudachi.libraryAvailable
        sudachiBtn.text = when { busy -> "Cancel"; inst.isInstalled -> "Re-download"; else -> "Download" }
        sudachiRemove.isEnabled = !busy && inst.isInstalled
    }

    private fun downloadSudachi() {
        sudachiProgress.visibility = View.VISIBLE; sudachiProgress.progress = 0
        sudachiStatus.text = "Connecting…"
        sudachiJob = lifecycleScope.launch {
            val job = coroutineContext[Job]
            val r = runCatching {
                withContext(Dispatchers.IO) {
                    sudachi.close()
                    sudachi.installer.install({ done, total, phase ->
                        runOnUiThread {
                            sudachiProgress.progress = (1000 * done / total.coerceAtLeast(1)).toInt().coerceIn(0, 1000)
                            sudachiStatus.text = "$phase… %.1f / %.1f MB".format(done / 1e6, total / 1e6)
                        }
                    }, isCancelled = { job?.isActive == false })
                    sudachi.warmUp()
                }
            }
            sudachiProgress.visibility = View.GONE
            sudachiJob = null
            refreshSudachi()
            r.onSuccess { ok -> if (!ok) sudachiStatus.text = "Installed, but loading failed: ${sudachi.lastError}" else sudachiStatus.append("\nLoaded in ${sudachi.loadTimeMs} ms") }
            r.onFailure { sudachiStatus.text = if (it is kotlinx.coroutines.CancellationException) "Download cancelled" else "Download failed: ${it.message}" }
        }
        refreshSudachi()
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
