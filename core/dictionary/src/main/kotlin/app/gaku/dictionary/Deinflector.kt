package app.gaku.dictionary

import java.io.BufferedReader

/**
 * Rule-based deinflector (rule table format from Kaku's deinflect.dat).
 * Type bits of the resulting dictionary form: 1=v1 (ichidan), 2=v5 (godan), 4=adj-i, 8=vk (kuru), 16=vs (suru).
 */
class Deinflector(reader: BufferedReader) {

    data class Result(val word: String, val type: Int, val reason: String)
    private class Rule(val from: String, val to: String, val type: Int, val reason: String)

    private val groups: List<Pair<Int, List<Rule>>>

    init {
        val reasons = ArrayList<String>()
        val rules = ArrayList<Rule>()
        reader.use { r ->
            r.readLine() // header
            r.forEachLine { line ->
                val f = line.split('\t')
                when (f.size) {
                    1 -> reasons.add(f[0].trim())
                    4 -> rules.add(Rule(f[0].trim(), f[1].trim(), f[2].trim().toInt(), reasons[f[3].trim().toInt()]))
                }
            }
        }
        groups = rules.groupBy { it.from.length }.toList().sortedByDescending { it.first }
    }

    fun deinflect(word: String): List<Result> {
        val out = arrayListOf(Result(word, 0xFF, ""))
        val seen = hashMapOf(word to 0)
        var i = 0
        while (i < out.size) {
            val cur = out[i]
            for ((len, rules) in groups) {
                if (len > cur.word.length) continue
                val tail = cur.word.substring(cur.word.length - len)
                for (rule in rules) {
                    if (cur.type and rule.type == 0 || tail != rule.from) continue
                    val nw = cur.word.substring(0, cur.word.length - len) + rule.to
                    if (nw.length <= 1) continue
                    val prev = seen[nw]
                    if (prev != null) {
                        val p = out[prev]
                        out[prev] = p.copy(type = p.type or (rule.type shr 8))
                        continue
                    }
                    val reason = if (cur.reason.isEmpty()) rule.reason else "${rule.reason} « ${cur.reason}"
                    seen[nw] = out.size
                    out.add(Result(nw, rule.type shr 8, reason))
                }
            }
            i++
        }
        return out
    }

    companion object {
        fun posMatches(type: Int, pos: String): Boolean {
            if (type == 0xFF) return true
            val tags = pos.split(',')
            return (type and 1 != 0 && tags.any { it == "v1" || it == "v1-s" }) ||
                (type and 2 != 0 && tags.any { it.startsWith("v5") }) ||
                (type and 4 != 0 && tags.any { it == "adj-i" || it == "adj-ix" }) ||
                (type and 8 != 0 && tags.any { it == "vk" }) ||
                (type and 16 != 0 && tags.any { it.startsWith("vs") })
        }
    }
}
