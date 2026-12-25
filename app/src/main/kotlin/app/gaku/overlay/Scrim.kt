package app.gaku.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager

internal enum class ScrimTouchTarget { JOYCON, CAPTURE, OUTSIDE }

internal object ScrimHitRouter {
    fun resolveTarget(
        rawX: Int,
        rawY: Int,
        joyconLeft: Int,
        joyconTop: Int,
        joyconRight: Int,
        joyconBottom: Int,
        joyconAttached: Boolean,
        captureLeft: Int,
        captureTop: Int,
        captureRight: Int,
        captureBottom: Int,
        captureAttached: Boolean,
    ): ScrimTouchTarget {
        if (joyconAttached &&
            joyconRight > joyconLeft &&
            joyconBottom > joyconTop &&
            rawX >= joyconLeft && rawX < joyconRight &&
            rawY >= joyconTop && rawY < joyconBottom
        ) {
            return ScrimTouchTarget.JOYCON
        }
        if (captureAttached &&
            captureRight > captureLeft &&
            captureBottom > captureTop &&
            rawX >= captureLeft && rawX < captureRight &&
            rawY >= captureTop && rawY < captureBottom
        ) {
            return ScrimTouchTarget.CAPTURE
        }
        return ScrimTouchTarget.OUTSIDE
    }
}

/**
 * Full-screen transparent window placed just below the popups (scrim < popup) while one is open. It swallows every touch
 * so nothing reaches the app underneath: a tap outside closes the popups, while gestures that start inside [joycon]
 * (checked first so Joycon taps/drags never leak into the capture box) or inside the capture box are forwarded with
 * translated coordinates.
 */
@SuppressLint("ViewConstructor")
class Scrim(
    context: Context,
    private val capture: () -> View?,
    private val onOutsideTap: () -> Unit,
    private val joycon: () -> View? = { null },
) : View(context) {

    private val wm = context.getSystemService(WindowManager::class.java)
    private val params = Overlay.params(1, 1)
    private val owners = HashSet<Any>()
    private var forwarding: View? = null
    private var forwardOrigin = Rect()
    private var outsideDown = false
    private var pendingRemove = false

    val isShowing get() = isAttachedToWindow

    /** Ensures the scrim is attached on behalf of [owner]; returns true if it was newly added (popup must go on top). */
    fun acquire(owner: Any): Boolean {
        owners.add(owner)
        pendingRemove = false
        if (isAttachedToWindow) return false
        val (sw, sh) = Overlay.screenSize(context)
        params.x = 0; params.y = 0; params.width = sw; params.height = sh
        return Overlay.add(wm, this, params)
    }

    fun release(owner: Any) {
        owners.remove(owner)
        if (owners.isNotEmpty()) return
        // removing the window mid-gesture would cancel a forwarded drag of the capture box: defer to ACTION_UP
        if (forwarding != null) pendingRemove = true else Overlay.remove(wm, this)
    }

    fun releaseAll() { owners.clear(); release(Unit) }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                forwarding = null
                outsideDown = false
                val rx = e.rawX.toInt()
                val ry = e.rawY.toInt()
                val joy = joycon()?.takeIf { it.isAttachedToWindow }
                val jr = joy?.let { Overlay.screenRect(it) }
                val cap = capture()?.takeIf { it.isAttachedToWindow }
                val cr = cap?.let { Overlay.screenRect(it) }
                when (
                    ScrimHitRouter.resolveTarget(
                        rawX = rx,
                        rawY = ry,
                        joyconLeft = jr?.left ?: 0,
                        joyconTop = jr?.top ?: 0,
                        joyconRight = jr?.right ?: 0,
                        joyconBottom = jr?.bottom ?: 0,
                        joyconAttached = joy != null && jr != null,
                        captureLeft = cr?.left ?: 0,
                        captureTop = cr?.top ?: 0,
                        captureRight = cr?.right ?: 0,
                        captureBottom = cr?.bottom ?: 0,
                        captureAttached = cap != null && cr != null,
                    )
                ) {
                    ScrimTouchTarget.JOYCON -> {
                        forwarding = joy
                        forwardOrigin = jr!!
                    }
                    ScrimTouchTarget.CAPTURE -> {
                        forwarding = cap
                        forwardOrigin = cr!!
                    }
                    ScrimTouchTarget.OUTSIDE -> {
                        outsideDown = true
                    }
                }
            }
        }
        val target = forwarding
        if (target != null) {
            val ev = MotionEvent.obtain(e)
            val loc = IntArray(2); getLocationOnScreen(loc)
            ev.offsetLocation((loc[0] - forwardOrigin.left).toFloat(), (loc[1] - forwardOrigin.top).toFloat())
            target.dispatchTouchEvent(ev)
            ev.recycle()
        } else if (outsideDown && e.actionMasked == MotionEvent.ACTION_UP) {
            outsideDown = false
            onOutsideTap()
        }
        if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
            forwarding = null
            if (pendingRemove) { pendingRemove = false; if (owners.isEmpty()) Overlay.remove(wm, this) }
        }
        return true
    }
}
