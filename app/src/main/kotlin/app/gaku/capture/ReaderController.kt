package app.gaku.capture

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import android.media.Image
import android.util.Log
import android.widget.Toast
import app.gaku.GakuApp
import app.gaku.engine.ComprehensionSnapshot
import app.gaku.engine.ImmersionState
import app.gaku.engine.ImmersionTracker
import app.gaku.model.CardContext
import app.gaku.model.CandidateSource
import app.gaku.model.Grade
import app.gaku.model.MiningAction
import app.gaku.model.OcrResult
import app.gaku.model.ParsedText
import app.gaku.model.ParsedWord
import app.gaku.model.TextDirection
import app.gaku.model.WordStatus
import app.gaku.overlay.CandidateWindow
import app.gaku.overlay.CardCache
import app.gaku.overlay.CaptureListener
import app.gaku.overlay.CaptureWindow
import app.gaku.overlay.EditWindow
import app.gaku.overlay.HeliumSheetView
import app.gaku.overlay.JoyconBubble
import app.gaku.overlay.JoyconBubbleCallbacks
import app.gaku.overlay.Overlay
import app.gaku.overlay.OverlayChar
import app.gaku.overlay.OverlayToolbar
import app.gaku.overlay.OverlayToolbarCallbacks
import app.gaku.overlay.OverlayWord
import app.gaku.overlay.RasterPitchRecolorEngine
import app.gaku.overlay.PresetBar
import app.gaku.overlay.Scrim
import app.gaku.overlay.SessionLogDrawer
import app.gaku.overlay.WordActions
import app.gaku.overlay.WordPopup
import app.gaku.ui.LookupActivity
import app.gaku.ui.OwnUi
import io.gaku.tts.TtsStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/**
 * The reading flow:
 * hide chrome -> wait for a fresh frame -> crop ROI -> LiteRT/Kirin OCR -> parse -> draw 5-state underlines
 * & progressive furigana -> Auto-TTS -> post-render Auto-Rescan baseline.
 *
 * Also coordinates Auto-Rescan (zero-copy native frame diff), Freeze Frame, Google Helium streaming Explain,
 * 1-tap background AnkiDroid mining, 1T/comprehension HUD, span nudging, and the 50-line Session Sentence Log.
 */
class ReaderController(
    private val ctx: Context,
    private val capturerProvider: () -> ScreenCapturer?,
    private val onStopRequested: () -> Unit,
    private val onStateChanged: () -> Unit,
) : CaptureListener, WordActions, OverlayToolbarCallbacks {

    private val app = GakuApp.instance
    private val settings = app.settings
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val window = CaptureWindow(ctx, settings, this)

    /** Absorbs taps outside popups (closing them) and forwards gestures inside the capture box to it. */
    private val scrim: Scrim = Scrim(ctx, { window }) { closePopups() }
    private val popup: WordPopup = WordPopup(ctx, app.dictionary, this, scrim) { updatePopupPause() }
    private val candidates: CandidateWindow = CandidateWindow(ctx, ::onCandidatePicked, { onEditText() }, scrim) { updatePopupPause() }
    private val editor = EditWindow(ctx, ::onTextEdited)
    private val heliumSheet = HeliumSheetView(
        ctx = ctx,
        scrim = scrim,
        onSpeak = { text -> speakNow(text) },
        onDismissed = { updatePopupPause() },
    )
    private val logDrawer = SessionLogDrawer(
        ctx = ctx,
        scrim = scrim,
        onSelectLine = { entry ->
            runCatching {
                ctx.startActivity(
                    Intent(ctx, LookupActivity::class.java)
                        .putExtra(Intent.EXTRA_TEXT, entry.text)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        },
        onExplainLine = { entry ->
            heliumSheet.show(entry.text, selectedWord = null, cropJpeg = entry.thumbnailJpeg)
            updatePopupPause()
        },
        onSpeakLine = { entry -> speakNow(entry.text) },
        onDismissed = { updatePopupPause() },
    )
    private val toolbar = OverlayToolbar(ctx, this)
    private val joycon = JoyconBubble(ctx, settings, object : JoyconBubbleCallbacks {
        override fun onStepLine(delta: Int) {
            window.stepActiveLine(delta)
            syncJoyconLines()
        }
        override fun onStepWord(delta: Int) = window.stepActiveWord(delta)
        override fun onLookupFocusedWord() {
            window.getFocusedWord()?.let { onWordTap(it) }
        }
    })
    private val presets = PresetBar(
        ctx = ctx,
        onPreset = { w, h -> window.applyPreset(w, h) },
        onDirection = { cycleDirection().name },
        onInstantToggle = { toggleInstant(); settings.instantMode },
        onAutoRescanToggle = { toggleAutoRescan(); settings.autoRescanEnabled },
        onFreezeToggle = { toggleFreeze(); settings.freezeFrame },
    )

    private val autoRescan = AutoRescanController(
        staticMs = settings.autoRescanStaticMs,
        sensitivity = settings.autoRescanSensitivity,
    )

    private var ocrJob: Job? = null
    private var ocr: OcrResult? = null
    private var parsed: ParsedText? = null
    private var lastComprehension: ComprehensionSnapshot? = null
    @Volatile private var lastCropBitmap: Bitmap? = null
    @Volatile private var lastCropJpeg: ByteArray? = null
    @Volatile private var lastFullScreenshotBytes: ByteArray? = null
    @Volatile private var isSpeaking = false
    @Volatile private var cachedInnerRect = Rect()
    @Volatile private var cachedScreenSize = Overlay.screenSize(ctx)

    /** Geometry of the last OCR crop, used to map boxes and raster overlays back to the window. */
    private var cropOrigin = 0 to 0
    private var cropOriginX = 0f
    private var cropOriginY = 0f
    private var scale = 1f to 1f
    private var cropViewRect = Rect()
    private var cropDestRect: RectF? = null
    private var joinMap = IntArray(0)

    val isHidden get() = settings.hidden

    fun show() {
        OwnUi.listener = { own: Boolean ->
            autoRescan.setPauseReason(RescanPauseReason.OWN_UI, own)
            if (own) {
                dismissAll()
                toolbar.hide()
                joycon.hide()
                window.suppressed = true
                ocr = null
                parsed = null
                app.tts.stop()
                app.tts.resetAutoSpeakDedup()
            } else {
                window.suppressed = false
                syncAutoRescanSettings()
                if (!settings.hidden) {
                    window.show()
                    refreshToolbar()
                    refreshJoycon()
                }
            }
        }
        syncAutoRescanSettings()
        autoRescan.setPauseReason(RescanPauseReason.HIDDEN, settings.hidden)
        if (!settings.hidden) {
            window.show()
            window.post {
                updateCachedGeometry()
                refreshToolbar()
                refreshJoycon()
            }
        }
        capturerProvider()?.frameObserver = { img -> onCaptureFrame(img) }
        observeTtsStatus()
        scope.launch { app.engine.warmUp() }
    }

    private fun observeTtsStatus() {
        scope.launch {
            app.tts.status.collect { st ->
                isSpeaking = st is TtsStatus.Speaking || st is TtsStatus.Synthesizing
                toolbar.updateSpeaking(isSpeaking)
                when (st) {
                    is TtsStatus.FallbackNotice -> toast(st.reason)
                    is TtsStatus.MissingVoiceData -> toast("Japanese TTS voice missing — install in Settings → Auto-TTS")
                    is TtsStatus.Error -> toast("TTS playback error: ${st.message}")
                    else -> Unit
                }
            }
        }
    }

    private fun syncAutoRescanSettings() {
        autoRescan.configure(settings.autoRescanStaticMs, settings.autoRescanSensitivity)
        autoRescan.setPauseReason(RescanPauseReason.DISABLED, !settings.autoRescanEnabled)
        autoRescan.setPauseReason(RescanPauseReason.FREEZE_FRAME, settings.freezeFrame)
        window.setFrozen(settings.freezeFrame)
        toolbar.updateAutoRescan(settings.autoRescanEnabled, autoRescan.currentState)
        toolbar.updateFreeze(settings.freezeFrame)
        app.lastRescanTelemetry = autoRescan.telemetrySnapshot()
    }

    private fun updatePopupPause() {
        val open = popup.isShowing || candidates.isShowing || heliumSheet.isShowing || logDrawer.isShowing
        autoRescan.setPauseReason(RescanPauseReason.POPUP_OPEN, open)
        toolbar.updateAutoRescan(settings.autoRescanEnabled, autoRescan.currentState)
    }

    private fun updateCachedGeometry() {
        if (!window.isAttachedToWindow) return
        cachedScreenSize = Overlay.screenSize(ctx)
        cachedInnerRect = window.innerScreenRect()
    }

    private fun refreshToolbar() {
        if (!settings.showFloatingToolbar || settings.hidden || window.suppressed) {
            toolbar.hide()
            return
        }
        val rect = Overlay.screenRect(window)
        if (rect.width() > 0 && rect.height() > 0) {
            toolbar.show(rect)
            toolbar.updateAutoRescan(settings.autoRescanEnabled, autoRescan.currentState)
            toolbar.updateFreeze(settings.freezeFrame)
            toolbar.updateComprehension(lastComprehension)
            toolbar.updateLogCount(app.immersion.sessionLines().size)
        }
    }

    private fun syncJoyconLines() {
        val lines = window.getLines()
        joycon.updateLines(lines.size, window.getActiveLinePosition(), window.words.any { it.vertical })
    }

    private fun refreshJoycon() {
        if (!settings.joyconEnabled || settings.hidden || window.suppressed) {
            joycon.hide()
            return
        }
        joycon.show()
        syncJoyconLines()
    }

    fun setHidden(h: Boolean) {
        settings.hidden = h
        autoRescan.setPauseReason(RescanPauseReason.HIDDEN, h)
        if (h) {
            dismissAll()
            toolbar.hide()
            joycon.hide()
            window.hide()
            app.tts.stop()
            app.tts.resetAutoSpeakDedup()
        } else {
            window.show()
            window.post {
                updateCachedGeometry()
                refreshToolbar()
                refreshJoycon()
            }
        }
        onStateChanged()
    }

    fun cycleDirection(): TextDirection {
        val next = TextDirection.entries[(settings.textDirection.ordinal + 1) % TextDirection.entries.size]
        settings.textDirection = next
        onStateChanged()
        return next
    }

    fun toggleInstant() {
        settings.instantMode = !settings.instantMode
        onStateChanged()
    }

    fun toggleAutoRescan() {
        settings.autoRescanEnabled = !settings.autoRescanEnabled
        if (settings.autoRescanEnabled && settings.freezeFrame) {
            settings.freezeFrame = false
        }
        autoRescan.reset(clearDedup = false)
        syncAutoRescanSettings()
        if (settings.autoRescanEnabled) {
            updateCachedGeometry()
            capturePostRenderBaseline()
        }
        toast(if (settings.autoRescanEnabled) "Auto-Rescan ON (${settings.autoRescanStaticMs}ms)" else "Auto-Rescan OFF")
        onStateChanged()
    }

    fun toggleFreeze() {
        settings.freezeFrame = !settings.freezeFrame
        syncAutoRescanSettings()
        toast(if (settings.freezeFrame) "Freeze Frame ON" else "Freeze Frame OFF")
        onStateChanged()
    }

    fun onScreenResized() {
        window.clampToScreen()
        Overlay.update(ctx.getSystemService(android.view.WindowManager::class.java), window, window.params)
        window.clearContent()
        dismissAll()
        autoRescan.reset(clearDedup = true)
        joycon.reclampForScreenChange()
        window.post {
            updateCachedGeometry()
            refreshToolbar()
            refreshJoycon()
        }
    }

    fun destroy() {
        OwnUi.listener = null
        capturerProvider()?.frameObserver = null
        app.tts.stop()
        heliumSheet.destroy()
        autoRescan.close()
        recycleLastCrop()
        scope.cancel()
        dismissAll()
        toolbar.hide()
        joycon.hide()
        window.hide()
    }

    private fun closePopups() {
        popup.hide()
        candidates.hide()
        heliumSheet.hide()
        logDrawer.hide()
        updatePopupPause()
    }

    private fun dismissAll() {
        popup.hide()
        candidates.hide()
        heliumSheet.hide()
        logDrawer.hide()
        editor.hide()
        presets.hide()
        scrim.releaseAll()
        updatePopupPause()
    }

    private fun toast(m: String) = Toast.makeText(ctx, m, Toast.LENGTH_SHORT).show()

    // ------------------------------------------------------------------------------------- Auto-Rescan frame hook

    /** Invoked directly on ScreenCapturer's background HandlerThread — zero Bitmap allocation! */
    private fun onCaptureFrame(img: Image) {
        if (autoRescan.isPaused) return
        val inner = cachedInnerRect
        if (inner.width() < 8 || inner.height() < 8) return
        val (sw, sh) = cachedScreenSize
        if (sw <= 0 || sh <= 0) return

        val plane = img.planes[0]
        val roi = mapScreenRectToImage(inner, sw, sh, img.width, img.height)
        val decision = autoRescan.processFrame(
            rgbaBuffer = plane.buffer,
            rowStride = plane.rowStride,
            pixelStride = plane.pixelStride,
            imgW = img.width,
            imgH = img.height,
            roi = roi,
            timestampNs = System.nanoTime(),
            enforceAdaptiveThrottle = true,
        ) ?: return

        app.lastRescanTelemetry = autoRescan.telemetrySnapshot()
        window.post {
            if (popup.isShowing || candidates.isShowing || heliumSheet.isShowing || logDrawer.isShowing || autoRescan.isPaused) {
                return@post
            }
            toolbar.updateAutoRescan(settings.autoRescanEnabled, decision.state)
            if (decision.shouldTriggerOcr) {
                runOcr(fromAutoRescan = true)
            }
        }
    }

    private fun capturePostRenderBaseline() {
        val cap = capturerProvider() ?: return
        val inner = cachedInnerRect
        val (sw, sh) = cachedScreenSize
        if (inner.width() < 8 || inner.height() < 8 || sw <= 0 || sh <= 0) return
        cap.inspectLatestImage { img ->
            val plane = img.planes[0]
            val roi = mapScreenRectToImage(inner, sw, sh, img.width, img.height)
            autoRescan.updateBaseline(
                rgbaBuffer = plane.buffer,
                rowStride = plane.rowStride,
                pixelStride = plane.pixelStride,
                imgW = img.width,
                imgH = img.height,
                roi = roi,
                timestampNs = System.nanoTime(),
            )
            autoRescan.notifyOcrComplete(System.nanoTime())
            app.lastRescanTelemetry = autoRescan.telemetrySnapshot()
        }
    }

    private fun mapScreenRectToImage(screenRect: Rect, sw: Int, sh: Int, imgW: Int, imgH: Int): Rect {
        val sx = imgW.toFloat() / sw
        val sy = imgH.toFloat() / sh
        return Rect(
            (screenRect.left * sx).roundToInt().coerceIn(0, imgW),
            (screenRect.top * sy).roundToInt().coerceIn(0, imgH),
            (screenRect.right * sx).roundToInt().coerceIn(0, imgW),
            (screenRect.bottom * sy).roundToInt().coerceIn(0, imgH),
        )
    }

    // ------------------------------------------------------------------------------------------------- OCR

    fun runOcr(fromAutoRescan: Boolean = false, speakOnSuccess: Boolean = false) {
        if (ocrJob?.isActive == true) return
        if (fromAutoRescan && (settings.freezeFrame || !settings.autoRescanEnabled || popup.isShowing || candidates.isShowing || heliumSheet.isShowing || logDrawer.isShowing || autoRescan.isPaused)) return
        val capturer = capturerProvider() ?: run {
            if (!fromAutoRescan) toast("Screen capture is not running")
            return
        }
        if (settings.hidden) setHidden(false)
        ocrJob = scope.launch {
            autoRescan.setPauseReason(RescanPauseReason.OCR_RUNNING, true)
            dismissAll()
            if (!fromAutoRescan) window.clearContent()
            window.setCapturing(true)
            toolbar.setTemporarilyHidden(true)
            joycon.setTemporarilyHidden(true)
            val captureViewRect = Overlay.screenRect(window)
            val inset = window.borderInset
            val inner = Rect(
                captureViewRect.left + inset,
                captureViewRect.top + inset,
                captureViewRect.right - inset,
                captureViewRect.bottom - inset,
            )
            cachedInnerRect = inner
            cachedScreenSize = Overlay.screenSize(ctx)
            try {
                // let the transparent frame reach the compositor, then demand a frame presented after that
                delay(60)
                val notBefore = System.nanoTime()
                val full = capturer.capture(notBefore) ?: run {
                    if (!fromAutoRescan) toast("No screen frame available")
                    return@launch
                }
                window.setCapturing(false)
                toolbar.setTemporarilyHidden(false)
                joycon.setTemporarilyHidden(false)
                window.setBusy(true)

                val (sw, sh) = cachedScreenSize
                val sx = full.width.toFloat() / sw
                val sy = full.height.toFloat() / sh
                val crop = Rect(
                    (inner.left * sx).roundToInt(),
                    (inner.top * sy).roundToInt(),
                    (inner.right * sx).roundToInt(),
                    (inner.bottom * sy).roundToInt(),
                )
                if (!crop.intersect(0, 0, full.width, full.height) || crop.width() < 8 || crop.height() < 8) {
                    if (!fromAutoRescan) toast("Capture box is off-screen")
                    return@launch
                }
                val fullScreenshot = if (settings.captureFullScreenshot) {
                    ScreenshotCompressor.compress(full, settings.screenshotQuality).first
                } else null
                lastFullScreenshotBytes = fullScreenshot
                val bmp = Bitmap.createBitmap(full, crop.left, crop.top, crop.width(), crop.height())
                if (bmp !== full) full.recycle()

                val t0 = System.currentTimeMillis()
                val result = app.engine.recognize(bmp)

                if (result.text.isBlank()) {
                    bmp.recycle()
                    if (!fromAutoRescan) {
                        toast("No text found")
                        window.clearContent()
                    }
                    return@launch
                }

                // Auto-Rescan OCR text dedup (exact match or Levenshtein <= 1 on >= 8 chars)
                if (fromAutoRescan && autoRescan.shouldSkipDuplicateOcr(result.text)) {
                    bmp.recycle()
                    app.lastRescanTelemetry = autoRescan.telemetrySnapshot()
                    return@launch
                }
                autoRescan.recordCommittedOcrText(result.text)

                // Keep a compact copy of the crop for 1-tap Anki mining, Helium multimodal crop, and Session Log
                storeLastCrop(bmp)
                val nextOriginX = crop.left / sx
                val nextOriginY = crop.top / sy
                cropOriginX = nextOriginX
                cropOriginY = nextOriginY
                cropOrigin = nextOriginX.roundToInt() to nextOriginY.roundToInt()
                scale = sx to sy
                cropViewRect = captureViewRect
                cropDestRect = RectF(
                    nextOriginX - captureViewRect.left,
                    nextOriginY - captureViewRect.top,
                    crop.right / sx - captureViewRect.left,
                    crop.bottom / sy - captureViewRect.top,
                )
                ocr = result
                app.lastOcr = result
                app.recentLines.record(result.text)

                reparse()
                val ms = System.currentTimeMillis() - t0
                val comp = lastComprehension
                val cropCopy = lastCropBitmap
                withContext(Dispatchers.IO) {
                    app.userDb.addHistory(result.text, result.backend, ms, fullScreenshot, settings.screenshotRetentionDays)
                    if (comp != null) {
                        app.immersion.recordSessionLine(result.text, comp, cropCopy, result.backend, fullScreenshot)
                    }
                }
                toolbar.updateLogCount(app.immersion.sessionLines().size)

                // Trigger Auto-TTS on new OCR line (debounced, deduped, QUEUE_FLUSH interrupt)
                val ttsCfg = settings.toTtsConfig()
                if (speakOnSuccess) {
                    speakNow(result.text)
                } else if (ttsCfg.autoSpeakOnOcr) {
                    app.tts.onOcrTextChanged(result.text, ttsCfg)
                }
            } catch (e: Exception) {
                Log.e(TAG, "OCR failed", e)
                if (!fromAutoRescan) toast("OCR failed: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                window.setCapturing(false)
                toolbar.setTemporarilyHidden(false)
                joycon.setTemporarilyHidden(false)
                window.setBusy(false)
                // Re-capture post-render baseline AFTER underlines commit so AUTO_MIRROR never self-triggers!
                delay(70)
                capturePostRenderBaseline()
                autoRescan.setPauseReason(RescanPauseReason.OCR_RUNNING, false)
                toolbar.updateAutoRescan(settings.autoRescanEnabled, autoRescan.currentState)
            }
        }
    }

    private fun storeLastCrop(bmp: Bitmap) {
        val prev = lastCropBitmap
        lastCropBitmap = bmp
        if (prev != null && prev !== bmp && !prev.isRecycled) prev.recycle()
        lastCropJpeg = runCatching {
            ByteArrayOutputStream().use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 78, out)
                out.toByteArray()
            }
        }.getOrNull()
    }

    private fun recycleLastCrop() {
        lastCropBitmap?.let { if (!it.isRecycled) it.recycle() }
        lastCropBitmap = null
        lastCropJpeg = null
        lastFullScreenshotBytes = null
        cropDestRect = null
    }

    private suspend fun reparse() {
        val r = ocr ?: return
        // Parse the lines joined without breaks so words wrapped across lines (面白かっ|た) stay whole;
        // joinMap maps each joined offset back to its offset in r.text (which has '\n' between lines).
        val full = r.text
        val sb = StringBuilder(); val map = ArrayList<Int>(full.length + 1)
        full.forEachIndexed { i, ch -> if (ch != '\n') { sb.append(ch); map.add(i) } }
        map.add(full.length)
        joinMap = map.toIntArray()
        val p = app.parse(sb.toString())
        parsed = p; app.lastParse = p
        // precompute kanji / other entries / frequency for every word so a tap opens the card without SQLite work
        scope.launch { runCatching { CardCache.prefetch(p.words) } }
        p.error?.let { toast(it) }
        render()
    }

    private fun localBox(b: app.gaku.model.Box): RectF =
        CaptureWindow.toLocal(b, cropOriginX, cropOriginY, cropViewRect, scale.first, scale.second)

    private fun render() {
        val r = ocr ?: return
        val p = parsed ?: return
        val comp = app.immersion.analyzeSentence(p)
        lastComprehension = comp
        toolbar.updateComprehension(comp)

        val oneTargetLemma = comp.oneTargetWord?.let { it.lemma.ifEmpty { it.surface } }
        val words = p.words.map { w ->
            val m = joinMap
            val os = m.getOrElse(w.start) { w.start }
            val oe = if (w.end > w.start) m.getOrElse(w.end - 1) { w.end - 1 } + 1 else os
            val boxes = r.boxesFor(os, oe)
            val charBoxes = if (w.end > w.start && w.end - w.start == w.surface.length) {
                val perChar = ArrayList<RectF>(w.surface.length)
                var complete = true
                for (j in w.start until w.end) {
                    val off = m.getOrElse(j) { -1 }
                    val loc = if (off >= 0) r.charAt(off) else null
                    if (loc == null) {
                        complete = false
                        break
                    }
                    perChar.add(localBox(r.lines[loc.first].chars[loc.second].box))
                }
                if (complete) perChar else emptyList()
            } else {
                emptyList()
            }
            val locFirst = r.charAt(os)
            val vertical = locFirst?.let { r.lines[it.first].vertical } ?: false
            val lineIdx = locFirst?.first ?: 0
            val st = app.immersion.effectiveState(w)
            val is1T = comp.isOneTarget && oneTargetLemma != null && w.lemma.ifEmpty { w.surface } == oneTargetLemma

            val term = w.lemma.ifEmpty { w.surface }
            val rd = w.reading.ifEmpty { term }
            val wordWithPitch = if (w.pitchAccents.isEmpty()) {
                val queried = runCatching { app.dictionary.pitch(term, rd) }.getOrDefault(emptyList())
                if (queried.isNotEmpty()) w.copy(pitchAccents = queried) else w
            } else {
                w
            }

            OverlayWord(
                word = wordWithPitch,
                boxes = boxes.map { localBox(it) },
                vertical = vertical,
                immersionState = st,
                isOneTarget = is1T,
                charBoxes = charBoxes,
                lineIndex = lineIdx,
            )
        }
        val thr = settings.correctThreshold
        val chars = r.lines.flatMapIndexed { li, l ->
            l.chars.mapIndexed { ci, c -> OverlayChar(li, ci, localBox(c.box), c.prob < thr && c.candidates.size > 1, c.correctedBy != null) }
        }
        val recoloredBmp = if (settings.experimentalRasterPitchRecolor && lastCropBitmap != null && !lastCropBitmap!!.isRecycled) {
            RasterPitchRecolorEngine.generateOverlay(
                cropBitmap = lastCropBitmap!!,
                words = words,
                cropOriginX = cropOriginX,
                cropOriginY = cropOriginY,
                cropScaleX = scale.first,
                cropScaleY = scale.second,
                windowScreenLeft = cropViewRect.left,
                windowScreenTop = cropViewRect.top,
            )
        } else null

        window.setContent(words, chars, recoloredBmp, lastCropBitmap, cropDestRect)
        syncJoyconLines()
    }

    private fun sentenceFor(w: ParsedWord): String = contextFor(w)?.sentence.orEmpty().ifBlank { parsed?.text.orEmpty() }

    /** The sentence around [w] plus the word's UTF-16 span relative to that sentence. */
    private fun contextFor(w: ParsedWord): CardContext? {
        val t = parsed?.text ?: return null
        if (w.meta[CardCache.NESTED] != null) return null // looked up from inside the card, not from the sentence
        if (w.start < 0 || w.end > t.length || w.start > w.end) return null
        val enders = "。！？!?\n"
        var s = w.start; while (s > 0 && t[s - 1] !in enders) s--
        var e = w.end; while (e < t.length && t[e] !in enders) e++
        if (e < t.length && t[e] != '\n') e++
        val raw = t.substring(s, e)
        val lead = raw.length - raw.trimStart().length
        val sentence = raw.trim()
        val start = (w.start - s - lead).coerceIn(0, sentence.length)
        val end = (w.end - s - lead).coerceIn(start, sentence.length)
        return CardContext(sentence, start, end, w.surface, "overlay")
    }

    private fun screenRectOf(ow: OverlayWord): Rect {
        val win = Overlay.screenRect(window)
        val u = RectF(ow.boxes.first()); ow.boxes.drop(1).forEach { u.union(it) }
        return Rect(win.left + u.left.toInt(), win.top + u.top.toInt(), win.left + u.right.toInt(), win.top + u.bottom.toInt())
    }

    // ------------------------------------------------------------------------------------- OverlayToolbarCallbacks

    override fun onToggleAutoRescan() = toggleAutoRescan()

    override fun onToggleFreeze() = toggleFreeze()

    override fun onFocusOneTarget() {
        val target = lastComprehension?.oneTargetWord ?: return
        val ow = window.words.firstOrNull {
            it.word.lemma.ifEmpty { it.word.surface } == target.lemma.ifEmpty { target.surface } && it.boxes.isNotEmpty()
        } ?: return
        onWordTap(ow)
    }

    override fun onSpeakSentence() {
        if (isSpeaking) {
            app.tts.stop()
            return
        }
        val text = parsed?.text?.ifBlank { ocr?.text }?.trim().orEmpty()
        if (text.isNotEmpty()) {
            speakNow(text)
        } else {
            toast("Reading box…")
            runOcr(fromAutoRescan = false, speakOnSuccess = true)
        }
    }

    override fun onExplainSentence() {
        val text = ocr?.text?.trim().orEmpty()
        if (text.isEmpty()) {
            toast("Double-tap the box to read text first")
            return
        }
        popup.hide(); candidates.hide(); logDrawer.hide()
        heliumSheet.show(sentence = text, selectedWord = null, cropJpeg = lastFullScreenshotBytes ?: lastCropJpeg)
        updatePopupPause()
    }

    override fun onOpenSentenceLog() {
        popup.hide(); candidates.hide(); heliumSheet.hide()
        autoRescan.setPauseReason(RescanPauseReason.POPUP_OPEN, true)
        logDrawer.show(
            entries = app.immersion.sessionLines(),
            sessionAvgPct = app.immersion.sessionComprehensionPct(),
            oneTargetTotal = app.immersion.sessionOneTargetLinesCount(),
        )
        updatePopupPause()
    }

    override fun onMoveJoycon() {
        joycon.enterMoveMode()
    }

    private fun speakNow(text: String) {
        app.tts.speakAsync(text, settings.toTtsConfig())
    }

    // ------------------------------------------------------------------------------------- capture gestures

    override fun onDoubleTap() = runOcr(fromAutoRescan = false)

    override fun onWordTap(w: OverlayWord) {
        window.setActiveLine(w.lineIndex)
        syncJoyconLines()
        candidates.hide(); presets.hide(); heliumSheet.hide(); logDrawer.hide()
        // Record lookup count off UI thread so tap->visible latency remains <1ms
        scope.launch(Dispatchers.IO) { runCatching { app.immersion.recordLookup(w.word) } }
        val sent = sentenceFor(w.word)
        val wordWithSent = if (sent.isNotBlank() && w.word.meta["sentence"] == null) {
            w.word.copy(meta = w.word.meta + ("sentence" to sent))
        } else w.word
        popup.show(wordWithSent, screenRectOf(w), Overlay.screenRect(window))
    }

    override fun onCharLongPress(c: OverlayChar) {
        val r = ocr ?: return
        val ch = r.lines.getOrNull(c.line)?.chars?.getOrNull(c.index) ?: return
        popup.hide(); presets.hide(); heliumSheet.hide(); logDrawer.hide()
        val win = Overlay.screenRect(window)
        candidates.show(c.line, c.index, ch, Rect(win.left + c.box.left.toInt(), win.top + c.box.top.toInt(), win.left + c.box.right.toInt(), win.top + c.box.bottom.toInt()))
    }

    override fun onEmptyTap() { closePopups() }

    override fun onLongPressEmpty() {
        if (settings.showPresetBar) {
            presets.show(
                capture = Overlay.screenRect(window),
                direction = settings.textDirection.name,
                instantEnabled = settings.instantMode,
                autoRescanEnabled = settings.autoRescanEnabled,
                freezeEnabled = settings.freezeFrame,
            )
        }
    }

    override fun onDragStateChanged(dragging: Boolean) {
        autoRescan.setPauseReason(RescanPauseReason.DRAGGING, dragging)
        if (!dragging) {
            updateCachedGeometry()
            if (settings.autoRescanEnabled) capturePostRenderBaseline()
        }
        toolbar.updateAutoRescan(settings.autoRescanEnabled, autoRescan.currentState)
    }

    override fun onBoxMoved() {
        updateCachedGeometry()
        toolbar.updateAnchor(Overlay.screenRect(window))
    }

    override fun onBoxChanged(fromUser: Boolean) {
        dismissAll()
        ocr = null; parsed = null; lastComprehension = null
        toolbar.updateComprehension(null)
        app.tts.resetAutoSpeakDedup()
        if (!fromUser) return
        autoRescan.reset(clearDedup = true)
        updateCachedGeometry()
        toolbar.updateAnchor(Overlay.screenRect(window))
        if (settings.instantMode) window.postDelayed({ runOcr(fromAutoRescan = false) }, 120)
    }

    override fun onThreeFingerTap() = onStopRequested()

    // ------------------------------------------------------------------------------------- corrections

    private fun onCandidatePicked(line: Int, index: Int, text: String) {
        val r = ocr ?: return
        ocr = r.replaceChar(line, index, text, CandidateSource.USER)
        app.lastOcr = ocr
        scope.launch { reparse() }
    }

    override fun onEditText() {
        val r = ocr ?: return
        popup.hide(); candidates.hide()
        editor.show(r.text)
    }

    private fun onTextEdited(text: String) {
        var r = ocr ?: return
        val newLines = text.split('\n')
        val n = r.lines.size
        for (i in 0 until n) {
            val t = if (i == n - 1) newLines.drop(i).joinToString("") else newLines.getOrElse(i) { "" }
            r = r.replaceLineText(i, t)
        }
        ocr = r; app.lastOcr = r
        scope.launch { reparse() }
    }

    // ------------------------------------------------------------------------------------- word actions

    private fun updateWord(old: ParsedWord, updated: ParsedWord) {
        val p = parsed ?: return
        // every occurrence of the same lemma shares a status
        parsed = p.copy(words = p.words.map { if (it.lemma == old.lemma && it.reading == old.reading) it.copy(status = updated.status) else it })
        app.lastParse = parsed
        render()
    }

    override fun onMine(word: ParsedWord, action: MiningAction) {
        scope.launch {
            val r = app.review.mine(word, action, contextFor(word))
            val imState = when (action) {
                MiningAction.ADD -> ImmersionState.LEARNING
                MiningAction.NEVER_FORGET -> ImmersionState.KNOWN
                MiningAction.BLACKLIST -> ImmersionState.IGNORED
                MiningAction.RESET -> ImmersionState.UNKNOWN
            }
            withContext(Dispatchers.IO) {
                app.immersion.setState(word.lemma.ifEmpty { word.surface }, word.reading, imState)
            }
            val nw = word.copy(status = r.status)
            updateWord(word, nw)
            popup.refresh(nw, r.message)
            onStateChanged()
        }
    }

    override fun onGrade(word: ParsedWord, grade: Grade) {
        scope.launch {
            val r = app.review.grade(word, grade, contextFor(word))
            withContext(Dispatchers.IO) {
                app.immersion.setState(
                    word.lemma.ifEmpty { word.surface },
                    word.reading,
                    ImmersionState.fromWordStatus(r.status),
                )
            }
            val nw = word.copy(status = r.status)
            updateWord(word, nw)
            popup.refresh(nw, r.message)
            onStateChanged()
        }
    }

    override fun onCycleStatus(word: ParsedWord) {
        scope.launch {
            val meta = withContext(Dispatchers.IO) {
                val updated = app.immersion.cycleState(word)
                app.userDb.setStatus(word.lemma.ifEmpty { word.surface }, word.reading, updated.state.toWordStatus())
                updated
            }
            val nw = word.copy(status = meta.state.toWordStatus())
            updateWord(word, nw)
            popup.refresh(nw, "Status → ${meta.state.label}")
            onStateChanged()
        }
    }

    override fun onNudgeSpan(word: ParsedWord, deltaStart: Int) {
        val text = parsed?.text ?: return
        val nextStart = (word.start + deltaStart).coerceIn(0, (text.length - 1).coerceAtLeast(0))
        if (nextStart == word.start) {
            popup.message("At sentence boundary")
            return
        }
        scope.launch {
            val nudged = CardCache.lookupAt(text, nextStart)
            if (nudged == null) {
                popup.message("No dictionary match at offset $nextStart")
                return@launch
            }
            val adjusted = nudged.copy(meta = nudged.meta - CardCache.NESTED)
            popup.detail.bind(adjusted, (Overlay.screenSize(ctx).second * 0.34f).toInt())
            popup.message("Span nudged → 「${adjusted.surface}」")
        }
    }

    override fun onSpeak(word: ParsedWord, speakSentence: Boolean) {
        val sent = sentenceFor(word).ifBlank { parsed?.text.orEmpty().ifBlank { ocr?.text.orEmpty() } }
        val text = sent.ifBlank { word.reading.ifEmpty { word.lemma.ifEmpty { word.surface } } }
        speakNow(text)
    }

    override fun onExplainWord(word: ParsedWord) {
        val sent = sentenceFor(word).ifBlank { ocr?.text.orEmpty() }
        if (sent.isBlank()) {
            popup.message("No sentence context available")
            return
        }
        val focus = word.lemma.ifEmpty { word.surface }
        popup.hide()
        heliumSheet.show(sentence = sent, selectedWord = focus, cropJpeg = lastFullScreenshotBytes ?: lastCropJpeg)
        updatePopupPause()
    }

    /**
     * True 1-tap background AnkiDroid mining (zero 5s UI freeze!):
     * - Immediately flips word status to Learning + "In Anki ✓" in the UI
     * - Off-thread: synthesizes/fetches cached TTS audio + saves ROI crop + sends to AnkiDroid/AnkiConnect
     */
    override fun onAnki(word: ParsedWord) {
        val lemma = word.lemma.ifEmpty { word.surface }
        val sent = sentenceFor(word)
        val cropSnapshot = lastCropBitmap?.takeIf { !it.isRecycled }
        // Optimistic UI feedback: zero wait
        popup.message("Mining 「$lemma」 in background…")
        scope.launch {
            val resultMsg = withContext(Dispatchers.IO) {
                val ttsRes = runCatching {
                    app.tts.synthesizeForExport(
                        rawText = word.reading.ifEmpty { lemma },
                        config = settings.toTtsConfig(),
                    )
                }.getOrNull()
                val cropFile = cropSnapshot?.let { app.immersion.saveCropMediaFile(it, lemma) }
                val ankiRes = app.review.sendToAnki(word, sent)
                if (ankiRes.ok) {
                    app.immersion.markInAnki(lemma, word.reading)
                    app.userDb.setStatus(lemma, word.reading, WordStatus.LEARNING)
                }
                buildString {
                    append(ankiRes.message)
                    if (ankiRes.ok) {
                        val extras = buildList {
                            if (ttsRes?.cachedAudioFile != null) add("audio")
                            if (cropFile != null) add("crop")
                        }
                        if (extras.isNotEmpty()) append(" (+").append(extras.joinToString("/")).append(')')
                    }
                }
            }
            val meta = app.immersion.getMeta(lemma, word.reading, word.status)
            val nw = word.copy(status = meta.state.toWordStatus())
            updateWord(word, nw)
            popup.refresh(nw, resultMsg)
            onStateChanged()
        }
    }

    override fun onCopy(word: ParsedWord) {
        val cm = ctx.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("Gaku", word.lemma.ifEmpty { word.surface }))
        popup.message("Copied 「${word.lemma}」")
    }

    override fun onClose() = popup.hide()

    companion object { private const val TAG = "ReaderController" }
}
