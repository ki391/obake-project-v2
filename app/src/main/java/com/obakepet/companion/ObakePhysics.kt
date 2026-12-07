package com.obakepet.companion

import kotlin.math.exp

/**
 * Frame-rate-independent physics & hit-testing helpers.
 * Pure Kotlin so they can be unit-tested directly on the JVM.
 */
object ObakePhysics {

    /**
     * Exponentially damps [current] toward [target] with rate [lambda] (1/s) over [dt] seconds.
     * Frame-rate independent: stepping 3x at 16ms matches stepping 1x at 48ms.
     */
    fun damp(current: Float, target: Float, lambda: Float, dt: Float): Float {
        if (dt <= 0f) return current
        val alpha = 1f - exp(-lambda * dt)
        return current + (target - current) * alpha
    }

    /**
     * Exponentially decays [value] toward 0 with rate [lambda] (1/s) over [dt] seconds.
     */
    fun decay(value: Float, lambda: Float, dt: Float): Float {
        if (dt <= 0f) return value
        return value * exp(-lambda * dt)
    }

    /**
     * Elliptical hit-test inside a square overlay window of size [sizePx].
     * Calibrated for the sculpted Obake silhouette (crown wisp, stubby arms, curled tail)
     * while letting transparent corners pass touches through to underlying apps.
     */
    fun isRadialHit(
        x: Float,
        y: Float,
        sizePx: Int,
        rxFraction: Float = 0.46f,
        ryFraction: Float = 0.49f
    ): Boolean {
        if (sizePx <= 0 || rxFraction <= 0f || ryFraction <= 0f) return false
        val half = sizePx * 0.5f
        val nx = (x - half) / (sizePx * rxFraction)
        val ny = (y - half) / (sizePx * ryFraction)
        return (nx * nx + ny * ny) <= 1.0f
    }

    /**
     * Computes the effective floor Y coordinate considering navigation bar margin and open IME height.
     */
    fun computeEffectiveFloorY(
        screenHeight: Int,
        sizePx: Int,
        density: Float,
        keyboardSafeGuard: Boolean,
        imeHeightPx: Int
    ): Float {
        val navMargin = (36f * density).toInt()
        val normalFloor = (screenHeight - sizePx - navMargin).coerceAtLeast(140).toFloat()
        if (!keyboardSafeGuard || imeHeightPx <= 0) {
            return normalFloor
        }
        val padPx = (12f * density).toInt()
        val aboveKeyboardFloor = (screenHeight - imeHeightPx - sizePx - padPx).coerceAtLeast(72).toFloat()
        return minOf(normalFloor, aboveKeyboardFloor)
    }
}
