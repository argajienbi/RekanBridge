package com.rekanbridge.app

/**
 * Host test for the pure set_range logic (v0.3.1): clamp, fraction, tolerance,
 * horizontal/vertical tap points, scroll plan.
 */
fun main() {
    var failures = 0
    fun check(name: String, cond: Boolean) {
        println((if (cond) "PASS" else "FAIL") + "  " + name)
        if (!cond) failures++
    }
    fun near(a: Double, b: Double, eps: Double = 1e-9): Boolean = kotlin.math.abs(a - b) <= eps

    // clamp
    check("clamp within range", near(RangeLogic.clampValue(5.0, 0.0, 10.0), 5.0))
    check("clamp above max", near(RangeLogic.clampValue(99.0, 0.0, 10.0), 10.0))
    check("clamp below min", near(RangeLogic.clampValue(-3.0, 0.0, 10.0), 0.0))
    check("clamp negative range (EQ -15..15)", near(RangeLogic.clampValue(20.0, -15.0, 15.0), 15.0))
    check("clamp reversed min/max", near(RangeLogic.clampValue(5.0, 10.0, 0.0), 5.0))

    // fraction
    check("fraction middle", near(RangeLogic.fractionFor(50.0, 0.0, 100.0), 0.5))
    check("fraction min", near(RangeLogic.fractionFor(0.0, 0.0, 100.0), 0.0))
    check("fraction max", near(RangeLogic.fractionFor(100.0, 0.0, 100.0), 1.0))
    check("fraction clamped", near(RangeLogic.fractionFor(250.0, 0.0, 100.0), 1.0))
    check("fraction negative range", near(RangeLogic.fractionFor(0.0, -15.0, 15.0), 0.5))
    check("fraction zero range", near(RangeLogic.fractionFor(7.0, 7.0, 7.0), 0.0))

    // tolerance = 1% of range
    check("tolerance 0..100 = 1", near(RangeLogic.toleranceFor(0.0, 100.0), 1.0))
    check("tolerance 0..1 = 0.01", near(RangeLogic.toleranceFor(0.0, 1.0), 0.01))
    check("tolerance -15..15 = 0.3", near(RangeLogic.toleranceFor(-15.0, 15.0), 0.3))
    check("tolerance zero range = epsilon", near(RangeLogic.toleranceFor(5.0, 5.0), RangeLogic.MIN_TOLERANCE))

    // within tolerance
    check("within tolerance: exact", RangeLogic.isWithinTolerance(50.0, 50.0, 0.0, 100.0))
    check("within tolerance: edge", RangeLogic.isWithinTolerance(51.0, 50.0, 0.0, 100.0))
    check("outside tolerance", !RangeLogic.isWithinTolerance(52.0, 50.0, 0.0, 100.0))
    check("within tolerance: target clamped", RangeLogic.isWithinTolerance(100.0, 250.0, 0.0, 100.0))

    // horizontal tap points: bounds 100,200..500,260 (width 400, height 60)
    val hMid = RangeLogic.tapPoint(100, 200, 500, 260, 50.0, 0.0, 100.0, vertical = false)
    check("horizontal tap middle", hMid.x == 300 && hMid.y == 230)
    val hMin = RangeLogic.tapPoint(100, 200, 500, 260, 0.0, 0.0, 100.0, vertical = false)
    check("horizontal tap min at left edge", hMin.x == 100)
    val hMax = RangeLogic.tapPoint(100, 200, 500, 260, 100.0, 0.0, 100.0, vertical = false)
    check("horizontal tap max inside bounds", hMax.x == 499)
    val hQuarter = RangeLogic.tapPoint(100, 200, 500, 260, 25.0, 0.0, 100.0, vertical = false)
    check("horizontal tap quarter", hQuarter.x == 200)

    // vertical tap points: bounds 300,100..360,500 (width 60, height 400); value increases upward
    val vMid = RangeLogic.tapPoint(300, 100, 360, 500, 50.0, 0.0, 100.0, vertical = true)
    check("vertical tap middle", vMid.x == 330 && vMid.y == 300)
    val vMax = RangeLogic.tapPoint(300, 100, 360, 500, 100.0, 0.0, 100.0, vertical = true)
    check("vertical tap max at top", vMax.y == 100)
    val vMin = RangeLogic.tapPoint(300, 100, 360, 500, 0.0, 0.0, 100.0, vertical = true)
    check("vertical tap min at bottom", vMin.y == 499)

    // vertical detection
    check("vertical when height>width", RangeLogic.isVertical(60, 400))
    check("horizontal when width>=height", !RangeLogic.isVertical(400, 60) && !RangeLogic.isVertical(100, 100))

    // direction + scroll plan
    check("scroll up = FORWARD", RangeLogic.nextScrollDir(10.0, 80.0, 0.0, 100.0) == RangeLogic.ScrollDir.FORWARD)
    check("scroll down = BACKWARD", RangeLogic.nextScrollDir(80.0, 10.0, 0.0, 100.0) == RangeLogic.ScrollDir.BACKWARD)
    check("already within tolerance = null", RangeLogic.nextScrollDir(50.5, 50.0, 0.0, 100.0) == null)
    val plan = RangeLogic.planScrollSteps(10.0, 80.0, 0.0, 100.0)
    check("plan: 40 FORWARD steps", plan.size == 40 && plan.all { it == RangeLogic.ScrollDir.FORWARD })
    val planDown = RangeLogic.planScrollSteps(80.0, 10.0, 0.0, 100.0, maxSteps = 5)
    check("plan: maxSteps respected", planDown.size == 5 && planDown.all { it == RangeLogic.ScrollDir.BACKWARD })
    check("plan empty when within tolerance", RangeLogic.planScrollSteps(50.0, 50.0, 0.0, 100.0).isEmpty())
    check("plan clamped to MAX", RangeLogic.planScrollSteps(0.0, 100.0, 0.0, 100.0, maxSteps = 999).size == RangeLogic.MAX_SCROLL_STEPS)

    println(if (failures == 0) "RangeLogic: ALL PASS" else "RangeLogic: $failures FAIL")
    if (failures > 0) kotlin.system.exitProcess(1)
}
