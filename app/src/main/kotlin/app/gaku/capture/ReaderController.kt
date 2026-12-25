package app.gaku.capture

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import android.media.Image
import android.os.Build
import android.util.Log
import android.view.View
import android.view.ViewTreeObserver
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
import app.gaku.overlay.resolveWordSpeakText
import app.gaku.ui.LookupActivity
import app.gaku.ui.OwnUi
import io.gaku.tts.TtsStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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

    /**
     * Thread-safe reference-counted owner for [Bitmap] crops shared across the CaptureWindow UI background,
     * Dispatchers.Default pitch recoloring, and Dispatchers.IO history/thumbnail/Anki tasks.
     * Ensures a bitmap is recycled only once every active reader has released it.
     */
    private class RefBitmap(val bitmap: Bitmap) {
        private var refs = 1

        fun retain(): Bitmap? = synchronized(this) {
            if (refs <= 0 || bitmap.isRecycled) null
            else {
                refs++
                bitmap
            }
        }

        fun release() {
            val shouldRecycle = synchronized(this) {
                if (refs <= 0) false
                else {
                    refs--
                    refs == 0
                }
            }
            if (shouldRecycle && !bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    private val app = GakuApp.instance
    private val settings = app.settings
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val window = CaptureWindow(ctx, settings, this)

    /** Absorbs taps outside popups (closing them) and forwards gestures to Joycon (first) or CaptureWindow. */
    private val scrim: Scrim = Scrim(
        context = ctx,
        capture = { window },
        onOutsideTap = { closePopups() },
        joycon = { joyconView() },
    )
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
    private val joycon: JoyconBubble = JoyconBubble(ctx, settings, object : JoyconBubbleCallbacks {
        override fun onStepLine(delta: Int) {
            window.stepActiveLine(delta)
            syncJoyconLines()
            scheduleJoyconStepBaselineRefresh()
        }

        override fun onStepWord(delta: Int) {
            window.stepActiveWord(delta)
            scheduleJoyconStepBaselineRefresh()
        }

        override fun onLookupFocusedWord() {
            val focused = window.getFocusedWord() ?: return
            if (popup.isShowing && isSamePopupWord(popup.word, focused.word)) {
                closePopups()
                return
            }
            onWordTap(focused)
        }

        override fun onInteractionChanged(active: Boolean) {
            if (active) {
                joyconResumeJob?.cancel()
                joyconStepBaselineJob?.cancel()
                autoRescan.setPauseReason(RescanPauseReason.JOYCON_ACTIVE, true)
                toolbar.updateAutoRescan(settings.autoRescanEnabled, autoRescan.currentState)
            } else {
                joyconResumeJob?.cancel()
                joyconResumeJob = scope.launch {
                    if (needsVisualBaseline() && !hasOpenPopup() && popupCloseResumeJob?.isActive != true) {
                        delay(45L)
                        if (!joycon.isInteracting && !hasOpenPopup() && popupCloseResumeJob?.isActive != true && ocrJob?.isActive != true && needsVisualBaseline()) {
                            capturePostRenderBaselineAwait()
                        }
                    }
                    if (!joycon.isInteracting) {
                        autoRescan.setPauseReason(RescanPauseReason.JOYCON_ACTIVE, false)
                        toolbar.updateAutoRescan(settings.autoRescanEnabled, autoRescan.currentState)
                    }
                }
            }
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
    private val pitchChangeDetector = MaskedPitchChangeDetector()

    private var ocrJob: Job? = null
    private var enrichJob: Job? = null
    private var joyconResumeJob: Job? = null
    private var joyconStepBaselineJob: Job? = null
    private var popupCloseResumeJob: Job? = null
    private var lastPopupOpenState = false
    private var scanGeneration = 0L

    private var ocr: OcrResult? = null
    private var parsed: ParsedText? = null
    private var lastComprehension: ComprehensionSnapshot? = null
    @Volatile private var hasActiveRasterRecolor = false

    private val cropLock = Any()
    @Volatile private var currentCropRef: RefBitmap? = null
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
    private var cropImageRect = Rect()
    private var cropViewRect = Rect()
    private var cropDestRect: RectF? = null
    private var joinMap = IntArray(0)

    val isHidden get() = settings.hidden

    private fun joyconView(): View = joycon.view

    private fun hasOpenPopup(): Boolean =
        popup.isShowing || candidates.isShowing || heliumSheet.isShowing || logDrawer.isShowing

    private fun needsVisualBaseline(): Boolean =
        settings.autoRescanEnabled || (settings.experimentalRasterPitchRecolor && hasActiveRasterRecolor)

    private fun clearRasterRecolorOverlay() {
        pitchChangeDetector.disarm()
        hasActiveRasterRecolor = false
        window.clearRasterRecolor()
    }

    private fun scheduleJoyconStepBaselineRefresh() {
        if (!needsVisualBaseline()) return
        val holdTemporarily = !joycon.isInteracting
        if (holdTemporarily) {
            joyconResumeJob?.cancel()
            autoRescan.setPauseReason(RescanPauseReason.JOYCON_ACTIVE, true)
            toolbar.updateAutoRescan(settings.autoRescanEnabled, autoRescan.currentState)
        }
        joyconStepBaselineJob?.cancel()
        joyconStepBaselineJob = scope.launch {
            delay(45L)
            if (!hasOpenPopup() && popupCloseResumeJob?.isActive != true && ocrJob?.isActive != true && needsVisualBaseline()) {
                capturePostRenderBaselineAwait()
            }
            if (holdTemporarily && !joycon.isInteracting) {
                autoRescan.setPauseReason(RescanPauseReason.JOYCON_ACTIVE, false)
                toolbar.updateAutoRescan(settings.autoRescanEnabled, autoRescan.currentState)
            }
        }
    }

    fun show() {
        OwnUi.listener = { own: Boolean ->
            autoRescan.setPauseReason(RescanPauseReason.OWN_UI, own)
            if (own) {
                scanGeneration++
                enrichJob?.cancel()
                dismissAll()
                toolbar.hide()
                joycon.hide()
                pitchChangeDetector.disarm()
                hasActiveRasterRecolor = false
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
        val open = hasOpenPopup()
        if (open) {
            popupCloseResumeJob?.cancel()
            lastPopupOpenState = true
            autoRescan.setPauseReason(RescanPauseReason.POPUP_OPEN, true)
            toolbar.updateAutoRescan(settings.autoRescanEnabled, autoRescan.currentState)
            return
        }

        val wasOpen = lastPopupOpenState
        lastPopupOpenState = false
        if (wasOpen) {
            // Keep POPUP_OPEN held while the popup surface tears down from SurfaceFlinger, then
            // capture a fresh baseline (absorbing any active-line furigana changes) before resuming.
            autoRescan.setPauseReason(RescanPauseReason.POPUP_OPEN, true)
            toolbar.updateAutoRescan(settings.autoRescanEnabled, autoRescan.currentState)
            popupCloseResumeJob?.cancel()
            popupCloseResumeJob = scope.launch {
                delay(60L)
                if (!hasOpenPopup()) {
                    if (ocrJob?.isActive != true && needsVisualBaseline()) {
                        capturePostRenderBaselineAwait()
                    }
                    autoRescan.setPauseReason(RescanPauseReason.POPUP_OPEN, false)
                    toolbar.updateAutoRescan(settings.autoRescanEnabled, autoRescan.currentState)
                }
            }
        } else if (popupCloseResumeJob?.isActive != true) {
            autoRescan.setPauseReason(RescanPauseReason.POPUP_OPEN, false)
            toolbar.updateAutoRescan(settings.autoRescanEnabled, autoRescan.currentState)
        }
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
        if (needsVisualBaseline()) {
            updateCachedGeometry()
            capturePostRenderBaseline()
        }
        toast(if (settings.autoRescanEnabled) "Auto-Rescan ON (${settings.autoRescanStaticMs}ms)" else "Auto-Rescan OFF")
        onStateChanged()
    }

    fun toggleFreeze() {
        settings.freezeFrame = !settings.freezeFrame
        syncAutoRescanSettings()
        if (!settings.freezeFrame && hasActiveRasterRecolor && pitchChangeDetector.isArmed && !pitchChangeDetector.hasBaseline) {
            capturePostRenderBaseline()
        }
        toast(if (settings.freezeFrame) "Freeze Frame ON" else "Freeze Frame OFF")
        onStateChanged()
    }

    fun onScreenResized() {
        scanGeneration++
        enrichJob?.cancel()
        window.clampToScreen()
        Overlay.update(ctx.getSystemService(android.view.WindowManager::class.java), window, window.params)
        pitchChangeDetector.disarm()
        hasActiveRasterRecolor = false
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
        scope.cancel()
        dismissAll()
        toolbar.hide()
        joycon.hide()
        pitchChangeDetector.disarm()
        hasActiveRasterRecolor = false
        window.clearContent()
        window.hide()
        recycleLastCrop()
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
        val nonDisabledPaused = autoRescan.hasActiveNonDisabledPauseReasons()
        val checkPitchMask = settings.experimentalRasterPitchRecolor &&
            hasActiveRasterRecolor &&
            pitchChangeDetector.isArmed &&
            pitchChangeDetector.hasBaseline &&
            !nonDisabledPaused
        val runAutoRescan = !autoRescan.isPaused

        if (!checkPitchMask && !runAutoRescan) return

        val plane = img.planes[0]
        val nowNs = System.nanoTime()

        // 1. Dedicated double-buffered masked pixel detector: monitors ONLY pixels affected by
        //    rasterRecolorBitmap (ignoring unrelated background animation/blinking orbs elsewhere
        //    in the crop) and clears stale pitch colours immediately regardless of autoRescanStaticMs
        //    or whether Auto-Rescan is enabled.
        if (checkPitchMask) {
            val maskedChanged = pitchChangeDetector.checkFrame(
                rgbaBuffer = plane.buffer,
                rowStride = plane.rowStride,
                pixelStride = plane.pixelStride,
                imgW = img.width,
                imgH = img.height,
                timestampNs = nowNs,
                enforceThrottle = true,
            )
            if (maskedChanged) {
                window.post {
                    if (autoRescan.hasActiveNonDisabledPauseReasons() || joycon.isInteracting || hasOpenPopup()) {
                        if (settings.experimentalRasterPitchRecolor && hasActiveRasterRecolor && window.hasRasterRecolor) {
                            pitchChangeDetector.rearmPendingBaseline()
                        }
                        return@post
                    }
                    if (settings.experimentalRasterPitchRecolor && window.hasRasterRecolor) {
                        clearRasterRecolorOverlay()
                    }
                }
            }
        }

        if (!runAutoRescan) return

        // 2. General crop-wide Auto-Rescan (waits for staticMs settle before triggering OCR)
        val inner = cachedInnerRect
        if (inner.width() < 8 || inner.height() < 8) return
        val (sw, sh) = cachedScreenSize
        if (sw <= 0 || sh <= 0) return

        val roi = mapScreenRectToImage(inner, sw, sh, img.width, img.height)
        val decision = autoRescan.processFrame(
            rgbaBuffer = plane.buffer,
            rowStride = plane.rowStride,
            pixelStride = plane.pixelStride,
            imgW = img.width,
            imgH = img.height,
            roi = roi,
            timestampNs = nowNs,
            enforceAdaptiveThrottle = true,
        ) ?: return

        app.lastRescanTelemetry = autoRescan.telemetrySnapshot()
        window.post {
            if (hasOpenPopup() || autoRescan.isPaused || joycon.isInteracting) {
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
            val ts = System.nanoTime()
            autoRescan.updateBaseline(
                rgbaBuffer = plane.buffer,
                rowStride = plane.rowStride,
                pixelStride = plane.pixelStride,
                imgW = img.width,
                imgH = img.height,
                roi = roi,
                timestampNs = ts,
            )
            if (hasActiveRasterRecolor && pitchChangeDetector.isArmed) {
                pitchChangeDetector.captureBaseline(
                    rgbaBuffer = plane.buffer,
                    rowStride = plane.rowStride,
                    pixelStride = plane.pixelStride,
                    imgW = img.width,
                    imgH = img.height,
                )
            }
            autoRescan.notifyOcrComplete(ts)
            app.lastRescanTelemetry = autoRescan.telemetrySnapshot()
        }
    }

    /**
     * Updates the post-render visual baseline on ScreenCapturer's handler thread and waits for it
     * to finish (bounded by [timeoutMs]) so callers never unpause Auto-Rescan ahead of the baseline update.
     */
    private suspend fun capturePostRenderBaselineAwait(timeoutMs: Long = 80L) {
        val cap = capturerProvider() ?: return
        val inner = cachedInnerRect
        val (sw, sh) = cachedScreenSize
        if (inner.width() < 8 || inner.height() < 8 || sw <= 0 || sh <= 0) return
        val done = CompletableDeferred<Unit>()
        cap.inspectLatestImage { img ->
            try {
                val plane = img.planes[0]
                val roi = mapScreenRectToImage(inner, sw, sh, img.width, img.height)
                val ts = System.nanoTime()
                autoRescan.updateBaseline(
                    rgbaBuffer = plane.buffer,
                    rowStride = plane.rowStride,
                    pixelStride = plane.pixelStride,
                    imgW = img.width,
                    imgH = img.height,
                    roi = roi,
                    timestampNs = ts,
                )
                if (hasActiveRasterRecolor && pitchChangeDetector.isArmed) {
                    pitchChangeDetector.captureBaseline(
                        rgbaBuffer = plane.buffer,
                        rowStride = plane.rowStride,
                        pixelStride = plane.pixelStride,
                        imgW = img.width,
                        imgH = img.height,
                    )
                }
                autoRescan.notifyOcrComplete(ts)
                app.lastRescanTelemetry = autoRescan.telemetrySnapshot()
            } finally {
                done.complete(Unit)
            }
        }
        withTimeoutOrNull(timeoutMs) { done.await() }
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

    /**
     * Synchronizes with the clean `capturing = true` frame before requesting a frame from MediaProjection:
     * records `cleanDrawNs` when [CaptureWindow] draws cleanly (before SurfaceFlinger presents the frame)
     * so static screens never miss the clean frame and stall waiting for a timeout.
     */
    private suspend fun waitForCleanCapturingFrame(hideToolbar: Boolean, hideJoycon: Boolean): Long {
        val fallbackNs = System.nanoTime()
        val drawDeferred = CompletableDeferred<Long>()
        val commitDeferred = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && window.isAttachedToWindow) {
            CompletableDeferred<Unit>()
        } else null

        var drawListener: ViewTreeObserver.OnDrawListener? = null
        var drawVto: ViewTreeObserver? = null
        var commitCallback: Runnable? = null

        if (window.isAttachedToWindow) {
            val vto = window.viewTreeObserver
            drawVto = vto
            val listener = object : ViewTreeObserver.OnDrawListener {
                private var fired = false
                override fun onDraw() {
                    if (fired) return
                    fired = true
                    drawDeferred.complete(System.nanoTime())
                    // Android forbids removeOnDrawListener synchronously inside onDraw()
                    window.post {
                        val target = if (vto.isAlive) vto else window.viewTreeObserver
                        if (target.isAlive) runCatching { target.removeOnDrawListener(this) }
                    }
                }
            }
            drawListener = listener
            vto.addOnDrawListener(listener)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && commitDeferred != null) {
                val cb = Runnable { commitDeferred.complete(Unit) }
                commitCallback = cb
                vto.registerFrameCommitCallback(cb)
            }
        } else {
            window.postOnAnimation { drawDeferred.complete(System.nanoTime()) }
        }

        window.setCapturing(true)
        if (hideToolbar) toolbar.setTemporarilyHidden(true)
        if (hideJoycon) joycon.setTemporarilyHidden(true)

        val cleanDrawNs = try {
            withTimeoutOrNull(35L) { drawDeferred.await() } ?: fallbackNs
        } finally {
            drawListener?.let { listener ->
                window.post {
                    val target = drawVto?.takeIf { it.isAlive } ?: window.viewTreeObserver
                    if (target.isAlive) runCatching { target.removeOnDrawListener(listener) }
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && commitDeferred != null) {
            try {
                withTimeoutOrNull(25L) { commitDeferred.await() }
            } finally {
                commitCallback?.let { cb ->
                    val target = drawVto?.takeIf { it.isAlive } ?: window.viewTreeObserver
                    if (target.isAlive) runCatching { target.unregisterFrameCommitCallback(cb) }
                }
            }
            delay(12L)
        } else {
            delay(16L)
        }

        return cleanDrawNs
    }

    fun runOcr(fromAutoRescan: Boolean = false, speakOnSuccess: Boolean = false) {
        if (ocrJob?.isActive == true) return
        if (fromAutoRescan && (settings.freezeFrame || !settings.autoRescanEnabled || hasOpenPopup() || joycon.isInteracting || autoRescan.isPaused)) return
        val capturer = capturerProvider() ?: run {
            if (!fromAutoRescan) toast("Screen capture is not running")
            return
        }
        if (settings.hidden) setHidden(false)
        ocrJob = scope.launch {
            autoRescan.setPauseReason(RescanPauseReason.OCR_RUNNING, true)
            popupCloseResumeJob?.cancel()
            joyconStepBaselineJob?.cancel()
            dismissAll()
            popupCloseResumeJob?.cancel()
            autoRescan.setPauseReason(RescanPauseReason.POPUP_OPEN, false)

            if (!fromAutoRescan) {
                pitchChangeDetector.disarm()
                hasActiveRasterRecolor = false
                window.clearContent()
            }
            val captureViewRect = Overlay.screenRect(window)
            val inset = window.borderInset
            val inner = Rect(
                captureViewRect.left + inset,
                captureViewRect.top + inset,
                captureViewRect.right - inset,
                captureViewRect.bottom - inset,
            )
            cachedInnerRect = inner
            val screenSize = Overlay.screenSize(ctx)
            cachedScreenSize = screenSize
            val (sw, sh) = screenSize
            if (sw <= 0 || sh <= 0 || inner.width() < 8 || inner.height() < 8) {
                if (!fromAutoRescan) toast("Capture box is off-screen")
                autoRescan.setPauseReason(RescanPauseReason.OCR_RUNNING, false)
                toolbar.updateAutoRescan(settings.autoRescanEnabled, autoRescan.currentState)
                return@launch
            }

            // Only hide floating chrome if full-screen capture is enabled OR the chrome overlaps the ROI box
            val toolbarRect = if (toolbar.isShowing) Overlay.screenRect(toolbar.scroll) else Rect()
            val joyconRect = joycon.screenRect()
            val hideToolbar = settings.captureFullScreenshot || (!toolbarRect.isEmpty && Rect.intersects(toolbarRect, inner))
            val hideJoycon = settings.captureFullScreenshot || (!joyconRect.isEmpty && Rect.intersects(joyconRect, inner))

            var renderedNewContent = false
            var fullScreenshotDeferred: Deferred<ByteArray?>? = null
            var unownedCropBitmap: Bitmap? = null
            var prevCropRef: RefBitmap? = null
            try {
                val cleanDrawNs = waitForCleanCapturingFrame(hideToolbar = hideToolbar, hideJoycon = hideJoycon)
                val captured = capturer.captureRoi(
                    notBeforeNs = cleanDrawNs,
                    screenW = sw,
                    screenH = sh,
                    innerScreenRect = inner,
                    includeFullBitmap = settings.captureFullScreenshot,
                    timeoutMs = 140L,
                ) ?: run {
                    if (!fromAutoRescan) toast("No screen frame available")
                    return@launch
                }
                window.setCapturing(false)
                if (hideToolbar) toolbar.setTemporarilyHidden(false)
                if (hideJoycon) joycon.setTemporarilyHidden(false)
                window.setBusy(true)

                val sx = captured.fullWidth.toFloat() / sw
                val sy = captured.fullHeight.toFloat() / sh
                val crop = captured.cropRect
                val bmp = captured.crop
                unownedCropBitmap = bmp

                // Compress optional full-screen screenshot off the critical path in parallel with OCR
                val fullBmp = captured.fullBitmap
                fullScreenshotDeferred = fullBmp?.let { fb ->
                    scope.async(Dispatchers.Default, start = CoroutineStart.ATOMIC) {
                        try {
                            ensureActive()
                            ScreenshotCompressor.compress(fb, settings.screenshotQuality).first
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "Full screenshot compression failed", e)
                            null
                        } finally {
                            if (!fb.isRecycled) fb.recycle()
                        }
                    }
                }

                val t0 = System.currentTimeMillis()
                val result = app.engine.recognize(bmp)

                if (result.text.isBlank()) {
                    fullScreenshotDeferred?.cancel()
                    if (!fromAutoRescan) {
                        toast("No text found")
                        pitchChangeDetector.disarm()
                        hasActiveRasterRecolor = false
                        window.clearContent()
                    }
                    return@launch
                }

                // Auto-Rescan OCR text dedup (exact match or Levenshtein <= 1 on >= 8 chars)
                if (fromAutoRescan && autoRescan.shouldSkipDuplicateOcr(result.text)) {
                    fullScreenshotDeferred?.cancel()
                    app.lastRescanTelemetry = autoRescan.telemetrySnapshot()
                    return@launch
                }
                autoRescan.recordCommittedOcrText(result.text)

                // Hand crop ownership to a ref-counted holder; defer recycling prev crop until after setContent()
                val nextCropRef = RefBitmap(bmp)
                unownedCropBitmap = null
                prevCropRef = swapCurrentCrop(nextCropRef)

                val nextOriginX = crop.left / sx
                val nextOriginY = crop.top / sy
                cropOriginX = nextOriginX
                cropOriginY = nextOriginY
                cropOrigin = nextOriginX.roundToInt() to nextOriginY.roundToInt()
                scale = sx to sy
                cropImageRect = Rect(crop)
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

                val gen = reparse()
                renderedNewContent = true

                // Safe to release previous crop now that window.setContent() replaced window.backgroundBitmap
                if (prevCropRef != null && window.backgroundBitmap !== prevCropRef.bitmap) {
                    prevCropRef.release()
                    prevCropRef = null
                }

                // Stop busy pulse immediately after the overlay renders — never wait on history/compression IO
                window.setBusy(false)

                val ms = System.currentTimeMillis() - t0
                val comp = lastComprehension
                val screenshotTask = fullScreenshotDeferred
                fullScreenshotDeferred = null

                // Trigger Auto-TTS on new OCR line (debounced, deduped, QUEUE_FLUSH interrupt)
                val ttsCfg = settings.toTtsConfig()
                if (speakOnSuccess) {
                    speakNow(result.text)
                } else if (ttsCfg.autoSpeakOnOcr) {
                    app.tts.onOcrTextChanged(result.text, ttsCfg)
                }

                // Persist history, session log, full screenshot, and crop JPEG asynchronously off the critical path
                val retainedCrop = nextCropRef.retain()
                scope.launch(Dispatchers.IO, start = CoroutineStart.ATOMIC) {
                    try {
                        val fullScreenshot = runCatching { screenshotTask?.await() }.getOrNull()
                        if (gen == scanGeneration) {
                            lastFullScreenshotBytes = fullScreenshot
                        }
                        if (retainedCrop != null && !retainedCrop.isRecycled) {
                            val jpeg = encodeCropJpeg(retainedCrop)
                            if (gen == scanGeneration) {
                                lastCropJpeg = jpeg
                            }
                        }
                        runCatching {
                            app.userDb.addHistory(
                                result.text,
                                result.backend,
                                ms,
                                fullScreenshot,
                                settings.screenshotRetentionDays,
                            )
                        }
                        if (comp != null) {
                            runCatching {
                                app.immersion.recordSessionLine(
                                    result.text,
                                    comp,
                                    retainedCrop?.takeIf { !it.isRecycled },
                                    result.backend,
                                    fullScreenshot,
                                )
                            }
                            val logSize = app.immersion.sessionLines().size
                            withContext(Dispatchers.Main.immediate) {
                                toolbar.updateLogCount(logSize)
                            }
                        }
                    } finally {
                        if (retainedCrop != null) nextCropRef.release()
                    }
                }
            } catch (e: Exception) {
                fullScreenshotDeferred?.cancel()
                Log.e(TAG, "OCR failed", e)
                if (!fromAutoRescan) toast("OCR failed: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                unownedCropBitmap?.let { if (!it.isRecycled) it.recycle() }
                if (prevCropRef != null && window.backgroundBitmap !== prevCropRef.bitmap) {
                    prevCropRef.release()
                }
                window.setCapturing(false)
                if (hideToolbar) toolbar.setTemporarilyHidden(false)
                if (hideJoycon) joycon.setTemporarilyHidden(false)
                window.setBusy(false)
                // Re-capture post-render baseline AFTER underlines/pitch colours commit so AUTO_MIRROR never
                // self-triggers and immediate pitch-colour clearing has a fresh baseline even when Auto-Rescan is off.
                if (settings.autoRescanEnabled || settings.experimentalRasterPitchRecolor) {
                    if (renderedNewContent) delay(70L) else if (hideToolbar || hideJoycon) delay(30L)
                    capturePostRenderBaselineAwait()
                }
                autoRescan.setPauseReason(RescanPauseReason.OCR_RUNNING, false)
                toolbar.updateAutoRescan(settings.autoRescanEnabled, autoRescan.currentState)
            }
        }
    }

    private fun swapCurrentCrop(next: RefBitmap): RefBitmap? = synchronized(cropLock) {
        val prev = currentCropRef
        currentCropRef = next
        lastCropJpeg = null
        prev
    }

    private fun encodeCropJpeg(bmp: Bitmap): ByteArray? = runCatching {
        if (bmp.isRecycled) return@runCatching null
        ByteArrayOutputStream().use { out ->
            bmp.compress(Bitmap.CompressFormat.JPEG, 78, out)
            out.toByteArray()
        }
    }.getOrNull()

    private fun resolveExplainCropJpeg(): ByteArray? {
        lastFullScreenshotBytes?.let { return it }
        lastCropJpeg?.let { return it }
        val ref = synchronized(cropLock) { currentCropRef } ?: return null
        val bmp = ref.retain() ?: return null
        return try {
            encodeCropJpeg(bmp)?.also { lastCropJpeg = it }
        } finally {
            ref.release()
        }
    }

    private fun recycleLastCrop() {
        val prev = synchronized(cropLock) {
            val old = currentCropRef
            currentCropRef = null
            lastCropJpeg = null
            lastFullScreenshotBytes = null
            old
        }
        prev?.release()
        cropDestRect = null
    }

    private suspend fun reparse(): Long {
        val r = ocr ?: return scanGeneration
        val gen = ++scanGeneration
        // Parse the lines joined without breaks so words wrapped across lines (面白かっ|た) stay whole;
        // joinMap maps each joined offset back to its offset in r.text (which has '\n' between lines).
        val full = r.text
        val sb = StringBuilder(full.length)
        val map = ArrayList<Int>(full.length + 1)
        full.forEachIndexed { i, ch -> if (ch != '\n') { sb.append(ch); map.add(i) } }
        map.add(full.length)
        joinMap = map.toIntArray()

        // Fast path: Sudachi + JMdict first so the overlay renders immediately without waiting for imported dicts
        val p = app.parse(sb.toString(), enrichImported = false)
        if (gen != scanGeneration) return gen
        parsed = p
        app.lastParse = p
        p.error?.let { toast(it) }
        render()

        // Enrich imported Yomitan/StarDict definitions and prefetch CardCache off the critical path
        enrichJob?.cancel()
        enrichJob = scope.launch(Dispatchers.IO) {
            val enriched = app.enrichImported(p)
            runCatching { CardCache.prefetch(enriched.words) }
            if (enriched !== p && enriched.words != p.words) {
                withContext(Dispatchers.Main.immediate) {
                    applyEnrichedDefinitions(gen, enriched)
                }
            }
        }
        return gen
    }

    private fun applyEnrichedDefinitions(gen: Long, enriched: ParsedText) {
        if (gen != scanGeneration) return
        val currentParsed = parsed ?: return
        if (currentParsed.text != enriched.text || currentParsed.words.size != enriched.words.size) return

        var anyChanged = false
        val mergedParsedWords = currentParsed.words.mapIndexed { idx, cur ->
            val enr = enriched.words[idx]
            if (cur.definitions.isEmpty() && enr.definitions.isNotEmpty() && cur.start == enr.start && cur.end == enr.end) {
                anyChanged = true
                cur.copy(definitions = enr.definitions)
            } else {
                cur
            }
        }
        if (!anyChanged) return

        val updatedParsed = currentParsed.copy(words = mergedParsedWords)
        parsed = updatedParsed
        app.lastParse = updatedParsed

        val currentOverlayWords = window.words
        if (currentOverlayWords.size == mergedParsedWords.size) {
            val updatedOverlayWords = currentOverlayWords.mapIndexed { idx, ow ->
                val pw = mergedParsedWords[idx]
                if (ow.word.definitions != pw.definitions && ow.word.start == pw.start && ow.word.end == pw.end) {
                    OverlayWord(
                        word = ow.word.copy(definitions = pw.definitions),
                        boxes = ow.boxes,
                        vertical = ow.vertical,
                        immersionState = ow.immersionState,
                        isOneTarget = ow.isOneTarget,
                        charBoxes = ow.charBoxes,
                        lineIndex = ow.lineIndex,
                    )
                } else {
                    ow
                }
            }
            window.updateWordsInPlace(updatedOverlayWords)
        }

        if (popup.isShowing) {
            val shown = popup.word
            if (shown != null && shown.definitions.isEmpty()) {
                val enrichedMatch = mergedParsedWords.firstOrNull { isSamePopupWord(shown, it) && it.definitions.isNotEmpty() }
                if (enrichedMatch != null) {
                    popup.refresh(shown.copy(definitions = enrichedMatch.definitions), null)
                }
            }
        }
    }

    private data class RenderPayload(
        val comprehension: ComprehensionSnapshot,
        val words: List<OverlayWord>,
        val chars: List<OverlayChar>,
        val recoloredBmp: Bitmap?,
        val pitchMask: MaskedPitchChangeDetector.PixelMask?,
    )

    private suspend fun render() {
        val r = ocr ?: return
        val p = parsed ?: return
        val localJoinMap = joinMap
        val localOriginX = cropOriginX
        val localOriginY = cropOriginY
        val localScaleX = scale.first
        val localScaleY = scale.second
        val localViewRect = Rect(cropViewRect)
        val localImageRect = Rect(cropImageRect)
        val localDestRect = cropDestRect?.let { RectF(it) }
        val thr = settings.correctThreshold
        val wantRecolor = settings.experimentalRasterPitchRecolor
        val cropRef = synchronized(cropLock) { currentCropRef }
        val retainedCrop = cropRef?.retain()

        val payload = try {
            withContext(Dispatchers.Default) {
                val comp = app.immersion.analyzeSentence(p)
                val oneTargetLemma = comp.oneTargetWord?.let { it.lemma.ifEmpty { it.surface } }
                val words = p.words.map { w ->
                    val os = localJoinMap.getOrElse(w.start) { w.start }
                    val oe = if (w.end > w.start) localJoinMap.getOrElse(w.end - 1) { w.end - 1 } + 1 else os
                    val boxes = r.boxesFor(os, oe)
                    val charBoxes = if (w.end > w.start && w.end - w.start == w.surface.length) {
                        val perChar = ArrayList<RectF>(w.surface.length)
                        var complete = true
                        for (j in w.start until w.end) {
                            val off = localJoinMap.getOrElse(j) { -1 }
                            val loc = if (off >= 0) r.charAt(off) else null
                            if (loc == null) {
                                complete = false
                                break
                            }
                            perChar.add(
                                CaptureWindow.toLocal(
                                    r.lines[loc.first].chars[loc.second].box,
                                    localOriginX,
                                    localOriginY,
                                    localViewRect,
                                    localScaleX,
                                    localScaleY,
                                ),
                            )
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

                    val wordWithPitch = if (w.pitchAccents.isEmpty()) {
                        val term = w.lemma.ifEmpty { w.surface }
                        val rd = w.reading.ifEmpty { term }
                        val queried = runCatching { app.dictionary.pitch(term, rd) }.getOrDefault(emptyList())
                        if (queried.isNotEmpty()) w.copy(pitchAccents = queried) else w
                    } else {
                        w
                    }

                    OverlayWord(
                        word = wordWithPitch,
                        boxes = boxes.map {
                            CaptureWindow.toLocal(
                                it,
                                localOriginX,
                                localOriginY,
                                localViewRect,
                                localScaleX,
                                localScaleY,
                            )
                        },
                        vertical = vertical,
                        immersionState = st,
                        isOneTarget = is1T,
                        charBoxes = charBoxes,
                        lineIndex = lineIdx,
                    )
                }
                val chars = r.lines.flatMapIndexed { li, l ->
                    l.chars.mapIndexed { ci, c ->
                        OverlayChar(
                            li,
                            ci,
                            CaptureWindow.toLocal(
                                c.box,
                                localOriginX,
                                localOriginY,
                                localViewRect,
                                localScaleX,
                                localScaleY,
                            ),
                            c.prob < thr && c.candidates.size > 1,
                            c.correctedBy != null,
                        )
                    }
                }
                val recoloredBmp = if (wantRecolor && retainedCrop != null && !retainedCrop.isRecycled) {
                    RasterPitchRecolorEngine.generateOverlay(
                        cropBitmap = retainedCrop,
                        words = words,
                        cropOriginX = localOriginX,
                        cropOriginY = localOriginY,
                        cropScaleX = localScaleX,
                        cropScaleY = localScaleY,
                        windowScreenLeft = localViewRect.left,
                        windowScreenTop = localViewRect.top,
                    )
                } else null
                val pitchMask = recoloredBmp?.let { MaskedPitchChangeDetector.buildMaskFromBitmap(it) }
                RenderPayload(comp, words, chars, recoloredBmp, pitchMask)
            }
        } finally {
            if (retainedCrop != null) cropRef.release()
        }

        // Back on Main: commit UI only if this render is still current
        if (ocr !== r || parsed !== p) {
            payload.recoloredBmp?.let { if (!it.isRecycled) it.recycle() }
            return
        }
        lastComprehension = payload.comprehension
        hasActiveRasterRecolor = payload.recoloredBmp != null
        val bgBmp = cropRef?.bitmap?.takeIf { !it.isRecycled }
        window.setContent(payload.words, payload.chars, payload.recoloredBmp, bgBmp, localDestRect)
        val mask = payload.pitchMask
        if (payload.recoloredBmp != null && mask != null && !mask.isEmpty && !localImageRect.isEmpty) {
            pitchChangeDetector.arm(mask, localImageRect)
        } else {
            pitchChangeDetector.disarm()
        }
        toolbar.updateComprehension(payload.comprehension)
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
        heliumSheet.show(sentence = text, selectedWord = null, cropJpeg = resolveExplainCropJpeg())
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
        val latestDefs = if (w.word.definitions.isEmpty()) {
            parsed?.words?.firstOrNull { isSamePopupWord(it, w.word) && it.definitions.isNotEmpty() }?.definitions
        } else null
        val baseWord = if (latestDefs != null) w.word.copy(definitions = latestDefs) else w.word
        val sent = sentenceFor(baseWord)
        val wordWithSent = if (sent.isNotBlank() && baseWord.meta["sentence"] == null) {
            baseWord.copy(meta = baseWord.meta + ("sentence" to sent))
        } else baseWord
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
            if (needsVisualBaseline()) capturePostRenderBaseline()
        }
        toolbar.updateAutoRescan(settings.autoRescanEnabled, autoRescan.currentState)
    }

    override fun onBoxMoved() {
        updateCachedGeometry()
        toolbar.updateAnchor(Overlay.screenRect(window))
    }

    override fun onBoxChanged(fromUser: Boolean) {
        scanGeneration++
        enrichJob?.cancel()
        dismissAll()
        pitchChangeDetector.disarm()
        hasActiveRasterRecolor = false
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

    private suspend fun refreshPostEditBaseline() {
        if (!needsVisualBaseline() || hasOpenPopup() || ocrJob?.isActive == true) return
        delay(70L)
        if (!hasOpenPopup() && ocrJob?.isActive != true && needsVisualBaseline()) {
            capturePostRenderBaselineAwait()
        }
    }

    private fun onCandidatePicked(line: Int, index: Int, text: String) {
        val r = ocr ?: return
        ocr = r.replaceChar(line, index, text, CandidateSource.USER)
        app.lastOcr = ocr
        scope.launch {
            reparse()
            refreshPostEditBaseline()
        }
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
        scope.launch {
            reparse()
            refreshPostEditBaseline()
        }
    }

    // ------------------------------------------------------------------------------------- word actions

    private suspend fun updateWord(old: ParsedWord, updated: ParsedWord) {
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
        val sent = if (speakSentence) {
            sentenceFor(word).ifBlank { parsed?.text.orEmpty().ifBlank { ocr?.text.orEmpty() } }
        } else {
            ""
        }
        val text = resolveWordSpeakText(word, sent, speakSentence)
        if (text.isNotEmpty()) speakNow(text)
    }

    override fun onExplainWord(word: ParsedWord) {
        val sent = sentenceFor(word).ifBlank { ocr?.text.orEmpty() }
        if (sent.isBlank()) {
            popup.message("No sentence context available")
            return
        }
        val focus = word.lemma.ifEmpty { word.surface }
        popup.hide()
        heliumSheet.show(sentence = sent, selectedWord = focus, cropJpeg = resolveExplainCropJpeg())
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
        val cropRef = synchronized(cropLock) { currentCropRef }
        val cropSnapshot = cropRef?.retain()
        // Optimistic UI feedback: zero wait
        popup.message("Mining 「$lemma」 in background…")
        scope.launch(start = CoroutineStart.ATOMIC) {
            try {
                ensureActive()
                val resultMsg = withContext(Dispatchers.IO) {
                    val ttsRes = runCatching {
                        app.tts.synthesizeForExport(
                            rawText = word.reading.ifEmpty { lemma },
                            config = settings.toTtsConfig(),
                        )
                    }.getOrNull()
                    val cropFile = cropSnapshot?.takeIf { !it.isRecycled }?.let { app.immersion.saveCropMediaFile(it, lemma) }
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
            } finally {
                if (cropSnapshot != null) cropRef.release()
            }
        }
    }

    override fun onCopy(word: ParsedWord) {
        val cm = ctx.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("Gaku", word.lemma.ifEmpty { word.surface }))
        popup.message("Copied 「${word.lemma}」")
    }

    override fun onClose() = popup.hide()

    companion object {
        private const val TAG = "ReaderController"

        /**
         * Returns true when [shown] (in the currently open popup, which may carry an added `"sentence"` meta entry)
         * represents the same word as [focused] so a second Joycon tap cleanly toggles the popup closed.
         */
        internal fun isSamePopupWord(shown: ParsedWord?, focused: ParsedWord?): Boolean {
            if (shown == null || focused == null) return false
            if (shown.start == focused.start && shown.end == focused.end && shown.surface == focused.surface) return true
            val shownKey = shown.lemma.ifEmpty { shown.surface }
            val focusedKey = focused.lemma.ifEmpty { focused.surface }
            return shownKey == focusedKey && shown.reading == focused.reading
        }
    }
}
