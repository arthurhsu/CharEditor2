package com.resomi.chareditor.ui.editor

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import com.resomi.chareditor.domain.math.CubicSegment
import com.resomi.chareditor.domain.math.SplineMath
import com.resomi.chareditor.domain.model.CanvasSpec
import com.resomi.chareditor.domain.model.Pt
import com.resomi.chareditor.domain.model.Stroke
import androidx.compose.ui.graphics.drawscope.Stroke as ComposeStroke

object StudioPalette {
    val PaperLight: Color = Color(0xFFFDFBF6)
    val InkLight: Color = Color(0xFF152532)
    val PaperDark: Color = Color(0xFF161A1E)
    val InkDark: Color = Color(0xFFF2EFE9)
    val GuideSealRed: Color = Color(0xFF8C2D2D)
    val SelectionAccent: Color = Color(0xFF1E6FA8)
    val NodeFill: Color = Color(0xFFFFFFFF)
    val NodeSelectedFill: Color = Color(0xFFD94A38)
    val GhostCurve: Color = Color(0x558C2D2D)
}

private val CONCENTRIC_RATIOS = floatArrayOf(0.50f, 0.75f, 0.80f, 0.90f, 1.00f)

data class CachedStrokeGeometry(
    val segments: List<CubicSegment>,
    val singlePoint: Pt?,
)

fun precomputeStrokeGeometry(strokes: List<Stroke>): List<CachedStrokeGeometry> =
    strokes.map { stroke ->
        val segments = SplineMath.computeSegments(stroke.dots)
        CachedStrokeGeometry(
            segments = segments,
            singlePoint = if (segments.isEmpty()) stroke.dots.firstOrNull() else null,
        )
    }

/**
 * Shared WYSIWYG cubic Bezier stroke renderer matching v1 CanvasSpec constants.
 */
fun DrawScope.drawCachedStrokes(
    cachedStrokes: List<CachedStrokeGeometry>,
    inkColor: Color,
    reusablePath: Path,
    strokeWidthCanvasUnits: Float = CanvasSpec.DEFAULT_STROKE_WIDTH,
    selectedStrokeIndex: Int? = null,
    selectedStrokeColor: Color = StudioPalette.SelectionAccent,
    inProgressDots: List<Pt>? = null,
    inProgressColor: Color = inkColor.copy(alpha = 0.7f),
) {
    val scale = size.minDimension / CanvasSpec.GRID_SIZE.toFloat()
    if (scale <= 0f) return

    val strokeStyle =
        ComposeStroke(
            width = strokeWidthCanvasUnits * scale,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round,
        )

    for (idx in cachedStrokes.indices) {
        val geom = cachedStrokes[idx]
        val color = if (idx == selectedStrokeIndex) selectedStrokeColor else inkColor
        drawGeometry(geom.segments, geom.singlePoint, scale, color, strokeStyle, reusablePath)
    }
    if (!inProgressDots.isNullOrEmpty()) {
        val liveSegments = SplineMath.computeSegments(inProgressDots)
        val liveSingle = if (liveSegments.isEmpty()) inProgressDots.firstOrNull() else null
        drawGeometry(liveSegments, liveSingle, scale, inProgressColor, strokeStyle, reusablePath)
    }
}

/**
 * Draws a precomputed faint ghost baseline curve while scrubbing the Simplify tolerance slider.
 */
fun DrawScope.drawGhostStroke(
    ghostGeometry: CachedStrokeGeometry,
    reusablePath: Path,
    strokeWidthCanvasUnits: Float = CanvasSpec.DEFAULT_STROKE_WIDTH,
) {
    val scale = size.minDimension / CanvasSpec.GRID_SIZE.toFloat()
    if (scale <= 0f) return
    val style =
        ComposeStroke(
            width = strokeWidthCanvasUnits * scale,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round,
        )
    drawGeometry(ghostGeometry.segments, ghostGeometry.singlePoint, scale, StudioPalette.GhostCurve, style, reusablePath)
}

/**
 * Draws zoom-compensated node handles on [stroke] in Node Edit mode.
 */
fun DrawScope.drawStrokeNodes(
    stroke: Stroke,
    selectedNodeIndex: Int?,
    viewportZoom: Float,
) {
    val scale = size.minDimension / CanvasSpec.GRID_SIZE.toFloat()
    if (scale <= 0f) return
    val zoom = viewportZoom.coerceAtLeast(1f)
    val baseRadius = (6.5f * scale / zoom).coerceAtLeast(3f / zoom)
    val borderWidth = (2.2f * scale / zoom).coerceAtLeast(1f / zoom)

    // Draw unselected nodes first, then the selected node last so it is never occluded.
    for (i in stroke.dots.indices) {
        if (i == selectedNodeIndex) continue
        val pt = stroke.dots[i]
        val center = Offset(pt.x * scale, pt.y * scale)
        drawCircle(color = StudioPalette.NodeFill, radius = baseRadius, center = center)
        drawCircle(
            color = StudioPalette.SelectionAccent,
            radius = baseRadius,
            center = center,
            style = ComposeStroke(width = borderWidth),
        )
    }
    if (selectedNodeIndex != null && selectedNodeIndex in stroke.dots.indices) {
        val pt = stroke.dots[selectedNodeIndex]
        val center = Offset(pt.x * scale, pt.y * scale)
        val radius = baseRadius * 1.3f
        drawCircle(color = StudioPalette.NodeSelectedFill, radius = radius, center = center)
        drawCircle(
            color = StudioPalette.NodeFill,
            radius = radius,
            center = center,
            style = ComposeStroke(width = borderWidth),
        )
    }
}

private fun DrawScope.drawGeometry(
    segments: List<CubicSegment>,
    singlePoint: Pt?,
    scale: Float,
    color: Color,
    strokeStyle: ComposeStroke,
    reusablePath: Path,
) {
    if (segments.isEmpty()) {
        val pt = singlePoint ?: return
        drawCircle(
            color = color,
            radius = strokeStyle.width / 2f,
            center = Offset(pt.x * scale, pt.y * scale),
        )
        return
    }
    reusablePath.reset()
    val first = segments.first()
    reusablePath.moveTo((first.x1 * scale).toFloat(), (first.y1 * scale).toFloat())
    for (seg in segments) {
        reusablePath.cubicTo(
            (seg.cx1 * scale).toFloat(),
            (seg.cy1 * scale).toFloat(),
            (seg.cx2 * scale).toFloat(),
            (seg.cy2 * scale).toFloat(),
            (seg.x2 * scale).toFloat(),
            (seg.y2 * scale).toFloat(),
        )
    }
    drawPath(path = reusablePath, color = color, style = strokeStyle)
}

/**
 * Draws configurable calligraphy guides (concentric boxes, Mi-Zi-Ge, Jiu-Gong-Ge) on a square canvas.
 */
fun DrawScope.drawCalligraphyGuides(
    guides: GuideConfig,
    guideColor: Color,
) {
    val side = size.minDimension
    if (side <= 0f) return
    val baseColor = guideColor.copy(alpha = guides.opacity.coerceIn(0.05f, 1f))
    val thinWidth = (side / CanvasSpec.GRID_SIZE.toFloat()).coerceAtLeast(1f)
    val dashed = PathEffect.dashPathEffect(floatArrayOf(8f * thinWidth, 6f * thinWidth), 0f)

    if (guides.showConcentricBoxes) {
        for (ratio in CONCENTRIC_RATIOS) {
            val boxSide = side * ratio
            val inset = (side - boxSide) / 2f
            val isOuter = ratio == 1.00f
            drawRect(
                color = if (isOuter) baseColor else baseColor.copy(alpha = baseColor.alpha * 0.7f),
                topLeft = Offset(inset, inset),
                size = Size(boxSide, boxSide),
                style =
                    ComposeStroke(
                        width = if (isOuter) thinWidth * 1.5f else thinWidth,
                        pathEffect = if (isOuter) null else dashed,
                    ),
            )
        }
    } else {
        drawRect(
            color = baseColor,
            topLeft = Offset.Zero,
            size = Size(side, side),
            style = ComposeStroke(width = thinWidth * 1.5f),
        )
    }

    if (guides.showMiZiGe) {
        val mid = side / 2f
        drawLine(baseColor, Offset(mid, 0f), Offset(mid, side), strokeWidth = thinWidth, pathEffect = dashed)
        drawLine(baseColor, Offset(0f, mid), Offset(side, mid), strokeWidth = thinWidth, pathEffect = dashed)
        val diagColor = baseColor.copy(alpha = baseColor.alpha * 0.65f)
        drawLine(diagColor, Offset(0f, 0f), Offset(side, side), strokeWidth = thinWidth, pathEffect = dashed)
        drawLine(diagColor, Offset(side, 0f), Offset(0f, side), strokeWidth = thinWidth, pathEffect = dashed)
    }

    if (guides.showJiuGongGe) {
        val oneThird = side / 3f
        val twoThirds = side * 2f / 3f
        drawLine(baseColor, Offset(oneThird, 0f), Offset(oneThird, side), strokeWidth = thinWidth, pathEffect = dashed)
        drawLine(baseColor, Offset(twoThirds, 0f), Offset(twoThirds, side), strokeWidth = thinWidth, pathEffect = dashed)
        drawLine(baseColor, Offset(0f, oneThird), Offset(side, oneThird), strokeWidth = thinWidth, pathEffect = dashed)
        drawLine(baseColor, Offset(0f, twoThirds), Offset(side, twoThirds), strokeWidth = thinWidth, pathEffect = dashed)
    }
}
