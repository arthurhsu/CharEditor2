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
    fun assembleGuideStrokeRuns_dagPreservesFullStrokeDespiteMidStrokeNoiseFragment() {
        val runA =
            GuidedStrokeTracer.AssignedRun(
                points = listOf(PointD(256.0, 40.0), PointD(256.0, 180.0)),
                sStart = 0.0,
                sEnd = 0.35,
                length = 140.0,
            )
        // Short overlapping crossing fragment mid-stroke must NOT sever Run A from Run C + D.
        val noiseB =
            GuidedStrokeTracer.AssignedRun(
                points = listOf(PointD(262.0, 165.0), PointD(262.0, 178.0)),
                sStart = 0.31,
                sEnd = 0.36,
                length = 13.0,
            )
        val runC =
            GuidedStrokeTracer.AssignedRun(
                points = listOf(PointD(256.0, 190.0), PointD(256.0, 320.0)),
                sStart = 0.37,
                sEnd = 0.68,
                length = 130.0,
            )
        val runD =
            GuidedStrokeTracer.AssignedRun(
                points = listOf(PointD(256.0, 330.0), PointD(256.0, 460.0)),
                sStart = 0.70,
                sEnd = 1.0,
                length = 130.0,
            )

        val assembled = GuidedStrokeTracer.assembleGuideStrokeRuns(listOf(runA, noiseB, runC, runD), bridgeGapMax = 30.0)
        assertEquals(PointD(256.0, 40.0), assembled.first())
        assertEquals(PointD(256.0, 460.0), assembled.last())
        assertTrue(UnderlayAutoTracer.polylineLength(assembled) >= 400.0)
    }

    @Test
    fun traceWithGuide_forbidsWhiteSpaceBridgeAndRescuesDetachedParallelBar() {
        // Detached ┐ roof + detached parallel inner horizontal bar (matching 貝 in 價) where
        // Guide 0's left overhang sits closer to inner bar 1 than Guide 1 does, forcing white-space
        // bridge rejection on Guide 0 and rescue of inner bar 1 onto Guide 1.
        val mask =
            drawMask(200, 200) { seg ->
                seg(105.0, 50.0, 155.0, 50.0, 4.0) // roof top (starts right of inner bar)
                seg(155.0, 50.0, 155.0, 155.0, 4.0) // roof right vertical
                seg(70.0, 72.0, 125.0, 72.0, 4.0) // detached inner horizontal bar 1 (canvas y ≈ 186)
                seg(70.0, 110.0, 125.0, 110.0, 4.0) // detached inner horizontal bar 2 (canvas y ≈ 283)
            }
        val guide =
            listOf(
                // Guide 0: ┐ roof whose left overhang sits at y=365 (aligned canvas y ≈ 178, closer to bar 1!)
                listOf(PointD(350.0, 365.0), PointD(775.0, 250.0), PointD(775.0, 780.0)),
                // Guide 1: inner bar 1 sits slightly lower (y=445 -> canvas y ≈ 218, 2nd-best candidate for bar 1)
                listOf(PointD(350.0, 445.0), PointD(640.0, 445.0)),
                // Guide 2: inner bar 2
                listOf(PointD(350.0, 580.0), PointD(640.0, 580.0)),
            )

        val result = UnderlayAutoTracer.trace(mask, guideMedians = guide)
        assertTrue("Expected guided tracing to succeed", result.usedGuide)
        assertEquals("Expected 3 clean strokes (no white-space merge), got ${result.strokes}", 3, result.strokes.size)

        // Stroke 0 (┐ roof) must start on top bar (y < 160), never drop down to inner bar at y=186.
        val roof = result.strokes[0].dots
        assertTrue("Roof must start on top bar (y < 160), got $roof", roof.first().y < 160)
        assertTrue("Roof must end at bottom-right (y > 350), got $roof", roof.last().y > 350)

        // Stroke 1 (inner bar 1) must be rescued intact onto Guide 1 with full horizontal width.
        val bar1 = result.strokes[1].dots
        assertTrue("Inner bar 1 must span full horizontal width (> 100), got $bar1", bar1.last().x - bar1.first().x > 100)
        assertTrue("Inner bar 1 must stay near y=186, got $bar1", bar1.all { abs(it.y - 186) < 20 })
    }

    @Test
    fun assembleGuideStrokeRuns_qualityWeightedDagPrefersExactShortMatchOverHighCostLongBar() {
        val exactShort =
            GuidedStrokeTracer.AssignedRun(
                points = listOf(PointD(180.0, 250.0), PointD(260.0, 250.0)),
                sStart = 0.0,
                sEnd = 1.0,
                length = 80.0,
                cost = 2.0,
            )
        val highCostLong =
            GuidedStrokeTracer.AssignedRun(
                points = listOf(PointD(120.0, 310.0), PointD(340.0, 310.0)),
                sStart = 0.0,
                sEnd = 1.0,
                length = 220.0,
                cost = 78.0,
            )
        val chosen =
            GuidedStrokeTracer.assembleGuideStrokeRuns(
                runs = listOf(exactShort, highCostLong),
                bridgeGapMax = 30.0,
                maxCandidateCost = 96.0,
                canBridge = { _, _ -> false },
            )
        assertEquals("Exact low-cost match must beat high-cost longer bar", exactShort.points, chosen)
    }

    @Test
    fun isInkContinuousBridge_acceptsSolidInkCrossingAndRejectsWhiteSpaceGap() {
        val mask =
            drawMask(200, 200) { seg ->
                seg(40.0, 60.0, 160.0, 60.0, 5.0)
                seg(40.0, 100.0, 160.0, 100.0, 5.0)
            }
        val frame = UnderlayFrame()
        assertTrue(
            GuidedStrokeTracer.isInkContinuousBridge(
                PointD(140.0, 154.0),
                PointD(300.0, 154.0),
                mask,
                frame,
                strokeWidthCanvas = 25.0,
            ),
        )
        assertFalse(
            GuidedStrokeTracer.isInkContinuousBridge(
                PointD(256.0, 154.0),
                PointD(256.0, 256.0),
                mask,
                frame,
                strokeWidthCanvas = 25.0,
            ),
        )
        // Non-finite inputs must return false safely without throwing.
        assertFalse(
            GuidedStrokeTracer.isInkContinuousBridge(
                PointD(Double.NaN, 154.0),
                PointD(256.0, 256.0),
                mask,
                frame,
                strokeWidthCanvas = 25.0,
            ),
        )
    }

    @Test
    fun traceWithGuide_handlesOverlappingAcuteZigZagStrokesLikeXi() {
        // Two overlapping acute `<` strokes (as in 係 / 糸 / 幺) where thick corners create T-junctions
        // with left-extending acute tips and the upper `<` must not steal the lower `<`'s bottom bar.
        val mask =
            drawMask(200, 200) { seg ->
                // Upper `<` (Stroke 1): diagonal down-left + horizontal right (with left tip protrusion).
                seg(129.0, 76.0, 108.0, 99.0, 4.0)
                seg(89.0, 100.0, 124.0, 102.0, 4.0)
                // Lower `<` (Stroke 2): crosses upper horizontal, goes down-left to acute tip, then up-right.
                seg(154.0, 77.0, 124.0, 102.0, 4.0)
                seg(124.0, 102.0, 115.0, 119.0, 4.0)
                seg(115.0, 119.0, 90.0, 129.0, 4.0)
                seg(115.0, 119.0, 142.0, 113.0, 4.0)
            }
        val guide =
            listOf(
                // Guide 1: upper `<`
                listOf(PointD(663.0, 244.0), PointD(499.0, 427.0), PointD(506.0, 443.0), PointD(657.0, 443.0)),
                // Guide 2: lower `<` (shifted slightly lower like Kaiti vs handwriting)
                listOf(PointD(770.0, 323.0), PointD(511.0, 576.0), PointD(531.0, 600.0), PointD(799.0, 535.0)),
            )

        val result = UnderlayAutoTracer.trace(mask, guideMedians = guide)
        assertTrue("Expected guided tracing to succeed on acute zig-zags", result.usedGuide)
        assertEquals("Expected exactly 2 `<` strokes, got ${result.strokes}", 2, result.strokes.size)

        val upper = result.strokes[0].dots
        val lower = result.strokes[1].dots
        // Upper `<` must stay in the upper band (never steal the lower horizontal bar near y=290..310).
        assertTrue("Upper `<` must not drop down to lower bar, got $upper", upper.maxOf { it.y } < 275)
        // Lower `<` must include its right-extending bottom bar (x > 330) as well as its left tip (x < 250).
        assertTrue("Lower `<` must reach its left acute tip (x < 250), got $lower", lower.minOf { it.x } < 250)
        assertTrue("Lower `<` must include its outgoing right bar (x > 330), got $lower", lower.last().x > 330)
    }
}
