package app.gaku.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.Toast
import app.gaku.Settings
import app.gaku.ui.Palette
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

interface JoyconBubbleCallbacks {
    fun onStepLine(delta: Int)
    fun onStepWord(delta: Int)
    fun onLookupFocusedWord()
    fun onInteractionChanged(active: Boolean) {}
}

// -----------------------------------------------------------------------------------------------
// Pure Kotlin helpers (JVM unit-testable without Android dependencies)
// -----------------------------------------------------------------------------------------------

internal data class JoyconVec2(val x: Float, val y: Float)

internal enum class JoyconAxis { NONE, HORIZONTAL, VERTICAL }

internal data class JoyconStep(val isLine: Boolean, val delta: Int)

internal data class JoyconSteeringResult(
    val puck: JoyconVec2,
    val axis: JoyconAxis,
    val step: JoyconStep?,
    val repeatIntervalMs: Long,
)

internal object JoyconSteeringMath {
    const val MAX_PUCK_DEFLECTION_DP = 14f
    const val DEADZONE_DP = 8f
    const val MAX_SPEED_DEFLECTION_DP = 36f
    const val AXIS_HYSTERESIS_RATIO = 1.25f
    const val MAX_REPEAT_INTERVAL_MS = 320L
    const val MIN_REPEAT_INTERVAL_MS = 110L

    /** Circularly clamps puck offset `(dx, dy)` within a circle of radius [maxDeflectionPx]. */
    fun clampPuckRadial(dx: Float, dy: Float, maxDeflectionPx: Float): JoyconVec2 {
        if (maxDeflectionPx <= 0f) return JoyconVec2(0f, 0f)
        val dist = hypot(dx, dy)
        if (dist <= maxDeflectionPx || dist == 0f) return JoyconVec2(dx, dy)
        val scale = maxDeflectionPx / dist
        return JoyconVec2(dx * scale, dy * scale)
    }

    /** Scales repeat cadence smoothly from [maxIntervalMs] near deadzone down to [minIntervalMs] at full deflection. */
    fun computeRepeatIntervalMs(
        distPx: Float,
        deadzonePx: Float,
        maxSpeedDeflectionPx: Float,
        maxIntervalMs: Long = MAX_REPEAT_INTERVAL_MS,
        minIntervalMs: Long = MIN_REPEAT_INTERVAL_MS,
    ): Long {
        val span = max(1f, maxSpeedDeflectionPx - deadzonePx)
        val t = ((distPx - deadzonePx) / span).coerceIn(0f, 1f)
        return (maxIntervalMs - (maxIntervalMs - minIntervalMs) * t).roundToLong()
            .coerceIn(minIntervalMs, maxIntervalMs)
    }

    /**
     * Evaluates joystick deflection `(dx, dy)` against [deadzonePx], applies dominant-axis hysteresis
     * to prevent perpendicular misfires on diagonal wobble, and maps horizontal/vertical text axes.
     */
    fun evaluateSteering(
        dx: Float,
        dy: Float,
        deadzonePx: Float,
        maxDeflectionPx: Float,
        maxSpeedDeflectionPx: Float,
        previousAxis: JoyconAxis,
        isVerticalText: Boolean,
    ): JoyconSteeringResult {
        val puck = clampPuckRadial(dx, dy, maxDeflectionPx)
        val dist = hypot(dx, dy)
        if (dist < deadzonePx) {
            return JoyconSteeringResult(
                puck = puck,
                axis = JoyconAxis.NONE,
                step = null,
                repeatIntervalMs = MAX_REPEAT_INTERVAL_MS,
            )
        }

        val ax = abs(dx)
        val ay = abs(dy)
        val axis = when (previousAxis) {
            JoyconAxis.NONE -> if (ax >= ay) JoyconAxis.HORIZONTAL else JoyconAxis.VERTICAL
            JoyconAxis.HORIZONTAL -> if (ay > ax * AXIS_HYSTERESIS_RATIO) JoyconAxis.VERTICAL else JoyconAxis.HORIZONTAL
            JoyconAxis.VERTICAL -> if (ax > ay * AXIS_HYSTERESIS_RATIO) JoyconAxis.HORIZONTAL else JoyconAxis.VERTICAL
        }

        val step = when (axis) {
            JoyconAxis.VERTICAL -> {
                val delta = if (dy < 0f) -1 else +1
                if (isVerticalText) JoyconStep(isLine = false, delta = delta)
                else JoyconStep(isLine = true, delta = delta)
            }
            JoyconAxis.HORIZONTAL -> {
                if (dx >= 0f) {
                    if (isVerticalText) JoyconStep(isLine = true, delta = -1)
                    else JoyconStep(isLine = false, delta = +1)
                } else {
                    if (isVerticalText) JoyconStep(isLine = true, delta = +1)
                    else JoyconStep(isLine = false, delta = -1)
                }
            }
            JoyconAxis.NONE -> null
        }

        val repeatMs = computeRepeatIntervalMs(dist, deadzonePx, maxSpeedDeflectionPx)
        return JoyconSteeringResult(puck = puck, axis = axis, step = step, repeatIntervalMs = repeatMs)
    }
}

internal data class JoyconScreenBounds(
    val minX: Int,
    val maxX: Int,
    val minY: Int,
    val maxY: Int,
)

internal data class JoyconResolvedPosition(
    val x: Int,
    val y: Int,
    val migratedXPct: Float?,
    val migratedYPct: Float?,
)

internal object JoyconPositionMath {
    const val MARGIN_X_DP = 4f
    const val MARGIN_Y_DP = 20f
    const val DEFAULT_EDGE_INSET_DP = 12f
    const val DEFAULT_Y_FRACTION = 0.65f

    fun isPortrait(screenW: Int, screenH: Int): Boolean = screenW < screenH

    fun computeBounds(
        screenW: Int,
        screenH: Int,
        bubbleSizePx: Int,
        marginXPx: Int,
        marginYPx: Int,
    ): JoyconScreenBounds {
        val minX = marginXPx
        val maxX = max(minX, screenW - bubbleSizePx - marginXPx)
        val minY = marginYPx
        val maxY = max(minY, screenH - bubbleSizePx - marginYPx)
        return JoyconScreenBounds(minX = minX, maxX = maxX, minY = minY, maxY = maxY)
    }

    fun toNormalized(posPx: Int, minPx: Int, maxPx: Int): Float {
        val span = maxPx - minPx
        if (span <= 0) return 0f
        return ((posPx - minPx).toFloat() / span.toFloat()).coerceIn(0f, 1f)
    }

    fun fromNormalized(pct: Float, minPx: Int, maxPx: Int): Int {
        val span = maxPx - minPx
        if (span <= 0) return minPx
        return (minPx + pct.coerceIn(0f, 1f) * span).roundToInt().coerceIn(minPx, maxPx)
    }

    fun resolvePosition(
        screenW: Int,
        screenH: Int,
        bubbleSizePx: Int,
        marginXPx: Int,
        marginYPx: Int,
        defaultEdgeInsetPx: Int,
        joyconEdge: String,
        orientXPct: Float,
        orientYPct: Float,
        legacyX: Int,
        legacyY: Int,
    ): JoyconResolvedPosition {
        val bounds = computeBounds(screenW, screenH, bubbleSizePx, marginXPx, marginYPx)
        if (orientXPct >= 0f && orientYPct >= 0f) {
            return JoyconResolvedPosition(
                x = fromNormalized(orientXPct, bounds.minX, bounds.maxX),
                y = fromNormalized(orientYPct, bounds.minY, bounds.maxY),
                migratedXPct = null,
                migratedYPct = null,
            )
        }
        if (legacyX >= 0 && legacyY >= 0) {
            val clampedX = legacyX.coerceIn(bounds.minX, bounds.maxX)
            val clampedY = legacyY.coerceIn(bounds.minY, bounds.maxY)
            return JoyconResolvedPosition(
                x = clampedX,
                y = clampedY,
                migratedXPct = toNormalized(clampedX, bounds.minX, bounds.maxX),
                migratedYPct = toNormalized(clampedY, bounds.minY, bounds.maxY),
            )
        }
        val defaultX = if (joyconEdge == "left") {
            defaultEdgeInsetPx
        } else {
            max(defaultEdgeInsetPx, screenW - bubbleSizePx - defaultEdgeInsetPx)
        }
        val defaultY = (screenH * DEFAULT_Y_FRACTION).toInt()
        return JoyconResolvedPosition(
            x = defaultX.coerceIn(bounds.minX, bounds.maxX),
            y = defaultY.coerceIn(bounds.minY, bounds.maxY),
            migratedXPct = null,
            migratedYPct = null,
        )
    }
}

/**
 * Computes screen-space pointer velocity from raw `(rawX, rawY, eventTime)` samples.
 * Avoids Android `VelocityTracker` view-local coordinate skew while `WindowManager.updateViewLayout`
 * moves the overlay window underneath the user's finger.
 */
internal class JoyconRawVelocityTracker(
    private val windowMs: Long = 100L,
    private val maxSamples: Int = 16,
) {
    private val xs = FloatArray(maxSamples)
    private val ys = FloatArray(maxSamples)
    private val ts = LongArray(maxSamples)
    private var count = 0
    private var head = 0

    fun reset() {
        count = 0
        head = 0
    }

    fun addSample(rawX: Float, rawY: Float, timeMs: Long) {
        if (count > 0) {
            val lastIdx = (head - 1 + maxSamples) % maxSamples
            if (timeMs <= ts[lastIdx]) {
                xs[lastIdx] = rawX
                ys[lastIdx] = rawY
                ts[lastIdx] = timeMs
                return
            }
        }
        xs[head] = rawX
        ys[head] = rawY
        ts[head] = timeMs
        head = (head + 1) % maxSamples
        if (count < maxSamples) count++
    }

    fun computeVelocityPxPerSec(): JoyconVec2 {
        if (count < 2) return JoyconVec2(0f, 0f)
        val latestIdx = (head - 1 + maxSamples) % maxSamples
        val latestTime = ts[latestIdx]

        var n = 0
        var sumT = 0.0
        var sumX = 0.0
        var sumY = 0.0
        var oldestTime = latestTime

        for (i in 0 until count) {
            val idx = (head - 1 - i + maxSamples) % maxSamples
            val dtFromLatest = latestTime - ts[idx]
            if (dtFromLatest > windowMs) break
            val tRel = -dtFromLatest.toDouble()
            sumT += tRel
            sumX += xs[idx].toDouble()
            sumY += ys[idx].toDouble()
            oldestTime = ts[idx]
            n++
        }

        if (n < 2 || latestTime - oldestTime < 5L) return JoyconVec2(0f, 0f)

        val meanT = sumT / n
        val meanX = sumX / n
        val meanY = sumY / n

        var sumTT = 0.0
        var sumTX = 0.0
        var sumTY = 0.0

        for (i in 0 until n) {
            val idx = (head - 1 - i + maxSamples) % maxSamples
            val dt = -(latestTime - ts[idx]).toDouble() - meanT
            sumTT += dt * dt
            sumTX += dt * (xs[idx].toDouble() - meanX)
            sumTY += dt * (ys[idx].toDouble() - meanY)
        }

        if (sumTT < 1.0) return JoyconVec2(0f, 0f)
        val vx = ((sumTX / sumTT) * 1000.0).toFloat()
        val vy = ((sumTY / sumTT) * 1000.0).toFloat()
        return JoyconVec2(vx, vy)
    }
}

internal interface JoyconGestureHost {
    fun scheduleHold(delayMs: Long)
    fun cancelHold()
    fun scheduleRepeat(delayMs: Long)
    fun cancelRepeat()
    fun cancelFlingExternally(): Boolean
    fun onPuckUpdated(x: Float, y: Float)
    fun onSpringPuckToCenter()
    fun onStep(step: JoyconStep)
    fun onLookupFocusedWord()
    fun onMoveModeEntered(withHaptic: Boolean)
    fun onMoveModeExited(persist: Boolean, withSettleHaptic: Boolean)
    fun onDragBubbleTo(x: Int, y: Int)
    fun onStartFling(vxPxPerSec: Float, vyPxPerSec: Float)
    fun onInteractionChanged(active: Boolean) {}
}

/**
 * Pure Kotlin touch & mode state machine for [JoyconBubble].
 *
 * Default state is Locked Stick (`isMoveMode == false`):
 * - Immediate drag anywhere on the 64dp bubble steers lines/words with unlimited thumb travel.
 * - Quick tap (`< 8dp` max displacement, `< 350ms`, no steps, not in move mode) triggers instant lookup.
 * - Stationary hold (`450ms` within `6dp` slop, unless `pinLocked`) enters Move/Fling mode in the same
 *   continuous gesture; releasing settles and auto-locks.
 * - One-shot [enterMoveModeExternally] enters Move/Fling mode waiting for drag/fling or tap-to-cancel.
 */
internal class JoyconGestureStateMachine(
    private val host: JoyconGestureHost,
    private val holdSlopPx: Float,
    private val tapSlopPx: Float,
    private val moveDragThresholdPx: Float,
    private val deadzonePx: Float,
    private val maxPuckDeflectionPx: Float,
    private val maxSpeedDeflectionPx: Float,
    private val flingSpeedThresholdPxPerSec: Float,
    private val tapTimeoutMs: Long = 350L,
    private val holdTimeoutMs: Long = 450L,
) {
    var isMoveMode: Boolean = false; private set
    var touching: Boolean = false; private set
    var currentRepeatIntervalMs: Long = JoyconSteeringMath.MAX_REPEAT_INTERVAL_MS; private set

    val isInteracting: Boolean get() = touching || isMoveMode
    private var lastNotifiedInteracting = false

    private var moveModeTriggeredThisGesture = false
    private var hasMovedInMoveMode = false
    private var hasSteppedThisGesture = false
    private var holdPending = false

    private var steeringAxis = JoyconAxis.NONE
    private var activeStep: JoyconStep? = null

    private var touchDownRawX = 0f
    private var touchDownRawY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var touchStartParamX = 0
    private var touchStartParamY = 0
    private var touchStartTimeMs = 0L
    private var maxDistPx = 0f

    private val rawVelocity = JoyconRawVelocityTracker()

    private fun syncInteractionState() {
        val now = isInteracting
        if (now != lastNotifiedInteracting) {
            lastNotifiedInteracting = now
            host.onInteractionChanged(now)
        }
    }

    fun enterMoveModeExternally() {
        host.cancelHold()
        host.cancelRepeat()
        host.cancelFlingExternally()
        holdPending = false
        steeringAxis = JoyconAxis.NONE
        activeStep = null
        moveModeTriggeredThisGesture = false
        hasMovedInMoveMode = false
        val wasMoveMode = isMoveMode
        isMoveMode = true
        syncInteractionState()
        host.onSpringPuckToCenter()
        host.onMoveModeEntered(withHaptic = !wasMoveMode)
    }

    fun onDown(
        rawX: Float,
        rawY: Float,
        paramX: Int,
        paramY: Int,
        timeMs: Long,
        pinLocked: Boolean,
    ) {
        val caughtFling = host.cancelFlingExternally()
        host.cancelHold()
        host.cancelRepeat()

        touching = true
        syncInteractionState()
        moveModeTriggeredThisGesture = false
        hasMovedInMoveMode = caughtFling
        hasSteppedThisGesture = false
        steeringAxis = JoyconAxis.NONE
        activeStep = null
        currentRepeatIntervalMs = JoyconSteeringMath.MAX_REPEAT_INTERVAL_MS

        touchDownRawX = rawX
        touchDownRawY = rawY
        lastRawX = rawX
        lastRawY = rawY
        touchStartParamX = paramX
        touchStartParamY = paramY
        touchStartTimeMs = timeMs
        maxDistPx = 0f

        rawVelocity.reset()
        rawVelocity.addSample(rawX, rawY, timeMs)

        if (!isMoveMode && !pinLocked) {
            holdPending = true
            host.scheduleHold(holdTimeoutMs)
        } else {
            holdPending = false
        }
    }

    fun onHoldTimeout(currentParamX: Int, currentParamY: Int, timeMs: Long, pinLocked: Boolean) {
        if (!holdPending || !touching || isMoveMode || pinLocked || maxDistPx > holdSlopPx) return
        holdPending = false
        host.cancelRepeat()
        steeringAxis = JoyconAxis.NONE
        activeStep = null

        isMoveMode = true
        moveModeTriggeredThisGesture = true
        hasMovedInMoveMode = false

        // Re-anchor to current finger location so the bubble lifts without jumping
        touchDownRawX = lastRawX
        touchDownRawY = lastRawY
        touchStartParamX = currentParamX
        touchStartParamY = currentParamY
        rawVelocity.reset()
        rawVelocity.addSample(lastRawX, lastRawY, timeMs)

        host.onSpringPuckToCenter()
        host.onMoveModeEntered(withHaptic = true)
    }

    fun onMove(
        rawX: Float,
        rawY: Float,
        timeMs: Long,
        bounds: JoyconScreenBounds,
        isVerticalText: Boolean,
    ) {
        if (!touching) return
        lastRawX = rawX
        lastRawY = rawY

        val dx = rawX - touchDownRawX
        val dy = rawY - touchDownRawY
        val dist = hypot(dx, dy)
        if (dist > maxDistPx) maxDistPx = dist

        if (isMoveMode) {
            rawVelocity.addSample(rawX, rawY, timeMs)
            if (!hasMovedInMoveMode && dist > moveDragThresholdPx) {
                hasMovedInMoveMode = true
            }
            if (hasMovedInMoveMode) {
                val nextX = (touchStartParamX + dx).roundToInt().coerceIn(bounds.minX, bounds.maxX)
                val nextY = (touchStartParamY + dy).roundToInt().coerceIn(bounds.minY, bounds.maxY)
                host.onDragBubbleTo(nextX, nextY)
            }
            return
        }

        if (holdPending && dist > holdSlopPx) {
            holdPending = false
            host.cancelHold()
        }

        val steering = JoyconSteeringMath.evaluateSteering(
            dx = dx,
            dy = dy,
            deadzonePx = deadzonePx,
            maxDeflectionPx = maxPuckDeflectionPx,
            maxSpeedDeflectionPx = maxSpeedDeflectionPx,
            previousAxis = steeringAxis,
            isVerticalText = isVerticalText,
        )
        steeringAxis = steering.axis
        currentRepeatIntervalMs = steering.repeatIntervalMs
        host.onPuckUpdated(steering.puck.x, steering.puck.y)

        val step = steering.step
        if (step == null) {
            if (activeStep != null) {
                activeStep = null
                host.cancelRepeat()
            }
        } else if (step != activeStep) {
            activeStep = step
            hasSteppedThisGesture = true
            host.cancelRepeat()
            host.onStep(step)
            host.scheduleRepeat(currentRepeatIntervalMs)
        }
    }

    fun onRepeatTick() {
        val step = activeStep
        if (!touching || isMoveMode || step == null) {
            host.cancelRepeat()
            return
        }
        hasSteppedThisGesture = true
        host.onStep(step)
        host.scheduleRepeat(currentRepeatIntervalMs)
    }

    fun onUp(rawX: Float, rawY: Float, timeMs: Long) {
        if (!touching) return
        host.cancelHold()
        host.cancelRepeat()
        holdPending = false
        touching = false
        steeringAxis = JoyconAxis.NONE
        activeStep = null

        val elapsed = timeMs - touchStartTimeMs
        host.onSpringPuckToCenter()

        if (isMoveMode) {
            if (hasMovedInMoveMode) {
                rawVelocity.addSample(rawX, rawY, timeMs)
                val vel = rawVelocity.computeVelocityPxPerSec()
                if (hypot(vel.x, vel.y) > flingSpeedThresholdPxPerSec) {
                    host.onStartFling(vel.x, vel.y)
                } else {
                    isMoveMode = false
                    hasMovedInMoveMode = false
                    host.onMoveModeExited(persist = true, withSettleHaptic = true)
                }
            } else {
                isMoveMode = false
                host.onMoveModeExited(persist = false, withSettleHaptic = false)
            }
            syncInteractionState()
            return
        }

        if (!moveModeTriggeredThisGesture && !hasSteppedThisGesture && maxDistPx < tapSlopPx && elapsed < tapTimeoutMs) {
            host.onLookupFocusedWord()
        }
        syncInteractionState()
    }

    fun onCancel() {
        host.cancelHold()
        host.cancelRepeat()
        host.cancelFlingExternally()
        holdPending = false
        touching = false
        steeringAxis = JoyconAxis.NONE
        activeStep = null
        host.onSpringPuckToCenter()

        if (isMoveMode) {
            val shouldPersist = hasMovedInMoveMode
            isMoveMode = false
            hasMovedInMoveMode = false
            host.onMoveModeExited(persist = shouldPersist, withSettleHaptic = false)
        }
        syncInteractionState()
    }

    fun onFlingSettled() {
        if (!isMoveMode) {
            syncInteractionState()
            return
        }
        isMoveMode = false
        hasMovedInMoveMode = false
        host.onMoveModeExited(persist = true, withSettleHaptic = true)
        syncInteractionState()
    }

    fun resetAll(clearMoveMode: Boolean = true) {
        host.cancelHold()
        host.cancelRepeat()
        host.cancelFlingExternally()
        holdPending = false
        touching = false
        steeringAxis = JoyconAxis.NONE
        activeStep = null
        hasSteppedThisGesture = false
        moveModeTriggeredThisGesture = false
        if (clearMoveMode && isMoveMode) {
            isMoveMode = false
            hasMovedInMoveMode = false
            host.onMoveModeExited(persist = false, withSettleHaptic = false)
        }
        syncInteractionState()
    }
}

/**
 * Independent floating thumb joystick bubble with Locked-Stick default and Hold-to-Lift & Fling.
 *
 * Controls:
 * - **Locked Stick (default)**:
 *   - Drag anywhere on the 64dp pad: Circular analog steering with smooth hold-to-repeat cadence
 *     (vertical = line / horizontal = word; axes adapt automatically for tategaki)
 *   - Quick tap: Instant `<1ms` dictionary lookup of the currently focused word
 * - **Move / Fling Mode**:
 *   - Hold stationary ~450ms (unless pinned via Settings) or tap `✥ Move` in the expanded toolbar
 *   - Drag or fling with momentum physics + elastic edge bounces; auto-locks on settle
 */
class JoyconBubble(
    private val ctx: Context,
    private val settings: Settings,
    private val callbacks: JoyconBubbleCallbacks,
) {
    private val wm = ctx.getSystemService(WindowManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())

    val bubbleSize = ctx.dpi(64) // 64dp diameter floating bubble
    private val radius = bubbleSize / 2f
    // Leave 3.5dp inset so 1.08x Move Mode scale + 2dp dashed stroke stay cleanly inside the 64dp Surface
    private val circleRadius = radius - ctx.dp(3.5f)
    private val puckRadius = ctx.dp(12f)
    private val maxPuckDeflection = ctx.dp(JoyconSteeringMath.MAX_PUCK_DEFLECTION_DP)

    private val marginXPx = ctx.dpi(JoyconPositionMath.MARGIN_X_DP.toInt())
    private val marginYPx = ctx.dpi(JoyconPositionMath.MARGIN_Y_DP.toInt())
    private val defaultEdgeInsetPx = ctx.dpi(JoyconPositionMath.DEFAULT_EDGE_INSET_DP.toInt())

    private val params = Overlay.params(bubbleSize, bubbleSize)
    private var visible = false
    private var isTemporarilyHidden = false

    // Visual & line state
    private var puckX = 0f
    private var puckY = 0f
    private var isVerticalText = false
    private var totalLines = 1
    private var currentActiveLine = 1

    // Animators
    private var flingAnimator: ValueAnimator? = null
    private var flingCancelledExternally = false
    private var springAnimator: ValueAnimator? = null

    // Paints
    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xDD12141C.toInt() // Sleek dark glassmorphism
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = ctx.dp(1.2f)
        color = 0xB0282C3D.toInt()
    }

    private val moveBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = ctx.dp(2f)
        color = Palette.KIN
        pathEffect = DashPathEffect(floatArrayOf(ctx.dp(5f), ctx.dp(3.5f)), 0f)
    }

    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Palette.NIGHT_INK_2
        textSize = ctx.dp(8.5f)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }

    private val puckPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xEE1E2230.toInt()
    }

    private val puckStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = ctx.dp(1.5f)
        color = Palette.MATCHA
    }

    private val puckIconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Palette.MATCHA
        textSize = ctx.dp(11.5f)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }

    private val lineBadgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Palette.NIGHT_INK
        textSize = ctx.dp(8f)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }

    private val lineBadgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xEE1A1E2B.toInt()
    }

    private val lineBadgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = ctx.dp(0.8f)
        color = 0xB03A4058.toInt()
    }

    private val badgeRect = RectF()
    private val gestureExclusionRects = listOf(Rect())

    private val holdRunnable: Runnable = Runnable {
        gesture.onHoldTimeout(
            currentParamX = params.x,
            currentParamY = params.y,
            timeMs = SystemClock.uptimeMillis(),
            pinLocked = settings.joyconPinLocked,
        )
    }

    private val repeatRunnable: Runnable = Runnable {
        gesture.onRepeatTick()
    }

    private val gestureHost: JoyconGestureHost = object : JoyconGestureHost {
        override fun scheduleHold(delayMs: Long) {
            mainHandler.removeCallbacks(holdRunnable)
            mainHandler.postDelayed(holdRunnable, delayMs)
        }

        override fun cancelHold() {
            mainHandler.removeCallbacks(holdRunnable)
        }

        override fun scheduleRepeat(delayMs: Long) {
            mainHandler.removeCallbacks(repeatRunnable)
            mainHandler.postDelayed(repeatRunnable, delayMs)
        }

        override fun cancelRepeat() {
            mainHandler.removeCallbacks(repeatRunnable)
        }

        override fun cancelFlingExternally(): Boolean {
            val anim = flingAnimator ?: return false
            val wasRunning = anim.isRunning
            flingCancelledExternally = true
            anim.cancel()
            flingAnimator = null
            flingCancelledExternally = false
            return wasRunning
        }

        override fun onPuckUpdated(x: Float, y: Float) {
            puckX = x
            puckY = y
            view.invalidate()
        }

        override fun onSpringPuckToCenter() {
            springPuckToCenter()
        }

        override fun onStep(step: JoyconStep) {
            if (step.isLine) callbacks.onStepLine(step.delta) else callbacks.onStepWord(step.delta)
        }

        override fun onLookupFocusedWord() {
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            callbacks.onLookupFocusedWord()
        }

        override fun onMoveModeEntered(withHaptic: Boolean) {
            if (withHaptic) {
                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            }
            view.animate().scaleX(1.08f).scaleY(1.08f).setDuration(100).start()
            view.invalidate()
        }

        override fun onMoveModeExited(persist: Boolean, withSettleHaptic: Boolean) {
            if (persist) {
                persistPosition()
            }
            if (withSettleHaptic) {
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
            view.animate().scaleX(1f).scaleY(1f).setDuration(100).start()
            view.invalidate()
        }

        override fun onDragBubbleTo(x: Int, y: Int) {
            params.x = x
            params.y = y
            Overlay.update(wm, view, params)
        }

        override fun onStartFling(vxPxPerSec: Float, vyPxPerSec: Float) {
            startMomentumFling(vxPxPerSec, vyPxPerSec)
            syncInteractionCallback()
        }

        override fun onInteractionChanged(active: Boolean) {
            syncInteractionCallback()
        }
    }

    private val gesture: JoyconGestureStateMachine = JoyconGestureStateMachine(
        host = gestureHost,
        holdSlopPx = ctx.dp(6f),
        tapSlopPx = ctx.dp(JoyconSteeringMath.DEADZONE_DP),
        moveDragThresholdPx = ctx.dp(4f),
        deadzonePx = ctx.dp(JoyconSteeringMath.DEADZONE_DP),
        maxPuckDeflectionPx = maxPuckDeflection,
        maxSpeedDeflectionPx = ctx.dp(JoyconSteeringMath.MAX_SPEED_DEFLECTION_DP),
        flingSpeedThresholdPxPerSec = ctx.dp(220f),
    )

    private var lastReportedInteracting = false

    val isInteracting: Boolean
        get() = gesture.touching || gesture.isMoveMode || flingAnimator?.isRunning == true

    private fun syncInteractionCallback() {
        val active = isInteracting
        if (active != lastReportedInteracting) {
            lastReportedInteracting = active
            callbacks.onInteractionChanged(active)
        }
    }

    fun screenRect(): Rect = if (view.isAttachedToWindow) Overlay.screenRect(view) else Rect()

    val view: View = object : View(ctx) {
        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            super.onLayout(changed, left, top, right, bottom)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                gestureExclusionRects[0].set(0, 0, right - left, bottom - top)
                systemGestureExclusionRects = gestureExclusionRects
            }
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = circleRadius
            val inMoveMode = gesture.isMoveMode
            val isTouching = gesture.touching

            // Base glassmorphic circle
            basePaint.color = if (inMoveMode) 0xE8181B26.toInt() else 0xDD12141C.toInt()
            canvas.drawCircle(cx, cy, r, basePaint)
            if (inMoveMode) {
                canvas.drawCircle(cx, cy, r, moveBorderPaint)
            } else {
                borderPaint.color = if (isTouching) 0xCC3A4058.toInt() else 0xB0282C3D.toInt()
                canvas.drawCircle(cx, cy, r, borderPaint)
            }

            // Directional markers (▲ ▼ ◀ ▶) — dimmed in Move Mode; top ▲ shifts down when L#/# pill is shown
            val showLineBadge = !inMoveMode && totalLines > 1
            val markerDist = r * 0.72f
            val markerCenterOffset = -(markerPaint.ascent() + markerPaint.descent()) / 2f
            markerPaint.alpha = when {
                inMoveMode -> 55
                isTouching -> 220
                else -> 135
            }
            val topMarkerCy = if (showLineBadge) ctx.dp(15.2f) else cy - markerDist
            canvas.drawText("▲", cx, topMarkerCy + markerCenterOffset, markerPaint)
            canvas.drawText("▼", cx, cy + markerDist + markerCenterOffset, markerPaint)
            canvas.drawText("◀", cx - markerDist, cy + markerCenterOffset, markerPaint)
            canvas.drawText("▶", cx + markerDist, cy + markerCenterOffset, markerPaint)

            // Line indicator pill tucked cleanly along the top edge (never collides with ▲)
            if (showLineBadge) {
                val badgeText = "L$currentActiveLine/$totalLines"
                val textW = lineBadgePaint.measureText(badgeText)
                val bw = textW + ctx.dp(6f)
                val bh = ctx.dp(10f)
                val top = ctx.dp(0.5f)
                badgeRect.set(cx - bw / 2f, top, cx + bw / 2f, top + bh)
                val corner = ctx.dp(3.5f)
                canvas.drawRoundRect(badgeRect, corner, corner, lineBadgeBgPaint)
                canvas.drawRoundRect(badgeRect, corner, corner, lineBadgeStrokePaint)
                val badgeCenterOffset = -(lineBadgePaint.ascent() + lineBadgePaint.descent()) / 2f
                canvas.drawText(badgeText, cx, badgeRect.centerY() + badgeCenterOffset, lineBadgePaint)
            }

            // Spring-loaded center puck
            val px = if (inMoveMode) cx else cx + puckX
            val py = if (inMoveMode) cy else cy + puckY
            puckPaint.color = if (isTouching || inMoveMode) 0xFF232838.toInt() else 0xEE1E2230.toInt()
            puckStrokePaint.color = if (inMoveMode) Palette.KIN else Palette.MATCHA
            puckIconPaint.color = if (inMoveMode) Palette.KIN else Palette.MATCHA
            puckIconPaint.textSize = if (inMoveMode) ctx.dp(12.5f) else ctx.dp(11.5f)
            canvas.drawCircle(px, py, puckRadius, puckPaint)
            canvas.drawCircle(px, py, puckRadius, puckStrokePaint)
            val iconCenterOffset = -(puckIconPaint.ascent() + puckIconPaint.descent()) / 2f
            canvas.drawText(if (inMoveMode) "✥" else "⌖", px, py + iconCenterOffset, puckIconPaint)
        }
    }

    init {
        loadPositionForCurrentScreen()

        view.setOnTouchListener { _, e ->
            handleTouch(e)
            true
        }
    }

    private fun handleTouch(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                springAnimator?.cancel()
                gesture.onDown(
                    rawX = e.rawX,
                    rawY = e.rawY,
                    paramX = params.x,
                    paramY = params.y,
                    timeMs = e.eventTime,
                    pinLocked = settings.joyconPinLocked,
                )
                view.invalidate()
            }

            MotionEvent.ACTION_MOVE -> {
                val bounds = currentBounds()
                gesture.onMove(
                    rawX = e.rawX,
                    rawY = e.rawY,
                    timeMs = e.eventTime,
                    bounds = bounds,
                    isVerticalText = isVerticalText,
                )
            }

            MotionEvent.ACTION_UP -> {
                gesture.onUp(
                    rawX = e.rawX,
                    rawY = e.rawY,
                    timeMs = e.eventTime,
                )
                view.invalidate()
            }

            MotionEvent.ACTION_CANCEL -> {
                gesture.onCancel()
                view.invalidate()
            }
        }
    }

    private fun springPuckToCenter() {
        val startX = puckX
        val startY = puckY
        if (startX == 0f && startY == 0f) return

        springAnimator?.cancel()
        springAnimator = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 140
            addUpdateListener {
                val f = it.animatedValue as Float
                puckX = startX * f
                puckY = startY * f
                view.invalidate()
            }
            start()
        }
    }

    /**
     * Simulates physics momentum fling with exponential friction decay and elastic screen edge bounce.
     * Auto-locks and persists normalized position once the fling settles.
     */
    private fun startMomentumFling(initialVx: Float, initialVy: Float) {
        gestureHost.cancelFlingExternally()

        var curVx = initialVx
        var curVy = initialVy
        var curX = params.x.toFloat()
        var curY = params.y.toFloat()

        val bounds = currentBounds()
        val minX = bounds.minX.toFloat()
        val maxX = bounds.maxX.toFloat()
        val minY = bounds.minY.toFloat()
        val maxY = bounds.maxY.toFloat()

        var lastTime = SystemClock.uptimeMillis()
        var settled = false

        flingAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1500
            interpolator = LinearInterpolator()
            addUpdateListener { animator ->
                val now = SystemClock.uptimeMillis()
                val dt = ((now - lastTime) / 1000f).coerceIn(0.001f, 0.05f)
                lastTime = now

                curX += curVx * dt
                curY += curVy * dt

                // Exponential friction deceleration
                val friction = Math.pow(0.15, dt.toDouble()).toFloat()
                curVx *= friction
                curVy *= friction

                // Elastic boundary bounce
                if (curX <= minX) {
                    curX = minX
                    curVx = -curVx * 0.45f
                } else if (curX >= maxX) {
                    curX = maxX
                    curVx = -curVx * 0.45f
                }

                if (curY <= minY) {
                    curY = minY
                    curVy = -curVy * 0.45f
                } else if (curY >= maxY) {
                    curY = maxY
                    curVy = -curVy * 0.45f
                }

                params.x = curX.roundToInt().coerceIn(bounds.minX, bounds.maxX)
                params.y = curY.roundToInt().coerceIn(bounds.minY, bounds.maxY)

                if (view.isAttachedToWindow) {
                    Overlay.update(wm, view, params)
                }

                // Stop when velocity drops below cutoff
                if (hypot(curVx, curVy) < ctx.dp(35f)) {
                    animator.cancel()
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (!settled && !flingCancelledExternally) {
                        settled = true
                        flingAnimator = null
                        gesture.onFlingSettled()
                        syncInteractionCallback()
                    }
                }
            })
            start()
        }
    }

    private fun currentBounds(): JoyconScreenBounds {
        val (sw, sh) = Overlay.screenSize(ctx)
        return JoyconPositionMath.computeBounds(
            screenW = sw,
            screenH = sh,
            bubbleSizePx = bubbleSize,
            marginXPx = marginXPx,
            marginYPx = marginYPx,
        )
    }

    private fun loadPositionForCurrentScreen() {
        val (sw, sh) = Overlay.screenSize(ctx)
        val portrait = JoyconPositionMath.isPortrait(sw, sh)
        val orientX = if (portrait) settings.joyconXPortPct else settings.joyconXLandPct
        val orientY = if (portrait) settings.joyconYPortPct else settings.joyconYLandPct
        val resolved = JoyconPositionMath.resolvePosition(
            screenW = sw,
            screenH = sh,
            bubbleSizePx = bubbleSize,
            marginXPx = marginXPx,
            marginYPx = marginYPx,
            defaultEdgeInsetPx = defaultEdgeInsetPx,
            joyconEdge = settings.joyconEdge,
            orientXPct = orientX,
            orientYPct = orientY,
            legacyX = settings.joyconX,
            legacyY = settings.joyconY,
        )
        params.x = resolved.x
        params.y = resolved.y

        if (resolved.migratedXPct != null && resolved.migratedYPct != null) {
            if (portrait) {
                settings.joyconXPortPct = resolved.migratedXPct
                settings.joyconYPortPct = resolved.migratedYPct
            } else {
                settings.joyconXLandPct = resolved.migratedXPct
                settings.joyconYLandPct = resolved.migratedYPct
            }
            // Clear legacy absolute coords after one-time migration so the other orientation stays clean
            settings.joyconX = -1
            settings.joyconY = -1
        }
    }

    private fun clampToScreen(): JoyconScreenBounds {
        val bounds = currentBounds()
        params.x = params.x.coerceIn(bounds.minX, bounds.maxX)
        params.y = params.y.coerceIn(bounds.minY, bounds.maxY)
        return bounds
    }

    private fun persistPosition() {
        val (sw, sh) = Overlay.screenSize(ctx)
        val bounds = clampToScreen()
        val xPct = JoyconPositionMath.toNormalized(params.x, bounds.minX, bounds.maxX)
        val yPct = JoyconPositionMath.toNormalized(params.y, bounds.minY, bounds.maxY)
        if (JoyconPositionMath.isPortrait(sw, sh)) {
            settings.joyconXPortPct = xPct
            settings.joyconYPortPct = yPct
        } else {
            settings.joyconXLandPct = xPct
            settings.joyconYLandPct = yPct
        }
    }

    private fun maybeShowFirstRunHint() {
        if (!settings.joyconHintShown) {
            settings.joyconHintShown = true
            runCatching {
                Toast.makeText(
                    ctx.applicationContext ?: ctx,
                    "Drag to steer · Tap to look up · Hold to move",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    /** Enters one-shot Move/Fling mode (gold dashed ring, `✥` icon); auto-locks on settle or tap-to-cancel. */
    fun enterMoveMode() {
        if (!settings.joyconEnabled) return
        gesture.enterMoveModeExternally()
    }

    /** Reloads and clamps position for the current screen orientation & updates WindowManager if attached. */
    fun reclampForScreenChange() {
        if (gestureHost.cancelFlingExternally()) {
            gesture.onFlingSettled()
        }
        syncInteractionCallback()
        loadPositionForCurrentScreen()
        if (view.isAttachedToWindow && !isTemporarilyHidden) {
            Overlay.update(wm, view, params)
        }
    }

    /** Temporarily hides or restores the Joycon (e.g. during MediaProjection OCR) without losing logical visibility. */
    fun setTemporarilyHidden(hidden: Boolean) {
        if (isTemporarilyHidden == hidden) return
        isTemporarilyHidden = hidden
        if (hidden) {
            springAnimator?.cancel()
            gesture.resetAll(clearMoveMode = true)
            syncInteractionCallback()
            view.animate().cancel()
            view.scaleX = 1f
            view.scaleY = 1f
            puckX = 0f
            puckY = 0f
            if (view.isAttachedToWindow) {
                Overlay.remove(wm, view)
            }
        } else if (visible && settings.joyconEnabled) {
            loadPositionForCurrentScreen()
            if (!view.isAttachedToWindow) {
                Overlay.add(wm, view, params)
            } else {
                Overlay.update(wm, view, params)
            }
        }
    }

    fun show() {
        if (!settings.joyconEnabled) return
        visible = true
        if (isTemporarilyHidden) return
        val prevX = params.x
        val prevY = params.y
        if (!isInteracting) {
            loadPositionForCurrentScreen()
        }
        if (!view.isAttachedToWindow) {
            Overlay.add(wm, view, params)
        } else if (params.x != prevX || params.y != prevY) {
            Overlay.update(wm, view, params)
        }
        maybeShowFirstRunHint()
    }

    fun hide() {
        visible = false
        springAnimator?.cancel()
        gesture.resetAll(clearMoveMode = true)
        syncInteractionCallback()
        view.animate().cancel()
        view.scaleX = 1f
        view.scaleY = 1f
        puckX = 0f
        puckY = 0f
        if (view.isAttachedToWindow) {
            Overlay.remove(wm, view)
        }
    }

    fun updateLines(total: Int, active: Int, vertical: Boolean = false) {
        totalLines = total
        currentActiveLine = active
        isVerticalText = vertical
        view.invalidate()
    }
}
