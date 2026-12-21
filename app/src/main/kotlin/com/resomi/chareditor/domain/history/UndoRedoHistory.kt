package com.resomi.chareditor.domain.history

import com.resomi.chareditor.domain.model.Character

data class EditorSnapshot(
    val character: Character,
    val activeGlyphIndex: Int = 0,
) {
    init {
        require(activeGlyphIndex in character.glyphs.indices) {
            "activeGlyphIndex $activeGlyphIndex out of bounds for ${character.glyphs.size} glyphs"
        }
    }
}

/**
 * Immutable unified Undo/Redo snapshot stack capped at [maxSnapshots] total retained snapshots.
 * Any branching edit via [push] clears the redo stack.
 */
class UndoRedoHistory private constructor(
    val current: EditorSnapshot,
    private val undoStack: List<EditorSnapshot>,
    private val redoStack: List<EditorSnapshot>,
    val maxSnapshots: Int,
) {
    constructor(
        initial: EditorSnapshot,
        maxSnapshots: Int = DEFAULT_MAX_SNAPSHOTS,
    ) : this(
        current = initial,
        undoStack = emptyList(),
        redoStack = emptyList(),
        maxSnapshots = maxSnapshots,
    ) {
        require(maxSnapshots >= 1) { "maxSnapshots must be >= 1, got $maxSnapshots" }
    }

    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()
    val undoCount: Int get() = undoStack.size
    val redoCount: Int get() = redoStack.size

    fun push(next: EditorSnapshot): UndoRedoHistory {
        if (next == current) return this
        val nextUndo = (undoStack + current).takeLast(maxSnapshots - 1)
        return UndoRedoHistory(
            current = next,
            undoStack = nextUndo,
            redoStack = emptyList(),
            maxSnapshots = maxSnapshots,
        )
    }

    fun undo(): UndoRedoHistory {
        if (undoStack.isEmpty()) return this
        val previous = undoStack.last()
        return UndoRedoHistory(
            current = previous,
            undoStack = undoStack.dropLast(1),
            redoStack = redoStack + current,
            maxSnapshots = maxSnapshots,
        )
    }

    fun redo(): UndoRedoHistory {
        if (redoStack.isEmpty()) return this
        val restored = redoStack.last()
        return UndoRedoHistory(
            current = restored,
            undoStack = undoStack + current,
            redoStack = redoStack.dropLast(1),
            maxSnapshots = maxSnapshots,
        )
    }

    fun reset(newInitial: EditorSnapshot): UndoRedoHistory =
        UndoRedoHistory(
            initial = newInitial,
            maxSnapshots = maxSnapshots,
        )

    /**
     * Switches [EditorSnapshot.activeGlyphIndex] on the current snapshot without pushing an Undo entry
     * or clearing the redo stack (pure viewport/tab navigation).
     */
    fun withActiveGlyphIndex(index: Int): UndoRedoHistory {
        require(index in current.character.glyphs.indices) {
            "activeGlyphIndex $index out of bounds for ${current.character.glyphs.size} glyphs"
        }
        if (index == current.activeGlyphIndex) return this
        return UndoRedoHistory(
            current = current.copy(activeGlyphIndex = index),
            undoStack = undoStack,
            redoStack = redoStack,
            maxSnapshots = maxSnapshots,
        )
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is UndoRedoHistory) return false
        return maxSnapshots == other.maxSnapshots &&
            current == other.current &&
            undoStack == other.undoStack &&
            redoStack == other.redoStack
    }

    override fun hashCode(): Int {
        var result = current.hashCode()
        result = 31 * result + undoStack.hashCode()
        result = 31 * result + redoStack.hashCode()
        result = 31 * result + maxSnapshots
        return result
    }

    override fun toString(): String =
        "UndoRedoHistory(current=$current, undoCount=$undoCount, redoCount=$redoCount, maxSnapshots=$maxSnapshots)"

    companion object {
        const val DEFAULT_MAX_SNAPSHOTS: Int = 100
    }
}
