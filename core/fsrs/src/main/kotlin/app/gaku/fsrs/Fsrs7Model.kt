package app.gaku.fsrs

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** FSRS-7 memory state: long-term stability, short-term ("fast") stability, difficulty. */
data class Fsrs7Memory(val stability: Double, val stabilityFast: Double, val difficulty: Double) {
    val isZero get() = stability == 0.0 && stabilityFast == 0.0 && difficulty == 0.0

    companion object {
        val ZERO = Fsrs7Memory(0.0, 0.0, 0.0)
    }
}

/**
 * Pure FSRS-7 model math (dual-trace forgetting curve), ported from fsrs-rs v7.0.0 `model_v7.rs`
 * via ts-fsrs v6.0.1 `models/fsrs-7/algorithm.ts`. Times are fractional days. No scheduling policy here.
 */
class Fsrs7Model(weights: DoubleArray? = null) {
    val w: DoubleArray = (weights ?: DEFAULT_WEIGHTS).copyOf().also {
        require(it.size == 34 && it.all(Double::isFinite)) { "FSRS-7 requires exactly 34 finite weights, got ${it.size}" }
    }

    private class Fast(val decay: Double, val scale: Double)
    private class Curve(val fast: Fast, val decay: Double, val scale: Double, val weight1: Double, val weight2: Double, val total: Double)

    /** Retrievability and its derivative w.r.t. elapsed days. */
    data class CurvePoint(val retrievability: Double, val derivative: Double)

    private fun prepareFast(s: Double): Fast {
        val decay = -(w[23] * s.pow(w[33] - 0.3)).coerceIn(0.01, 0.95)
        val factor = exp(min(ln(w[25]) / decay, 60.0)) - 1
        return Fast(decay, factor / s)
    }

    private fun fastRecall(t: Double, f: Fast): Pair<Double, Double> {
        val base = 1 + f.scale * max(t, 0.0)
        return base.pow(f.decay) to f.decay * base.pow(f.decay - 1) * f.scale
    }

    private fun prepareCurve(m: Fsrs7Memory): Curve {
        val s = m.stability.coerceIn(S_MIN, S_MAX)
        val sFast = m.stabilityFast.coerceIn(S_MIN, S_MAX)
        val d = m.difficulty.coerceIn(D_MIN, D_MAX)
        val fast = prepareFast(sFast)
        val decay = -w[24].coerceIn(0.01, 0.95)
        val scale = ((w[26].pow(1 / decay) - 1) * exp((d - 5) * (w[32] - 0.3))) / s
        val weight1 = w[27] * sFast.pow(-w[29])
        val weight2 = w[28] * s.pow(w[30]) * exp((d - 5) * (w[31] - 0.5))
        return Curve(fast, decay, scale, weight1, weight2, weight1 + weight2)
    }

    private fun compute(t: Double, c: Curve): CurvePoint {
        val days = max(t, 0.0)
        val (fr, fd) = fastRecall(days, c.fast)
        val base = 1 + c.scale * days
        val slow = base.pow(c.decay)
        val deriv = c.decay * base.pow(c.decay - 1) * c.scale
        return CurvePoint(
            ((c.weight1 * fr + c.weight2 * slow) / c.total) * (1 - 2e-5) + 1e-5,
            ((c.weight1 * fd + c.weight2 * deriv) / c.total) * (1 - 2e-5),
        )
    }

    fun curve(elapsedDays: Double, m: Fsrs7Memory): CurvePoint = compute(elapsedDays, prepareCurve(m))

    fun retrievability(elapsedDays: Double, m: Fsrs7Memory): Double = curve(elapsedDays, m).retrievability

    fun initStability(grade: Int): Double = w[grade - 1].coerceIn(S_MIN, S_MAX)

    fun initDifficulty(grade: Int): Double = w[4] - exp(w[5] * (grade - 1)) + 1

    /** Raw fractional days until retrievability drops to [desiredRetention]. Newton on log t with bisection fallback. */
    fun nextInterval(m: Fsrs7Memory, desiredRetention: Double): Double {
        require(desiredRetention.isFinite() && desiredRetention > 0 && desiredRetention < 1) { "Desired retention must be in (0,1)" }
        val target = desiredRetention.coerceIn(DR_MIN, DR_MAX)
        if (target >= DR_MAX) return 0.0
        val s = m.stability.coerceIn(S_MIN, S_MAX)
        val sFast = m.stabilityFast.coerceIn(S_MIN, S_MAX)
        val maxS = max(s, sFast)
        val c = prepareCurve(m)
        var logT = ln(maxS)
        for (i in 0 until 7) {
            logT = logT.coerceIn(LOG_MIN_T, LOG_S_MAX)
            val t = exp(logT).coerceIn(MIN_T, S_MAX)
            val p = compute(t, c)
            logT -= ((p.retrievability - target) / min(p.derivative * t, -1e-12)).coerceIn(-4.0, 4.0)
            if (!logT.isFinite()) break
        }
        val interval = exp(logT).coerceIn(0.0, S_MAX)
        if (abs(compute(interval, c).retrievability - target) <= 1e-3) return interval
        var low = 0.0
        var high = min(max(maxS, 1.0), S_MAX)
        while (compute(high, c).retrievability > target && high < S_MAX) high = min(high * 2, S_MAX)
        repeat(50) {
            val mid = (low + high) / 2
            if (compute(mid, c).retrievability > target) low = mid else high = mid
        }
        return (low + high) / 2
    }

    private fun nextStability(s: Double, d: Double, r: Double, grade: Int, start: Int): Double {
        val fail = w[start + 3] * ((s + 1).pow(w[start + 4]) - 1) * exp((1 - r) * w[start + 5])
        val pls = min(s, fail)
        if (grade == 1) return pls
        val hardPenalty = if (grade == 2) w[start + 6] else 1.0
        val easyBonus = if (grade == 4) w[start + 7] else 1.0
        val increase = exp(w[start] - 1.5) * (11 - d) * s.pow(-w[start + 1]) * (exp((1 - r) * w[start + 2]) - 1) * hardPenalty * easyBonus + 1
        return max(pls, s * increase)
    }

    /** Memory state after rating [grade] (1..4) at [elapsedDays] since the last review. [r] overrides the curve value. */
    fun nextState(memory: Fsrs7Memory?, elapsedDays: Double, grade: Int, r: Double? = null): Fsrs7Memory {
        require(grade in 1..4) { "Invalid grade $grade" }
        val st = memory ?: Fsrs7Memory.ZERO
        if (st.isZero) {
            val s = initStability(grade)
            return Fsrs7Memory(
                roundTo8(s).coerceIn(S_MIN, S_MAX),
                roundTo8(s * 0.8).coerceIn(S_MIN, S_MAX),
                roundTo8(initDifficulty(grade)).coerceIn(D_MIN, D_MAX),
            )
        }
        require(st.stability > 0 && st.stabilityFast > 0) { "Invalid FSRS-7 memory state: both stabilities must be positive" }
        val s = st.stability.coerceIn(S_MIN, S_MAX)
        val sFast = st.stabilityFast.coerceIn(S_MIN, S_MAX)
        val d = st.difficulty.coerceIn(D_MIN, D_MAX)
        val rr = r ?: compute(elapsedDays, prepareCurve(st)).retrievability
        val stability = nextStability(s, d, rr, grade, 7)
        var stabilityFast = nextStability(sFast, d, fastRecall(elapsedDays, prepareFast(sFast)).first, grade, 15)
        if (grade == 1) stabilityFast = min(stabilityFast, stability * 0.8)
        var deltaD = -w[6] * (grade - 3)
        if (grade == 1) deltaD *= rr + 0.1
        val difficulty = 0.01 * initDifficulty(4) + 0.99 * (d + ((10 - d) * deltaD) / 9)
        return Fsrs7Memory(
            roundTo8(stability).coerceIn(S_MIN, S_MAX),
            roundTo8(stabilityFast).coerceIn(S_MIN, S_MAX),
            roundTo8(difficulty).coerceIn(D_MIN, D_MAX),
        )
    }

    companion object {
        /** fsrs-rs v7.0.0 `inference_v7.rs` DEFAULT_PARAMETERS. */
        val DEFAULT_WEIGHTS = doubleArrayOf(
            0.1104, 2.2395, 3.9221, 11.7841, 6.1686, 0.6457, 3.6807, 1.9795, 0.0, 1.3826, 0.7024, 0.5999,
            0.8146, 0.6398, 1.0, 1.3207, 0.6707, 3.8668, 0.4416, 0.0934, 1.8631, 0.6162, 1.0869, 0.1567,
            0.0801, 0.2421, 0.9464, 0.1433, 0.7145, 0.0, 0.5667, 0.3734, 0.5333, 0.3048,
        )
        const val S_MIN = 0.0001
        const val S_MAX = 36500.0
        const val D_MIN = 1.0
        const val D_MAX = 10.0
        const val MIN_T = 1.0 / 86400
        val LOG_MIN_T = ln(MIN_T)
        val LOG_S_MAX = ln(S_MAX)
        const val DR_MIN = 0.0001
        const val DR_MAX = 0.9999

        /** JS `Math.round(x * 1e8) / 1e8`. */
        internal fun roundTo8(x: Double) = kotlin.math.floor(x * 1e8 + 0.5) / 1e8
    }
}
