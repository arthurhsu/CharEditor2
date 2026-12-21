package com.resomi.chareditor.domain.math

import com.resomi.chareditor.domain.model.Pt
import com.resomi.chareditor.domain.model.Stroke
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StrokeOrderMathTest {
    @Test
    fun `remapIndexAfterMove handles forward backward and identity moves`() {
        // Move index 0 -> 2 in [A, B, C, D] -> [B, C, A, D]
        assertEquals(2, StrokeOrderMath.remapIndexAfterMove(0, fromIndex = 0, toIndex = 2))
        assertEquals(0, StrokeOrderMath.remapIndexAfterMove(1, fromIndex = 0, toIndex = 2))
        assertEquals(1, StrokeOrderMath.remapIndexAfterMove(2, fromIndex = 0, toIndex = 2))
        assertEquals(3, StrokeOrderMath.remapIndexAfterMove(3, fromIndex = 0, toIndex = 2))

        // Move index 3 -> 1 in [A, B, C, D] -> [A, D, B, C]
        assertEquals(0, StrokeOrderMath.remapIndexAfterMove(0, fromIndex = 3, toIndex = 1))
        assertEquals(2, StrokeOrderMath.remapIndexAfterMove(1, fromIndex = 3, toIndex = 1))
        assertEquals(3, StrokeOrderMath.remapIndexAfterMove(2, fromIndex = 3, toIndex = 1))
        assertEquals(1, StrokeOrderMath.remapIndexAfterMove(3, fromIndex = 3, toIndex = 1))

        // Identity move
        assertEquals(2, StrokeOrderMath.remapIndexAfterMove(2, fromIndex = 1, toIndex = 1))
    }

    @Test
    fun `remapIndexSetAfterRemoval shifts surviving indices accurately`() {
        val remapped = StrokeOrderMath.remapIndexSetAfterRemoval(indices = setOf(0, 2, 4), removedIndices = setOf(1, 2))
        assertEquals(setOf(0, 2), remapped)
    }

    @Test
    fun `splitCubicPrefix matches original cubic curve exactly at endpoints and midpoint`() {
        val seg =
            CubicSegment(
                x1 = 20.0,
                y1 = 40.0,
                cx1 = 120.0,
                cy1 = 10.0,
                cx2 = 260.0,
                cy2 = 310.0,
                x2 = 420.0,
                y2 = 200.0,
            )

        val zero = StrokeOrderMath.splitCubicPrefix(seg, 0.0)
        assertEquals(seg.x1, zero.x2, 1e-9)
        assertEquals(seg.y1, zero.y2, 1e-9)

        val full = StrokeOrderMath.splitCubicPrefix(seg, 1.0)
        assertEquals(seg.x2, full.x2, 1e-9)
        assertEquals(seg.y2, full.y2, 1e-9)
        assertEquals(seg.cx1, full.cx1, 1e-9)
        assertEquals(seg.cy2, full.cy2, 1e-9)

        val half = StrokeOrderMath.splitCubicPrefix(seg, 0.5)
        val expectedMid = SplineMath.evaluateCubic(seg, 0.5)
        assertEquals(expectedMid.x, half.x2, 1e-6)
        assertEquals(expectedMid.y, half.y2, 1e-6)
        // Evaluating half at u=0.5 must equal evaluating original at t=0.25.
        val quarterOrig = SplineMath.evaluateCubic(seg, 0.25)
        val quarterPrefix = SplineMath.evaluateCubic(half, 0.5)
        assertEquals(quarterOrig.x, quarterPrefix.x, 1e-6)
        assertEquals(quarterOrig.y, quarterPrefix.y, 1e-6)
    }

    @Test
    fun `computeAnimationFrame progresses through draw pause hold and wraparound`() {
        val drawMs = StrokeOrderMath.STROKE_DRAW_MS
        val pauseMs = StrokeOrderMath.STROKE_PAUSE_MS
        val slotMs = drawMs + pauseMs

        val empty = StrokeOrderMath.computeAnimationFrame(strokeCount = 0, elapsedMs = 100L)
        assertEquals(0, empty.completedStrokes)
        assertNull(empty.activeStrokeIndex)

        // Halfway through stroke 0
        val f0 = StrokeOrderMath.computeAnimationFrame(strokeCount = 2, elapsedMs = drawMs / 2)
        assertEquals(0, f0.completedStrokes)
        assertEquals(0, f0.activeStrokeIndex)
        assertEquals(0.5f, f0.activeStrokeProgress, 0.02f)

        // Pause gap after stroke 0
        val fPause = StrokeOrderMath.computeAnimationFrame(strokeCount = 2, elapsedMs = drawMs + pauseMs / 2)
        assertEquals(1, fPause.completedStrokes)
        assertNull(fPause.activeStrokeIndex)

        // Halfway through stroke 1
        val f1 = StrokeOrderMath.computeAnimationFrame(strokeCount = 2, elapsedMs = slotMs + drawMs / 2)
        assertEquals(1, f1.completedStrokes)
        assertEquals(1, f1.activeStrokeIndex)
        assertEquals(0.5f, f1.activeStrokeProgress, 0.02f)

        // End hold after all strokes
        val fHold = StrokeOrderMath.computeAnimationFrame(strokeCount = 2, elapsedMs = 2 * slotMs + 100L)
        assertEquals(2, fHold.completedStrokes)
        assertNull(fHold.activeStrokeIndex)

        // Wraps back to stroke 0 after full cycle
        val fWrap = StrokeOrderMath.computeAnimationFrame(strokeCount = 2, elapsedMs = fHold.totalCycleMs + 10L)
        assertEquals(0, fWrap.completedStrokes)
        assertEquals(0, fWrap.activeStrokeIndex)
        assertTrue(fWrap.activeStrokeProgress < 0.1f)
    }

    @Test
    fun `resolveNodeEditHit ignores excluded hidden strokes`() {
        val s0 = Stroke(listOf(Pt(100, 100), Pt(200, 100)))
        val s1 = Stroke(listOf(Pt(100, 100), Pt(200, 200)))

        val hitVisible =
            HitTestMath.resolveNodeEditHit(
                strokes = listOf(s0, s1),
                selectedStrokeIndex = 0,
                x = 100.0,
                y = 100.0,
                nodeHitRadius = 12.0,
                curveHitRadius = 12.0,
            )
        assertEquals(0, (hitVisible as NodeEditHit.ExistingNode).strokeIndex)

        val hitWithS0Hidden =
            HitTestMath.resolveNodeEditHit(
                strokes = listOf(s0, s1),
                selectedStrokeIndex = 0,
                x = 100.0,
                y = 100.0,
                nodeHitRadius = 12.0,
                curveHitRadius = 12.0,
                excludedStrokeIndices = setOf(0),
            )
        assertEquals(1, (hitWithS0Hidden as NodeEditHit.OtherStroke).strokeIndex)

        val hitAllHidden =
            HitTestMath.resolveNodeEditHit(
                strokes = listOf(s0, s1),
                selectedStrokeIndex = null,
                x = 100.0,
                y = 100.0,
                nodeHitRadius = 12.0,
                curveHitRadius = 12.0,
                excludedStrokeIndices = setOf(0, 1),
            )
        assertNull(hitAllHidden)
    }
}
