package app.gaku.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager

/**
 * Full-screen transparent window placed just below the popups (scrim < popup) while one is open. It swallows every touch
 * so nothing reaches the app underneath: a tap outside closes the popups, while gestures that start inside the capture
 * box are forwarded to [capture] (coordinates translated) so word taps, double-tap OCR, long-press and grips keep working.
 */
@SuppressLint("ViewConstructor")
class Scrim(context: Context, private val capture: () -> View?, private val onOutsideTap: () -> Unit) : View(context) {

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
                forwarding = null; outsideDown = false
                val cap = capture()?.takeIf { it.isAttachedToWindow }
                val r = cap?.let { Overlay.screenRect(it) }
                if (cap != null && r != null && r.contains(e.rawX.toInt(), e.rawY.toInt())) { forwarding = cap; forwardOrigin = r }
                else outsideDown = true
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
