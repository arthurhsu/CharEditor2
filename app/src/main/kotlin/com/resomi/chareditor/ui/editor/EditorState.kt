package com.resomi.chareditor.ui.editor

import com.resomi.chareditor.data.local.DraftEntity
import com.resomi.chareditor.domain.history.EditorSnapshot
import com.resomi.chareditor.domain.history.UndoRedoHistory
import com.resomi.chareditor.domain.math.BoundingBox
import com.resomi.chareditor.domain.math.PointD
import com.resomi.chareditor.domain.math.StrokeSimplifier
import com.resomi.chareditor.domain.math.TransformMath
import com.resomi.chareditor.domain.model.CanvasSpec
import com.resomi.chareditor.domain.model.CharStatus
import com.resomi.chareditor.domain.model.Character
import com.resomi.chareditor.domain.model.Glyph
import com.resomi.chareditor.domain.model.Pt
import com.resomi.chareditor.domain.model.Stroke
import com.resomi.chareditor.domain.model.deduplicateAdjacent
import com.resomi.chareditor.ui.browser.BrowserUiState
import com.resomi.chareditor.ui.browser.ComponentImportUiState
import com.resomi.chareditor.ui.browser.PublishUiState
import com.resomi.chareditor.ui.settings.DriveSyncUiState
import com.resomi.chareditor.ui.settings.SettingsUiState
import kotlin.math.hypot
import kotlin.math.roundToInt

enum class EditorTool {
    DRAW,
    SELECT,
    NODES,
}

enum class RightPanelTab {
    INSPECT,
    STROKES,
    BROWSER,
}

data class SimplifyPreviewState(
    val strokeIndex: Int,
    val baselineDots: List<Pt>,
    val tolerance: Double,
    val previewDots: List<Pt>,
    val maxError: Double,
)

const val MAX_SIMPLIFY_TOLERANCE: Double = 10.0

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
        val exact = screenToCanvasExact(screenX, screenY, stageSizePx)
        return Pt(
            x = exact.x.roundToInt(),
            y = exact.y.roundToInt(),
        ).clamped()
    }

    fun screenToCanvasExact(
        screenX: Float,
        screenY: Float,
        stageSizePx: Float,
    ): PointD {
        if (!stageSizePx.isFinite() || stageSizePx <= 0f) return PointD(0.0, 0.0)
        if (!screenX.isFinite() || !screenY.isFinite()) return PointD(0.0, 0.0)
        val cur = clamped()
        val normX = ((screenX / stageSizePx) - 0.5f - cur.panNormX) / cur.zoom + 0.5f
        val normY = ((screenY / stageSizePx) - 0.5f - cur.panNormY) / cur.zoom + 0.5f
        return PointD(
            x = normX.toDouble() * CanvasSpec.GRID_SIZE,
            y = normY.toDouble() * CanvasSpec.GRID_SIZE,
        )
    }

    /**
     * Converts a screen-space distance [px] into zoom-invariant 512x512 canvas units.
     */
    fun pxToCanvasUnits(
        px: Float,
        stageSizePx: Float,
    ): Double {
        if (!px.isFinite() || px <= 0f || !stageSizePx.isFinite() || stageSizePx <= 0f) return 0.0
        val cur = clamped()
        return (px.toDouble() / (stageSizePx.toDouble() * cur.zoom.toDouble())) * CanvasSpec.GRID_SIZE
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
    val hasSelectedCharacter: Boolean = false,
    val charStatus: CharStatus = CharStatus.DRAFT,
    val isPersistedDraft: Boolean = false,
    val hasLocalEdits: Boolean = false,
    val isLoadingRemote: Boolean = false,
    val drafts: List<DraftEntity> = emptyList(),
    val browser: BrowserUiState = BrowserUiState(),
    val componentImport: ComponentImportUiState = ComponentImportUiState(),
    val settings: SettingsUiState = SettingsUiState(),
    val publish: PublishUiState = PublishUiState(),
    val drive: DriveSyncUiState = DriveSyncUiState(),
    val activeTool: EditorTool = EditorTool.DRAW,
    val selectedStrokeIndices: Set<Int> = emptySet(),
    val hiddenStrokeIndices: Set<Int> = emptySet(),
    val selectedNodeIndex: Int? = null,
    val activeNodeDrag: Pair<Int, Int>? = null,
    val activeTransform: TransformSession? = null,
    val liveDragStrokes: List<Stroke>? = null,
    val activeStrokeRawDots: Pair<Int, List<Pt>>? = null,
    val simplifyTolerance: Double = StrokeSimplifier.DEFAULT_TOLERANCE,
    val lastSimplifyError: Double = 0.0,
    val simplifyPreview: SimplifyPreviewState? = null,
    val guides: GuideConfig = GuideConfig(),
    val showStrokePoints: Boolean = false,
    val underlay: UnderlayConfig = UnderlayConfig(),
    val viewport: CanvasViewport = CanvasViewport(),
    val darkPreviewBackground: Boolean = false,
    val rightPanelExpanded: Boolean = true,
    val message: String? = null,
) {
    val character: Character get() = history.current.character
    val activeGlyphIndex: Int get() = history.current.activeGlyphIndex
    val activeGlyph: Glyph get() = character.glyphs[activeGlyphIndex]
    val displayStrokes: List<Stroke>
        get() {
            if (liveDragStrokes != null) return liveDragStrokes
            val preview = simplifyPreview ?: return activeGlyph.strokes
            if (preview.strokeIndex !in activeGlyph.strokes.indices) return activeGlyph.strokes
            return activeGlyph.strokes.mapIndexed { idx, stroke ->
                if (idx == preview.strokeIndex) stroke.copy(dots = preview.previewDots) else stroke
            }
        }
    val selectedStrokeIndex: Int? get() = selectedStrokeIndices.singleOrNull()
    val selectedStroke: Stroke? get() = selectedStrokeIndex?.let { displayStrokes.getOrNull(it) }
    val selectedStrokesBounds: BoundingBox?
        get() {
            if (selectedStrokeIndices.isEmpty()) return null
            val strokes = selectedStrokeIndices.mapNotNull { displayStrokes.getOrNull(it) }
            return TransformMath.boundingBox(strokes)
        }
    val selectedNode: Pt?
        get() {
            val stroke = selectedStroke ?: return null
            return selectedNodeIndex?.let { stroke.dots.getOrNull(it) }
        }
    val isTransientEditActive: Boolean
        get() = simplifyPreview != null || liveDragStrokes != null || activeTransform != null || activeNodeDrag != null
    val ghostOverlayDots: List<Pt>? get() = simplifyPreview?.baselineDots
    val hasRawDetailRecovery: Boolean
        get() = activeStrokeRawDots != null && activeStrokeRawDots.first == selectedStrokeIndex
    val simplifyBaselinePointCount: Int
        get() {
            val preview = simplifyPreview
            if (preview != null && preview.strokeIndex == selectedStrokeIndex) return preview.baselineDots.size
            val raw = activeStrokeRawDots
            if (raw != null && raw.first == selectedStrokeIndex) return raw.second.size
            return selectedStroke?.dots?.size ?: 0
        }
    val effectiveSimplifyTolerance: Double get() = simplifyPreview?.tolerance ?: simplifyTolerance
    val effectiveSimplifyError: Double get() = simplifyPreview?.maxError ?: lastSimplifyError

    /** True when deleting the current selection removes the entire stroke rather than a single node. */
    val deletesWholeStrokeOnDelete: Boolean
        get() {
            val stroke = selectedStroke ?: return false
            val nIdx = selectedNodeIndex ?: return true
            if (stroke.dots.size <= 2 || nIdx !in stroke.dots.indices) return true
            val remaining = stroke.dots.filterIndexed { idx, _ -> idx != nIdx }
            return remaining.deduplicateAdjacent().size < 2
        }
    val canUndo: Boolean get() = history.canUndo
    val canRedo: Boolean get() = history.canRedo
    val readyDrafts: List<DraftEntity> get() = drafts.filter { it.status == CharStatus.READY_TO_PUBLISH }
    val readyCount: Int get() = readyDrafts.size
    val canMarkCurrentReady: Boolean
        get() =
            hasSelectedCharacter &&
                charStatus == CharStatus.DRAFT &&
                (isPersistedDraft || hasLocalEdits) &&
                character.glyphs.any { it.strokes.isNotEmpty() }
    val canUnmarkCurrentReady: Boolean
        get() = hasSelectedCharacter && charStatus == CharStatus.READY_TO_PUBLISH && isPersistedDraft
    val canToggleReady: Boolean get() = !isTransientEditActive && (canMarkCurrentReady || canUnmarkCurrentReady)
}
