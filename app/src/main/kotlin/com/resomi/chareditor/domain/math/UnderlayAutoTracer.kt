package com.resomi.chareditor.domain.math

import com.resomi.chareditor.domain.model.CanvasSpec
import com.resomi.chareditor.domain.model.Pt
import com.resomi.chareditor.domain.model.Stroke
import com.resomi.chareditor.domain.model.deduplicateAdjacent
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Platform-independent binary ink mask extracted from a reference underlay bitmap.
 */
data class BinaryInkMask(
    val width: Int,
    val height: Int,
    val ink: BooleanArray,
) {
    init {
        require(width > 0 && height > 0) { "Mask dimensions must be positive: ${width}x$height" }
        require(ink.size == width * height) { "Mask size ${ink.size} does not match ${width}x$height" }
    }

    override fun equals(other: Any?): Boolean =
        this === other ||
            (other is BinaryInkMask && width == other.width && height == other.height && ink.contentEquals(other.ink))

    override fun hashCode(): Int {
        var result = width
        result = 31 * result + height
        result = 31 * result + ink.contentHashCode()
        return result
    }
}

/**
 * Underlay placement in `512x512` canvas units matching `drawReferenceUnderlay`.
 */
data class UnderlayFrame(
    val scale: Double = 1.0,
    val offsetX: Double = 0.0,
    val offsetY: Double = 0.0,
) {
    fun fitScaleFor(
        maskWidth: Int,
        maskHeight: Int,
    ): Double {
        val safeScale = if (scale.isFinite() && scale > 0.0) scale else 1.0
        return min(CanvasSpec.GRID_SIZE.toDouble() / maskWidth, CanvasSpec.GRID_SIZE.toDouble() / maskHeight) * safeScale
    }

    fun maskToCanvas(
        mx: Double,
        my: Double,
        maskWidth: Int,
        maskHeight: Int,
    ): PointD {
        val (fitScale, dstX, dstY) = transformParams(maskWidth, maskHeight)
        return PointD(
            x = dstX + (mx + 0.5) * fitScale,
            y = dstY + (my + 0.5) * fitScale,
        )
    }

    fun canvasToMask(
        cx: Double,
        cy: Double,
        maskWidth: Int,
        maskHeight: Int,
    ): PointD {
        val (fitScale, dstX, dstY) = transformParams(maskWidth, maskHeight)
        return PointD(
            x = (cx - dstX) / fitScale - 0.5,
            y = (cy - dstY) / fitScale - 0.5,
        )
    }

    private fun transformParams(
        maskWidth: Int,
        maskHeight: Int,
    ): Triple<Double, Double, Double> {
        val safeOffsetX = if (offsetX.isFinite()) offsetX else 0.0
        val safeOffsetY = if (offsetY.isFinite()) offsetY else 0.0
        val fitScale = fitScaleFor(maskWidth, maskHeight)
        val centerX = CanvasSpec.GRID_SIZE / 2.0 + safeOffsetX
        val centerY = CanvasSpec.GRID_SIZE / 2.0 + safeOffsetY
        val dstX = centerX - (maskWidth * fitScale) / 2.0
        val dstY = centerY - (maskHeight * fitScale) / 2.0
        return Triple(fitScale, dstX, dstY)
    }
}

data class SkeletonEdge(
    val startNode: Int,
    val endNode: Int,
    val points: List<PointD>,
) {
    val isClosedLoop: Boolean get() = startNode == endNode
}

data class SkeletonGraph(
    val nodes: List<PointD>,
    val edges: List<SkeletonEdge>,
    val estimatedStrokeWidthCanvas: Double,
)

data class AutoTraceResult(
    val strokes: List<Stroke>,
    val usedGuide: Boolean = false,
)

/**
 * On-device centerline stroke vectorizer for scanned handwriting underlays:
 * 1. 1px-padded morphological hole-fill & dust cleanup
 * 2. Zhang-Suen parallel thinning + L-stair cleanup (border-safe via padding)
 * 3. Junction-clustered skeleton graph extraction, incremental spur pruning, & short bridge contraction
 * 4. Tangent-continuity junction pairing (preserving crossings & T-junctions)
 * 5. Calligraphy direction/order normalization + [StrokeSimplifier] cubic-spline fitting
 */
object UnderlayAutoTracer {
    const val AUTO_TRACE_SIMPLIFY_TOLERANCE: Double = 4.0

    private const val MAX_THIN_ITERATIONS = 256
    private const val MAX_TRACED_STROKES = 64
    private const val MIN_STROKE_ARC_LENGTH_CANVAS = 10.0
    private const val MIN_FALLBACK_ARC_LENGTH_CANVAS = 4.0
    private const val MIN_SPUR_LENGTH_MASK_PX = 5.0
    private const val SPUR_WIDTH_MULTIPLIER = 1.15
    private const val COLLINEAR_CROSS_SPUR_MIN_MASK_PX = 3.0
    private const val COLLINEAR_CROSS_SPUR_WIDTH_MULTIPLIER = 0.40
    private const val COLLINEAR_BRANCH_MAX_DOT = -0.75
    private const val BRIDGE_CONTRACT_WIDTH_MULTIPLIER = 1.25
    private const val MIN_BRIDGE_CONTRACT_CANVAS = 14.0
    private const val JUNCTION_CONTINUITY_MAX_DOT = -0.5736 // ~125..180 deg (<= 55 deg deflection)
    private const val TANGENT_WINDOW_CANVAS = 24.0
    private const val DEFAULT_STROKE_WIDTH_PX = 6.0

    // 8-neighborhood clockwise starting from North (P2..P9 in Zhang-Suen notation).
    private val DX8 = intArrayOf(0, 1, 1, 1, 0, -1, -1, -1)
    private val DY8 = intArrayOf(-1, -1, 0, 1, 1, 1, 0, -1)

    fun trace(
        mask: BinaryInkMask,
        frame: UnderlayFrame = UnderlayFrame(),
        simplifyTolerance: Double = AUTO_TRACE_SIMPLIFY_TOLERANCE,
        guideMedians: List<List<PointD>>? = null,
    ): AutoTraceResult {
        val (graph, cleanedMask) = extractSkeletonGraphWithCleanMask(mask, frame)
        if (graph.edges.isEmpty()) return AutoTraceResult(emptyList(), usedGuide = false)

        val guidedChains =
            if (!guideMedians.isNullOrEmpty()) {
                GuidedStrokeTracer.traceWithGuide(graph, guideMedians, mask = cleanedMask, frame = frame)
            } else {
                null
            }
        if (guidedChains != null) {
            val guidedStrokes =
                fitAndNormalizeStrokes(
                    polylines = guidedChains,
                    simplifyTolerance = simplifyTolerance,
                    preserveOrderAndDirection = true,
                )
            if (guidedStrokes.isNotEmpty()) {
                return AutoTraceResult(strokes = guidedStrokes, usedGuide = true)
            }
        }

        val chains = resolveJunctionsHeuristic(graph)
        val strokes = fitAndNormalizeStrokes(chains, simplifyTolerance)
        return AutoTraceResult(strokes = strokes, usedGuide = false)
    }

    /**
     * Extracts a pruned, junction-clustered, node-compacted skeleton graph in `512x512` canvas
     * coordinates. Shared by both heuristic auto-tracing and AnimCJK template-guided tracing.
     */
    fun extractSkeletonGraph(
        mask: BinaryInkMask,
        frame: UnderlayFrame = UnderlayFrame(),
    ): SkeletonGraph = extractSkeletonGraphWithCleanMask(mask, frame).first

    private fun extractSkeletonGraphWithCleanMask(
        mask: BinaryInkMask,
        frame: UnderlayFrame,
    ): Pair<SkeletonGraph, BinaryInkMask> {
        val w = mask.width
        val h = mask.height
        val padW = w + 2
        val padH = h + 2
        val padded = padWithFalseBorder(mask.ink, w, h)
        val cleanedPad = cleanMask(padded, padW, padH)
        val distTransformPad = computeDistanceTransform(cleanedPad, padW, padH)
        val skeletonPad = zhangSuenThin(cleanedPad, padW, padH)
        cleanStairElbows(skeletonPad, padW, padH)

        val cleanedMask = BinaryInkMask(w, h, unpadBorder(cleanedPad, w, h))
        val skeleton = unpadBorder(skeletonPad, w, h)
        val distTransform = unpadIntBorder(distTransformPad, w, h)

        val strokeWidthPx = estimateStrokeWidthPx(skeleton, distTransform, w, h)
        val fitScale = frame.fitScaleFor(w, h)
        val strokeWidthCanvas = strokeWidthPx * fitScale

        val rawGraph = buildSkeletonGraph(skeleton, w, h, frame, strokeWidthCanvas)
        val minSpurCanvas = max(MIN_SPUR_LENGTH_MASK_PX, strokeWidthPx * SPUR_WIDTH_MULTIPLIER) * fitScale
        val minCrossSpurCanvas =
            max(COLLINEAR_CROSS_SPUR_MIN_MASK_PX, strokeWidthPx * COLLINEAR_CROSS_SPUR_WIDTH_MULTIPLIER) * fitScale
        val maxBridgeCanvas = max(MIN_BRIDGE_CONTRACT_CANVAS, strokeWidthCanvas * BRIDGE_CONTRACT_WIDTH_MULTIPLIER)
        val prunedGraph =
            pruneSpursContractBridgesAndCompact(
                graph = rawGraph,
                minSpurLengthCanvas = minSpurCanvas,
                minCrossSpurLengthCanvas = minCrossSpurCanvas,
                maxBridgeLengthCanvas = maxBridgeCanvas,
            )
        return prunedGraph to cleanedMask
    }

    internal fun fitAndNormalizeStrokes(
        polylines: List<List<PointD>>,
        simplifyTolerance: Double = AUTO_TRACE_SIMPLIFY_TOLERANCE,
        preserveOrderAndDirection: Boolean = false,
    ): List<Stroke> {
        val nonEmpty =
            polylines.filter { poly ->
                poly.size >= 2 && polylineLength(poly) >= MIN_STROKE_ARC_LENGTH_CANVAS
            }
        val candidates =
            when {
                nonEmpty.isNotEmpty() -> nonEmpty
                else -> polylines.filter { it.size >= 2 && polylineLength(it) >= MIN_FALLBACK_ARC_LENGTH_CANVAS }
            }

        val capped =
            if (candidates.size > MAX_TRACED_STROKES) {
                if (preserveOrderAndDirection) {
                    candidates.take(MAX_TRACED_STROKES)
                } else {
                    candidates.sortedByDescending(::polylineLength).take(MAX_TRACED_STROKES)
                }
            } else {
                candidates
            }

        val oriented =
            if (preserveOrderAndDirection) {
                capped
            } else {
                capped
                    .map(::orientCalligraphyDirection)
                    .sortedBy(::strokeReadingOrderKey)
            }

        return oriented.mapNotNull { poly ->
            val rawPts =
                poly
                    .map { pt -> Pt(pt.x.roundToInt(), pt.y.roundToInt()).clamped() }
                    .deduplicateAdjacent()
            if (rawPts.size < 2) return@mapNotNull null
            val decimated = StrokeSimplifier.decimateClosePoints(rawPts)
            if (decimated.size < 2) return@mapNotNull null
            val simplified =
                StrokeSimplifier.simplify(
                    rawDots = decimated,
                    tolerance = simplifyTolerance,
                    runStage1Prefilter = true,
                )
            val finalDots = (if (simplified.dots.size >= 2) simplified.dots else decimated).deduplicateAdjacent()
            if (finalDots.size >= 2) Stroke(finalDots) else null
        }
    }

    internal fun polylineLength(pts: List<PointD>): Double {
        var total = 0.0
        for (i in 0 until pts.lastIndex) {
            total += hypot(pts[i + 1].x - pts[i].x, pts[i + 1].y - pts[i].y)
        }
        return total
    }

    private fun padWithFalseBorder(
        src: BooleanArray,
        w: Int,
        h: Int,
    ): BooleanArray {
        val padW = w + 2
        val out = BooleanArray(padW * (h + 2))
        for (y in 0 until h) {
            System.arraycopy(src, y * w, out, (y + 1) * padW + 1, w)
        }
        return out
    }

    private fun unpadBorder(
        src: BooleanArray,
        w: Int,
        h: Int,
    ): BooleanArray {
        val padW = w + 2
        val out = BooleanArray(w * h)
        for (y in 0 until h) {
            System.arraycopy(src, (y + 1) * padW + 1, out, y * w, w)
        }
        return out
    }

    private fun unpadIntBorder(
        src: IntArray,
        w: Int,
        h: Int,
    ): IntArray {
        val padW = w + 2
        val out = IntArray(w * h)
        for (y in 0 until h) {
            System.arraycopy(src, (y + 1) * padW + 1, out, y * w, w)
        }
        return out
    }

    private fun cleanMask(
        src: BooleanArray,
        w: Int,
        h: Int,
    ): BooleanArray {
        val out = src.copyOf()
        // Pass 1: fill 1px interior pinholes (4-cardinal surrounded or >= 7/8 neighbors).
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val idx = row + x
                if (src[idx]) continue
                val cardinal =
                    (if (src[idx - w]) 1 else 0) +
                        (if (src[idx + w]) 1 else 0) +
                        (if (src[idx - 1]) 1 else 0) +
                        (if (src[idx + 1]) 1 else 0)
                if (cardinal == 4) {
                    out[idx] = true
                    continue
                }
                var n8 = cardinal
                if (src[idx - w - 1]) n8++
                if (src[idx - w + 1]) n8++
                if (src[idx + w - 1]) n8++
                if (src[idx + w + 1]) n8++
                if (n8 >= 7) out[idx] = true
            }
        }
        // Pass 2: remove isolated 1px stray dust specks.
        val snap = out.copyOf()
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val idx = row + x
                if (!snap[idx]) continue
                var neighbors = 0
                for (d in 0 until 8) {
                    if (snap[(y + DY8[d]) * w + (x + DX8[d])]) neighbors++
                }
                if (neighbors == 0) out[idx] = false
            }
        }
        return out
    }

    private fun computeDistanceTransform(
        ink: BooleanArray,
        w: Int,
        h: Int,
    ): IntArray {
        val inf = w + h + 1
        val dist = IntArray(w * h) { if (ink[it]) inf else 0 }
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val idx = row + x
                if (!ink[idx]) continue
                dist[idx] = min(dist[idx - w], dist[idx - 1]) + 1
            }
        }
        for (y in h - 2 downTo 1) {
            val row = y * w
            for (x in w - 2 downTo 1) {
                val idx = row + x
                if (!ink[idx]) continue
                val back = min(dist[idx + w], dist[idx + 1]) + 1
                if (back < dist[idx]) dist[idx] = back
            }
        }
        return dist
    }

    private fun estimateStrokeWidthPx(
        skeleton: BooleanArray,
        dist: IntArray,
        w: Int,
        h: Int,
    ): Double {
        val radii = ArrayList<Int>(256)
        for (i in 0 until w * h) {
            if (skeleton[i] && dist[i] > 0) {
                radii.add(dist[i])
            }
        }
        if (radii.isEmpty()) return DEFAULT_STROKE_WIDTH_PX
        radii.sort()
        val medianRadius = radii[radii.size / 2]
        val maxWidth = max(2.0, min(w, h) / 4.0)
        return (medianRadius * 2.0).coerceIn(2.0, maxWidth)
    }

    private fun zhangSuenThin(
        ink: BooleanArray,
        w: Int,
        h: Int,
    ): BooleanArray {
        val grid = ink.copyOf()
        val toRemove = IntArray(w * h)
        var iterations = 0

        while (iterations < MAX_THIN_ITERATIONS) {
            iterations++
            var changed = false

            for (subIter in 0..1) {
                var removeCount = 0
                for (y in 1 until h - 1) {
                    val row = y * w
                    for (x in 1 until w - 1) {
                        val idx = row + x
                        if (!grid[idx]) continue
                        val p2 = if (grid[idx - w]) 1 else 0
                        val p3 = if (grid[idx - w + 1]) 1 else 0
                        val p4 = if (grid[idx + 1]) 1 else 0
                        val p5 = if (grid[idx + w + 1]) 1 else 0
                        val p6 = if (grid[idx + w]) 1 else 0
                        val p7 = if (grid[idx + w - 1]) 1 else 0
                        val p8 = if (grid[idx - 1]) 1 else 0
                        val p9 = if (grid[idx - w - 1]) 1 else 0

                        val b = p2 + p3 + p4 + p5 + p6 + p7 + p8 + p9
                        if (b !in 2..6) continue

                        val a =
                            (if (p2 == 0 && p3 == 1) 1 else 0) +
                                (if (p3 == 0 && p4 == 1) 1 else 0) +
                                (if (p4 == 0 && p5 == 1) 1 else 0) +
                                (if (p5 == 0 && p6 == 1) 1 else 0) +
                                (if (p6 == 0 && p7 == 1) 1 else 0) +
                                (if (p7 == 0 && p8 == 1) 1 else 0) +
                                (if (p8 == 0 && p9 == 1) 1 else 0) +
                                (if (p9 == 0 && p2 == 1) 1 else 0)
                        if (a != 1) continue

                        val passesSub =
                            if (subIter == 0) {
                                (p2 * p4 * p6 == 0) && (p4 * p6 * p8 == 0)
                            } else {
                                (p2 * p4 * p8 == 0) && (p2 * p6 * p8 == 0)
                            }
                        if (passesSub) {
                            toRemove[removeCount++] = idx
                        }
                    }
                }
                if (removeCount > 0) {
                    changed = true
                    for (i in 0 until removeCount) {
                        grid[toRemove[i]] = false
                    }
                }
            }
            if (!changed) break
        }
        return grid
    }

    /**
     * Removes redundant 90-degree 1px L-elbows on diagonal lines (where a pixel connects two
     * orthogonal neighbors that are already 8-adjacent to each other) so diagonals do not spawn
     * artificial degree-3 junctions.
     */
    private fun cleanStairElbows(
        skeleton: BooleanArray,
        w: Int,
        h: Int,
    ) {
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val idx = row + x
                if (!skeleton[idx]) continue
                val n = skeleton[idx - w]
                val ne = skeleton[idx - w + 1]
                val e = skeleton[idx + 1]
                val se = skeleton[idx + w + 1]
                val s = skeleton[idx + w]
                val sw = skeleton[idx + w - 1]
                val wt = skeleton[idx - 1]
                val nw = skeleton[idx - w - 1]

                val isRedundantElbow =
                    (n && e && !sw && !s && !wt) ||
                        (e && s && !nw && !n && !wt) ||
                        (s && wt && !ne && !n && !e) ||
                        (wt && n && !se && !s && !e)
                if (isRedundantElbow) {
                    val neighborCount =
                        (if (n) 1 else 0) + (if (ne) 1 else 0) + (if (e) 1 else 0) + (if (se) 1 else 0) +
                            (if (s) 1 else 0) + (if (sw) 1 else 0) + (if (wt) 1 else 0) + (if (nw) 1 else 0)
                    if (neighborCount <= 3) {
                        skeleton[idx] = false
                    }
                }
            }
        }
    }

    private fun buildSkeletonGraph(
        skeleton: BooleanArray,
        w: Int,
        h: Int,
        frame: UnderlayFrame,
        strokeWidthCanvas: Double,
    ): SkeletonGraph {
        val total = w * h
        val degree = IntArray(total)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val idx = row + x
                if (!skeleton[idx]) continue
                var deg = 0
                for (d in 0 until 8) {
                    val nx = x + DX8[d]
                    val ny = y + DY8[d]
                    if (nx in 0 until w && ny in 0 until h && skeleton[ny * w + nx]) {
                        deg++
                    }
                }
                degree[idx] = deg
            }
        }

        val pixelNodeId = IntArray(total) { -1 }
        val nodes = mutableListOf<PointD>()
        val nodePixels = mutableListOf<List<Int>>()

        // 1. Cluster 8-adjacent junction pixels (deg >= 3) into single junction nodes.
        val queue = IntArray(total)
        for (idx in 0 until total) {
            if (!skeleton[idx] || degree[idx] < 3 || pixelNodeId[idx] != -1) continue
            val nodeId = nodes.size
            var qHead = 0
            var qTail = 0
            queue[qTail++] = idx
            pixelNodeId[idx] = nodeId
            val cluster = mutableListOf<Int>()
            var sumX = 0.0
            var sumY = 0.0
            while (qHead < qTail) {
                val cur = queue[qHead++]
                cluster.add(cur)
                val cx = cur % w
                val cy = cur / w
                sumX += cx
                sumY += cy
                for (d in 0 until 8) {
                    val nx = cx + DX8[d]
                    val ny = cy + DY8[d]
                    if (nx in 0 until w && ny in 0 until h) {
                        val nIdx = ny * w + nx
                        if (skeleton[nIdx] && degree[nIdx] >= 3 && pixelNodeId[nIdx] == -1) {
                            pixelNodeId[nIdx] = nodeId
                            queue[qTail++] = nIdx
                        }
                    }
                }
            }
            nodes.add(frame.maskToCanvas(sumX / cluster.size, sumY / cluster.size, w, h))
            nodePixels.add(cluster)
        }

        // 2. Register endpoint pixels (deg == 1) as individual nodes.
        for (idx in 0 until total) {
            if (!skeleton[idx] || degree[idx] != 1) continue
            val nodeId = nodes.size
            pixelNodeId[idx] = nodeId
            nodes.add(frame.maskToCanvas((idx % w).toDouble(), (idx / w).toDouble(), w, h))
            nodePixels.add(listOf(idx))
        }

        val edges = mutableListOf<SkeletonEdge>()
        val visitedChain = BooleanArray(total)
        val directNodePairs = HashSet<Long>()

        // 3. Trace edges starting from every node pixel into adjacent chain pixels or directly adjacent nodes.
        for (startNodeId in nodes.indices) {
            val startPt = nodes[startNodeId]
            for (pIdx in nodePixels[startNodeId]) {
                val px = pIdx % w
                val py = pIdx / w
                for (d in 0 until 8) {
                    val nx = px + DX8[d]
                    val ny = py + DY8[d]
                    if (nx !in 0 until w || ny !in 0 until h) continue
                    val nIdx = ny * w + nx
                    if (!skeleton[nIdx]) continue

                    val neighborNode = pixelNodeId[nIdx]
                    if (neighborNode == startNodeId) continue
                    if (neighborNode != -1) {
                        val lo = min(startNodeId, neighborNode)
                        val hi = max(startNodeId, neighborNode)
                        val pairKey = (lo.toLong() shl 32) or (hi.toLong() and 0xFFFFFFFFL)
                        if (directNodePairs.add(pairKey)) {
                            edges.add(SkeletonEdge(startNodeId, neighborNode, listOf(startPt, nodes[neighborNode])))
                        }
                        continue
                    }

                    if (visitedChain[nIdx]) continue
                    val chainPts = mutableListOf(startPt)
                    var prevPix = pIdx
                    var curPix = nIdx
                    var endNodeId = -1

                    while (true) {
                        visitedChain[curPix] = true
                        chainPts.add(frame.maskToCanvas((curPix % w).toDouble(), (curPix / w).toDouble(), w, h))
                        val cx = curPix % w
                        val cy = curPix / w

                        var nextNodeCandidate = -1
                        var nextChainCandidate = -1
                        for (nd in 0 until 8) {
                            val nnx = cx + DX8[nd]
                            val nny = cy + DY8[nd]
                            if (nnx !in 0 until w || nny !in 0 until h) continue
                            val cand = nny * w + nnx
                            if (!skeleton[cand] || cand == prevPix) continue
                            val cNode = pixelNodeId[cand]
                            if (cNode != -1) {
                                if (cNode != startNodeId || chainPts.size >= 3) {
                                    nextNodeCandidate = cNode
                                    if (cNode != startNodeId) break
                                }
                            } else if (!visitedChain[cand] && nextChainCandidate == -1) {
                                nextChainCandidate = cand
                            }
                        }

                        if (nextChainCandidate != -1 && nextNodeCandidate == -1) {
                            prevPix = curPix
                            curPix = nextChainCandidate
                        } else if (nextNodeCandidate != -1) {
                            endNodeId = nextNodeCandidate
                            chainPts.add(nodes[endNodeId])
                            break
                        } else {
                            endNodeId = nodes.size
                            nodes.add(chainPts.last())
                            nodePixels.add(listOf(curPix))
                            break
                        }
                    }

                    if (endNodeId != -1 && chainPts.size >= 2) {
                        edges.add(SkeletonEdge(startNodeId, endNodeId, chainPts))
                    }
                }
            }
        }

        // 4. Trace pure closed loops (components where every pixel has deg == 2 and no node).
        for (idx in 0 until total) {
            if (!skeleton[idx] || pixelNodeId[idx] != -1 || visitedChain[idx]) continue
            val loopNodeId = nodes.size
            val startPt = frame.maskToCanvas((idx % w).toDouble(), (idx / w).toDouble(), w, h)
            nodes.add(startPt)
            nodePixels.add(listOf(idx))
            val loopPts = mutableListOf(startPt)
            visitedChain[idx] = true

            var prevPix = idx
            var curPix = -1
            val sx = idx % w
            val sy = idx / w
            for (d in 0 until 8) {
                val nx = sx + DX8[d]
                val ny = sy + DY8[d]
                if (nx in 0 until w && ny in 0 until h) {
                    val cand = ny * w + nx
                    if (skeleton[cand] && !visitedChain[cand]) {
                        curPix = cand
                        break
                    }
                }
            }
            while (curPix != -1) {
                visitedChain[curPix] = true
                loopPts.add(frame.maskToCanvas((curPix % w).toDouble(), (curPix / w).toDouble(), w, h))
                val cx = curPix % w
                val cy = curPix / w
                var nextPix = -1
                for (d in 0 until 8) {
                    val nx = cx + DX8[d]
                    val ny = cy + DY8[d]
                    if (nx in 0 until w && ny in 0 until h) {
                        val cand = ny * w + nx
                        if (skeleton[cand] && cand != prevPix && !visitedChain[cand]) {
                            nextPix = cand
                            break
                        }
                    }
                }
                prevPix = curPix
                curPix = nextPix
            }
            if (loopPts.size >= 3) {
                loopPts.add(startPt)
                edges.add(SkeletonEdge(loopNodeId, loopNodeId, loopPts))
            }
        }

        return SkeletonGraph(nodes = nodes, edges = edges, estimatedStrokeWidthCanvas = strokeWidthCanvas)
    }

    /**
     * Incrementally prunes short terminal spurs, contracts short internal junction-to-junction
     * bridges (e.g. oblique X-crossings split into double-Y bridges by Zhang-Suen), merges
     * resulting degree-2 junctions, and compacts orphaned degree-0 nodes.
     */
    private fun pruneSpursContractBridgesAndCompact(
        graph: SkeletonGraph,
        minSpurLengthCanvas: Double,
        minCrossSpurLengthCanvas: Double,
        maxBridgeLengthCanvas: Double,
    ): SkeletonGraph {
        val nodes = graph.nodes.toMutableList()
        val edges = ArrayList<SkeletonEdge?>(graph.edges)
        val incident = Array(nodes.size) { mutableListOf<Int>() }

        fun addEdgeIncidence(eIdx: Int) {
            val e = edges[eIdx] ?: return
            incident[e.startNode].add(eIdx)
            incident[e.endNode].add(eIdx) // Self-loops contribute topological degree 2.
        }

        fun removeEdge(eIdx: Int) {
            val e = edges[eIdx] ?: return
            edges[eIdx] = null
            incident[e.startNode].remove(eIdx)
            incident[e.endNode].remove(eIdx)
        }

        fun isTerminalEdge(e: SkeletonEdge): Boolean =
            !e.isClosedLoop && (incident[e.startNode].size == 1 || incident[e.endNode].size == 1)

        fun hasCollinearPartnerAtJunction(
            spurIdx: Int,
            junctionNode: Int,
        ): Boolean {
            val spur = edges[spurIdx] ?: return false
            val spurDir = outwardUnitTangent(spur, fromStart = (spur.startNode == junctionNode)) ?: return false
            for (otherIdx in incident[junctionNode]) {
                if (otherIdx == spurIdx) continue
                val other = edges[otherIdx] ?: continue
                if (other.isClosedLoop) continue
                // Only filter short terminal spurs; never disqualify real internal junction-to-junction edges.
                if (isTerminalEdge(other) && polylineLength(other.points) < minSpurLengthCanvas) continue
                val otherDir = outwardUnitTangent(other, fromStart = (other.startNode == junctionNode)) ?: continue
                if (spurDir.x * otherDir.x + spurDir.y * otherDir.y <= COLLINEAR_BRANCH_MAX_DOT) {
                    return true
                }
            }
            return false
        }

        for (eIdx in edges.indices) addEdgeIncidence(eIdx)

        // Pre-pass: unconditionally prune tiny whiskers (< minCrossSpurLengthCanvas) and merge deg-2
        // junctions BEFORE bridge contraction so noise spurs near T-junctions never form fake crossings.
        while (true) {
            var tinySpur = -1
            var tinyLen = minCrossSpurLengthCanvas
            for (eIdx in edges.indices) {
                val e = edges[eIdx] ?: continue
                if (e.isClosedLoop) continue
                val degStart = incident[e.startNode].size
                val degEnd = incident[e.endNode].size
                if (!((degStart == 1 && degEnd >= 3) || (degEnd == 1 && degStart >= 3))) continue
                val len = polylineLength(e.points)
                if (len < tinyLen) {
                    tinyLen = len
                    tinySpur = eIdx
                }
            }
            if (tinySpur != -1) {
                removeEdge(tinySpur)
                continue
            }
            if (mergeOneDegreeTwoNode(edges, incident)) continue
            break
        }

        // Main pass: contract double-Y bridges into true deg >= 4 crossings, then prune remaining
        // non-crossing spurs while preserving collinear protruding crossing tips.
        while (true) {
            var bestBridgeEdge = -1
            var bestBridgeLen = maxBridgeLengthCanvas
            for (eIdx in edges.indices) {
                val e = edges[eIdx] ?: continue
                if (e.isClosedLoop) continue
                if (incident[e.startNode].size < 3 || incident[e.endNode].size < 3) continue
                val len = polylineLength(e.points)
                if (len <= bestBridgeLen) {
                    bestBridgeLen = len
                    bestBridgeEdge = eIdx
                }
            }
            if (bestBridgeEdge != -1) {
                contractBridgeEdge(bestBridgeEdge, nodes, edges, incident)
                continue
            }

            var bestSpurEdge = -1
            var bestSpurLen = Double.POSITIVE_INFINITY
            for (eIdx in edges.indices) {
                val e = edges[eIdx] ?: continue
                if (e.isClosedLoop) continue
                val degStart = incident[e.startNode].size
                val degEnd = incident[e.endNode].size
                val junctionNode =
                    when {
                        degStart == 1 && degEnd >= 3 -> e.endNode
                        degEnd == 1 && degStart >= 3 -> e.startNode
                        else -> continue
                    }
                val isCollinearCrossing =
                    incident[junctionNode].size >= 4 && hasCollinearPartnerAtJunction(eIdx, junctionNode)
                val threshold = if (isCollinearCrossing) minCrossSpurLengthCanvas else minSpurLengthCanvas
                val len = polylineLength(e.points)
                if (len < threshold && len < bestSpurLen) {
                    bestSpurLen = len
                    bestSpurEdge = eIdx
                }
            }
            if (bestSpurEdge != -1) {
                removeEdge(bestSpurEdge)
                continue
            }

            if (mergeOneDegreeTwoNode(edges, incident)) continue
            break
        }

        // Compact live nodes and remap edge endpoints.
        val remap = IntArray(nodes.size) { -1 }
        val compactNodes = mutableListOf<PointD>()
        for (nodeId in nodes.indices) {
            if (incident[nodeId].isNotEmpty()) {
                remap[nodeId] = compactNodes.size
                compactNodes.add(nodes[nodeId])
            }
        }
        val compactEdges =
            edges.mapNotNull { e ->
                if (e == null) {
                    null
                } else {
                    SkeletonEdge(remap[e.startNode], remap[e.endNode], e.points)
                }
            }
        return SkeletonGraph(
            nodes = compactNodes,
            edges = compactEdges,
            estimatedStrokeWidthCanvas = graph.estimatedStrokeWidthCanvas,
        )
    }

    private fun mergeOneDegreeTwoNode(
        edges: ArrayList<SkeletonEdge?>,
        incident: Array<MutableList<Int>>,
    ): Boolean {
        for (nodeId in incident.indices) {
            val inc = incident[nodeId]
            if (inc.size != 2) continue
            val e1Idx = inc[0]
            val e2Idx = inc[1]
            if (e1Idx == e2Idx) continue
            val e1 = edges[e1Idx] ?: continue
            val e2 = edges[e2Idx] ?: continue
            if (e1.isClosedLoop || e2.isClosedLoop) continue

            val pts1 = if (e1.endNode == nodeId) e1.points else e1.points.reversed()
            val other1 = if (e1.endNode == nodeId) e1.startNode else e1.endNode
            val pts2 = if (e2.startNode == nodeId) e2.points else e2.points.reversed()
            val other2 = if (e2.startNode == nodeId) e2.endNode else e2.startNode

            val combined = ArrayList<PointD>(pts1.size + pts2.size - 1)
            combined.addAll(pts1)
            for (i in 1 until pts2.size) combined.add(pts2[i])

            edges[e1Idx] = null
            edges[e2Idx] = null
            incident[e1.startNode].remove(e1Idx)
            incident[e1.endNode].remove(e1Idx)
            incident[e2.startNode].remove(e2Idx)
            incident[e2.endNode].remove(e2Idx)

            val newIdx = edges.size
            edges.add(SkeletonEdge(other1, other2, combined))
            incident[other1].add(newIdx)
            incident[other2].add(newIdx)
            return true
        }
        return false
    }

    private fun contractBridgeEdge(
        bridgeIdx: Int,
        nodes: MutableList<PointD>,
        edges: ArrayList<SkeletonEdge?>,
        incident: Array<MutableList<Int>>,
    ) {
        val bridge = edges[bridgeIdx] ?: return
        val keepNode = bridge.startNode
        val dropNode = bridge.endNode
        val midPt =
            PointD(
                x = (nodes[keepNode].x + nodes[dropNode].x) / 2.0,
                y = (nodes[keepNode].y + nodes[dropNode].y) / 2.0,
            )
        nodes[keepNode] = midPt

        // Remove the bridge edge itself.
        edges[bridgeIdx] = null
        incident[keepNode].remove(bridgeIdx)
        incident[dropNode].remove(bridgeIdx)

        // Update all edges attached to keepNode to anchor at midPt.
        val keepEdges = incident[keepNode].distinct()
        for (eIdx in keepEdges) {
            val e = edges[eIdx] ?: continue
            edges[eIdx] = reanchorEdgeEndpoint(e, oldNode = keepNode, newNode = keepNode, newAnchor = midPt)
        }

        // Rewire all edges from dropNode onto keepNode at midPt.
        val dropEdges = incident[dropNode].distinct()
        incident[dropNode].clear()
        for (eIdx in dropEdges) {
            val e = edges[eIdx] ?: continue
            val rewired = reanchorEdgeEndpoint(e, oldNode = dropNode, newNode = keepNode, newAnchor = midPt)
            edges[eIdx] = rewired
            if (e.startNode == dropNode) incident[keepNode].add(eIdx)
            if (e.endNode == dropNode) incident[keepNode].add(eIdx)
        }
    }

    private fun reanchorEdgeEndpoint(
        edge: SkeletonEdge,
        oldNode: Int,
        newNode: Int,
        newAnchor: PointD,
    ): SkeletonEdge {
        val newStart = if (edge.startNode == oldNode) newNode else edge.startNode
        val newEnd = if (edge.endNode == oldNode) newNode else edge.endNode
        val pts = edge.points.toMutableList()
        if (edge.startNode == oldNode && pts.isNotEmpty()) pts[0] = newAnchor
        if (edge.endNode == oldNode && pts.isNotEmpty()) pts[pts.lastIndex] = newAnchor
        return SkeletonEdge(newStart, newEnd, pts)
    }

    private fun resolveJunctionsHeuristic(graph: SkeletonGraph): List<List<PointD>> {
        val edges = graph.edges
        if (edges.isEmpty()) return emptyList()

        // Each edge has two ends: endId = 2 * edgeIdx (startNode) and 2 * edgeIdx + 1 (endNode).
        val endCount = edges.size * 2
        val partnerEnd = IntArray(endCount) { -1 }

        val incidentEnds = Array(graph.nodes.size) { mutableListOf<Int>() }
        for (eIdx in edges.indices) {
            val e = edges[eIdx]
            if (e.isClosedLoop) continue
            incidentEnds[e.startNode].add(eIdx * 2)
            incidentEnds[e.endNode].add(eIdx * 2 + 1)
        }

        // At each junction node (deg >= 2), pair opposite branches with smallest turning angle.
        for (nodeId in graph.nodes.indices) {
            val ends = incidentEnds[nodeId]
            if (ends.size < 2) continue
            val tangents = ends.map { endId -> outwardUnitTangent(edges[endId / 2], fromStart = (endId % 2 == 0)) }
            val pairs = mutableListOf<Triple<Int, Int, Double>>()
            for (i in ends.indices) {
                val ti = tangents[i] ?: continue
                for (j in i + 1 until ends.size) {
                    val tj = tangents[j] ?: continue
                    val dot = ti.x * tj.x + ti.y * tj.y
                    if (dot <= JUNCTION_CONTINUITY_MAX_DOT) {
                        pairs.add(Triple(i, j, dot))
                    }
                }
            }
            pairs.sortBy { it.third } // Most negative dot (~ -1.0, 180 deg) first.
            val used = BooleanArray(ends.size)
            for ((i, j, _) in pairs) {
                if (!used[i] && !used[j]) {
                    used[i] = true
                    used[j] = true
                    partnerEnd[ends[i]] = ends[j]
                    partnerEnd[ends[j]] = ends[i]
                }
            }
        }

        val visitedEdge = BooleanArray(edges.size)
        val polylines = mutableListOf<List<PointD>>()

        // 1. Emit standalone closed-loop edges directly.
        for (eIdx in edges.indices) {
            if (edges[eIdx].isClosedLoop) {
                visitedEdge[eIdx] = true
                polylines.add(edges[eIdx].points)
            }
        }

        // 2. Trace open chains starting from any unpaired edge end.
        for (endId in 0 until endCount) {
            val startEdge = endId / 2
            if (visitedEdge[startEdge] || partnerEnd[endId] != -1) continue
            polylines.add(tracePairedChain(edges, partnerEnd, visitedEdge, startEndId = endId))
        }

        // 3. Trace any remaining paired cycles (e.g. a closed loop passing through a junction).
        for (eIdx in edges.indices) {
            if (!visitedEdge[eIdx]) {
                polylines.add(tracePairedChain(edges, partnerEnd, visitedEdge, startEndId = eIdx * 2))
            }
        }

        return polylines
    }

    private fun tracePairedChain(
        edges: List<SkeletonEdge>,
        partnerEnd: IntArray,
        visitedEdge: BooleanArray,
        startEndId: Int,
    ): List<PointD> {
        val result = mutableListOf<PointD>()
        var curEnd = startEndId
        while (true) {
            val eIdx = curEnd / 2
            if (visitedEdge[eIdx]) break
            visitedEdge[eIdx] = true
            val fromStart = (curEnd % 2 == 0)
            val segPts = if (fromStart) edges[eIdx].points else edges[eIdx].points.reversed()
            if (result.isEmpty()) {
                result.addAll(segPts)
            } else {
                for (i in 1 until segPts.size) {
                    result.add(segPts[i])
                }
            }
            val exitEnd = if (fromStart) eIdx * 2 + 1 else eIdx * 2
            val nextEntry = partnerEnd[exitEnd]
            if (nextEntry == -1) break
            curEnd = nextEntry
        }
        return result
    }

    private fun outwardUnitTangent(
        edge: SkeletonEdge,
        fromStart: Boolean,
    ): PointD? {
        val pts = if (fromStart) edge.points else edge.points.reversed()
        if (pts.size < 2) return null
        val origin = pts[0]
        var acc = 0.0
        var target = pts.last()
        for (i in 1 until pts.size) {
            acc += hypot(pts[i].x - pts[i - 1].x, pts[i].y - pts[i - 1].y)
            if (acc >= TANGENT_WINDOW_CANVAS) {
                target = pts[i]
                break
            }
        }
        val dx = target.x - origin.x
        val dy = target.y - origin.y
        val len = hypot(dx, dy)
        if (len < 1e-6) return null
        return PointD(dx / len, dy / len)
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

    private fun strokeReadingOrderKey(poly: List<PointD>): Double {
        val first = poly.first()
        var minY = Double.POSITIVE_INFINITY
        var sumY = 0.0
        for (p in poly) {
            if (p.y < minY) minY = p.y
            sumY += p.y
        }
        val meanY = sumY / poly.size
        return minY * 0.7 + meanY * 0.5 + first.x * 0.45
    }
}
