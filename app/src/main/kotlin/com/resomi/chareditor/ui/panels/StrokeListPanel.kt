package com.resomi.chareditor.ui.panels

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.resomi.chareditor.domain.math.StrokeOrderMath
import com.resomi.chareditor.domain.model.Stroke
import com.resomi.chareditor.ui.editor.CachedStrokeGeometry
import com.resomi.chareditor.ui.editor.StudioPalette
import com.resomi.chareditor.ui.editor.drawAnimatedStrokes
import com.resomi.chareditor.ui.editor.drawCachedStrokes
import com.resomi.chareditor.ui.editor.precomputeStrokeGeometry
import kotlin.math.roundToInt

data class StrokeListCallbacks(
    val onSelectStroke: (Int) -> Unit = {},
    val onToggleVisibility: (Int) -> Unit = {},
    val onShowAllStrokes: () -> Unit = {},
    val onMoveStroke: (fromIndex: Int, toIndex: Int) -> Unit = { _, _ -> },
)

private val COMPACT_HEADER_BUTTON_PADDING = PaddingValues(horizontal = 8.dp, vertical = 2.dp)

/**
 * Stroke List & Order panel: live stroke-order animation preview, ephemeral visibility toggles,
 * tap-to-select highlighting, and vertical drag-to-reorder plus Up/Down controls.
 */
@Composable
fun StrokeListPanel(
    strokes: List<Stroke>,
    selectedStrokeIndices: Set<Int>,
    hiddenStrokeIndices: Set<Int>,
    darkBackground: Boolean,
    enabled: Boolean,
    callbacks: StrokeListCallbacks,
    modifier: Modifier = Modifier,
) {
    val cachedStrokes = remember(strokes) { precomputeStrokeGeometry(strokes) }
    val cachedWeights =
        remember(cachedStrokes) {
            cachedStrokes.map { StrokeOrderMath.segmentLengthWeights(it.segments) }
        }
    val bgColor = if (darkBackground) StudioPalette.PaperDark else StudioPalette.PaperLight
    val inkColor = if (darkBackground) StudioPalette.InkDark else StudioPalette.InkLight
    val borderColor = MaterialTheme.colorScheme.outlineVariant

    var draggingIndex by remember { mutableStateOf<Int?>(null) }
    var dragOffsetY by remember { mutableFloatStateOf(0f) }
    val density = LocalDensity.current
    val defaultRowStepPx = with(density) { 54.dp.toPx() }
    val rowGapPx = with(density) { 6.dp.toPx() }
    var measuredRowStepPx by remember { mutableFloatStateOf(0f) }
    val rowStepPx = if (measuredRowStepPx > 1f) measuredRowStepPx else defaultRowStepPx

    LaunchedEffect(strokes, enabled) {
        draggingIndex = null
        dragOffsetY = 0f
    }

    val latestOnMoveStroke by rememberUpdatedState(callbacks.onMoveStroke)
    val latestRowStepPx by rememberUpdatedState(rowStepPx)

    val dropTargetIndex =
        draggingIndex?.let { startIdx ->
            if (strokes.isEmpty()) {
                null
            } else {
                (startIdx + (dragOffsetY / rowStepPx).roundToInt()).coerceIn(0, strokes.lastIndex)
            }
        }

    Column(
        modifier = modifier.fillMaxSize().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        StrokeOrderAnimationCard(
            cachedStrokes = cachedStrokes,
            cachedWeights = cachedWeights,
            bgColor = bgColor,
            inkColor = inkColor,
            borderColor = borderColor,
        )

        HorizontalDivider()

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Strokes (${strokes.size})",
                style = MaterialTheme.typography.titleSmall,
            )
            if (hiddenStrokeIndices.isNotEmpty()) {
                TextButton(
                    onClick = callbacks.onShowAllStrokes,
                    enabled = enabled,
                    contentPadding = COMPACT_HEADER_BUTTON_PADDING,
                ) {
                    Text("Show All (${hiddenStrokeIndices.size})", style = MaterialTheme.typography.labelSmall)
                }
            }
        }

        if (strokes.isEmpty()) {
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "Draw strokes on the canvas to manage stroke order.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                userScrollEnabled = draggingIndex == null,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(count = strokes.size) { idx ->
                    val stroke = strokes[idx]
                    val geom = cachedStrokes[idx]
                    val isSelected = idx in selectedStrokeIndices
                    val isHidden = idx in hiddenStrokeIndices
                    val isDragging = draggingIndex == idx
                    val isDropTarget = dropTargetIndex == idx && draggingIndex != null && draggingIndex != idx

                    StrokeOrderRow(
                        index = idx,
                        strokeCount = strokes.size,
                        pointCount = stroke.dots.size,
                        geometry = geom,
                        isSelected = isSelected,
                        isHidden = isHidden,
                        isDragging = isDragging,
                        isDropTarget = isDropTarget,
                        dragTranslationY = if (isDragging) dragOffsetY else 0f,
                        enabled = enabled,
                        bgColor = bgColor,
                        inkColor = inkColor,
                        borderColor = borderColor,
                        onMeasureHeight = { heightPx ->
                            if (heightPx > 0) {
                                measuredRowStepPx = heightPx + rowGapPx
                            }
                        },
                        onSelect = { callbacks.onSelectStroke(idx) },
                        onToggleVisibility = { callbacks.onToggleVisibility(idx) },
                        onMoveUp = { callbacks.onMoveStroke(idx, idx - 1) },
                        onMoveDown = { callbacks.onMoveStroke(idx, idx + 1) },
                        onDragStart = {
                            draggingIndex = idx
                            dragOffsetY = 0f
                        },
                        onDragDelta = { deltaY ->
                            if (draggingIndex == idx) {
                                dragOffsetY += deltaY
                            }
                        },
                        onDragEnd = {
                            val startIdx = draggingIndex
                            val offsetY = dragOffsetY
                            if (startIdx == idx) {
                                draggingIndex = null
                                dragOffsetY = 0f
                                if (startIdx in strokes.indices) {
                                    val targetIdx =
                                        (startIdx + (offsetY / latestRowStepPx).roundToInt())
                                            .coerceIn(0, strokes.lastIndex)
                                    if (targetIdx != startIdx) {
                                        latestOnMoveStroke(startIdx, targetIdx)
                                    }
                                }
                            }
                        },
                        onDragCancel = {
                            if (draggingIndex == idx) {
                                draggingIndex = null
                                dragOffsetY = 0f
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun StrokeOrderAnimationCard(
    cachedStrokes: List<CachedStrokeGeometry>,
    cachedWeights: List<DoubleArray>,
    bgColor: Color,
    inkColor: Color,
    borderColor: Color,
) {
    val reusablePath = remember { Path() }
    var isPlaying by remember { mutableStateOf(false) }
    var elapsedMs by remember { mutableLongStateOf(0L) }

    LaunchedEffect(isPlaying, cachedStrokes) {
        elapsedMs = 0L
        if (!isPlaying || cachedStrokes.isEmpty()) {
            isPlaying = false
            return@LaunchedEffect
        }
        val startNanos = withFrameNanos { it }
        while (true) {
            val nowNanos = withFrameNanos { it }
            elapsedMs = ((nowNanos - startNanos) / 1_000_000L).coerceAtLeast(0L)
        }
    }

    // Derived status recomposes only when stroke boundaries change, not on every animation frame.
    val statusText by remember(cachedStrokes.size) {
        derivedStateOf {
            when {
                cachedStrokes.isEmpty() -> "No strokes to animate"
                !isPlaying -> "Stroke Order Preview"
                else -> {
                    val frame = StrokeOrderMath.computeAnimationFrame(cachedStrokes.size, elapsedMs)
                    when {
                        frame.activeStrokeIndex != null ->
                            "Drawing #${frame.activeStrokeIndex + 1} / ${cachedStrokes.size}"
                        frame.completedStrokes < cachedStrokes.size ->
                            "Stroke #${frame.completedStrokes} / ${cachedStrokes.size}"
                        else -> "Completed ${cachedStrokes.size} / ${cachedStrokes.size}"
                    }
                }
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = statusText,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (isPlaying) {
                Button(
                    onClick = { isPlaying = false },
                    contentPadding = COMPACT_HEADER_BUTTON_PADDING,
                ) {
                    Text("Stop", style = MaterialTheme.typography.labelMedium)
                }
            } else {
                OutlinedButton(
                    onClick = { isPlaying = true },
                    enabled = cachedStrokes.isNotEmpty(),
                    contentPadding = COMPACT_HEADER_BUTTON_PADDING,
                ) {
                    Text("Play Order", style = MaterialTheme.typography.labelMedium)
                }
            }
        }

        Canvas(
            modifier =
                Modifier
                    .size(136.dp)
                    .clipToBounds()
                    .background(bgColor)
                    .border(1.dp, borderColor),
        ) {
            if (isPlaying && cachedStrokes.isNotEmpty()) {
                val frame = StrokeOrderMath.computeAnimationFrame(cachedStrokes.size, elapsedMs)
                drawAnimatedStrokes(
                    cachedStrokes = cachedStrokes,
                    frame = frame,
                    inkColor = inkColor,
                    activeStrokeColor = StudioPalette.SelectionAccent,
                    reusablePath = reusablePath,
                    cachedSegmentWeights = cachedWeights,
                )
            } else {
                drawCachedStrokes(
                    cachedStrokes = cachedStrokes,
                    inkColor = inkColor,
                    reusablePath = reusablePath,
                )
            }
        }
    }
}

@Composable
private fun StrokeOrderRow(
    index: Int,
    strokeCount: Int,
    pointCount: Int,
    geometry: CachedStrokeGeometry,
    isSelected: Boolean,
    isHidden: Boolean,
    isDragging: Boolean,
    isDropTarget: Boolean,
    dragTranslationY: Float,
    enabled: Boolean,
    bgColor: Color,
    inkColor: Color,
    borderColor: Color,
    onMeasureHeight: (Int) -> Unit,
    onSelect: () -> Unit,
    onToggleVisibility: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onDragStart: () -> Unit,
    onDragDelta: (Float) -> Unit,
    onDragEnd: () -> Unit,
    onDragCancel: () -> Unit,
) {
    val thumbPath = remember { Path() }
    val latestOnDragStart by rememberUpdatedState(onDragStart)
    val latestOnDragDelta by rememberUpdatedState(onDragDelta)
    val latestOnDragEnd by rememberUpdatedState(onDragEnd)
    val latestOnDragCancel by rememberUpdatedState(onDragCancel)

    val strokeColor = if (isSelected) StudioPalette.SelectionAccent else inkColor
    val cardBorder =
        when {
            isDragging -> BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
            isDropTarget -> BorderStroke(2.dp, StudioPalette.SelectionAccent)
            isSelected -> BorderStroke(1.5.dp, StudioPalette.SelectionAccent)
            else -> BorderStroke(1.dp, borderColor)
        }
    val containerColor =
        when {
            isDragging -> MaterialTheme.colorScheme.secondaryContainer
            isSelected -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
            else -> MaterialTheme.colorScheme.surface
        }

    Surface(
        shape = RoundedCornerShape(8.dp),
        color = containerColor,
        border = cardBorder,
        shadowElevation = if (isDragging) 6.dp else 0.dp,
        modifier =
            Modifier
                .fillMaxWidth()
                .zIndex(if (isDragging) 1f else 0f)
                .graphicsLayer {
                    translationY = dragTranslationY
                }.onSizeChanged { onMeasureHeight(it.height) }
                .clickable(enabled = enabled, onClick = onSelect),
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 6.dp, vertical = 4.dp)
                    .alpha(if (isHidden) 0.55f else 1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Box(
                modifier =
                    Modifier
                        .size(width = 28.dp, height = 38.dp)
                        .pointerInput(index, strokeCount, enabled) {
                            if (!enabled || strokeCount < 2) return@pointerInput
                            try {
                                detectVerticalDragGestures(
                                    onDragStart = { latestOnDragStart() },
                                    onVerticalDrag = { change, dragAmount ->
                                        change.consume()
                                        latestOnDragDelta(dragAmount)
                                    },
                                    onDragEnd = { latestOnDragEnd() },
                                    onDragCancel = { latestOnDragCancel() },
                                )
                            } finally {
                                latestOnDragCancel()
                            }
                        },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "≡",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Canvas(
                modifier =
                    Modifier
                        .size(28.dp)
                        .clipToBounds()
                        .background(bgColor)
                        .border(1.dp, borderColor),
            ) {
                drawCachedStrokes(
                    cachedStrokes = listOf(geometry),
                    inkColor = strokeColor,
                    reusablePath = thumbPath,
                )
            }

            Column(modifier = Modifier.weight(1f).padding(horizontal = 2.dp)) {
                Text(
                    text = "#${index + 1}",
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (isHidden) "$pointCount pts · Hidden" else "$pointCount pts",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            CompactRowAction(
                label = if (isHidden) "Show" else "Hide",
                enabled = enabled,
                minWidth = 42.dp,
                onClick = onToggleVisibility,
            )
            CompactRowAction(
                label = "↑",
                enabled = enabled && index > 0,
                minWidth = 26.dp,
                onClick = onMoveUp,
            )
            CompactRowAction(
                label = "↓",
                enabled = enabled && index < strokeCount - 1,
                minWidth = 26.dp,
                onClick = onMoveDown,
            )
        }
    }
}

@Composable
private fun CompactRowAction(
    label: String,
    enabled: Boolean,
    minWidth: Dp,
    onClick: () -> Unit,
) {
    val contentColor =
        if (enabled) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
        }
    Box(
        modifier =
            Modifier
                .defaultMinSize(minWidth = minWidth, minHeight = 32.dp)
                .clip(RoundedCornerShape(6.dp))
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                .padding(horizontal = 4.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = contentColor,
            maxLines = 1,
            softWrap = false,
        )
    }
}
