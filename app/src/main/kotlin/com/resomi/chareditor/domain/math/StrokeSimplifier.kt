package com.resomi.chareditor.domain.math

import com.resomi.chareditor.domain.model.Pt
import com.resomi.chareditor.domain.model.deduplicateAdjacent
import java.util.PriorityQueue
import kotlin.math.acos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class SimplifyResult(
    val dots: List<Pt>,
    val maxError: Double,
)

data class PruneCandidate(
    val dotIndex: Int,
    val error: Double,
)

/**
 * Two-stage corner-preserving stroke simplifier in 512x512 canvas coordinates:
 * 1. Iterative adaptive Ramer-Douglas-Peucker (RDP) pre-filter capping raw strokes to <= 50 points.
 * 2. Synchronous greedy natural-cubic-spline error reduction dynamically protecting sharp CJK corners (>= 60 deg).
 */
object StrokeSimplifier {
    const val DEFAULT_TOLERANCE: Double = 2.5
    const val DEFAULT_PREFILTER_EPSILON: Double = 0.75
    const val DEFAULT_MIN_DRAWN_SPACING: Double = 10.0
    const val MIN_CORNER_ARM_LENGTH: Double = 8.0
    const val MAX_STAGE1_POINTS: Int = 50
    const val DEFAULT_CORNER_ANGLE_DEGREES: Double = 60.0
    const val ERROR_SUBDIVISIONS: Int = 8

    private const val MIN_DOUBLING_EPSILON: Double = 0.25
    private const val MAX_RDP_EPSILON: Double = 1024.0

    /**
     * Collapses closely-spaced point clusters produced by slow finger/stylus movement in O(N log N)
     * time while preserving endpoints, closed loops, and sharp CJK corners/hooks
     * (`len >= [MIN_CORNER_ARM_LENGTH]` and turning angle `>= [cornerAngleDegrees]`).
     */
    fun decimateClosePoints(
        rawDots: List<Pt>,
        minDistance: Double = DEFAULT_MIN_DRAWN_SPACING,
        cornerAngleDegrees: Double = DEFAULT_CORNER_ANGLE_DEGREES,
    ): List<Pt> {
        require(minDistance.isFinite() && minDistance >= 0.0) { "minDistance must be finite and >= 0" }
        require(cornerAngleDegrees in 0.0..180.0) { "cornerAngleDegrees must be in 0..180" }
        val clean = rawDots.deduplicateAdjacent()
        if (clean.size <= 2 || minDistance == 0.0) return clean

        val n = clean.size
        val lastIdx = n - 1
        val minDistSq = minDistance * minDistance
        val prev = IntArray(n) { it - 1 }
        val next = IntArray(n) { if (it < lastIdx) it + 1 else -1 }
        val alive = BooleanArray(n) { true }
        var aliveCount = n
        val isClosedEndpoints = clean[0] == clean[lastIdx]

        fun edgeDistSq(
            u: Int,
            v: Int,
        ): Double {
            val dx = (clean[v].x - clean[u].x).toDouble()
            val dy = (clean[v].y - clean[u].y).toDouble()
            return dx * dx + dy * dy
        }

        fun canRemoveVertex(idx: Int): Boolean {
            if (idx <= 0 || idx >= lastIdx || !alive[idx]) return false
            if (aliveCount <= 3 && isClosedEndpoints) return false
            val p = prev[idx]
            val nx = next[idx]
            if (p == -1 || nx == -1) return false
            return !isCornerTriplet(clean[p], clean[idx], clean[nx], cornerAngleDegrees)
        }

        val heap = PriorityQueue<EdgeEntry>(n)
        for (i in 0 until lastIdx) {
            val dSq = edgeDistSq(i, i + 1)
            if (dSq < minDistSq) {
                heap.add(EdgeEntry(i, i + 1, dSq))
            }
        }

        while (aliveCount > 2 && heap.isNotEmpty()) {
            val edge = heap.poll() ?: break
            val u = edge.u
            val v = edge.v
            if (!alive[u] || !alive[v] || next[u] != v) continue

            val canRemoveU = canRemoveVertex(u)
            val canRemoveV = canRemoveVertex(v)
            if (!canRemoveU && !canRemoveV) continue

            val removeIdx =
                when {
                    canRemoveU && !canRemoveV -> u
                    !canRemoveU -> v
                    else -> {
                        val pu = prev[u]
                        val nv = next[v]
                        val ax = clean[pu].x.toDouble()
                        val ay = clean[pu].y.toDouble()
                        val bx = clean[nv].x.toDouble()
                        val by = clean[nv].y.toDouble()
                        val dU =
                            HitTestMath.distanceToSegmentSquared(
                                clean[u].x.toDouble(),
                                clean[u].y.toDouble(),
                                ax,
                                ay,
                                bx,
                                by,
                            )
                        val dV =
                            HitTestMath.distanceToSegmentSquared(
                                clean[v].x.toDouble(),
                                clean[v].y.toDouble(),
                                ax,
                                ay,
                                bx,
                                by,
                            )
                        if (dU < dV) u else v
                    }
                }

            val p = prev[removeIdx]
            val nx = next[removeIdx]
            alive[removeIdx] = false
            aliveCount--
            next[p] = nx
            prev[nx] = p

            val mergedDistSq = edgeDistSq(p, nx)
            if (mergedDistSq < minDistSq) {
                heap.add(EdgeEntry(p, nx, mergedDistSq))
            }
            // Re-enqueue adjacent short edges whose endpoint corner status may have changed.
            val pp = prev[p]
            if (pp != -1) {
                val leftDistSq = edgeDistSq(pp, p)
                if (leftDistSq < minDistSq) heap.add(EdgeEntry(pp, p, leftDistSq))
            }
            val nnx = next[nx]
            if (nnx != -1) {
                val rightDistSq = edgeDistSq(nx, nnx)
                if (rightDistSq < minDistSq) heap.add(EdgeEntry(nx, nnx, rightDistSq))
            }
        }

        val out = ArrayList<Pt>(aliveCount)
        var cur = 0
        while (cur != -1) {
            out.add(clean[cur])
            cur = next[cur]
        }
        return out.deduplicateAdjacent()
    }

    fun prefilterRdp(
        rawDots: List<Pt>,
        initialEpsilon: Double = DEFAULT_PREFILTER_EPSILON,
        maxPoints: Int = MAX_STAGE1_POINTS,
        cornerAngleDegrees: Double = DEFAULT_CORNER_ANGLE_DEGREES,
    ): List<Pt> {
        require(initialEpsilon.isFinite() && initialEpsilon >= 0.0) { "initialEpsilon must be finite and >= 0" }
        require(maxPoints >= 2) { "maxPoints must be >= 2" }
        require(cornerAngleDegrees in 0.0..180.0) { "cornerAngleDegrees must be in 0..180" }

        val clean = rawDots.deduplicateAdjacent()
        if (clean.size <= 2) return clean

        var filtered = rdpIterative(clean, initialEpsilon)
        var nextEpsilon = max(initialEpsilon * 2.0, MIN_DOUBLING_EPSILON)
        while (filtered.size > maxPoints && nextEpsilon <= MAX_RDP_EPSILON) {
            filtered = rdpIterative(clean, nextEpsilon)
            nextEpsilon *= 2.0
        }
        if (filtered.size > maxPoints) {
            // Pathological zig-zag fallback: keep endpoints, sharp corners, and evenly spaced samples.
            val cornerIndices = detectProtectedCornerIndices(filtered, cornerAngleDegrees)
            val kept = linkedSetOf(0, filtered.lastIndex)
            for (c in cornerIndices) {
                if (kept.size < maxPoints) kept.add(c)
            }
            val step = filtered.lastIndex.toDouble() / (maxPoints - 1)
            for (i in 1 until maxPoints - 1) {
                if (kept.size >= maxPoints) break
                kept.add((i * step).toInt().coerceIn(0, filtered.lastIndex))
            }
            return kept.sorted().map { filtered[it] }.deduplicateAdjacent()
        }
        return filtered
    }

    /**
     * Detects interior indices whose turning angle is >= [cornerAngleDegrees] (protecting CJK hooks/bends).
     */
    fun detectProtectedCornerIndices(
        dots: List<Pt>,
        cornerAngleDegrees: Double = DEFAULT_CORNER_ANGLE_DEGREES,
    ): Set<Int> {
        require(cornerAngleDegrees in 0.0..180.0) { "cornerAngleDegrees must be in 0..180" }
        if (dots.size < 3) return emptySet()
        val corners = mutableSetOf<Int>()
        for (i in 1 until dots.lastIndex) {
            if (isCornerAt(dots, i, cornerAngleDegrees)) {
                corners.add(i)
            }
        }
        return corners
    }

    /**
     * Simplifies [rawDots] so the resulting natural cubic spline stays within [tolerance].
     * [SimplifyResult.maxError] consistently measures true symmetric curve deviation against [rawDots].
     */
    fun simplify(
        rawDots: List<Pt>,
        tolerance: Double = DEFAULT_TOLERANCE,
        cornerAngleDegrees: Double = DEFAULT_CORNER_ANGLE_DEGREES,
        runStage1Prefilter: Boolean = true,
    ): SimplifyResult {
        require(tolerance.isFinite() && tolerance >= 0.0) { "tolerance must be finite and >= 0" }
        require(cornerAngleDegrees in 0.0..180.0) { "cornerAngleDegrees must be in 0..180" }

        val clean = rawDots.deduplicateAdjacent()
        if (clean.size <= 2) return SimplifyResult(clean, 0.0)
        if (tolerance == 0.0 && clean.size <= MAX_STAGE1_POINTS) {
            return SimplifyResult(clean, 0.0)
        }

        val stage1 =
            when {
                runStage1Prefilter -> {
                    val initEps = min(DEFAULT_PREFILTER_EPSILON, tolerance)
                    prefilterRdp(
                        clean,
                        initialEpsilon = initEps,
                        maxPoints = MAX_STAGE1_POINTS,
                        cornerAngleDegrees = cornerAngleDegrees,
                    )
                }
                clean.size > MAX_STAGE1_POINTS -> {
                    prefilterRdp(clean, initialEpsilon = 0.0, maxPoints = MAX_STAGE1_POINTS, cornerAngleDegrees = cornerAngleDegrees)
                }
                else -> clean
            }

        val baselinePolyline = samplePolyline(clean)
        if (stage1.size <= 2) {
            val err = symmetricMaxDist(baselinePolyline, samplePolyline(stage1))
            return SimplifyResult(stage1, err)
        }

        val evalRefPolyline = if (clean.size <= MAX_STAGE1_POINTS) baselinePolyline else samplePolyline(stage1)
        val current = stage1.toMutableList()
        var currentErr = if (current == clean) 0.0 else symmetricMaxDist(evalRefPolyline, samplePolyline(current))
        val toleranceSq = tolerance * tolerance

        while (current.size > 2) {
            val best = findLowestErrorRemovable(current, evalRefPolyline, cornerAngleDegrees, maxAllowedSq = toleranceSq) ?: break
            current.removeAt(best.dotIndex)
            currentErr = best.error
        }

        val finalDots = current.toList()
        val reportedErr =
            if (clean.size <= MAX_STAGE1_POINTS) {
                currentErr
            } else {
                symmetricMaxDist(baselinePolyline, samplePolyline(finalDots))
            }
        return SimplifyResult(dots = finalDots, maxError = reportedErr)
    }

    /**
     * Identifies the single removable interior point whose removal alters the spline the least.
     * Returned [PruneCandidate.dotIndex] always indexes directly into the caller's [dots] list.
     * Returns `null` when no removable interior points remain.
     */
    fun findSafestPointToPrune(
        dots: List<Pt>,
        cornerAngleDegrees: Double = DEFAULT_CORNER_ANGLE_DEGREES,
    ): PruneCandidate? {
        require(cornerAngleDegrees in 0.0..180.0) { "cornerAngleDegrees must be in 0..180" }
        if (dots.size <= 2) return null

        // Any adjacent duplicate is strictly zero-error removable directly at its raw index.
        for (i in 1 until dots.lastIndex) {
            if (dots[i] == dots[i - 1] || dots[i] == dots[i + 1]) {
                return PruneCandidate(dotIndex = i, error = 0.0)
            }
        }

        val baselinePolyline = samplePolyline(dots)
        return findLowestErrorRemovable(
            current = dots,
            baseline = baselinePolyline,
            cornerAngleDegrees = cornerAngleDegrees,
            maxAllowedSq = Double.POSITIVE_INFINITY,
        )
    }

    fun pruneSafestPoint(
        dots: List<Pt>,
        cornerAngleDegrees: Double = DEFAULT_CORNER_ANGLE_DEGREES,
    ): SimplifyResult? {
        val candidate = findSafestPointToPrune(dots, cornerAngleDegrees) ?: return null
        return SimplifyResult(
            dots = withoutIndex(dots, candidate.dotIndex),
            maxError = candidate.error,
        )
    }

    private fun findLowestErrorRemovable(
        current: List<Pt>,
        baseline: Polyline,
        cornerAngleDegrees: Double,
        maxAllowedSq: Double,
    ): PruneCandidate? {
        var bestIdx = -1
        var bestErrSq = maxAllowedSq

        for (i in 1 until current.lastIndex) {
            // Re-evaluate corners dynamically so beveled corners lock immediately once exposed.
            if (isCornerAt(current, i, cornerAngleDegrees)) continue
            val trial = withoutIndex(current, i)
            val cand = samplePolyline(trial)
            val focusIdx = ((i - 1).coerceAtLeast(0) * ERROR_SUBDIVISIONS).coerceAtMost(cand.size - 1)
            val errSq = symmetricMaxDistSq(baseline, cand, cutoffSq = bestErrSq, candFocusIdx = focusIdx)
            if (errSq < bestErrSq) {
                bestErrSq = errSq
                bestIdx = i
            }
        }
        return if (bestIdx == -1) null else PruneCandidate(bestIdx, sqrt(bestErrSq))
    }

    private fun isCornerAt(
        dots: List<Pt>,
        index: Int,
        cornerAngleDegrees: Double,
    ): Boolean = isCornerTriplet(dots[index - 1], dots[index], dots[index + 1], cornerAngleDegrees)

    private fun isCornerTriplet(
        prevPt: Pt,
        currPt: Pt,
        nextPt: Pt,
        cornerAngleDegrees: Double,
    ): Boolean {
        val v1x = (currPt.x - prevPt.x).toDouble()
        val v1y = (currPt.y - prevPt.y).toDouble()
        val v2x = (nextPt.x - currPt.x).toDouble()
        val v2y = (nextPt.y - currPt.y).toDouble()
        val len1 = hypot(v1x, v1y)
        val len2 = hypot(v2x, v2y)
        if (len1 < MIN_CORNER_ARM_LENGTH || len2 < MIN_CORNER_ARM_LENGTH) return false
        val cosTheta = ((v1x * v2x + v1y * v2y) / (len1 * len2)).coerceIn(-1.0, 1.0)
        return Math.toDegrees(acos(cosTheta)) >= cornerAngleDegrees
    }

    private class EdgeEntry(
        val u: Int,
        val v: Int,
        val distSq: Double,
    ) : Comparable<EdgeEntry> {
        override fun compareTo(other: EdgeEntry): Int {
            val cmp = distSq.compareTo(other.distSq)
            if (cmp != 0) return cmp
            val uCmp = u.compareTo(other.u)
            return if (uCmp != 0) uCmp else v.compareTo(other.v)
        }
    }

    private class Polyline(
        val xs: DoubleArray,
        val ys: DoubleArray,
    ) {
        val size: Int get() = xs.size
    }

    private fun samplePolyline(dots: List<Pt>): Polyline {
        val segments = SplineMath.computeSegments(dots)
        if (segments.isEmpty()) {
            val first = dots.firstOrNull() ?: return Polyline(DoubleArray(0), DoubleArray(0))
            return Polyline(doubleArrayOf(first.x.toDouble()), doubleArrayOf(first.y.toDouble()))
        }
        val total = segments.size * ERROR_SUBDIVISIONS + 1
        val xs = DoubleArray(total)
        val ys = DoubleArray(total)
        var out = 0
        for (seg in segments) {
            for (step in 0 until ERROR_SUBDIVISIONS) {
                val t = step.toDouble() / ERROR_SUBDIVISIONS
                val u = 1.0 - t
                val uu = u * u
                val tt = t * t
                val b0 = uu * u
                val b1 = 3.0 * uu * t
                val b2 = 3.0 * u * tt
                val b3 = tt * t
                xs[out] = b0 * seg.x1 + b1 * seg.cx1 + b2 * seg.cx2 + b3 * seg.x2
                ys[out] = b0 * seg.y1 + b1 * seg.cy1 + b2 * seg.cy2 + b3 * seg.y2
                out++
            }
        }
        val last = segments.last()
        xs[out] = last.x2
        ys[out] = last.y2
        return Polyline(xs, ys)
    }

    private fun symmetricMaxDist(
        a: Polyline,
        b: Polyline,
    ): Double = sqrt(symmetricMaxDistSq(a, b, cutoffSq = Double.POSITIVE_INFINITY, candFocusIdx = 0))

    /**
     * Exact symmetric max point-to-polyline squared distance with early-abort at [cutoffSq],
     * warm-started segment search, and AABB rejection for zero-allocation inner loops.
     */
    private fun symmetricMaxDistSq(
        base: Polyline,
        cand: Polyline,
        cutoffSq: Double,
        candFocusIdx: Int,
    ): Double {
        if (base.size == 0 && cand.size == 0) return 0.0
        if (base.size == 0 || cand.size == 0) return Double.POSITIVE_INFINITY

        // Check candidate samples around the removed knot first to fail fast on high-error removals.
        val dCandToBase = directedMaxDistSq(cand, base, cutoffSq, startIdx = candFocusIdx)
        if (dCandToBase >= cutoffSq) return Double.POSITIVE_INFINITY

        val baseFocusIdx = (candFocusIdx.toLong() * base.size / cand.size).toInt().coerceIn(0, base.size - 1)
        val dBaseToCand = directedMaxDistSq(base, cand, cutoffSq, startIdx = baseFocusIdx)
        if (dBaseToCand >= cutoffSq) return Double.POSITIVE_INFINITY

        return max(dCandToBase, dBaseToCand)
    }

    private fun directedMaxDistSq(
        src: Polyline,
        dst: Polyline,
        cutoffSq: Double,
        startIdx: Int,
    ): Double {
        val dstSegCount = dst.size - 1
        var maxDistSq = 0.0
        var hintSeg = 0
        val n = src.size

        for (offset in 0 until n) {
            val sIdx = (startIdx + offset) % n
            val sx = src.xs[sIdx]
            val sy = src.ys[sIdx]

            val minDistSq =
                if (dstSegCount <= 0) {
                    val dx = sx - dst.xs[0]
                    val dy = sy - dst.ys[0]
                    dx * dx + dy * dy
                } else {
                    var bestSq =
                        HitTestMath.distanceToSegmentSquared(
                            sx,
                            sy,
                            dst.xs[hintSeg],
                            dst.ys[hintSeg],
                            dst.xs[hintSeg + 1],
                            dst.ys[hintSeg + 1],
                        )
                    var bestSeg = hintSeg

                    // Check adjacent segments around hint first for a tight upper bound.
                    if (hintSeg + 1 < dstSegCount) {
                        val nextSq =
                            HitTestMath.distanceToSegmentSquared(
                                sx,
                                sy,
                                dst.xs[hintSeg + 1],
                                dst.ys[hintSeg + 1],
                                dst.xs[hintSeg + 2],
                                dst.ys[hintSeg + 2],
                            )
                        if (nextSq < bestSq) {
                            bestSq = nextSq
                            bestSeg = hintSeg + 1
                        }
                    }

                    // Full exact scan with fast AABB rejection so result is 100% exact.
                    if (bestSq > 1e-9) {
                        for (j in 0 until dstSegCount) {
                            if (j == hintSeg || j == hintSeg + 1) continue
                            val ax = dst.xs[j]
                            val ay = dst.ys[j]
                            val bx = dst.xs[j + 1]
                            val by = dst.ys[j + 1]

                            val dxBox =
                                when {
                                    sx < min(ax, bx) -> min(ax, bx) - sx
                                    sx > max(ax, bx) -> sx - max(ax, bx)
                                    else -> 0.0
                                }
                            if (dxBox * dxBox >= bestSq) continue

                            val dyBox =
                                when {
                                    sy < min(ay, by) -> min(ay, by) - sy
                                    sy > max(ay, by) -> sy - max(ay, by)
                                    else -> 0.0
                                }
                            if (dyBox * dyBox >= bestSq) continue

                            val dSq = HitTestMath.distanceToSegmentSquared(sx, sy, ax, ay, bx, by)
                            if (dSq < bestSq) {
                                bestSq = dSq
                                bestSeg = j
                            }
                        }
                    }
                    hintSeg = bestSeg
                    bestSq
                }

            if (minDistSq >= cutoffSq) return Double.POSITIVE_INFINITY
            if (minDistSq > maxDistSq) maxDistSq = minDistSq
        }
        return maxDistSq
    }

    private fun withoutIndex(
        list: List<Pt>,
        indexToRemove: Int,
    ): List<Pt> =
        ArrayList<Pt>(list.size - 1).apply {
            for (i in list.indices) {
                if (i != indexToRemove) add(list[i])
            }
        }

    /**
     * Iterative Ramer-Douglas-Peucker avoiding recursion stack limits on dense touch streams.
     */
    private fun rdpIterative(
        pts: List<Pt>,
        epsilon: Double,
    ): List<Pt> {
        if (pts.size <= 2) return pts
        val epsilonSq = epsilon * epsilon
        val keep = BooleanArray(pts.size)
        keep[0] = true
        keep[pts.lastIndex] = true

        val stackStart = IntArray(pts.size)
        val stackEnd = IntArray(pts.size)
        var sp = 0
        stackStart[sp] = 0
        stackEnd[sp] = pts.lastIndex
        sp++

        while (sp > 0) {
            sp--
            val start = stackStart[sp]
            val end = stackEnd[sp]
            if (end - start <= 1) continue

            val ax = pts[start].x.toDouble()
            val ay = pts[start].y.toDouble()
            val bx = pts[end].x.toDouble()
            val by = pts[end].y.toDouble()

            var maxDistSq = -1.0
            var maxIdx = -1
            for (i in (start + 1) until end) {
                val dSq = HitTestMath.distanceToSegmentSquared(pts[i].x.toDouble(), pts[i].y.toDouble(), ax, ay, bx, by)
                if (dSq > maxDistSq) {
                    maxDistSq = dSq
                    maxIdx = i
                }
            }

            if (maxIdx != -1 && maxDistSq > epsilonSq) {
                keep[maxIdx] = true
                stackStart[sp] = start
                stackEnd[sp] = maxIdx
                sp++
                stackStart[sp] = maxIdx
                stackEnd[sp] = end
                sp++
            }
        }

        return buildList {
            for (i in pts.indices) {
                if (keep[i]) add(pts[i])
            }
        }
    }
}
