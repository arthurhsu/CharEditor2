package com.resomi.chareditor.ui.editor

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.dp
import com.resomi.chareditor.domain.model.Pt
import com.resomi.chareditor.domain.model.Stroke

/**
 * Square 512x512 calligraphy stage supporting primary 1-pointer finger/mouse drawing
 * with historical move sampling and touch lift stabilization.
 */
@Composable
fun CalligraphyCanvas(
    strokes: List<Stroke>,
    onStrokeCommitted: (List<Pt>) -> Unit,
    modifier: Modifier = Modifier,
) {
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
                    awaitEachGesture {
                        val firstDown = awaitFirstDown(requireUnconsumed = false)
                        val isTouch = firstDown.type == PointerType.Touch
                        val isAllowedDrawStart =
                            firstDown.type != PointerType.Mouse || currentEvent.buttons.isPrimaryPressed

                        val samples = mutableListOf<TimedTouchSample>()
                        var isDrawing = isAllowedDrawStart && stageSizePx > 0f
                        var releaseUptime = firstDown.uptimeMillis

                        try {
                            if (isDrawing) {
                                val startPt = screenToCanvasPt(firstDown.position.x, firstDown.position.y, stageSizePx)
                                samples.add(TimedTouchSample(startPt, firstDown.uptimeMillis))
                                inProgressDots = listOf(startPt)
                            }

                            while (true) {
                                val event = awaitPointerEvent()
                                val pressedChanges = event.changes.filter { it.pressed }

                                if (pressedChanges.size >= 2) {
                                    if (isDrawing) {
                                        isDrawing = false
                                        samples.clear()
                                        inProgressDots = null
                                    }
                                    event.changes.forEach { it.consume() }
                                } else if (isDrawing && stageSizePx > 0f) {
                                    val active = event.changes.firstOrNull { it.id == firstDown.id }
                                    if (active != null) {
                                        releaseUptime = active.uptimeMillis
                                        val side = stageSizePx
                                        for (hist in active.historical) {
                                            val hPt = screenToCanvasPt(hist.position.x, hist.position.y, side)
                                            if (samples.isEmpty() || samples.last().pt != hPt) {
                                                samples.add(TimedTouchSample(hPt, hist.uptimeMillis))
                                            }
                                        }
                                        val pt = screenToCanvasPt(active.position.x, active.position.y, side)
                                        if (samples.isEmpty() || samples.last().pt != pt) {
                                            samples.add(TimedTouchSample(pt, active.uptimeMillis))
                                        }
                                        inProgressDots = samples.map { it.pt }
                                        active.consume()
                                    }
                                }

                                if (pressedChanges.isEmpty()) break
                            }

                            if (isDrawing) {
                                val stabilized =
                                    stabilizeTouchSamples(
                                        samples = samples,
                                        releaseUptimeMillis = releaseUptime,
                                        isTouch = isTouch,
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
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawCachedStrokes(
                cachedStrokes = cachedStrokes,
                inkColor = StudioPalette.InkLight,
                reusablePath = reusablePath,
                inProgressDots = inProgressDots,
            )
        }
    }
}
