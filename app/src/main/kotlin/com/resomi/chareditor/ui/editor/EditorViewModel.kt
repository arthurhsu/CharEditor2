package com.resomi.chareditor.ui.editor

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.resomi.chareditor.data.repository.CorruptedDraftException
import com.resomi.chareditor.data.repository.LocalDraftRepository
import com.resomi.chareditor.domain.codec.CharacterJsonCodec
import com.resomi.chareditor.domain.history.EditorSnapshot
import com.resomi.chareditor.domain.math.StrokeSimplifier
import com.resomi.chareditor.domain.model.CharStatus
import com.resomi.chareditor.domain.model.Character
import com.resomi.chareditor.domain.model.Pt
import com.resomi.chareditor.domain.model.Stroke
import com.resomi.chareditor.domain.model.deduplicateAdjacent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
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

    @Volatile
    private var hasUserInteracted: Boolean = false
    private val initialLoadJob: Job

    init {
        viewModelScope.launch {
            draftRepository.observeDrafts().collect { drafts ->
                _uiState.update { state ->
                    val currentDraft = drafts.firstOrNull { it.code == state.character.code }
                    state.copy(
                        drafts = drafts,
                        charStatus = currentDraft?.status ?: CharStatus.DRAFT,
                        isPersistedDraft = currentDraft != null,
                    )
                }
            }
        }
        initialLoadJob =
            viewModelScope.launch {
                loadMostRecentDraftIfIdle()
            }
    }

    private suspend fun loadMostRecentDraftIfIdle() {
        dbMutex.withLock {
            if (hasUserInteracted) return
            val recent =
                try {
                    withContext(ioDispatcher) { draftRepository.observeDrafts().first().firstOrNull() }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _uiState.update { it.copy(message = "Could not load drafts: ${e.message ?: "storage error"}") }
                    return
                } ?: return
            if (hasUserInteracted) return
            openDraftLocked(recent.code)
        }
    }

    private fun markUserInteracted() {
        hasUserInteracted = true
        initialLoadJob.cancel()
    }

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
        markUserInteracted()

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
        markUserInteracted()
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
        markUserInteracted()
        var target: Character? = null
        _uiState.update { cur ->
            if (!cur.canRedo) return@update cur
            val nextHistory = cur.history.redo()
            target = nextHistory.current.character
            cur.copy(history = nextHistory)
        }
        target?.let(::persistCharacterAsync)
    }

    fun openOrCreateCharacter(rawInput: String): Boolean {
        val parsedChar = parseCjkCharacterInput(rawInput)
        if (parsedChar == null) {
            _uiState.update { it.copy(message = "Enter one CJK character or 4-hex code (4000-9FFF)") }
            return false
        }
        markUserInteracted()
        val targetCode = Character.codeFor(parsedChar)
        viewModelScope.launch {
            dbMutex.withLock {
                if (_uiState.value.character.code == targetCode) return@withLock
                flushCurrentLocked()
                val loaded =
                    try {
                        withContext(ioDispatcher) { draftRepository.loadDraft(targetCode) }
                    } catch (e: CorruptedDraftException) {
                        _uiState.update {
                            it.copy(message = "Stored draft for $targetCode is corrupted; delete it to recover")
                        }
                        return@withLock
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        _uiState.update { it.copy(message = "Failed to open $targetCode: ${e.message ?: "error"}") }
                        return@withLock
                    }
                val nextChar = loaded ?: Character.createEmpty(parsedChar)
                switchToCharacter(nextChar, isPersisted = loaded != null)
            }
        }
        return true
    }

    fun openDraft(code: String) {
        markUserInteracted()
        val normalized = code.trim().uppercase()
        viewModelScope.launch {
            dbMutex.withLock {
                val cur = _uiState.value
                if (cur.character.code == normalized && cur.isPersistedDraft) return@withLock
                flushCurrentLocked()
                openDraftLocked(normalized)
            }
        }
    }

    private suspend fun openDraftLocked(code: String) {
        val normalized = code.trim().uppercase()
        val loaded =
            try {
                withContext(ioDispatcher) { draftRepository.loadDraft(normalized) }
            } catch (e: CorruptedDraftException) {
                _uiState.update {
                    it.copy(message = "Stored draft for $normalized is corrupted; delete it to recover")
                }
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(message = "Failed to load $normalized: ${e.message ?: "error"}") }
                return
            } ?: return
        switchToCharacter(loaded, isPersisted = true)
    }

    fun deleteDraft(code: String) {
        markUserInteracted()
        val normalized = code.trim().uppercase()
        viewModelScope.launch {
            dbMutex.withLock {
                val deleted =
                    try {
                        withContext(ioDispatcher) { draftRepository.deleteDraft(normalized) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        _uiState.update { it.copy(message = "Delete failed: ${e.message ?: "storage error"}") }
                        return@withLock
                    }
                if (!deleted) {
                    _uiState.update {
                        it.copy(message = "Cannot delete $normalized while it belongs to an active PR")
                    }
                    return@withLock
                }
                if (_uiState.value.character.code == normalized) {
                    val empty = Character.createEmpty(_uiState.value.character.text)
                    switchToCharacter(empty, isPersisted = false)
                }
            }
        }
    }

    fun importJson(rawJson: String) {
        markUserInteracted()
        viewModelScope.launch {
            dbMutex.withLock {
                flushCurrentLocked()
                val imported =
                    try {
                        withContext(ioDispatcher) { draftRepository.importJson(rawJson) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        _uiState.update { it.copy(message = "Failed to import JSON: ${e.message ?: "invalid format"}") }
                        return@withLock
                    }
                switchToCharacter(imported, isPersisted = true)
                _uiState.update { it.copy(message = "Imported ${imported.text} (${imported.code})") }
            }
        }
    }

    fun exportSnapshot(): Pair<String, String> {
        val current = _uiState.value.character
        return current.code to CharacterJsonCodec.encode(current)
    }

    fun flushNow() {
        val state = _uiState.value
        val hasStrokes = state.character.glyphs.any { it.strokes.isNotEmpty() }
        if (!state.isPersistedDraft && !hasStrokes) return
        persistCharacterAsync(state.character)
    }

    fun showMessage(text: String) {
        _uiState.update { it.copy(message = text) }
    }

    fun clearMessage() {
        _uiState.update { it.copy(message = null) }
    }

    private suspend fun flushCurrentLocked() {
        val state = _uiState.value
        if (state.isPersistedDraft || state.character.glyphs.any { it.strokes.isNotEmpty() }) {
            try {
                withContext(NonCancellable + ioDispatcher) {
                    draftRepository.saveDraft(state.character)
                }
            } catch (e: Exception) {
                _uiState.update { it.copy(message = "Auto-save failed: ${e.message ?: "storage error"}") }
            }
        }
    }

    private fun persistCharacterAsync(character: Character) {
        viewModelScope.launch {
            dbMutex.withLock {
                try {
                    withContext(NonCancellable + ioDispatcher) {
                        draftRepository.saveDraft(character)
                    }
                } catch (e: Exception) {
                    _uiState.update { it.copy(message = "Save failed: ${e.message ?: "storage error"}") }
                }
            }
        }
    }

    private fun switchToCharacter(
        character: Character,
        isPersisted: Boolean,
    ) {
        _uiState.update { cur ->
            val entity = cur.drafts.firstOrNull { it.code == character.code }
            cur.copy(
                history = cur.history.reset(EditorSnapshot(character, activeGlyphIndex = 0)),
                charStatus = entity?.status ?: CharStatus.DRAFT,
                isPersistedDraft = isPersisted || entity != null,
                viewport = CanvasViewport(),
            )
        }
    }
}
