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
}
