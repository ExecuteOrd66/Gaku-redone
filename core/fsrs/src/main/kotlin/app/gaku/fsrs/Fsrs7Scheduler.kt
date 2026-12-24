package app.gaku.fsrs

import kotlin.math.max
import kotlin.math.min

/**
 * FSRS-7 scheduler. Policy mirrors ts-fsrs v6.0.1 `DefaultScheduler({ version: 'FSRS-7' })`:
 * fractional-day intervals, learning/relearning steps with model override (a longer model interval replaces the step),
 * graduating interval 1 day, maximum interval, monotonic intervals across grades, optional deterministic fuzz.
 */
internal class Fsrs7Scheduler(override val config: SchedulerConfig) : Scheduler {
    override val name = Schedulers.FSRS7
    val model = Fsrs7Model(config.weights)

    private class Step(val days: Double, val nextStep: Int)

    private fun memoryOf(s: CardState) =
        if (s.phase == Phase.NEW) Fsrs7Memory.ZERO else Fsrs7Memory(s.stability, s.fastStability ?: s.stability * 0.8, s.difficulty)

    private fun elapsedDays(s: CardState, now: Long): Double =
        if (s.phase == Phase.NEW) 0.0 else max(0.0, (now - (s.lastReview ?: s.due)) / MS_PER_DAY)

    override fun retrievability(state: CardState, now: Long): Double =
        if (state.phase == Phase.NEW) 1.0 else model.retrievability(elapsedDays(state, now), memoryOf(state))

    /** ts-fsrs `calculateLearningSteps`, in days (rounded to whole seconds). */
    private fun learningSteps(phase: Phase, step: Int): Pair<Boolean, Map<Int, Step>> {
        val list = if (phase == Phase.RELEARNING || phase == Phase.REVIEW) config.relearningStepsMinutes else config.learningStepsMinutes
        if (list.isEmpty() || step >= list.size) return list.isNotEmpty() to emptyMap()
        fun d(minutes: Double) = Math.round(max(0.0, minutes) * 60).toDouble() / 60 / 1440
        val res = mutableMapOf<Int, Step>()
        if (phase == Phase.REVIEW) {
            res[1] = Step(d(list[max(0, step)].toDouble()), 0)
        } else {
            val first = list[0].toDouble()
            val second = list.getOrNull(1)?.toDouble()
            res[1] = Step(d(first), 0)
            res[2] = Step(d(if (second == null) first * 1.5 else (first + second) / 2), step)
            val nextUnit = list.getOrNull(step + 1)
            if (nextUnit != null) {
                val nextMinutes = if (step == 0 && second != null) second else nextUnit.toDouble()
                if (nextMinutes > 0) res[3] = Step(d(nextMinutes), step + 1)
            }
        }
        return true to res.filterValues { it.days > 0 }
    }

    override fun review(state: CardState, rating: Rating, now: Long): CardState {
        val g = rating.value
        val elapsed = elapsedDays(state, now)
        val mem = memoryOf(state)
        val r = if (state.phase == Phase.NEW) null else model.retrievability(elapsed, mem)
        val next = (1..4).associateWith { model.nextState(mem, elapsed, it, r) }
        val (hasSteps, steps) = learningSteps(state.phase, state.step)
        val fuzzFactor = if (config.enableFuzz) Fuzz.factor(state) else null
        val maxIvl = config.maximumIntervalDays.toDouble()

        fun modelInterval(grade: Int): Double {
            val ivl = model.nextInterval(next.getValue(grade), config.desiredRetention)
            return if (fuzzFactor == null || ivl < 2.5) ivl else Fuzz.apply(ivl, fuzzFactor, elapsed, config.maximumIntervalDays)
        }
        val overrides = BooleanArray(5)
        // ts-fsrs getLearningStepInterval, allowModelOverride = true, graduatingInterval = 1
        fun stepped(grade: Int): Double {
            val step = steps[grade]?.days
            val ivl = when {
                grade == 1 -> if (step == null) modelInterval(1) else max(step, min(modelInterval(1), GRADUATING))
                step == null -> if (hasSteps) max(modelInterval(grade), GRADUATING) else modelInterval(grade)
                else -> max(step, modelInterval(grade))
            }
            overrides[grade] = step != null && ivl != step
            return ivl
        }

        var days = monotonic((1..g).map { stepped(it) }, maxIvl)
        days = min(days, maxIvl)
        // stepped(g) was evaluated last, so overrides[g] belongs to this grade.
        steps[g]?.let { if (!overrides[g]) days = it.days }

        val learning = (g == 1 && overrides[1]) || days < GRADUATING
        val phase = if (!learning) Phase.REVIEW else when (state.phase) {
            Phase.NEW -> Phase.LEARNING
            Phase.REVIEW -> Phase.RELEARNING
            else -> state.phase
        }
        val m = next.getValue(g)
        return state.copy(
            phase = phase,
            stability = m.stability,
            difficulty = m.difficulty,
            fastStability = m.stabilityFast,
            due = now + (max(0.0, days) * MS_PER_DAY).toLong(),
            lastReview = now,
            reps = state.reps + 1,
            lapses = state.lapses + if (g == 1 && state.phase == Phase.REVIEW) 1 else 0,
            step = if (learning) steps[g]?.nextStep?.coerceAtLeast(0) ?: 0 else 0,
        )
    }

    /** ts-fsrs `calculateScheduleDay`: the last candidate, kept after every lower grade's interval. */
    private fun monotonic(c: List<Double>, maximumInterval: Double): Double {
        fun sec(d: Double) = Math.round(d * 86400)
        var scheduled: Double? = null
        var subDay = c[0]
        for (i in c.indices) {
            val ivl = c[i]
            if (ivl >= 1) {
                scheduled = min(scheduled?.let { max(ivl, it + 1) } ?: ivl, maximumInterval)
            } else if (scheduled == null && i > 0) {
                val raised = max(ivl, subDay)
                subDay = if (subDay > 0 && sec(ivl) >= sec(c[i - 1]) && sec(raised) == sec(subDay)) subDay + 1.0 / 86400 else raised
            }
        }
        return scheduled ?: subDay
    }

    companion object {
        const val MS_PER_DAY = 86_400_000.0
        const val GRADUATING = 1.0
    }
}
