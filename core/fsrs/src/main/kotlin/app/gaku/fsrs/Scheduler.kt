package app.gaku.fsrs

/**
 * FROZEN CONTRACT (other modules compile against this). Pure Kotlin, no Android.
 * Times are epoch milliseconds. Model math (FSRS-7 / FSRS-6) is separate from app policy (learning steps, fuzz).
 */
enum class Rating(val value: Int) { AGAIN(1), HARD(2), GOOD(3), EASY(4) }

enum class Phase { NEW, LEARNING, REVIEW, RELEARNING }

data class CardState(
    val phase: Phase = Phase.NEW,
    /** Long-term stability in days (0 for NEW). */
    val stability: Double = 0.0,
    val difficulty: Double = 0.0,
    /** FSRS-7 short-term ("fast") stability in days; null for models without it. */
    val fastStability: Double? = null,
    val due: Long = 0L,
    val lastReview: Long? = null,
    val reps: Int = 0,
    val lapses: Int = 0,
    /** Index into the learning/relearning steps while in LEARNING/RELEARNING. */
    val step: Int = 0,
)

data class SchedulerConfig(
    val desiredRetention: Double = 0.90,
    val learningStepsMinutes: List<Int> = listOf(1, 10),
    val relearningStepsMinutes: List<Int> = listOf(10),
    val maximumIntervalDays: Int = 36500,
    val enableFuzz: Boolean = true,
    /** Model weights; null = the model's published defaults. */
    val weights: DoubleArray? = null,
)

interface Scheduler {
    /** e.g. "FSRS-7" */
    val name: String
    val config: SchedulerConfig
    /** New state after reviewing [state] with [rating] at [now]. Deterministic for the same inputs (fuzz seeded from state). */
    fun review(state: CardState, rating: Rating, now: Long): CardState
    /** The four possible outcomes, for interval previews on the grade buttons. */
    fun preview(state: CardState, now: Long): Map<Rating, CardState> = Rating.entries.associateWith { review(state, it, now) }
    /** Probability of recall at [now] (1.0 for NEW). */
    fun retrievability(state: CardState, now: Long): Double
}

object Schedulers {
    const val FSRS7 = "FSRS-7"
    const val FSRS6 = "FSRS-6"
    val available = listOf(FSRS7, FSRS6)

    /** Implemented by the FSRS work package. */
    fun create(version: String = FSRS7, config: SchedulerConfig = SchedulerConfig()): Scheduler = SchedulerFactory.create(version, config)
}
