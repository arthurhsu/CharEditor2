package com.resomi.chareditor.domain.math

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class AnimCjkGuidedTracerTest {
    private fun drawMask(
        width: Int = 200,
        height: Int = 200,
        draw: (seg: (Double, Double, Double, Double, Double) -> Unit) -> Unit,
    ): BinaryInkMask {
        val ink = BooleanArray(width * height)
        val seg: (Double, Double, Double, Double, Double) -> Unit = { x1, y1, x2, y2, radius ->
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
        draw(seg)
        return BinaryInkMask(width, height, ink)
    }

    @Test
    fun parseMedians_extractsSixOrderedStrokesFromRealAnimCjkZiSvgAndIgnoresOutlines() {
        val ziSvg =
            """
            <svg id="z23383" class="acjk" viewBox="0 0 1024 1024" xmlns="http://www.w3.org/2000/svg">
            <path id="z23383d1" d="M467 101C486 114 506 132 529 150Z"/>
            <path id="z23383d2" d="M277 244C277 215 233 175 233 214Z"/>
            <path style="--d:1s;" pathLength="3333" clip-path="url(#z23383c1)" d="M430 55L519 95L572 152"/>
            <path style="--d:2s;" pathLength="3333" clip-path="url(#z23383c2)" d="M242 204L251 246L187 418"/>
            <path style="--d:3s;" pathLength="3333" clip-path="url(#z23383c3)" d="M266 267L769 199L802 225L835 265L729 328"/>
            <path style="--d:4s;" pathLength="3333" clip-path="url(#z23383c4)" d="M321 383L388 397L567 342L602 351L629 390L515 495"/>
            <path style="--d:5s;" pathLength="3333" clip-path="url(#z23383c5)" d="M477 479L536 632L528 837L488 890L368 812"/>
            <path style="--d:6s;" pathLength="3333" clip-path="url(#z23383c6)" d="M127 615L195 629L823 563L915 581"/>
            </svg>
            """.trimIndent()

        val medians = AnimCjkSvgParser.parseMedians(ziSvg)
        assertEquals(6, medians.size)
        assertEquals(listOf(PointD(430.0, 55.0), PointD(519.0, 95.0), PointD(572.0, 152.0)), medians[0])
        assertEquals(PointD(127.0, 615.0), medians[5].first())
        assertEquals(PointD(915.0, 581.0), medians[5].last())

        // Verify relative commands & quadratic curves parse cleanly too.
        val curvePts = AnimCjkSvgParser.parsePathData("M100 100q50 50 100 0l20 30")
        assertTrue(curvePts.size >= 5)
        assertEquals(PointD(100.0, 100.0), curvePts.first())
        assertEquals(PointD(220.0, 130.0), curvePts.last())
    }

    @Test
    fun traceWithGuide_splitsClosedLoopKouIntoThreeTraditionalStrokesInOrder() {
        // Pure closed rectangle "口" -> skeleton is 1 closed loop; AnimCJK guide splits it into 3 strokes!
        val mask =
            drawMask(200, 200) { seg ->
                seg(50.0, 50.0, 50.0, 150.0, 5.0)
                seg(50.0, 50.0, 150.0, 50.0, 5.0)
                seg(150.0, 50.0, 150.0, 150.0, 5.0)
                seg(50.0, 150.0, 150.0, 150.0, 5.0)
            }
        val kouGuide =
            listOf(
                // 1: left vertical (top -> bottom)
                listOf(PointD(240.0, 260.0), PointD(260.0, 760.0)),
                // 2: top horizontal + right vertical (left -> right -> bottom)
                listOf(PointD(250.0, 260.0), PointD(770.0, 260.0), PointD(750.0, 750.0)),
                // 3: bottom horizontal (left -> right)
                listOf(PointD(260.0, 750.0), PointD(750.0, 750.0)),
            )

        val result = UnderlayAutoTracer.trace(mask, guideMedians = kouGuide)
        assertTrue("Expected guided tracing to succeed on 口", result.usedGuide)
        assertEquals("Expected 3 strokes for 口, got ${result.strokes.size}", 3, result.strokes.size)

        // Stroke 1: left vertical top -> bottom.
        val s1 = result.strokes[0].dots
        assertTrue("Stroke 1 should go top->bottom, got $s1", s1.first().y < s1.last().y)
        assertTrue("Stroke 1 should stay on left side, got $s1", s1.all { it.x < 220 })

        // Stroke 2: top-right corner ┐ (starts top-left, passes top-right, ends bottom-right).
        val s2 = result.strokes[1].dots
        assertTrue("Stroke 2 should have >= 3 pts for ┐ corner, got $s2", s2.size >= 3)
        assertTrue("Stroke 2 should end bottom-right, got $s2", s2.last().x > 300 && s2.last().y > 300)

        // Stroke 3: bottom horizontal left -> right.
        val s3 = result.strokes[2].dots
        assertTrue("Stroke 3 should go left->right, got $s3", s3.first().x < s3.last().x)
        assertTrue("Stroke 3 should stay along bottom, got $s3", s3.all { it.y > 300 })
    }

    @Test
    fun traceWithGuide_zhongCharacterProducesFourTraditionalStrokesWithCenterSpineLast() {
        // "中": box + full vertical spine crossing top and bottom bars.
        val mask =
            drawMask(200, 200) { seg ->
                seg(45.0, 72.0, 52.0, 128.0, 5.0) // left
                seg(45.0, 72.0, 155.0, 72.0, 5.0) // top
                seg(155.0, 72.0, 148.0, 128.0, 5.0) // right
                seg(52.0, 128.0, 148.0, 128.0, 5.0) // bottom
                seg(100.0, 22.0, 100.0, 182.0, 5.0) // center spine
            }
        val zhongGuide =
            listOf(
                listOf(PointD(225.0, 360.0), PointD(260.0, 640.0)), // 1: left
                listOf(PointD(230.0, 360.0), PointD(775.0, 360.0), PointD(740.0, 640.0)), // 2: top + right
                listOf(PointD(260.0, 640.0), PointD(740.0, 640.0)), // 3: bottom
                listOf(PointD(500.0, 110.0), PointD(500.0, 910.0)), // 4: center spine
            )

        val result = UnderlayAutoTracer.trace(mask, guideMedians = zhongGuide)
        assertTrue("Expected guided tracing to succeed on 中", result.usedGuide)
        assertEquals("Expected 4 strokes for 中, got ${result.strokes.size}", 4, result.strokes.size)

        // Stroke 4 must be the full-height center spine top -> bottom!
        val spine = result.strokes[3].dots
        assertTrue("Stroke 4 must span top->bottom, got $spine", spine.last().y - spine.first().y > 320)
        assertTrue("Stroke 4 must stay near center x=256, got $spine", spine.all { abs(it.x - 256) < 35 })
    }

    @Test
    fun traceWithGuide_divergentGuideFallsBackToPureSkeletonWithoutHallucinating() {
        // Mask has a single horizontal stroke "一", while guide is a tall multi-stroke "字" -> must fall back!
        val mask =
            drawMask(200, 200) { seg ->
                seg(30.0, 100.0, 170.0, 100.0, 5.0)
            }
        val unrelatedGuide =
            listOf(
                listOf(PointD(430.0, 55.0), PointD(572.0, 152.0)),
                listOf(PointD(242.0, 204.0), PointD(187.0, 418.0)),
                listOf(PointD(266.0, 267.0), PointD(769.0, 199.0), PointD(729.0, 328.0)),
                listOf(PointD(321.0, 383.0), PointD(629.0, 390.0), PointD(515.0, 495.0)),
                listOf(PointD(477.0, 479.0), PointD(528.0, 837.0), PointD(368.0, 812.0)),
                listOf(PointD(127.0, 615.0), PointD(915.0, 581.0)),
            )

        val result = UnderlayAutoTracer.trace(mask, guideMedians = unrelatedGuide)
        assertFalse("Divergent guide must fall back to heuristic skeleton tracing", result.usedGuide)
        assertEquals("Actual ink has 1 stroke; must not hallucinate 6 strokes", 1, result.strokes.size)
    }

    @Test
    fun parsePathData_handlesTrailingNumbersAfterZArcsAndIgnoresDataDAttribute() {
        // Must terminate cleanly (no infinite loop) when numbers follow Z/z.
        val afterZ = AnimCjkSvgParser.parsePathData("M10 20L30 40Z50 60")
        assertEquals(listOf(PointD(10.0, 20.0), PointD(30.0, 40.0), PointD(10.0, 20.0)), afterZ)

        // SVG arc command (A/a) consumes all 7 parameters and advances to the endpoint.
        val withArc = AnimCjkSvgParser.parsePathData("M10 10A20 20 0 0 1 50 50L90 90")
        assertEquals(listOf(PointD(10.0, 10.0), PointD(50.0, 50.0), PointD(90.0, 90.0)), withArc)

        // Hyphenated data-d attribute must not be mistaken for path d attribute.
        val svgWithDataD = """<svg><path clip-path="url(#c1)" data-d="M0 0L1 1" d="M100 200L800 200"/></svg>"""
        val medians = AnimCjkSvgParser.parseMedians(svgWithDataD)
        assertEquals(1, medians.size)
        assertEquals(listOf(PointD(100.0, 200.0), PointD(800.0, 200.0)), medians.single())
    }

    @Test
    fun traceWithGuide_forbidsWhiteSpaceBridgeAndPreservesDetachedParallelBars() {
        // Detached ┐ roof + detached parallel inner horizontal bars (matching 貝 in 價) where
        // Guide 0's left end overhangs past the roof into white space above inner bar 1.
        val mask =
            drawMask(200, 200) { seg ->
                seg(105.0, 50.0, 155.0, 50.0, 4.0) // roof top (starts right of inner bar)
                seg(155.0, 50.0, 155.0, 155.0, 4.0) // roof right vertical
                seg(70.0, 72.0, 125.0, 72.0, 4.0) // detached inner horizontal bar 1 (canvas y ≈ 186)
                seg(70.0, 110.0, 125.0, 110.0, 4.0) // detached inner horizontal bar 2 (canvas y ≈ 283)
            }
        val guide =
            listOf(
                listOf(PointD(400.0, 260.0), PointD(775.0, 250.0), PointD(775.0, 780.0)),
                listOf(PointD(350.0, 390.0), PointD(640.0, 390.0)),
                listOf(PointD(350.0, 580.0), PointD(640.0, 580.0)),
            )

        val result = UnderlayAutoTracer.trace(mask, guideMedians = guide)
        assertTrue("Expected guided tracing to succeed", result.usedGuide)
        assertEquals("Expected 3 clean strokes, got ${result.strokes}", 3, result.strokes.size)

        val roof = result.strokes[0].dots
        assertTrue("Roof must start on top bar (y < 160), got $roof", roof.first().y < 160)
        assertTrue("Roof must trim white-space overhang (x >= 245), got $roof", roof.first().x >= 245)
        assertTrue("Roof must end at bottom-right (y > 350), got $roof", roof.last().y > 350)

        val bar1 = result.strokes[1].dots
        assertTrue("Inner bar 1 must span full horizontal width (> 100), got $bar1", bar1.last().x - bar1.first().x > 100)
        assertTrue("Inner bar 1 must stay near y=186, got $bar1", bar1.all { abs(it.y - 186) < 20 })
    }

    @Test
    fun traceWithGuide_handlesOverlappingAcuteZigZagStrokesLikeXi() {
        // Two overlapping acute `<` strokes (as in 係 / 糸 / 幺).
        val mask =
            drawMask(200, 200) { seg ->
                seg(129.0, 76.0, 108.0, 99.0, 4.0)
                seg(89.0, 100.0, 124.0, 102.0, 4.0)
                seg(154.0, 77.0, 124.0, 102.0, 4.0)
                seg(124.0, 102.0, 115.0, 119.0, 4.0)
                seg(115.0, 119.0, 90.0, 129.0, 4.0)
                seg(115.0, 119.0, 142.0, 113.0, 4.0)
            }
        val guide =
            listOf(
                listOf(PointD(663.0, 244.0), PointD(499.0, 427.0), PointD(506.0, 443.0), PointD(657.0, 443.0)),
                listOf(PointD(770.0, 323.0), PointD(511.0, 576.0), PointD(531.0, 600.0), PointD(799.0, 535.0)),
            )

        val result = UnderlayAutoTracer.trace(mask, guideMedians = guide)
        assertTrue("Expected guided tracing to succeed on acute zig-zags", result.usedGuide)
        assertEquals("Expected exactly 2 `<` strokes, got ${result.strokes}", 2, result.strokes.size)

        val upper = result.strokes[0].dots
        val lower = result.strokes[1].dots
        assertTrue("Upper `<` must stay in upper band, got $upper", upper.maxOf { it.y } < 275)
        assertTrue("Lower `<` must reach left acute tip (x < 250), got $lower", lower.minOf { it.x } < 250)
        assertTrue("Lower `<` must include outgoing right bar (x > 330), got $lower", lower.last().x > 330)
    }

    @Test
    fun traceWithGuide_fitsSlantedBoxLikeMianWithoutSwallowingBottomBar() {
        // Slanted handwritten box (as in 免 514D): right leg slants down-left and meets an upward-sloping
        // bottom bar at a ~39 deg bend. Direct AnimCJK fitting keeps ┐ and bottom bar cleanly separated.
        val mask =
            drawMask(200, 200) { seg ->
                seg(58.0, 82.0, 74.0, 112.0, 4.0) // left side
                seg(78.0, 80.0, 140.0, 72.0, 4.0) // top roof
                seg(140.0, 72.0, 126.0, 94.0, 4.0) // slanted right leg
                seg(52.0, 126.0, 126.0, 94.0, 4.0) // upward-sloping bottom bar
            }
        val guide =
            listOf(
                listOf(PointD(241.0, 362.0), PointD(289.0, 407.0), PointD(336.0, 590.0)),
                listOf(PointD(285.0, 363.0), PointD(686.0, 319.0), PointD(735.0, 372.0), PointD(665.0, 502.0)),
                listOf(PointD(342.0, 554.0), PointD(666.0, 511.0), PointD(729.0, 520.0)),
            )

        val result = UnderlayAutoTracer.trace(mask, guideMedians = guide)
        assertTrue("Expected guided tracing to succeed on slanted box", result.usedGuide)
        assertEquals("Expected 3 strokes (left, ┐, bottom), got ${result.strokes}", 3, result.strokes.size)

        val roof = result.strokes[1].dots
        val bottom = result.strokes[2].dots
        assertTrue("Roof ┐ must end near right corner (x >= 295), got $roof", roof.last().x >= 295)
        assertTrue("Bottom bar must span to right corner (x >= 295), got $bottom", bottom.last().x >= 295)
    }

    @Test
    fun traceWithGuide_trimsDetachedVerticalEndpointSeparatedFromDiagonalByWhiteGap() {
        // Detached 亻 radical where AnimCJK's vertical starts on the diagonal, while the scanned
        // vertical starts below a white-space gap. Endpoint trimming must not bridge the gap.
        val mask =
            drawMask(200, 200) { seg ->
                seg(90.0, 35.0, 30.0, 120.0, 4.0) // 丿 diagonal
                seg(68.0, 92.0, 68.0, 165.0, 4.0) // detached 丨 vertical (top at canvas y ≈ 236)
            }
        val guide =
            listOf(
                listOf(PointD(450.0, 175.0), PointD(150.0, 600.0)), // 丿
                listOf(PointD(340.0, 340.0), PointD(340.0, 825.0)), // 丨 starting up on 丿 (canvas y ≈ 175)
            )

        val result = UnderlayAutoTracer.trace(mask, guideMedians = guide)
        assertTrue("Expected guided tracing to succeed on detached 亻", result.usedGuide)
        assertEquals(2, result.strokes.size)

        val vertical = result.strokes[1].dots
        assertTrue(
            "Vertical stroke top must be trimmed past white gap (y >= 220), got $vertical",
            vertical.first().y >= 220,
        )
        assertTrue("Vertical stroke must reach bottom (y >= 400), got $vertical", vertical.last().y >= 400)
    }

    @Test
    fun traceWithGuide_preservesShortDotWithoutCollapsingAndHandlesNonFiniteInputsSafely() {
        // Short dot (丶) alongside a long stroke: short dot must survive snapping without collapsing.
        val mask =
            drawMask(200, 200) { seg ->
                seg(95.0, 28.0, 106.0, 42.0, 4.0) // short dot (~18 mask px)
                seg(35.0, 110.0, 165.0, 110.0, 5.0) // long horizontal bar
            }
        val guide =
            listOf(
                listOf(PointD(470.0, 140.0), PointD(535.0, 215.0)),
                listOf(PointD(180.0, 550.0), PointD(820.0, 550.0)),
            )

        val result = UnderlayAutoTracer.trace(mask, guideMedians = guide)
        assertTrue("Expected guided tracing to succeed", result.usedGuide)
        assertEquals("Short dot must not collapse or drop, got ${result.strokes}", 2, result.strokes.size)

        // Non-finite coordinates and non-finite estimatedStrokeWidthCanvas must never throw.
        val corruptedGraph =
            SkeletonGraph(
                nodes = listOf(PointD(10.0, 10.0), PointD(Double.NaN, 20.0)),
                edges =
                    listOf(
                        SkeletonEdge(0, 1, listOf(PointD(Double.NaN, 10.0), PointD(Double.POSITIVE_INFINITY, 20.0))),
                    ),
                estimatedStrokeWidthCanvas = Double.NaN,
            )
        val safeResult =
            GuidedStrokeTracer.traceWithGuide(
                graph = corruptedGraph,
                guideMedians = listOf(listOf(PointD(Double.NaN, 0.0), PointD(100.0, 100.0))),
                mask = mask,
            )
        assertEquals(null, safeResult)
    }
}
