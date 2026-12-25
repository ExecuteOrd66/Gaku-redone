package app.gaku.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import app.gaku.BuildConfig
import app.gaku.FlavorConfig
import app.gaku.GakuApp
import app.gaku.R
import app.gaku.SyncWorker
import app.gaku.model.ParsedWord
import app.gaku.ocr.OcrModelTierId
import app.gaku.updater.UpdateCheckResult
import app.gaku.updater.UpdateManager
import io.gaku.ai.HeliumConfig
import io.gaku.tts.GeminiTtsVoices
import io.gaku.tts.GoogleCloudTtsVoices
import io.gaku.tts.LocalSystemTtsProvider
import io.gaku.tts.TtsBackend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class SettingsActivity : BaseActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Settings"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        if (savedInstanceState == null) supportFragmentManager.beginTransaction().replace(android.R.id.content, Fragment()).commit()
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    class Fragment : PreferenceFragmentCompat() {
        private val app get() = GakuApp.instance

        private val pickCustomPatchLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            uri?.let { handleCustomPatchFile(it) }
        }

        override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
            super.onViewCreated(view, savedInstanceState)
            setDivider(null)
            view.setBackgroundColor(requireContext().color(R.color.gaku_paper))
            listView.apply { clipToPadding = false; setPadding(paddingLeft, context.px(4), paddingRight, context.px(32)) }
        }

        override fun onResume() {
            super.onResume()
            refreshDynamicSummaries()
        }

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.preferences, rootKey)

            // ---- OCR & Models ----
            findPreference<ListPreference>("ocr_accelerator")?.apply {
                entries = FlavorConfig.acceleratorLabels
                entryValues = FlavorConfig.acceleratorValues
                if (value == null) value = "auto"
            }
            findPreference<Preference>("ocr_model_tier")?.setOnPreferenceClickListener {
                showModelTierDialog()
                true
            }

            // ---- Auto-Rescan & Overlay ----
            findPreference<ListPreference>("joycon_edge")?.setOnPreferenceChangeListener { _, _ ->
                app.settings.resetJoyconPosition()
                true
            }

            // ---- Auto-TTS & Voice ----
            findPreference<ListPreference>("tts_backend")?.setOnPreferenceChangeListener { _, _ ->
                view?.post { refreshDynamicSummaries() }
                true
            }
            findPreference<Preference>("tts_voice_picker")?.setOnPreferenceClickListener {
                showVoicePickerDialog()
                true
            }
            findPreference<Preference>("tts_cloud_api_key")?.setOnPreferenceClickListener {
                showSecretKeyDialog(
                    title = "Google Cloud TTS API key",
                    hint = "Paste GCP Text-to-Speech API key (AIza…)",
                    helpText = "Optional power-user key for Chirp 3: HD (1M chars/mo free), Neural2 (1M free), or WaveNet (4M free). Encrypted via Android Keystore AES-256-GCM.",
                    docsUrl = "https://console.cloud.google.com/apis/library/texttospeech.googleapis.com",
                    loadKey = { app.secretStore.getGoogleCloudTtsApiKey() },
                    saveKey = { app.secretStore.setGoogleCloudTtsApiKey(it) },
                )
                true
            }
            findPreference<Preference>("tts_install_jp_voice")?.setOnPreferenceClickListener {
                checkOrInstallJapaneseVoice()
                true
            }

            // ---- Google Helium AI ----
            findPreference<Preference>("helium_api_key")?.setOnPreferenceClickListener {
                showSecretKeyDialog(
                    title = "Google AI Studio API key",
                    hint = "Paste Gemini API key (AIza…)",
                    helpText = "Free Tier available at aistudio.google.com/api-keys. Shared seamlessly by Google Helium Explain and Gemini Native TTS. Stored encrypted in Android Keystore.",
                    docsUrl = HeliumConfig.AI_STUDIO_API_KEYS_URL,
                    loadKey = { app.secretStore.getGeminiApiKey() },
                    saveKey = { app.secretStore.setGeminiApiKey(it) },
                )
                true
            }
            findPreference<Preference>("helium_verify_key")?.setOnPreferenceClickListener {
                verifyHeliumKey()
                true
            }

            // ---- Storage & Caches ----
            findPreference<Preference>("storage_breakdown")?.setOnPreferenceClickListener {
                showStorageBreakdownDialog()
                true
            }
            findPreference<Preference>("clear_tts_cache")?.setOnPreferenceClickListener {
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { app.tts.clearCache() }
                    Toast.makeText(requireContext(), "TTS audio cache cleared", Toast.LENGTH_SHORT).show()
                    refreshDynamicSummaries()
                }
                true
            }
            findPreference<Preference>("clear_helium_cache")?.setOnPreferenceClickListener {
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { app.explainCache.clear() }
                    Toast.makeText(requireContext(), "Helium AI explanation cache cleared", Toast.LENGTH_SHORT).show()
                    refreshDynamicSummaries()
                }
                true
            }

            // ---- Existing Jiten / JPDB / Dictionaries / Anki ----
            listOf("jiten_api_key", "jpdb_api_key").forEach { k ->
                findPreference<EditTextPreference>(k)?.apply {
                    setOnBindEditTextListener { it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
                    summaryProvider = Preference.SummaryProvider<EditTextPreference> { p -> if (p.text.isNullOrBlank()) "Not set" else "••••" + p.text!!.takeLast(4) }
                    setOnPreferenceChangeListener { _, _ -> view?.post { SyncWorker.schedule(requireContext()) }; true }
                }
            }
            findPreference<Preference>("pick_jiten_deck")?.setOnPreferenceClickListener {
                pickDeck("jiten_study_deck") { app.review.jitenStudyDecks() }; true
            }
            findPreference<Preference>("pick_jpdb_deck")?.setOnPreferenceClickListener {
                pickDeck("jpdb_mining_deck") { app.review.jpdbDecks() }; true
            }
            findPreference<Preference>("manage_dictionaries")?.setOnPreferenceClickListener {
                startActivity(Intent(requireContext(), DictionariesActivity::class.java)); true
            }
            findPreference<Preference>("anki_sync_known")?.setOnPreferenceClickListener {
                syncKnownFromAnkiDroid(); true
            }
            findPreference<Preference>("vocab_export_import")?.setOnPreferenceClickListener {
                showVocabExportImportDialog(); true
            }
            findPreference<Preference>("anki_browse")?.setOnPreferenceClickListener {
                lifecycleScope.launch {
                    val r = app.review.ankiConnectBrowse(ParsedWord("", 0, 0))
                    Toast.makeText(requireContext(), r.getOrElse { "AnkiConnect: ${it.message}" }, Toast.LENGTH_SHORT).show()
                }; true
            }

            // ---- Updates & About ----
            findPreference<Preference>("check_for_updates")?.setOnPreferenceClickListener {
                checkForUpdatesDialog(); true
            }
            findPreference<Preference>("open_in_obtainium")?.setOnPreferenceClickListener {
                val launched = app.updateManager.openInObtainium()
                if (!launched) {
                    Toast.makeText(requireContext(), "Obtainium is not installed. Opening website…", Toast.LENGTH_SHORT).show()
                }
                true
            }
            findPreference<Preference>("github_releases")?.setOnPreferenceClickListener {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(UpdateManager.GITHUB_RELEASES_WEB_URL))); true
            }
            findPreference<Preference>("about_app_info")?.setOnPreferenceClickListener {
                showAboutAppInfoDialog(); true
            }

            // ---- Developer & Diagnostics ----
            findPreference<Preference>("load_custom_patch")?.setOnPreferenceClickListener {
                pickCustomPatchLauncher.launch("*/*"); true
            }

            refreshDynamicSummaries()
        }

        private fun refreshDynamicSummaries() {
            val activeTier = app.ocrTierManager.getActiveTierSpec()
            findPreference<Preference>("ocr_model_tier")?.summary =
                "${activeTier.displayName} · ${formatMb(activeTier.totalSizeBytes)}"

            val backend = app.settings.ttsBackend
            findPreference<Preference>("tts_voice_picker")?.summary = when (backend) {
                TtsBackend.LOCAL -> app.settings.ttsLocalVoice ?: "System default (offline ja-JP)"
                TtsBackend.GEMINI_TTS -> "${app.settings.ttsGeminiVoice} (Gemini Native)"
                TtsBackend.GOOGLE_CLOUD_TTS -> app.settings.ttsCloudVoice
            }

            lifecycleScope.launch {
                val (geminiKey, cloudKey, storage, usage) = withContext(Dispatchers.IO) {
                    val g = runCatching { app.secretStore.getGeminiApiKey() }.getOrNull()
                    val c = runCatching { app.secretStore.getGoogleCloudTtsApiKey() }.getOrNull()
                    val s = app.computeStorageBreakdown()
                    val u = runCatching { app.tts.getMonthlyUsage() }.getOrNull()
                    Quad(g, c, s, u)
                }
                if (!isAdded) return@launch
                findPreference<Preference>("helium_api_key")?.summary =
                    if (geminiKey.isNullOrBlank()) "Not set · Free Tier at aistudio.google.com/api-keys"
                    else "Saved in Keystore (••••${geminiKey.takeLast(4)}) · shared with Gemini TTS"
                findPreference<Preference>("tts_cloud_api_key")?.summary =
                    if (cloudKey.isNullOrBlank()) "Not set · optional Google Cloud TTS key"
                    else "Saved in Keystore (••••${cloudKey.takeLast(4)})" +
                        (usage?.let { " · ${"%,d".format(it.cloudChars)} chars this mo" } ?: "")
                findPreference<Preference>("storage_breakdown")?.summary =
                    "Total on disk: ${formatMb(storage.totalOnDiskBytes)} (tap for breakdown)"
                findPreference<Preference>("clear_tts_cache")?.summary =
                    "${storage.ttsCacheFiles} files · ${formatMb(storage.ttsCacheBytes)} (cap ${app.settings.ttsCacheMaxMb} MB)"
                findPreference<Preference>("clear_helium_cache")?.summary =
                    "${storage.heliumCacheEntries} cached explanations · ${formatMb(storage.heliumCacheBytes)}"
                findPreference<Preference>("about_app_info")?.summary =
                    "Gaku v${BuildConfig.VERSION_NAME} (${BuildConfig.FLAVOR}) · Build ${BuildConfig.VERSION_CODE}"
                findPreference<Preference>("check_for_updates")?.summary =
                    "Current: v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE}) · Tap to check"
            }
        }

        private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

        // ---- OCR Model Quality & Size Picker ----

        private fun showModelTierDialog() {
            val summary = app.ocrTierManager.storageSummary()
            val tiers = summary.tiers
            val items = tiers.map { t ->
                val state = when {
                    t.isActive -> "ACTIVE"
                    t.isBundled -> "Bundled"
                    t.isInstalled -> "Installed"
                    else -> "Optional pack"
                }
                val cerTag = if (t.cerDeltaPpVsBaseline == 0.0) "+0.00pp ΔCER" else "+%.2fpp ΔCER".format(Locale.US, t.cerDeltaPpVsBaseline)
                "${t.displayName}\n${formatMb(t.expectedSizeBytes)} · $cerTag · [$state]"
            }.toTypedArray()

            AlertDialog.Builder(requireContext())
                .setTitle("OCR Model Quality & Size")
                .setItems(items) { _, idx ->
                    val chosen = tiers[idx]
                    handleTierChoice(chosen.tierId, chosen.isInstalled, chosen.isBundled)
                }
                .setNeutralButton("Reset to Bundled") { _, _ ->
                    lifecycleScope.launch {
                        val reclaimed = withContext(Dispatchers.IO) { app.ocrTierManager.resetToBundledDefault() }
                        app.engine.invalidate()
                        Toast.makeText(
                            requireContext(),
                            "Reset to Balanced FP16 (${formatMb(reclaimed)} reclaimed)",
                            Toast.LENGTH_SHORT,
                        ).show()
                        refreshDynamicSummaries()
                    }
                }
                .setNegativeButton("Close", null)
                .show()
        }

        private fun handleTierChoice(tierId: OcrModelTierId, installed: Boolean, bundled: Boolean) {
            if (installed) {
                val actions = mutableListOf("Activate tier")
                if (!bundled) actions.add("Uninstall downloaded pack")
                AlertDialog.Builder(requireContext())
                    .setTitle(app.ocrTierManager.getSpec(tierId).displayName)
                    .setItems(actions.toTypedArray()) { _, which ->
                        lifecycleScope.launch {
                            if (which == 0) {
                                withContext(Dispatchers.IO) { app.ocrTierManager.setActiveTier(tierId) }
                                app.engine.invalidate()
                                Toast.makeText(requireContext(), "Switched OCR tier to ${tierId.id}", Toast.LENGTH_SHORT).show()
                            } else {
                                val freed = withContext(Dispatchers.IO) { app.ocrTierManager.uninstallTier(tierId) }
                                app.engine.invalidate()
                                Toast.makeText(requireContext(), "Uninstalled pack (${formatMb(freed)} freed)", Toast.LENGTH_SHORT).show()
                            }
                            refreshDynamicSummaries()
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            } else {
                // Prompt for local directory containing verified det/rec/dict pack files
                val spec = app.ocrTierManager.getSpec(tierId)
                val input = EditText(requireContext()).apply {
                    hint = "/sdcard/Download/gaku_${tierId.id}"
                }
                AlertDialog.Builder(requireContext())
                    .setTitle("Import ${spec.displayName}")
                    .setMessage(
                        "Provide a folder containing:\n• ${spec.det.fileName}\n• ${spec.rec.fileName}\n• ${spec.dict.fileName}\n\nSHA-256 checksums are verified automatically before activation.",
                    )
                    .setView(input)
                    .setPositiveButton("Import & Verify") { _, _ ->
                        val dir = File(input.text.toString().trim())
                        lifecycleScope.launch {
                            val res = withContext(Dispatchers.IO) {
                                runCatching {
                                    app.ocrTierManager.installTierFromDirectory(tierId, dir, verifySha256 = true, activateImmediately = true)
                                }
                            }
                            if (res.isSuccess) {
                                app.engine.invalidate()
                                Toast.makeText(requireContext(), "Installed & activated ${spec.displayName}", Toast.LENGTH_LONG).show()
                                refreshDynamicSummaries()
                            } else {
                                Toast.makeText(requireContext(), "Import failed: ${res.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }

        // ---- Storage Usage Breakdown ----

        private fun showStorageBreakdownDialog() {
            lifecycleScope.launch {
                val s = withContext(Dispatchers.IO) { app.computeStorageBreakdown() }
                val ocrSummary = withContext(Dispatchers.IO) { app.ocrTierManager.storageSummary() }
                val msg = buildString {
                    appendLine("• OCR Models (active: ${ocrSummary.activeTier.id}):")
                    appendLine("    Bundled APK assets: ${formatMb(s.ocrBundledBytes)}")
                    appendLine("    Staged + optional packs on disk: ${formatMb(s.ocrOnDiskBytes)}")
                    appendLine("• Bundled Dictionary (gaku.gdict · zero-copy mmap): ${formatMb(s.bundledDictBytes)}")
                    appendLine("• Imported Dictionaries (Yomitan .gdict): ${formatMb(s.importedDictBytes)}")
                    appendLine("• Optional SudachiDict: ${formatMb(s.sudachiBytes)}")
                    appendLine("• TTS Audio Cache (${s.ttsCacheFiles} files): ${formatMb(s.ttsCacheBytes)} / ${app.settings.ttsCacheMaxMb} MB cap")
                    appendLine("• Helium AI Cache (${s.heliumCacheEntries} entries): ${formatMb(s.heliumCacheBytes)}")
                    appendLine()
                    append("Total app-managed disk usage: ${formatMb(s.totalOnDiskBytes)}")
                }
                AlertDialog.Builder(requireContext())
                    .setTitle("Storage Usage Breakdown")
                    .setMessage(msg)
                    .setPositiveButton("Close", null)
                    .setNeutralButton("Clear TTS & AI Caches") { _, _ ->
                        lifecycleScope.launch {
                            withContext(Dispatchers.IO) {
                                app.tts.clearCache()
                                app.explainCache.clear()
                            }
                            Toast.makeText(requireContext(), "TTS & Helium caches cleared", Toast.LENGTH_SHORT).show()
                            refreshDynamicSummaries()
                        }
                    }
                    .show()
            }
        }

        // ---- TTS Voice Picker & Missing JP Data ----

        private fun showVoicePickerDialog() {
            when (app.settings.ttsBackend) {
                TtsBackend.LOCAL -> {
                    lifecycleScope.launch {
                        val voices = withContext(Dispatchers.IO) {
                            runCatching { app.localTtsProvider.listJapaneseVoices(includeNetworkVoices = true) }.getOrDefault(emptyList())
                        }
                        if (!isAdded) return@launch
                        if (voices.isEmpty()) {
                            checkOrInstallJapaneseVoice()
                            return@launch
                        }
                        val labels = (listOf("System Default (Offline first)") + voices.map { it.displayName }).toTypedArray()
                        AlertDialog.Builder(requireContext())
                            .setTitle("On-Device Japanese Voices")
                            .setItems(labels) { _, i ->
                                app.settings.ttsLocalVoice = if (i == 0) null else voices[i - 1].name
                                refreshDynamicSummaries()
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                }
                TtsBackend.GEMINI_TTS -> {
                    val voices = GeminiTtsVoices.ALL
                    val checked = voices.indexOf(app.settings.ttsGeminiVoice).coerceAtLeast(0)
                    AlertDialog.Builder(requireContext())
                        .setTitle("Gemini Native TTS Voices (30)")
                        .setSingleChoiceItems(voices.toTypedArray(), checked) { d, i ->
                            app.settings.ttsGeminiVoice = voices[i]
                            refreshDynamicSummaries()
                            d.dismiss()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
                TtsBackend.GOOGLE_CLOUD_TTS -> {
                    val voices = GoogleCloudTtsVoices.ALL
                    val labels = voices.map { v ->
                        val quota = GoogleCloudTtsVoices.freeMonthlyQuotaChars(v) / 1_000_000L
                        "$v (${quota}M/mo free)"
                    }.toTypedArray()
                    val checked = voices.indexOf(app.settings.ttsCloudVoice).coerceAtLeast(0)
                    AlertDialog.Builder(requireContext())
                        .setTitle("Google Cloud TTS Japanese Voices")
                        .setSingleChoiceItems(labels, checked) { d, i ->
                            app.settings.ttsCloudVoice = voices[i]
                            refreshDynamicSummaries()
                            d.dismiss()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
        }

        private fun checkOrInstallJapaneseVoice() {
            lifecycleScope.launch {
                val available = withContext(Dispatchers.IO) {
                    runCatching { app.localTtsProvider.isJapaneseVoiceAvailable() }.getOrDefault(false)
                }
                if (!isAdded) return@launch
                if (available) {
                    Toast.makeText(requireContext(), "✓ On-device Japanese (ja-JP) TTS voice is installed and ready!", Toast.LENGTH_SHORT).show()
                } else {
                    AlertDialog.Builder(requireContext())
                        .setTitle("Install Japanese Voice Data")
                        .setMessage("Android's on-device Japanese speech data is missing or not enabled. Open Android TTS installer now?")
                        .setPositiveButton("Install Voice Data") { _, _ ->
                            val ok = runCatching { startActivity(LocalSystemTtsProvider.createInstallVoiceDataIntent()) }.isSuccess
                            if (!ok) runCatching { startActivity(LocalSystemTtsProvider.createTtsSettingsIntent()) }
                        }
                        .setNeutralButton("TTS Settings") { _, _ ->
                            runCatching { startActivity(LocalSystemTtsProvider.createTtsSettingsIntent()) }
                        }
                        .setNegativeButton("Later", null)
                        .show()
                }
            }
        }

        // ---- Keystore Secret Entry & Verification ----

        private fun showSecretKeyDialog(
            title: String,
            hint: String,
            helpText: String,
            docsUrl: String,
            loadKey: suspend () -> String?,
            saveKey: suspend (String?) -> Unit,
        ) {
            val container = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.VERTICAL
                val p = requireContext().px(20)
                setPadding(p, requireContext().px(12), p, 0)
            }
            container.addView(TextView(requireContext()).apply {
                text = helpText
                textSize = 13f
                setTextColor(requireContext().ink2())
                setPadding(0, 0, 0, requireContext().px(12))
            })
            val input = EditText(requireContext()).apply {
                this.hint = hint
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                setSingleLine(true)
            }
            container.addView(input)

            lifecycleScope.launch {
                val existing = withContext(Dispatchers.IO) { runCatching { loadKey() }.getOrNull() }
                if (!existing.isNullOrBlank()) input.setText(existing)
            }

            AlertDialog.Builder(requireContext())
                .setTitle(title)
                .setView(container)
                .setPositiveButton("Save (Keystore)") { _, _ ->
                    val raw = input.text.toString().trim()
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) { saveKey(raw.ifEmpty { null }) }
                        Toast.makeText(
                            requireContext(),
                            if (raw.isEmpty()) "API key removed" else "Saved encrypted in Android Keystore",
                            Toast.LENGTH_SHORT,
                        ).show()
                        refreshDynamicSummaries()
                    }
                }
                .setNeutralButton("Get Key ↗") { _, _ ->
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(docsUrl))) }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        private fun verifyHeliumKey() {
            lifecycleScope.launch {
                val key = withContext(Dispatchers.IO) { app.secretStore.getGeminiApiKey() }
                if (key.isNullOrBlank()) {
                    Toast.makeText(requireContext(), "Add your Google AI Studio API key first", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                Toast.makeText(requireContext(), "Verifying key with Google Helium…", Toast.LENGTH_SHORT).show()
                val model = app.settings.toHeliumConfig().resolvedModelId()
                val res = app.heliumClient.verifyApiKey(key, model)
                if (!isAdded) return@launch
                Toast.makeText(
                    requireContext(),
                    if (res.valid) "✓ ${res.message}" else "✗ ${res.message}",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }

        // ---- AnkiDroid Mature-Card Known-Word Sync & Vocab Export/Import ----

        private fun syncKnownFromAnkiDroid() {
            Toast.makeText(requireContext(), "Scanning AnkiDroid mature cards (≥${app.settings.youngThresholdDays}d)…", Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                val res = app.immersion.syncMatureCardsFromAnkiDroid(
                    review = app.review,
                    userDb = app.userDb,
                    matureIntervalDays = app.settings.youngThresholdDays,
                )
                if (!isAdded) return@launch
                res.fold(
                    onSuccess = { count ->
                        Toast.makeText(requireContext(), "✓ Synced $count mature words from AnkiDroid into Known", Toast.LENGTH_LONG).show()
                    },
                    onFailure = { err ->
                        Toast.makeText(requireContext(), "AnkiDroid sync failed: ${err.message}", Toast.LENGTH_LONG).show()
                    },
                )
            }
        }

        private fun showVocabExportImportDialog() {
            val options = arrayOf(
                "Export Vocabulary as JSON (copy + save file)",
                "Export Vocabulary as CSV (copy + save file)",
                "Import Vocabulary (paste JSON or CSV)",
            )
            AlertDialog.Builder(requireContext())
                .setTitle("Portable Vocabulary Backup")
                .setItems(options) { _, which ->
                    when (which) {
                        0 -> exportVocab(asJson = true)
                        1 -> exportVocab(asJson = false)
                        2 -> showVocabImportPrompt()
                    }
                }
                .setNegativeButton("Close", null)
                .show()
        }

        private fun exportVocab(asJson: Boolean) {
            lifecycleScope.launch {
                val (payload, path) = withContext(Dispatchers.IO) {
                    val data = if (asJson) app.immersion.exportJson() else app.immersion.exportCsv()
                    val dir = File(requireContext().filesDir, "exports").apply { mkdirs() }
                    val ext = if (asJson) "json" else "csv"
                    val out = File(dir, "gaku_vocab.$ext")
                    out.writeText(data, Charsets.UTF_8)
                    data to out.absolutePath
                }
                requireContext().getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("Gaku Vocab", payload))
                Toast.makeText(requireContext(), "Copied to clipboard & saved to $path", Toast.LENGTH_LONG).show()
            }
        }

        private fun showVocabImportPrompt() {
            val input = EditText(requireContext()).apply {
                hint = "Paste Gaku JSON or CSV lines here…"
                minLines = 4
                maxLines = 8
            }
            AlertDialog.Builder(requireContext())
                .setTitle("Import Vocabulary (JSON / CSV)")
                .setView(input)
                .setPositiveButton("Import") { _, _ ->
                    val raw = input.text.toString()
                    lifecycleScope.launch {
                        val res = withContext(Dispatchers.IO) {
                            runCatching { app.immersion.importJsonOrCsv(raw, app.userDb) }
                        }
                        res.fold(
                            onSuccess = { n -> Toast.makeText(requireContext(), "✓ Imported $n vocabulary entries", Toast.LENGTH_LONG).show() },
                            onFailure = { e -> Toast.makeText(requireContext(), "Import failed: ${e.message}", Toast.LENGTH_LONG).show() },
                        )
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        // ---- Updates & Obtainium ----

        private fun checkForUpdatesDialog() {
            val progressDialog = AlertDialog.Builder(requireContext())
                .setTitle("Checking for Updates")
                .setMessage("Connecting to GitHub Releases…")
                .setCancelable(false)
                .create()
            progressDialog.show()

            lifecycleScope.launch {
                val result = try {
                    app.updateManager.checkForUpdates()
                } catch (e: Exception) {
                    progressDialog.dismiss()
                    if (!isAdded) return@launch
                    AlertDialog.Builder(requireContext())
                        .setTitle("Update Check Failed")
                        .setMessage("Could not check for updates:\n${e.message}\n\nPlease check your connection or check GitHub directly.")
                        .setPositiveButton("Open GitHub") { _, _ ->
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(UpdateManager.GITHUB_RELEASES_WEB_URL)))
                        }
                        .setNegativeButton("Close", null)
                        .show()
                    return@launch
                }

                progressDialog.dismiss()
                if (!isAdded) return@launch

                if (!result.isUpdateAvailable) {
                    AlertDialog.Builder(requireContext())
                        .setTitle("You're Up to Date!")
                        .setMessage("Gaku v${result.currentVersionName} is currently the newest release.")
                        .setPositiveButton("OK", null)
                        .show()
                    return@launch
                }

                val builder = AlertDialog.Builder(requireContext())
                    .setTitle("Update Available: v${result.latestVersionName}")

                val msg = buildString {
                    if (result.releaseNotes.isNotBlank()) {
                        append(result.releaseNotes.trim()).append("\n\n")
                    }
                    append("Current: v").append(result.currentVersionName).append(" (code ").append(result.currentVersionCode).append(")\n")
                    append("Latest: v").append(result.latestVersionName).append(" (code ").append(result.latestVersionCode).append(")\n\n")

                    if (result.canUseDelta && result.deltaPatchAsset != null) {
                        val patchMb = formatMb(result.deltaPatchAsset.sizeBytes)
                        val fullMb = result.targetApkAsset?.let { formatMb(it.sizeBytes) } ?: "unknown"
                        val savingsPct = if (result.targetApkAsset != null && result.targetApkAsset.sizeBytes > 0) {
                            ((1.0 - result.deltaPatchAsset.sizeBytes.toDouble() / result.targetApkAsset.sizeBytes) * 100).toInt()
                        } else 0
                        append("⚡ In-App Delta Patch: ").append(patchMb)
                        if (savingsPct > 0) {
                            append(" (saves ").append(savingsPct).append("% vs full ").append(fullMb).append(" APK!)")
                        }
                    } else {
                        val fullMb = result.targetApkAsset?.let { formatMb(it.sizeBytes) } ?: "unknown"
                        append("Full APK Download: ").append(fullMb)
                        if (result.fallbackReason != null) {
                            append(" (").append(result.fallbackReason).append(")")
                        }
                    }
                }
                builder.setMessage(msg)

                if (result.canUseDelta && result.deltaPatchAsset != null) {
                    builder.setPositiveButton("Update (Delta ${formatMb(result.deltaPatchAsset.sizeBytes)})") { _, _ ->
                        startUpdateDownload(result, useDelta = true)
                    }
                    if (result.targetApkAsset != null) {
                        builder.setNeutralButton("Full APK") { _, _ ->
                            startUpdateDownload(result, useDelta = false)
                        }
                    }
                } else if (result.targetApkAsset != null) {
                    builder.setPositiveButton("Download & Install") { _, _ ->
                        startUpdateDownload(result, useDelta = false)
                    }
                } else {
                    builder.setPositiveButton("View on GitHub") { _, _ ->
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(result.releaseUrl)))
                    }
                }

                builder.setNegativeButton("Later", null)
                builder.show()
            }
        }

        private fun startUpdateDownload(result: UpdateCheckResult, useDelta: Boolean) {
            val progressDialog = AlertDialog.Builder(requireContext())
                .setTitle(if (useDelta) "Downloading Delta Patch" else "Downloading Full APK")
                .setMessage("Starting download…")
                .setCancelable(false)
                .create()
            progressDialog.show()

            lifecycleScope.launch {
                try {
                    val updatesDir = app.updateManager.getUpdatesDir()
                    val targetApk = File(updatesDir, "Gaku-v${result.latestVersionName}.apk")

                    if (useDelta && result.canUseDelta && result.patchChain.size > 1) {
                        activity?.runOnUiThread {
                            progressDialog.setTitle("Applying Multi-Hop Delta Patch")
                            progressDialog.setMessage("Downloading and applying patch chain (${result.patchChain.size} steps)…")
                        }
                        withContext(Dispatchers.IO) {
                            app.updateManager.applyDeltaPatchChain(
                                chain = result.patchChain,
                                finalTargetApkFile = targetApk,
                            ) { stepIndex, totalSteps, written, total ->
                                val pct = if (total > 0) (written * 100 / total).toInt() else 0
                                activity?.runOnUiThread {
                                    progressDialog.setMessage("Step $stepIndex of $totalSteps: $pct% (${formatMb(written)} / ${formatMb(total)})")
                                }
                            }
                        }
                    } else if (useDelta && result.deltaPatchAsset != null) {
                        val patchFile = File(updatesDir, result.deltaPatchAsset.name)
                        withContext(Dispatchers.IO) {
                            app.updateManager.downloadAsset(
                                asset = result.deltaPatchAsset,
                                destinationFile = patchFile,
                                expectedSha256 = result.patchSha256,
                            ) { downloaded, total ->
                                val pct = if (total > 0) (downloaded * 100 / total).toInt() else 0
                                activity?.runOnUiThread {
                                    progressDialog.setMessage("Downloading delta patch: $pct% (${formatMb(downloaded)} / ${formatMb(total)})")
                                }
                            }
                        }

                        activity?.runOnUiThread {
                            progressDialog.setTitle("Applying Delta Patch")
                            progressDialog.setMessage("Reconstructing APK from base APK + patch…")
                        }

                        withContext(Dispatchers.IO) {
                            app.updateManager.applyDeltaPatch(
                                patchFile = patchFile,
                                targetApkFile = targetApk,
                                expectedTargetSha256 = result.targetApkSha256,
                            ) { written, total ->
                                val pct = if (total > 0) (written * 100 / total).toInt() else 0
                                activity?.runOnUiThread {
                                    progressDialog.setMessage("Patching APK: $pct% (${formatMb(written)} / ${formatMb(total)})")
                                }
                            }
                        }
                    } else if (result.targetApkAsset != null) {
                        withContext(Dispatchers.IO) {
                            app.updateManager.downloadAsset(
                                asset = result.targetApkAsset,
                                destinationFile = targetApk,
                                expectedSha256 = result.targetApkSha256,
                            ) { downloaded, total ->
                                val pct = if (total > 0) (downloaded * 100 / total).toInt() else 0
                                activity?.runOnUiThread {
                                    progressDialog.setMessage("Downloading APK: $pct% (${formatMb(downloaded)} / ${formatMb(total)})")
                                }
                            }
                        }
                    } else {
                        throw IllegalStateException("No download asset available")
                    }

                    progressDialog.dismiss()
                    if (!isAdded) return@launch

                    val installed = app.updateManager.triggerInstall(targetApk)
                    if (!installed) {
                        Toast.makeText(
                            requireContext(),
                            "Please allow installation from this source, then tap Install.",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                } catch (e: Exception) {
                    progressDialog.dismiss()
                    if (!isAdded) return@launch
                    val errorDialog = AlertDialog.Builder(requireContext())
                        .setTitle("Update Failed")
                        .setMessage("Failed to download or apply update:\n${e.message}")
                    if (useDelta && result.targetApkAsset != null) {
                        errorDialog
                            .setPositiveButton("Download Full APK (${formatMb(result.targetApkAsset.sizeBytes)})") { _, _ ->
                                startUpdateDownload(result, useDelta = false)
                            }
                            .setNegativeButton("Cancel", null)
                    } else {
                        errorDialog.setPositiveButton("OK", null)
                    }
                    errorDialog.show()
                }
            }
        }

        private fun showAboutAppInfoDialog() {
            val baseSha256 = runCatching { app.updateManager.getInstalledApkSha256() }.getOrDefault("unavailable")
            val msg = buildString {
                append("Gaku-redone: Zero-GMS Immersion Japanese OCR\n\n")
                append("Version: v").append(BuildConfig.VERSION_NAME).append("\n")
                append("Build Code: ").append(BuildConfig.VERSION_CODE).append("\n")
                append("Flavor: ").append(BuildConfig.FLAVOR).append("\n")
                append("Supported ABIs: ").append(Build.SUPPORTED_ABIS.joinToString(", ")).append("\n\n")
                append("Installed Base APK:\n").append(requireContext().applicationInfo.sourceDir).append("\n\n")
                append("Base APK SHA-256:\n").append(baseSha256).append("\n\n")
                append("Obtainium Deep Link:\n").append(UpdateManager.OBTAINIUM_DEEP_LINK)
            }
            AlertDialog.Builder(requireContext())
                .setTitle("Version & Device Info")
                .setMessage(msg)
                .setPositiveButton("Copy Info") { _, _ ->
                    val cm = requireContext().getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText("Gaku Device Info", msg))
                    Toast.makeText(requireContext(), "Copied device info to clipboard", Toast.LENGTH_SHORT).show()
                }
                .setNeutralButton("Open in Obtainium") { _, _ ->
                    app.updateManager.openInObtainium()
                }
                .setNegativeButton("Close", null)
                .show()
        }

        private fun handleCustomPatchFile(uri: Uri) {
            val progressDialog = AlertDialog.Builder(requireContext())
                .setTitle("Applying Custom Delta Patch")
                .setMessage("Reading patch file…")
                .setCancelable(false)
                .create()
            progressDialog.show()

            lifecycleScope.launch {
                try {
                    val updatesDir = app.updateManager.getUpdatesDir()
                    val patchFile = File(updatesDir, "custom.patch")
                    val targetApk = File(updatesDir, "Gaku-custom-patched.apk")

                    withContext(Dispatchers.IO) {
                        requireContext().contentResolver.openInputStream(uri)?.use { input ->
                            patchFile.outputStream().use { output ->
                                input.copyTo(output)
                            }
                        } ?: throw IllegalStateException("Could not open selected patch file")

                        activity?.runOnUiThread {
                            progressDialog.setMessage("Reconstructing APK from installed base APK + custom patch…")
                        }

                        app.updateManager.applyLocalPatchFile(
                            patchFile = patchFile,
                            targetApkFile = targetApk,
                            expectedTargetSha256 = null,
                        ) { written, total ->
                            val pct = if (total > 0) (written * 100 / total).toInt() else 0
                            activity?.runOnUiThread {
                                progressDialog.setMessage("Patching APK: $pct% (${formatMb(written)} / ${formatMb(total)})")
                            }
                        }
                    }

                    progressDialog.dismiss()
                    if (!isAdded) return@launch

                    val installed = app.updateManager.triggerInstall(targetApk)
                    if (!installed) {
                        Toast.makeText(
                            requireContext(),
                            "Please allow installation from this source, then tap Install.",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                } catch (e: Exception) {
                    progressDialog.dismiss()
                    if (!isAdded) return@launch
                    AlertDialog.Builder(requireContext())
                        .setTitle("Patch Application Failed")
                        .setMessage("Failed to apply custom delta patch:\n${e.message}\n\nPlease verify that the patch file matches your installed version and architecture.")
                        .setPositiveButton("OK", null)
                        .show()
                }
            }
        }

        private fun pickDeck(key: String, load: suspend () -> List<Pair<String, String>>) {
            lifecycleScope.launch {
                val decks = runCatching { load() }.getOrElse {
                    Toast.makeText(requireContext(), "Could not load decks: ${it.message}", Toast.LENGTH_LONG).show(); return@launch
                }
                if (decks.isEmpty()) { Toast.makeText(requireContext(), "No decks found", Toast.LENGTH_SHORT).show(); return@launch }
                val labels = (listOf("(none)") + decks.map { it.second }).toTypedArray()
                AlertDialog.Builder(requireContext()).setTitle("Choose deck").setItems(labels) { _, i ->
                    val id = if (i == 0) "" else decks[i - 1].first
                    findPreference<EditTextPreference>(key)?.text = id
                }.show()
            }
        }

        private fun formatMb(bytes: Long): String =
            String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
    }
}
