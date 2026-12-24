package app.gaku.overlay

import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewTreeObserver

/**
 * End-to-end "tap → definition visible" timing for word taps, split into stages:
 *  down→up (finger on glass), up→handler (gesture detection / main-thread queue), bind (card build),
 *  window (measure + WindowManager add/update), frame (until the popup's first frame is committed to the screen).
 * Times use SystemClock.uptimeMillis (the MotionEvent clock). The last [KEEP] samples are shown in Diagnostics.
 */
object TapLatency {
    data class Sample(val word: String, val downToUp: Long, val upToHandler: Long, val bind: Long, val window: Long, val frame: Long, val cache: String) {
        val tapToVisible get() = upToHandler + bind + window + frame
        override fun toString() =
            "%-6s %4d ms  (handler %d · bind %d · window %d · frame %d · %s)".format(word.take(6), tapToVisible, upToHandler, bind, window, frame, cache)
    }

    private const val KEEP = 20
    private val samples = ArrayDeque<Sample>()

    private var downAt = 0L
    private var upAt = 0L
    private var handlerAt = 0L
    private var bindDone = 0L
    private var windowDone = 0L
    private var word = ""
    private var cache = "?"
    private var active = false

    /** Called by the capture window with the tap's MotionEvent times, right before dispatching the word tap. */
    fun tap(downTime: Long, upTime: Long) {
        downAt = downTime; upAt = upTime; handlerAt = SystemClock.uptimeMillis(); active = true; cache = "?"
    }

    fun bound(w: String, cacheHit: Boolean?) {
        if (!active) return
        word = w; bindDone = SystemClock.uptimeMillis(); cache = when (cacheHit) { true -> "cached"; false -> "cache miss"; null -> "?" }
    }

    /** Call right after the popup window was added/updated; reports once the next frame is on screen. */
    fun shown(view: View) {
        if (!active) return
        windowDone = SystemClock.uptimeMillis()
        active = false
        val done = {
            val s = Sample(word, upAt - downAt, handlerAt - upAt, bindDone - handlerAt, windowDone - bindDone, SystemClock.uptimeMillis() - windowDone, cache)
            synchronized(samples) { samples.addLast(s); while (samples.size > KEEP) samples.removeFirst() }
            Log.d("GakuPerf", "tap→visible $s")
        }
        if (Build.VERSION.SDK_INT >= 29) {
            view.viewTreeObserver.registerFrameCommitCallback { done() }
        } else {
            val l = object : ViewTreeObserver.OnDrawListener {
                override fun onDraw() {
                    val self = this
                    view.post { view.viewTreeObserver.removeOnDrawListener(self); done() }
                }
            }
            view.viewTreeObserver.addOnDrawListener(l)
        }
    }

    fun recent(): List<Sample> = synchronized(samples) { samples.toList() }

    fun summary(): String {
        val r = recent()
        if (r.isEmpty()) return "No word taps measured yet. Tap a few underlined words, then come back."
        val sorted = r.map { it.tapToVisible }.sorted()
        return buildString {
            append("Tap → definition visible, last ${r.size}: median ${sorted[sorted.size / 2]} ms, worst ${sorted.last()} ms\n")
            r.asReversed().forEach { append(it).append('\n') }
        }.trimEnd()
    }
}
