package app.gaku.fsrs

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Pure FSRS-6 model math (21 weights, trainable decay w[20]), ported from py-fsrs v6.3.4 `fsrs/scheduler.py`.
 * Times are days. No scheduling policy here.
 */
class Fsrs6Model(weights: DoubleArray? = null) {
    val w: DoubleArray = (weights ?: DEFAULT_WEIGHTS).copyOf().also {
        require(it.size == 21 && it.all(Double::isFinite)) { "FSRS-6 requires exactly 21 finite weights, got ${it.size}" }
    }
    val decay = -w[20]
    val factor = 0.9.pow(1 / decay) - 1

    fun retrievability(elapsedDays: Double, stability: Double): Double = (1 + factor * max(elapsedDays, 0.0) / stability).pow(decay)

    /** Unrounded interval in days for [desiredRetention]. */
    fun rawInterval(stability: Double, desiredRetention: Double): Double = (stability / factor) * (desiredRetention.pow(1 / decay) - 1)

    fun initStability(grade: Int) = max(w[grade - 1], S_MIN)

    fun initDifficulty(grade: Int, clamp: Boolean = true): Double {
        val d = w[4] - exp(w[5] * (grade - 1)) + 1
        return if (clamp) d.coerceIn(D_MIN, D_MAX) else d
    }

    fun nextDifficulty(d: Double, grade: Int): Double {
        val delta = -(w[6] * (grade - 3))
        val damped = d + (10.0 - d) * delta / 9.0
        return (w[7] * initDifficulty(4, clamp = false) + (1 - w[7]) * damped).coerceIn(D_MIN, D_MAX)
    }

    /** Same-day review stability. */
    fun shortTermStability(s: Double, grade: Int): Double {
        var inc = exp(w[17] * (grade - 3 + w[18])) * s.pow(-w[19])
        if (grade >= 2) inc = max(inc, 1.0)
        return max(s * inc, S_MIN)
    }

    fun nextStability(d: Double, s: Double, r: Double, grade: Int): Double {
        val next = if (grade == 1) {
            val longTerm = w[11] * d.pow(-w[12]) * ((s + 1).pow(w[13]) - 1) * exp((1 - r) * w[14])
            val shortTerm = s / exp(w[17] * w[18])
            min(longTerm, shortTerm)
        } else {
            val hard = if (grade == 2) w[15] else 1.0
            val easy = if (grade == 4) w[16] else 1.0
            s * (1 + exp(w[8]) * (11 - d) * s.pow(-w[9]) * (exp((1 - r) * w[10]) - 1) * hard * easy)
        }
        return max(next, S_MIN)
    }

    companion object {
        val DEFAULT_WEIGHTS = doubleArrayOf(
            0.212, 1.2931, 2.3065, 8.2956, 6.4133, 0.8334, 3.0194, 0.001, 1.8722, 0.1666, 0.796,
            1.4835, 0.0614, 0.2629, 1.6483, 0.6014, 1.8729, 0.5425, 0.0912, 0.0658, 0.1542,
        )
        const val S_MIN = 0.001
        const val D_MIN = 1.0
        const val D_MAX = 10.0
    }
}
