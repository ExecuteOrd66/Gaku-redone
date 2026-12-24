package app.gaku.model

/** Axis-aligned box in source-image pixel coordinates. */
data class Box(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width get() = right - left
    val height get() = bottom - top
    val centerX get() = (left + right) / 2f
    val centerY get() = (top + bottom) / 2f

    fun contains(x: Float, y: Float) = x >= left && x <= right && y >= top && y <= bottom
    fun union(o: Box) = Box(minOf(left, o.left), minOf(top, o.top), maxOf(right, o.right), maxOf(bottom, o.bottom))
    fun offset(dx: Float, dy: Float) = Box(left + dx, top + dy, right + dx, bottom + dy)
    fun scale(s: Float) = Box(left * s, top * s, right * s, bottom * s)
    fun inset(d: Float) = Box(left - d, top - d, right + d, bottom + d)

    companion object {
        fun unionOf(boxes: Collection<Box>): Box? = boxes.reduceOrNull { a, b -> a.union(b) }
    }
}

enum class CandidateSource { MODEL, LOOKALIKE, RULE, USER }

/** One alternative reading of a recognised character, with its model probability (0 for non-model sources). */
data class Candidate(val text: String, val prob: Float, val source: CandidateSource)

/**
 * One recognised character. [box] is approximate (derived from CTC timesteps / glyph cells).
 * [original] keeps the raw model output so corrections can be undone.
 */
data class OcrChar(
    val text: String,
    val prob: Float,
    val box: Box,
    val candidates: List<Candidate>,
    val original: String = text,
    val correctedBy: CandidateSource? = null,
) {
    val isLowConfidence get() = prob < 0.80f
}

data class OcrLine(val chars: List<OcrChar>, val box: Box, val vertical: Boolean) {
    val text: String get() = chars.joinToString("") { it.text }
}

enum class TextDirection { AUTO, HORIZONTAL, VERTICAL }

data class OcrResult(
    val lines: List<OcrLine>,
    val imageWidth: Int,
    val imageHeight: Int,
    val backend: String,
    val timingsMs: Map<String, Long>,
) {
    /** Full text, lines joined by '\n'. Character offsets used by parsers refer to this string. */
    val text: String get() = lines.joinToString("\n") { it.text }

    /** Map from char offset in [text] to (line, index) – newline offsets map to null. */
    fun charAt(offset: Int): Pair<Int, Int>? {
        var o = offset
        lines.forEachIndexed { li, line ->
            val len = line.chars.sumOf { it.text.length }
            if (o < len) {
                var acc = 0
                line.chars.forEachIndexed { ci, c ->
                    if (o < acc + c.text.length) return li to ci
                    acc += c.text.length
                }
            }
            o -= len + 1
            if (o < 0) return null
        }
        return null
    }

    /** Boxes (one per line touched) covering text offsets [start, end). */
    fun boxesFor(start: Int, end: Int): List<Box> {
        val perLine = LinkedHashMap<Int, Box>()
        for (i in start until end) {
            val (li, ci) = charAt(i) ?: continue
            val b = lines[li].chars[ci].box
            perLine[li] = perLine[li]?.union(b) ?: b
        }
        return perLine.values.toList()
    }

    fun replaceChar(line: Int, index: Int, newText: String, source: CandidateSource): OcrResult {
        val l = lines[line]
        val c = l.chars[index]
        val nc = c.copy(text = newText, correctedBy = if (newText == c.original) null else source)
        val nl = l.copy(chars = l.chars.toMutableList().also { it[index] = nc })
        return copy(lines = lines.toMutableList().also { it[line] = nl })
    }

    fun replaceLineText(line: Int, newText: String): OcrResult {
        val l = lines[line]
        val cps = newText.codePoints().toArray().map { String(Character.toChars(it)) }
        val n = cps.size
        val chars = cps.mapIndexed { i, s ->
            val old = l.chars.getOrNull(i)
            val box = old?.box ?: run {
                // spread over line box
                if (l.vertical) {
                    val h = l.box.height / n
                    Box(l.box.left, l.box.top + i * h, l.box.right, l.box.top + (i + 1) * h)
                } else {
                    val w = l.box.width / n
                    Box(l.box.left + i * w, l.box.top, l.box.left + (i + 1) * w, l.box.bottom)
                }
            }
            OcrChar(s, 1f, box, old?.candidates ?: emptyList(), old?.original ?: s,
                if (old?.original == s) null else CandidateSource.USER)
        }
        return copy(lines = lines.toMutableList().also { it[line] = l.copy(chars = chars) })
    }
}
