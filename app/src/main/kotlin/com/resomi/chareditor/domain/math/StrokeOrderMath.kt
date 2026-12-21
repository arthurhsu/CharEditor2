package com.resomi.chareditor.domain.math

import kotlin.math.hypot

/**
 * Snapshot of stroke-order animation playback at a given elapsed millisecond timestamp.
 */
data class StrokeAnimationFrame(
    val completedStrokes: Int,
    val activeStrokeIndex: Int?,
    val activeStrokeProgress: Float,
    val totalCycleMs: Long,
)

/**
 * Pure-Kotlin helpers for stroke reordering index remapping, de Casteljau cubic prefix splitting,
 * and deterministic stroke-order animation framing.
 */
object StrokeOrderMath {
    const val STROKE_DRAW_MS: Long = 450L
    const val STROKE_PAUSE_MS: Long = 120L
    const val CYCLE_HOLD_MS: Long = 700L

    /**
     * Maps an element's [index] before moving the item at [fromIndex] to [toIndex] into its new index.
     */
    fun remapIndexAfterMove(
        index: Int,
        fromIndex: Int,
        toIndex: Int,
    ): Int {
        if (fromIndex == toIndex) return index
        return when {
            index == fromIndex -> toIndex
            fromIndex < toIndex && index in (fromIndex + 1)..toIndex -> index - 1
            fromIndex > toIndex && index in toIndex until fromIndex -> index + 1
            else -> index
        }
    }

    /**
     * Remaps a set of indices after moving [fromIndex] to [toIndex] in a list of [listSize] items.
     */
    fun remapIndexSetAfterMove(
        indices: Set<Int>,
        fromIndex: Int,
        toIndex: Int,
        listSize: Int,
    ): Set<Int> {
        if (indices.isEmpty() || listSize <= 0) return emptySet()
        return indices
            .asSequence()
            .filter { it in 0 until listSize }
            .map { remapIndexAfterMove(it, fromIndex, toIndex) }
            .filter { it in 0 until listSize }
            .toSet()
    }

    /**
     * Remaps surviving indices after removing all elements at [removedIndices].
     */
    fun remapIndexSetAfterRemoval(
        indices: Set<Int>,
        removedIndices: Set<Int>,
    ): Set<Int> {
        if (indices.isEmpty() || removedIndices.isEmpty()) return indices
        return indices
            .asSequence()
            .filter { it !in removedIndices }
            .map { idx -> idx - removedIndices.count { it < idx } }
            .filter { it >= 0 }
            .toSet()
    }

    /**
     * Computes exact de Casteljau prefix sub-curve of [seg] over parameter range `[0, t]`.
     */
    fun splitCubicPrefix(
        seg: CubicSegment,
        t: Double,
    ): CubicSegment {
        val u = if (t.isFinite()) t.coerceIn(0.0, 1.0) else 0.0
        val q0x = lerp(seg.x1, seg.cx1, u)
        val q0y = lerp(seg.y1, seg.cy1, u)
        val q1x = lerp(seg.cx1, seg.cx2, u)
        val q1y = lerp(seg.cy1, seg.cy2, u)
        val q2x = lerp(seg.cx2, seg.x2, u)
        val q2y = lerp(seg.cy2, seg.y2, u)

        val r0x = lerp(q0x, q1x, u)
        val r0y = lerp(q0y, q1y, u)
        val r1x = lerp(q1x, q2x, u)
        val r1y = lerp(q1y, q2y, u)

        val sx = lerp(r0x, r1x, u)
        val sy = lerp(r0y, r1y, u)

        return CubicSegment(
            x1 = seg.x1,
            y1 = seg.y1,
            cx1 = q0x,
            cy1 = q0y,
            cx2 = r0x,
            cy2 = r0y,
            x2 = sx,
            y2 = sy,
        )
    }

    /**
     * Approximates arc-length weights for [segments] so stroke-order animation sweeps at a steady
     * visual speed regardless of how tightly nodes are spaced along the stroke.
     */
    fun segmentLengthWeights(segments: List<CubicSegment>): DoubleArray {
        val weights = DoubleArray(segments.size)
        for (i in segments.indices) {
            val seg = segments[i]
            val chord = hypot(seg.x2 - seg.x1, seg.y2 - seg.y1)
            val hull =
                hypot(seg.cx1 - seg.x1, seg.cy1 - seg.y1) +
                    hypot(seg.cx2 - seg.cx1, seg.cy2 - seg.cy1) +
                    hypot(seg.x2 - seg.cx2, seg.y2 - seg.cy2)
            weights[i] = ((chord + hull) * 0.5).coerceAtLeast(1e-3)
        }
        return weights
    }

    /**
     * Computes which strokes are fully drawn and the partial progress of the active stroke
     * at [elapsedMs] in a looping stroke-order animation.
     */
    fun computeAnimationFrame(
        strokeCount: Int,
        elapsedMs: Long,
    ): StrokeAnimationFrame {
        if (strokeCount <= 0) {
            return StrokeAnimationFrame(
                completedStrokes = 0,
                activeStrokeIndex = null,
                activeStrokeProgress = 0f,
                totalCycleMs = 0L,
            )
        }
        val slotMs = STROKE_DRAW_MS + STROKE_PAUSE_MS
        val activeSpanMs = strokeCount.toLong() * slotMs
        val totalCycleMs = activeSpanMs + CYCLE_HOLD_MS
        val clampedElapsed = elapsedMs.coerceAtLeast(0L) % totalCycleMs

        if (clampedElapsed >= activeSpanMs) {
            return StrokeAnimationFrame(
                completedStrokes = strokeCount,
                activeStrokeIndex = null,
                activeStrokeProgress = 1f,
                totalCycleMs = totalCycleMs,
            )
        }
        val strokeIdx = (clampedElapsed / slotMs).toInt().coerceIn(0, strokeCount - 1)
        val inSlot = clampedElapsed % slotMs
        return if (inSlot >= STROKE_DRAW_MS) {
            StrokeAnimationFrame(
                completedStrokes = strokeIdx + 1,
                activeStrokeIndex = null,
                activeStrokeProgress = 1f,
                totalCycleMs = totalCycleMs,
            )
        } else {
            StrokeAnimationFrame(
                completedStrokes = strokeIdx,
                activeStrokeIndex = strokeIdx,
                activeStrokeProgress = (inSlot.toFloat() / STROKE_DRAW_MS.toFloat()).coerceIn(0f, 1f),
                totalCycleMs = totalCycleMs,
            )
        }
    }

    private fun lerp(
        a: Double,
        b: Double,
        t: Double,
    ): Double = a + (b - a) * t
}
