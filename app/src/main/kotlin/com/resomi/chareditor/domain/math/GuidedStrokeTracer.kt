package com.resomi.chareditor.domain.math

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * AnimCJK template-guided stroke decomposition & ordering over a [SkeletonGraph] extracted from
 * the user's scanned handwriting underlay:
 * 1. Aligns AnimCJK reference medians (`0..1024`) to the ink skeleton's bounding box.
 * 2. Validates bidirectional coverage so divergent handwriting variants fall back to pure skeletonization.
 * 3. Splits skeleton edges only at sharp corners (>= 48 deg) into coherent atomic segments, matching
 *    each segment as a whole to ranked candidate guide strokes (never slicing straight bars in half).
 * 4. Reconstructs each reference stroke via quality-weighted, ink-continuous DAG DP (forbidding
 *    white-space bridges between detached strokes) with rejected-run rescue to next-best guides.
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
    private const val MIN_UNMATCHED_SEGMENT_LENGTH = 10.0
    private const val MIN_RUN_LENGTH_CANVAS = 6.0
    private const val GAP_SCORE_PENALTY = 0.25
    private const val CORNER_SPLIT_MIN_DEGREES = 48.0
    private const val CORNER_WINDOW_SAMPLES = 2
    private const val CORNER_MIN_SEPARATION_SAMPLES = 3
    private const val MIN_SEGMENT_IN_RADIUS_RATIO = 0.50
    private const val MIN_SEGMENT_MEAN_ALIGN = 0.45
    private const val BRIDGE_MIN_INK_RATIO = 0.85
    private const val BRIDGE_MIN_FORWARD_DOT = 0.20
    private const val MAX_COST_PENALTY_FACTOR = 0.85
    private const val MAX_RESCUE_ROUNDS = 2

    /**
     * Returns ordered, oriented polylines (in `512x512` canvas coordinates) when [guideMedians]
     * aligns well with [graph], or `null` when the guide diverges too far from the handwriting.
     */
    fun traceWithGuide(
        graph: SkeletonGraph,
        guideMedians: List<List<PointD>>,
        mask: BinaryInkMask? = null,
        frame: UnderlayFrame = UnderlayFrame(),
    ): List<List<PointD>>? {
        val validGuide = guideMedians.filter { it.size >= 2 }
        if (graph.edges.isEmpty() || validGuide.isEmpty()) return null

        val skelBox = computeBounds(graph.edges.map { it.points }) ?: return null
        val guideBox = computeBounds(validGuide) ?: return null
        val alignedGuide = alignMediansToBounds(validGuide, guideBox, skelBox)
        val sampledGuides = alignedGuide.map(::resampleWithTangents)

        val sampledEdges = graph.edges.map { edge -> edge to resampleWithTangents(edge.points) }
        val allSkelSamples = sampledEdges.flatMap { it.second.points }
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

        val runsByGuide = Array(sampledGuides.size) { mutableListOf<CandidateRun>() }
        val unmatchedRuns = mutableListOf<List<PointD>>()

        for ((edge, sampledEdge) in sampledEdges) {
            if (sampledEdge.points.size < 2) continue
            val atomicPieces = splitEdgeAtSharpCorners(edge, sampledEdge, graph.estimatedStrokeWidthCanvas)
            for (piece in atomicPieces) {
                val len = UnderlayAutoTracer.polylineLength(piece.points)
                if (len < 1e-3) continue
                val candidates = rankGuideCandidatesForSegment(piece, sampledGuides, matchRadius)
                if (candidates.isNotEmpty()) {
                    runsByGuide[candidates[0].guideIdx].add(
                        CandidateRun(
                            rawPoints = piece.points,
                            length = len,
                            candidates = candidates,
                            candidateIdx = 0,
                        ),
                    )
                } else if (len >= MIN_UNMATCHED_SEGMENT_LENGTH) {
                    unmatchedRuns.add(orientCalligraphyDirection(piece.points))
                }
            }
        }

        val bridgeGapMax = max(graph.estimatedStrokeWidthCanvas * 3.0, matchRadius * 1.1)
        val maxCandidateCost = matchRadius + ORIENTATION_PENALTY_CANVAS
        val sharedJunctionRadius = max(4.0, graph.estimatedStrokeWidthCanvas * 0.45)
        val minDirCheckGap = max(6.0, graph.estimatedStrokeWidthCanvas * 0.6)
        val canBridgeForGuide: (Int) -> (AssignedRun, AssignedRun) -> Boolean = { guideIdx ->
            val guide = sampledGuides[guideIdx]
            { prev, cur ->
                val pEnd = prev.points.last()
                val cStart = cur.points.first()
                val inkOk =
                    mask == null ||
                        isInkContinuousBridge(pEnd, cStart, mask, frame, graph.estimatedStrokeWidthCanvas)
                inkOk && isForwardBridgeDirection(pEnd, cStart, prev.sEnd, cur.sStart, guide, minDirCheckGap)
            }
        }

        // Rescue pass: runs rejected by a guide's ink-continuous chain (e.g. across white space)
        // are reassigned to their next-best candidate guide stroke.
        for (round in 0 until MAX_RESCUE_ROUNDS) {
            val rescued = mutableListOf<Pair<Int, CandidateRun>>()
            for (k in sampledGuides.indices) {
                val eligible = filterEligibleRuns(runsByGuide[k])
                if (eligible.size <= 1) continue
                val assigned = eligible.map { it.toAssignedRun() }
                val chosenSet =
                    selectGuideStrokeRunIndices(
                        runs = assigned,
                        bridgeGapMax = bridgeGapMax,
                        maxCandidateCost = maxCandidateCost,
                        sharedJunctionRadius = sharedJunctionRadius,
                        canBridgeRuns = canBridgeForGuide(k),
                    )
                if (chosenSet.size == eligible.size) continue
                val kept = mutableListOf<CandidateRun>()
                for (idx in eligible.indices) {
                    val item = eligible[idx]
                    if (idx in chosenSet) {
                        kept.add(item)
                    } else if (item.candidateIdx + 1 < item.candidates.size) {
                        val nextIdx = item.candidateIdx + 1
                        rescued.add(item.candidates[nextIdx].guideIdx to item.copy(candidateIdx = nextIdx))
                    } else {
                        kept.add(item)
                    }
                }
                runsByGuide[k] = kept
            }
            if (rescued.isEmpty()) break
            for ((targetGuide, item) in rescued) {
                runsByGuide[targetGuide].add(item)
            }
        }

        val result = mutableListOf<List<PointD>>()
        val rejectedAfterFinal = mutableListOf<CandidateRun>()

        for (k in sampledGuides.indices) {
            val eligible = filterEligibleRuns(runsByGuide[k])
            if (eligible.isEmpty()) continue
            val assigned = eligible.map { it.toAssignedRun() }
            val (assembled, chosenSet) =
                assembleWithChosenIndices(
                    runs = assigned,
                    bridgeGapMax = bridgeGapMax,
                    maxCandidateCost = maxCandidateCost,
                    sharedJunctionRadius = sharedJunctionRadius,
                    canBridgeRuns = canBridgeForGuide(k),
                )
            if (assembled.size >= 2) {
                result.add(assembled)
            }
            for (idx in eligible.indices) {
                if (idx !in chosenSet) {
                    rejectedAfterFinal.add(eligible[idx])
                }
            }
        }

        // Preserve any significant unmatched or rejected segment not already covered by an accepted stroke.
        val acceptedSamples = result.flatten()
        val overlapRadius = max(graph.estimatedStrokeWidthCanvas * 0.6, 10.0)
        val overlapRadiusSq = overlapRadius * overlapRadius
        val extraCandidates =
            unmatchedRuns +
                rejectedAfterFinal
                    .filter { it.length >= MIN_UNMATCHED_SEGMENT_LENGTH }
                    .map { orientCalligraphyDirection(it.rawPoints) }
        for (extra in extraCandidates) {
            val overlap =
                if (acceptedSamples.isEmpty()) {
                    0.0
                } else {
                    coverageFraction(extra, acceptedSamples, overlapRadiusSq)
                }
            if (overlap < 0.5) {
                result.add(extra)
            }
        }

        return result.takeIf { it.isNotEmpty() }
    }

    internal data class AssignedRun(
        val points: List<PointD>,
        val sStart: Double,
        val sEnd: Double,
        val length: Double,
        val cost: Double = 0.0,
    )

    private data class GuideCandidate(
        val guideIdx: Int,
        val cost: Double,
        val sStart: Double,
        val sEnd: Double,
        val reversed: Boolean,
    )

    private data class CandidateRun(
        val rawPoints: List<PointD>,
        val length: Double,
        val candidates: List<GuideCandidate>,
        val candidateIdx: Int,
    ) {
        fun toAssignedRun(): AssignedRun {
            val cand = candidates[candidateIdx]
            val oriented = if (cand.reversed) rawPoints.reversed() else rawPoints
            return AssignedRun(
                points = oriented,
                sStart = cand.sStart,
                sEnd = cand.sEnd,
                length = length,
                cost = cand.cost,
            )
        }
    }

    private fun filterEligibleRuns(runs: List<CandidateRun>): List<CandidateRun> =
        if (runs.size <= 1) runs else runs.filter { it.length >= MIN_RUN_LENGTH_CANVAS }.ifEmpty { runs }

    /**
     * Exact O(R^2) quality-weighted DAG longest-valid-chain DP over runs sorted by [AssignedRun.sStart].
     * Bridges cleanly across crossings while rejecting white-space jumps and stray overlaps.
     */
    internal fun assembleGuideStrokeRuns(
        runs: List<AssignedRun>,
        bridgeGapMax: Double,
        maxCandidateCost: Double = MAX_MATCH_RADIUS_CANVAS + ORIENTATION_PENALTY_CANVAS,
        canBridge: (PointD, PointD) -> Boolean = { _, _ -> true },
    ): List<PointD> =
        assembleWithChosenIndices(
            runs = runs,
            bridgeGapMax = bridgeGapMax,
            maxCandidateCost = maxCandidateCost,
            sharedJunctionRadius = 0.0,
            canBridgeRuns = { prev, cur -> canBridge(prev.points.last(), cur.points.first()) },
        ).first

    private fun assembleWithChosenIndices(
        runs: List<AssignedRun>,
        bridgeGapMax: Double,
        maxCandidateCost: Double,
        sharedJunctionRadius: Double,
        canBridgeRuns: (AssignedRun, AssignedRun) -> Boolean,
    ): Pair<List<PointD>, Set<Int>> {
        if (runs.isEmpty()) return emptyList<PointD>() to emptySet()
        if (runs.size == 1) return runs[0].points to setOf(0)
        val chosen = selectGuideStrokeRunIndices(runs, bridgeGapMax, maxCandidateCost, sharedJunctionRadius, canBridgeRuns)
        val ordered =
            chosen
                .map { runs[it] }
                .sortedWith(compareBy<AssignedRun> { it.sStart }.thenBy { it.sEnd })
        return stitchOrderedRuns(ordered) to chosen
    }

    private fun selectGuideStrokeRunIndices(
        runs: List<AssignedRun>,
        bridgeGapMax: Double,
        maxCandidateCost: Double,
        sharedJunctionRadius: Double,
        canBridgeRuns: (AssignedRun, AssignedRun) -> Boolean,
    ): Set<Int> {
        if (runs.isEmpty()) return emptySet()
        if (runs.size == 1) return setOf(0)

        val indexed = runs.indices.sortedWith(compareBy<Int> { runs[it].sStart }.thenBy { runs[it].sEnd })
        val count = indexed.size
        val safeMaxCost = max(1.0, maxCandidateCost)
        val runScore =
            DoubleArray(count) { idx ->
                val r = runs[indexed[idx]]
                val penalty = (r.cost / safeMaxCost).coerceIn(0.0, MAX_COST_PENALTY_FACTOR)
                r.length * (1.0 - penalty)
            }
        val bestScore = runScore.copyOf()
        val prevIdx = IntArray(count) { -1 }
        val maxGap = bridgeGapMax * 1.5

        for (j in 0 until count) {
            val cur = runs[indexed[j]]
            for (i in 0 until j) {
                val prev = runs[indexed[i]]
                if (cur.sEnd <= prev.sEnd + 0.01) continue
                val isSharedAcuteCorner =
                    sharedJunctionRadius > 0.0 && isSharedAcuteCornerPair(prev, cur, sharedJunctionRadius)
                if (!isSharedAcuteCorner && cur.sStart < prev.sEnd - 0.15) continue
                val pEnd = prev.points.last()
                val cStart = cur.points.first()
                val rawGap = hypot(cStart.x - pEnd.x, cStart.y - pEnd.y)
                if (rawGap > maxGap) continue
                if (!canBridgeRuns(prev, cur)) continue
                val gapPenalty = if (isSharedAcuteCorner) 0.0 else rawGap * GAP_SCORE_PENALTY
                val candidateScore = bestScore[i] + runScore[j] - gapPenalty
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

        val chosen = LinkedHashSet<Int>()
        var cursor = bestEnd
        while (cursor != -1) {
            chosen.add(indexed[cursor])
            cursor = prevIdx[cursor]
        }
        return chosen
    }

    private fun isSharedAcuteCornerPair(
        prev: AssignedRun,
        cur: AssignedRun,
        sharedJunctionRadius: Double,
    ): Boolean {
        val sharesStart =
            hypot(
                prev.points.first().x - cur.points.first().x,
                prev.points.first().y - cur.points.first().y,
            ) <= sharedJunctionRadius
        if (sharesStart) return true
        return hypot(
            prev.points.last().x - cur.points.last().x,
            prev.points.last().y - cur.points.last().y,
        ) <= sharedJunctionRadius
    }

    private fun isForwardBridgeDirection(
        pEnd: PointD,
        cStart: PointD,
        prevSEnd: Double,
        curSStart: Double,
        guide: SampledPolyline,
        minCheckGap: Double,
    ): Boolean {
        val dx = cStart.x - pEnd.x
        val dy = cStart.y - pEnd.y
        val dist = hypot(dx, dy)
        if (!dist.isFinite()) return false
        if (dist <= minCheckGap) return true
        val ux = dx / dist
        val uy = dy / dist
        val tPrev = guideSegmentTangentAtParam(guide, prevSEnd, favorOutgoing = false)
        val tMid = guideSegmentTangentAtParam(guide, (prevSEnd + curSStart) * 0.5, favorOutgoing = true)
        val tCur = guideSegmentTangentAtParam(guide, curSStart, favorOutgoing = true)
        val dotPrev = ux * tPrev.x + uy * tPrev.y
        val dotMid = ux * tMid.x + uy * tMid.y
        val dotCur = ux * tCur.x + uy * tCur.y
        return max(dotPrev, max(dotMid, dotCur)) >= BRIDGE_MIN_FORWARD_DOT
    }

    private fun guideSegmentTangentAtParam(
        guide: SampledPolyline,
        param: Double,
        favorOutgoing: Boolean,
    ): PointD {
        val pts = guide.points
        val params = guide.params
        if (pts.size < 2 || params.size < 2) return PointD(1.0, 0.0)
        val clamped = param.coerceIn(0.0, 1.0)
        var segIdx = 0
        for (i in 0 until pts.lastIndex) {
            val lo = params[i]
            val hi = params[i + 1]
            if (clamped >= lo && clamped <= hi) {
                segIdx = i
                if (!favorOutgoing) break
            } else if (clamped > hi) {
                segIdx = i
            }
        }
        val dx = pts[segIdx + 1].x - pts[segIdx].x
        val dy = pts[segIdx + 1].y - pts[segIdx].y
        val len = hypot(dx, dy)
        return if (len > 1e-6) PointD(dx / len, dy / len) else guide.tangents[segIdx]
    }

    private fun stitchOrderedRuns(ordered: List<AssignedRun>): List<PointD> {
        val assembled = mutableListOf<PointD>()
        for (run in ordered) {
            val pts = run.points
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

    internal fun isInkContinuousBridge(
        a: PointD,
        b: PointD,
        mask: BinaryInkMask,
        frame: UnderlayFrame,
        strokeWidthCanvas: Double,
    ): Boolean {
        val dist = hypot(b.x - a.x, b.y - a.y)
        if (!dist.isFinite()) return false
        if (dist <= max(4.0, strokeWidthCanvas * 0.45)) return true
        val fitScale = frame.fitScaleFor(mask.width, mask.height)
        if (!fitScale.isFinite() || fitScale <= 0.0) return false

        val steps = max(4, (dist / max(0.75, fitScale * 0.5)).toInt())
        var inkHits = 0
        var curWhiteRun = 0
        var maxWhiteRun = 0
        for (s in 1 until steps) {
            val t = s.toDouble() / steps
            val cx = a.x + (b.x - a.x) * t
            val cy = a.y + (b.y - a.y) * t
            val mp = frame.canvasToMask(cx, cy, mask.width, mask.height)
            if (mp.x.isFinite() && mp.y.isFinite() && isInkAt(mask, mp.x.roundToInt(), mp.y.roundToInt())) {
                inkHits++
                curWhiteRun = 0
            } else {
                curWhiteRun++
                if (curWhiteRun > maxWhiteRun) maxWhiteRun = curWhiteRun
            }
        }
        val interiorCount = steps - 1
        val stepLenCanvas = dist / steps
        val maxAllowedGapCanvas = max(4.0, fitScale * 1.6)
        if (maxWhiteRun * stepLenCanvas > maxAllowedGapCanvas) return false
        // Allow up to 1 isolated miss on very short chords without failing ratio.
        val minRequiredHits =
            if (interiorCount <= 6) {
                interiorCount - 1
            } else {
                (interiorCount * BRIDGE_MIN_INK_RATIO).toInt()
            }
        return inkHits >= minRequiredHits
    }

    private fun isInkAt(
        mask: BinaryInkMask,
        mx: Int,
        my: Int,
    ): Boolean {
        if (mx !in 0 until mask.width || my !in 0 until mask.height) return false
        return mask.ink[my * mask.width + mx]
    }

    /**
     * Splits a resampled skeleton edge only at sharp turning-angle corners (>= [CORNER_SPLIT_MIN_DEGREES]).
     * Uses a stroke-width-scaled chord window so Zhang-Suen corner chamfers still register full bends.
     */
    private fun splitEdgeAtSharpCorners(
        edge: SkeletonEdge,
        sampled: SampledPolyline,
        strokeWidthCanvas: Double,
    ): List<SampledPolyline> {
        val pts = sampled.points
        val n = pts.size
        val window = (strokeWidthCanvas / RESAMPLE_STEP_CANVAS).roundToInt().coerceIn(CORNER_WINDOW_SAMPLES, 5)
        val minSep = max(CORNER_MIN_SEPARATION_SAMPLES, window)
        if (edge.isClosedLoop) {
            val ringLen =
                if (n >= 2 && hypot(pts.first().x - pts.last().x, pts.first().y - pts.last().y) < 1e-3) n - 1 else n
            if (ringLen < window * 2 + 2) return listOf(sampled)
            val angles = DoubleArray(ringLen)
            for (i in 0 until ringLen) {
                val prev = pts[(i - window + ringLen) % ringLen]
                val curr = pts[i]
                val next = pts[(i + window) % ringLen]
                angles[i] = turningAngleDegrees(prev, curr, next)
            }
            val corners = selectLocalMaxCorners(angles, CORNER_SPLIT_MIN_DEGREES, minSep, window, cyclic = true)
            if (corners.size < 2) return listOf(sampled)
            val pieces = mutableListOf<SampledPolyline>()
            for (cIdx in corners.indices) {
                val start = corners[cIdx]
                val end = corners[(cIdx + 1) % corners.size]
                val sub = mutableListOf<PointD>()
                var k = start
                while (true) {
                    sub.add(pts[k])
                    if (k == end) break
                    k = (k + 1) % ringLen
                }
                if (sub.size >= 2) {
                    pieces.add(attachTangentsAndParams(sub))
                }
            }
            return pieces.ifEmpty { listOf(sampled) }
        }

        if (n < window * 2 + 1) return listOf(sampled)
        val angles = DoubleArray(n)
        for (i in window until n - window) {
            angles[i] = turningAngleDegrees(pts[i - window], pts[i], pts[i + window])
        }
        val corners = selectLocalMaxCorners(angles, CORNER_SPLIT_MIN_DEGREES, minSep, window, cyclic = false)
        if (corners.isEmpty()) return listOf(sampled)

        val pieces = mutableListOf<SampledPolyline>()
        var start = 0
        for (c in corners) {
            val sub = pts.subList(start, c + 1)
            if (sub.size >= 2) pieces.add(attachTangentsAndParams(sub))
            start = c
        }
        val tail = pts.subList(start, n)
        if (tail.size >= 2) pieces.add(attachTangentsAndParams(tail))
        return pieces
    }

    private fun turningAngleDegrees(
        prev: PointD,
        curr: PointD,
        next: PointD,
    ): Double {
        val v1x = curr.x - prev.x
        val v1y = curr.y - prev.y
        val v2x = next.x - curr.x
        val v2y = next.y - curr.y
        val l1 = hypot(v1x, v1y)
        val l2 = hypot(v2x, v2y)
        if (l1 < 1e-6 || l2 < 1e-6) return 0.0
        val cosTheta = ((v1x * v2x + v1y * v2y) / (l1 * l2)).coerceIn(-1.0, 1.0)
        return Math.toDegrees(acos(cosTheta))
    }

    private fun selectLocalMaxCorners(
        angles: DoubleArray,
        minDegrees: Double,
        minSep: Int,
        window: Int,
        cyclic: Boolean,
    ): List<Int> {
        val n = angles.size
        val start = if (cyclic) 0 else window
        val end = if (cyclic) n else n - window
        val candidates = mutableListOf<Int>()
        for (i in start until end) {
            val a = angles[i]
            if (a < minDegrees) continue
            val prev = angles[if (cyclic) (i - 1 + n) % n else i - 1]
            val next = angles[if (cyclic) (i + 1) % n else i + 1]
            if (a >= prev && a >= next && (a > prev || a > next)) {
                candidates.add(i)
            }
        }
        candidates.sortByDescending { angles[it] }
        val chosen = mutableListOf<Int>()
        for (c in candidates) {
            val farEnough =
                chosen.all { prev ->
                    val d = abs(prev - c)
                    (if (cyclic) min(d, n - d) else d) >= minSep
                }
            if (farEnough) chosen.add(c)
        }
        chosen.sort()
        return chosen
    }

    private fun rankGuideCandidatesForSegment(
        segment: SampledPolyline,
        sampledGuides: List<SampledPolyline>,
        matchRadius: Double,
    ): List<GuideCandidate> {
        val pts = segment.points
        val tangents = segment.tangents
        val candidates = mutableListOf<GuideCandidate>()

        for (k in sampledGuides.indices) {
            val guide = sampledGuides[k]
            val fwd = evaluateSegmentOrientation(k, pts, tangents, guide, matchRadius, dirSign = 1.0)
            val rev = evaluateSegmentOrientation(k, pts, tangents, guide, matchRadius, dirSign = -1.0)
            when {
                fwd != null && rev != null -> {
                    val fwdMid = (fwd.sStart + fwd.sEnd) * 0.5
                    val revMid = (rev.sStart + rev.sEnd) * 0.5
                    if (abs(fwdMid - revMid) >= 0.15) {
                        // Distinct arms of a folded stroke (e.g. ㄥ in 糸/幺): keep both for rescue.
                        candidates.add(fwd)
                        candidates.add(rev)
                    } else {
                        candidates.add(if (fwd.cost <= rev.cost) fwd else rev)
                    }
                }
                fwd != null -> candidates.add(fwd)
                rev != null -> candidates.add(rev)
            }
        }
        candidates.sortBy { it.cost }
        return candidates
    }

    private fun evaluateSegmentOrientation(
        guideIdx: Int,
        pts: List<PointD>,
        tangents: List<PointD>,
        guide: SampledPolyline,
        matchRadius: Double,
        dirSign: Double,
    ): GuideCandidate? {
        val n = pts.size
        var sumCost = 0.0
        var sumDist = 0.0
        var sumAlign = 0.0
        var inRadius = 0
        var minParam = Double.POSITIVE_INFINITY
        var maxParam = Double.NEGATIVE_INFINITY

        for (i in 0 until n) {
            val tx = tangents[i].x * dirSign
            val ty = tangents[i].y * dirSign
            val proj = projectOntoGuideSigned(pts[i], tx, ty, guide)
            if (proj.param < minParam) minParam = proj.param
            if (proj.param > maxParam) maxParam = proj.param
            if (proj.dist <= matchRadius) inRadius++
            val signedDot = tx * proj.tangent.x + ty * proj.tangent.y
            sumAlign += signedDot
            sumDist += proj.dist
            sumCost += proj.cost
        }

        val inRatio = inRadius.toDouble() / n
        val meanDist = sumDist / n
        val meanAlign = sumAlign / n
        if (inRatio < MIN_SEGMENT_IN_RADIUS_RATIO ||
            meanDist > matchRadius * 1.05 ||
            meanAlign < MIN_SEGMENT_MEAN_ALIGN
        ) {
            return null
        }
        return GuideCandidate(
            guideIdx = guideIdx,
            cost = sumCost / n,
            sStart = minParam,
            sEnd = maxParam,
            reversed = dirSign < 0.0,
        )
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
        val cost: Double,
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

        var segIdx = 0
        var segStartDist = 0.0
        var segLen = hypot(poly[1].x - poly[0].x, poly[1].y - poly[0].y)

        for (i in 0..steps) {
            val targetDist = (i.toDouble() / steps) * totalLen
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
        return attachTangentsAndParams(pts)
    }

    private fun attachTangentsAndParams(pts: List<PointD>): SampledPolyline {
        val n = pts.size
        val tangents = ArrayList<PointD>(n)
        val params = DoubleArray(n)
        val totalLen = max(1e-6, UnderlayAutoTracer.polylineLength(pts))
        var acc = 0.0
        for (i in 0 until n) {
            if (i > 0) acc += hypot(pts[i].x - pts[i - 1].x, pts[i].y - pts[i - 1].y)
            params[i] = acc / totalLen
            val prev = pts[max(0, i - 2)]
            val next = pts[min(n - 1, i + 2)]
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

    private fun projectOntoGuideSigned(
        p: PointD,
        tx: Double,
        ty: Double,
        guide: SampledPolyline,
    ): GuideProjection {
        val pts = guide.points
        var bestCost = Double.POSITIVE_INFINITY
        var bestDist = Double.POSITIVE_INFINITY
        var bestIdx = 0
        var bestFrac = 0.0
        var bestTangent = guide.tangents.firstOrNull() ?: PointD(1.0, 0.0)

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
            val dist = sqrt(dx * dx + dy * dy)
            val segLen = sqrt(abLenSq)
            val segTan = if (segLen > 1e-6) PointD(abx / segLen, aby / segLen) else guide.tangents[i]
            val signedDot = tx * segTan.x + ty * segTan.y
            // Penalize anti-parallel arms strongly so acute zig-zag strokes (e.g. 糸/幺) never project onto the opposite arm.
            val cost = dist + (1.0 - signedDot) * ORIENTATION_PENALTY_CANVAS
            if (cost < bestCost) {
                bestCost = cost
                bestDist = dist
                bestIdx = i
                bestFrac = t
                bestTangent = segTan
            }
        }

        val param = guide.params[bestIdx] + (guide.params[bestIdx + 1] - guide.params[bestIdx]) * bestFrac
        return GuideProjection(dist = bestDist, cost = bestCost, param = param, tangent = bestTangent)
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
