package app.gaku.ui

import android.content.Context
import android.content.res.Configuration

/**
 * FROZEN shared design tokens ("sumi ink & washi paper"). Screens (light/dark aware) and the overlay popup
 * (always dark, translucent) both draw from here so the app has one visual language.
 */
object Palette {
    // brand
    const val INDIGO = 0xFF3949AB.toInt()        // 藍 primary
    const val INDIGO_SOFT = 0xFFE8EAF6.toInt()
    const val VERMILION = 0xFFE5533D.toInt()     // 朱 accent (due / again / highlights)
    const val MATCHA = 0xFF4E9A5B.toInt()        // good / known
    const val KIN = 0xFFD4A017.toInt()           // 金 easy / mastered / frequency gold

    // light surfaces
    const val PAPER = 0xFFFAF8F3.toInt()
    const val CARD = 0xFFFFFFFF.toInt()
    const val INK = 0xFF1F2328.toInt()
    const val INK_2 = 0xFF5B6270.toInt()
    const val HAIRLINE = 0x1F1F2328

    // dark surfaces (overlay popup is always dark)
    const val NIGHT = 0xF21B1E24.toInt()
    const val NIGHT_CARD = 0xFF252A33.toInt()
    const val NIGHT_INK = 0xFFF1F3F5.toInt()
    const val NIGHT_INK_2 = 0xFFA6ADBA.toInt()
    const val NIGHT_HAIRLINE = 0x26FFFFFF

    /** Frequency tier colours, most → least frequent. */
    val FREQ = intArrayOf(0xFFD4A017.toInt(), 0xFF4E9A5B.toInt(), 0xFF3949AB.toInt(), 0xFF7E57C2.toInt(), 0xFF8A909C.toInt())

    fun isDark(ctx: Context) = (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
}
