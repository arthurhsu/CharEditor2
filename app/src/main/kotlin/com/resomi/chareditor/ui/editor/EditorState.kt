package com.resomi.chareditor.ui.editor

import com.resomi.chareditor.data.local.DraftEntity
import com.resomi.chareditor.domain.history.EditorSnapshot
import com.resomi.chareditor.domain.history.UndoRedoHistory
import com.resomi.chareditor.domain.model.CanvasSpec
import com.resomi.chareditor.domain.model.CharStatus
import com.resomi.chareditor.domain.model.Character
import com.resomi.chareditor.domain.model.Glyph
import com.resomi.chareditor.domain.model.Pt
import kotlin.math.hypot
import kotlin.math.roundToInt

data class GuideConfig(
    val showMiZiGe: Boolean = true,
    val showJiuGongGe: Boolean = false,
    val showConcentricBoxes: Boolean = true,
    val opacity: Float = 0.35f,
)

/**
 * Viewport zoom (1x..6x) and stage-normalized pan offset (`panPx = panNorm * stageSizePx`).
 * Storing normalized pan keeps the visible region stable across Android Desktop window resizes.
 */
data class CanvasViewport(
    val zoom: Float = MIN_ZOOM,
    val panNormX: Float = 0f,
    val panNormY: Float = 0f,
) {
    fun clamped(): CanvasViewport {
        val z = if (zoom.isFinite()) zoom.coerceIn(MIN_ZOOM, MAX_ZOOM) else MIN_ZOOM
        if (z <= MIN_ZOOM) return CanvasViewport(MIN_ZOOM, 0f, 0f)
        val maxPan = (z - 1f) / 2f
        val px = if (panNormX.isFinite()) panNormX.coerceIn(-maxPan, maxPan) else 0f
        val py = if (panNormY.isFinite()) panNormY.coerceIn(-maxPan, maxPan) else 0f
        return CanvasViewport(zoom = z, panNormX = px, panNormY = py)
    }

    /**
     * Zooms by [zoomFactor] around pre-pan screen point ([focalX], [focalY]) and applies
     * screen-pixel translation ([panDeltaX], [panDeltaY]) inside a square stage of [stageSizePx].
     */
    fun zoomAndPan(
        zoomFactor: Float,
        panDeltaX: Float,
        panDeltaY: Float,
        focalX: Float,
        focalY: Float,
        stageSizePx: Float,
    ): CanvasViewport {
        if (!stageSizePx.isFinite() || stageSizePx <= 0f) return clamped()
        if (!zoomFactor.isFinite() || zoomFactor <= 0f) return clamped()
        if (!panDeltaX.isFinite() || !panDeltaY.isFinite()) return clamped()
        if (!focalX.isFinite() || !focalY.isFinite()) return clamped()

        val cur = clamped()
        val newZoom = (cur.zoom * zoomFactor).coerceIn(MIN_ZOOM, MAX_ZOOM)
        val appliedFactor = newZoom / cur.zoom
        val relNormX = (focalX / stageSizePx) - 0.5f
        val relNormY = (focalY / stageSizePx) - 0.5f
        val newPanNormX = relNormX - (relNormX - cur.panNormX) * appliedFactor + (panDeltaX / stageSizePx)
        val newPanNormY = relNormY - (relNormY - cur.panNormY) * appliedFactor + (panDeltaY / stageSizePx)
        return CanvasViewport(newZoom, newPanNormX, newPanNormY).clamped()
    }

    fun screenToCanvasPt(
        screenX: Float,
        screenY: Float,
        stageSizePx: Float,
    ): Pt {
        if (!stageSizePx.isFinite() || stageSizePx <= 0f) return Pt(0, 0)
        if (!screenX.isFinite() || !screenY.isFinite()) return Pt(0, 0)
        val cur = clamped()
        val normX = ((screenX / stageSizePx) - 0.5f - cur.panNormX) / cur.zoom + 0.5f
        val normY = ((screenY / stageSizePx) - 0.5f - cur.panNormY) / cur.zoom + 0.5f
        return Pt(
            x = (normX * CanvasSpec.GRID_SIZE).roundToInt(),
            y = (normY * CanvasSpec.GRID_SIZE).roundToInt(),
        ).clamped()
    }

    companion object {
        const val MIN_ZOOM: Float = 1f
        const val MAX_ZOOM: Float = 6f
    }
}

data class TimedTouchSample(
    val pt: Pt,
    val uptimeMillis: Long,
)

/**
 * Finger-lift stabilization: drops trailing touch roll samples within 30ms of release and below
 * a zoom-adjusted canvas-space threshold (`4px / zoom`).
 */
fun stabilizeTouchSamples(
    samples: List<TimedTouchSample>,
    releaseUptimeMillis: Long,
    isTouch: Boolean,
    zoom: Float = 1f,
): List<Pt> {
    if (samples.isEmpty()) return emptyList()
    if (!isTouch || samples.size <= 2) return samples.map { it.pt }

    val thresholdPx = LIFT_JITTER_MAX_PX / zoom.coerceIn(CanvasViewport.MIN_ZOOM, CanvasViewport.MAX_ZOOM)
    var end = samples.lastIndex
    while (end >= 2) {
        val last = samples[end]
        val prev = samples[end - 1]
        val ageMs = releaseUptimeMillis - last.uptimeMillis
        val dist = hypot((last.pt.x - prev.pt.x).toDouble(), (last.pt.y - prev.pt.y).toDouble())
        if (ageMs in 0L..LIFT_JITTER_WINDOW_MS && dist < thresholdPx) {
            end--
        } else {
            break
        }
    }
    return samples.subList(0, end + 1).map { it.pt }
}

private const val LIFT_JITTER_WINDOW_MS: Long = 30L
private const val LIFT_JITTER_MAX_PX: Double = 4.0

/**
 * Parses either a single BMP CJK character (e.g., "永") or a 4-hex codepoint (e.g., "6C38", "U+6C38", "0x6C38").
 * Returns the single BMP CJK character string, or `null` if invalid/out of U+4000..U+9FFF.
 */
fun parseCjkCharacterInput(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    if (Character.isValidBmpCjk(trimmed)) return trimmed

    val hex =
        when {
            trimmed.startsWith("U+", ignoreCase = true) -> trimmed.drop(2)
            trimmed.startsWith("0x", ignoreCase = true) -> trimmed.drop(2)
            else -> trimmed
        }
    if (hex.length != 4) return null
    val cp = hex.toIntOrNull(16) ?: return null
    if (cp !in Character.MIN_CJK_CODEPOINT..Character.MAX_CJK_CODEPOINT) return null
    val ch = cp.toChar().toString()
    return if (Character.isValidBmpCjk(ch)) ch else null
}

fun CharStatus.displayLabel(): String =
    when (this) {
        CharStatus.PUBLISHED -> "Published"
        CharStatus.DRAFT -> "Draft"
        CharStatus.READY_TO_PUBLISH -> "Ready"
        CharStatus.PR_OPEN -> "PR Open"
    }

data class EditorUiState(
    val history: UndoRedoHistory = UndoRedoHistory(EditorSnapshot(Character.createEmpty("二"))),
    val charStatus: CharStatus = CharStatus.DRAFT,
    val isPersistedDraft: Boolean = false,
    val drafts: List<DraftEntity> = emptyList(),
    val guides: GuideConfig = GuideConfig(),
    val viewport: CanvasViewport = CanvasViewport(),
    val darkPreviewBackground: Boolean = false,
    val rightPanelExpanded: Boolean = true,
    val message: String? = null,
) {
    val character: Character get() = history.current.character
    val activeGlyphIndex: Int get() = history.current.activeGlyphIndex
    val activeGlyph: Glyph get() = character.glyphs[activeGlyphIndex]
    val canUndo: Boolean get() = history.canUndo
    val canRedo: Boolean get() = history.canRedo
}
