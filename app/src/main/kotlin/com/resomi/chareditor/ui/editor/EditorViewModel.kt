package com.resomi.chareditor.ui.editor

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.resomi.chareditor.data.repository.LocalDraftRepository
import com.resomi.chareditor.domain.history.EditorSnapshot
import com.resomi.chareditor.domain.math.StrokeSimplifier
import com.resomi.chareditor.domain.model.Character
import com.resomi.chareditor.domain.model.Pt
import com.resomi.chareditor.domain.model.Stroke
import com.resomi.chareditor.domain.model.deduplicateAdjacent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class EditorViewModel(
    private val draftRepository: LocalDraftRepository,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val dbMutex = Mutex()
    private val _uiState = MutableStateFlow(EditorUiState())
    val uiState: StateFlow<EditorUiState> = _uiState.asStateFlow()

    fun updateViewport(transform: (CanvasViewport) -> CanvasViewport) {
        _uiState.update { state -> state.copy(viewport = transform(state.viewport).clamped()) }
    }

    fun resetViewport() {
        _uiState.update { it.copy(viewport = CanvasViewport()) }
    }

    fun updateGuides(transform: (GuideConfig) -> GuideConfig) {
        _uiState.update { state ->
            val updated = transform(state.guides)
            state.copy(guides = updated.copy(opacity = updated.opacity.coerceIn(0.05f, 1f)))
        }
    }

    fun togglePreviewBackground() {
        _uiState.update { it.copy(darkPreviewBackground = !it.darkPreviewBackground) }
    }

    fun toggleRightPanel(expanded: Boolean? = null) {
        _uiState.update { state ->
            state.copy(rightPanelExpanded = expanded ?: !state.rightPanelExpanded)
        }
    }

    /**
     * Simplifies a finger/mouse stroke synchronously on release and records a unified Undo snapshot.
     */
    fun commitDrawnStroke(rawDots: List<Pt>) {
        val cleanedRaw = rawDots.deduplicateAdjacent()
        if (cleanedRaw.size < 2) return

        val simplified = StrokeSimplifier.simplify(cleanedRaw, tolerance = StrokeSimplifier.DEFAULT_TOLERANCE)
        val strokeDots = if (simplified.dots.size >= 2) simplified.dots else cleanedRaw
        lateinit var nextCharacter: Character
        _uiState.update { cur ->
            val activeIdx = cur.activeGlyphIndex
            val currentGlyph = cur.activeGlyph
            val updatedGlyph = currentGlyph.copy(strokes = currentGlyph.strokes + Stroke(strokeDots))
            val updatedGlyphs =
                cur.character.glyphs.mapIndexed { idx, glyph ->
                    if (idx == activeIdx) updatedGlyph else glyph
                }
            nextCharacter = cur.character.copy(glyphs = updatedGlyphs)
            cur.copy(history = cur.history.push(EditorSnapshot(nextCharacter, activeGlyphIndex = activeIdx)))
        }
        persistCharacterAsync(nextCharacter)
    }

    fun undo() {
        var target: Character? = null
        _uiState.update { cur ->
            if (!cur.canUndo) return@update cur
            val nextHistory = cur.history.undo()
            target = nextHistory.current.character
            cur.copy(history = nextHistory)
        }
        target?.let(::persistCharacterAsync)
    }

    fun redo() {
        var target: Character? = null
        _uiState.update { cur ->
            if (!cur.canRedo) return@update cur
            val nextHistory = cur.history.redo()
            target = nextHistory.current.character
            cur.copy(history = nextHistory)
        }
        target?.let(::persistCharacterAsync)
    }

    fun flushNow() {
        val state = _uiState.value
        val hasStrokes = state.character.glyphs.any { it.strokes.isNotEmpty() }
        if (!state.isPersistedDraft && !hasStrokes) return
        persistCharacterAsync(state.character)
    }

    fun clearMessage() {
        _uiState.update { it.copy(message = null) }
    }

    private fun persistCharacterAsync(character: Character) {
        viewModelScope.launch {
            dbMutex.withLock {
                try {
                    withContext(NonCancellable + ioDispatcher) {
                        draftRepository.saveDraft(character)
                    }
                    _uiState.update { state ->
                        if (state.character.code == character.code) state.copy(isPersistedDraft = true) else state
                    }
                } catch (e: Exception) {
                    _uiState.update { it.copy(message = "Save failed: ${e.message ?: "storage error"}") }
                }
            }
        }
    }
}
