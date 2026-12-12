package com.rekanbridge.app

/**
 * Pure JVM logic for the set_range verb (v0.3.1): clamp, track position
 * fraction, verification tolerance, fallback tap point, and scroll-step
 * planning. No Android APIs, so it can be host-tested: test/RangeLogicTest.kt.
 *
 * Values are always in Android RangeInfo units (min..max, Float on the
 * Android side, Double here so comparison precision stays stable).
 */
object RangeLogic {

    /** Max ACTION_SCROLL_FORWARD/BACKWARD iterations in the set_range fallback. */
    const val MAX_SCROLL_STEPS = 40

    /** Minimum tolerance epsilon when the range is very small. */
    const val MIN_TOLERANCE = 1e-6

    enum class ScrollDir { FORWARD, BACKWARD }

    data class TapPoint(val x: Int, val y: Int)

    /** Clamp [value] into the [min]..[max] range (safe even if min/max are swapped). */
    fun clampValue(value: Double, min: Double, max: Double): Double {
        val lo = minOf(min, max)
        val hi = maxOf(min, max)
        return value.coerceIn(lo, hi)
    }

    /** 0..1 fraction of [value]'s position on the track; zero span -> 0. */
    fun fractionFor(value: Double, min: Double, max: Double): Double {
        val lo = minOf(min, max)
        val hi = maxOf(min, max)
        val span = hi - lo
        if (span <= 0.0) return 0.0
        return (clampValue(value, lo, hi) - lo) / span
    }

    /**
     * Verification tolerance: 1% of the span (about one fine slider
     * step), minimum [MIN_TOLERANCE].
     */
    fun toleranceFor(min: Double, max: Double): Double {
        val span = kotlin.math.abs(max - min)
        return maxOf(0.01 * span, MIN_TOLERANCE)
    }

    /** True when [cur] is already within tolerance of [target] (target clamped first). */
    fun isWithinTolerance(cur: Double, target: Double, min: Double, max: Double): Boolean =
        kotlin.math.abs(cur - clampValue(target, min, max)) <= toleranceFor(min, max)

    /** Vertical slider when the bounds height exceeds the width. */
    fun isVertical(width: Int, height: Int): Boolean = height > width

    /**
     * Tap point on the track for [value]: horizontal -> x = l + fraction*width,
     * y centered; vertical -> y = b - fraction*height (value grows upward),
     * x centered. The point is clamped inside the bounds (right/bottom edges exclusive).
     */
    fun tapPoint(
        l: Int, t: Int, r: Int, b: Int,
        value: Double, min: Double, max: Double,
        vertical: Boolean
    ): TapPoint {
        val fraction = fractionFor(value, min, max)
        val width = (r - l).coerceAtLeast(1)
        val height = (b - t).coerceAtLeast(1)
        return if (vertical) {
            val x = l + width / 2
            val y = Math.round(b - fraction * height).toInt().coerceIn(t, maxOf(t, b - 1))
            TapPoint(x.coerceIn(l, maxOf(l, r - 1)), y)
        } else {
            val x = Math.round(l + fraction * width).toInt().coerceIn(l, maxOf(l, r - 1))
            val y = t + height / 2
            TapPoint(x, y.coerceIn(t, maxOf(t, b - 1)))
        }
    }

    /**
     * Next scroll direction toward [target], or null when already within
     * tolerance. FORWARD raises the value (ACTION_SCROLL_FORWARD on a
     * slider), BACKWARD lowers it.
     */
    fun nextScrollDir(cur: Double, target: Double, min: Double, max: Double): ScrollDir? {
        if (isWithinTolerance(cur, target, min, max)) return null
        return if (clampValue(target, min, max) > cur) ScrollDir.FORWARD else ScrollDir.BACKWARD
    }

    /**
     * Scroll-step plan: the same direction repeated up to [maxSteps]
     * (an upper bound; the executor stops earlier once within tolerance
     * or when the value stops changing). Empty when already in tolerance.
     */
    fun planScrollSteps(
        cur: Double, target: Double, min: Double, max: Double,
        maxSteps: Int = MAX_SCROLL_STEPS
    ): List<ScrollDir> {
        val dir = nextScrollDir(cur, target, min, max) ?: return emptyList()
        val n = maxSteps.coerceIn(0, MAX_SCROLL_STEPS)
        return List(n) { dir }
    }
}
