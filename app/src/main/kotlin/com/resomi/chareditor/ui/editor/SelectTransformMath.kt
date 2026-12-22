package com.resomi.chareditor.ui.editor

import com.resomi.chareditor.domain.math.BoundingBox
import com.resomi.chareditor.domain.math.SplineMath
import com.resomi.chareditor.domain.math.TransformMath
import com.resomi.chareditor.domain.model.CanvasSpec
import com.resomi.chareditor.domain.model.Stroke
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class TransformHandle {
    BODY,
    TOP_LEFT,
    TOP_RIGHT,
    BOTTOM_LEFT,
    BOTTOM_RIGHT,
    TOP,
    BOTTOM,
    LEFT,
    RIGHT,
    ROTATE,
}

data class TransformSession(
    val strokeIndices: Set<Int>,
    val baseStrokes: List<Stroke>,
    val baseBounds: BoundingBox,
)

data class RotateHandlePlacement(
    val handleX: Double,
    val handleY: Double,
    val stemAnchorX: Double,
    val stemAnchorY: Double,
)

data class CanvasRect(
    val left: Double,
    val top: Double,
    val right: Double,
    val bottom: Double,
) {
    fun contains(
        x: Double,
        y: Double,
    ): Boolean = x in left..right && y in top..bottom

    companion object {
        fun fromPoints(
            x1: Double,
            y1: Double,
            x2: Double,
            y2: Double,
        ): CanvasRect =
            CanvasRect(
                left = min(x1, x2).coerceIn(CanvasSpec.MIN_COORD.toDouble(), CanvasSpec.MAX_COORD.toDouble()),
                top = min(y1, y2).coerceIn(CanvasSpec.MIN_COORD.toDouble(), CanvasSpec.MAX_COORD.toDouble()),
                right = max(x1, x2).coerceIn(CanvasSpec.MIN_COORD.toDouble(), CanvasSpec.MAX_COORD.toDouble()),
                bottom = max(y1, y2).coerceIn(CanvasSpec.MIN_COORD.toDouble(), CanvasSpec.MAX_COORD.toDouble()),
            )
    }
}

data class PowerToolsCallbacks(
    val onSelectStrokesByLasso: (Set<Int>, Boolean) -> Unit = { _, _ -> },
    val onSelectAllStrokes: () -> Unit = {},
    val onOptimizeAllStrokes: () -> Unit = {},
    val onApplyNumericTransform: (
        dx: Int,
        dy: Int,
        scaleXPercent: Double,
        scaleYPercent: Double,
        rotateDegrees: Double,
    ) -> Unit = { _, _, _, _, _ -> },
)

/**
 * Pure hit-test and snapshot-transform math for Select/Transform mode in 512x512 canvas units.
 */
object SelectTransformMath {
    const val BASE_ROTATE_HANDLE_OFFSET: Double = 28.0
    const val MIN_ROTATE_HANDLE_OFFSET: Double = 8.0
    const val MIN_SCALE_RATIO: Double = 0.05
    const val MAX_SCALE_RATIO: Double = 16.0
    private const val HANDLE_CANVAS_MARGIN: Double = 10.0

    fun rotateHandleOffset(viewportZoom: Float): Double {
        val zoom = if (viewportZoom.isFinite()) viewportZoom.coerceAtLeast(1f) else 1f
        return (BASE_ROTATE_HANDLE_OFFSET / zoom.toDouble()).coerceAtLeast(MIN_ROTATE_HANDLE_OFFSET)
    }

    /**
     * Places the rotation handle inside `[0, 511]`: above [bounds] by default, flipped below when
     * the top edge would clip off-canvas, or inset inside full-height selections.
     */
    fun rotateHandlePlacement(
        bounds: BoundingBox,
        rotateOffset: Double,
    ): RotateHandlePlacement {
        val cx = bounds.centerX
        val topY = bounds.minY.toDouble() - rotateOffset
        if (topY >= HANDLE_CANVAS_MARGIN) {
            return RotateHandlePlacement(cx, topY, cx, bounds.minY.toDouble())
        }
        val bottomY = bounds.maxY.toDouble() + rotateOffset
        if (bottomY <= CanvasSpec.MAX_COORD - HANDLE_CANVAS_MARGIN) {
            return RotateHandlePlacement(cx, bottomY, cx, bounds.maxY.toDouble())
        }
        val insetY = (bounds.minY.toDouble() + rotateOffset).coerceAtMost(bounds.centerY)
        return RotateHandlePlacement(cx, insetY, cx, bounds.minY.toDouble())
    }

    /**
     * Returns only non-degenerate scale handle positions for [bounds] so zero-span horizontal,
     * vertical, and 1-point strokes never expose overlapping no-op handles.
     */
    fun activeScaleHandlePositions(bounds: BoundingBox): List<Pair<TransformHandle, Pair<Double, Double>>> {
        val hasW = bounds.width > 0
        val hasH = bounds.height > 0
        val minX = bounds.minX.toDouble()
        val minY = bounds.minY.toDouble()
        val maxX = bounds.maxX.toDouble()
        val maxY = bounds.maxY.toDouble()
        val cx = bounds.centerX
        val cy = bounds.centerY

        return buildList {
            if (hasW && hasH) {
                add(TransformHandle.TOP_LEFT to (minX to minY))
                add(TransformHandle.TOP_RIGHT to (maxX to minY))
                add(TransformHandle.BOTTOM_LEFT to (minX to maxY))
                add(TransformHandle.BOTTOM_RIGHT to (maxX to maxY))
            }
            if (hasH) {
                add(TransformHandle.TOP to (cx to minY))
                add(TransformHandle.BOTTOM to (cx to maxY))
            }
            if (hasW) {
                add(TransformHandle.LEFT to (minX to cy))
                add(TransformHandle.RIGHT to (maxX to cy))
            }
        }
    }

    fun hasRotateHandle(bounds: BoundingBox): Boolean = bounds.width > 0 || bounds.height > 0

    /**
     * Arbitrates all active handles in a single nearest-distance pass (`ROTATE > corners > edges`
     * on exact ties) and preserves `BODY` reachability at the center of small strokes.
     */
    fun hitTestHandle(
        bounds: BoundingBox,
        x: Double,
        y: Double,
        hitRadius: Double,
        rotateOffset: Double,
    ): TransformHandle? {
        if (!x.isFinite() || !y.isFinite() || !hitRadius.isFinite() || hitRadius < 0.0) return null

        var bestHandle: TransformHandle? = null
        var bestDist = Double.POSITIVE_INFINITY

        if (hasRotateHandle(bounds)) {
            val rot = rotateHandlePlacement(bounds, rotateOffset)
            val d = hypot(x - rot.handleX, y - rot.handleY)
            if (d <= hitRadius && d < bestDist) {
                bestDist = d
                bestHandle = TransformHandle.ROTATE
            }
        }

        for ((handle, pos) in activeScaleHandlePositions(bounds)) {
            val d = hypot(x - pos.first, y - pos.second)
            if (d <= hitRadius && d < bestDist) {
                bestDist = d
                bestHandle = handle
            }
        }

        val minX = bounds.minX.toDouble()
        val minY = bounds.minY.toDouble()
        val maxX = bounds.maxX.toDouble()
        val maxY = bounds.maxY.toDouble()
        val insideCore = x in minX..maxX && y in minY..maxY

        // On small strokes where corner/edge hit radii cover the interior, center touches drag BODY.
        if (bestHandle != null && bestHandle != TransformHandle.ROTATE && insideCore) {
            val distToCenter = hypot(x - bounds.centerX, y - bounds.centerY)
            if (distToCenter < bestDist) {
                return TransformHandle.BODY
            }
        }

        if (bestHandle != null) return bestHandle

        val pad = hitRadius * 0.5
        if (x in (minX - pad)..(maxX + pad) && y in (minY - pad)..(maxY + pad)) {
            return TransformHandle.BODY
        }
        return null
    }

    /**
     * Applies a gesture-start snapshot transform for [handle] to the selected strokes in [session].
     */
    fun applyTransform(
        session: TransformSession,
        handle: TransformHandle,
        startX: Double,
        startY: Double,
        curX: Double,
        curY: Double,
    ): List<Stroke> {
        if (!startX.isFinite() || !startY.isFinite() || !curX.isFinite() || !curY.isFinite()) {
            return session.baseStrokes
        }
        val sortedIndices = session.strokeIndices.filter { it in session.baseStrokes.indices }.sorted()
        if (sortedIndices.isEmpty()) return session.baseStrokes
        val selectedBase = sortedIndices.map { session.baseStrokes[it] }
        val bounds = session.baseBounds

        val transformedSelected =
            when (handle) {
                TransformHandle.BODY -> {
                    val dx = (curX - startX).roundToInt()
                    val dy = (curY - startY).roundToInt()
                    TransformMath.translate(selectedBase, dx, dy)
                }
                TransformHandle.ROTATE -> {
                    val startAngle = atan2(startY - bounds.centerY, startX - bounds.centerX)
                    val curAngle = atan2(curY - bounds.centerY, curX - bounds.centerX)
                    val degrees = Math.toDegrees(curAngle - startAngle)
                    TransformMath.rotate(selectedBase, degrees, bounds.centerX, bounds.centerY)
                }
                TransformHandle.TOP_LEFT,
                TransformHandle.TOP_RIGHT,
                TransformHandle.BOTTOM_LEFT,
                TransformHandle.BOTTOM_RIGHT,
                -> {
                    val (pivotX, pivotY) =
                        when (handle) {
                            TransformHandle.TOP_LEFT -> bounds.maxX.toDouble() to bounds.maxY.toDouble()
                            TransformHandle.TOP_RIGHT -> bounds.minX.toDouble() to bounds.maxY.toDouble()
                            TransformHandle.BOTTOM_LEFT -> bounds.maxX.toDouble() to bounds.minY.toDouble()
                            else -> bounds.minX.toDouble() to bounds.minY.toDouble()
                        }
                    // Signed projection prevents bouncing/re-expanding when dragging past the opposite pivot.
                    val dx0 = startX - pivotX
                    val dy0 = startY - pivotY
                    val lenSq = dx0 * dx0 + dy0 * dy0
                    val ratio =
                        if (lenSq > 1e-3) {
                            (((curX - pivotX) * dx0 + (curY - pivotY) * dy0) / lenSq)
                                .coerceIn(MIN_SCALE_RATIO, MAX_SCALE_RATIO)
                        } else {
                            1.0
                        }
                    TransformMath.scale(selectedBase, ratio, ratio, pivotX, pivotY)
                }
                TransformHandle.LEFT -> {
                    val pivotX = bounds.maxX.toDouble()
                    val span = bounds.width.toDouble()
                    val sx =
                        if (span > 1e-3) {
                            ((span + (startX - curX)) / span).coerceIn(MIN_SCALE_RATIO, MAX_SCALE_RATIO)
                        } else {
                            1.0
                        }
                    TransformMath.scale(selectedBase, sx, 1.0, pivotX, bounds.centerY)
                }
                TransformHandle.RIGHT -> {
                    val pivotX = bounds.minX.toDouble()
                    val span = bounds.width.toDouble()
                    val sx =
                        if (span > 1e-3) {
                            ((span + (curX - startX)) / span).coerceIn(MIN_SCALE_RATIO, MAX_SCALE_RATIO)
                        } else {
                            1.0
                        }
                    TransformMath.scale(selectedBase, sx, 1.0, pivotX, bounds.centerY)
                }
                TransformHandle.TOP -> {
                    val pivotY = bounds.maxY.toDouble()
                    val span = bounds.height.toDouble()
                    val sy =
                        if (span > 1e-3) {
                            ((span + (startY - curY)) / span).coerceIn(MIN_SCALE_RATIO, MAX_SCALE_RATIO)
                        } else {
                            1.0
                        }
                    TransformMath.scale(selectedBase, 1.0, sy, bounds.centerX, pivotY)
                }
                TransformHandle.BOTTOM -> {
                    val pivotY = bounds.minY.toDouble()
                    val span = bounds.height.toDouble()
                    val sy =
                        if (span > 1e-3) {
                            ((span + (curY - startY)) / span).coerceIn(MIN_SCALE_RATIO, MAX_SCALE_RATIO)
                        } else {
                            1.0
                        }
                    TransformMath.scale(selectedBase, 1.0, sy, bounds.centerX, pivotY)
                }
            }

        val merged = session.baseStrokes.toMutableList()
        for (i in sortedIndices.indices) {
            merged[sortedIndices[i]] = transformedSelected[i]
        }
        return merged
    }

    /**
     * Returns indices of visible strokes whose dots or rendered cubic curve samples intersect [rect].
     */
    fun findStrokesIntersectingRect(
        strokes: List<Stroke>,
        rect: CanvasRect,
        excludedStrokeIndices: Set<Int> = emptySet(),
    ): Set<Int> {
        val matched = linkedSetOf<Int>()
        for (idx in strokes.indices) {
            if (idx in excludedStrokeIndices) continue
            val dots = strokes[idx].dots
            if (dots.isEmpty()) continue
            if (dots.any { rect.contains(it.x.toDouble(), it.y.toDouble()) }) {
                matched.add(idx)
                continue
            }
            val segments = SplineMath.computeSegments(dots)
            var hitCurve = false
            for (seg in segments) {
                var prevX = seg.x1
                var prevY = seg.y1
                for (step in 1..LASSO_CURVE_SUBDIVISIONS) {
                    val t = step.toDouble() / LASSO_CURVE_SUBDIVISIONS
                    val pt = SplineMath.evaluateCubic(seg, t)
                    if (segmentIntersectsRect(prevX, prevY, pt.x, pt.y, rect)) {
                        hitCurve = true
                        break
                    }
                    prevX = pt.x
                    prevY = pt.y
                }
                if (hitCurve) break
            }
            if (hitCurve) matched.add(idx)
        }
        return matched
    }

    /**
     * Liang-Barsky segment-vs-AABB intersection test so fast strokes crossing through a narrow lasso match.
     */
    private fun segmentIntersectsRect(
        x0: Double,
        y0: Double,
        x1: Double,
        y1: Double,
        rect: CanvasRect,
    ): Boolean {
        val dx = x1 - x0
        val dy = y1 - y0
        var tMin = 0.0
        var tMax = 1.0

        val p = doubleArrayOf(-dx, dx, -dy, dy)
        val q = doubleArrayOf(x0 - rect.left, rect.right - x0, y0 - rect.top, rect.bottom - y0)
        for (i in 0 until 4) {
            if (p[i] == 0.0) {
                if (q[i] < 0.0) return false
            } else {
                val r = q[i] / p[i]
                if (p[i] < 0.0) {
                    if (r > tMax) return false
                    if (r > tMin) tMin = r
                } else {
                    if (r < tMin) return false
                    if (r < tMax) tMax = r
                }
            }
        }
        return tMin <= tMax
    }

    private const val LASSO_CURVE_SUBDIVISIONS: Int = 8
}
