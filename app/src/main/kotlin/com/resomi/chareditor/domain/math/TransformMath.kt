package com.resomi.chareditor.domain.math

import com.resomi.chareditor.domain.model.CanvasSpec
import com.resomi.chareditor.domain.model.Pt
import com.resomi.chareditor.domain.model.Stroke
import com.resomi.chareditor.domain.model.deduplicateAdjacent
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

data class BoundingBox(
    val minX: Int,
    val minY: Int,
    val maxX: Int,
    val maxY: Int,
) {
    val width: Int get() = maxX - minX
    val height: Int get() = maxY - minY
    val centerX: Double get() = (minX + maxX) / 2.0
    val centerY: Double get() = (minY + maxY) / 2.0
}

/**
 * Snapshot-based geometric transforms for strokes on the 512x512 integer grid.
 * Callers pass the immutable gesture-start snapshot on every frame to avoid cumulative rounding drift.
 */
object TransformMath {
    const val MIN_SCALE_SPAN: Double = 4.0

    fun boundingBox(stroke: Stroke): BoundingBox? = boundingBox(listOf(stroke))

    fun boundingBox(strokes: List<Stroke>): BoundingBox? {
        var minX = Int.MAX_VALUE
        var minY = Int.MAX_VALUE
        var maxX = Int.MIN_VALUE
        var maxY = Int.MIN_VALUE
        var found = false

        for (stroke in strokes) {
            for (pt in stroke.dots) {
                found = true
                if (pt.x < minX) minX = pt.x
                if (pt.y < minY) minY = pt.y
                if (pt.x > maxX) maxX = pt.x
                if (pt.y > maxY) maxY = pt.y
            }
        }
        return if (found) BoundingBox(minX, minY, maxX, maxY) else null
    }

    fun translate(
        stroke: Stroke,
        dx: Int,
        dy: Int,
    ): Stroke = translate(listOf(stroke), dx, dy).first()

    /**
     * Translates [strokes] while clamping (dx, dy) against selection bounding-box margins
     * so dragging against canvas borders never squishes stroke geometry.
     */
    fun translate(
        strokes: List<Stroke>,
        dx: Int,
        dy: Int,
    ): List<Stroke> {
        val bbox = boundingBox(strokes) ?: return strokes
        val minDx = CanvasSpec.MIN_COORD - bbox.minX
        val maxDx = CanvasSpec.MAX_COORD - bbox.maxX
        val minDy = CanvasSpec.MIN_COORD - bbox.minY
        val maxDy = CanvasSpec.MAX_COORD - bbox.maxY

        val clampedDx = if (minDx <= maxDx) dx.coerceIn(minDx, maxDx) else 0
        val clampedDy = if (minDy <= maxDy) dy.coerceIn(minDy, maxDy) else 0

        return strokes.map { stroke ->
            Stroke(
                dots =
                    stroke.dots
                        .map { pt -> Pt(pt.x + clampedDx, pt.y + clampedDy).clamped() }
                        .deduplicateAdjacent(),
            )
        }
    }

    fun scale(
        stroke: Stroke,
        scaleX: Double,
        scaleY: Double,
        pivotX: Double? = null,
        pivotY: Double? = null,
    ): Stroke = scale(listOf(stroke), scaleX, scaleY, pivotX, pivotY).first()

    /**
     * Scales [strokes] around ([pivotX], [pivotY]) (defaulting to the selection bbox center).
     * Caps the minimum span floor at `min(MIN_SCALE_SPAN, origSpan)` so narrow strokes keep
     * identity at `scale = 1.0`, shifts inside `0..511` when the result fits, and preserves
     * >= 2 distinct points for every multi-point stroke.
     */
    fun scale(
        strokes: List<Stroke>,
        scaleX: Double,
        scaleY: Double,
        pivotX: Double? = null,
        pivotY: Double? = null,
    ): List<Stroke> {
        require(scaleX.isFinite() && scaleX > 0.0) { "scaleX must be finite and > 0, got $scaleX" }
        require(scaleY.isFinite() && scaleY > 0.0) { "scaleY must be finite and > 0, got $scaleY" }
        require(pivotX == null || pivotX.isFinite()) { "pivotX must be finite, got $pivotX" }
        require(pivotY == null || pivotY.isFinite()) { "pivotY must be finite, got $pivotY" }

        val bbox = boundingBox(strokes) ?: return strokes
        val px = pivotX ?: bbox.centerX
        val py = pivotY ?: bbox.centerY

        val effectiveSx =
            if (bbox.width > 0) {
                max(scaleX, min(MIN_SCALE_SPAN, bbox.width.toDouble()) / bbox.width)
            } else {
                scaleX
            }
        val effectiveSy =
            if (bbox.height > 0) {
                max(scaleY, min(MIN_SCALE_SPAN, bbox.height.toDouble()) / bbox.height)
            } else {
                scaleY
            }

        val rawTransformed =
            strokes.map { stroke ->
                stroke.dots.map { pt ->
                    val nx = (px + (pt.x - px) * effectiveSx).roundToInt()
                    val ny = (py + (pt.y - py) * effectiveSy).roundToInt()
                    Pt(nx, ny)
                }
            }
        return fitInsideCanvas(strokes, rawTransformed)
    }

    fun rotate(
        stroke: Stroke,
        degrees: Double,
        pivotX: Double? = null,
        pivotY: Double? = null,
    ): Stroke = rotate(listOf(stroke), degrees, pivotX, pivotY).first()

    /**
     * Rotates [strokes] clockwise by [degrees] (screen coordinates, +Y down) around ([pivotX], [pivotY]).
     * Shifts transformed geometry back into `0..511` when it fits to avoid wall-squishing.
     */
    fun rotate(
        strokes: List<Stroke>,
        degrees: Double,
        pivotX: Double? = null,
        pivotY: Double? = null,
    ): List<Stroke> {
        require(degrees.isFinite()) { "Rotation degrees must be finite, got $degrees" }
        require(pivotX == null || pivotX.isFinite()) { "pivotX must be finite, got $pivotX" }
        require(pivotY == null || pivotY.isFinite()) { "pivotY must be finite, got $pivotY" }

        val bbox = boundingBox(strokes) ?: return strokes
        val px = pivotX ?: bbox.centerX
        val py = pivotY ?: bbox.centerY

        val rad = Math.toRadians(degrees)
        val cosT = cos(rad)
        val sinT = sin(rad)

        val rawTransformed =
            strokes.map { stroke ->
                stroke.dots.map { pt ->
                    val ox = pt.x - px
                    val oy = pt.y - py
                    val nx = (px + ox * cosT - oy * sinT).roundToInt()
                    val ny = (py + ox * sinT + oy * cosT).roundToInt()
                    Pt(nx, ny)
                }
            }
        return fitInsideCanvas(strokes, rawTransformed)
    }

    /**
     * Composes scale -> clockwise rotation around the selection bounding-box center -> translation
     * in a single floating-point pass, rounding and fitting inside `0..511` once to avoid intermediate
     * border-clamp shifts and double integer quantization.
     */
    fun transformAffine(
        strokes: List<Stroke>,
        scaleX: Double,
        scaleY: Double,
        rotateDegrees: Double,
        dx: Int,
        dy: Int,
    ): List<Stroke> {
        require(scaleX.isFinite() && scaleX > 0.0) { "scaleX must be finite and > 0, got $scaleX" }
        require(scaleY.isFinite() && scaleY > 0.0) { "scaleY must be finite and > 0, got $scaleY" }
        require(rotateDegrees.isFinite()) { "rotateDegrees must be finite, got $rotateDegrees" }

        val bbox = boundingBox(strokes) ?: return strokes
        val px = bbox.centerX
        val py = bbox.centerY

        val effectiveSx =
            if (bbox.width > 0) {
                max(scaleX, min(MIN_SCALE_SPAN, bbox.width.toDouble()) / bbox.width)
            } else {
                scaleX
            }
        val effectiveSy =
            if (bbox.height > 0) {
                max(scaleY, min(MIN_SCALE_SPAN, bbox.height.toDouble()) / bbox.height)
            } else {
                scaleY
            }
        val rad = Math.toRadians(rotateDegrees)
        val cosT = cos(rad)
        val sinT = sin(rad)

        val rawTransformed =
            strokes.map { stroke ->
                stroke.dots.map { pt ->
                    val sx = (pt.x - px) * effectiveSx
                    val sy = (pt.y - py) * effectiveSy
                    val rx = sx * cosT - sy * sinT
                    val ry = sx * sinT + sy * cosT
                    Pt(
                        x = (px + rx + dx).roundToInt(),
                        y = (py + ry + dy).roundToInt(),
                    )
                }
            }
        return fitInsideCanvas(strokes, rawTransformed)
    }

    private fun fitInsideCanvas(
        originals: List<Stroke>,
        transformedDots: List<List<Pt>>,
    ): List<Stroke> {
        var minX = Int.MAX_VALUE
        var minY = Int.MAX_VALUE
        var maxX = Int.MIN_VALUE
        var maxY = Int.MIN_VALUE
        for (dots in transformedDots) {
            for (pt in dots) {
                if (pt.x < minX) minX = pt.x
                if (pt.y < minY) minY = pt.y
                if (pt.x > maxX) maxX = pt.x
                if (pt.y > maxY) maxY = pt.y
            }
        }
        if (minX == Int.MAX_VALUE) return originals

        val shiftX = computeAxisShift(minX, maxX)
        val shiftY = computeAxisShift(minY, maxY)

        return originals.indices.map { idx ->
            val origUnique = originals[idx].deduplicatedDots()
            val shifted =
                transformedDots[idx]
                    .map { pt -> Pt(pt.x + shiftX, pt.y + shiftY).clamped() }
                    .deduplicateAdjacent()
            if (origUnique.size >= 2 && shifted.size < 2) {
                preserveMinimumTwoPoints(origUnique, shifted.first())
            } else {
                Stroke(shifted)
            }
        }
    }

    private fun computeAxisShift(
        minVal: Int,
        maxVal: Int,
    ): Int {
        val span = maxVal - minVal
        if (span > CanvasSpec.MAX_COORD - CanvasSpec.MIN_COORD) return 0
        return when {
            minVal < CanvasSpec.MIN_COORD -> CanvasSpec.MIN_COORD - minVal
            maxVal > CanvasSpec.MAX_COORD -> CanvasSpec.MAX_COORD - maxVal
            else -> 0
        }
    }

    private fun preserveMinimumTwoPoints(
        origUnique: List<Pt>,
        anchor: Pt,
    ): Stroke {
        val dx = origUnique.last().x - origUnique.first().x
        val dy = origUnique.last().y - origUnique.first().y
        val stepX =
            when {
                dx > 0 -> 1
                dx < 0 -> -1
                else -> 0
            }
        val stepY =
            when {
                dy > 0 -> 1
                dy < 0 -> -1
                else -> 0
            }
        val candidate = Pt(anchor.x + stepX, anchor.y + stepY).clamped()
        val second =
            if (candidate != anchor) {
                candidate
            } else {
                val altX = if (anchor.x < CanvasSpec.MAX_COORD) anchor.x + 1 else anchor.x - 1
                Pt(altX, anchor.y)
            }
        return Stroke(listOf(anchor, second))
    }
}
