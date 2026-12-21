package com.resomi.chareditor.ui.editor

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.unit.dp
import com.resomi.chareditor.domain.model.CanvasSpec
import com.resomi.chareditor.domain.model.Pt
import com.resomi.chareditor.domain.model.Stroke

data class MagnifierLoupeState(
    val focusPt: Pt,
    val placeOnRight: Boolean,
)

/**
 * Places the touch loupe in the top corner opposite the fingertip with a 40%..60% centerline
 * hysteresis deadband so aligning along the vertical Mi-Zi-Ge axis never flickers.
 */
fun shouldPlaceLoupeOnRight(
    pointerX: Float,
    stageWidthPx: Float,
    currentlyOnRight: Boolean? = null,
): Boolean {
    if (!pointerX.isFinite() || !stageWidthPx.isFinite() || stageWidthPx <= 0f) {
        return currentlyOnRight ?: true
    }
    val ratio = pointerX / stageWidthPx
    return when (currentlyOnRight) {
        true -> ratio <= LOUPE_FLIP_TO_LEFT_RATIO
        false -> ratio < LOUPE_FLIP_TO_RIGHT_RATIO
        null -> ratio < 0.50f
    }
}

/**
 * Computes the loupe's internal scale factor so it truly magnifies by [LOUPE_RELATIVE_MAGNIFICATION]
 * relative to the live [stageSizePx] at [viewportZoom], capped to keep local stroke context visible.
 */
fun computeLoupeMagnification(
    stageSizePx: Float,
    loupeSizePx: Float,
    viewportZoom: Float,
): Float {
    if (!stageSizePx.isFinite() || stageSizePx <= 0f || !loupeSizePx.isFinite() || loupeSizePx <= 0f) {
        return LOUPE_MIN_MAGNIFICATION
    }
    val safeZoom = if (viewportZoom.isFinite()) viewportZoom.coerceIn(CanvasViewport.MIN_ZOOM, CanvasViewport.MAX_ZOOM) else 1f
    val target = (stageSizePx / loupeSizePx) * safeZoom * LOUPE_RELATIVE_MAGNIFICATION
    return target.coerceIn(LOUPE_MIN_MAGNIFICATION, LOUPE_MAX_MAGNIFICATION)
}

/**
 * Computes canvas-draw translation so [focusPt] maps to the exact center of a square loupe of [loupeSizePx]
 * magnified by [magnification] relative to the full 512x512 grid.
 */
fun computeLoupeTranslation(
    focusPt: Pt,
    loupeSizePx: Float,
    magnification: Float,
): Pair<Float, Float> {
    if (!loupeSizePx.isFinite() || loupeSizePx <= 0f || !magnification.isFinite() || magnification <= 0f) {
        return 0f to 0f
    }
    val pxPerCanvasUnit = (loupeSizePx / CanvasSpec.GRID_SIZE.toFloat()) * magnification
    val half = loupeSizePx / 2f
    return (half - focusPt.x * pxPerCanvasUnit) to (half - focusPt.y * pxPerCanvasUnit)
}

/**
 * Floating magnified preview shown in the opposite top corner during touch node drags
 * (suppressed for Mouse/Trackpad pointers on Android Desktop).
 */
@Composable
fun MagnifierLoupe(
    loupeState: MagnifierLoupeState,
    stageSizePx: Float,
    viewportZoom: Float,
    strokes: List<Stroke>,
    cachedStrokes: List<CachedStrokeGeometry>,
    selectedStrokeIndex: Int?,
    selectedNodeIndex: Int?,
    guides: GuideConfig,
    modifier: Modifier = Modifier,
    showStrokePoints: Boolean = false,
    hiddenStrokeIndices: Set<Int> = emptySet(),
) {
    val reusablePath = remember { Path() }
    val shape = RoundedCornerShape(14.dp)
    val borderColor = MaterialTheme.colorScheme.primary

    Surface(
        modifier = modifier.size(128.dp),
        shape = shape,
        color = StudioPalette.PaperLight,
        border = BorderStroke(2.dp, borderColor),
        shadowElevation = 6.dp,
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val side = size.minDimension
                val mag = computeLoupeMagnification(stageSizePx, side, viewportZoom)
                val (tx, ty) = computeLoupeTranslation(loupeState.focusPt, side, mag)
                val nodeZoomComp = (mag / LOUPE_NODE_HANDLE_BOOST).coerceAtLeast(1f)
                withTransform(
                    transformBlock = {
                        translate(left = tx, top = ty)
                        scale(scaleX = mag, scaleY = mag, pivot = Offset.Zero)
                    },
                ) {
                    drawCalligraphyGuides(guides = guides, guideColor = StudioPalette.GuideSealRed)
                    drawCachedStrokes(
                        cachedStrokes = cachedStrokes,
                        inkColor = StudioPalette.InkLight,
                        reusablePath = reusablePath,
                        selectedStrokeIndices = if (selectedStrokeIndex != null) setOf(selectedStrokeIndex) else emptySet(),
                        hiddenStrokeIndices = hiddenStrokeIndices,
                    )
                    if (showStrokePoints) {
                        drawAllStrokeKeyPoints(
                            strokes = strokes,
                            hiddenStrokeIndices = hiddenStrokeIndices,
                            selectedStrokeIndices =
                                if (selectedStrokeIndex != null) setOf(selectedStrokeIndex) else emptySet(),
                            viewportZoom = nodeZoomComp,
                            skipStrokeIndex = selectedStrokeIndex,
                        )
                    }
                    if (selectedStrokeIndex != null && selectedStrokeIndex !in hiddenStrokeIndices) {
                        strokes.getOrNull(selectedStrokeIndex)?.let { selected ->
                            drawStrokeNodes(
                                stroke = selected,
                                selectedNodeIndex = selectedNodeIndex,
                                viewportZoom = nodeZoomComp,
                            )
                        }
                    }
                }

                // Subtle center crosshair over the exact node coordinate.
                val center = side / 2f
                val arm = 10.dp.toPx()
                val crosshairColor = StudioPalette.GuideSealRed.copy(alpha = 0.55f)
                drawLine(crosshairColor, Offset(center - arm, center), Offset(center + arm, center), strokeWidth = 1.dp.toPx())
                drawLine(crosshairColor, Offset(center, center - arm), Offset(center, center + arm), strokeWidth = 1.dp.toPx())
            }

            Text(
                text = "${loupeState.focusPt.x}, ${loupeState.focusPt.y}",
                style = MaterialTheme.typography.labelSmall,
                color = StudioPalette.InkLight,
                modifier =
                    Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 4.dp)
                        .background(
                            color = StudioPalette.PaperLight.copy(alpha = 0.90f),
                            shape = RoundedCornerShape(4.dp),
                        ).padding(horizontal = 4.dp, vertical = 1.dp),
            )
        }
    }
}

private const val LOUPE_RELATIVE_MAGNIFICATION: Float = 2.0f
private const val LOUPE_MIN_MAGNIFICATION: Float = 4.0f
private const val LOUPE_MAX_MAGNIFICATION: Float = 20.0f
private const val LOUPE_NODE_HANDLE_BOOST: Float = 2.8f
private const val LOUPE_FLIP_TO_LEFT_RATIO: Float = 0.60f
private const val LOUPE_FLIP_TO_RIGHT_RATIO: Float = 0.40f
