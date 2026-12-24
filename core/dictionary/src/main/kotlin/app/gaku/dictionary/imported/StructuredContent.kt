package app.gaku.dictionary.imported

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject

/** Converts Yomitan gloss values (plain strings, text objects, structured-content trees) into readable plain text. */
object StructuredContent {

    /** Returns one plain-text string per gloss; images, deinflection arrays and empty nodes are dropped. */
    fun glosses(arr: JsonElement?): List<String> {
        if (arr == null || !arr.isJsonArray) return emptyList()
        return arr.asJsonArray.mapNotNull { gloss(it) }.map { clean(it) }.filter { it.isNotBlank() }
    }

    fun gloss(e: JsonElement): String? = when {
        e.isJsonPrimitive -> e.asString
        e.isJsonObject -> {
            val o = e.asJsonObject
            when (o.str("type")) {
                "text" -> o.str("text")
                "structured-content" -> StringBuilder().also { render(o.get("content"), it) }.toString()
                else -> null // image etc.
            }
        }
        else -> null // [uninflected, rules] deinflection entries
    }

    private fun render(e: JsonElement?, sb: StringBuilder) {
        when {
            e == null || e.isJsonNull -> Unit
            e.isJsonPrimitive -> sb.append(e.asString)
            e.isJsonArray -> e.asJsonArray.forEach { render(it, sb) }
            e.isJsonObject -> renderNode(e.asJsonObject, sb)
        }
    }

    private fun renderNode(o: JsonObject, sb: StringBuilder) {
        when (val tag = o.str("tag")) {
            "img", "rt", "rp" -> return
            "br" -> { sb.append('\n'); return }
            "ruby" -> { render(o.get("content"), sb); return }
            "ul", "ol" -> {
                newline(sb)
                val items = (o.get("content") as? JsonArray)?.toList() ?: listOfNotNull(o.get("content"))
                items.forEach { item ->
                    val inner = StringBuilder()
                    if (item.isJsonObject && item.asJsonObject.str("tag") == "li") render(item.asJsonObject.get("content"), inner) else render(item, inner)
                    val t = clean(inner.toString())
                    if (t.isNotEmpty()) { newline(sb); sb.append("• ").append(t) }
                }
                newline(sb); return
            }
            "li" -> { newline(sb); sb.append("• "); render(o.get("content"), sb); newline(sb); return }
            "div", "p", "details", "summary", "table", "tr" -> { newline(sb); render(o.get("content"), sb); newline(sb); return }
            "td", "th" -> { render(o.get("content"), sb); sb.append(' '); return }
            else -> { if (tag != null || o.has("content")) render(o.get("content"), sb) }
        }
    }

    private fun newline(sb: StringBuilder) { if (sb.isNotEmpty() && sb.last() != '\n') sb.append('\n') }

    private fun clean(s: String) = s.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")

    private fun JsonObject.str(k: String): String? = get(k)?.takeIf { it.isJsonPrimitive }?.asString

    /** Counts Japanese (kana/kanji) vs Latin letters, for monolingual detection. */
    fun scriptCounts(s: String, acc: LongArray) {
        for (c in s) {
            when {
                c in '぀'..'ヿ' || c in '一'..'鿿' || c in '㐀'..'䶿' -> acc[0]++
                c in 'a'..'z' || c in 'A'..'Z' -> acc[1]++
            }
        }
    }
}
