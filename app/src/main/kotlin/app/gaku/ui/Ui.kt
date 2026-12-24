package app.gaku.ui

import android.content.Context
import android.graphics.Typeface
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import app.gaku.R
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView

/** Base activity: edge-to-edge safe (API 35+ enforces it) by padding the content for system bars + IME. */
abstract class BaseActivity : AppCompatActivity() {
    override fun onResume() { super.onResume(); OwnUi.visible(true) }
    override fun onPause() { OwnUi.visible(false); super.onPause() }

    override fun onPostCreate(savedInstanceState: Bundle?) {
        super.onPostCreate(savedInstanceState)
        val content = findViewById<ViewGroup>(android.R.id.content)
        ViewCompat.setOnApplyWindowInsetsListener(content) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            v.updatePadding(left = b.left, right = b.right, bottom = b.bottom)
            v.post { fitTop(v, b.top) }
            insets
        }
    }

    /** Pads [v] so its content starts below the action bar (or the status bar when there is none), measured on screen. */
    private fun fitTop(v: View, statusTop: Int) {
        val loc = IntArray(2); v.getLocationOnScreen(loc)
        val bar = window.decorView.findViewById<View>(androidx.appcompat.R.id.action_bar_container)
        val limit = if (bar != null && bar.isShown && bar.height > 0) {
            val bl = IntArray(2); bar.getLocationOnScreen(bl); bl[1] + bar.height
        } else statusTop
        val want = (limit - loc[1]).coerceAtLeast(0)
        if (v.paddingTop != want) v.updatePadding(top = want)
    }
}

/** Tiny programmatic layout DSL so screens stay in one file each. Typography/colours come from the theme (see UiKit.kt). */
class Col(ctx: Context) : LinearLayout(ctx) {
    init { orientation = VERTICAL }

    fun text(t: CharSequence, size: Float = 15f, bold: Boolean = false, color: Int? = null): TextView = TextView(context).apply {
        text = t; textSize = size
        typeface = if (bold) Typeface.create("sans-serif-medium", Typeface.NORMAL) else Typeface.DEFAULT
        setTextColor(color ?: context.ink())
        setLineSpacing(0f, if (size >= 18f) 1.25f else 1.35f)
        setPadding(0, context.px(4), 0, context.px(4)); setTextIsSelectable(false)
    }.also { addView(it) }

    /** Small-caps section label, e.g. "WORDS (12)". */
    fun header(t: String) = text(t.uppercase(), 12f, true, context.ink2()).apply {
        letterSpacing = 0.12f
        setPadding(context.px(4), context.px(24), 0, context.px(4))
    }

    fun button(t: String, outlined: Boolean = false, onClick: (Button) -> Unit): Button =
        MaterialButton(context, null, if (outlined) com.google.android.material.R.attr.materialButtonOutlinedStyle else com.google.android.material.R.attr.materialButtonStyle).apply {
            text = t; isAllCaps = false; minHeight = context.px(48)
            cornerRadius = context.px(14)
            setOnClickListener { onClick(this) }
        }.also { addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = context.px(4) }) }

    fun row(block: LinearLayout.() -> Unit) = LinearLayout(context).apply { orientation = HORIZONTAL; block() }.also { addView(it) }

    fun card(block: Col.() -> Unit): Col {
        val inner = Col(context).apply { val p = context.px(16); setPadding(p, p, p, p); block() }
        val card = MaterialCardView(context).apply { addView(inner) }
        addView(card, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = context.px(12) })
        return inner
    }

    fun add(v: View) = v.also { addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)) }
}

fun AppCompatActivity.scrollPage(block: Col.() -> Unit): Col {
    val col = Col(this).apply { val p = px(16); setPadding(p, px(8), p, px(40)); block() }
    setContentView(ScrollView(this).apply { addView(col); isFillViewport = true; setBackgroundColor(context.color(R.color.gaku_paper)) })
    return col
}

/** Tracks whether a Gaku screen is in the foreground so the capture overlay can step aside. */
object OwnUi {
    private var count = 0
    var listener: ((Boolean) -> Unit)? = null
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val notifyHidden = Runnable { if (count == 0) listener?.invoke(false) }
    fun visible(v: Boolean) {
        count = (count + if (v) 1 else -1).coerceAtLeast(0)
        main.removeCallbacks(notifyHidden)
        if (count > 0) listener?.invoke(true) else main.postDelayed(notifyHidden, 250) // debounce activity switches
    }
}
