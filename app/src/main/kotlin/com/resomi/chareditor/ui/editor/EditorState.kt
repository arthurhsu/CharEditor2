package com.resomi.chareditor.ui.editor

import com.resomi.chareditor.domain.history.EditorSnapshot
import com.resomi.chareditor.domain.history.UndoRedoHistory
import com.resomi.chareditor.domain.model.CanvasSpec
import com.resomi.chareditor.domain.model.Character
import com.resomi.chareditor.domain.model.Glyph
import com.resomi.chareditor.domain.model.Pt
import kotlin.math.hypot
import kotlin.math.roundToInt

fun screenToCanvasPt(
    screenX: Float,
    screenY: Float,
    stageSizePx: Float,
): Pt {
    if (!stageSizePx.isFinite() || stageSizePx <= 0f) return Pt(0, 0)
    if (!screenX.isFinite() || !screenY.isFinite()) return Pt(0, 0)
    val normX = screenX / stageSizePx
    val normY = screenY / stageSizePx
    return Pt(
        x = (normX * CanvasSpec.GRID_SIZE).roundToInt(),
        y = (normY * CanvasSpec.GRID_SIZE).roundToInt(),
    ).clamped()
}

data class TimedTouchSample(
    val pt: Pt,
    val uptimeMillis: Long,
)

/**
 * Finger-lift stabilization: drops trailing touch roll samples within 30ms of release and below 4px.
 */
fun stabilizeTouchSamples(
    samples: List<TimedTouchSample>,
    releaseUptimeMillis: Long,
    isTouch: Boolean,
): List<Pt> {
    if (samples.isEmpty()) return emptyList()
    if (!isTouch || samples.size <= 2) return samples.map { it.pt }

    var end = samples.lastIndex
    while (end >= 2) {
        val last = samples[end]
        val prev = samples[end - 1]
        val ageMs = releaseUptimeMillis - last.uptimeMillis
        val dist = hypot((last.pt.x - prev.pt.x).toDouble(), (last.pt.y - prev.pt.y).toDouble())
        if (ageMs in 0L..LIFT_JITTER_WINDOW_MS && dist < LIFT_JITTER_MAX_PX) {
            end--
        } else {
            break
        }
    }
    return samples.subList(0, end + 1).map { it.pt }
}

private const val LIFT_JITTER_WINDOW_MS: Long = 30L
private const val LIFT_JITTER_MAX_PX: Double = 4.0

data class EditorUiState(
    val history: UndoRedoHistory = UndoRedoHistory(EditorSnapshot(Character.createEmpty("二"))),
    val isPersistedDraft: Boolean = false,
    val message: String? = null,
) {
    val character: Character get() = history.current.character
    val activeGlyphIndex: Int get() = history.current.activeGlyphIndex
    val activeGlyph: Glyph get() = character.glyphs[activeGlyphIndex]
    val canUndo: Boolean get() = history.canUndo
    val canRedo: Boolean get() = history.canRedo
}
