package app.gaku.cards

/*
 * Pitch-accent helpers ported from "hatsuon" by DJTB (Duncan Bay), MIT licence — https://github.com/DJTB/hatsuon
 * (getMorae, getPitchPatternName, makePitchPattern). Adapted to Kotlin; pattern values are 0 = low, 1 = high and the
 * last element is the following particle (は/が), as in the original.
 */
object Hatsuon {
    /** Small kana that combine with the previous kana into one mora. っ/ッ and ー stay separate morae. */
    private const val SMALL = "ゃゅょぁぃぅぇぉゎゕゖャュョァィゥェォヮヵヶ"

    enum class Pattern(val ja: String, val en: String) {
        HEIBAN("平板", "Heiban"), ATAMADAKA("頭高", "Atamadaka"), NAKADAKA("中高", "Nakadaka"), ODAKA("尾高", "Odaka"), UNKNOWN("", "")
    }

    data class Info(val reading: String, val accent: Int, val morae: List<String>, val pattern: Pattern, val highLow: IntArray)

    fun morae(kana: String): List<String> {
        val out = ArrayList<String>()
        for (c in kana) {
            if (c.isWhitespace()) continue
            if (SMALL.indexOf(c) >= 0 && out.isNotEmpty() && out.last() != "っ" && out.last() != "ッ" && out.last() != "ー") out[out.size - 1] = out.last() + c
            else out.add(c.toString())
        }
        return out
    }

    fun patternName(moraCount: Int, accent: Int): Pattern = when {
        moraCount <= 0 || accent < 0 || accent > moraCount -> Pattern.UNKNOWN
        accent == 0 -> Pattern.HEIBAN
        accent == 1 -> Pattern.ATAMADAKA
        accent == moraCount -> Pattern.ODAKA
        else -> Pattern.NAKADAKA
    }

    /** High/low values for each mora plus the following particle (size = moraCount + 1). */
    fun highLow(moraCount: Int, accent: Int): IntArray = IntArray(moraCount + 1) { i ->
        when (patternName(moraCount, accent)) {
            Pattern.HEIBAN -> if (i == 0) 0 else 1
            Pattern.ATAMADAKA -> if (i == 0) 1 else 0
            Pattern.NAKADAKA, Pattern.ODAKA -> if (i in 1 until accent) 1 else 0
            Pattern.UNKNOWN -> 0
        }
    }

    fun info(reading: String, accent: Int): Info {
        val m = morae(reading)
        return Info(reading, accent, m, patternName(m.size, accent), highLow(m.size, accent))
    }
}
