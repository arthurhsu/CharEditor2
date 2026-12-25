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

    @Test
    fun decimateClosePoints_collapsesSlowFingerHesitationAndPreservesSharpCornerApex() {
        // Slow hesitation cluster in the middle of a vertical stroke with +-2px tremor.
        val slowVertical =
            listOf(
                Pt(256, 80),
                Pt(256, 180),
                Pt(257, 181),
                Pt(255, 182),
                Pt(258, 184),
                Pt(256, 185),
                Pt(257, 187),
                Pt(256, 400),
            )
        val decimatedVertical = StrokeSimplifier.decimateClosePoints(slowVertical)
        val simplifiedVertical = StrokeSimplifier.simplify(decimatedVertical)
        assertEquals(listOf(Pt(256, 80), Pt(256, 400)), simplifiedVertical.dots)

        // Slow hesitation right around a sharp 90-degree CJK corner (┐) keeps the exact apex.
        val slowCorner =
            listOf(
                Pt(100, 120),
                Pt(334, 120),
                Pt(337, 120),
                Pt(340, 120),
                Pt(340, 123),
                Pt(340, 126),
                Pt(340, 390),
            )
        val decimatedCorner = StrokeSimplifier.decimateClosePoints(slowCorner)
        val simplifiedCorner = StrokeSimplifier.simplify(decimatedCorner)
        assertEquals(listOf(Pt(100, 120), Pt(340, 120), Pt(340, 390)), simplifiedCorner.dots)

        // Slow curved stroke sampled densely every ~2px with +-1px finger wobble collapses to sparse smooth nodes.
        val slowArc =
            List(120) { i ->
                val t = i / 119.0
                val jitter = if (i in 40..80 && i % 2 == 0) 1 else 0
                val x = (360 - t * 240 + jitter).roundToInt()
                val y = (90 + t * t * 320).roundToInt()
                Pt(x, y)
            }
        val simplifiedArc = StrokeSimplifier.simplify(StrokeSimplifier.decimateClosePoints(slowArc))
        assertEquals(slowArc.first(), simplifiedArc.dots.first())
        assertEquals(slowArc.last(), simplifiedArc.dots.last())
        assertTrue("Expected sparse nodes on slow curved stroke, got ${simplifiedArc.dots.size}", simplifiedArc.dots.size <= 6)

        // Short 2-point stroke (< minDistance) preserves both endpoints intact.
        assertEquals(
            listOf(Pt(100, 100), Pt(105, 100)),
            StrokeSimplifier.decimateClosePoints(listOf(Pt(100, 100), Pt(105, 100))),
        )
    }

    @Test
    fun detectProtectedCornerIndices_ignoresMicroTremorStepsShorterThanMinArmLength() {
        val microTremor = listOf(Pt(200, 100), Pt(200, 200), Pt(202, 200), Pt(202, 202), Pt(200, 350))
        assertTrue(StrokeSimplifier.detectProtectedCornerIndices(microTremor).isEmpty())

        // Compact 15px CJK hook (>= MIN_CORNER_ARM_LENGTH) remains protected.
        val compactHook = listOf(Pt(256, 100), Pt(256, 360), Pt(244, 348))
        assertEquals(setOf(1), StrokeSimplifier.detectProtectedCornerIndices(compactHook))
    }

    @Test
    fun decimateClosePoints_preservesCompactHooksClosedLoopsAndRunsFastOnLargeStreams() {
        // Compact 9.2px CJK hook (arm in [8.0, 10.0)) must NOT be erased by decimation.
        val compactHook = listOf(Pt(256, 100), Pt(256, 360), Pt(249, 354))
        assertEquals(compactHook, StrokeSimplifier.decimateClosePoints(compactHook))
        assertEquals(compactHook, StrokeSimplifier.simplify(StrokeSimplifier.decimateClosePoints(compactHook)).dots)

        // Two sharp interior 90-degree corners separated by a 9px step stay preserved.
        val tightStep = listOf(Pt(100, 100), Pt(100, 200), Pt(109, 200), Pt(109, 300))
        assertEquals(tightStep, StrokeSimplifier.decimateClosePoints(tightStep))

        // Small closed loop and out-and-back stroke never collapse below 3 points / 2 distinct points.
        val smallLoop = listOf(Pt(100, 100), Pt(106, 100), Pt(106, 106), Pt(100, 106), Pt(100, 100))
        val decimatedLoop = StrokeSimplifier.decimateClosePoints(smallLoop)
        assertTrue("Small closed loop must keep >= 3 points, got $decimatedLoop", decimatedLoop.size >= 3)
        assertEquals(Pt(100, 100), decimatedLoop.first())
        assertEquals(Pt(100, 100), decimatedLoop.last())
        assertTrue(decimatedLoop.toSet().size >= 2)

        val outAndBack = listOf(Pt(100, 100), Pt(107, 100), Pt(100, 100))
        assertEquals(outAndBack, StrokeSimplifier.decimateClosePoints(outAndBack))

        // Dense 3,000-point slow stream runs cleanly in O(N log N) well within synchronous budget.
        val hugeSlowStroke =
            List(3_000) { i ->
                val x = (40 + (i / 8) + (i % 3)).coerceIn(0, 511)
                val y = (120 + (i / 10) + ((i + 1) % 3)).coerceIn(0, 511)
                Pt(x, y)
            }
        StrokeSimplifier.decimateClosePoints(hugeSlowStroke)
        val startNs = System.nanoTime()
        val decimatedHuge = StrokeSimplifier.decimateClosePoints(hugeSlowStroke)
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
        assertEquals(hugeSlowStroke.first(), decimatedHuge.first())
        assertEquals(hugeSlowStroke.last(), decimatedHuge.last())
        assertTrue("Expected significant decimation from 3000 pts, got ${decimatedHuge.size}", decimatedHuge.size < 100)
        assertTrue("Expected fast O(N log N) decimation, took ${elapsedMs}ms", elapsedMs < 500.0)
    }
}
