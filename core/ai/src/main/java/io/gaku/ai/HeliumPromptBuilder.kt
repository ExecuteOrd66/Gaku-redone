package io.gaku.ai

/**
 * Builds the system instruction and structured user prompt for Japanese nuance explanations.
 *
 * Output is designed to be crisp, scannable, and directly renderable inside a compact Android
 * overlay bottom sheet across exactly five Markdown sections:
 * 1. Natural Translation
 * 2. Literal Breakdown
 * 3. Grammar & Particles
 * 4. Nuance & Register
 * 5. Key Vocabulary / Idioms
 */
object HeliumPromptBuilder {

    const val SECTION_NATURAL_TRANSLATION = "## Natural Translation"
    const val SECTION_LITERAL_BREAKDOWN = "## Literal Breakdown"
    const val SECTION_GRAMMAR_PARTICLES = "## Grammar & Particles"
    const val SECTION_NUANCE_REGISTER = "## Nuance & Register"
    const val SECTION_KEY_VOCABULARY = "## Key Vocabulary / Idioms"

    val EXPECTED_SECTIONS: List<String> = listOf(
        SECTION_NATURAL_TRANSLATION,
        SECTION_LITERAL_BREAKDOWN,
        SECTION_GRAMMAR_PARTICLES,
        SECTION_NUANCE_REGISTER,
        SECTION_KEY_VOCABULARY,
    )

    fun buildSystemInstruction(targetLanguage: String = HeliumConfig.DEFAULT_TARGET_LANGUAGE): String {
        val lang = targetLanguage.trim().ifEmpty { HeliumConfig.DEFAULT_TARGET_LANGUAGE }
        return buildString {
            appendLine("You are an expert Japanese language tutor specializing in anime, manga, visual novels, games, and natural spoken/written Japanese.")
            appendLine("Respond in $lang using clean, scannable Markdown with ZERO preamble or closing filler.")
            appendLine("Use EXACTLY these 5 level-2 Markdown headings in order:")
            appendLine(SECTION_NATURAL_TRANSLATION)
            appendLine("- One concise, idiomatic $lang translation capturing the speaker's intent and tone.")
            appendLine(SECTION_LITERAL_BREAKDOWN)
            appendLine("- Clause-by-clause mapping showing how each Japanese segment builds the meaning, with kana readings in parentheses for kanji (e.g. 食べる（たべる）).")
            appendLine(SECTION_GRAMMAR_PARTICLES)
            appendLine("- Short bullet points explaining key grammatical constructions, verb/adjective conjugations, contractions, and particle roles.")
            appendLine(SECTION_NUANCE_REGISTER)
            appendLine("- Concise notes on politeness/keigo, casual/slang tone, gendered speech, emotional subtext, or pragmatic implication.")
            appendLine(SECTION_KEY_VOCABULARY)
            appendLine("- Bulleted list of the focus word (if provided) plus tricky idioms, set phrases, or kanji compounds with readings and contextual glosses.")
            appendLine("If an image crop of the original screen text is attached and the OCR sentence contains a misread character, briefly note the visual correction at the top of $SECTION_NATURAL_TRANSLATION and explain the true text.")
            append("Keep every section tight and high-signal for reading inside a mobile overlay sheet.")
        }
    }

    fun buildUserPrompt(request: ExplainRequest): String {
        val sentence = request.sentence.trim()
        val selectedWord = request.selectedWord?.trim()?.takeIf { it.isNotEmpty() }
        val contextLines = request.previousLines
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .takeLast(MAX_CONTEXT_LINES)

        return buildString {
            appendLine("Explain this Japanese sentence in ${request.targetLanguage.trim().ifEmpty { HeliumConfig.DEFAULT_TARGET_LANGUAGE }}:")
            appendLine()
            appendLine("Sentence:")
            appendLine(sentence)
            if (selectedWord != null) {
                appendLine()
                appendLine("Focus word/expression: $selectedWord")
            }
            if (contextLines.isNotEmpty()) {
                appendLine()
                appendLine("Previous dialogue/text lines (for continuity only — explain the Sentence above):")
                contextLines.forEachIndexed { idx, line ->
                    appendLine("${idx + 1}. $line")
                }
            }
            if (request.cropJpegBytes != null && request.cropJpegBytes.isNotEmpty()) {
                appendLine()
                append("An image crop of the original screen text is attached; cross-check the OCR sentence against the image if any character appears misrecognized.")
            }
        }.trimEnd()
    }

    private const val MAX_CONTEXT_LINES = 2
}

/**
 * Tiny in-memory ring buffer storing the last 1–2 OCR sentences for visual novel / manga
 * dialogue continuity when building [ExplainRequest.previousLines].
 */
class RecentLinesRingBuffer(
    private val capacity: Int = 2,
) {
    private val lock = Any()
    private val lines = ArrayDeque<String>(capacity)

    init {
        require(capacity > 0) { "capacity must be positive" }
    }

    fun record(sentence: String) = synchronized(lock) {
        val clean = sentence.trim()
        if (clean.isEmpty()) return
        if (lines.lastOrNull() == clean) return
        if (lines.size >= capacity) {
            lines.removeFirst()
        }
        lines.addLast(clean)
    }

    /**
     * Returns prior lines excluding [currentSentence] if it is already the most recent entry.
     */
    fun previousLinesFor(currentSentence: String): List<String> = synchronized(lock) {
        val clean = currentSentence.trim()
        if (lines.lastOrNull() == clean) {
            lines.dropLast(1)
        } else {
            lines.toList()
        }
    }

    fun clear() = synchronized(lock) {
        lines.clear()
    }
}
