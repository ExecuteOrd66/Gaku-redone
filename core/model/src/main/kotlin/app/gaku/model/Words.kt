package app.gaku.model

enum class WordStatus(val code: Int, val label: String, val color: Int) {
    UNKNOWN(0, "UNKNOWN", 0xFF3498DB.toInt()),
    LEARNING(1, "LEARNING", 0xFFE67E22.toInt()),
    KNOWN(2, "KNOWN", 0xFF2ECC71.toInt()),
    MATURE(3, "MATURE", 0xFF9B59B6.toInt()),
    DISMISSED(4, "DISMISSED", 0x8095A5A6.toInt()),
    DUE(5, "DUE", 0xFFE74C3C.toInt()),
    MASTERED(6, "MASTERED", 0xFF27AE60.toInt());

    val isNew get() = this == UNKNOWN || this == DISMISSED

    companion object {
        fun of(code: Int) = entries.firstOrNull { it.code == code } ?: UNKNOWN
    }
}

data class Sense(
    val pos: List<String>,
    val glosses: List<String>,
    val misc: List<String> = emptyList(),
    val info: String = "",
)

data class KanjiInfo(
    val literal: String,
    val onyomi: List<String>,
    val kunyomi: List<String>,
    val meanings: List<String>,
    val strokes: Int?,
    val grade: Int?,
    val jlpt: Int?,
    val freq: Int?,
    val radical: String? = null,
    val etymology: String? = null,
)

/**
 * A token produced by any parser backend. [start]/[end] are UTF-16 offsets into the parsed text, so
 * word ↔ OCR-character alignment never drifts.
 */
data class ParsedWord(
    val surface: String,
    val start: Int,
    val end: Int,
    val lemma: String = surface,
    val reading: String = "",
    val senses: List<Sense> = emptyList(),
    val status: WordStatus = WordStatus.UNKNOWN,
    /** Pitch accent downstep positions in morae (0 = heiban). Empty = unknown. */
    val pitchAccents: List<Int> = emptyList(),
    val deinflection: String = "",
    val source: String = "",
    val meta: Map<String, String> = emptyMap(),
    /** Definitions from user-imported dictionaries (e.g. JP→JP Yomitan). Filled by the dictionary enrichment step. */
    val definitions: List<DictDefinition> = emptyList(),
) {
    val isLookupable get() = senses.isNotEmpty() || definitions.isNotEmpty() || meta.isNotEmpty()
}

/** FROZEN CONTRACT: one definition block from an imported dictionary. [monolingual] = Japanese-language glosses. */
data class DictDefinition(
    val dictionary: String,
    val term: String,
    val reading: String,
    val glosses: List<String>,
    val tags: List<String> = emptyList(),
    val monolingual: Boolean = false,
)

/** FROZEN CONTRACT: the review context captured when a word is mined/graded (sentence-context cards). */
data class CardContext(
    val sentence: String,
    /** UTF-16 span of the target word inside [sentence]. */
    val start: Int,
    val end: Int,
    val surface: String,
    val source: String = "",
)

data class ParsedText(val text: String, val words: List<ParsedWord>, val backend: String, val error: String? = null)

enum class Grade(val label: String, val jiten: Int, val jpdb: String) {
    NOTHING("Nothing", 1, "nothing"),
    SOMETHING("Something", 1, "something"),
    HARD("Hard", 2, "hard"),
    GOOD("Good", 3, "okay"),
    EASY("Easy", 4, "easy"),
}

enum class MiningAction { ADD, BLACKLIST, NEVER_FORGET, RESET }
