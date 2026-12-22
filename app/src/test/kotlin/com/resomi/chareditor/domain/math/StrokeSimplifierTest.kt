package com.resomi.chareditor.domain.math

import com.resomi.chareditor.domain.model.Pt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

class StrokeSimplifierTest {
    @Test
    fun prefilterRdp_capsDenseCursiveAndHandlesTinyEpsilonWithoutOverflow() {
        val raw =
            List(240) { i ->
                val t = i / 239.0
                val x = (40 + 430 * t + 35 * sin(t * 4.0 * Math.PI)).roundToInt().coerceIn(0, 511)
                val y = (40 + 430 * t).roundToInt().coerceIn(0, 511)
                Pt(x, y)
            }
        val capped = StrokeSimplifier.prefilterRdp(raw)
        assertTrue("Expected <= 50 points, got ${capped.size}", capped.size <= StrokeSimplifier.MAX_STAGE1_POINTS)
        assertEquals(raw.first(), capped.first())
        assertEquals(raw.last(), capped.last())

        // Tiny initialEpsilon (1e-300 / 0.0) terminates fast and stays within cap.
        val tinyEps = StrokeSimplifier.prefilterRdp(raw, initialEpsilon = 1e-300)
        assertTrue(tinyEps.size <= StrokeSimplifier.MAX_STAGE1_POINTS)
        val zeroEps = StrokeSimplifier.prefilterRdp(raw, initialEpsilon = 0.0)
        assertTrue(zeroEps.size <= StrokeSimplifier.MAX_STAGE1_POINTS)
    }

    @Test
    fun simplify_worstCase50PointStage2_runsSynchronouslyFastWithinTolerance() {
        // 50-point gentle wave directly entering Stage 2 (runStage1Prefilter = false).
        val fiftyPts =
            List(50) { i ->
                val t = i / 49.0
                val x = (30 + 450 * t).roundToInt()
                val y = (256 + 60 * sin(t * 2.0 * Math.PI)).roundToInt()
                Pt(x, y)
            }
        val tolerance = 2.5
        // Warm up classloading and JIT once so shared CI runners do not bill cold startup to Stage 2.
        StrokeSimplifier.simplify(fiftyPts, tolerance = tolerance, runStage1Prefilter = false)
        val startNs = System.nanoTime()
        val result = StrokeSimplifier.simplify(fiftyPts, tolerance = tolerance, runStage1Prefilter = false)
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0

        assertEquals(fiftyPts.first(), result.dots.first())
        assertEquals(fiftyPts.last(), result.dots.last())
        assertTrue("Expected significant reduction from 50 pts, got ${result.dots.size}", result.dots.size <= 15)
        assertTrue("Expected maxError <= $tolerance, got ${result.maxError}", result.maxError <= tolerance)
        assertTrue("Stage 2 synchronous budget exceeded: ${elapsedMs}ms", elapsedMs < 1_000.0)
    }

    @Test
    fun simplify_dynamicallyProtectsSharpAndBeveledCjkCornersEvenAtHighTolerance() {
        // Beveled 90-deg corner (┐): each bevel vertex turns 45 deg initially (< 60 deg),
        // then once one bevel vertex is pruned, the remaining vertex becomes ~90 deg and locks.
        val beveledCorner =
            listOf(
                Pt(100, 120),
                Pt(220, 120),
                Pt(338, 120),
                Pt(340, 122),
                Pt(340, 260),
                Pt(340, 390),
            )
        // Huge tolerance (250px) ensures protection comes from dynamic corner lock, not error limit.
        val result = StrokeSimplifier.simplify(beveledCorner, tolerance = 250.0, cornerAngleDegrees = 60.0)
        assertEquals(3, result.dots.size)
        assertEquals(Pt(100, 120), result.dots.first())
        assertEquals(Pt(340, 390), result.dots.last())
        assertTrue("Corner apex must be preserved", result.dots[1] == Pt(338, 120) || result.dots[1] == Pt(340, 122))
    }

    @Test
    fun detectProtectedCornerIndices_respects60DegreeBoundaryAndHook() {
        // 59 deg turn -> not protected; 60 deg & 135 deg hook -> protected.
        val len = 100.0
        val rad59 = Math.toRadians(59.0)
        val turn59 =
            listOf(Pt(100, 200), Pt(200, 200), Pt((200 + len * cos(rad59)).roundToInt(), (200 + len * sin(rad59)).roundToInt()))
        assertTrue(StrokeSimplifier.detectProtectedCornerIndices(turn59, 60.0).isEmpty())

        val rad61 = Math.toRadians(61.0)
        val turn61 =
            listOf(Pt(100, 200), Pt(200, 200), Pt((200 + len * cos(rad61)).roundToInt(), (200 + len * sin(rad61)).roundToInt()))
        assertEquals(setOf(1), StrokeSimplifier.detectProtectedCornerIndices(turn61, 60.0))

        val hook135 = listOf(Pt(256, 100), Pt(256, 350), Pt(210, 304))
        assertEquals(setOf(1), StrokeSimplifier.detectProtectedCornerIndices(hook135, 60.0))
    }

    @Test
    fun simplify_zeroToleranceAndDegenerateInputsAndClosedLoop() {
        assertEquals(SimplifyResult(emptyList(), 0.0), StrokeSimplifier.simplify(emptyList()))
        assertEquals(SimplifyResult(listOf(Pt(10, 10)), 0.0), StrokeSimplifier.simplify(listOf(Pt(10, 10))))
        assertEquals(
            SimplifyResult(listOf(Pt(10, 10), Pt(200, 200)), 0.0),
            StrokeSimplifier.simplify(listOf(Pt(10, 10), Pt(200, 200))),
        )

        val bowed = listOf(Pt(100, 200), Pt(200, 199), Pt(300, 200))
        val zeroTol = StrokeSimplifier.simplify(bowed, tolerance = 0.0)
        assertEquals(bowed, zeroTol.dots)
        assertEquals(0.0, zeroTol.maxError, 0.0)

        val closedLoop = listOf(Pt(100, 100), Pt(300, 100), Pt(300, 300), Pt(100, 300), Pt(100, 100))
        val simplifiedLoop = StrokeSimplifier.simplify(closedLoop, tolerance = 2.5)
        assertEquals(Pt(100, 100), simplifiedLoop.dots.first())
        assertEquals(Pt(100, 100), simplifiedLoop.dots.last())
    }

    @Test
    fun findAndPruneSafestPoint_handlesRedundantPointsDuplicatesAndNoRemovableBoundary() {
        // Middle collinear point Pt(200, 100) is redundant; Pt(300, 100) is a sharp 90-deg corner.
        val stroke = listOf(Pt(100, 100), Pt(200, 100), Pt(300, 100), Pt(300, 300))
        val candidate = StrokeSimplifier.findSafestPointToPrune(stroke)
        assertNotNull(candidate)
        assertEquals(1, candidate!!.dotIndex)

        val pruned = StrokeSimplifier.pruneSafestPoint(stroke)
        assertNotNull(pruned)
        assertEquals(listOf(Pt(100, 100), Pt(300, 100), Pt(300, 300)), pruned!!.dots)

        // Only endpoints + protected 90-deg corner remain -> disabled (null).
        assertNull(StrokeSimplifier.findSafestPointToPrune(pruned.dots))
        assertNull(StrokeSimplifier.pruneSafestPoint(pruned.dots))

        // Adjacent duplicate inside raw dots returns raw index with 0.0 error.
        val withDup = listOf(Pt(100, 100), Pt(100, 100), Pt(300, 100), Pt(300, 300))
        val dupCand = StrokeSimplifier.findSafestPointToPrune(withDup)
        assertNotNull(dupCand)
        assertEquals(1, dupCand!!.dotIndex)
        assertEquals(0.0, dupCand.error, 0.0)
    }
}
