package com.resomi.chareditor.ui.editor

import com.resomi.chareditor.domain.math.BoundingBox
import com.resomi.chareditor.domain.math.TransformMath
import com.resomi.chareditor.domain.model.Pt
import com.resomi.chareditor.domain.model.Stroke
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectTransformMathTest {
    @Test
    fun hitTestHandle_usesNearestDistanceArbitrationAndPreservesSmallBoxBody() {
        val bounds = BoundingBox(minX = 100, minY = 100, maxX = 300, maxY = 300)
        val rotOffset = SelectTransformMath.rotateHandleOffset(1f)
        val rot = SelectTransformMath.rotateHandlePlacement(bounds, rotOffset)

        assertEquals(TransformHandle.ROTATE, SelectTransformMath.hitTestHandle(bounds, rot.handleX, rot.handleY, 12.0, rotOffset))
        // Even when touch hitRadius (35) > rotateOffset (28), tapping directly on TOP hits TOP, not ROTATE.
        assertEquals(TransformHandle.TOP, SelectTransformMath.hitTestHandle(bounds, 200.0, 100.0, 35.0, rotOffset))
        assertEquals(TransformHandle.TOP_LEFT, SelectTransformMath.hitTestHandle(bounds, 102.0, 99.0, 12.0, rotOffset))
        assertEquals(TransformHandle.BOTTOM_RIGHT, SelectTransformMath.hitTestHandle(bounds, 298.0, 302.0, 12.0, rotOffset))
        assertEquals(TransformHandle.RIGHT, SelectTransformMath.hitTestHandle(bounds, 301.0, 200.0, 12.0, rotOffset))
        assertEquals(TransformHandle.BODY, SelectTransformMath.hitTestHandle(bounds, 200.0, 200.0, 12.0, rotOffset))
        assertNull(SelectTransformMath.hitTestHandle(bounds, 450.0, 450.0, 12.0, rotOffset))
        assertNull(SelectTransformMath.hitTestHandle(bounds, Double.NaN, 200.0, 12.0, rotOffset))

        // Small dot stroke (< 2 * hitRadius): touching center drags BODY rather than accidentally grabbing a corner.
        val tinyBox = BoundingBox(minX = 240, minY = 240, maxX = 270, maxY = 270)
        assertEquals(TransformHandle.BODY, SelectTransformMath.hitTestHandle(tinyBox, 255.0, 255.0, 30.0, rotOffset))
    }

    @Test
    fun zeroSpanStrokesAndTopEdgeRotateHandle_stayReachableInBounds() {
        val rotOffset = 28.0

        // Horizontal stroke (height == 0): center drags BODY; LEFT/RIGHT scale; TOP/BOTTOM suppressed.
        val horiz = BoundingBox(minX = 100, minY = 200, maxX = 400, maxY = 200)
        assertEquals(TransformHandle.BODY, SelectTransformMath.hitTestHandle(horiz, 250.0, 200.0, 24.0, rotOffset))
        assertEquals(TransformHandle.RIGHT, SelectTransformMath.hitTestHandle(horiz, 400.0, 200.0, 24.0, rotOffset))
        assertTrue(SelectTransformMath.hasRotateHandle(horiz))

        // Vertical stroke (width == 0): center drags BODY; TOP/BOTTOM scale.
        val vert = BoundingBox(minX = 250, minY = 100, maxX = 250, maxY = 400)
        assertEquals(TransformHandle.BODY, SelectTransformMath.hitTestHandle(vert, 250.0, 250.0, 24.0, rotOffset))
        assertEquals(TransformHandle.BOTTOM, SelectTransformMath.hitTestHandle(vert, 250.0, 400.0, 24.0, rotOffset))

        // 1-point stroke: no scale or rotate handles; BODY is reachable directly.
        val onePt = BoundingBox(minX = 200, minY = 200, maxX = 200, maxY = 200)
        assertFalse(SelectTransformMath.hasRotateHandle(onePt))
        assertTrue(SelectTransformMath.activeScaleHandlePositions(onePt).isEmpty())
        assertEquals(TransformHandle.BODY, SelectTransformMath.hitTestHandle(onePt, 200.0, 200.0, 24.0, rotOffset))

        // Top-edge stroke flips rotation handle below maxY inside [0, 511].
        val topClip = BoundingBox(minX = 100, minY = 5, maxX = 300, maxY = 80)
        val flipped = SelectTransformMath.rotateHandlePlacement(topClip, rotOffset)
        assertEquals(80.0 + rotOffset, flipped.handleY, 1e-4)
        assertEquals(80.0, flipped.stemAnchorY, 1e-4)

        // Full-height stroke places rotation handle inset inside [0, 511].
        val fullHeight = BoundingBox(minX = 100, minY = 0, maxX = 300, maxY = 511)
        val inset = SelectTransformMath.rotateHandlePlacement(fullHeight, rotOffset)
        assertTrue(inset.handleY in 0.0..511.0)
    }

    @Test
    fun applyTransform_translatesRelativeEdgeScalesSignedCornerScalesAndRotates() {
        val baseStrokes =
            listOf(
                Stroke(listOf(Pt(100, 200), Pt(200, 200))),
                Stroke(listOf(Pt(100, 300), Pt(200, 300))),
            )
        val bounds = TransformMath.boundingBox(baseStrokes)!!
        val session = TransformSession(setOf(0, 1), baseStrokes, bounds)

        // Translate body by (+30, -20).
        val moved = SelectTransformMath.applyTransform(session, TransformHandle.BODY, 150.0, 250.0, 180.0, 230.0)
        assertEquals(listOf(Pt(130, 180), Pt(230, 180)), moved[0].dots)
        assertEquals(listOf(Pt(130, 280), Pt(230, 280)), moved[1].dots)

        // Off-center touch on RIGHT edge (startX = 190 instead of 200) moving +100px scales 2x without jump.
        val scaledRight = SelectTransformMath.applyTransform(session, TransformHandle.RIGHT, 190.0, 250.0, 290.0, 250.0)
        assertEquals(listOf(Pt(100, 200), Pt(300, 200)), scaledRight[0].dots)

        // LEFT edge moving -50px scales 1.5x around maxX = 200.
        val scaledLeft = SelectTransformMath.applyTransform(session, TransformHandle.LEFT, 105.0, 250.0, 55.0, 250.0)
        assertEquals(listOf(Pt(50, 200), Pt(200, 200)), scaledLeft[0].dots)

        // Corner drag past opposite pivot clamps to MIN_SCALE_RATIO instead of bouncing/re-expanding.
        val pastPivot = SelectTransformMath.applyTransform(session, TransformHandle.BOTTOM_RIGHT, 200.0, 300.0, 10.0, 10.0)
        val pastBounds = TransformMath.boundingBox(pastPivot)!!
        assertTrue(pastBounds.width <= 10 && pastBounds.height <= 10)

        // Rotate 90 deg clockwise around center (150, 250): top (150, 200) -> right (200, 250).
        val rotated = SelectTransformMath.applyTransform(session, TransformHandle.ROTATE, 150.0, 170.0, 230.0, 250.0)
        assertEquals(listOf(Pt(200, 200), Pt(200, 300)), rotated[0].dots)
        assertEquals(listOf(Pt(100, 200), Pt(100, 300)), rotated[1].dots)
    }
}
