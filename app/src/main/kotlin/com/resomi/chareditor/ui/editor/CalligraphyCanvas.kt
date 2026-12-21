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
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.unit.dp
import com.resomi.chareditor.domain.model.Pt
import com.resomi.chareditor.domain.model.Stroke
import kotlin.math.pow

/**
 * Square 512x512 calligraphy stage with unified gesture arbitration:
 * - Primary 1-pointer Draw captures historical move samples + zoom-aware touch lift stabilization.
 * - Any >= 2-pointer gesture cancels provisional strokes cleanly and performs centroid-anchored pinch/pan.
 * - Mouse scroll-wheel performs proportional cursor-centered zoom on Android Desktop.
 */
@Composable
fun CalligraphyCanvas(
    strokes: List<Stroke>,
    guides: GuideConfig,
    viewport: CanvasViewport,
    onUpdateViewport: ((CanvasViewport) -> CanvasViewport) -> Unit,
    onStrokeCommitted: (List<Pt>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val latestViewport by rememberUpdatedState(viewport)
    val latestOnUpdateViewport by rememberUpdatedState(onUpdateViewport)
    val latestOnStrokeCommitted by rememberUpdatedState(onStrokeCommitted)

    var stageSizePx by remember { mutableFloatStateOf(0f) }
    var inProgressDots by remember { mutableStateOf<List<Pt>?>(null) }

    val cachedStrokes = remember(strokes) { precomputeStrokeGeometry(strokes) }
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
                }.pointerInput(Unit) {
                    // Unified Draw + 2-finger pinch-zoom/pan arbiter.
                    awaitEachGesture {
                        val firstDown = awaitFirstDown(requireUnconsumed = false)
                        val isTouch = firstDown.type == PointerType.Touch
                        val isAllowedDrawStart =
                            firstDown.type != PointerType.Mouse || currentEvent.buttons.isPrimaryPressed

                        val samples = mutableListOf<TimedTouchSample>()
                        var isDrawing = isAllowedDrawStart && stageSizePx > 0f
                        var isMultiTouch = false
                        var releaseUptime = firstDown.uptimeMillis

                        try {
                            if (isDrawing) {
                                val startPt =
                                    latestViewport.screenToCanvasPt(
                                        firstDown.position.x,
                                        firstDown.position.y,
                                        stageSizePx,
                                    )
                                samples.add(TimedTouchSample(startPt, firstDown.uptimeMillis))
                                inProgressDots = listOf(startPt)
                            }

                            while (true) {
                                val event = awaitPointerEvent()
                                val pressedChanges = event.changes.filter { it.pressed }

                                if (pressedChanges.size >= 2) {
                                    // Cancel any provisional 1-finger stroke immediately on 2nd finger down.
                                    if (isDrawing) {
                                        isDrawing = false
                                        samples.clear()
                                        inProgressDots = null
                                    }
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
                                    // Consume remaining single-finger trailing events after pinch-zoom.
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
                                }

                                if (pressedChanges.isEmpty()) break
                            }

                            if (isDrawing && !isMultiTouch) {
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
                            }
                        } finally {
                            inProgressDots = null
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
            drawCachedStrokes(
                cachedStrokes = cachedStrokes,
                inkColor = StudioPalette.InkLight,
                reusablePath = reusablePath,
                inProgressDots = inProgressDots,
            )
        }
    }
}

private const val SCROLL_ZOOM_BASE: Float = 1.15f
