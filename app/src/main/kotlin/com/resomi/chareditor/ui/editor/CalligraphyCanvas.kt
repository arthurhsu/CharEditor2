package com.resomi.chareditor.ui.editor

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.resomi.chareditor.domain.math.HitTestMath
import com.resomi.chareditor.domain.math.NodeEditHit
import com.resomi.chareditor.domain.model.Pt
import com.resomi.chareditor.domain.model.Stroke
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Square 512x512 calligraphy stage with unified gesture arbitration:
 * - Draw mode: 1-pointer finger/mouse drawing with historical move samples + zoom-aware lift stabilization.
 * - Nodes mode: zoom-invariant hit-testing (24dp touch / 10dp mouse), slop-gated relative node drag, and curve insert.
 * - Any >= 2-pointer gesture cancels provisional draw/drag edits cleanly and performs centroid-anchored pinch/pan.
 * - Mouse scroll-wheel performs proportional cursor-centered zoom on Android Desktop.
 */
@Composable
fun CalligraphyCanvas(
    strokes: List<Stroke>,
    activeTool: EditorTool,
    selectedStrokeIndex: Int?,
    selectedNodeIndex: Int?,
    isNodeDragActive: Boolean,
    ghostOverlayDots: List<Pt>?,
    guides: GuideConfig,
    viewport: CanvasViewport,
    onUpdateViewport: ((CanvasViewport) -> CanvasViewport) -> Unit,
    onStrokeCommitted: (List<Pt>) -> Unit,
    onSelectStroke: (Int?, Int?) -> Unit,
    onBeginNodeDrag: (Int, Int) -> Unit,
    onPreviewMoveNode: (Int, Int, Pt) -> Unit,
    onCommitNodeDrag: () -> Unit,
    onCancelNodeDrag: () -> Unit,
    onInsertNodeOnCurve: (Int, Int, Pt) -> Unit,
    modifier: Modifier = Modifier,
) {
    val latestStrokes by rememberUpdatedState(strokes)
    val latestTool by rememberUpdatedState(activeTool)
    val latestSelectedStroke by rememberUpdatedState(selectedStrokeIndex)
    val latestViewport by rememberUpdatedState(viewport)
    val latestOnUpdateViewport by rememberUpdatedState(onUpdateViewport)
    val latestOnStrokeCommitted by rememberUpdatedState(onStrokeCommitted)
    val latestOnSelectStroke by rememberUpdatedState(onSelectStroke)
    val latestOnBeginNodeDrag by rememberUpdatedState(onBeginNodeDrag)
    val latestOnPreviewMoveNode by rememberUpdatedState(onPreviewMoveNode)
    val latestOnCommitNodeDrag by rememberUpdatedState(onCommitNodeDrag)
    val latestOnCancelNodeDrag by rememberUpdatedState(onCancelNodeDrag)
    val latestOnInsertNodeOnCurve by rememberUpdatedState(onInsertNodeOnCurve)

    val density = LocalDensity.current
    val touchHitPx = with(density) { TOUCH_HIT_RADIUS_DP.dp.toPx() }
    val mouseHitPx = with(density) { MOUSE_HIT_RADIUS_DP.dp.toPx() }
    val touchTapSlopPx = with(density) { TOUCH_TAP_SLOP_DP.dp.toPx() }
    val mouseTapSlopPx = with(density) { MOUSE_TAP_SLOP_DP.dp.toPx() }

    var stageSizePx by remember { mutableFloatStateOf(0f) }
    var inProgressDots by remember { mutableStateOf<List<Pt>?>(null) }
    var loupeState by remember { mutableStateOf<MagnifierLoupeState?>(null) }

    LaunchedEffect(isNodeDragActive) {
        if (!isNodeDragActive) loupeState = null
    }

    val cachedStrokes = remember(strokes) { precomputeStrokeGeometry(strokes) }
    val cachedGhost =
        remember(ghostOverlayDots) {
            ghostOverlayDots?.takeIf { it.isNotEmpty() }?.let { precomputeStrokeGeometry(listOf(Stroke(it))).firstOrNull() }
        }
    val reusablePath = remember { Path() }
    val borderColor = MaterialTheme.colorScheme.outlineVariant

    Box(
        modifier =
            modifier
                .clipToBounds()
                .background(StudioPalette.PaperLight)
                .border(1.dp, borderColor)
                .onSizeChanged { size ->
                    stageSizePx = minOf(size.width, size.height).toFloat()
                }.pointerInput(Unit) {
                    // Android Desktop scroll-wheel zoom anchored at cursor, proportional to scrollDelta.y.
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            if (event.type == PointerEventType.Scroll && stageSizePx > 0f) {
                                val change = event.changes.firstOrNull() ?: continue
                                val deltaY = change.scrollDelta.y
                                if (deltaY != 0f && deltaY.isFinite()) {
                                    val factor = SCROLL_ZOOM_BASE.pow(-deltaY.coerceIn(-4f, 4f))
                                    val focalX = change.position.x
                                    val focalY = change.position.y
                                    val side = stageSizePx
                                    latestOnUpdateViewport { vp ->
                                        vp.zoomAndPan(
                                            zoomFactor = factor,
                                            panDeltaX = 0f,
                                            panDeltaY = 0f,
                                            focalX = focalX,
                                            focalY = focalY,
                                            stageSizePx = side,
                                        )
                                    }
                                    change.consume()
                                }
                            }
                        }
                    }
                }.pointerInput(activeTool) {
                    // Unified Draw / Node Edit + 2-finger pinch-zoom/pan arbiter.
                    awaitEachGesture {
                        val firstDown = awaitFirstDown(requireUnconsumed = false)
                        val isTouch = firstDown.type == PointerType.Touch
                        val tapSlopPx = if (isTouch) touchTapSlopPx else mouseTapSlopPx
                        val isPrimaryAllowed =
                            firstDown.type != PointerType.Mouse || currentEvent.buttons.isPrimaryPressed
                        val toolAtDown = latestTool
                        val sideAtDown = stageSizePx

                        val samples = mutableListOf<TimedTouchSample>()
                        var isDrawing = toolAtDown == EditorTool.DRAW && isPrimaryAllowed && sideAtDown > 0f
                        var isMultiTouch = false
                        var releaseUptime = firstDown.uptimeMillis
                        var endedByRelease = false

                        // Node Edit gesture state.
                        var pendingNodeHit: NodeEditHit? = null
                        var candidateDragStrokeIdx = -1
                        var candidateDragDotIdx = -1
                        var dragStartNodePt: Pt? = null
                        var dragStartCanvasX = 0.0
                        var dragStartCanvasY = 0.0
                        var isNodeDragging = false
                        var movedBeyondTapSlop = false

                        try {
                            if (isDrawing) {
                                val startPt =
                                    latestViewport.screenToCanvasPt(
                                        firstDown.position.x,
                                        firstDown.position.y,
                                        sideAtDown,
                                    )
                                samples.add(TimedTouchSample(startPt, firstDown.uptimeMillis))
                                inProgressDots = listOf(startPt)
                            } else if (toolAtDown == EditorTool.NODES && isPrimaryAllowed && sideAtDown > 0f) {
                                val vp = latestViewport
                                val exact = vp.screenToCanvasExact(firstDown.position.x, firstDown.position.y, sideAtDown)
                                val hitRadius = vp.pxToCanvasUnits(if (isTouch) touchHitPx else mouseHitPx, sideAtDown)
                                val scaledClearance =
                                    (HitTestMath.DEFAULT_MIN_INSERT_CLEARANCE / vp.zoom.toDouble())
                                        .coerceAtLeast(MIN_SCALED_INSERT_CLEARANCE)
                                val hit =
                                    HitTestMath.resolveNodeEditHit(
                                        strokes = latestStrokes,
                                        selectedStrokeIndex = latestSelectedStroke,
                                        x = exact.x,
                                        y = exact.y,
                                        nodeHitRadius = hitRadius,
                                        curveHitRadius = hitRadius,
                                        minInsertClearance = scaledClearance,
                                    )
                                pendingNodeHit = hit
                                if (hit is NodeEditHit.ExistingNode) {
                                    val anchorPt =
                                        latestStrokes
                                            .getOrNull(hit.strokeIndex)
                                            ?.dots
                                            ?.getOrNull(hit.dotIndex)
                                    if (anchorPt != null) {
                                        candidateDragStrokeIdx = hit.strokeIndex
                                        candidateDragDotIdx = hit.dotIndex
                                        dragStartNodePt = anchorPt
                                        dragStartCanvasX = exact.x
                                        dragStartCanvasY = exact.y
                                        latestOnSelectStroke(hit.strokeIndex, hit.dotIndex)
                                    }
                                }
                            }

                            while (true) {
                                val event = awaitPointerEvent()
                                val pressedChanges = event.changes.filter { it.pressed }

                                if (pressedChanges.size >= 2) {
                                    // Cancel any provisional draw or node drag immediately on 2nd finger down.
                                    if (isDrawing) {
                                        isDrawing = false
                                        samples.clear()
                                        inProgressDots = null
                                    }
                                    if (isNodeDragging) {
                                        isNodeDragging = false
                                        loupeState = null
                                        latestOnCancelNodeDrag()
                                    }
                                    candidateDragStrokeIdx = -1
                                    candidateDragDotIdx = -1
                                    dragStartNodePt = null
                                    pendingNodeHit = null
                                    isMultiTouch = true
                                    val zoomChange = event.calculateZoom()
                                    val panChange = event.calculatePan()
                                    val prevCentroid = event.calculateCentroid(useCurrent = false)
                                    val focal =
                                        if (prevCentroid.isSpecified) {
                                            prevCentroid
                                        } else {
                                            event.calculateCentroid(useCurrent = true)
                                        }
                                    val side = stageSizePx
                                    if (side > 0f &&
                                        focal.isSpecified &&
                                        (zoomChange != 1f || panChange.x != 0f || panChange.y != 0f)
                                    ) {
                                        latestOnUpdateViewport { vp ->
                                            vp.zoomAndPan(
                                                zoomFactor = zoomChange,
                                                panDeltaX = panChange.x,
                                                panDeltaY = panChange.y,
                                                focalX = focal.x,
                                                focalY = focal.y,
                                                stageSizePx = side,
                                            )
                                        }
                                    }
                                    event.changes.forEach { it.consume() }
                                } else if (isMultiTouch) {
                                    event.changes.forEach { it.consume() }
                                } else if (isDrawing && stageSizePx > 0f) {
                                    val active = event.changes.firstOrNull { it.id == firstDown.id }
                                    if (active != null) {
                                        releaseUptime = active.uptimeMillis
                                        val vp = latestViewport
                                        val side = stageSizePx
                                        for (hist in active.historical) {
                                            val hPt = vp.screenToCanvasPt(hist.position.x, hist.position.y, side)
                                            if (samples.isEmpty() || samples.last().pt != hPt) {
                                                samples.add(TimedTouchSample(hPt, hist.uptimeMillis))
                                            }
                                        }
                                        val pt = vp.screenToCanvasPt(active.position.x, active.position.y, side)
                                        if (samples.isEmpty() || samples.last().pt != pt) {
                                            samples.add(TimedTouchSample(pt, active.uptimeMillis))
                                        }
                                        inProgressDots = samples.map { it.pt }
                                        active.consume()
                                    }
                                } else if (toolAtDown == EditorTool.NODES && isPrimaryAllowed && stageSizePx > 0f) {
                                    val active = event.changes.firstOrNull { it.id == firstDown.id }
                                    if (active != null) {
                                        val distPx =
                                            hypot(
                                                (active.position.x - firstDown.position.x).toDouble(),
                                                (active.position.y - firstDown.position.y).toDouble(),
                                            )
                                        if (distPx > tapSlopPx) {
                                            movedBeyondTapSlop = true
                                        }
                                        val startPt = dragStartNodePt
                                        if (movedBeyondTapSlop &&
                                            candidateDragStrokeIdx >= 0 &&
                                            startPt != null &&
                                            active.pressed
                                        ) {
                                            if (!isNodeDragging) {
                                                isNodeDragging = true
                                                latestOnBeginNodeDrag(candidateDragStrokeIdx, candidateDragDotIdx)
                                            }
                                            val curExact =
                                                latestViewport.screenToCanvasExact(
                                                    active.position.x,
                                                    active.position.y,
                                                    stageSizePx,
                                                )
                                            // Relative drag preserves touch-down offset so the node never jumps.
                                            val target =
                                                Pt(
                                                    x = (startPt.x + (curExact.x - dragStartCanvasX)).roundToInt(),
                                                    y = (startPt.y + (curExact.y - dragStartCanvasY)).roundToInt(),
                                                ).clamped()
                                            latestOnPreviewMoveNode(candidateDragStrokeIdx, candidateDragDotIdx, target)
                                            if (isTouch) {
                                                loupeState =
                                                    MagnifierLoupeState(
                                                        focusPt = target,
                                                        placeOnRight =
                                                            shouldPlaceLoupeOnRight(
                                                                pointerX = active.position.x,
                                                                stageWidthPx = stageSizePx,
                                                                currentlyOnRight = loupeState?.placeOnRight,
                                                            ),
                                                    )
                                            }
                                            active.consume()
                                        }
                                    }
                                }

                                if (pressedChanges.isEmpty()) {
                                    endedByRelease = event.type == PointerEventType.Release
                                    break
                                }
                            }

                            if (endedByRelease && !isMultiTouch) {
                                if (isDrawing) {
                                    val stabilized =
                                        stabilizeTouchSamples(
                                            samples = samples,
                                            releaseUptimeMillis = releaseUptime,
                                            isTouch = isTouch,
                                            zoom = latestViewport.zoom,
                                        )
                                    inProgressDots = null
                                    if (stabilized.size >= 2) {
                                        latestOnStrokeCommitted(stabilized)
                                    }
                                } else if (toolAtDown == EditorTool.NODES && isPrimaryAllowed) {
                                    if (isNodeDragging) {
                                        isNodeDragging = false
                                        latestOnCommitNodeDrag()
                                    } else if (!movedBeyondTapSlop) {
                                        when (val hit = pendingNodeHit) {
                                            is NodeEditHit.InsertOnCurve ->
                                                latestOnInsertNodeOnCurve(hit.strokeIndex, hit.insertIndex, hit.point)
                                            is NodeEditHit.OtherStroke ->
                                                latestOnSelectStroke(hit.strokeIndex, null)
                                            NodeEditHit.DeadZone -> Unit
                                            null -> latestOnSelectStroke(null, null)
                                            is NodeEditHit.ExistingNode -> Unit
                                        }
                                    }
                                }
                            } else if (isNodeDragging) {
                                isNodeDragging = false
                                latestOnCancelNodeDrag()
                            }
                        } finally {
                            inProgressDots = null
                            loupeState = null
                            if (isNodeDragging) {
                                latestOnCancelNodeDrag()
                            }
                        }
                    }
                },
    ) {
        Canvas(
            modifier =
                Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = viewport.zoom
                        scaleY = viewport.zoom
                        translationX = viewport.panNormX * size.width
                        translationY = viewport.panNormY * size.height
                    },
        ) {
            drawCalligraphyGuides(guides = guides, guideColor = StudioPalette.GuideSealRed)
            if (cachedGhost != null) {
                drawGhostStroke(ghostGeometry = cachedGhost, reusablePath = reusablePath)
            }
            val highlightIdx = if (activeTool == EditorTool.NODES) selectedStrokeIndex else null
            drawCachedStrokes(
                cachedStrokes = cachedStrokes,
                inkColor = StudioPalette.InkLight,
                reusablePath = reusablePath,
                selectedStrokeIndex = highlightIdx,
                inProgressDots = inProgressDots,
            )
            if (activeTool == EditorTool.NODES && selectedStrokeIndex != null) {
                strokes.getOrNull(selectedStrokeIndex)?.let { selected ->
                    drawStrokeNodes(
                        stroke = selected,
                        selectedNodeIndex = selectedNodeIndex,
                        viewportZoom = viewport.zoom,
                    )
                }
            }
        }

        val activeLoupe = loupeState
        if (activeLoupe != null && activeTool == EditorTool.NODES && isNodeDragActive) {
            MagnifierLoupe(
                loupeState = activeLoupe,
                stageSizePx = stageSizePx,
                viewportZoom = viewport.zoom,
                strokes = strokes,
                cachedStrokes = cachedStrokes,
                selectedStrokeIndex = selectedStrokeIndex,
                selectedNodeIndex = selectedNodeIndex,
                guides = guides,
                modifier =
                    Modifier
                        .align(if (activeLoupe.placeOnRight) Alignment.TopEnd else Alignment.TopStart)
                        .padding(10.dp),
            )
        }
    }
}

private const val SCROLL_ZOOM_BASE: Float = 1.15f
private const val TOUCH_HIT_RADIUS_DP: Float = 24f
private const val MOUSE_HIT_RADIUS_DP: Float = 10f
private const val TOUCH_TAP_SLOP_DP: Float = 8f
private const val MOUSE_TAP_SLOP_DP: Float = 2f
private const val MIN_SCALED_INSERT_CLEARANCE: Double = 2.0
