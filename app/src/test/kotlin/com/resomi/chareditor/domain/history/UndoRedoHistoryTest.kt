package com.resomi.chareditor.domain.history

import com.resomi.chareditor.domain.model.Character
import com.resomi.chareditor.domain.model.Glyph
import com.resomi.chareditor.domain.model.Pt
import com.resomi.chareditor.domain.model.Stroke
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class UndoRedoHistoryTest {
    private fun snapshotWithStrokes(
        count: Int,
        glyphCount: Int = 1,
        activeGlyph: Int = 0,
    ): EditorSnapshot {
        val strokes = List(count) { i -> Stroke(listOf(Pt(10 + i * 10, 10), Pt(100 + i * 10, 100))) }
        val glyphs = List(glyphCount) { g -> Glyph(strokes = if (g == activeGlyph) strokes else emptyList()) }
        return EditorSnapshot(Character(code = "4E8C", text = "二", glyphs = glyphs), activeGlyphIndex = activeGlyph)
    }

    @Test
    fun pushUndoRedo_branchClearsRedoAndPreservesImmutability() {
        val s0 = snapshotWithStrokes(0)
        val s1 = snapshotWithStrokes(1)
        val s2 = snapshotWithStrokes(2)
        val sBranch = snapshotWithStrokes(1, glyphCount = 2, activeGlyph = 1)

        val h0 = UndoRedoHistory(s0)
        assertSame(h0, h0.undo())
        assertSame(h0, h0.redo())
        assertFalse(h0.canUndo)
        assertFalse(h0.canRedo)

        val h2 = h0.push(s1).push(s2)
        // Prior reference h0 remains completely unaffected.
        assertEquals(s0, h0.current)
        assertEquals(0, h0.undoCount)

        assertEquals(s2, h2.current)
        assertEquals(2, h2.undoCount)
        assertSame(h2, h2.push(s2))

        val undone = h2.undo()
        assertEquals(s1, undone.current)
        assertTrue(undone.canRedo)

        val redone = undone.redo()
        assertEquals(h2, redone)
        assertEquals(h2.hashCode(), redone.hashCode())
        assertFalse(redone.canRedo)

        // Branching push clears redo stack and preserves activeGlyphIndex.
        val branched = undone.push(sBranch)
        assertEquals(sBranch, branched.current)
        assertEquals(1, branched.current.activeGlyphIndex)
        assertFalse(branched.canRedo)
        assertNotEquals(h2, branched)
    }

    @Test
    fun push_enforcesDefault100CapMaxSnapshots1AndResetPreservesCap() {
        // Default cap == 100 retained snapshots -> 99 undo steps + current.
        var defaultCap = UndoRedoHistory(snapshotWithStrokes(0))
        for (i in 1..120) {
            defaultCap = defaultCap.push(snapshotWithStrokes(i % 25 + 1, glyphCount = 1))
        }
        assertEquals(UndoRedoHistory.DEFAULT_MAX_SNAPSHOTS - 1, defaultCap.undoCount)

        // maxSnapshots = 1 retains only current (0 undo entries).
        val singleCap = UndoRedoHistory(snapshotWithStrokes(0), maxSnapshots = 1).push(snapshotWithStrokes(1))
        assertEquals(
            1,
            singleCap.current.character.glyphs[0]
                .strokes.size,
        )
        assertFalse(singleCap.canUndo)

        // Reset clears stacks and preserves custom maxSnapshots + structural equality.
        val fresh = EditorSnapshot(Character.createEmpty("一"))
        val reset = singleCap.reset(fresh)
        assertEquals(UndoRedoHistory(fresh, maxSnapshots = 1), reset)
        assertEquals(1, reset.maxSnapshots)
    }

    @Test(expected = IllegalArgumentException::class)
    fun constructor_rejectsNonPositiveMaxSnapshots() {
        UndoRedoHistory(EditorSnapshot(Character.createEmpty("一")), maxSnapshots = 0)
    }

    @Test(expected = IllegalArgumentException::class)
    fun editorSnapshot_rejectsOutOfBoundsActiveGlyphIndex() {
        EditorSnapshot(Character.createEmpty("一"), activeGlyphIndex = 1)
    }
}
