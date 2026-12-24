package app.gaku.fsrs

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * FSRS-6 scheduler. Policy mirrors py-fsrs v6.3.4 `Scheduler.review_card`: whole-day intervals (>= 1 day),
 * learning/relearning steps, same-day short-term stability, maximum interval, optional deterministic fuzz on Review.
 * NEW is treated as py-fsrs' fresh Learning card (step 0, no memory state).
 */
internal class Fsrs6Scheduler(override val config: SchedulerConfig) : Scheduler {
    override val name = Schedulers.FSRS6
    val model = Fsrs6Model(config.weights)

    override fun retrievability(state: CardState, now: Long): Double {
        val last = state.lastReview ?: return 1.0
        if (state.phase == Phase.NEW || state.stability <= 0) return 1.0
        return model.retrievability((now - last) / MS_PER_DAY, state.stability)
    }

    /** py-fsrs `_next_interval`: Python round (half-even), clamped to [1, maximum]. */
    private fun interval(stability: Double): Double =
        min(max(Math.rint(model.rawInterval(stability, config.desiredRetention)), 1.0), config.maximumIntervalDays.toDouble())

    override fun review(state: CardState, rating: Rating, now: Long): CardState {
        val g = rating.value
        val daysSince = state.lastReview?.let { floor((now - it) / MS_PER_DAY) }
        val fresh = state.phase == Phase.NEW || state.stability <= 0
        val (s, d) = when {
            fresh -> model.initStability(g) to model.initDifficulty(g)
            daysSince != null && daysSince < 1 -> model.shortTermStability(state.stability, g) to model.nextDifficulty(state.difficulty, g)
            else -> {
                val r = model.retrievability(daysSince ?: 0.0, state.stability)
                model.nextStability(state.difficulty, state.stability, r, g) to model.nextDifficulty(state.difficulty, g)
            }
        }
        var phase: Phase
        var step = state.step
        var ivlDays: Double // whole days for Review, fractional minutes-derived for steps

        fun minutes(m: Double) = m / 1440.0
        when (state.phase) {
            Phase.REVIEW -> {
                if (g == 1 && config.relearningStepsMinutes.isNotEmpty()) {
                    phase = Phase.RELEARNING; step = 0; ivlDays = minutes(config.relearningStepsMinutes[0].toDouble())
                } else {
                    phase = Phase.REVIEW; step = 0; ivlDays = interval(s)
                }
            }
            else -> {
                val steps = if (state.phase == Phase.RELEARNING) config.relearningStepsMinutes else config.learningStepsMinutes
                if (steps.isEmpty() || (step >= steps.size && g >= 2)) {
                    phase = Phase.REVIEW; step = 0; ivlDays = interval(s)
                } else {
                    phase = if (state.phase == Phase.NEW) Phase.LEARNING else state.phase
                    when (g) {
                        1 -> { step = 0; ivlDays = minutes(steps[0].toDouble()) }
                        2 -> ivlDays = when {
                            step == 0 && steps.size == 1 -> minutes(steps[0] * 1.5)
                            step == 0 -> minutes((steps[0] + steps[1]) / 2.0)
                            else -> minutes(steps[min(step, steps.size - 1)].toDouble())
                        }
                        3 -> if (step + 1 >= steps.size) {
                            phase = Phase.REVIEW; step = 0; ivlDays = interval(s)
                        } else {
                            step += 1; ivlDays = minutes(steps[step].toDouble())
                        }
                        else -> { phase = Phase.REVIEW; step = 0; ivlDays = interval(s) }
                    }
                }
            }
        }
        if (config.enableFuzz && phase == Phase.REVIEW && ivlDays >= 2.5) {
            ivlDays = Fuzz.apply(ivlDays, Fuzz.factor(state), null, config.maximumIntervalDays)
        }
        return state.copy(
            phase = phase, stability = s, difficulty = d, fastStability = null,
            due = now + Math.round(ivlDays * MS_PER_DAY), lastReview = now,
            reps = state.reps + 1, lapses = state.lapses + if (g == 1 && state.phase == Phase.REVIEW) 1 else 0,
            step = step,
        )
    }

    companion object {
        const val MS_PER_DAY = 86_400_000.0
    }
}
