package com.resomi.chareditor.ui.editor

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.resomi.chareditor.domain.math.BoundingBox
import com.resomi.chareditor.domain.math.CubicSegment
import com.resomi.chareditor.domain.math.SplineMath
import com.resomi.chareditor.domain.math.StrokeAnimationFrame
import com.resomi.chareditor.domain.math.StrokeOrderMath
import com.resomi.chareditor.domain.model.CanvasSpec
import com.resomi.chareditor.domain.model.Pt
import com.resomi.chareditor.domain.model.Stroke
import kotlin.math.roundToInt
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
    val SafestPruneRing: Color = Color(0xFFD9822B)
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
    selectedStrokeIndices: Set<Int> = emptySet(),
    hiddenStrokeIndices: Set<Int> = emptySet(),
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
        if (idx in hiddenStrokeIndices) continue
        val geom = cachedStrokes[idx]
        val color = if (idx in selectedStrokeIndices) selectedStrokeColor else inkColor
        drawGeometry(geom.segments, geom.singlePoint, scale, color, strokeStyle, reusablePath)
    }
    if (!inProgressDots.isNullOrEmpty()) {
        val liveSegments = SplineMath.computeSegments(inProgressDots)
        val liveSingle = if (liveSegments.isEmpty()) inProgressDots.firstOrNull() else null
        drawGeometry(liveSegments, liveSingle, scale, inProgressColor, strokeStyle, reusablePath)
    }
}

/**
 * Draws a stroke-order animation frame: completed strokes in full and the active stroke partially
 * swept along its arc-length-weighted cubic Bezier segments.
 */
fun DrawScope.drawAnimatedStrokes(
    cachedStrokes: List<CachedStrokeGeometry>,
    frame: StrokeAnimationFrame,
    inkColor: Color,
    activeStrokeColor: Color,
    reusablePath: Path,
    strokeWidthCanvasUnits: Float = CanvasSpec.DEFAULT_STROKE_WIDTH,
    cachedSegmentWeights: List<DoubleArray>? = null,
) {
    val scale = size.minDimension / CanvasSpec.GRID_SIZE.toFloat()
    if (scale <= 0f || cachedStrokes.isEmpty()) return

    val strokeStyle =
        ComposeStroke(
            width = strokeWidthCanvasUnits * scale,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round,
        )

    val completedLimit = frame.completedStrokes.coerceIn(0, cachedStrokes.size)
    for (idx in 0 until completedLimit) {
        val geom = cachedStrokes[idx]
        drawGeometry(geom.segments, geom.singlePoint, scale, inkColor, strokeStyle, reusablePath)
    }

    val activeIdx = frame.activeStrokeIndex ?: return
    val geom = cachedStrokes.getOrNull(activeIdx) ?: return
    val progress = frame.activeStrokeProgress.coerceIn(0f, 1f)
    if (progress <= 0f) return

    if (geom.segments.isEmpty()) {
        drawGeometry(geom.segments, geom.singlePoint, scale, activeStrokeColor, strokeStyle, reusablePath)
        return
    }
    val weights =
        cachedSegmentWeights?.getOrNull(activeIdx)?.takeIf { it.size == geom.segments.size }
            ?: StrokeOrderMath.segmentLengthWeights(geom.segments)
    val totalWeight = weights.sum()
    if (totalWeight <= 0.0) return
    val targetDist = progress.toDouble() * totalWeight

    reusablePath.reset()
    val first = geom.segments.first()
    reusablePath.moveTo((first.x1 * scale).toFloat(), (first.y1 * scale).toFloat())
    var accum = 0.0
    for (i in geom.segments.indices) {
        val seg = geom.segments[i]
        val w = weights[i]
        if (accum + w <= targetDist) {
            reusablePath.cubicTo(
                (seg.cx1 * scale).toFloat(),
                (seg.cy1 * scale).toFloat(),
                (seg.cx2 * scale).toFloat(),
                (seg.cy2 * scale).toFloat(),
                (seg.x2 * scale).toFloat(),
                (seg.y2 * scale).toFloat(),
            )
            accum += w
        } else {
            val localT = ((targetDist - accum) / w).coerceIn(0.0, 1.0)
            if (localT > 0.0) {
                val prefix = StrokeOrderMath.splitCubicPrefix(seg, localT)
                reusablePath.cubicTo(
                    (prefix.cx1 * scale).toFloat(),
                    (prefix.cy1 * scale).toFloat(),
                    (prefix.cx2 * scale).toFloat(),
                    (prefix.cy2 * scale).toFloat(),
                    (prefix.x2 * scale).toFloat(),
                    (prefix.y2 * scale).toFloat(),
                )
            }
            break
        }
    }
    drawPath(path = reusablePath, color = activeStrokeColor, style = strokeStyle)
}

/**
 * Draws the Select/Transform bounding box, corner/edge scale handles, and top rotation handle.
 */
fun DrawScope.drawTransformOverlay(
    bounds: BoundingBox,
    viewportZoom: Float,
) {
    val scale = size.minDimension / CanvasSpec.GRID_SIZE.toFloat()
    if (scale <= 0f) return
    val zoom = viewportZoom.coerceAtLeast(1f)
    val lineWidth = (1.6f * scale / zoom).coerceAtLeast(1f / zoom)
    val handleHalf = (5.5f * scale / zoom).coerceAtLeast(3f / zoom)
    val rotateOffset = SelectTransformMath.rotateHandleOffset(zoom)

    val left = bounds.minX * scale
    val top = bounds.minY * scale
    val right = bounds.maxX * scale
    val bottom = bounds.maxY * scale
    val boxW = (right - left).coerceAtLeast(1f)
    val boxH = (bottom - top).coerceAtLeast(1f)

    val dash = PathEffect.dashPathEffect(floatArrayOf(6f * lineWidth, 4f * lineWidth), 0f)
    drawRect(
        color = StudioPalette.SelectionAccent,
        topLeft = Offset(left, top),
        size = Size(boxW, boxH),
        style = ComposeStroke(width = lineWidth, pathEffect = dash),
    )

    // Adaptive rotation handle + stem (suppressed on 1-point strokes, flipped below when top clips).
    if (SelectTransformMath.hasRotateHandle(bounds)) {
        val rot = SelectTransformMath.rotateHandlePlacement(bounds, rotateOffset)
        val stemStart = Offset((rot.stemAnchorX * scale).toFloat(), (rot.stemAnchorY * scale).toFloat())
        val rotOffset = Offset((rot.handleX * scale).toFloat(), (rot.handleY * scale).toFloat())
        drawLine(
            color = StudioPalette.SelectionAccent,
            start = stemStart,
            end = rotOffset,
            strokeWidth = lineWidth,
        )
        drawCircle(color = StudioPalette.NodeFill, radius = handleHalf * 1.15f, center = rotOffset)
        drawCircle(
            color = StudioPalette.SelectionAccent,
            radius = handleHalf * 1.15f,
            center = rotOffset,
            style = ComposeStroke(width = lineWidth * 1.3f),
        )
    }

    // Active non-degenerate corner and edge scale handles.
    val handleSize = Size(handleHalf * 2f, handleHalf * 2f)
    for ((_, pos) in SelectTransformMath.activeScaleHandlePositions(bounds)) {
        val hx = (pos.first * scale).toFloat()
        val hy = (pos.second * scale).toFloat()
        val topLeft = Offset(hx - handleHalf, hy - handleHalf)
        drawRect(color = StudioPalette.NodeFill, topLeft = topLeft, size = handleSize)
        drawRect(
            color = StudioPalette.SelectionAccent,
            topLeft = topLeft,
            size = handleSize,
            style = ComposeStroke(width = lineWidth * 1.3f),
        )
    }
}

/**
 * Draws a dashed translucent marquee rectangle while drag-lassoing strokes in Select mode.
 */
fun DrawScope.drawSelectionLasso(
    rect: CanvasRect,
    viewportZoom: Float,
) {
    val scale = size.minDimension / CanvasSpec.GRID_SIZE.toFloat()
    if (scale <= 0f) return
    val zoom = viewportZoom.coerceAtLeast(1f)
    val lineWidth = (1.5f * scale / zoom).coerceAtLeast(1f / zoom)
    val left = (rect.left * scale).toFloat()
    val top = (rect.top * scale).toFloat()
    val width = ((rect.right - rect.left) * scale).toFloat().coerceAtLeast(1f / zoom)
    val height = ((rect.bottom - rect.top) * scale).toFloat().coerceAtLeast(1f / zoom)

    drawRect(
        color = StudioPalette.SelectionAccent.copy(alpha = 0.14f),
        topLeft = Offset(left, top),
        size = Size(width, height),
    )
    val dash = PathEffect.dashPathEffect(floatArrayOf(5f * lineWidth, 4f * lineWidth), 0f)
    drawRect(
        color = StudioPalette.SelectionAccent,
        topLeft = Offset(left, top),
        size = Size(width, height),
        style = ComposeStroke(width = lineWidth, pathEffect = dash),
    )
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
    safestPruneNodeIndex: Int? = null,
) {
    val scale = size.minDimension / CanvasSpec.GRID_SIZE.toFloat()
    if (scale <= 0f) return
    val zoom = viewportZoom.coerceAtLeast(1f)
    val baseRadius = (6.5f * scale / zoom).coerceAtLeast(3f / zoom)
    val borderWidth = (2.2f * scale / zoom).coerceAtLeast(1f / zoom)

    if (safestPruneNodeIndex != null && safestPruneNodeIndex in stroke.dots.indices) {
        val safePt = stroke.dots[safestPruneNodeIndex]
        val safeCenter = Offset(safePt.x * scale, safePt.y * scale)
        val haloRadius = baseRadius * 1.85f
        val dash = PathEffect.dashPathEffect(floatArrayOf(4f * borderWidth, 2.5f * borderWidth), 0f)
        drawCircle(
            color = StudioPalette.SafestPruneRing.copy(alpha = 0.22f),
            radius = haloRadius,
            center = safeCenter,
        )
        drawCircle(
            color = StudioPalette.SafestPruneRing,
            radius = haloRadius,
            center = safeCenter,
            style = ComposeStroke(width = borderWidth * 1.1f, pathEffect = dash),
        )
    }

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

/**
 * Draws zoom-compensated key control-point markers on all visible strokes when the user enables
 * the Points overlay toggle. [skipStrokeIndex] avoids double-drawing the active stroke in Nodes mode.
 */
fun DrawScope.drawAllStrokeKeyPoints(
    strokes: List<Stroke>,
    hiddenStrokeIndices: Set<Int>,
    selectedStrokeIndices: Set<Int>,
    viewportZoom: Float,
    skipStrokeIndex: Int? = null,
) {
    val scale = size.minDimension / CanvasSpec.GRID_SIZE.toFloat()
    if (scale <= 0f) return
    val zoom = if (viewportZoom.isFinite()) viewportZoom.coerceAtLeast(1f) else 1f
    val radius = (4.8f * scale / zoom).coerceAtLeast(2.4f / zoom)
    val borderWidth = (1.8f * scale / zoom).coerceAtLeast(1f / zoom)
    val borderStyle = ComposeStroke(width = borderWidth)

    // Draw unselected strokes first so selected-stroke key points remain on top at overlaps.
    for (pass in 0..1) {
        val drawSelectedPass = pass == 1
        val ringColor = if (drawSelectedPass) StudioPalette.SelectionAccent else StudioPalette.GuideSealRed
        for (idx in strokes.indices) {
            if (idx in hiddenStrokeIndices || idx == skipStrokeIndex) continue
            if ((idx in selectedStrokeIndices) != drawSelectedPass) continue
            for (pt in strokes[idx].dots) {
                val center = Offset(pt.x * scale, pt.y * scale)
                drawCircle(color = StudioPalette.NodeFill, radius = radius, center = center)
                drawCircle(color = ringColor, radius = radius, center = center, style = borderStyle)
            }
        }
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

/**
 * Creates a reusable Android Paint configured for rendering a centered CJK system-font underlay glyph.
 */
fun createUnderlayFontPaint(): Paint =
    Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.SERIF
    }

/**
 * Draws the reference underlay tracing layer (system-font character or local photo) behind guides and strokes.
 */
fun DrawScope.drawReferenceUnderlay(
    characterText: String,
    underlay: UnderlayConfig,
    photoBitmap: ImageBitmap?,
    reusableFontPaint: Paint,
    reusableFontMetrics: Paint.FontMetrics = Paint.FontMetrics(),
) {
    val side = size.minDimension
    if (side <= 0f || underlay.mode == UnderlayMode.NONE) return
    val clamped = underlay.clamped()
    val pxPerCanvasUnit = side / CanvasSpec.GRID_SIZE.toFloat()
    val centerX = side / 2f + clamped.offsetX * pxPerCanvasUnit
    val centerY = side / 2f + clamped.offsetY * pxPerCanvasUnit

    when (clamped.mode) {
        UnderlayMode.NONE -> Unit
        UnderlayMode.SYSTEM_FONT -> {
            if (characterText.isEmpty()) return
            reusableFontPaint.color = StudioPalette.InkLight.toArgb()
            reusableFontPaint.alpha = (clamped.opacity * 255f).roundToInt().coerceIn(0, 255)
            reusableFontPaint.textSize = side * clamped.scale
            reusableFontPaint.getFontMetrics(reusableFontMetrics)
            val baselineY = centerY - (reusableFontMetrics.ascent + reusableFontMetrics.descent) / 2f
            drawIntoCanvas { canvas ->
                canvas.nativeCanvas.drawText(characterText, centerX, baselineY, reusableFontPaint)
            }
        }
        UnderlayMode.PHOTO -> {
            val bmp = photoBitmap ?: return
            if (bmp.width <= 0 || bmp.height <= 0) return
            val fitScale = minOf(side / bmp.width.toFloat(), side / bmp.height.toFloat()) * clamped.scale
            val dstW = (bmp.width * fitScale).roundToInt().coerceAtLeast(1)
            val dstH = (bmp.height * fitScale).roundToInt().coerceAtLeast(1)
            val dstX = (centerX - dstW / 2f).roundToInt()
            val dstY = (centerY - dstH / 2f).roundToInt()
            drawImage(
                image = bmp,
                dstOffset = IntOffset(dstX, dstY),
                dstSize = IntSize(dstW, dstH),
                alpha = clamped.opacity,
            )
        }
    }
}
