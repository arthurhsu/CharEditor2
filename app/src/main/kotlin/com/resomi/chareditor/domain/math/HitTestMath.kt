package com.resomi.chareditor.domain.math

import com.resomi.chareditor.domain.model.Pt
import com.resomi.chareditor.domain.model.Stroke
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class PointD(
    val x: Double,
    val y: Double,
)

data class NodeHit(
    val strokeIndex: Int,
    val dotIndex: Int,
    val distance: Double,
)

data class CurveHit(
    val strokeIndex: Int,
    val segmentIndex: Int,
    val point: PointD,
    val distance: Double,
)

sealed interface NodeEditHit {
    data class ExistingNode(
        val strokeIndex: Int,
        val dotIndex: Int,
        val distance: Double,
    ) : NodeEditHit

    data class InsertOnCurve(
        val strokeIndex: Int,
        val insertIndex: Int,
        val point: Pt,
        val distance: Double,
    ) : NodeEditHit

    data class OtherStroke(
        val strokeIndex: Int,
        val distance: Double,
    ) : NodeEditHit

    /** Tap landed on the selected stroke's curve inside [HitTestMath.DEFAULT_MIN_INSERT_CLEARANCE] of a node. */
    data object DeadZone : NodeEditHit
}

/**
 * Pure-Kotlin Bezier hit-testing and point-to-segment distance math in 512x512 canvas coordinates.
 */
object HitTestMath {
    const val DEFAULT_MIN_INSERT_CLEARANCE: Double = 12.0
    const val DEFAULT_CURVE_SUBDIVISIONS: Int = 16

    fun hitTestNode(
        strokes: List<Stroke>,
        x: Double,
        y: Double,
        maxDistance: Double,
        targetStrokeIndex: Int? = null,
        excludedStrokeIndices: Set<Int> = emptySet(),
    ): NodeHit? {
        require(x.isFinite() && y.isFinite()) { "Hit coordinates must be finite" }
        require(maxDistance.isFinite() && maxDistance >= 0.0) { "maxDistance must be finite and >= 0" }
        val maxDistSq = maxDistance * maxDistance
        var best: NodeHit? = null
        var bestDistSq = Double.POSITIVE_INFINITY

        val indices =
            if (targetStrokeIndex != null) {
                if (targetStrokeIndex !in strokes.indices) return null
                targetStrokeIndex..targetStrokeIndex
            } else {
                strokes.indices
            }

        for (sIdx in indices) {
            if (sIdx in excludedStrokeIndices) continue
            val dots = strokes[sIdx].dots
            for (dIdx in dots.indices) {
                val dx = x - dots[dIdx].x
                val dy = y - dots[dIdx].y
                val distSq = dx * dx + dy * dy
                if (distSq <= maxDistSq && distSq < bestDistSq) {
                    bestDistSq = distSq
                    best = NodeHit(sIdx, dIdx, sqrt(distSq))
                }
            }
        }
        return best
    }

    /**
     * Hit-tests rendered cubic Bezier segments (1-point strokes have no curve segments; match them via [hitTestNode]).
     * Returned [CurveHit.point] is evaluated directly on the cubic Bezier curve via [SplineMath.evaluateCubic].
     */
    fun hitTestCurve(
        strokes: List<Stroke>,
        x: Double,
        y: Double,
        maxDistance: Double,
        targetStrokeIndex: Int? = null,
        subdivisions: Int = DEFAULT_CURVE_SUBDIVISIONS,
        excludedStrokeIndices: Set<Int> = emptySet(),
    ): CurveHit? {
        require(x.isFinite() && y.isFinite()) { "Hit coordinates must be finite" }
        require(maxDistance.isFinite() && maxDistance >= 0.0) { "maxDistance must be finite and >= 0" }
        require(subdivisions >= 1) { "subdivisions must be >= 1" }
        val maxDistSq = maxDistance * maxDistance
        var best: CurveHit? = null
        var bestDistSq = Double.POSITIVE_INFINITY

        val indices =
            if (targetStrokeIndex != null) {
                if (targetStrokeIndex !in strokes.indices) return null
                targetStrokeIndex..targetStrokeIndex
            } else {
                strokes.indices
            }

        for (sIdx in indices) {
            if (sIdx in excludedStrokeIndices) continue
            val segments = SplineMath.computeSegments(strokes[sIdx].dots)
            for (segIdx in segments.indices) {
                val seg = segments[segIdx]
                var prevX = seg.x1
                var prevY = seg.y1
                for (step in 1..subdivisions) {
                    val t1 = step.toDouble() / subdivisions
                    val curr = SplineMath.evaluateCubic(seg, t1)
                    val u = projectionParam(x, y, prevX, prevY, curr.x, curr.y)
                    val t0 = (step - 1).toDouble() / subdivisions
                    val evalT = t0 + u * (t1 - t0)
                    val onCurve = SplineMath.evaluateCubic(seg, evalT)
                    val dx = x - onCurve.x
                    val dy = y - onCurve.y
                    val distSq = dx * dx + dy * dy
                    if (distSq <= maxDistSq && distSq < bestDistSq) {
                        bestDistSq = distSq
                        best =
                            CurveHit(
                                strokeIndex = sIdx,
                                segmentIndex = segIdx,
                                point = onCurve,
                                distance = sqrt(distSq),
                            )
                    }
                    prevX = curr.x
                    prevY = curr.y
                }
            }
        }
        return best
    }

    /**
     * Resolves Node Edit taps with strict priority:
     * 1. Existing node on the selected stroke
     * 2. Curve insertion on the selected stroke (requiring [minInsertClearance] from existing nodes;
     *    taps inside the clearance dead-zone return [NodeEditHit.DeadZone] rather than deselecting)
     * 3. Any other stroke (node or curve)
     * 4. Empty canvas (`null`)
     */
    fun resolveNodeEditHit(
        strokes: List<Stroke>,
        selectedStrokeIndex: Int?,
        x: Double,
        y: Double,
        nodeHitRadius: Double,
        curveHitRadius: Double,
        minInsertClearance: Double = DEFAULT_MIN_INSERT_CLEARANCE,
        excludedStrokeIndices: Set<Int> = emptySet(),
    ): NodeEditHit? {
        require(x.isFinite() && y.isFinite()) { "Hit coordinates must be finite" }
        require(nodeHitRadius.isFinite() && nodeHitRadius >= 0.0) { "nodeHitRadius must be finite and >= 0" }
        require(curveHitRadius.isFinite() && curveHitRadius >= 0.0) { "curveHitRadius must be finite and >= 0" }
        require(minInsertClearance.isFinite() && minInsertClearance >= 0.0) {
            "minInsertClearance must be finite and >= 0"
        }

        if (selectedStrokeIndex != null &&
            selectedStrokeIndex in strokes.indices &&
            selectedStrokeIndex !in excludedStrokeIndices
        ) {
            hitTestNode(strokes, x, y, nodeHitRadius, targetStrokeIndex = selectedStrokeIndex)?.let { hit ->
                return NodeEditHit.ExistingNode(hit.strokeIndex, hit.dotIndex, hit.distance)
            }

            hitTestCurve(strokes, x, y, curveHitRadius, targetStrokeIndex = selectedStrokeIndex)?.let { hit ->
                val selectedDots = strokes[selectedStrokeIndex].dots
                val insertPt = Pt(hit.point.x.roundToInt(), hit.point.y.roundToInt()).clamped()
                val tooCloseToExisting =
                    selectedDots.any { dot ->
                        dot == insertPt || hypot(hit.point.x - dot.x, hit.point.y - dot.y) < minInsertClearance
                    }
                if (tooCloseToExisting) {
                    // Dead-zone near an existing node on the selected stroke: preserve selection as a no-op.
                    return NodeEditHit.DeadZone
                }
                val insertIndex = mapSegmentEndToRawIndex(selectedDots, hit.segmentIndex)
                return NodeEditHit.InsertOnCurve(
                    strokeIndex = selectedStrokeIndex,
                    insertIndex = insertIndex,
                    point = insertPt,
                    distance = hit.distance,
                )
            }
        }

        var bestOtherStroke: Int? = null
        var bestOtherDist = Double.POSITIVE_INFINITY
        for (sIdx in strokes.indices) {
            if (sIdx == selectedStrokeIndex || sIdx in excludedStrokeIndices) continue
            val nodeHit = hitTestNode(strokes, x, y, nodeHitRadius, targetStrokeIndex = sIdx)
            if (nodeHit != null && nodeHit.distance < bestOtherDist) {
                bestOtherDist = nodeHit.distance
                bestOtherStroke = sIdx
            }
            val curveHit = hitTestCurve(strokes, x, y, curveHitRadius, targetStrokeIndex = sIdx)
            if (curveHit != null && curveHit.distance < bestOtherDist) {
                bestOtherDist = curveHit.distance
                bestOtherStroke = sIdx
            }
        }
        return bestOtherStroke?.let { NodeEditHit.OtherStroke(it, bestOtherDist) }
    }

    /**
     * Zero-allocation squared Euclidean distance from (px, py) to finite segment (ax, ay)-(bx, by).
     */
    fun distanceToSegmentSquared(
        px: Double,
        py: Double,
        ax: Double,
        ay: Double,
        bx: Double,
        by: Double,
    ): Double {
        val abx = bx - ax
        val aby = by - ay
        val lenSq = abx * abx + aby * aby
        val u =
            if (lenSq <= 1e-12) {
                0.0
            } else {
                (((px - ax) * abx + (py - ay) * aby) / lenSq).coerceIn(0.0, 1.0)
            }
        val dx = px - (ax + u * abx)
        val dy = py - (ay + u * aby)
        return dx * dx + dy * dy
    }

    private fun projectionParam(
        px: Double,
        py: Double,
        ax: Double,
        ay: Double,
        bx: Double,
        by: Double,
    ): Double {
        val abx = bx - ax
        val aby = by - ay
        val lenSq = abx * abx + aby * aby
        return if (lenSq <= 1e-12) {
            0.0
        } else {
            (((px - ax) * abx + (py - ay) * aby) / lenSq).coerceIn(0.0, 1.0)
        }
    }

    /**
     * Maps deduplicated segment [segmentIndex] (connecting unique run `segmentIndex` to `segmentIndex + 1`)
     * to the raw insertion index right before the start of unique run `segmentIndex + 1`.
     */
    private fun mapSegmentEndToRawIndex(
        rawDots: List<Pt>,
        segmentIndex: Int,
    ): Int {
        var uniqueRun = 0
        for (i in 1 until rawDots.size) {
            if (rawDots[i] != rawDots[i - 1]) {
                uniqueRun++
                if (uniqueRun == segmentIndex + 1) {
                    return i
                }
            }
        }
        return rawDots.size
    }
}
