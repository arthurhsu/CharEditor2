package com.resomi.chareditor.domain.math

import com.resomi.chareditor.domain.model.Pt
import com.resomi.chareditor.domain.model.Stroke
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransformMathTest {
    @Test
    fun translate_clampsToBoundingBoxMarginsWithoutSquishingShape() {
        val strokes =
            listOf(
                Stroke(listOf(Pt(100, 100), Pt(200, 150))),
                Stroke(listOf(Pt(200, 150), Pt(300, 200))),
            )
        val moved = TransformMath.translate(strokes, dx = 500, dy = -500)
        // Shared bbox is (100..300, 100..200) -> clamped dx = 211, clamped dy = -100.
        assertEquals(listOf(Pt(311, 0), Pt(411, 50)), moved[0].dots)
        assertEquals(listOf(Pt(411, 50), Pt(511, 100)), moved[1].dots)

        val origBox = TransformMath.boundingBox(strokes)!!
        val movedBox = TransformMath.boundingBox(moved)!!
        assertEquals(origBox.width, movedBox.width)
        assertEquals(origBox.height, movedBox.height)
    }

    @Test
    fun rotate_usesExactPiOver180UnmutatedOriginalXAndSlidesOffCanvasWall() {
        val stroke = Stroke(listOf(Pt(356, 256), Pt(356, 356)))
        val rotated90 = TransformMath.rotate(stroke, degrees = 90.0, pivotX = 256.0, pivotY = 256.0)
        assertEquals(listOf(Pt(256, 356), Pt(156, 356)), rotated90.dots)

        val rotatedNeg90 = TransformMath.rotate(stroke, degrees = -90.0, pivotX = 256.0, pivotY = 256.0)
        assertEquals(listOf(Pt(256, 156), Pt(356, 156)), rotatedNeg90.dots)

        // Full 360 deg rotation returns exact original coordinates (no v1 PI/100 bug).
        val rotated360 = TransformMath.rotate(stroke, degrees = 360.0, pivotX = 256.0, pivotY = 256.0)
        assertEquals(stroke.dots, rotated360.dots)

        // Rotating near top edge slides cleanly inside 0..511 without truncating stroke length.
        val nearTop = Stroke(listOf(Pt(100, 5), Pt(300, 5)))
        val rotatedNearTop = TransformMath.rotate(nearTop, degrees = 90.0)
        val box = TransformMath.boundingBox(rotatedNearTop)!!
        assertEquals(0, box.minY)
        assertEquals(200, box.height)
    }

    @Test
    fun scale_preservesNarrowStrokesOnIdentityAndProtectsMultiStrokeShrink() {
        // Nearly vertical stroke (width = 1) must NOT widen on identity or Y-only scale.
        val nearVertical = Stroke(listOf(Pt(256, 100), Pt(257, 400)))
        assertEquals(nearVertical.dots, TransformMath.scale(nearVertical, scaleX = 1.0, scaleY = 1.0).dots)
        val stretchedY = TransformMath.scale(nearVertical, scaleX = 1.0, scaleY = 1.2)
        assertEquals(1, TransformMath.boundingBox(stretchedY)!!.width)

        // Pure horizontal stroke (height = 0) with external pivot scales relative to pivot cleanly.
        val horiz = Stroke(listOf(Pt(100, 200), Pt(300, 200)))
        assertEquals(listOf(Pt(150, 200), Pt(250, 200)), TransformMath.scale(horiz, scaleX = 0.5, scaleY = 2.0).dots)
        val singlePt = Stroke(listOf(Pt(200, 200)))
        assertEquals(
            listOf(Pt(300, 200)),
            TransformMath.scale(singlePt, scaleX = 2.0, scaleY = 1.0, pivotX = 100.0, pivotY = 200.0).dots,
        )

        // Extreme shrink respects MIN_SCALE_SPAN (>= 4px) on union and never collapses a small accent stroke to 1 pt.
        val multi =
            listOf(
                Stroke(listOf(Pt(100, 100), Pt(500, 500))),
                Stroke(listOf(Pt(120, 120), Pt(126, 126))),
            )
        val shrunk = TransformMath.scale(multi, scaleX = 0.0001, scaleY = 0.0001)
        val unionBox = TransformMath.boundingBox(shrunk)!!
        assertTrue(unionBox.width >= 4)
        assertTrue(unionBox.height >= 4)
        assertTrue("Accent stroke must retain >= 2 distinct points", shrunk[1].dots.size >= 2)
    }

    @Test
    fun snapshotRotation_avoidsCumulativeDrift() {
        val start = Stroke(listOf(Pt(150, 150), Pt(350, 180), Pt(300, 360)))
        var last = start
        for (deg in 1..360) {
            last = TransformMath.rotate(start, degrees = deg.toDouble())
        }
        assertEquals(start.dots, last.dots)
    }

    @Test
    fun boundingBox_returnsNullForEmptyInput() {
        assertNull(TransformMath.boundingBox(emptyList()))
        assertNull(TransformMath.boundingBox(Stroke(emptyList())))
    }

    @Test(expected = IllegalArgumentException::class)
    fun scale_rejectsNonPositiveScale() {
        TransformMath.scale(emptyList(), scaleX = 0.0, scaleY = 1.0)
    }

    @Test(expected = IllegalArgumentException::class)
    fun scale_rejectsNonFinitePivotEvenOnEmptyInput() {
        TransformMath.scale(emptyList(), scaleX = 1.0, scaleY = 1.0, pivotX = Double.NaN)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rotate_rejectsNonFiniteDegreesOrPivot() {
        TransformMath.rotate(emptyList(), degrees = 10.0, pivotY = Double.POSITIVE_INFINITY)
    }
}
