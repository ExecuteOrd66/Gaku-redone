package app.gaku.fsrs

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Deterministic interval fuzz (ts-fsrs / py-fsrs fuzz ranges), seeded from the card state so preview() == review(). */
internal object Fuzz {
    private class Range(val start: Double, val end: Double, val factor: Double)
    private val RANGES = listOf(Range(2.5, 7.0, 0.15), Range(7.0, 20.0, 0.1), Range(20.0, Double.POSITIVE_INFINITY, 0.05))

    /** JS Math.round. */
    private fun jsRound(x: Double) = floor(x + 0.5)

    /** Inclusive [min, max] whole-day fuzz range. [elapsedDays] null = no "past elapsed" floor (py-fsrs behaviour). */
    fun range(interval: Double, elapsedDays: Double?, maximumInterval: Int): Pair<Double, Double> {
        var delta = 1.0
        for (r in RANGES) delta += r.factor * max(min(interval, r.end) - r.start, 0.0)
        val capped = min(interval, maximumInterval.toDouble())
        var lo = max(2.0, jsRound(capped - delta))
        val hi = min(jsRound(capped + delta), maximumInterval.toDouble())
        if (elapsedDays != null && capped > elapsedDays) lo = max(lo, elapsedDays + 1)
        lo = min(lo, hi)
        return lo to hi
    }

    fun apply(interval: Double, factor: Double, elapsedDays: Double?, maximumInterval: Int): Double {
        val (lo, hi) = range(interval, elapsedDays, maximumInterval)
        return min(floor(factor * (hi - lo + 1) + lo), maximumInterval.toDouble())
    }

    /** Uniform [0,1) factor from FNV-1a + mulberry32 over the card's identity-ish state. */
    fun factor(state: CardState): Double {
        val seed = "${state.reps}|${state.lastReview}|${state.due}|${state.lapses}"
        var h = 0x811c9dc5.toInt()
        for (ch in seed) { h = h xor ch.code; h *= 0x01000193 }
        var t = h + 0x6d2b79f5
        t = (t xor (t ushr 15)) * (t or 1)
        t = t xor (t + (t xor (t ushr 7)) * (t or 61))
        return ((t xor (t ushr 14)).toLong() and 0xffffffffL).toDouble() / 4294967296.0
    }
}
