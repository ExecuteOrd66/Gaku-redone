package app.gaku.capture

import app.gaku.RescanSensitivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class AutoRescanControllerTest {

    private fun makeRgbaFrame(
        w: Int,
        h: Int,
        fillLuma: Int,
        bx0: Int = -1,
        by0: Int = -1,
        bx1: Int = -1,
        by1: Int = -1,
        blockLuma: Int = 240,
    ): ByteBuffer {
        val buf = ByteBuffer.allocate(w * h * 4)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val inBlock = bx0 >= 0 && x in bx0 until bx1 && y in by0 until by1
                val v = if (inBlock) blockLuma else fillLuma
                buf.put(v.toByte())
                buf.put(v.toByte())
                buf.put(v.toByte())
                buf.put(0xFF.toByte())
            }
        }
        buf.rewind()
        return buf
    }

    @Test
    fun triggersOnlyAfterStaticMsSettleAndUsesAdaptivePollRates() {
        val ctrl = AutoRescanController(
            staticMs = 100,
            cooldownMs = 150,
            sensitivity = RescanSensitivity.BALANCED,
            useNativeIfAvailable = false,
        )
        val w = 128
        val h = 64
        val rowStride = w * 4

        val frameA = makeRgbaFrame(w, h, fillLuma = 20)
        val frameB = makeRgbaFrame(w, h, fillLuma = 20, bx0 = 10, by0 = 10, bx1 = 118, by1 = 54, blockLuma = 230)

        var tNs = 1_000_000_000L
        // Initial baseline frame -> IDLE (40ms / 25Hz)
        val d0 = ctrl.processFrame(frameA, rowStride, 4, w, h, 0, 0, w, h, tNs, enforceAdaptiveThrottle = false)
        assertNotNull(d0)
        assertEquals(RescanState.IDLE, d0!!.state)
        assertEquals(AutoRescanController.POLL_IDLE_MS, d0.recommendedPollMs)
        assertFalse(d0.shouldTriggerOcr)

        // Sudden visual change -> CHANGING (16ms / 60Hz)
        tNs += 50_000_000L
        val d1 = ctrl.processFrame(frameB, rowStride, 4, w, h, 0, 0, w, h, tNs, enforceAdaptiveThrottle = false)!!
        assertEquals(RescanState.CHANGING, d1.state)
        assertEquals(AutoRescanController.POLL_ACTIVE_MS, d1.recommendedPollMs)
        assertFalse(d1.shouldTriggerOcr)

        // Same frame B arrives -> enters STABILIZING (anchor locked)
        tNs += 20_000_000L
        val d2 = ctrl.processFrame(frameB, rowStride, 4, w, h, 0, 0, w, h, tNs, enforceAdaptiveThrottle = false)!!
        assertEquals(RescanState.STABILIZING, d2.state)
        assertEquals(AutoRescanController.POLL_ACTIVE_MS, d2.recommendedPollMs)
        assertFalse(d2.shouldTriggerOcr)

        // 80 ms elapsed (< 100ms) -> still STABILIZING, must NOT trigger yet
        tNs += 80_000_000L
        val d3 = ctrl.processFrame(frameB, rowStride, 4, w, h, 0, 0, w, h, tNs, enforceAdaptiveThrottle = false)!!
        assertEquals(RescanState.STABILIZING, d3.state)
        assertFalse(d3.shouldTriggerOcr)

        // +30 ms (total 110 ms >= 100 ms) -> TRIGGER_OCR!
        tNs += 30_000_000L
        val d4 = ctrl.processFrame(frameB, rowStride, 4, w, h, 0, 0, w, h, tNs, enforceAdaptiveThrottle = false)!!
        assertTrue(d4.shouldTriggerOcr)
        assertEquals(RescanState.TRIGGER_OCR, d4.state)

        // Immediate follow-up enters COOLDOWN (40ms poll)
        tNs += 20_000_000L
        val d5 = ctrl.processFrame(frameB, rowStride, 4, w, h, 0, 0, w, h, tNs, enforceAdaptiveThrottle = false)!!
        assertEquals(RescanState.COOLDOWN, d5.state)
        assertEquals(AutoRescanController.POLL_IDLE_MS, d5.recommendedPollMs)
        assertFalse(d5.shouldTriggerOcr)

        val snap = ctrl.telemetrySnapshot()
        assertEquals(1L, snap.triggersFired)
        assertTrue(snap.framesProcessed >= 6L)
        ctrl.close()
    }

    @Test
    fun suppressesBlinkingCursorOscillationAndRespectsPauseReasons() {
        val ctrl = AutoRescanController(staticMs = 100, cooldownMs = 100, useNativeIfAvailable = false)
        val w = 128
        val h = 64
        val rowStride = w * 4

        val base = makeRgbaFrame(w, h, fillLuma = 30)
        // Small localized 1-tile blinking VN cursor in bottom-right corner
        val blink = makeRgbaFrame(w, h, fillLuma = 30, bx0 = 114, by0 = 52, bx1 = 126, by1 = 62, blockLuma = 245)

        var tNs = 1_000_000_000L
        ctrl.processFrame(base, rowStride, 4, w, h, 0, 0, w, h, tNs, enforceAdaptiveThrottle = false)
        var anyTriggered = false
        for (i in 0 until 12) {
            tNs += 45_000_000L
            val f = if (i % 2 == 0) blink else base
            val dec = ctrl.processFrame(f, rowStride, 4, w, h, 0, 0, w, h, tNs, enforceAdaptiveThrottle = false)!!
            if (dec.shouldTriggerOcr) anyTriggered = true
        }
        assertFalse("Localized blinking cursor must not trigger OCR", anyTriggered)

        // Pause reason checks
        ctrl.setPauseReason(RescanPauseReason.POPUP_OPEN, true)
        assertTrue(ctrl.isPaused)
        assertNull(ctrl.processFrame(base, rowStride, 4, w, h, 0, 0, w, h, tNs + 50_000_000L, enforceAdaptiveThrottle = false))
        ctrl.setPauseReason(RescanPauseReason.FREEZE_FRAME, true)
        ctrl.setPauseReason(RescanPauseReason.POPUP_OPEN, false)
        assertTrue("Still paused because FREEZE_FRAME is active", ctrl.isPaused)
        ctrl.setPauseReason(RescanPauseReason.FREEZE_FRAME, false)
        assertFalse(ctrl.isPaused)
        ctrl.close()
    }

    @Test
    fun postRenderBaselinePreventsSelfTriggerAndDedupMatchesLevenshteinOne() {
        val ctrl = AutoRescanController(staticMs = 100, cooldownMs = 50, useNativeIfAvailable = false)
        val w = 128
        val h = 64
        val rowStride = w * 4

        val withUnderlines = makeRgbaFrame(w, h, fillLuma = 40, bx0 = 8, by0 = 48, bx1 = 120, by1 = 56, blockLuma = 220)
        var tNs = 2_000_000_000L
        ctrl.updateBaseline(withUnderlines, rowStride, 4, w, h, 0, 0, w, h, tNs)
        tNs += 150_000_000L
        val d = ctrl.processFrame(withUnderlines, rowStride, 4, w, h, 0, 0, w, h, tNs, enforceAdaptiveThrottle = false)!!
        assertEquals(RescanState.IDLE, d.state)
        assertFalse(d.shouldTriggerOcr)

        // OCR dedup tests
        assertFalse(ctrl.shouldSkipDuplicateOcr("昨日の映画はとても面白かった"))
        assertTrue("Exact duplicate skipped", ctrl.shouldSkipDuplicateOcr("昨日の映画はとても面白かった"))
        assertTrue("Whitespace-normalized duplicate skipped", ctrl.shouldSkipDuplicateOcr("昨日の映画は とても　面白かった"))
        assertTrue("Levenshtein <= 1 on >= 8 chars skipped", ctrl.shouldSkipDuplicateOcr("昨日の映画はとても面白かッた"))
        assertFalse("Different line not skipped", ctrl.shouldSkipDuplicateOcr("明日は図書館で本を借ります"))
        assertFalse("Short string diff should not dedup", AutoRescanController.isDuplicateOcrText("食べた", "食べな"))
        assertEquals(3L, ctrl.telemetrySnapshot().dedupsSkipped)
        ctrl.close()
    }

    @Test
    fun ignoresRescanWhenOverlayOverlapsCropRegion() {
        val ctrl = AutoRescanController(staticMs = 100, cooldownMs = 100, useNativeIfAvailable = false)
        val w = 128
        val h = 64
        val rowStride = w * 4
        val frame = makeRgbaFrame(w, h, fillLuma = 30)

        val crop = AutoRescanController.OverlayBox(0, 0, 100, 50)
        val popup = AutoRescanController.OverlayBox(50, 20, 120, 60)
        val disjoint = AutoRescanController.OverlayBox(110, 55, 128, 64)

        assertTrue(ctrl.hasOverlayOverlapBoxes(crop, listOf(popup)))
        assertFalse(ctrl.hasOverlayOverlapBoxes(crop, listOf(disjoint)))

        assertFalse(ctrl.checkAndPauseForOverlayOverlapBoxes(crop, listOf(disjoint)))
        assertFalse(ctrl.isPaused)

        assertTrue(ctrl.checkAndPauseForOverlayOverlapBoxes(crop, listOf(popup)))
        assertTrue(ctrl.isPaused)
        assertTrue(RescanPauseReason.OVERLAY_OVERLAP in ctrl.telemetrySnapshot().pausedReasons)
        assertNull(ctrl.processFrame(frame, rowStride, 4, w, h, crop.left, crop.top, crop.right - crop.left, crop.bottom - crop.top))

        assertFalse(ctrl.checkAndPauseForOverlayOverlapBoxes(crop, emptyList()))
        assertFalse(ctrl.isPaused)
        ctrl.close()
    }

    @Test
    fun joyconActivePausesAutoRescanAndCountsAsNonDisabledPauseReason() {
        val ctrl = AutoRescanController(staticMs = 100, cooldownMs = 100, useNativeIfAvailable = false)
        val w = 128
        val h = 64
        val rowStride = w * 4
        val frameA = makeRgbaFrame(w, h, fillLuma = 20)
        val frameB = makeRgbaFrame(w, h, fillLuma = 20, bx0 = 10, by0 = 10, bx1 = 118, by1 = 54, blockLuma = 230)

        var tNs = 1_000_000_000L
        ctrl.updateBaseline(frameA, rowStride, 4, w, h, 0, 0, w, h, tNs)
        assertFalse(ctrl.isPaused)
        assertFalse(ctrl.hasActiveNonDisabledPauseReasons())

        // DISABLED alone is NOT a non-disabled pause reason
        ctrl.setPauseReason(RescanPauseReason.DISABLED, true)
        assertTrue(ctrl.isPaused)
        assertFalse(ctrl.hasActiveNonDisabledPauseReasons())
        ctrl.setPauseReason(RescanPauseReason.DISABLED, false)

        // JOYCON_ACTIVE pauses both processFrame and detectChangeOnly
        ctrl.setPauseReason(RescanPauseReason.JOYCON_ACTIVE, true)
        assertTrue(ctrl.isPaused)
        assertTrue(ctrl.hasActiveNonDisabledPauseReasons())
        assertTrue(RescanPauseReason.JOYCON_ACTIVE in ctrl.telemetrySnapshot().pausedReasons)
        assertEquals(RescanState.PAUSED, ctrl.currentState)
        tNs += 60_000_000L
        assertNull(ctrl.processFrame(frameB, rowStride, 4, w, h, 0, 0, w, h, tNs, enforceAdaptiveThrottle = false))
        assertFalse(ctrl.detectChangeOnly(frameB, rowStride, 4, w, h, 0, 0, w, h, tNs, enforceAdaptiveThrottle = false))

        // Post-interaction baseline refresh absorbs Joycon cursor/furigana change before resuming
        tNs += 45_000_000L
        ctrl.updateBaseline(frameB, rowStride, 4, w, h, 0, 0, w, h, tNs)
        ctrl.setPauseReason(RescanPauseReason.JOYCON_ACTIVE, false)
        assertFalse(ctrl.isPaused)
        assertFalse(ctrl.hasActiveNonDisabledPauseReasons())

        tNs += 200_000_000L
        val dec = ctrl.processFrame(frameB, rowStride, 4, w, h, 0, 0, w, h, tNs, enforceAdaptiveThrottle = false)!!
        assertEquals(RescanState.IDLE, dec.state)
        assertFalse(dec.shouldTriggerOcr)
        ctrl.close()
    }

    @Test
    fun detectsVisualChangeImmediatelyRegardlessOfHighStaticMs() {
        // Large settle time (500ms) — stale pitch colours must still detect change on the very first changed frame
        val ctrl = AutoRescanController(staticMs = 500, cooldownMs = 150, useNativeIfAvailable = false)
        val w = 128
        val h = 64
        val rowStride = w * 4
        val frameA = makeRgbaFrame(w, h, fillLuma = 25)
        val frameB = makeRgbaFrame(w, h, fillLuma = 25, bx0 = 12, by0 = 12, bx1 = 116, by1 = 52, blockLuma = 235)

        var tNs = 1_000_000_000L
        val d0 = ctrl.processFrame(frameA, rowStride, 4, w, h, 0, 0, w, h, tNs, enforceAdaptiveThrottle = false)!!
        assertEquals(RescanState.IDLE, d0.state)

        // Only 16ms later (far below 500ms staticMs), first changed frame immediately reports CHANGING
        tNs += 16_000_000L
        val d1 = ctrl.processFrame(frameB, rowStride, 4, w, h, 0, 0, w, h, tNs, enforceAdaptiveThrottle = false)!!
        assertEquals(RescanState.CHANGING, d1.state)
        assertFalse("OCR must still wait for staticMs settle", d1.shouldTriggerOcr)
        ctrl.close()
    }

    @Test
    fun detectChangeOnlyWorksWhenDisabledIsSolePauseReasonAndRespectsOtherPauses() {
        val ctrl = AutoRescanController(staticMs = 500, cooldownMs = 150, useNativeIfAvailable = false)
        val w = 128
        val h = 64
        val rowStride = w * 4
        val frameA = makeRgbaFrame(w, h, fillLuma = 30)
        val frameB = makeRgbaFrame(w, h, fillLuma = 30, bx0 = 8, by0 = 8, bx1 = 120, by1 = 56, blockLuma = 240)

        ctrl.setPauseReason(RescanPauseReason.DISABLED, true)
        var tNs = 2_000_000_000L

        // Before baseline exists, change-only returns false
        assertFalse(ctrl.detectChangeOnly(frameB, rowStride, 4, w, h, 0, 0, w, h, tNs, enforceAdaptiveThrottle = false))

        // Capture post-render baseline while Auto-Rescan is OFF
        ctrl.updateBaseline(frameA, rowStride, 4, w, h, 0, 0, w, h, tNs)

        // Identical frame -> no change
        tNs += 50_000_000L
        assertFalse(ctrl.detectChangeOnly(frameA, rowStride, 4, w, h, 0, 0, w, h, tNs, enforceAdaptiveThrottle = true))

        // Throttled frame (< 40ms) returns false even if frame differs
        tNs += 10_000_000L
        assertFalse(ctrl.detectChangeOnly(frameB, rowStride, 4, w, h, 0, 0, w, h, tNs, enforceAdaptiveThrottle = true))

        // First unthrottled changed frame (>= 40ms) detects change immediately without triggering OCR
        tNs += 40_000_000L
        assertTrue(ctrl.detectChangeOnly(frameB, rowStride, 4, w, h, 0, 0, w, h, tNs, enforceAdaptiveThrottle = true))
        assertEquals(0L, ctrl.telemetrySnapshot().triggersFired)

        // Every non-DISABLED pause reason MUST block detectChangeOnly so pitch colours remain preserved
        val blockingReasons = listOf(
            RescanPauseReason.FREEZE_FRAME,
            RescanPauseReason.POPUP_OPEN,
            RescanPauseReason.JOYCON_ACTIVE,
            RescanPauseReason.DRAGGING,
            RescanPauseReason.OCR_RUNNING,
            RescanPauseReason.OWN_UI,
            RescanPauseReason.HIDDEN,
            RescanPauseReason.OVERLAY_OVERLAP,
        )
        for (reason in blockingReasons) {
            ctrl.setPauseReason(reason, true)
            assertTrue("Expected $reason to count as active non-disabled pause", ctrl.hasActiveNonDisabledPauseReasons())
            tNs += 50_000_000L
            assertFalse(
                "detectChangeOnly must return false while $reason is active",
                ctrl.detectChangeOnly(frameB, rowStride, 4, w, h, 0, 0, w, h, tNs, enforceAdaptiveThrottle = false),
            )
            ctrl.setPauseReason(reason, false)
        }

        // Once non-DISABLED pauses clear (only DISABLED remains), detectChangeOnly works again
        assertFalse(ctrl.hasActiveNonDisabledPauseReasons())
        tNs += 50_000_000L
        assertTrue(ctrl.detectChangeOnly(frameB, rowStride, 4, w, h, 0, 0, w, h, tNs, enforceAdaptiveThrottle = false))
        ctrl.close()
    }
}
