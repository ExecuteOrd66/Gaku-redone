package app.gaku.overlay

import app.gaku.capture.ReaderController
import app.gaku.model.ParsedWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

class JoyconBubbleTest {

    // ---------------------------------------------------------------------------------------------
    // 1. Circular radial puck clamping
    // ---------------------------------------------------------------------------------------------

    @Test
    fun clampPuckRadial_clampsDiagonalToExactCircleRadius() {
        val clamped = JoyconSteeringMath.clampPuckRadial(30f, 30f, 14f)
        val radius = hypot(clamped.x, clamped.y)
        assertEquals(14f, radius, 1e-3f)
        assertEquals(clamped.x, clamped.y, 1e-3f)
        assertTrue("Diagonal x must be strictly < 14 to stay inside circle", clamped.x < 10f)
    }

    @Test
    fun clampPuckRadial_preservesInteriorAndClampsCardinals() {
        val inside = JoyconSteeringMath.clampPuckRadial(5f, -6f, 14f)
        assertEquals(5f, inside.x, 1e-4f)
        assertEquals(-6f, inside.y, 1e-4f)

        val right = JoyconSteeringMath.clampPuckRadial(100f, 0f, 14f)
        assertEquals(14f, right.x, 1e-4f)
        assertEquals(0f, right.y, 1e-4f)

        val up = JoyconSteeringMath.clampPuckRadial(0f, -80f, 14f)
        assertEquals(0f, up.x, 1e-4f)
        assertEquals(-14f, up.y, 1e-4f)
    }

    // ---------------------------------------------------------------------------------------------
    // 2. Deadzone, horizontal/vertical text mapping & axis hysteresis
    // ---------------------------------------------------------------------------------------------

    @Test
    fun evaluateSteering_deadzoneProducesNoStep() {
        val res = JoyconSteeringMath.evaluateSteering(
            dx = 5f,
            dy = 5f, // hypot = 7.07 < 8
            deadzonePx = 8f,
            maxDeflectionPx = 14f,
            maxSpeedDeflectionPx = 36f,
            previousAxis = JoyconAxis.NONE,
            isVerticalText = false,
        )
        assertEquals(JoyconAxis.NONE, res.axis)
        assertNull(res.step)
    }

    @Test
    fun evaluateSteering_mapsHorizontalAndVerticalTextAxesAccurately() {
        // Horizontal text (yokogaki)
        assertEquals(
            JoyconStep(isLine = false, delta = +1),
            JoyconSteeringMath.evaluateSteering(20f, 2f, 8f, 14f, 36f, JoyconAxis.NONE, false).step,
        )
        assertEquals(
            JoyconStep(isLine = false, delta = -1),
            JoyconSteeringMath.evaluateSteering(-20f, 2f, 8f, 14f, 36f, JoyconAxis.NONE, false).step,
        )
        assertEquals(
            JoyconStep(isLine = true, delta = -1),
            JoyconSteeringMath.evaluateSteering(2f, -20f, 8f, 14f, 36f, JoyconAxis.NONE, false).step,
        )
        assertEquals(
            JoyconStep(isLine = true, delta = +1),
            JoyconSteeringMath.evaluateSteering(2f, 20f, 8f, 14f, 36f, JoyconAxis.NONE, false).step,
        )

        // Vertical text (tategaki: columns run right-to-left, words top-to-bottom)
        assertEquals(
            JoyconStep(isLine = true, delta = -1),
            JoyconSteeringMath.evaluateSteering(20f, 2f, 8f, 14f, 36f, JoyconAxis.NONE, true).step,
        )
        assertEquals(
            JoyconStep(isLine = true, delta = +1),
            JoyconSteeringMath.evaluateSteering(-20f, 2f, 8f, 14f, 36f, JoyconAxis.NONE, true).step,
        )
        assertEquals(
            JoyconStep(isLine = false, delta = -1),
            JoyconSteeringMath.evaluateSteering(2f, -20f, 8f, 14f, 36f, JoyconAxis.NONE, true).step,
        )
        assertEquals(
            JoyconStep(isLine = false, delta = +1),
            JoyconSteeringMath.evaluateSteering(2f, 20f, 8f, 14f, 36f, JoyconAxis.NONE, true).step,
        )
    }

    @Test
    fun evaluateSteering_axisHysteresisPreventsDiagonalWobbleMisfires() {
        // Already steering horizontally; slight diagonal wobble where |dy| is only 1.1x |dx| (< 1.25x)
        val wobble = JoyconSteeringMath.evaluateSteering(
            dx = 20f,
            dy = 22f,
            deadzonePx = 8f,
            maxDeflectionPx = 14f,
            maxSpeedDeflectionPx = 36f,
            previousAxis = JoyconAxis.HORIZONTAL,
            isVerticalText = false,
        )
        assertEquals(JoyconAxis.HORIZONTAL, wobble.axis)
        assertEquals(JoyconStep(isLine = false, delta = +1), wobble.step)

        // Deliberate perpendicular swing (|dy| = 26 > 20 * 1.25 = 25) switches cleanly to VERTICAL
        val switchToVert = JoyconSteeringMath.evaluateSteering(
            dx = 20f,
            dy = 26f,
            deadzonePx = 8f,
            maxDeflectionPx = 14f,
            maxSpeedDeflectionPx = 36f,
            previousAxis = JoyconAxis.HORIZONTAL,
            isVerticalText = false,
        )
        assertEquals(JoyconAxis.VERTICAL, switchToVert.axis)
        assertEquals(JoyconStep(isLine = true, delta = +1), switchToVert.step)

        // Symmetric check: vertical stays vertical on minor horizontal wobble
        val vertWobble = JoyconSteeringMath.evaluateSteering(
            dx = 22f,
            dy = -20f,
            deadzonePx = 8f,
            maxDeflectionPx = 14f,
            maxSpeedDeflectionPx = 36f,
            previousAxis = JoyconAxis.VERTICAL,
            isVerticalText = false,
        )
        assertEquals(JoyconAxis.VERTICAL, vertWobble.axis)
        assertEquals(JoyconStep(isLine = true, delta = -1), vertWobble.step)
    }

    // ---------------------------------------------------------------------------------------------
    // 3. Analog repeat cadence scaling
    // ---------------------------------------------------------------------------------------------

    @Test
    fun computeRepeatIntervalMs_scalesSmoothlyFromSlowNearDeadzoneToFastAtFullDeflection() {
        val atDeadzone = JoyconSteeringMath.computeRepeatIntervalMs(8f, 8f, 36f)
        val atMid = JoyconSteeringMath.computeRepeatIntervalMs(22f, 8f, 36f)
        val atMax = JoyconSteeringMath.computeRepeatIntervalMs(36f, 8f, 36f)
        val farBeyond = JoyconSteeringMath.computeRepeatIntervalMs(120f, 8f, 36f)

        assertEquals(JoyconSteeringMath.MAX_REPEAT_INTERVAL_MS, atDeadzone)
        assertEquals(215L, atMid)
        assertEquals(JoyconSteeringMath.MIN_REPEAT_INTERVAL_MS, atMax)
        assertEquals(JoyconSteeringMath.MIN_REPEAT_INTERVAL_MS, farBeyond)
        assertTrue(atDeadzone > atMid && atMid > atMax)
    }

    // ---------------------------------------------------------------------------------------------
    // 4. Portrait <-> Landscape normalized coordinate round-trip & clamping
    // ---------------------------------------------------------------------------------------------

    @Test
    fun positionMath_portraitLandscapeRoundTripAndRotationClamping() {
        val bubble = 192 // 64dp @ 3x
        val marginX = 12
        val marginY = 60
        val edgeInset = 36

        // Portrait 1080x2400
        assertTrue(JoyconPositionMath.isPortrait(1080, 2400))
        val portBounds = JoyconPositionMath.computeBounds(1080, 2400, bubble, marginX, marginY)
        val userPortX = 800
        val userPortY = 1500
        val portXPct = JoyconPositionMath.toNormalized(userPortX, portBounds.minX, portBounds.maxX)
        val portYPct = JoyconPositionMath.toNormalized(userPortY, portBounds.minY, portBounds.maxY)

        // Rotate to Landscape 2400x1080 (unset landscape -> uses edge default, strictly clamped)
        assertFalse(JoyconPositionMath.isPortrait(2400, 1080))
        val landBounds = JoyconPositionMath.computeBounds(2400, 1080, bubble, marginX, marginY)
        val landResolved = JoyconPositionMath.resolvePosition(
            screenW = 2400,
            screenH = 1080,
            bubbleSizePx = bubble,
            marginXPx = marginX,
            marginYPx = marginY,
            defaultEdgeInsetPx = edgeInset,
            joyconEdge = "right",
            orientXPct = -1f,
            orientYPct = -1f,
            legacyX = -1,
            legacyY = -1,
        )
        assertTrue(landResolved.x in landBounds.minX..landBounds.maxX)
        assertTrue(landResolved.y in landBounds.minY..landBounds.maxY)

        // Rotate back to Portrait 1080x2400 -> restores exact user portrait coords
        val portRestored = JoyconPositionMath.resolvePosition(
            screenW = 1080,
            screenH = 2400,
            bubbleSizePx = bubble,
            marginXPx = marginX,
            marginYPx = marginY,
            defaultEdgeInsetPx = edgeInset,
            joyconEdge = "right",
            orientXPct = portXPct,
            orientYPct = portYPct,
            legacyX = -1,
            legacyY = -1,
        )
        assertEquals(userPortX, portRestored.x)
        assertEquals(userPortY, portRestored.y)

        // Split-screen shrink in portrait still keeps bubble safely clamped inside smaller screen
        val splitBounds = JoyconPositionMath.computeBounds(540, 1200, bubble, marginX, marginY)
        val splitRestored = JoyconPositionMath.resolvePosition(
            screenW = 540,
            screenH = 1200,
            bubbleSizePx = bubble,
            marginXPx = marginX,
            marginYPx = marginY,
            defaultEdgeInsetPx = edgeInset,
            joyconEdge = "right",
            orientXPct = portXPct,
            orientYPct = portYPct,
            legacyX = -1,
            legacyY = -1,
        )
        assertTrue(splitRestored.x in splitBounds.minX..splitBounds.maxX)
        assertTrue(splitRestored.y in splitBounds.minY..splitBounds.maxY)

        // Degenerate zero-span screen (maxX == minX) handles normalization safely without NaN
        assertEquals(0f, JoyconPositionMath.toNormalized(12, 12, 12), 1e-4f)
        assertEquals(12, JoyconPositionMath.fromNormalized(0.5f, 12, 12))
    }

    @Test
    fun positionMath_migratesAndClampsLegacyAbsoluteCoords() {
        val resolved = JoyconPositionMath.resolvePosition(
            screenW = 1080,
            screenH = 2400,
            bubbleSizePx = 192,
            marginXPx = 12,
            marginYPx = 60,
            defaultEdgeInsetPx = 36,
            joyconEdge = "left",
            orientXPct = -1f,
            orientYPct = -1f,
            legacyX = 2200, // previously stranded off-screen after landscape -> portrait rotation
            legacyY = 500,
        )
        val bounds = JoyconPositionMath.computeBounds(1080, 2400, 192, 12, 60)
        assertEquals(bounds.maxX, resolved.x)
        assertEquals(500, resolved.y)
        assertNotNull(resolved.migratedXPct)
        assertNotNull(resolved.migratedYPct)
        assertEquals(1f, resolved.migratedXPct!!, 1e-4f)
    }

    // ---------------------------------------------------------------------------------------------
    // 5. Raw velocity tracker
    // ---------------------------------------------------------------------------------------------

    @Test
    fun rawVelocityTracker_computesAccurateVelocityAndZeroesAfterPause() {
        val tracker = JoyconRawVelocityTracker(windowMs = 100L)
        tracker.addSample(100f, 200f, 0L)
        tracker.addSample(120f, 200f, 16L)
        tracker.addSample(140f, 200f, 32L)
        tracker.addSample(160f, 200f, 48L)

        val vel = tracker.computeVelocityPxPerSec()
        assertEquals(1250f, vel.x, 1e-1f)
        assertEquals(0f, vel.y, 1e-1f)

        // Pausing for > 100ms before lift drops velocity to 0
        tracker.addSample(160f, 200f, 200L)
        val paused = tracker.computeVelocityPxPerSec()
        assertEquals(0f, paused.x, 1e-3f)
        assertEquals(0f, paused.y, 1e-3f)
    }

    // ---------------------------------------------------------------------------------------------
    // 6. Gesture state machine (Locked Stick, Quick Tap, Hold-to-Lift, Pin-Locked, EnterMoveMode)
    // ---------------------------------------------------------------------------------------------

    private class RecordingHost : JoyconGestureHost {
        var holdScheduledDelay: Long? = null
        var holdCancelledCount = 0
        var repeatScheduledDelay: Long? = null
        var repeatCancelledCount = 0
        var flingRunning = false
        var lastPuck = JoyconVec2(0f, 0f)
        var springToCenterCount = 0
        val steps = mutableListOf<JoyconStep>()
        var lookupCount = 0
        var moveModeEnterCount = 0
        var lastEnterHaptic = false
        var moveModeExitCount = 0
        var lastExitPersist = false
        var lastExitSettleHaptic = false
        val dragPositions = mutableListOf<Pair<Int, Int>>()
        var lastFling: JoyconVec2? = null
        val interactionEvents = mutableListOf<Boolean>()
        val eventTimeline = mutableListOf<String>()

        override fun scheduleHold(delayMs: Long) { holdScheduledDelay = delayMs }
        override fun cancelHold() { holdScheduledDelay = null; holdCancelledCount++ }
        override fun scheduleRepeat(delayMs: Long) { repeatScheduledDelay = delayMs }
        override fun cancelRepeat() { repeatScheduledDelay = null; repeatCancelledCount++ }
        override fun cancelFlingExternally(): Boolean {
            val was = flingRunning
            flingRunning = false
            return was
        }
        override fun onPuckUpdated(x: Float, y: Float) { lastPuck = JoyconVec2(x, y) }
        override fun onSpringPuckToCenter() { springToCenterCount++ }
        override fun onStep(step: JoyconStep) { steps.add(step) }
        override fun onLookupFocusedWord() {
            lookupCount++
            eventTimeline.add("lookup")
        }
        override fun onMoveModeEntered(withHaptic: Boolean) {
            moveModeEnterCount++
            lastEnterHaptic = withHaptic
        }
        override fun onMoveModeExited(persist: Boolean, withSettleHaptic: Boolean) {
            moveModeExitCount++
            lastExitPersist = persist
            lastExitSettleHaptic = withSettleHaptic
        }
        override fun onDragBubbleTo(x: Int, y: Int) { dragPositions.add(x to y) }
        override fun onStartFling(vxPxPerSec: Float, vyPxPerSec: Float) {
            flingRunning = true
            lastFling = JoyconVec2(vxPxPerSec, vyPxPerSec)
        }
        override fun onInteractionChanged(active: Boolean) {
            interactionEvents.add(active)
            eventTimeline.add("interacting:$active")
        }
    }

    private fun createMachine(host: RecordingHost) = JoyconGestureStateMachine(
        host = host,
        holdSlopPx = 6f,
        tapSlopPx = 8f,
        moveDragThresholdPx = 4f,
        deadzonePx = 8f,
        maxPuckDeflectionPx = 14f,
        maxSpeedDeflectionPx = 36f,
        flingSpeedThresholdPxPerSec = 220f,
    )

    private val testBounds = JoyconScreenBounds(minX = 4, maxX = 400, minY = 20, maxY = 800)

    @Test
    fun gestureMachine_lockedStickAllowsUnlimitedTravelAndHoldToRepeat() {
        val host = RecordingHost()
        val sm = createMachine(host)

        sm.onDown(100f, 200f, paramX = 100, paramY = 200, timeMs = 0L, pinLocked = false)
        assertEquals(450L, host.holdScheduledDelay)

        // Drag far past old 22dp hijack threshold -> MUST steer, NEVER move bubble
        sm.onMove(115f, 200f, timeMs = 20L, bounds = testBounds, isVerticalText = false)
        assertNull("Hold timer must cancel once past 6px slop", host.holdScheduledDelay)
        assertEquals(1, host.steps.size)
        assertEquals(JoyconStep(isLine = false, delta = +1), host.steps[0])
        assertNotNull(host.repeatScheduledDelay)

        // Continuing to drag far out to +80px updates repeat speed without runaway per-frame stepping
        sm.onMove(140f, 200f, timeMs = 36L, bounds = testBounds, isVerticalText = false)
        sm.onMove(180f, 200f, timeMs = 52L, bounds = testBounds, isVerticalText = false)
        assertFalse(sm.isMoveMode)
        assertTrue(host.dragPositions.isEmpty())
        assertEquals(1, host.steps.size)
        assertEquals(JoyconSteeringMath.MIN_REPEAT_INTERVAL_MS, sm.currentRepeatIntervalMs)
        assertEquals(14f, host.lastPuck.x, 1e-3f)

        // Repeat ticks fire subsequent steps cleanly
        sm.onRepeatTick()
        assertEquals(2, host.steps.size)

        // Returning inside deadzone cancels repeat; lifting after stepping does NOT trigger lookup
        sm.onMove(102f, 200f, timeMs = 200L, bounds = testBounds, isVerticalText = false)
        assertNull(host.repeatScheduledDelay)
        sm.onUp(102f, 200f, timeMs = 220L)
        assertEquals(0, host.lookupCount)
    }

    @Test
    fun gestureMachine_quickTapWithMicroJitterFiresInstantLookup() {
        val host = RecordingHost()
        val sm = createMachine(host)

        sm.onDown(100f, 200f, paramX = 100, paramY = 200, timeMs = 0L, pinLocked = false)
        // Multiple small 2px jitter frames (would previously sum > 8px and kill quick tap)
        repeat(6) { i ->
            sm.onMove(102f, 200f, timeMs = (i + 1) * 16L, bounds = testBounds, isVerticalText = false)
        }
        sm.onUp(102f, 200f, timeMs = 120L)

        assertEquals(1, host.lookupCount)
        assertFalse(sm.isMoveMode)
    }

    @Test
    fun gestureMachine_holdToLiftDragAndFlingAutoLocksOnSettle() {
        val host = RecordingHost()
        val sm = createMachine(host)

        sm.onDown(100f, 200f, paramX = 100, paramY = 200, timeMs = 0L, pinLocked = false)
        sm.onMove(102f, 201f, timeMs = 100L, bounds = testBounds, isVerticalText = false)
        sm.onHoldTimeout(currentParamX = 100, currentParamY = 200, timeMs = 450L, pinLocked = false)

        assertTrue(sm.isMoveMode)
        assertEquals(1, host.moveModeEnterCount)
        assertTrue(host.lastEnterHaptic)

        // Continuous fast drag in the same gesture -> fling on release
        sm.onMove(122f, 201f, timeMs = 466L, bounds = testBounds, isVerticalText = false)
        sm.onMove(152f, 201f, timeMs = 482L, bounds = testBounds, isVerticalText = false)
        sm.onMove(192f, 201f, timeMs = 498L, bounds = testBounds, isVerticalText = false)
        assertTrue(host.dragPositions.isNotEmpty())

        sm.onUp(192f, 201f, timeMs = 500L)
        assertNotNull("Fast release should start momentum fling", host.lastFling)
        assertTrue("Remains in move mode while flinging until settle", sm.isMoveMode)
        assertEquals(0, host.lookupCount)

        sm.onFlingSettled()
        assertFalse(sm.isMoveMode)
        assertEquals(1, host.moveModeExitCount)
        assertTrue(host.lastExitPersist)
        assertTrue(host.lastExitSettleHaptic)
    }

    @Test
    fun gestureMachine_holdToLiftWithoutDraggingCancelsSilentlyNoLookup() {
        val host = RecordingHost()
        val sm = createMachine(host)

        sm.onDown(100f, 200f, paramX = 100, paramY = 200, timeMs = 0L, pinLocked = false)
        sm.onHoldTimeout(currentParamX = 100, currentParamY = 200, timeMs = 450L, pinLocked = false)
        assertTrue(sm.isMoveMode)

        sm.onUp(101f, 200f, timeMs = 520L)
        assertFalse(sm.isMoveMode)
        assertEquals(0, host.lookupCount)
        assertFalse(host.lastExitPersist)
        assertFalse(host.lastExitSettleHaptic)
    }

    @Test
    fun gestureMachine_pinLockedDisablesHoldToMoveButAllowsExternalEnterMoveMode() {
        val host = RecordingHost()
        val sm = createMachine(host)

        // Holding stationary while pinned never schedules or enters Move Mode
        sm.onDown(100f, 200f, paramX = 100, paramY = 200, timeMs = 0L, pinLocked = true)
        assertNull(host.holdScheduledDelay)
        sm.onHoldTimeout(currentParamX = 100, currentParamY = 200, timeMs = 500L, pinLocked = true)
        assertFalse(sm.isMoveMode)
        sm.onUp(100f, 200f, timeMs = 600L)
        assertEquals(0, host.lookupCount) // elapsed >= 350ms -> not a quick tap

        // One-shot enterMoveModeExternally() works even when pinLocked = true
        sm.enterMoveModeExternally()
        assertTrue(sm.isMoveMode)

        // Quick tap while waiting cancels move mode cleanly without lookup or dragging
        sm.onDown(100f, 200f, paramX = 100, paramY = 200, timeMs = 1000L, pinLocked = true)
        sm.onMove(102f, 200f, timeMs = 1020L, bounds = testBounds, isVerticalText = false)
        sm.onUp(102f, 200f, timeMs = 1060L)
        assertFalse(sm.isMoveMode)
        assertEquals(0, host.lookupCount)
        assertTrue(host.dragPositions.isEmpty())
        assertFalse(host.lastExitPersist)
    }

    @Test
    fun gestureMachine_actionCancelNeverFiresLookupOrFling() {
        val host = RecordingHost()
        val sm = createMachine(host)

        sm.onDown(100f, 200f, paramX = 100, paramY = 200, timeMs = 0L, pinLocked = false)
        sm.onCancel()
        assertEquals(0, host.lookupCount)
        assertNull(host.lastFling)
        assertFalse(sm.touching)

        // Cancel during Move Mode cleanly exits without fling or lookup
        sm.enterMoveModeExternally()
        sm.onDown(100f, 200f, paramX = 100, paramY = 200, timeMs = 100L, pinLocked = false)
        sm.onMove(160f, 200f, timeMs = 116L, bounds = testBounds, isVerticalText = false)
        sm.onCancel()
        assertFalse(sm.isMoveMode)
        assertNull(host.lastFling)
        assertEquals(0, host.lookupCount)
        assertEquals(listOf(true, false, true, false), host.interactionEvents)
    }

    // ---------------------------------------------------------------------------------------------
    // 7. Interaction lifecycle (down / steer / hold-to-move / fling / reset), double-click & Scrim
    // ---------------------------------------------------------------------------------------------

    @Test
    fun gestureMachine_interactionLifecycleDeduplicatesAcrossHoldDragFlingAndSettle() {
        val host = RecordingHost()
        val sm = createMachine(host)
        assertFalse(sm.isInteracting)

        // Down -> hold into Move Mode -> drag -> fast release into fling -> fling settles
        sm.onDown(100f, 200f, paramX = 100, paramY = 200, timeMs = 0L, pinLocked = false)
        assertTrue(sm.isInteracting)
        assertEquals(listOf(true), host.interactionEvents)

        sm.onHoldTimeout(currentParamX = 100, currentParamY = 200, timeMs = 450L, pinLocked = false)
        assertTrue(sm.isInteracting)
        assertEquals("Hold timeout must not emit duplicate true", listOf(true), host.interactionEvents)

        sm.onMove(130f, 200f, timeMs = 466L, bounds = testBounds, isVerticalText = false)
        sm.onMove(170f, 200f, timeMs = 482L, bounds = testBounds, isVerticalText = false)
        sm.onUp(170f, 200f, timeMs = 486L)

        assertTrue("Must remain interacting while momentum fling is still running", sm.isInteracting)
        assertEquals("Must not emit false before fling settles", listOf(true), host.interactionEvents)

        sm.onFlingSettled()
        assertFalse(sm.isInteracting)
        assertEquals(listOf(true, false), host.interactionEvents)

        // Calling onFlingSettled again is a no-op (no duplicate false)
        sm.onFlingSettled()
        assertEquals(listOf(true, false), host.interactionEvents)
    }

    @Test
    fun gestureMachine_externalMoveModeAndResetAllDeduplicateInteractionTransitions() {
        val host = RecordingHost()
        val sm = createMachine(host)

        sm.enterMoveModeExternally()
        sm.enterMoveModeExternally()
        assertTrue(sm.isInteracting)
        assertEquals(listOf(true), host.interactionEvents)

        // Subsequent down while already in external move mode does not duplicate true
        sm.onDown(100f, 200f, paramX = 100, paramY = 200, timeMs = 10L, pinLocked = true)
        assertEquals(listOf(true), host.interactionEvents)

        // Temporary hide / resetAll releases interaction cleanly once
        sm.resetAll(clearMoveMode = true)
        sm.resetAll(clearMoveMode = true)
        assertFalse(sm.isInteracting)
        assertEquals(listOf(true, false), host.interactionEvents)
    }

    @Test
    fun gestureMachine_doubleTapFiresLookupBeforeClearingInteractionAndToggleMatchesPopupWord() {
        val host = RecordingHost()
        val sm = createMachine(host)

        // Tap 1 (opens popup)
        sm.onDown(100f, 200f, paramX = 100, paramY = 200, timeMs = 0L, pinLocked = false)
        sm.onUp(101f, 200f, timeMs = 70L)

        // Tap 2 (toggles popup closed)
        sm.onDown(100f, 200f, paramX = 100, paramY = 200, timeMs = 150L, pinLocked = false)
        sm.onUp(100f, 201f, timeMs = 210L)

        assertEquals(2, host.lookupCount)
        assertEquals(
            listOf(
                "interacting:true",
                "lookup",
                "interacting:false",
                "interacting:true",
                "lookup",
                "interacting:false",
            ),
            host.eventTimeline,
        )

        // Popup word carries an added "sentence" meta entry from onWordTap; toggle matching must still recognize it
        val focused = ParsedWord(surface = "食べた", start = 2, end = 5, lemma = "食べる", reading = "たべる")
        val shownInPopup = focused.copy(meta = mapOf("sentence" to "りんごを食べた。"))
        val differentWord = ParsedWord(surface = "りんご", start = 0, end = 3, lemma = "りんご", reading = "りんご")

        assertTrue(ReaderController.isSamePopupWord(shownInPopup, focused))
        assertTrue(ReaderController.isSamePopupWord(focused.copy(start = 10, end = 13), focused))
        assertFalse(ReaderController.isSamePopupWord(shownInPopup, differentWord))
        assertFalse(ReaderController.isSamePopupWord(null, focused))
    }

    @Test
    fun scrimHitRouter_prioritizesJoyconOverOverlappingCaptureWindowAndOutsideTap() {
        // Joycon sits directly ON TOP of CaptureWindow (overlap region: x=[100..200], y=[100..200])
        assertEquals(
            "Touch inside overlapping Joycon must route to JOYCON, never CAPTURE",
            ScrimTouchTarget.JOYCON,
            ScrimHitRouter.resolveTarget(
                rawX = 150, rawY = 150,
                joyconLeft = 100, joyconTop = 100, joyconRight = 220, joyconBottom = 220, joyconAttached = true,
                captureLeft = 50, captureTop = 80, captureRight = 500, captureBottom = 300, captureAttached = true,
            ),
        )

        // Joycon sits OUTSIDE CaptureWindow -> touch on Joycon still routes to JOYCON, never OUTSIDE
        assertEquals(
            "Touch on Joycon outside CaptureWindow must route to JOYCON, never OUTSIDE",
            ScrimTouchTarget.JOYCON,
            ScrimHitRouter.resolveTarget(
                rawX = 750, rawY = 650,
                joyconLeft = 700, joyconTop = 600, joyconRight = 820, joyconBottom = 720, joyconAttached = true,
                captureLeft = 50, captureTop = 80, captureRight = 500, captureBottom = 300, captureAttached = true,
            ),
        )

        // Touch inside CaptureWindow away from Joycon routes to CAPTURE
        assertEquals(
            ScrimTouchTarget.CAPTURE,
            ScrimHitRouter.resolveTarget(
                rawX = 350, rawY = 150,
                joyconLeft = 100, joyconTop = 100, joyconRight = 220, joyconBottom = 220, joyconAttached = true,
                captureLeft = 50, captureTop = 80, captureRight = 500, captureBottom = 300, captureAttached = true,
            ),
        )

        // Detached Joycon never intercepts touches destined for CaptureWindow
        assertEquals(
            ScrimTouchTarget.CAPTURE,
            ScrimHitRouter.resolveTarget(
                rawX = 150, rawY = 150,
                joyconLeft = 100, joyconTop = 100, joyconRight = 220, joyconBottom = 220, joyconAttached = false,
                captureLeft = 50, captureTop = 80, captureRight = 500, captureBottom = 300, captureAttached = true,
            ),
        )

        // Touch outside both Joycon and CaptureWindow routes to OUTSIDE (closes popups)
        assertEquals(
            ScrimTouchTarget.OUTSIDE,
            ScrimHitRouter.resolveTarget(
                rawX = 10, rawY = 10,
                joyconLeft = 700, joyconTop = 600, joyconRight = 820, joyconBottom = 720, joyconAttached = true,
                captureLeft = 50, captureTop = 80, captureRight = 500, captureBottom = 300, captureAttached = true,
            ),
        )
    }
}
