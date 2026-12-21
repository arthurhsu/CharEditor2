package com.resomi.chareditor.domain.math

import com.resomi.chareditor.domain.model.Pt
import com.resomi.chareditor.domain.model.Stroke
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class HitTestMathTest {
    @Test
    fun hitTestCurve_evaluatesOnActualCurvedBezierNotStraightChord() {
        // Curved arc bowing up toward y=120 while straight chord sits around y=250.
        val curved = Stroke(listOf(Pt(50, 300), Pt(250, 120), Pt(450, 300)))
        val segments = SplineMath.computeSegments(curved.dots)
        val trueApex = SplineMath.evaluateCubic(segments[0], 0.5)

        val hit = HitTestMath.hitTestCurve(listOf(curved), x = trueApex.x, y = trueApex.y + 3.0, maxDistance = 10.0)
        assertNotNull(hit)
        assertEquals(0, hit!!.strokeIndex)
        assertEquals(0, hit.segmentIndex)
        assertTrue("Returned point must stay close to true cubic curve", hit.distance <= 3.5)
    }

    @Test
    fun resolveNodeEditHit_enforcesPriorityDeadZoneOtherStrokeAndDuplicateDotInsertIndex() {
        val strokes =
            listOf(
                // Contains duplicate first dot to verify raw insertIndex mapping.
                Stroke(listOf(Pt(100, 100), Pt(100, 100), Pt(250, 100), Pt(400, 100))),
                Stroke(listOf(Pt(100, 106), Pt(400, 106))),
                Stroke(listOf(Pt(450, 450))), // 1-point stroke
                Stroke(listOf(Pt(100, 114), Pt(400, 114))),
            )

        // 1. Existing node on selected stroke wins.
        val hitNode =
            HitTestMath.resolveNodeEditHit(
                strokes = strokes,
                selectedStrokeIndex = 0,
                x = 252.0,
                y = 100.0,
                nodeHitRadius = 10.0,
                curveHitRadius = 15.0,
            )
        assertTrue(hitNode is NodeEditHit.ExistingNode)
        assertEquals(2, (hitNode as NodeEditHit.ExistingNode).dotIndex)

        // 2. Tap on segment 1 (250->400) maps to raw insertIndex = 3 (between 250 and 400).
        val hitInsert =
            HitTestMath.resolveNodeEditHit(
                strokes = strokes,
                selectedStrokeIndex = 0,
                x = 325.0,
                y = 101.0,
                nodeHitRadius = 10.0,
                curveHitRadius = 15.0,
            )
        assertTrue(hitInsert is NodeEditHit.InsertOnCurve)
        val ins = hitInsert as NodeEditHit.InsertOnCurve
        assertEquals(3, ins.insertIndex)
        assertEquals(Pt(325, 100), ins.point)

        // 3. Dead-zone tap near existing node on selected stroke returns DeadZone (no-op, never deselects).
        val deadZone =
            HitTestMath.resolveNodeEditHit(
                strokes = strokes,
                selectedStrokeIndex = 0,
                x = 260.0,
                y = 100.0,
                nodeHitRadius = 8.0,
                curveHitRadius = 12.0,
                minInsertClearance = 15.0,
            )
        assertEquals(NodeEditHit.DeadZone, deadZone)

        // 4. Priority 3: OtherStroke via curve hit picks closest non-selected stroke.
        val otherCurve =
            HitTestMath.resolveNodeEditHit(
                strokes = strokes,
                selectedStrokeIndex = 2,
                x = 200.0,
                y = 113.0,
                nodeHitRadius = 8.0,
                curveHitRadius = 12.0,
            )
        assertTrue(otherCurve is NodeEditHit.OtherStroke)
        assertEquals(3, (otherCurve as NodeEditHit.OtherStroke).strokeIndex)

        // 5. Tap on 1-point stroke matches via node hit as OtherStroke.
        val onePt =
            HitTestMath.resolveNodeEditHit(
                strokes = strokes,
                selectedStrokeIndex = null,
                x = 452.0,
                y = 451.0,
                nodeHitRadius = 8.0,
                curveHitRadius = 8.0,
            )
        assertTrue(onePt is NodeEditHit.OtherStroke)
        assertEquals(2, (onePt as NodeEditHit.OtherStroke).strokeIndex)

        // 6. Out-of-bounds selectedStrokeIndex safely falls back to checking strokes / empty canvas.
        val empty =
            HitTestMath.resolveNodeEditHit(
                strokes = strokes,
                selectedStrokeIndex = 99,
                x = 10.0,
                y = 490.0,
                nodeHitRadius = 10.0,
                curveHitRadius = 10.0,
            )
        assertNull(empty)
    }

    @Test
    fun resolveNodeEditHit_rejectsNaNAndNegativeRadiiEagerly() {
        assertThrows(IllegalArgumentException::class.java) {
            HitTestMath.resolveNodeEditHit(emptyList(), null, Double.NaN, 10.0, 10.0, 10.0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            HitTestMath.resolveNodeEditHit(emptyList(), null, 10.0, Double.POSITIVE_INFINITY, 10.0, 10.0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            HitTestMath.resolveNodeEditHit(emptyList(), null, 10.0, 10.0, -1.0, 10.0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            HitTestMath.resolveNodeEditHit(emptyList(), null, 10.0, 10.0, 10.0, -0.5)
        }
        assertThrows(IllegalArgumentException::class.java) {
            HitTestMath.resolveNodeEditHit(emptyList(), null, 10.0, 10.0, 10.0, 10.0, Double.NaN)
        }
    }
}
