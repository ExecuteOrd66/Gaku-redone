package app.gaku.fsrs.tools

import app.gaku.fsrs.CardState
import app.gaku.fsrs.Rating
import app.gaku.fsrs.SchedulerConfig
import app.gaku.fsrs.Schedulers

/**
 * Prints review sequences in the same format as the ts-fsrs 6.0.1 (FSRS-7) and py-fsrs 6.3.4 (FSRS-6) reference
 * scripts, fuzz disabled. Run: ./gradlew :core:fsrs:verifyFsrs
 */
fun main() {
    val t0 = 1767225600000L // 2026-01-01T00:00Z
    val day = 86_400_000L
    val seqs = linkedMapOf(
        "A" to (listOf(3, 3, 2, 1, 3, 4) to null),
        "B" to (listOf(1, 1, 3, 3, 3, 2, 3) to null),
        "C" to (listOf(4, 3, 1, 3, 3) to null),
        "D" to (listOf(3, 3, 3, 1, 3, 3) to listOf(0L, 60_000L, 3_600_000L, 2 * day, 2 * day + 300_000L, 5 * day)),
    )
    for (version in Schedulers.available) {
        val s = Schedulers.create(version, SchedulerConfig(enableFuzz = false))
        println("# $version")
        for ((k, v) in seqs) {
            val (ratings, at) = v
            var card = CardState(due = t0)
            var now = t0
            ratings.forEachIndexed { i, g ->
                now = if (at != null) t0 + at[i] else if (i > 0) card.due else t0
                val preview = s.preview(card, now)
                card = s.review(card, Rating.entries.first { it.value == g }, now)
                check(preview.getValue(Rating.entries.first { it.value == g }) == card) { "preview != review" }
                if (version == Schedulers.FSRS7) {
                    println("$k $i $g ${card.phase.ordinal} ${card.stability} ${card.fastStability} ${card.difficulty} ${card.due} ${card.step}")
                } else {
                    println("$k $i $g ${card.phase.ordinal - 1} ${card.stability} ${card.difficulty} ${card.due} ${card.step}")
                }
            }
        }
    }
    // Fuzz sanity: deterministic, and preview matches review.
    val f = Schedulers.create()
    var c = CardState(due = t0)
    var now = t0
    repeat(8) { c = f.review(c, Rating.GOOD, now); now = c.due }
    println("# fuzz FSRS-7 after 8x GOOD: due=${c.due} R(now)=${f.retrievability(c, c.due)} preview==review: ${f.preview(c, now)[Rating.GOOD] == f.review(c, Rating.GOOD, now)}")
}
