package app.gaku.capture

import android.graphics.Rect
import app.gaku.RescanSensitivity
import io.gaku.nativebridge.GakuNative
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

enum class RescanPauseReason {
    DISABLED,
    DRAGGING,
    POPUP_OPEN,
    FREEZE_FRAME,
    OWN_UI,
    HIDDEN,
    OCR_RUNNING,
    OVERLAY_OVERLAP,
    JOYCON_ACTIVE,
}

enum class RescanState(val code: Int, val label: String) {
    PAUSED(0, "Paused"),
    IDLE(1, "Idle"),
    CHANGING(2, "Changing"),
    STABILIZING(3, "Settling"),
    TRIGGER_OCR(4, "Scanning"),
    COOLDOWN(5, "Cooldown");

    companion object {
        fun fromCode(code: Int): RescanState = entries.firstOrNull { it.code == (code and 0xFF) } ?: IDLE
    }
}

data class RescanFrameDecision(
    val state: RescanState,
    val shouldTriggerOcr: Boolean,
    val recommendedPollMs: Int,
    val nonOscChangedTiles: Int,
    val maxNonOscTileMean: Float,
    val globalMeanSad: Float,
    val stableElapsedMs: Long,
    val oscMask: Int,
    val diffDurationUs: Long,
)

data class RescanTelemetrySnapshot(
    val usingNative: Boolean,
    val enabled: Boolean,
    val pausedReasons: Set<RescanPauseReason>,
    val state: RescanState,
    val staticMs: Int,
    val sensitivity: RescanSensitivity,
    val lastDiffUs: Long,
    val avgDiffUs: Long,
    val framesProcessed: Long,
    val triggersFired: Long,
    val dedupsSkipped: Long,
    val recommendedPollMs: Int,
    val oscTileCount: Int,
)

/**
 * Auto-Rescan engine (visual change + >= staticMs static detection):
 * - Zero-copy strided RGBA8888 ImageReader plane -> 64x32 BT.601 luma + 8x4 (32-tile) deadband SAD
 * - Delegates to `libgaku_native.so` ([GakuNative]) when loaded (~3us/frame NEON/SSE2), with a
 *   matching zero-allocation pure-Kotlin fallback for Robolectric/JVM tests
 * - Adaptive sampling: 40 ms (~25 Hz) in IDLE/COOLDOWN, 16 ms (~60 Hz) in CHANGING/STABILIZING
 * - Blinking VN cursor oscillation suppression + post-render baseline update (prevents AUTO_MIRROR loops)
 * - OCR text dedup: exact match or Levenshtein distance <= 1 on normalized strings >= 8 chars
 */
class AutoRescanController(
    staticMs: Int = 100,
    private var cooldownMs: Int = 150,
    sensitivity: RescanSensitivity = RescanSensitivity.BALANCED,
    useNativeIfAvailable: Boolean = true,
) : AutoCloseable {

    private val lock = Any()
    private var staticMs: Int = staticMs.coerceIn(50, 500)
    private var sensitivity: RescanSensitivity = sensitivity

    private val useNative: Boolean = useNativeIfAvailable && GakuNative.isLoaded
    private var nativeHandle: Long = if (useNative) {
        runCatching { GakuNative.nativeCreateRescanState(this.staticMs, cooldownMs, sensitivity.deadband) }.getOrDefault(0L)
    } else 0L

    private val fallback = KotlinRescanFallback(this.staticMs, cooldownMs, sensitivity.deadband)
    private val metricsBuf = FloatArray(8)

    private val pauseReasons = HashSet<RescanPauseReason>()
    private var lastSampledNs: Long = 0L
    private var lastChangeCheckNs: Long = 0L
    private var lastState: RescanState = RescanState.IDLE
    private var lastRecommendedPollMs: Int = POLL_IDLE_MS
    private var lastOscMask: Int = 0
    private var lastDiffUs: Long = 0L
    private var totalDiffUs: Long = 0L
    private var framesProcessed: Long = 0L
    private var triggersFired: Long = 0L
    private var dedupsSkipped: Long = 0L
    @Volatile private var lastOcrNormalized: String? = null

    val isUsingNative: Boolean get() = nativeHandle != 0L

    val isPaused: Boolean
        get() = synchronized(lock) { pauseReasons.isNotEmpty() }

    /**
     * Returns true if any pause reason OTHER than [RescanPauseReason.DISABLED] is active
     * (e.g. Freeze Frame, open popup, Joycon interaction, dragging, OCR running, own UI, hidden, overlap).
     */
    fun hasActiveNonDisabledPauseReasons(): Boolean = synchronized(lock) {
        pauseReasons.any { it != RescanPauseReason.DISABLED }
    }

    val currentState: RescanState
        get() = synchronized(lock) { if (pauseReasons.isNotEmpty()) RescanState.PAUSED else lastState }

    fun configure(staticMs: Int, sensitivity: RescanSensitivity, cooldownMs: Int = this.cooldownMs) = synchronized(lock) {
        this.staticMs = staticMs.coerceIn(50, 500)
        this.sensitivity = sensitivity
        this.cooldownMs = cooldownMs.coerceIn(0, 2000)
        if (nativeHandle != 0L) {
            GakuNative.nativeConfigureRescan(nativeHandle, this.staticMs, this.cooldownMs, sensitivity.deadband)
        }
        fallback.configure(this.staticMs, this.cooldownMs, sensitivity.deadband)
    }

    private val activeOverlayBounds = ArrayList<Rect>()
    private val currentCropRect = Rect()

    private fun setPauseReasonLocked(reason: RescanPauseReason, active: Boolean) {
        val wasPaused = pauseReasons.isNotEmpty()
        if (active) pauseReasons.add(reason) else pauseReasons.remove(reason)
        val nowPaused = pauseReasons.isNotEmpty()
        if (wasPaused != nowPaused) {
            if (nativeHandle != 0L) {
                GakuNative.nativeSetRescanPaused(nativeHandle, nowPaused)
            }
            fallback.setPaused(nowPaused)
            if (nowPaused) {
                lastState = RescanState.PAUSED
                lastRecommendedPollMs = POLL_IDLE_MS
            } else {
                lastSampledNs = 0L
                lastChangeCheckNs = 0L
                lastState = RescanState.IDLE
            }
        }
    }

    fun setPauseReason(reason: RescanPauseReason, active: Boolean) = synchronized(lock) {
        setPauseReasonLocked(reason, active)
    }

    /**
     * Updates known active overlay elements (popups, drawers, floating toolbars).
     * If any overlaps the current crop ROI, auto-rescan is silently paused with [RescanPauseReason.OVERLAY_OVERLAP].
     */
    fun updateOverlayBounds(bounds: List<Rect>) = synchronized(lock) {
        activeOverlayBounds.clear()
        activeOverlayBounds.addAll(bounds)
        if (!currentCropRect.isEmpty) {
            val overlaps = hasOverlayOverlapLocked(currentCropRect)
            setPauseReasonLocked(RescanPauseReason.OVERLAY_OVERLAP, overlaps)
        }
    }

    /**
     * Checks if any active overlay element overlaps the given crop region.
     * Silently pauses or unpauses auto-rescan accordingly, preventing rescan loops.
     */
    fun checkAndPauseForOverlayOverlap(cropRect: Rect, bounds: List<Rect>): Boolean = synchronized(lock) {
        currentCropRect.set(cropRect)
        activeOverlayBounds.clear()
        activeOverlayBounds.addAll(bounds)
        val overlaps = hasOverlayOverlapLocked(cropRect)
        setPauseReasonLocked(RescanPauseReason.OVERLAY_OVERLAP, overlaps)
        return overlaps
    }

    data class OverlayBox(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val isValid: Boolean get() = right > left && bottom > top
        fun intersects(other: OverlayBox): Boolean =
            left < other.right && other.left < right && top < other.bottom && other.top < bottom
    }

    private fun hasOverlayOverlapLocked(cropRect: Rect): Boolean {
        val c = OverlayBox(cropRect.left, cropRect.top, cropRect.right, cropRect.bottom)
        if (!c.isValid || activeOverlayBounds.isEmpty()) return false
        for (r in activeOverlayBounds) {
            val b = OverlayBox(r.left, r.top, r.right, r.bottom)
            if (b.isValid && c.intersects(b)) return true
        }
        return false
    }

    fun hasOverlayOverlapBoxes(cropBox: OverlayBox, boxes: List<OverlayBox>): Boolean {
        if (!cropBox.isValid || boxes.isEmpty()) return false
        for (b in boxes) {
            if (b.isValid && cropBox.intersects(b)) return true
        }
        return false
    }

    fun checkAndPauseForOverlayOverlapBoxes(cropBox: OverlayBox, boxes: List<OverlayBox>): Boolean = synchronized(lock) {
        val overlaps = hasOverlayOverlapBoxes(cropBox, boxes)
        setPauseReasonLocked(RescanPauseReason.OVERLAY_OVERLAP, overlaps)
        return overlaps
    }

    fun hasOverlayOverlap(cropRect: Rect, bounds: List<Rect> = synchronized(lock) { activeOverlayBounds.toList() }): Boolean =
        hasOverlayOverlapBoxes(
            OverlayBox(cropRect.left, cropRect.top, cropRect.right, cropRect.bottom),
            bounds.map { OverlayBox(it.left, it.top, it.right, it.bottom) }
        )

    fun reset(clearDedup: Boolean = true) = synchronized(lock) {
        if (nativeHandle != 0L) {
            GakuNative.nativeResetRescan(nativeHandle)
        }
        fallback.reset()
        lastSampledNs = 0L
        lastChangeCheckNs = 0L
        lastRecommendedPollMs = POLL_IDLE_MS
        lastState = if (pauseReasons.isNotEmpty()) RescanState.PAUSED else RescanState.IDLE
        if (clearDedup) lastOcrNormalized = null
    }

    fun notifyOcrComplete(timestampNs: Long = System.nanoTime()) = synchronized(lock) {
        if (nativeHandle != 0L) {
            GakuNative.nativeNotifyOcrComplete(nativeHandle, timestampNs)
        }
        fallback.notifyOcrComplete(timestampNs)
        lastState = if (pauseReasons.isNotEmpty()) RescanState.PAUSED else RescanState.COOLDOWN
        lastRecommendedPollMs = POLL_IDLE_MS
    }

    /**
     * Captures the post-render baseline directly from an ImageReader plane after underlines commit,
     * preventing `VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR` from re-triggering on our own overlay chrome.
     */
    fun updateBaseline(
        rgbaBuffer: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        imgW: Int,
        imgH: Int,
        roi: Rect,
        timestampNs: Long = System.nanoTime(),
    ): Unit = updateBaseline(
        rgbaBuffer, rowStride, pixelStride, imgW, imgH,
        roi.left, roi.top, roi.width(), roi.height(), timestampNs,
    )

    fun updateBaseline(
        rgbaBuffer: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        imgW: Int,
        imgH: Int,
        roiX: Int,
        roiY: Int,
        roiW: Int,
        roiH: Int,
        timestampNs: Long = System.nanoTime(),
    ): Unit = synchronized(lock) {
        if (roiW < 4 || roiH < 4 || imgW <= 0 || imgH <= 0) return@synchronized
        lastChangeCheckNs = 0L
        if (nativeHandle != 0L && rgbaBuffer.isDirect) {
            GakuNative.nativeUpdateRescanBaseline(
                nativeHandle, rgbaBuffer, rowStride, pixelStride,
                imgW, imgH, roiX, roiY, roiW, roiH, timestampNs,
            )
        }
        fallback.updateBaselineFromRgba(
            rgbaBuffer, rowStride, pixelStride,
            imgW, imgH, roiX, roiY, roiW, roiH, timestampNs,
        )
    }

    /**
     * Lightweight visual-change check against the current post-render baseline without triggering OCR
     * or advancing settle timers. Runs even when [RescanPauseReason.DISABLED] is active so stale word
     * pitch colours clear immediately when the underlying image changes, while staying silent whenever
     * any non-disabled pause reason (Freeze Frame, popup, Joycon, dragging, OCR, etc.) is active.
     */
    fun detectChangeOnly(
        rgbaBuffer: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        imgW: Int,
        imgH: Int,
        roi: Rect,
        timestampNs: Long = System.nanoTime(),
        enforceAdaptiveThrottle: Boolean = true,
    ): Boolean = detectChangeOnly(
        rgbaBuffer, rowStride, pixelStride, imgW, imgH,
        roi.left, roi.top, roi.width(), roi.height(), timestampNs, enforceAdaptiveThrottle,
    )

    fun detectChangeOnly(
        rgbaBuffer: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        imgW: Int,
        imgH: Int,
        roiX: Int,
        roiY: Int,
        roiW: Int,
        roiH: Int,
        timestampNs: Long = System.nanoTime(),
        enforceAdaptiveThrottle: Boolean = true,
    ): Boolean = synchronized(lock) {
        if (pauseReasons.any { it != RescanPauseReason.DISABLED }) return false
        if (roiW < 4 || roiH < 4 || imgW <= 0 || imgH <= 0) return false

        currentCropRect.set(roiX, roiY, roiX + roiW, roiY + roiH)
        if (hasOverlayOverlapLocked(currentCropRect)) {
            setPauseReasonLocked(RescanPauseReason.OVERLAY_OVERLAP, true)
            return false
        }

        if (enforceAdaptiveThrottle && lastChangeCheckNs > 0L) {
            val minIntervalNs = POLL_IDLE_MS * 1_000_000L
            if (timestampNs - lastChangeCheckNs < minIntervalNs) return false
        }
        lastChangeCheckNs = timestampNs

        fallback.detectChangeAgainstBaseline(
            rgbaBuffer, rowStride, pixelStride,
            imgW, imgH, roiX, roiY, roiW, roiH,
        )
    }

    /**
     * Processes one ImageReader RGBA8888 plane with adaptive sampling rate throttling:
     * returns null if throttled (elapsed < recommendedPollMs) or paused.
     */
    fun processFrame(
        rgbaBuffer: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        imgW: Int,
        imgH: Int,
        roi: Rect,
        timestampNs: Long = System.nanoTime(),
        enforceAdaptiveThrottle: Boolean = true,
    ): RescanFrameDecision? = processFrame(
        rgbaBuffer, rowStride, pixelStride, imgW, imgH,
        roi.left, roi.top, roi.width(), roi.height(), timestampNs, enforceAdaptiveThrottle,
    )

    fun processFrame(
        rgbaBuffer: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        imgW: Int,
        imgH: Int,
        roiX: Int,
        roiY: Int,
        roiW: Int,
        roiH: Int,
        timestampNs: Long = System.nanoTime(),
        enforceAdaptiveThrottle: Boolean = true,
    ): RescanFrameDecision? = synchronized(lock) {
        if (pauseReasons.isNotEmpty()) return null
        if (roiW < 4 || roiH < 4 || imgW <= 0 || imgH <= 0) return null

        currentCropRect.set(roiX, roiY, roiX + roiW, roiY + roiH)
        if (hasOverlayOverlapLocked(currentCropRect)) {
            setPauseReasonLocked(RescanPauseReason.OVERLAY_OVERLAP, true)
            return null
        }

        if (enforceAdaptiveThrottle && lastSampledNs > 0L) {
            val minIntervalNs = lastRecommendedPollMs * 1_000_000L
            if (timestampNs - lastSampledNs < minIntervalNs) return null
        }
        lastSampledNs = timestampNs

        val t0 = System.nanoTime()
        val decision = if (nativeHandle != 0L && rgbaBuffer.isDirect) {
            val ret = GakuNative.nativeProcessRescanFrame(
                nativeHandle, rgbaBuffer, rowStride, pixelStride,
                imgW, imgH, roiX, roiY, roiW, roiH,
                timestampNs, metricsBuf,
            )
            val st = RescanState.fromCode(ret)
            val trigger = (ret and 0x100) != 0 || metricsBuf[1] >= 0.5f
            val poll = metricsBuf[2].toInt().takeIf { it > 0 } ?: pollMsFor(st)
            val diffUs = ((System.nanoTime() - t0) / 1_000L).coerceAtLeast(1L)
            RescanFrameDecision(
                state = st,
                shouldTriggerOcr = trigger,
                recommendedPollMs = poll,
                nonOscChangedTiles = metricsBuf[3].toInt(),
                maxNonOscTileMean = metricsBuf[4],
                globalMeanSad = metricsBuf[5],
                stableElapsedMs = metricsBuf[6].toLong(),
                oscMask = metricsBuf[7].toInt(),
                diffDurationUs = diffUs,
            )
        } else {
            val d = fallback.processRgba(
                rgbaBuffer, rowStride, pixelStride,
                imgW, imgH, roiX, roiY, roiW, roiH, timestampNs,
            )
            val diffUs = ((System.nanoTime() - t0) / 1_000L).coerceAtLeast(1L)
            d.copy(diffDurationUs = diffUs)
        }

        lastState = decision.state
        lastRecommendedPollMs = decision.recommendedPollMs
        lastOscMask = decision.oscMask
        lastDiffUs = decision.diffDurationUs
        totalDiffUs += decision.diffDurationUs
        framesProcessed++
        if (decision.shouldTriggerOcr) triggersFired++
        decision
    }

    /**
     * OCR text deduplication: returns true if [newText] is effectively identical to the previous
     * committed OCR line (exact match, or Levenshtein distance <= 1 on strings >= 8 chars).
     */
    fun shouldSkipDuplicateOcr(newText: String): Boolean {
        val norm = normalizeOcrForDedup(newText)
        if (norm.isEmpty()) return true
        val prev = lastOcrNormalized
        val dup = isDuplicateOcrText(prev, norm)
        if (dup) {
            synchronized(lock) { dedupsSkipped++ }
            return true
        }
        lastOcrNormalized = norm
        return false
    }

    fun recordCommittedOcrText(text: String) {
        val norm = normalizeOcrForDedup(text)
        if (norm.isNotEmpty()) lastOcrNormalized = norm
    }

    fun telemetrySnapshot(): RescanTelemetrySnapshot = synchronized(lock) {
        RescanTelemetrySnapshot(
            usingNative = isUsingNative,
            enabled = RescanPauseReason.DISABLED !in pauseReasons,
            pausedReasons = pauseReasons.toSet(),
            state = if (pauseReasons.isNotEmpty()) RescanState.PAUSED else lastState,
            staticMs = staticMs,
            sensitivity = sensitivity,
            lastDiffUs = lastDiffUs,
            avgDiffUs = if (framesProcessed > 0) totalDiffUs / framesProcessed else 0L,
            framesProcessed = framesProcessed,
            triggersFired = triggersFired,
            dedupsSkipped = dedupsSkipped,
            recommendedPollMs = lastRecommendedPollMs,
            oscTileCount = Integer.bitCount(lastOscMask),
        )
    }

    override fun close() = synchronized(lock) {
        if (nativeHandle != 0L) {
            GakuNative.nativeDestroyRescanState(nativeHandle)
            nativeHandle = 0L
        }
    }

    companion object {
        const val POLL_IDLE_MS = 40   // ~25 Hz
        const val POLL_ACTIVE_MS = 16 // ~60 Hz

        fun pollMsFor(state: RescanState): Int = when (state) {
            RescanState.CHANGING, RescanState.STABILIZING -> POLL_ACTIVE_MS
            else -> POLL_IDLE_MS
        }

        fun normalizeOcrForDedup(text: String): String =
            text.replace(Regex("[\\s\\u3000]+"), "").trim()

        fun isDuplicateOcrText(previous: String?, current: String): Boolean {
            val a = normalizeOcrForDedup(previous.orEmpty())
            val b = normalizeOcrForDedup(current)
            if (b.isEmpty()) return true
            if (a.isEmpty()) return false
            if (a == b) return true
            if (a.length >= 8 && b.length >= 8 && abs(a.length - b.length) <= 1) {
                return levenshteinBounded(a, b, maxDist = 1) <= 1
            }
            return false
        }

        internal fun levenshteinBounded(a: String, b: String, maxDist: Int): Int {
            if (abs(a.length - b.length) > maxDist) return maxDist + 1
            val prev = IntArray(b.length + 1) { it }
            val curr = IntArray(b.length + 1)
            for (i in 1..a.length) {
                curr[0] = i
                var rowMin = i
                for (j in 1..b.length) {
                    val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                    val v = min(min(prev[j] + 1, curr[j - 1] + 1), prev[j - 1] + cost)
                    curr[j] = v
                    if (v < rowMin) rowMin = v
                }
                if (rowMin > maxDist) return maxDist + 1
                System.arraycopy(curr, 0, prev, 0, prev.size)
            }
            return prev[b.length]
        }
    }
}

/**
 * Pure-Kotlin mirror of `native/gaku-native/src/frame_diff.cpp` for Robolectric/JVM tests
 * and environments where `libgaku_native.so` is unavailable.
 */
internal class KotlinRescanFallback(
    private var staticMs: Int = 100,
    private var cooldownMs: Int = 150,
    private var deadband: Int = 6,
) {
    private val kLumaW = 64
    private val kLumaH = 32
    private val kLumaPixels = kLumaW * kLumaH
    private val kNumTiles = 32
    private val kTilePixels = 64

    private val tileStaticThresh = 6.0f
    private val tileChangeThresh = 18.0f
    private val globalChangeThresh = 2.5f
    private val minChangedTiles = 2
    private val oscTtlFrames = 90

    private var state = RescanState.IDLE
    private var paused = false
    private val baselineLuma = ByteArray(kLumaPixels)
    private val prevLuma = ByteArray(kLumaPixels)
    private val prev2Luma = ByteArray(kLumaPixels)
    private val stableAnchor = ByteArray(kLumaPixels)
    private val scratchLuma = ByteArray(kLumaPixels)
    private val tileSads = IntArray(kNumTiles)
    private val vsPrevSads = IntArray(kNumTiles)
    private val vsPrev2Sads = IntArray(kNumTiles)

    private var hasBaseline = false
    private var hasPrev = false
    private var hasPrev2 = false
    private var stableSinceNs = 0L
    private var cooldownUntilNs = 0L

    private var oscMask = 0
    private val oscTtl = IntArray(kNumTiles)
    private val oscHits = IntArray(kNumTiles)

    fun configure(staticMs: Int, cooldownMs: Int, deadband: Int) {
        this.staticMs = staticMs.coerceIn(50, 500)
        this.cooldownMs = cooldownMs.coerceIn(0, 2000)
        this.deadband = deadband.coerceIn(0, 64)
    }

    fun setPaused(p: Boolean) {
        paused = p
        state = if (p) RescanState.PAUSED else RescanState.IDLE
    }

    fun reset() {
        hasBaseline = false
        hasPrev = false
        hasPrev2 = false
        stableSinceNs = 0L
        cooldownUntilNs = 0L
        oscMask = 0
        oscTtl.fill(0)
        oscHits.fill(0)
        state = if (paused) RescanState.PAUSED else RescanState.IDLE
    }

    fun notifyOcrComplete(timestampNs: Long) {
        cooldownUntilNs = timestampNs + cooldownMs * 1_000_000L
        state = if (paused) RescanState.PAUSED else RescanState.COOLDOWN
    }

    fun updateBaselineFromRgba(
        buf: ByteBuffer, rowStride: Int, pixelStride: Int,
        imgW: Int, imgH: Int, roiX: Int, roiY: Int, roiW: Int, roiH: Int, timestampNs: Long,
    ) {
        downsampleRgbaToLuma(buf, rowStride, pixelStride, imgW, imgH, roiX, roiY, roiW, roiH, baselineLuma)
        hasBaseline = true
        System.arraycopy(baselineLuma, 0, prevLuma, 0, kLumaPixels)
        hasPrev = true
        hasPrev2 = false
        stableSinceNs = timestampNs
        if (!paused && state != RescanState.COOLDOWN) state = RescanState.IDLE
    }

    fun detectChangeAgainstBaseline(
        buf: ByteBuffer, rowStride: Int, pixelStride: Int,
        imgW: Int, imgH: Int, roiX: Int, roiY: Int, roiW: Int, roiH: Int,
    ): Boolean {
        if (!hasBaseline) return false
        downsampleRgbaToLuma(buf, rowStride, pixelStride, imgW, imgH, roiX, roiY, roiW, roiH, scratchLuma)
        val staticRawThresh = (tileStaticThresh * kTilePixels).toInt()
        if (hasPrev) {
            lumaTileSad(scratchLuma, prevLuma, vsPrevSads)
            updateOscillation(scratchLuma, vsPrevSads, staticRawThresh)
        }
        lumaTileSad(scratchLuma, baselineLuma, tileSads)
        val baseSummary = summarize(tileSads, staticRawThresh)
        pushHistory(scratchLuma)
        return isChanged(baseSummary)
    }

    fun processRgba(
        buf: ByteBuffer, rowStride: Int, pixelStride: Int,
        imgW: Int, imgH: Int, roiX: Int, roiY: Int, roiW: Int, roiH: Int, timestampNs: Long,
    ): RescanFrameDecision {
        if (paused) {
            return RescanFrameDecision(RescanState.PAUSED, false, AutoRescanController.POLL_IDLE_MS, 0, 0f, 0f, 0L, oscMask, 0L)
        }
        downsampleRgbaToLuma(buf, rowStride, pixelStride, imgW, imgH, roiX, roiY, roiW, roiH, scratchLuma)
        if (!hasBaseline) {
            System.arraycopy(scratchLuma, 0, baselineLuma, 0, kLumaPixels)
            System.arraycopy(scratchLuma, 0, prevLuma, 0, kLumaPixels)
            hasBaseline = true
            hasPrev = true
            state = RescanState.IDLE
            return RescanFrameDecision(RescanState.IDLE, false, AutoRescanController.POLL_IDLE_MS, 0, 0f, 0f, 0L, oscMask, 0L)
        }

        val staticRawThresh = (tileStaticThresh * kTilePixels).toInt()
        if (hasPrev) {
            lumaTileSad(scratchLuma, prevLuma, vsPrevSads)
            updateOscillation(scratchLuma, vsPrevSads, staticRawThresh)
        }

        if (state == RescanState.COOLDOWN) {
            if (timestampNs < cooldownUntilNs) {
                pushHistory(scratchLuma)
                return RescanFrameDecision(RescanState.COOLDOWN, false, AutoRescanController.POLL_IDLE_MS, 0, 0f, 0f, 0L, oscMask, 0L)
            }
            state = RescanState.IDLE
        }

        val vsBaseTotal = lumaTileSad(scratchLuma, baselineLuma, tileSads)
        val baseSummary = summarize(tileSads, staticRawThresh)
        val changedFromBase = isChanged(baseSummary)

        val (prevChanged, anchorStatic) = if (hasPrev) {
            val ps = summarize(vsPrevSads, staticRawThresh)
            val aStatic = if (state == RescanState.STABILIZING) {
                val anchorSads = IntArray(kNumTiles)
                lumaTileSad(scratchLuma, stableAnchor, anchorSads)
                summarize(anchorSads, staticRawThresh).nonOscChangedTiles == 0
            } else true
            (ps.nonOscChangedTiles > 0) to aStatic
        } else false to true

        var trigger = false
        var stableElapsedMs = 0L

        when (state) {
            RescanState.IDLE -> {
                if (changedFromBase) {
                    if (prevChanged) {
                        state = RescanState.CHANGING
                        stableSinceNs = 0L
                    } else {
                        System.arraycopy(scratchLuma, 0, stableAnchor, 0, kLumaPixels)
                        stableSinceNs = timestampNs
                        state = RescanState.STABILIZING
                    }
                }
            }
            RescanState.CHANGING -> {
                if (!changedFromBase) {
                    // Reverted back to baseline (e.g., fleeting notification / cursor blink)
                    state = RescanState.IDLE
                    stableSinceNs = 0L
                } else if (!prevChanged) {
                    System.arraycopy(scratchLuma, 0, stableAnchor, 0, kLumaPixels)
                    stableSinceNs = timestampNs
                    state = RescanState.STABILIZING
                }
            }
            RescanState.STABILIZING -> {
                if (!changedFromBase) {
                    state = RescanState.IDLE
                    stableSinceNs = 0L
                } else if (prevChanged || !anchorStatic) {
                    state = RescanState.CHANGING
                    stableSinceNs = 0L
                } else {
                    stableElapsedMs = max(0L, (timestampNs - stableSinceNs) / 1_000_000L)
                    if (stableElapsedMs >= staticMs) {
                        trigger = true
                        state = RescanState.TRIGGER_OCR
                        System.arraycopy(scratchLuma, 0, baselineLuma, 0, kLumaPixels)
                        cooldownUntilNs = timestampNs + cooldownMs * 1_000_000L
                    }
                }
            }
            RescanState.TRIGGER_OCR -> {
                state = RescanState.COOLDOWN
            }
            else -> state = RescanState.IDLE
        }

        pushHistory(scratchLuma)
        val poll = AutoRescanController.pollMsFor(state)
        val outState = state
        if (trigger) state = RescanState.COOLDOWN
        return RescanFrameDecision(
            state = outState,
            shouldTriggerOcr = trigger,
            recommendedPollMs = poll,
            nonOscChangedTiles = baseSummary.nonOscChangedTiles,
            maxNonOscTileMean = baseSummary.maxNonOscTileSad.toFloat() / kTilePixels,
            globalMeanSad = vsBaseTotal.toFloat() / kLumaPixels,
            stableElapsedMs = stableElapsedMs,
            oscMask = oscMask,
            diffDurationUs = 0L,
        )
    }

    private fun pushHistory(curr: ByteArray) {
        if (hasPrev) {
            System.arraycopy(prevLuma, 0, prev2Luma, 0, kLumaPixels)
            hasPrev2 = true
        }
        System.arraycopy(curr, 0, prevLuma, 0, kLumaPixels)
        hasPrev = true
    }

    private fun updateOscillation(curr: ByteArray, vsPrev: IntArray, staticRawThresh: Int) {
        for (t in 0 until kNumTiles) {
            if (oscTtl[t] > 0) {
                oscTtl[t]--
                if (oscTtl[t] == 0) {
                    oscMask = oscMask and (1 shl t).inv()
                    oscHits[t] = 0
                }
            }
        }
        if (!hasPrev2) return
        lumaTileSad(curr, prev2Luma, vsPrev2Sads)
        var changedCount = 0
        for (t in 0 until kNumTiles) if (vsPrev[t] > staticRawThresh) changedCount++
        // Only classify localized blinking cursor (<= 2 tiles) that matches frame t-2
        if (changedCount in 1..2) {
            for (t in 0 until kNumTiles) {
                if (vsPrev[t] > staticRawThresh && vsPrev2Sads[t] <= staticRawThresh) {
                    oscHits[t] = min(oscHits[t] + 1, 10)
                    if (oscHits[t] >= 2) {
                        oscMask = oscMask or (1 shl t)
                        oscTtl[t] = oscTtlFrames
                    }
                }
            }
        }
    }

    private data class Summary(val nonOscTotal: Int, val nonOscChangedTiles: Int, val maxNonOscTileSad: Int)

    private fun summarize(sads: IntArray, staticRawThresh: Int): Summary {
        var nonOscTotal = 0
        var nonOscChanged = 0
        var maxNonOsc = 0
        for (t in 0 until kNumTiles) {
            val masked = (oscMask and (1 shl t)) != 0
            if (!masked) {
                val s = sads[t]
                nonOscTotal += s
                if (s > staticRawThresh) nonOscChanged++
                if (s > maxNonOsc) maxNonOsc = s
            }
        }
        return Summary(nonOscTotal, nonOscChanged, maxNonOsc)
    }

    private fun isChanged(s: Summary): Boolean {
        val maxMean = s.maxNonOscTileSad.toFloat() / kTilePixels
        val globalMean = s.nonOscTotal.toFloat() / kLumaPixels
        return s.nonOscChangedTiles >= minChangedTiles || maxMean > tileChangeThresh || globalMean > globalChangeThresh
    }

    private fun lumaTileSad(curr: ByteArray, ref: ByteArray, outTiles: IntArray): Int {
        outTiles.fill(0)
        var total = 0
        for (y in 0 until kLumaH) {
            val ty = (y ushr 3) shl 3
            val rowOff = y * kLumaW
            for (x in 0 until kLumaW) {
                val d = abs((curr[rowOff + x].toInt() and 0xFF) - (ref[rowOff + x].toInt() and 0xFF))
                val db = if (d > deadband) d - deadband else 0
                if (db > 0) {
                    outTiles[ty + (x ushr 3)] += db
                    total += db
                }
            }
        }
        return total
    }

    private fun downsampleRgbaToLuma(
        buf: ByteBuffer, rowStride: Int, pixelStride: Int,
        imgW: Int, imgH: Int, roiX: Int, roiY: Int, roiW: Int, roiH: Int, out: ByteArray,
    ) {
        val cx = roiX.coerceIn(0, max(0, imgW - 1))
        val cy = roiY.coerceIn(0, max(0, imgH - 1))
        val cw = roiW.coerceIn(1, max(1, imgW - cx))
        val ch = roiH.coerceIn(1, max(1, imgH - cy))
        val cap = buf.capacity()
        for (y in 0 until kLumaH) {
            val sy = cy + ((y * ch + (ch ushr 1)) / kLumaH).coerceIn(0, ch - 1)
            val rowBase = sy * rowStride
            val outRow = y * kLumaW
            for (x in 0 until kLumaW) {
                val sx = cx + ((x * cw + (cw ushr 1)) / kLumaW).coerceIn(0, cw - 1)
                val off = rowBase + sx * pixelStride
                if (off + 2 < cap) {
                    val r = buf.get(off).toInt() and 0xFF
                    val g = buf.get(off + 1).toInt() and 0xFF
                    val b = buf.get(off + 2).toInt() and 0xFF
                    out[outRow + x] = (((77 * r + 150 * g + 29 * b + 128) ushr 8) and 0xFF).toByte()
                } else {
                    out[outRow + x] = 0
                }
            }
        }
    }
}
