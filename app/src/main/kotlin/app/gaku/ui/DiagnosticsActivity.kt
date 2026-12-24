package app.gaku.ui

import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import app.gaku.BuildConfig
import app.gaku.GakuApp
import app.gaku.R
import app.gaku.model.OcrResult
import app.gaku.model.ParsedText
import app.gaku.model.TextDirection
import app.gaku.model.WordStatus
import app.gaku.overlay.TapLatency
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Diagnostics:
 * - Live LiteRT 2.5 / Kirin Hardware Telemetry Card (`fullyAccelerated`, `hiAiDetected`, `gmsFree`,
 *   `physicalBigCores`, per-stage OCR ms breakdown, GPU renderer, model tier & load ms)
 * - Auto-Rescan native diff µs telemetry
 * - TapLatency popup profiler
 * - 4-sample OCR self-test w/ CER
 * - 21-sentence Tokenizer comparison (Built-in vs Sudachi)
 * - Last OCR & Last parse inspection
 */
class DiagnosticsActivity : BaseActivity() {
    private companion object {
        /** Kept in sync with tools/tokenizer_sentences.txt (host-side comparison). */
        val COMPARISON_SENTENCES = listOf(
            "食べさせられなかった", "本を読んでいます", "学校に行っちゃった", "昨日の映画は面白かった", "図書館で日本語の本を借りました",
            "ひらがなだけでかいたぶんしょうはよみにくい", "人口は5億8000万人です", "田中さんと山田太郎は東京に住んでいる",
            "コンピューターでインターネットのニュースをチェックする", "ちょっと待ってください", "先生に本をいただきました",
            "今何してるの？", "この漢字が読めますか", "財布を盗まれた", "毎日勉強しなければならない", "もう全部食べてしまった",
            "寒くなかったので窓を開けておいた", "行きたくないと言っていた", "静かな部屋で勉強しています", "彼は来なかったけど、私は来た",
            "雨が降るかもしれない",
        )
    }

    private val app get() = GakuApp.instance
    private lateinit var hwBadge: TextView
    private lateinit var hwTelemetry: TextView
    private lateinit var rescanTelemetry: TextView
    private lateinit var info: TextView
    private lateinit var selfTest: TextView
    private lateinit var tokCompare: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Diagnostics"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        scrollPage {
            header("LiteRT 2.5 / Kirin Hardware Telemetry")
            card {
                row {
                    gravity = Gravity.CENTER_VERTICAL
                    addView(TextView(context).apply { text = "Active OCR Runtime"; textSize = 15.5f; typeface = MEDIUM; setTextColor(context.ink()) }, lp(0, weight = 1f))
                    hwBadge = context.chip("Probing…", color(R.color.gaku_primary)).also { addView(it) }
                }
                hwTelemetry = mono("Loading telemetry…")
                button("Clear GPU probe cache & reload OCR", outlined = true) {
                    lifecycleScope.launch {
                        app.engine.gpuCache.clear()
                        app.engine.invalidate()
                        app.engine.warmUp()
                        refreshInfo()
                        Toast.makeText(this@DiagnosticsActivity, "GPU cache cleared & OCR reloaded", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            header("Auto-Rescan Frame-Diff Telemetry")
            rescanTelemetry = mono("No Auto-Rescan frames processed yet.")
            header("Engine & Environment")
            info = mono()
            header("Popup latency")
            text("Measured from your finger lifting off an underlined word until the definition's first frame is on screen.", 13f, color = context.ink2())
            mono(TapLatency.summary())
            header("OCR self-test")
            text("Runs the bundled sample images through the engine and reports character error rate.", 13f, color = context.ink2())
            button("Run OCR self-test") { runSelfTest() }
            selfTest = mono("Not run yet.").apply { tag = "selftest" }
            header("Tokenizer comparison")
            text("Parses fixed tricky sentences with the built-in parser and with Sudachi (if its dictionary is installed) " +
                "and shows both segmentations. Words are separated by │; 〈lemma〉 follows inflected words.", 13f, color = context.ink2())
            button("Run tokenizer comparison") { runTokenizerComparison() }
            tokCompare = mono("Not run yet.")
            header("Last OCR")
            mono(describe(app.lastOcr))
            header("Last parse")
            mono(app.lastParse?.let { p -> "${p.backend}${p.error?.let { "  ($it)" } ?: ""}\n" + p.words.joinToString("  ") { "${it.surface}[${it.status.label}]" } } ?: "—")
        }
        lifecycleScope.launch { app.engine.warmUp(); refreshInfo() }
        refreshInfo()
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    private fun refreshInfo() {
        val tel = app.engine.telemetry
        val caps = app.engine.capabilities
        hwBadge.text = tel?.activeBadge ?: "LiteRT 2.5 • ${caps.socDisplayName}"
        hwTelemetry.text = buildString {
            appendLine("Badge: ${tel?.activeBadge ?: app.engine.description}")
            appendLine("SoC: ${caps.socDisplayName} (Kirin=${caps.isKirin}, gen=${caps.kirinGeneration.displayName}, nativeProbe=${caps.probedViaNative})")
            appendLine("CPU topology: physicalBigCores=${caps.topology.physicalBigCores} · physical=${caps.topology.physicalCores} · logical=${caps.topology.logicalCores} · SMT=${caps.topology.hasSmt} · recommended=${caps.topology.recommendedThreads}T")
            appendLine("ARM ISA: fp16=${caps.isa.fp16} · dotprod=${caps.isa.dotprod} · i8mm=${caps.isa.i8mm} · sve2=${caps.isa.sve2}")
            appendLine("GPU: ${caps.gpu.renderer.ifBlank { caps.gpu.vendor.displayName }} (vendor=${caps.gpu.vendor.name}, sw=${caps.gpu.isSoftwareGpu}, OpenCL=${caps.hasOpenCl})")
            appendLine("Flags: fullyAccelerated=${tel?.fullyAccelerated ?: false} · hiAiDetected=${caps.hiAiDetected} · gmsFree=${caps.gmsFree}")
            if (tel != null) {
                appendLine("Model tier: ${tel.modelTierDisplayName} (${String.format(Locale.US, "%.2f", tel.modelTierSizeMb)} MB) · load=${tel.modelLoadMs} ms")
                appendLine("DET backend: ${tel.detBackendDescription}")
                appendLine("REC backend: ${tel.recBackendDescription}")
                tel.fallbackReason?.let { appendLine("Fallback reason: $it") }
                if (tel.stageTimingsMs.isNotEmpty()) {
                    append("Last OCR stages: ")
                    appendLine(tel.stageTimingsMs.entries.joinToString(" · ") { "${it.key}=${it.value}ms" })
                }
            } else {
                appendLine("Model tier: ${app.ocrTierManager.getActiveTierSpec().displayName} (warming up…)")
            }
        }.trimEnd()

        val rt = app.lastRescanTelemetry
        rescanTelemetry.text = if (rt == null) {
            "Auto-Rescan inactive (enable ● Auto on the overlay toolbar to measure live µs diff timings)."
        } else {
            buildString {
                appendLine("Engine: ${if (rt.usingNative) "libgaku_native.so (SIMD NEON/SSE2)" else "Kotlin fallback"} · state=${rt.state.label}")
                appendLine("Config: enabled=${rt.enabled} · staticMs=${rt.staticMs}ms · sensitivity=${rt.sensitivity.label} · poll=${rt.recommendedPollMs}ms (~${1000 / rt.recommendedPollMs.coerceAtLeast(1)} Hz)")
                appendLine("Diff timing: last=${rt.lastDiffUs} µs · avg=${rt.avgDiffUs} µs")
                appendLine("Counters: frames=${rt.framesProcessed} · triggers=${rt.triggersFired} · dedupsSkipped=${rt.dedupsSkipped} · maskedCursorTiles=${rt.oscTileCount}")
                if (rt.pausedReasons.isNotEmpty()) {
                    append("Paused by: ").append(rt.pausedReasons.joinToString(", ") { it.name })
                }
            }.trimEnd()
        }

        info.text = buildString {
            append("App: ").append(BuildConfig.APPLICATION_ID).append(' ').append(BuildConfig.VERSION_NAME).append('\n')
            append("Flavor/engine: ").append(BuildConfig.FLAVOR).append(" / ").append(BuildConfig.ENGINE).append('\n')
            append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append(" · Android ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(") · ").append(Build.SUPPORTED_ABIS.joinToString()).append('\n')
            append("Backend: ").append(app.engine.description).append('\n')
            append("Model load: ").append(app.engine.loadTimeMs).append(" ms\n")
            app.engine.lastError?.let { append("Last error: ").append(it).append('\n') }
            append("Offline tokenizer: ").append(app.settings.offlineTokenizer).append(" · Sudachi ")
                .append(when { !app.sudachi.libraryAvailable -> "no native lib"; app.sudachi.isLoaded -> "loaded"; app.sudachi.isInstalled -> "installed"; else -> "not installed" })
                .append('\n')
            append("TTS backend: ").append(app.settings.ttsBackend.name).append(" · Auto-TTS: ").append(app.settings.autoTtsEnabled).append('\n')
            append("Helium AI: ").append(app.settings.toHeliumConfig().resolvedModelId()).append(" (thinking=").append(app.settings.heliumThinkingLevel.wireValue).append(")\n")
            append("Parser: ").append(app.parser().name).append(" · sync: ").append(app.review.syncTarget() ?: "local").append('\n')
            append("Outbox: ").append(app.userDb.pendingCount()).append(" queued, ").append(app.userDb.failedCount()).append(" failed")
        }
    }

    private fun describe(r: OcrResult?): String {
        if (r == null) return "No OCR yet in this session."
        return buildString {
            append(r.backend).append(" · ").append(r.imageWidth).append('×').append(r.imageHeight).append(" · ")
            append(r.timingsMs.entries.joinToString { "${it.key} ${it.value}ms" }).append('\n')
            r.lines.forEachIndexed { i, l ->
                append("L").append(i).append(if (l.vertical) " (V) " else " (H) ").append(l.text).append('\n')
                l.chars.filter { it.prob < 0.9f || it.correctedBy != null }.forEach { c ->
                    append("   ").append(c.text).append(" %.0f%%".format(c.prob * 100))
                    if (c.correctedBy != null) append(" ← ").append(c.original).append(" (").append(c.correctedBy).append(')')
                    append("  alt: ").append(c.candidates.take(5).joinToString(" ") { "${it.text}${if (it.prob > 0) "%.0f".format(it.prob * 100) else "~"}" })
                    append('\n')
                }
            }
        }
    }

    private fun runTokenizerComparison() {
        tokCompare.text = "Running…"
        lifecycleScope.launch {
            val out = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                val dict = app.dictionary
                val noStatus: (String, String) -> WordStatus = { _, _ -> WordStatus.UNKNOWN }
                fun seg(p: ParsedText) = p.words.joinToString("│") { w ->
                    if (w.lemma.isNotEmpty() && w.lemma != w.surface) "${w.surface}〈${w.lemma}〉" else w.surface
                }
                val sb = StringBuilder()
                dict.ensureReady()
                val t0 = System.nanoTime()
                val sudachiOk = app.sudachi.warmUp()
                sb.append("Sudachi: ").append(
                    if (sudachiOk) "loaded (${app.sudachi.loadTimeMs} ms load, ${(System.nanoTime() - t0) / 1_000_000} ms now)"
                    else "unavailable — ${app.sudachi.lastError ?: "dictionary not installed (Settings → Manage dictionaries)"}",
                ).append("\n\n")
                var tb = 0L; var ts = 0L
                for (s in COMPARISON_SENTENCES) {
                    val a0 = System.nanoTime(); val b = dict.parseBuiltin(s, noStatus); val a1 = System.nanoTime()
                    tb += a1 - a0
                    sb.append(s).append('\n')
                    sb.append("  built-in ").append("%5.1f".format((a1 - a0) / 1e6)).append(" ms  ").append(seg(b)).append('\n')
                    if (sudachiOk) {
                        val c0 = System.nanoTime()
                        val p = runCatching { dict.parseSudachi(s, noStatus) }
                        val c1 = System.nanoTime(); ts += c1 - c0
                        sb.append("  sudachi  ").append("%5.1f".format((c1 - c0) / 1e6)).append(" ms  ")
                            .append(p.fold({ seg(it) }, { "ERROR ${it.message}" })).append('\n')
                    }
                }
                sb.append("\nTotal: built-in ").append("%.1f".format(tb / 1e6)).append(" ms")
                if (sudachiOk) sb.append(", sudachi ").append("%.1f".format(ts / 1e6)).append(" ms")
                sb.toString()
            }
            tokCompare.text = out
        }
    }

    private fun lev(a: String, b: String): Int {
        val d = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = d[0]; d[0] = i
            for (j in 1..b.length) { val t = d[j]; d[j] = minOf(d[j] + 1, d[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1); prev = t }
        }
        return d[b.length]
    }

    private fun runSelfTest() {
        lifecycleScope.launch {
            selfTest.text = "Running…"
            val sb = StringBuilder()
            var total = 0; var errors = 0
            val names = assets.list("samples").orEmpty().filter { it.endsWith(".png") }.sorted()
            for (n in names) {
                val expected = assets.open("samples/" + n.removeSuffix(".png") + ".txt").bufferedReader().readText().trim()
                val bmp = assets.open("samples/$n").use { BitmapFactory.decodeStream(it) }
                val dir = if (n.startsWith("v")) TextDirection.VERTICAL else TextDirection.AUTO
                val t0 = System.currentTimeMillis()
                val r = runCatching { app.engine.recognize(bmp, dir) }.getOrElse { sb.append("$n: ERROR ${it.message}\n"); null } ?: continue
                val ms = System.currentTimeMillis() - t0
                val got = r.lines.joinToString("") { it.text }.replace("\n", "")
                val exp = expected.replace("\n", "")
                val e = lev(got, exp); total += exp.length; errors += e
                sb.append(if (e == 0) "✓ " else "✗ ").append(n).append("  ").append(ms).append(" ms  CER ").append("%.1f%%".format(100.0 * e / exp.length.coerceAtLeast(1))).append('\n')
                sb.append("   got: ").append(got).append('\n')
                if (e > 0) sb.append("   exp: ").append(exp).append('\n')
                app.lastOcr = r
            }
            sb.append("Overall CER: ").append("%.2f%%".format(100.0 * errors / total.coerceAtLeast(1)))
            selfTest.text = sb
            refreshInfo()
        }
    }
}
