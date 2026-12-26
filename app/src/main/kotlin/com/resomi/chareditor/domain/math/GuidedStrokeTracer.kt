package com.resomi.chareditor.domain.math

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * AnimCJK template-guided stroke decomposition & ordering over a [SkeletonGraph] extracted from
 * the user's scanned handwriting underlay:
 * 1. Aligns AnimCJK reference medians (`0..1024`) to the ink skeleton's bounding box.
 * 2. Validates bidirectional coverage so divergent handwriting variants fall back to pure skeletonization.
 * 3. Assigns resampled skeleton edge runs to their best-matching reference stroke using combined
 *    proximity + tangent alignment (splitting closed loops like `口` and crossings like `中`/`字`).
 * 4. Reconstructs each reference stroke via longest-valid-chain DAG DP in exact Traditional Chinese
 *    order & start->end direction directly from the user's actual handwritten skeleton geometry.
 */
object GuidedStrokeTracer {
    private const val RESAMPLE_STEP_CANVAS = 6.0
    private const val MIN_COVERAGE_RATIO = 0.50
    private const val MATCH_RADIUS_DIAG_RATIO = 0.14
    private const val MIN_MATCH_RADIUS_CANVAS = 24.0
    private const val MAX_MATCH_RADIUS_CANVAS = 68.0
    private const val ORIENTATION_PENALTY_CANVAS = 28.0
    private const val MIN_ASPECT_RATIO_SCALE = 0.55
    private const val MAX_ASPECT_RATIO_SCALE = 1.80
    private const val MIN_WHOLE_EDGE_UNMATCHED_LENGTH = 10.0
    private const val MIN_PARTIAL_UNMATCHED_LENGTH = 24.0
    private const val MIN_RUN_LENGTH_CANVAS = 6.0
    private const val GAP_SCORE_PENALTY = 0.25

    /**
     * Returns ordered, oriented polylines (in `512x512` canvas coordinates) when [guideMedians]
     * aligns well with [graph], or `null` when the guide diverges too far from the handwriting.
     */
    fun traceWithGuide(
        graph: SkeletonGraph,
        guideMedians: List<List<PointD>>,
    ): List<List<PointD>>? {
        val validGuide = guideMedians.filter { it.size >= 2 }
        if (graph.edges.isEmpty() || validGuide.isEmpty()) return null

        val skelBox = computeBounds(graph.edges.map { it.points }) ?: return null
        val guideBox = computeBounds(validGuide) ?: return null
        val alignedGuide = alignMediansToBounds(validGuide, guideBox, skelBox)
        val sampledGuides = alignedGuide.map(::resampleWithTangents)

        val sampledEdges = graph.edges.map { edge -> resampleWithTangents(edge.points) }
        val allSkelSamples = sampledEdges.flatMap { it.points }
        val allGuideSamples = sampledGuides.flatMap { it.points }
        if (allSkelSamples.isEmpty() || allGuideSamples.isEmpty()) return null

        val glyphDiag = max(64.0, hypot(skelBox.width, skelBox.height))
        val matchRadius = (glyphDiag * MATCH_RADIUS_DIAG_RATIO).coerceIn(MIN_MATCH_RADIUS_CANVAS, MAX_MATCH_RADIUS_CANVAS)
        val matchRadiusSq = matchRadius * matchRadius

        val guideCoverage = coverageFraction(allGuideSamples, allSkelSamples, matchRadiusSq)
        val skelCoverage = coverageFraction(allSkelSamples, allGuideSamples, matchRadiusSq)
        if (guideCoverage < MIN_COVERAGE_RATIO || skelCoverage < MIN_COVERAGE_RATIO) {
            return null
        }

        // Assign each sample along every skeleton edge to its best-matching guide stroke (or -1 if unmatched).
        val runsByGuide = Array(sampledGuides.size) { mutableListOf<AssignedRun>() }
        val unmatchedRuns = mutableListOf<List<PointD>>()

        for (sampledEdge in sampledEdges) {
            val n = sampledEdge.points.size
            if (n < 2) continue
            val labels = IntArray(n) { -1 }
            val projParams = DoubleArray(n)

            for (i in 0 until n) {
                val p = sampledEdge.points[i]
                val t = sampledEdge.tangents[i]
                var bestK = -1
                var bestCost = Double.POSITIVE_INFINITY
                var bestS = 0.0

                for (k in sampledGuides.indices) {
                    val proj = projectOntoGuide(p, sampledGuides[k])
                    if (proj.dist > matchRadius) continue
                    val align = abs(t.x * proj.tangent.x + t.y * proj.tangent.y)
                    val cost = proj.dist + (1.0 - align) * ORIENTATION_PENALTY_CANVAS
                    if (cost < bestCost) {
                        bestCost = cost
                        bestK = k
                        bestS = proj.param
                    }
                }
                labels[i] = bestK
                projParams[i] = bestS
            }

            smoothShortLabelIslands(labels)

            // Partition edge into contiguous runs sharing the same guide label (including shared junction vertex).
            var runStart = 0
            while (runStart < n) {
                val label = labels[runStart]
                var runEnd = runStart
                while (runEnd + 1 < n && labels[runEnd + 1] == label) {
                    runEnd++
                }
                // Overlap 1 point with the next run so split corners (e.g., `口`) meet cleanly.
                val sliceEnd = if (runEnd + 1 < n && label != -1) runEnd + 1 else runEnd
                val pts = sampledEdge.points.subList(runStart, sliceEnd + 1)
                if (pts.size >= 2) {
                    val len = UnderlayAutoTracer.polylineLength(pts)
                    if (label >= 0) {
                        val sStart = projParams[runStart]
                        val sEnd =
                            if (sliceEnd == runEnd) {
                                projParams[runEnd]
                            } else {
                                projectOntoGuide(pts.last(), sampledGuides[label]).param
                            }
                        val orientedPts = if (sStart <= sEnd) pts else pts.reversed()
                        val sLo = min(sStart, sEnd)
                        val sHi = max(sStart, sEnd)
                        runsByGuide[label].add(
                            AssignedRun(
                                points = orientedPts,
                                sStart = sLo,
                                sEnd = sHi,
                                length = len,
                            ),
                        )
                    } else {
                        val isWholeEdge = runStart == 0 && runEnd == n - 1
                        val minLen = if (isWholeEdge) MIN_WHOLE_EDGE_UNMATCHED_LENGTH else MIN_PARTIAL_UNMATCHED_LENGTH
                        if (len >= minLen) {
                            unmatchedRuns.add(orientCalligraphyDirection(pts))
                        }
                    }
                }
                runStart = runEnd + 1
            }
        }

        val bridgeGapMax = max(graph.estimatedStrokeWidthCanvas * 3.0, matchRadius * 1.1)
        val result = mutableListOf<List<PointD>>()

        for (k in sampledGuides.indices) {
            val runs = runsByGuide[k].filter { it.length >= MIN_RUN_LENGTH_CANVAS || runsByGuide[k].size == 1 }
            if (runs.isEmpty()) continue
            val assembled = assembleGuideStrokeRuns(runs, bridgeGapMax)
            if (assembled.size >= 2) {
                result.add(assembled)
            }
        }

        // Preserve any significant extra handwritten strokes (including standalone dots) that were not in the guide.
        for (extra in unmatchedRuns) {
            result.add(extra)
        }

        return result.takeIf { it.isNotEmpty() }
    }

    internal data class AssignedRun(
        val points: List<PointD>,
        val sStart: Double,
        val sEnd: Double,
        val length: Double,
    )

    /**
     * Exact O(R^2) DAG longest-valid-chain DP over runs sorted by [AssignedRun.sStart].
     * Bridges cleanly across crossings while ignoring stray overlapping mid-stroke fragments.
     */
    internal fun assembleGuideStrokeRuns(
        runs: List<AssignedRun>,
        bridgeGapMax: Double,
    ): List<PointD> {
        if (runs.isEmpty()) return emptyList()
        if (runs.size == 1) return runs[0].points

        val sorted = runs.sortedWith(compareBy<AssignedRun> { it.sStart }.thenBy { it.sEnd })
        val count = sorted.size
        val bestScore = DoubleArray(count) { sorted[it].length }
        val prevIdx = IntArray(count) { -1 }
        val maxGap = bridgeGapMax * 1.5

        for (j in 0 until count) {
            val cur = sorted[j]
            for (i in 0 until j) {
                val prev = sorted[i]
                if (cur.sEnd <= prev.sEnd + 0.01) continue
                if (cur.sStart < prev.sEnd - 0.15) continue
                val gap = hypot(cur.points.first().x - prev.points.last().x, cur.points.first().y - prev.points.last().y)
                if (gap > maxGap) continue
                val candidateScore = bestScore[i] + cur.length - gap * GAP_SCORE_PENALTY
                if (candidateScore > bestScore[j]) {
                    bestScore[j] = candidateScore
                    prevIdx[j] = i
                }
            }
        }

        var bestEnd = 0
        for (i in 1 until count) {
            if (bestScore[i] > bestScore[bestEnd]) bestEnd = i
        }

        val chainIndices = ArrayList<Int>()
        var cursor = bestEnd
        while (cursor != -1) {
            chainIndices.add(cursor)
            cursor = prevIdx[cursor]
        }
        chainIndices.reverse()

        val assembled = mutableListOf<PointD>()
        for (runIdx in chainIndices) {
            val pts = sorted[runIdx].points
            if (assembled.isEmpty()) {
                assembled.addAll(pts)
            } else {
                val gap = hypot(pts.first().x - assembled.last().x, pts.first().y - assembled.last().y)
                val startIdx = if (gap < 1.5 && pts.size > 1) 1 else 0
                for (pIdx in startIdx until pts.size) {
                    assembled.add(pts[pIdx])
                }
            }
        }
        return assembled
    }

    private data class RectBounds(
        val minX: Double,
        val minY: Double,
        val maxX: Double,
        val maxY: Double,
    ) {
        val width: Double get() = maxX - minX
        val height: Double get() = maxY - minY
        val centerX: Double get() = (minX + maxX) / 2.0
        val centerY: Double get() = (minY + maxY) / 2.0
    }

    private data class SampledPolyline(
        val points: List<PointD>,
        val tangents: List<PointD>,
        val params: DoubleArray,
    )

    private data class GuideProjection(
        val dist: Double,
        val param: Double,
        val tangent: PointD,
    )

    private fun computeBounds(polylines: List<List<PointD>>): RectBounds? {
        var minX = Double.POSITIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        var maxY = Double.NEGATIVE_INFINITY
        for (poly in polylines) {
            for (p in poly) {
                if (p.x < minX) minX = p.x
                if (p.y < minY) minY = p.y
                if (p.x > maxX) maxX = p.x
                if (p.y > maxY) maxY = p.y
            }
        }
        if (!minX.isFinite()) return null
        return RectBounds(minX, minY, maxX, maxY)
    }

    private fun alignMediansToBounds(
        medians: List<List<PointD>>,
        guideBox: RectBounds,
        skelBox: RectBounds,
    ): List<List<PointD>> {
        val guideSpan = max(guideBox.width, guideBox.height)
        val skelSpan = max(skelBox.width, skelBox.height)
        if (guideSpan < 1e-6 || skelSpan < 1e-6) return medians

        val uniformScale = skelSpan / guideSpan
        val rawSx = if (guideBox.width >= 20.0 && skelBox.width >= 12.0) skelBox.width / guideBox.width else uniformScale
        val rawSy = if (guideBox.height >= 20.0 && skelBox.height >= 12.0) skelBox.height / guideBox.height else uniformScale

        // Keep dominant axis full-span and clamp the minority axis ratio to avoid collapsing stylized proportions.
        val sx: Double
        val sy: Double
        if (skelBox.width >= skelBox.height) {
            sx = rawSx
            sy = rawSy.coerceIn(rawSx * MIN_ASPECT_RATIO_SCALE, rawSx * MAX_ASPECT_RATIO_SCALE)
        } else {
            sy = rawSy
            sx = rawSx.coerceIn(rawSy * MIN_ASPECT_RATIO_SCALE, rawSy * MAX_ASPECT_RATIO_SCALE)
        }

        return medians.map { poly ->
            poly.map { p ->
                PointD(
                    x = skelBox.centerX + (p.x - guideBox.centerX) * sx,
                    y = skelBox.centerY + (p.y - guideBox.centerY) * sy,
                )
            }
        }
    }

    private fun resampleWithTangents(poly: List<PointD>): SampledPolyline {
        val totalLen = UnderlayAutoTracer.polylineLength(poly)
        if (totalLen < 1e-6 || poly.size < 2) {
            val fallback = poly.take(2)
            return SampledPolyline(
                points = fallback,
                tangents = List(fallback.size) { PointD(1.0, 0.0) },
                params = DoubleArray(fallback.size) { if (it == 0) 0.0 else 1.0 },
            )
        }

        val steps = max(2, (totalLen / RESAMPLE_STEP_CANVAS).toInt())
        val pts = ArrayList<PointD>(steps + 1)
        val params = DoubleArray(steps + 1)

        var segIdx = 0
        var segStartDist = 0.0
        var segLen = hypot(poly[1].x - poly[0].x, poly[1].y - poly[0].y)

        for (i in 0..steps) {
            val s = i.toDouble() / steps
            params[i] = s
            val targetDist = s * totalLen
            while (segIdx + 1 < poly.lastIndex && segStartDist + segLen < targetDist) {
                segStartDist += segLen
                segIdx++
                segLen = hypot(poly[segIdx + 1].x - poly[segIdx].x, poly[segIdx + 1].y - poly[segIdx].y)
            }
            val frac = if (segLen > 1e-9) ((targetDist - segStartDist) / segLen).coerceIn(0.0, 1.0) else 0.0
            val a = poly[segIdx]
            val b = poly[segIdx + 1]
            pts.add(PointD(a.x + (b.x - a.x) * frac, a.y + (b.y - a.y) * frac))
        }

        val tangents = ArrayList<PointD>(pts.size)
        for (i in pts.indices) {
            val prev = pts[max(0, i - 2)]
            val next = pts[min(pts.lastIndex, i + 2)]
            val dx = next.x - prev.x
            val dy = next.y - prev.y
            val len = hypot(dx, dy)
            tangents.add(if (len > 1e-6) PointD(dx / len, dy / len) else PointD(1.0, 0.0))
        }
        return SampledPolyline(pts, tangents, params)
    }

    private fun coverageFraction(
        src: List<PointD>,
        dst: List<PointD>,
        radiusSq: Double,
    ): Double {
        var covered = 0
        for (p in src) {
            var hit = false
            for (q in dst) {
                val dx = p.x - q.x
                val dy = p.y - q.y
                if (dx * dx + dy * dy <= radiusSq) {
                    hit = true
                    break
                }
            }
            if (hit) covered++
        }
        return covered.toDouble() / src.size
    }

    private fun projectOntoGuide(
        p: PointD,
        guide: SampledPolyline,
    ): GuideProjection {
        val pts = guide.points
        var bestDistSq = Double.POSITIVE_INFINITY
        var bestIdx = 0
        var bestFrac = 0.0

        for (i in 0 until pts.lastIndex) {
            val a = pts[i]
            val b = pts[i + 1]
            val abx = b.x - a.x
            val aby = b.y - a.y
            val abLenSq = abx * abx + aby * aby
            val t =
                if (abLenSq > 1e-9) {
                    (((p.x - a.x) * abx + (p.y - a.y) * aby) / abLenSq).coerceIn(0.0, 1.0)
                } else {
                    0.0
                }
            val qx = a.x + abx * t
            val qy = a.y + aby * t
            val dx = p.x - qx
            val dy = p.y - qy
            val dSq = dx * dx + dy * dy
            if (dSq < bestDistSq) {
                bestDistSq = dSq
                bestIdx = i
                bestFrac = t
            }
        }

        val param = guide.params[bestIdx] + (guide.params[bestIdx + 1] - guide.params[bestIdx]) * bestFrac
        val segDx = pts[bestIdx + 1].x - pts[bestIdx].x
        val segDy = pts[bestIdx + 1].y - pts[bestIdx].y
        val segLen = hypot(segDx, segDy)
        val tangent = if (segLen > 1e-6) PointD(segDx / segLen, segDy / segLen) else guide.tangents[bestIdx]
        return GuideProjection(dist = sqrt(bestDistSq), param = param, tangent = tangent)
    }

    private fun smoothShortLabelIslands(labels: IntArray) {
        val n = labels.size
        if (n < 4) return
        var i = 1
        while (i < n - 1) {
            val left = labels[i - 1]
            var j = i
            while (j < n - 1 && labels[j] == labels[i]) j++
            val runLen = j - i
            if (runLen <= 2 && left != -1 && j < n && labels[j] == left) {
                for (k in i until j) labels[k] = left
            }
            i = j
        }
    }

    private fun orientCalligraphyDirection(poly: List<PointD>): List<PointD> {
        if (poly.size < 2) return poly
        val dx = poly.last().x - poly.first().x
        val dy = poly.last().y - poly.first().y
        val shouldReverse =
            if (abs(dx) >= abs(dy)) {
                dx < 0.0
            } else {
                dy < 0.0
            }
        return if (shouldReverse) poly.reversed() else poly
    }
}
