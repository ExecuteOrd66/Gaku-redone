package app.gaku.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import app.gaku.Settings
import app.gaku.ui.Palette
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

interface JoyconBubbleCallbacks {
    fun onStepLine(delta: Int)
    fun onStepWord(delta: Int)
    fun onLookupFocusedWord()
}

/**
 * Independent floating joystick bubble with momentum physics.
 *
 * Sits outside the scan crop window as an ergonomic floating bubble that can be placed anywhere
 * on screen and flung with realistic physics momentum (including screen edge bounce).
 *
 * Controls:
 * - Center Puck deflection:
 *   - Vertical drag: Steps active text line (or active word in tategaki)
 *   - Horizontal drag: Steps active word (or active line in tategaki)
 *   - Center tap: Instant dictionary lookup of the currently highlighted word
 * - Outer drag / Fling:
 *   - Dragging the bubble moves it across the screen
 *   - Releasing with velocity flings the bubble with exponential friction and elastic screen edge bounces
 */
class JoyconBubble(
    private val ctx: Context,
    private val settings: Settings,
    private val callbacks: JoyconBubbleCallbacks,
) {
    private val wm = ctx.getSystemService(WindowManager::class.java)
    val bubbleSize = ctx.dpi(64) // 64dp diameter floating bubble
    private val radius = bubbleSize / 2f
    private val puckRadius = ctx.dp(12f)
    private val maxPuckDeflection = ctx.dp(14f)

    private val params = Overlay.params(bubbleSize, bubbleSize)
    private var visible = false

    // State
    private var puckX = 0f
    private var puckY = 0f
    private var touching = false
    private var isVerticalText = false
    private var totalLines = 1
    private var currentActiveLine = 1

    // Touch & momentum
    private var velocityTracker: VelocityTracker? = null
    private var touchDownRawX = 0f
    private var touchDownRawY = 0f
    private var touchStartParamX = 0
    private var touchStartParamY = 0
    private var touchStartTime = 0L
    private var isDraggingBubble = false
    private var dragDistanceTotal = 0f

    // Accumulators for stepping lines/words while holding puck
    private var stepAccumulatorY = 0f
    private var stepAccumulatorX = 0f
    private val stepThresholdY = ctx.dp(15f)
    private val stepThresholdX = ctx.dp(14f)

    // Momentum animator
    private var flingAnimator: ValueAnimator? = null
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

    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Palette.NIGHT_INK_2
        textSize = ctx.dp(10f)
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
        textSize = ctx.dp(11f)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }

    private val lineBadgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Palette.NIGHT_INK_2
        textSize = ctx.dp(9f)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }

    private val lineBadgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xCC1E2230.toInt()
    }

    private val badgeRect = RectF()

    val view: View = object : View(ctx) {
        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = radius - ctx.dp(1.5f)

            // Base glassmorphic circle
            canvas.drawCircle(cx, cy, r, basePaint)
            canvas.drawCircle(cx, cy, r, borderPaint)

            // Directional markers (▲ ▼ ◀ ▶)
            val markerDist = r * 0.68f
            val textYOffset = ctx.dp(3.5f)
            markerPaint.alpha = if (touching) 220 else 130
            canvas.drawText("▲", cx, cy - markerDist + textYOffset, markerPaint)
            canvas.drawText("▼", cx, cy + markerDist + textYOffset, markerPaint)
            canvas.drawText("◀", cx - markerDist, cy + textYOffset, markerPaint)
            canvas.drawText("▶", cx + markerDist, cy + textYOffset, markerPaint)

            // Line indicator badge if multi-line text detected
            if (totalLines > 1) {
                val badgeText = "L$currentActiveLine/$totalLines"
                val textW = lineBadgePaint.measureText(badgeText)
                val bw = textW + ctx.dp(6f)
                val bh = ctx.dp(11f)
                badgeRect.set(cx - bw / 2f, cy - r - ctx.dp(1f), cx + bw / 2f, cy - r + bh)
                canvas.drawRoundRect(badgeRect, ctx.dp(3f), ctx.dp(3f), lineBadgeBgPaint)
                canvas.drawText(badgeText, cx, cy - r + bh - ctx.dp(2.5f), lineBadgePaint)
            }

            // Spring-loaded center puck
            val px = cx + puckX
            val py = cy + puckY
            puckPaint.color = if (touching) 0xFF232838.toInt() else 0xEE1E2230.toInt()
            canvas.drawCircle(px, py, puckRadius, puckPaint)
            canvas.drawCircle(px, py, puckRadius, puckStrokePaint)
            canvas.drawText("⌖", px, py + ctx.dp(3.5f), puckIconPaint)
        }
    }

    init {
        // Setup initial position from settings or default to screen edge
        val (sw, sh) = Overlay.screenSize(ctx)
        val defaultX = if (settings.joyconEdge == "left") ctx.dpi(12) else max(ctx.dpi(12), sw - bubbleSize - ctx.dpi(12))
        val defaultY = (sh * 0.65f).toInt()

        params.x = if (settings.joyconX >= 0) settings.joyconX else defaultX
        params.y = if (settings.joyconY >= 0) settings.joyconY else defaultY
        clampToScreen()

        view.setOnTouchListener { _, e ->
            handleTouch(e)
            true
        }
    }

    private fun handleTouch(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                flingAnimator?.cancel()
                springAnimator?.cancel()

                touching = true
                isDraggingBubble = false
                dragDistanceTotal = 0f
                stepAccumulatorX = 0f
                stepAccumulatorY = 0f
                touchDownRawX = e.rawX
                touchDownRawY = e.rawY
                touchStartParamX = params.x
                touchStartParamY = params.y
                touchStartTime = SystemClock.uptimeMillis()

                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().apply { addMovement(e) }

                view.invalidate()
            }

            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(e)
                val dx = e.rawX - touchDownRawX
                val dy = e.rawY - touchDownRawY
                val dist = hypot(dx, dy)
                dragDistanceTotal += dist

                if (!isDraggingBubble && dist > ctx.dp(22f)) {
                    isDraggingBubble = true
                }

                if (isDraggingBubble) {
                    // Moving the floating bubble across the screen
                    val (sw, sh) = Overlay.screenSize(ctx)
                    params.x = (touchStartParamX + dx).toInt().coerceIn(0, max(0, sw - bubbleSize))
                    params.y = (touchStartParamY + dy).toInt().coerceIn(ctx.dpi(20), max(ctx.dpi(20), sh - bubbleSize - ctx.dpi(20)))
                    Overlay.update(wm, view, params)
                } else {
                    // Deflecting the center joystick puck
                    puckX = dx.coerceIn(-maxPuckDeflection, maxPuckDeflection)
                    puckY = dy.coerceIn(-maxPuckDeflection, maxPuckDeflection)

                    // Step accumulator
                    stepAccumulatorY += dy - puckY
                    stepAccumulatorX += dx - puckX

                    if (stepAccumulatorY <= -stepThresholdY) {
                        if (isVerticalText) callbacks.onStepWord(-1) else callbacks.onStepLine(-1)
                        stepAccumulatorY = 0f
                    } else if (stepAccumulatorY >= stepThresholdY) {
                        if (isVerticalText) callbacks.onStepWord(+1) else callbacks.onStepLine(+1)
                        stepAccumulatorY = 0f
                    }

                    if (stepAccumulatorX >= stepThresholdX) {
                        if (isVerticalText) callbacks.onStepLine(-1) else callbacks.onStepWord(+1)
                        stepAccumulatorX = 0f
                    } else if (stepAccumulatorX <= -stepThresholdX) {
                        if (isVerticalText) callbacks.onStepLine(+1) else callbacks.onStepWord(-1)
                        stepAccumulatorX = 0f
                    }

                    view.invalidate()
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                touching = false
                val elapsed = SystemClock.uptimeMillis() - touchStartTime

                if (!isDraggingBubble && dragDistanceTotal < ctx.dp(8f) && elapsed < 350) {
                    // Quick tap = Instant lookup of currently focused word
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    callbacks.onLookupFocusedWord()
                }

                // Animate puck springing back to center
                springPuckToCenter()

                if (isDraggingBubble) {
                    velocityTracker?.addMovement(e)
                    velocityTracker?.computeCurrentVelocity(1000)
                    val vx = velocityTracker?.xVelocity ?: 0f
                    val vy = velocityTracker?.yVelocity ?: 0f
                    velocityTracker?.recycle()
                    velocityTracker = null

                    if (hypot(vx, vy) > ctx.dp(220f)) {
                        startMomentumFling(vx, vy)
                    } else {
                        persistPosition()
                    }
                } else {
                    velocityTracker?.recycle()
                    velocityTracker = null
                }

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
     */
    private fun startMomentumFling(initialVx: Float, initialVy: Float) {
        flingAnimator?.cancel()

        var curVx = initialVx
        var curVy = initialVy
        var curX = params.x.toFloat()
        var curY = params.y.toFloat()

        val (sw, sh) = Overlay.screenSize(ctx)
        val minX = ctx.dp(4f)
        val maxX = max(minX, (sw - bubbleSize - ctx.dpi(4)).toFloat())
        val minY = ctx.dp(24f)
        val maxY = max(minY, (sh - bubbleSize - ctx.dpi(24)).toFloat())

        var lastTime = SystemClock.uptimeMillis()

        flingAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1500
            interpolator = LinearInterpolator()
            addUpdateListener {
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

                params.x = curX.toInt()
                params.y = curY.toInt()

                if (view.isAttachedToWindow) {
                    Overlay.update(wm, view, params)
                }

                // Stop when velocity drops below cutoff
                if (hypot(curVx, curVy) < ctx.dp(35f)) {
                    cancel()
                    persistPosition()
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    persistPosition()
                }
            })
            start()
        }
    }

    private fun clampToScreen() {
        val (sw, sh) = Overlay.screenSize(ctx)
        params.x = params.x.coerceIn(ctx.dpi(4), max(ctx.dpi(4), sw - bubbleSize - ctx.dpi(4)))
        params.y = params.y.coerceIn(ctx.dpi(20), max(ctx.dpi(20), sh - bubbleSize - ctx.dpi(20)))
    }

    private fun persistPosition() {
        clampToScreen()
        settings.joyconX = params.x
        settings.joyconY = params.y
    }

    fun show() {
        if (!settings.joyconEnabled) return
        visible = true
        if (!view.isAttachedToWindow) {
            Overlay.add(wm, view, params)
        }
    }

    fun hide() {
        visible = false
        flingAnimator?.cancel()
        springAnimator?.cancel()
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
