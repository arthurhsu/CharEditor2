package com.resomi.chareditor.domain.math

import com.resomi.chareditor.domain.model.CanvasSpec
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Direct AnimCJK template-fitting tracer over a [SkeletonGraph] and cleaned [BinaryInkMask]:
 * 1. Aligns AnimCJK reference medians (`0..1024`) to the ink skeleton's bounding box and verifies
 *    bidirectional coverage (falling back to heuristic skeletonization on divergent glyphs).
 * 2. Warps all guide medians coherently onto the user's scanned handwriting via a coarse-to-fine
 *    separable Gaussian displacement grid (preserving relative radical & bar structure in O(N)).
 * 3. Snaps each stroke locally onto its matching ink centerline (preserving sharp corners and
 *    preventing short-stroke collapse) and trims off-ink endpoint overhangs across white gaps.
 */
object GuidedStrokeTracer {
    private const val GUIDE_SAMPLE_STEP_CANVAS = 8.0
    private const val SKEL_SAMPLE_STEP_CANVAS = 4.0
    private const val MAX_SEGMENT_SUBDIVISIONS = 256
    private const val MIN_COVERAGE_RATIO = 0.50
    private const val MATCH_RADIUS_DIAG_RATIO = 0.14
    private const val MIN_MATCH_RADIUS_CANVAS = 24.0
    private const val MAX_MATCH_RADIUS_CANVAS = 68.0
    private const val MIN_ASPECT_RATIO_SCALE = 0.55
    private const val MAX_ASPECT_RATIO_SCALE = 1.80
    private const val DEFAULT_STROKE_WIDTH_CANVAS = 16.0
    private const val SHARP_CORNER_MAX_DOT = 0.80 // ~37 deg turn marks a true AnimCJK corner
    private const val MIN_DRIFT_ALIGN = 0.45
    private const val MIN_LOCAL_SNAP_ALIGN = 0.55
    private const val MIN_CORNER_SNAP_ALIGN = 0.78
    private const val LOCAL_SNAP_ORIENT_WEIGHT = 28.0
    private const val LOCAL_SNAP_STEP_FACTOR = 0.75
    private const val LOCAL_SNAP_PASSES = 2
    private const val MIN_PRESERVED_LENGTH_RATIO = 0.55
    private const val MIN_PRESERVED_STROKE_LENGTH = 10.0
    private const val MAX_ENDPOINT_TRIM_FRACTION = 0.28
    private const val MAX_RAY_MARCH_STEPS = 512
    private const val GRID_DIM = 16
    private const val GRID_CELL_SIZE = CanvasSpec.GRID_SIZE.toDouble() / GRID_DIM

    private data class DriftStage(
        val sigma: Double,
        val radiusScale: Double,
        val minRadius: Double,
        val orientWeight: Double,
        val lambda: Double,
    )

    private val DRIFT_STAGES =
        listOf(
            DriftStage(sigma = 110.0, radiusScale = 1.35, minRadius = 64.0, orientWeight = 32.0, lambda = 0.15),
            DriftStage(sigma = 60.0, radiusScale = 1.00, minRadius = 46.0, orientWeight = 28.0, lambda = 0.12),
            DriftStage(sigma = 32.0, radiusScale = 0.75, minRadius = 32.0, orientWeight = 26.0, lambda = 0.10),
        )

    private data class OrientedPoint(
        val x: Double,
        val y: Double,
        val tx: Double,
        val ty: Double,
    )

    private data class MutableGuideSample(
        var x: Double,
        var y: Double,
        val isCorner: Boolean,
        var inTx: Double = 1.0,
        var inTy: Double = 0.0,
        var outTx: Double = 1.0,
        var outTy: Double = 0.0,
    )

    private data class PointMatch(
        val target: OrientedPoint,
        val cost: Double,
    )

    private class SpatialPointGrid(
        points: List<OrientedPoint>,
    ) {
        private val buckets = Array(GRID_DIM * GRID_DIM) { ArrayList<OrientedPoint>() }

        init {
            for (p in points) {
                buckets[cellIndex(p.x, p.y)].add(p)
            }
        }

        fun cellCoord(v: Double): Int = floor(v / GRID_CELL_SIZE).toInt().coerceIn(0, GRID_DIM - 1)

        private fun cellIndex(
            x: Double,
            y: Double,
        ): Int = cellCoord(y) * GRID_DIM + cellCoord(x)

        inline fun forEachNearby(
            x: Double,
            y: Double,
            radius: Double,
            action: (OrientedPoint) -> Unit,
        ) {
            val minCx = cellCoord(x - radius)
            val maxCx = cellCoord(x + radius)
            val minCy = cellCoord(y - radius)
            val maxCy = cellCoord(y + radius)
            for (cy in minCy..maxCy) {
                val row = cy * GRID_DIM
                for (cx in minCx..maxCx) {
                    val bucket = buckets[row + cx]
                    for (i in bucket.indices) {
                        action(bucket[i])
                    }
                }
            }
        }
    }

    /**
     * Returns ordered, oriented polylines (in `512x512` canvas coordinates) by coherently fitting
     * [guideMedians] directly onto the ink centerline, or `null` when the guide diverges too far.
     */
    fun traceWithGuide(
        graph: SkeletonGraph,
        guideMedians: List<List<PointD>>,
        mask: BinaryInkMask? = null,
        frame: UnderlayFrame = UnderlayFrame(),
    ): List<List<PointD>>? {
        val cleanEdges = graph.edges.mapNotNull { sanitizePolyline(it.points) }
        val validGuide = guideMedians.mapNotNull(::sanitizePolyline)
        if (cleanEdges.isEmpty() || validGuide.isEmpty()) return null

        val skelBox = computeBounds(cleanEdges) ?: return null
        val guideBox = computeBounds(validGuide) ?: return null
        val alignedGuide = alignMediansToBounds(validGuide, guideBox, skelBox)

        val skelPoints = extractOrientedCenterline(cleanEdges)
        if (skelPoints.isEmpty()) return null
        val skelGrid = SpatialPointGrid(skelPoints)

        val guideStrokes = alignedGuide.map(::resampleGuideStrokePreservingCorners)
        val flatSamples = guideStrokes.flatten()
        if (flatSamples.isEmpty()) return null

        val safeStrokeWidth =
            if (graph.estimatedStrokeWidthCanvas.isFinite() && graph.estimatedStrokeWidthCanvas > 0.0) {
                graph.estimatedStrokeWidthCanvas
            } else {
                DEFAULT_STROKE_WIDTH_CANVAS
            }

        val glyphDiag = max(64.0, hypot(skelBox.width, skelBox.height))
        val matchRadius = (glyphDiag * MATCH_RADIUS_DIAG_RATIO).coerceIn(MIN_MATCH_RADIUS_CANVAS, MAX_MATCH_RADIUS_CANVAS)

        val guideCoverage = guideCoverageFraction(flatSamples, skelGrid, matchRadius)
        val skelCoverage = skelCoverageFraction(skelPoints, flatSamples, matchRadius)
        if (guideCoverage < MIN_COVERAGE_RATIO || skelCoverage < MIN_COVERAGE_RATIO) {
            return null
        }

        // Stage 1: Coarse-to-fine coherent displacement grid aligning radicals & slants together.
        for (stage in DRIFT_STAGES) {
            for (stroke in guideStrokes) refreshTangents(stroke)
            applyCoherentDriftStep(
                samples = flatSamples,
                skelGrid = skelGrid,
                searchRadius = max(stage.minRadius, matchRadius * stage.radiusScale),
                sigma = stage.sigma,
                orientWeight = stage.orientWeight,
                lambda = stage.lambda,
            )
        }

        // Stage 2: Per-stroke regularized local snapping onto the nearest matching ink centerline.
        val localRadius = max(24.0, safeStrokeWidth * 1.45)
        repeat(LOCAL_SNAP_PASSES) {
            for (stroke in guideStrokes) {
                refreshTangents(stroke)
                snapStrokeLocally(stroke, skelGrid, localRadius)
            }
        }

        // Stage 3: Trim endpoints across white-space gaps so detached strokes match actual ink tips.
        val result =
            guideStrokes.mapNotNull { stroke ->
                val pts = stroke.map { PointD(it.x, it.y) }
                val fitted =
                    if (mask != null) {
                        trimOffInkEndpoints(pts, mask, frame, safeStrokeWidth)
                    } else {
                        pts
                    }
                fitted.takeIf { it.size >= 2 }
            }

        return result.takeIf { it.isNotEmpty() }
    }

    private fun sanitizePolyline(raw: List<PointD>): List<PointD>? {
        if (raw.size < 2) return null
        val out = ArrayList<PointD>(raw.size)
        for (p in raw) {
            if (!p.x.isFinite() || !p.y.isFinite()) continue
            val prev = out.lastOrNull()
            if (prev == null || hypot(p.x - prev.x, p.y - prev.y) >= 1e-3) {
                out.add(p)
            }
        }
        return out.takeIf { it.size >= 2 }
    }

    private fun extractOrientedCenterline(edges: List<List<PointD>>): List<OrientedPoint> {
        val out = ArrayList<OrientedPoint>(512)
        for (edgePts in edges) {
            val resampled = resamplePolylineUniform(edgePts, SKEL_SAMPLE_STEP_CANVAS)
            val n = resampled.size
            if (n < 2) continue
            for (i in 0 until n) {
                val prev = resampled[max(0, i - 1)]
                val next = resampled[min(n - 1, i + 1)]
                val dx = next.x - prev.x
                val dy = next.y - prev.y
                val len = hypot(dx, dy)
                if (!len.isFinite() || len < 1e-6) continue
                out.add(OrientedPoint(resampled[i].x, resampled[i].y, dx / len, dy / len))
            }
        }
        return out
    }

    private fun resampleGuideStrokePreservingCorners(poly: List<PointD>): MutableList<MutableGuideSample> {
        val sharpVertex = BooleanArray(poly.size)
        for (i in 1 until poly.lastIndex) {
            val inDx = poly[i].x - poly[i - 1].x
            val inDy = poly[i].y - poly[i - 1].y
            val outDx = poly[i + 1].x - poly[i].x
            val outDy = poly[i + 1].y - poly[i].y
            val inLen = hypot(inDx, inDy)
            val outLen = hypot(outDx, outDy)
            if (inLen.isFinite() && outLen.isFinite() && inLen > 1e-6 && outLen > 1e-6) {
                val dot = (inDx * outDx + inDy * outDy) / (inLen * outLen)
                if (dot < SHARP_CORNER_MAX_DOT) {
                    sharpVertex[i] = true
                }
            }
        }

        val out = ArrayList<MutableGuideSample>()
        for (segIdx in 0 until poly.lastIndex) {
            val a = poly[segIdx]
            val b = poly[segIdx + 1]
            val segLen = hypot(b.x - a.x, b.y - a.y)
            val steps =
                if (segLen.isFinite() && segLen > 0.0) {
                    (segLen / GUIDE_SAMPLE_STEP_CANVAS).roundToInt().coerceIn(1, MAX_SEGMENT_SUBDIVISIONS)
                } else {
                    1
                }
            val startStep = if (segIdx == 0) 0 else 1
            for (s in startStep..steps) {
                val t = s.toDouble() / steps
                out.add(
                    MutableGuideSample(
                        x = a.x + (b.x - a.x) * t,
                        y = a.y + (b.y - a.y) * t,
                        isCorner = s == steps && sharpVertex[segIdx + 1],
                    ),
                )
            }
        }
        return out
    }

    private fun refreshTangents(stroke: List<MutableGuideSample>) {
        val n = stroke.size
        if (n < 2) return
        for (i in 0 until n) {
            val cur = stroke[i]
            val prev = stroke[max(0, i - 1)]
            val next = stroke[min(n - 1, i + 1)]
            val inDx = cur.x - prev.x
            val inDy = cur.y - prev.y
            val inLen = hypot(inDx, inDy)
            val outDx = next.x - cur.x
            val outDy = next.y - cur.y
            val outLen = hypot(outDx, outDy)

            if (cur.isCorner && inLen.isFinite() && outLen.isFinite() && inLen > 1e-6 && outLen > 1e-6) {
                cur.inTx = inDx / inLen
                cur.inTy = inDy / inLen
                cur.outTx = outDx / outLen
                cur.outTy = outDy / outLen
            } else {
                val dx = next.x - prev.x
                val dy = next.y - prev.y
                val len = hypot(dx, dy)
                val tx = if (len.isFinite() && len > 1e-6) dx / len else 1.0
                val ty = if (len.isFinite() && len > 1e-6) dy / len else 0.0
                cur.inTx = tx
                cur.inTy = ty
                cur.outTx = tx
                cur.outTy = ty
            }
        }
    }

    private fun sampleAlignment(
        sample: MutableGuideSample,
        q: OrientedPoint,
    ): Double {
        val dIn = abs(sample.inTx * q.tx + sample.inTy * q.ty)
        if (!sample.isCorner) return dIn
        val dOut = abs(sample.outTx * q.tx + sample.outTy * q.ty)
        // Require a corner target to align well with at least one arm without accepting 45-deg noise.
        return max(dIn, dOut)
    }

    private fun findBestAlignedPoint(
        sample: MutableGuideSample,
        skelGrid: SpatialPointGrid,
        radius: Double,
        minAlign: Double,
        orientWeight: Double,
    ): PointMatch? {
        val radiusSq = radius * radius
        var bestCost = Double.POSITIVE_INFINITY
        var bestQ: OrientedPoint? = null
        skelGrid.forEachNearby(sample.x, sample.y, radius) { q ->
            val dx = q.x - sample.x
            val dy = q.y - sample.y
            val dSq = dx * dx + dy * dy
            if (dSq <= radiusSq) {
                val align = sampleAlignment(sample, q)
                if (align >= minAlign) {
                    val cost = sqrt(dSq) + (1.0 - align) * orientWeight
                    if (cost < bestCost) {
                        bestCost = cost
                        bestQ = q
                    }
                }
            }
        }
        return bestQ?.let { PointMatch(it, bestCost) }
    }

    /**
     * Evaluates a smooth coherent displacement field in O(N + GRID_DIM^2 * K) by splatting
     * matched displacements onto a 16x16 control grid, applying separable 1D Gaussian blur, and
     * bilinearly interpolating back to every guide sample.
     */
    private fun applyCoherentDriftStep(
        samples: List<MutableGuideSample>,
        skelGrid: SpatialPointGrid,
        searchRadius: Double,
        sigma: Double,
        orientWeight: Double,
        lambda: Double,
    ) {
        val cellCount = GRID_DIM * GRID_DIM
        val cellDx = DoubleArray(cellCount)
        val cellDy = DoubleArray(cellCount)
        val cellW = DoubleArray(cellCount)
        val cellHits = IntArray(cellCount)
        val costDenom = 2.0 * (searchRadius * 0.65) * (searchRadius * 0.65)

        for (s in samples) {
            if (s.isCorner) continue
            val match = findBestAlignedPoint(s, skelGrid, searchRadius, MIN_DRIFT_ALIGN, orientWeight) ?: continue
            val w = exp(-(match.cost * match.cost) / costDenom)
            val idx = skelGrid.cellCoord(s.y) * GRID_DIM + skelGrid.cellCoord(s.x)
            cellDx[idx] += w * (match.target.x - s.x)
            cellDy[idx] += w * (match.target.y - s.y)
            cellW[idx] += w
            cellHits[idx]++
        }

        // Normalize per-cell so dense radicals do not overpower sparse adjacent radicals.
        for (i in 0 until cellCount) {
            val hits = cellHits[i]
            if (hits > 1) {
                cellDx[i] /= hits
                cellDy[i] /= hits
                cellW[i] /= hits
            }
        }

        val sigmaCells = max(0.5, sigma / GRID_CELL_SIZE)
        val blurDx = separableGaussianBlur(cellDx, sigmaCells)
        val blurDy = separableGaussianBlur(cellDy, sigmaCells)
        val blurW = separableGaussianBlur(cellW, sigmaCells)

        val fieldDx = DoubleArray(cellCount)
        val fieldDy = DoubleArray(cellCount)
        for (i in 0 until cellCount) {
            if (blurW[i] > 1e-6) {
                val denom = blurW[i] + lambda
                fieldDx[i] = blurDx[i] / denom
                fieldDy[i] = blurDy[i] / denom
            }
        }

        for (s in samples) {
            val gx = (s.x / GRID_CELL_SIZE - 0.5).coerceIn(0.0, (GRID_DIM - 1).toDouble())
            val gy = (s.y / GRID_CELL_SIZE - 0.5).coerceIn(0.0, (GRID_DIM - 1).toDouble())
            val x0 = floor(gx).toInt().coerceIn(0, GRID_DIM - 2)
            val y0 = floor(gy).toInt().coerceIn(0, GRID_DIM - 2)
            val fx = (gx - x0).coerceIn(0.0, 1.0)
            val fy = (gy - y0).coerceIn(0.0, 1.0)

            val i00 = y0 * GRID_DIM + x0
            val i10 = i00 + 1
            val i01 = i00 + GRID_DIM
            val i11 = i01 + 1

            val w00 = (1.0 - fx) * (1.0 - fy)
            val w10 = fx * (1.0 - fy)
            val w01 = (1.0 - fx) * fy
            val w11 = fx * fy

            s.x += w00 * fieldDx[i00] + w10 * fieldDx[i10] + w01 * fieldDx[i01] + w11 * fieldDx[i11]
            s.y += w00 * fieldDy[i00] + w10 * fieldDy[i10] + w01 * fieldDy[i01] + w11 * fieldDy[i11]
        }
    }

    private fun separableGaussianBlur(
        src: DoubleArray,
        sigmaCells: Double,
    ): DoubleArray {
        val halfKernel = min(GRID_DIM - 1, max(1, (sigmaCells * 2.5).roundToInt()))
        val kernel = DoubleArray(halfKernel * 2 + 1)
        val twoSigmaSq = 2.0 * sigmaCells * sigmaCells
        for (k in -halfKernel..halfKernel) {
            kernel[k + halfKernel] = exp(-(k * k) / twoSigmaSq)
        }

        val tmp = DoubleArray(GRID_DIM * GRID_DIM)
        for (y in 0 until GRID_DIM) {
            val row = y * GRID_DIM
            for (x in 0 until GRID_DIM) {
                var sum = 0.0
                for (k in -halfKernel..halfKernel) {
                    val nx = x + k
                    if (nx in 0 until GRID_DIM) {
                        sum += src[row + nx] * kernel[k + halfKernel]
                    }
                }
                tmp[row + x] = sum
            }
        }

        val dst = DoubleArray(GRID_DIM * GRID_DIM)
        for (y in 0 until GRID_DIM) {
            val row = y * GRID_DIM
            for (x in 0 until GRID_DIM) {
                var sum = 0.0
                for (k in -halfKernel..halfKernel) {
                    val ny = y + k
                    if (ny in 0 until GRID_DIM) {
                        sum += tmp[ny * GRID_DIM + x] * kernel[k + halfKernel]
                    }
                }
                dst[row + x] = sum
            }
        }
        return dst
    }

    private fun snapStrokeLocally(
        stroke: List<MutableGuideSample>,
        skelGrid: SpatialPointGrid,
        radius: Double,
    ) {
        val n = stroke.size
        if (n < 2) return
        val dx = DoubleArray(n)
        val dy = DoubleArray(n)
        val matched = BooleanArray(n)

        for (i in 0 until n) {
            val s = stroke[i]
            val minAlign = if (s.isCorner) MIN_CORNER_SNAP_ALIGN else MIN_LOCAL_SNAP_ALIGN
            val match = findBestAlignedPoint(s, skelGrid, radius, minAlign, LOCAL_SNAP_ORIENT_WEIGHT)
            if (match != null) {
                dx[i] = match.target.x - s.x
                dy[i] = match.target.y - s.y
                matched[i] = true
            }
        }

        // Interpolate unmatched runs (e.g. crossings or sharp corners) from adjacent matched samples
        // so unmatched points never pinch the stroke back off the ink.
        var anyMatched = false
        for (i in 0 until n) {
            if (matched[i]) {
                anyMatched = true
                continue
            }
            var left = i - 1
            while (left >= 0 && !matched[left]) left--
            var right = i + 1
            while (right < n && !matched[right]) right++
            when {
                left >= 0 && right < n -> {
                    val t = (i - left).toDouble() / (right - left)
                    dx[i] = dx[left] + (dx[right] - dx[left]) * t
                    dy[i] = dy[left] + (dy[right] - dy[left]) * t
                }
                left >= 0 -> {
                    dx[i] = dx[left]
                    dy[i] = dy[left]
                }
                right < n -> {
                    dx[i] = dx[right]
                    dy[i] = dy[right]
                }
            }
        }
        if (!anyMatched) return

        // Smooth displacements along stroke arc length while preserving sharp corners.
        repeat(2) {
            val nextDx = dx.copyOf()
            val nextDy = dy.copyOf()
            for (i in 1 until n - 1) {
                if (stroke[i].isCorner && matched[i]) continue
                nextDx[i] = 0.25 * dx[i - 1] + 0.5 * dx[i] + 0.25 * dx[i + 1]
                nextDy[i] = 0.25 * dy[i - 1] + 0.5 * dy[i] + 0.25 * dy[i + 1]
            }
            nextDx.copyInto(dx)
            nextDy.copyInto(dy)
        }

        val preLen = strokeArcLength(stroke)
        var postLen = 0.0
        for (i in 0 until n - 1) {
            val ax = stroke[i].x + dx[i] * LOCAL_SNAP_STEP_FACTOR
            val ay = stroke[i].y + dy[i] * LOCAL_SNAP_STEP_FACTOR
            val bx = stroke[i + 1].x + dx[i + 1] * LOCAL_SNAP_STEP_FACTOR
            val by = stroke[i + 1].y + dy[i + 1] * LOCAL_SNAP_STEP_FACTOR
            postLen += hypot(bx - ax, by - ay)
        }

        // Guard short strokes/dots against collapsing onto a single skeleton point.
        val minAllowedLen = max(preLen * MIN_PRESERVED_LENGTH_RATIO, MIN_PRESERVED_STROKE_LENGTH)
        if (preLen >= MIN_PRESERVED_STROKE_LENGTH && postLen < minAllowedLen) {
            var sumDx = 0.0
            var sumDy = 0.0
            var count = 0
            for (i in 0 until n) {
                if (matched[i]) {
                    sumDx += dx[i]
                    sumDy += dy[i]
                    count++
                }
            }
            if (count > 0) {
                val shiftX = (sumDx / count) * LOCAL_SNAP_STEP_FACTOR
                val shiftY = (sumDy / count) * LOCAL_SNAP_STEP_FACTOR
                for (i in 0 until n) {
                    stroke[i].x += shiftX
                    stroke[i].y += shiftY
                }
            }
            return
        }

        for (i in 0 until n) {
            stroke[i].x += dx[i] * LOCAL_SNAP_STEP_FACTOR
            stroke[i].y += dy[i] * LOCAL_SNAP_STEP_FACTOR
        }
    }

    private fun strokeArcLength(stroke: List<MutableGuideSample>): Double {
        var total = 0.0
        for (i in 0 until stroke.lastIndex) {
            total += hypot(stroke[i + 1].x - stroke[i].x, stroke[i + 1].y - stroke[i].y)
        }
        return total
    }

    /**
     * Scans outward from the stroke body across the outer [MAX_ENDPOINT_TRIM_FRACTION] bands:
     * any white-space gap between the stroke body and an endpoint trims both the gap and any tip
     * sitting on a separate neighboring stroke.
     */
    private fun trimOffInkEndpoints(
        pts: List<PointD>,
        mask: BinaryInkMask,
        frame: UnderlayFrame,
        strokeWidthCanvas: Double,
    ): List<PointD> {
        val n = pts.size
        if (n < 2) return pts
        val onInk = BooleanArray(n) { isInkAt(pts[it].x, pts[it].y, mask, frame) }
        if (n == 2) {
            return trimTwoPointStroke(pts[0], pts[1], onInk[0], onInk[1], mask, frame)
        }

        val maxTrim = ((n - 2) * MAX_ENDPOINT_TRIM_FRACTION).toInt().coerceAtLeast(1)
        val bodyLo = min(maxTrim, n - 2)
        val bodyHi = max(bodyLo, n - 1 - maxTrim)
        if (!(bodyLo..bodyHi).any { onInk[it] }) return pts

        var start = 0
        for (i in bodyLo downTo 0) {
            val gapForward = i + 1 < n && hasWhiteGap(pts[i], pts[i + 1], mask, frame, strokeWidthCanvas)
            if (!onInk[i] || gapForward) {
                start = i + 1
                break
            }
        }
        var end = n - 1
        for (i in bodyHi until n) {
            val gapBackward = i - 1 >= 0 && hasWhiteGap(pts[i - 1], pts[i], mask, frame, strokeWidthCanvas)
            if (!onInk[i] || gapBackward) {
                end = i - 1
                break
            }
        }
        if (end - start < 1) return pts
        return if (start == 0 && end == n - 1) pts else pts.subList(start, end + 1)
    }

    private fun trimTwoPointStroke(
        a: PointD,
        b: PointD,
        aOnInk: Boolean,
        bOnInk: Boolean,
        mask: BinaryInkMask,
        frame: UnderlayFrame,
    ): List<PointD> {
        if (aOnInk == bOnInk) return listOf(a, b)
        val onPt = if (aOnInk) a else b
        val offPt = if (aOnInk) b else a
        var lo = 0.0
        var hi = 1.0
        repeat(6) {
            val mid = (lo + hi) * 0.5
            val mx = onPt.x + (offPt.x - onPt.x) * mid
            val my = onPt.y + (offPt.y - onPt.y) * mid
            if (isInkAt(mx, my, mask, frame)) lo = mid else hi = mid
        }
        if (lo < 0.25) return listOf(a, b)
        val edgePt = PointD(onPt.x + (offPt.x - onPt.x) * lo, onPt.y + (offPt.y - onPt.y) * lo)
        return if (aOnInk) listOf(a, edgePt) else listOf(edgePt, b)
    }

    private fun hasWhiteGap(
        a: PointD,
        b: PointD,
        mask: BinaryInkMask,
        frame: UnderlayFrame,
        strokeWidthCanvas: Double,
    ): Boolean {
        val dist = hypot(b.x - a.x, b.y - a.y)
        val fitScale = frame.fitScaleFor(mask.width, mask.height)
        if (!dist.isFinite() || !fitScale.isFinite() || fitScale <= 0.0) return false
        val stepCanvas = max(0.75, fitScale * 0.75)
        val steps = (dist / stepCanvas).toInt().coerceIn(3, MAX_RAY_MARCH_STEPS)
        val actualStepCanvas = dist / steps
        val minGapCanvas = max(fitScale * 1.8, strokeWidthCanvas * 0.15)
        var offInkRunCanvas = 0.0
        for (s in 1 until steps) {
            val t = s.toDouble() / steps
            val cx = a.x + (b.x - a.x) * t
            val cy = a.y + (b.y - a.y) * t
            if (!isInkAt(cx, cy, mask, frame)) {
                offInkRunCanvas += actualStepCanvas
                if (offInkRunCanvas >= minGapCanvas) return true
            } else {
                offInkRunCanvas = 0.0
            }
        }
        return false
    }

    private fun isInkAt(
        cx: Double,
        cy: Double,
        mask: BinaryInkMask,
        frame: UnderlayFrame,
    ): Boolean {
        val mp = frame.canvasToMask(cx, cy, mask.width, mask.height)
        if (!mp.x.isFinite() || !mp.y.isFinite()) return false
        val mx = mp.x.roundToInt()
        val my = mp.y.roundToInt()
        if (mx !in 0 until mask.width || my !in 0 until mask.height) return false
        return mask.ink[my * mask.width + mx]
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

    private fun computeBounds(polylines: List<List<PointD>>): RectBounds? {
        var minX = Double.POSITIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        var maxY = Double.NEGATIVE_INFINITY
        for (poly in polylines) {
            for (p in poly) {
                if (!p.x.isFinite() || !p.y.isFinite()) continue
                if (p.x < minX) minX = p.x
                if (p.y < minY) minY = p.y
                if (p.x > maxX) maxX = p.x
                if (p.y > maxY) maxY = p.y
            }
        }
        if (!minX.isFinite() || !minY.isFinite() || !maxX.isFinite() || !maxY.isFinite()) return null
        return RectBounds(minX, minY, maxX, maxY)
    }

    private fun alignMediansToBounds(
        medians: List<List<PointD>>,
        guideBox: RectBounds,
        skelBox: RectBounds,
    ): List<List<PointD>> {
        val guideSpan = max(guideBox.width, guideBox.height)
        val skelSpan = max(skelBox.width, skelBox.height)
        if (!guideSpan.isFinite() || !skelSpan.isFinite() || guideSpan < 1e-6 || skelSpan < 1e-6) return medians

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

    private fun resamplePolylineUniform(
        poly: List<PointD>,
        step: Double,
    ): List<PointD> {
        val totalLen = UnderlayAutoTracer.polylineLength(poly)
        if (!totalLen.isFinite() || totalLen < 1e-6 || poly.size < 2) return poly.take(2)
        val steps = (totalLen / step).toInt().coerceIn(2, MAX_SEGMENT_SUBDIVISIONS * 4)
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
        return pts
    }

    private fun guideCoverageFraction(
        samples: List<MutableGuideSample>,
        skelGrid: SpatialPointGrid,
        radius: Double,
    ): Double {
        val radiusSq = radius * radius
        var covered = 0
        for (s in samples) {
            var hit = false
            skelGrid.forEachNearby(s.x, s.y, radius) { q ->
                if (!hit) {
                    val dx = s.x - q.x
                    val dy = s.y - q.y
                    if (dx * dx + dy * dy <= radiusSq) hit = true
                }
            }
            if (hit) covered++
        }
        return covered.toDouble() / samples.size
    }

    private fun skelCoverageFraction(
        skelPoints: List<OrientedPoint>,
        guideSamples: List<MutableGuideSample>,
        radius: Double,
    ): Double {
        val guideGrid = SpatialPointGrid(guideSamples.map { OrientedPoint(it.x, it.y, it.inTx, it.inTy) })
        val radiusSq = radius * radius
        var covered = 0
        for (p in skelPoints) {
            var hit = false
            guideGrid.forEachNearby(p.x, p.y, radius) { q ->
                if (!hit) {
                    val dx = p.x - q.x
                    val dy = p.y - q.y
                    if (dx * dx + dy * dy <= radiusSq) hit = true
                }
            }
            if (hit) covered++
        }
        return covered.toDouble() / skelPoints.size
    }
}
