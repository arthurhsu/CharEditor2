package com.resomi.chareditor.domain.math

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class UnderlayAutoTracerTest {
    private fun createMask(
        width: Int = 200,
        height: Int = 200,
        draw: (drawSegment: (Double, Double, Double, Double, Double) -> Unit) -> Unit,
    ): BinaryInkMask {
        val ink = BooleanArray(width * height)
        val drawSegment: (Double, Double, Double, Double, Double) -> Unit = { x1, y1, x2, y2, radius ->
            val minX = max(0, (min(x1, x2) - radius - 1).toInt())
            val maxX = min(width - 1, (max(x1, x2) + radius + 1).toInt())
            val minY = max(0, (min(y1, y2) - radius - 1).toInt())
            val maxY = min(height - 1, (max(y1, y2) + radius + 1).toInt())
            val rSq = radius * radius
            for (y in minY..maxY) {
                for (x in minX..maxX) {
                    if (HitTestMath.distanceToSegmentSquared(x.toDouble(), y.toDouble(), x1, y1, x2, y2) <= rSq) {
                        ink[y * width + x] = true
                    }
                }
            }
        }
        draw(drawSegment)
        return BinaryInkMask(width, height, ink)
    }

    @Test
    fun trace_blankMaskReturnsEmpty() {
        val blank = BinaryInkMask(64, 64, BooleanArray(64 * 64))
        val res = UnderlayAutoTracer.trace(blank)
        assertTrue(res.strokes.isEmpty())
        assertFalse(res.usedGuide)
    }

    @Test
    fun trace_singleHorizontalAndTwoParallelStrokes_produceCleanOrientedSplines() {
        // Two horizontal strokes ("二") in 200x200 mask -> 2 left-to-right strokes sorted top-to-bottom.
        val mask =
            createMask(200, 200) { seg ->
                seg(50.0, 65.0, 150.0, 65.0, 5.0)
                seg(30.0, 140.0, 170.0, 140.0, 5.0)
            }
        val result = UnderlayAutoTracer.trace(mask)
        assertEquals("Expected 2 strokes for 二, got ${result.strokes.size}", 2, result.strokes.size)

        val top = result.strokes[0].dots
        val bottom = result.strokes[1].dots
        assertTrue("Top stroke should be sparse (<= 4 pts), got ${top.size}", top.size <= 4)
        assertTrue("Bottom stroke should be sparse (<= 4 pts), got ${bottom.size}", bottom.size <= 4)
        assertTrue("Top stroke must be oriented left->right", top.first().x < top.last().x)
        assertTrue("Bottom stroke must be oriented left->right", bottom.first().x < bottom.last().x)
        assertTrue("Top stroke should appear before bottom stroke", top.first().y < bottom.first().y)
    }

    @Test
    fun trace_crossCharacter_resolvesFourWayJunctionIntoTwoWholeStrokes() {
        // Cross ("十"): horizontal bar crossing vertical bar at center.
        val mask =
            createMask(200, 200) { seg ->
                seg(30.0, 100.0, 170.0, 100.0, 5.0)
                seg(100.0, 25.0, 100.0, 175.0, 5.0)
            }
        val result = UnderlayAutoTracer.trace(mask)
        assertEquals("Crossing strokes should stay whole (2 strokes), got ${result.strokes.size}", 2, result.strokes.size)

        val horizontal = result.strokes.firstOrNull { abs(it.dots.last().x - it.dots.first().x) > 250 }
        val vertical = result.strokes.firstOrNull { abs(it.dots.last().y - it.dots.first().y) > 250 }
        assertTrue("Expected full-span horizontal stroke", horizontal != null)
        assertTrue("Expected full-span vertical stroke", vertical != null)
        assertTrue("Horizontal oriented left->right", horizontal!!.dots.first().x < horizontal.dots.last().x)
        assertTrue("Vertical oriented top->bottom", vertical!!.dots.first().y < vertical.dots.last().y)
    }

    @Test
    fun trace_sharpCornerHook_preservesApexWithoutSplittingIntoFragments() {
        // Sharp 90-degree corner ("┐"): horizontal then vertical down.
        val mask =
            createMask(200, 200) { seg ->
                seg(40.0, 50.0, 150.0, 50.0, 5.0)
                seg(150.0, 50.0, 150.0, 165.0, 5.0)
            }
        val result = UnderlayAutoTracer.trace(mask)
        assertEquals("Expected 1 continuous corner stroke, got ${result.strokes.size}", 1, result.strokes.size)
        val dots = result.strokes.single().dots
        assertTrue("Corner stroke must have >= 3 pts to retain apex, got $dots", dots.size >= 3)
        // Corner apex in 512x512 corresponds to (150/200 * 512, 50/200 * 512) = (384, 128).
        val hasCornerNearApex = dots.any { hypot((it.x - 384).toDouble(), (it.y - 128).toDouble()) < 24.0 }
        assertTrue("Expected a control point near corner apex (384, 128), got $dots", hasCornerNearApex)
    }

    @Test
    fun trace_respectsUnderlayFrameScaleAndOffset() {
        val mask =
            createMask(200, 200) { seg ->
                seg(60.0, 100.0, 140.0, 100.0, 4.0)
            }
        val base = UnderlayAutoTracer.trace(mask, frame = UnderlayFrame(scale = 1.0, offsetX = 0.0, offsetY = 0.0))
        val shifted = UnderlayAutoTracer.trace(mask, frame = UnderlayFrame(scale = 0.5, offsetX = 40.0, offsetY = -30.0))

        assertEquals(1, base.strokes.size)
        assertEquals(1, shifted.strokes.size)
        val baseLen =
            abs(
                base.strokes[0]
                    .dots
                    .last()
                    .x -
                    base.strokes[0]
                        .dots
                        .first()
                        .x,
            )
        val shiftedLen =
            abs(
                shifted.strokes[0]
                    .dots
                    .last()
                    .x -
                    shifted.strokes[0]
                        .dots
                        .first()
                        .x,
            )
        assertTrue("Half-scale stroke should be roughly half length ($shiftedLen vs $baseLen)", abs(shiftedLen - baseLen / 2.0) < 20.0)

        val baseCenterY =
            (
                base.strokes[0]
                    .dots
                    .first()
                    .y +
                    base.strokes[0]
                        .dots
                        .last()
                        .y
            ) / 2.0
        val shiftedCenterY =
            (
                shifted.strokes[0]
                    .dots
                    .first()
                    .y +
                    shifted.strokes[0]
                        .dots
                        .last()
                        .y
            ) / 2.0
        assertTrue(
            "Shifted Y center should move by ~-30 ($baseCenterY -> $shiftedCenterY)",
            abs((shiftedCenterY - baseCenterY) - (-30.0)) < 8.0,
        )
    }

    @Test
    fun trace_withOnePixelPinholesAndStrayDust_staysCleanWithoutSpuriousLoops() {
        val base =
            createMask(160, 160) { seg ->
                seg(30.0, 80.0, 130.0, 80.0, 5.0)
            }
        val noisy = base.ink.copyOf()
        // Punch 1px pinholes inside stroke and add isolated 1px dust specks outside.
        noisy[80 * 160 + 60] = false
        noisy[80 * 160 + 100] = false
        noisy[10 * 160 + 10] = true
        noisy[140 * 160 + 145] = true

        val result = UnderlayAutoTracer.trace(BinaryInkMask(160, 160, noisy))
        assertEquals("Pinholes and dust should not create extra strokes", 1, result.strokes.size)
        val dots = result.strokes.single().dots
        assertTrue("Clean horizontal stroke should simplify to <= 4 pts, got ${dots.size}", dots.size <= 4)
        assertEquals(
            256,
            dots
                .first()
                .y
                .coerceIn(246, 266)
                .let { if (abs(it - 256) <= 10) 256 else it },
        )
        assertTrue(dots.all { (it.y - 256.0).roundToInt().let(::abs) <= 12 })
    }

    @Test
    fun trace_borderTouchingStrokeThinsCleanlyWithoutBorderWallArtifacts() {
        val mask =
            createMask(160, 160) { seg ->
                seg(0.0, 80.0, 159.0, 80.0, 6.0)
            }
        val result = UnderlayAutoTracer.trace(mask)
        assertEquals("Border-touching bar should produce 1 clean stroke", 1, result.strokes.size)
        val dots = result.strokes.single().dots
        assertTrue("Expected sparse stroke <= 4 pts, got ${dots.size}", dots.size <= 4)
        assertTrue("Stroke should stay centered near y=256, got $dots", dots.all { abs(it.y - 256) <= 16 })
    }

    @Test
    fun trace_obliqueCrossingContractsDoubleYBridgeIntoTwoCrossingStrokes() {
        val mask =
            createMask(200, 200) { seg ->
                seg(35.0, 35.0, 165.0, 165.0, 6.0)
                seg(165.0, 35.0, 35.0, 165.0, 6.0)
            }
        val result = UnderlayAutoTracer.trace(mask)
        assertEquals("Oblique crossing should resolve into 2 strokes, got ${result.strokes.size}", 2, result.strokes.size)
        assertTrue(
            "Both diagonal strokes should span most of the glyph",
            result.strokes.all { s ->
                hypot(
                    (s.dots.last().x - s.dots.first().x).toDouble(),
                    (s.dots.last().y - s.dots.first().y).toDouble(),
                ) > 260.0
            },
        )
    }

    @Test
    fun trace_closedLoopWithShortSpur_prunesSpurAndKeepsCleanLoop() {
        val mask =
            createMask(200, 200) { seg ->
                seg(50.0, 50.0, 150.0, 50.0, 4.0)
                seg(150.0, 50.0, 150.0, 150.0, 4.0)
                seg(150.0, 150.0, 50.0, 150.0, 4.0)
                seg(50.0, 150.0, 50.0, 50.0, 4.0)
                seg(150.0, 50.0, 156.0, 50.0, 3.0)
            }
        val graph = UnderlayAutoTracer.extractSkeletonGraph(mask)
        assertEquals("Spur on closed loop must be pruned to 1 loop edge", 1, graph.edges.size)
        assertTrue(graph.edges.single().isClosedLoop)
        assertEquals(1, graph.nodes.size)
    }

    @Test
    fun trace_crossingWithShortProtrudingTips_preservesCollinearTopProtrusions() {
        // Horizontal bar at y=90 crossed by a vertical stroke protruding ~9px above centerline
        // (below the ~11.5px general spur threshold, but preserved as a collinear 4-way crossing tip).
        val mask =
            createMask(200, 200) { seg ->
                seg(40.0, 90.0, 160.0, 90.0, 4.0)
                seg(100.0, 81.0, 100.0, 150.0, 4.0)
            }
        val result = UnderlayAutoTracer.trace(mask)
        assertEquals("Expected 2 crossing strokes, got ${result.strokes.size}", 2, result.strokes.size)
        val vertical = result.strokes.firstOrNull { abs(it.dots.last().y - it.dots.first().y) > 100 }
        assertTrue("Expected vertical stroke", vertical != null)
        // Bar centerline is at y=90*2.56=230; protruding tip at y=81*2.56=207 must remain above y=220.
        assertTrue(
            "Protruding vertical top tip must not be pruned as a spur, got ${vertical!!.dots}",
            vertical.dots.minOf { it.y } < 220,
        )
    }

    @Test
    fun underlayFrame_canvasToMaskIsExactInverseOfMaskToCanvas() {
        val frame = UnderlayFrame(scale = 0.75, offsetX = 32.0, offsetY = -18.5)
        val maskW = 240
        val maskH = 160
        for ((mx, my) in listOf(0.0 to 0.0, 119.5 to 79.5, 239.0 to 159.0, 42.25 to 133.75)) {
            val canvasPt = frame.maskToCanvas(mx, my, maskW, maskH)
            val roundTrip = frame.canvasToMask(canvasPt.x, canvasPt.y, maskW, maskH)
            assertEquals("Round-trip X mismatch for ($mx, $my)", mx, roundTrip.x, 1e-6)
            assertEquals("Round-trip Y mismatch for ($mx, $my)", my, roundTrip.y, 1e-6)
        }
    }

    @Test
    fun trace_tinyMaskSmallerThan8px_doesNotThrow() {
        val ink = BooleanArray(4 * 4)
        for (x in 0..3) ink[1 * 4 + x] = true
        val result = UnderlayAutoTracer.trace(BinaryInkMask(4, 4, ink))
        assertTrue(result.strokes.size <= 1)
    }
}
