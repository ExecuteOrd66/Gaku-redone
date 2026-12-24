package app.gaku.model

object Kana {
    fun isHiragana(c: Char) = c in 'ぁ'..'ゟ'
    fun isKatakana(c: Char) = c in '゠'..'ヿ' || c in 'ㇰ'..'ㇿ'
    fun isKana(c: Char) = isHiragana(c) || isKatakana(c)
    fun isKanji(c: Char) = c in '一'..'鿿' || c in '㐀'..'䶿' || c == '々' || c in '豈'..'﫿'
    fun isJapanese(c: Char) = isKana(c) || isKanji(c) || c == 'ー'
    fun hasKanji(s: String) = s.any { isKanji(it) }

    fun toHiragana(s: String) = buildString {
        for (c in s) append(if (c in 'ァ'..'ヶ') (c - 0x60) else c)
    }

    fun toKatakana(s: String) = buildString {
        for (c in s) append(if (c in 'ぁ'..'ゖ') (c + 0x60) else c)
    }

    private const val SMALL = "ゃゅょぁぃぅぇぉゎャュョァィゥェォヮ"

    /** Splits kana reading into morae (small ya/yu/yo etc. join previous kana). */
    fun morae(reading: String): List<String> {
        val out = ArrayList<String>()
        for (c in reading) {
            if (SMALL.indexOf(c) >= 0 && out.isNotEmpty()) out[out.size - 1] = out.last() + c
            else out.add(c.toString())
        }
        return out
    }

    /** Pitch pattern ('L'/'H' per mora plus trailing particle) for a downstep position. */
    fun pitchPattern(moraCount: Int, downstep: Int): String {
        if (moraCount == 0) return ""
        val sb = StringBuilder()
        for (i in 0..moraCount) { // includes following particle
            val high = when (downstep) {
                0 -> i != 0
                1 -> i == 0
                else -> i in 1 until downstep
            }
            sb.append(if (high) 'H' else 'L')
        }
        return sb.toString()
    }

    fun circled(n: Int): String = if (n in 1..20) (0x2460 + n - 1).toChar().toString() else "($n)"
}
