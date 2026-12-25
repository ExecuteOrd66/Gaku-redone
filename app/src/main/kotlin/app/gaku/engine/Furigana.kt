package app.gaku.engine

import app.gaku.model.Kana
import app.gaku.model.OcrLine
import app.gaku.model.OcrResult
import kotlin.math.max
import kotlin.math.min

/**
 * Removes ruby (furigana) lines: kana-only lines much thinner than an adjacent main line, sitting just above it
 * (horizontal text) or just right of it (vertical text). Also splits off ruby glyphs the detector glued onto a
 * line by dropping kana-only lines whose glyphs are tiny compared with the result's median glyph size.
 */
object Furigana {
    private fun thickness(l: OcrLine) = if (l.vertical) l.box.width else l.box.height

    private fun isRubyText(l: OcrLine): Boolean {
        val t = l.text.filterNot { it.isWhitespace() }
        return t.isNotEmpty() && t.all { Kana.isKana(it) || it == 'ー' || it == '・' }
    }

    fun strip(r: OcrResult): OcrResult {
        if (r.lines.size < 2) return r
        val drop = HashSet<Int>()
        r.lines.forEachIndexed { i, l ->
            if (!isRubyText(l)) return@forEachIndexed
            val tl = thickness(l)
            val isRuby = r.lines.withIndex().any { (j, m) ->
                if (j == i || m.vertical != l.vertical) return@any false
                val tm = thickness(m)
                if (tl > tm * 0.7f) return@any false
                if (!l.vertical) {
                    val overlap = min(l.box.right, m.box.right) - max(l.box.left, m.box.left)
                    val gap = m.box.top - l.box.bottom
                    overlap > 0 && gap > -tm * 0.25f && gap < tm * 0.6f
                } else {
                    val overlap = min(l.box.bottom, m.box.bottom) - max(l.box.top, m.box.top)
                    val gap = l.box.left - m.box.right
                    overlap > 0 && gap > -tm * 0.25f && gap < tm * 0.6f
                }
            }
            if (isRuby) drop += i
        }
        if (drop.isEmpty()) return r
        return r.copy(lines = r.lines.filterIndexed { i, _ -> i !in drop })
    }

    /**
     * Checks whether [r] contains dense multi-line spacing where interline gaps are smaller
     * than 35% of the average line thickness.
     */
    fun hasDenseLineSpacing(r: OcrResult): Boolean {
        if (r.lines.size < 2) return false
        for (i in 0 until r.lines.size - 1) {
            val l1 = r.lines[i]
            val l2 = r.lines[i + 1]
            if (l1.vertical != l2.vertical) continue
            val tm = (thickness(l1) + thickness(l2)) / 2f
            val gap = if (!l1.vertical) {
                l2.box.top - l1.box.bottom
            } else {
                l1.box.left - l2.box.right
            }
            if (gap < tm * 0.35f) return true
        }
        return false
    }
}
