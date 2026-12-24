package app.gaku.overlay

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.WindowMetrics
import androidx.appcompat.view.ContextThemeWrapper
import app.gaku.R

fun Context.dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
fun Context.dpi(v: Int) = dp(v.toFloat()).toInt()

object Overlay {
    fun themed(ctx: Context): Context = ContextThemeWrapper(ctx, R.style.Theme_Gaku_Overlay)

    fun params(w: Int, h: Int, focusable: Boolean = false, touchable: Boolean = true): WindowManager.LayoutParams {
        var flags = WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        if (!focusable) flags = flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        if (!touchable) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        return WindowManager.LayoutParams(w, h, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, flags, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    /** Full physical display size in px (what the MediaProjection captures). */
    fun screenSize(ctx: Context): Pair<Int, Int> {
        val wm = ctx.getSystemService(WindowManager::class.java)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val m: WindowMetrics = wm.maximumWindowMetrics
            m.bounds.width() to m.bounds.height()
        } else {
            val p = android.graphics.Point()
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealSize(p)
            p.x to p.y
        }
    }

    fun add(wm: WindowManager, v: View, p: WindowManager.LayoutParams): Boolean = try {
        if (v.parent == null && !v.isAttachedToWindow) wm.addView(v, p) else wm.updateViewLayout(v, p); true
    } catch (e: Exception) { false }

    fun update(wm: WindowManager, v: View, p: WindowManager.LayoutParams) {
        if (v.isAttachedToWindow) runCatching { wm.updateViewLayout(v, p) }
    }

    fun remove(wm: WindowManager, v: View) {
        if (v.isAttachedToWindow) runCatching { wm.removeViewImmediate(v) }
    }

    fun screenRect(v: View): Rect {
        val loc = IntArray(2); v.getLocationOnScreen(loc)
        return Rect(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height)
    }
}
