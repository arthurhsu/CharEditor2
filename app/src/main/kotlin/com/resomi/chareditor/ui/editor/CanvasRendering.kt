package com.resomi.chareditor.ui.editor

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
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
}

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

    for (geom in cachedStrokes) {
        drawGeometry(geom.segments, geom.singlePoint, scale, inkColor, strokeStyle, reusablePath)
    }
    if (!inProgressDots.isNullOrEmpty()) {
        val liveSegments = SplineMath.computeSegments(inProgressDots)
        val liveSingle = if (liveSegments.isEmpty()) inProgressDots.firstOrNull() else null
        drawGeometry(liveSegments, liveSingle, scale, inProgressColor, strokeStyle, reusablePath)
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
