package com.resomi.chareditor.ui.editor

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DesktopKeysTest {
    @Test
    fun resolveDesktopShortcut_mapsUndoRedoToolsNudgeDeleteZoomAndSpacePan() {
        assertEquals(
            DesktopShortcut.Undo,
            DesktopKeys.resolve(Key.Z, KeyEventType.KeyDown, isCtrlOrMeta = true, isShift = false, isAlt = false, false, false),
        )
        assertEquals(
            DesktopShortcut.Redo,
            DesktopKeys.resolve(Key.Z, KeyEventType.KeyDown, isCtrlOrMeta = true, isShift = true, isAlt = false, false, false),
        )
        assertEquals(
            DesktopShortcut.Redo,
            DesktopKeys.resolve(Key.Y, KeyEventType.KeyDown, isCtrlOrMeta = true, isShift = false, isAlt = false, false, false),
        )
        assertEquals(
            DesktopShortcut.ResetZoom,
            DesktopKeys.resolve(Key.Zero, KeyEventType.KeyDown, isCtrlOrMeta = true, isShift = false, isAlt = false, false, false),
        )
        assertEquals(
            DesktopShortcut.SelectAll,
            DesktopKeys.resolve(Key.A, KeyEventType.KeyDown, isCtrlOrMeta = true, isShift = false, isAlt = false, false, false),
        )

        assertEquals(
            DesktopShortcut.SelectTool(EditorTool.DRAW),
            DesktopKeys.resolve(Key.One, KeyEventType.KeyDown, isCtrlOrMeta = false, isShift = false, isAlt = false, false, false),
        )
        assertEquals(
            DesktopShortcut.SelectTool(EditorTool.SELECT),
            DesktopKeys.resolve(Key.Two, KeyEventType.KeyDown, isCtrlOrMeta = false, isShift = false, isAlt = false, false, false),
        )
        assertEquals(
            DesktopShortcut.SelectTool(EditorTool.NODES),
            DesktopKeys.resolve(
                Key.Three,
                KeyEventType.KeyDown,
                isCtrlOrMeta = false,
                isShift = false,
                isAlt = false,
                false,
                false,
            ),
        )

        assertEquals(
            DesktopShortcut.Nudge(0, -1),
            DesktopKeys.resolve(
                Key.DirectionUp,
                KeyEventType.KeyDown,
                isCtrlOrMeta = false,
                isShift = false,
                isAlt = false,
                suppressTextEditingKeys = false,
                hasSelection = true,
            ),
        )
        assertEquals(
            DesktopShortcut.Nudge(5, 0),
            DesktopKeys.resolve(
                Key.DirectionRight,
                KeyEventType.KeyDown,
                isCtrlOrMeta = false,
                isShift = true,
                isAlt = false,
                suppressTextEditingKeys = false,
                hasSelection = true,
            ),
        )
        assertEquals(
            DesktopShortcut.DeleteSelection,
            DesktopKeys.resolve(
                Key.Backspace,
                KeyEventType.KeyDown,
                isCtrlOrMeta = false,
                isShift = false,
                isAlt = false,
                suppressTextEditingKeys = false,
                hasSelection = true,
            ),
        )
        assertEquals(
            DesktopShortcut.SpacePan(active = true),
            DesktopKeys.resolve(Key.Spacebar, KeyEventType.KeyDown, false, false, false, false, false),
        )
        assertEquals(
            DesktopShortcut.SpacePan(active = false),
            DesktopKeys.resolve(Key.Spacebar, KeyEventType.KeyUp, false, false, false, false, false),
        )
    }

    @Test
    fun resolveDesktopShortcut_suppressesDuringTextInputAndWithoutSelection() {
        // When a TextField/dialog holds focus, single keys, arrows, delete, and Ctrl+Z are suppressed.
        assertNull(DesktopKeys.resolve(Key.One, KeyEventType.KeyDown, false, false, false, suppressTextEditingKeys = true, true))
        assertNull(
            DesktopKeys.resolve(Key.Spacebar, KeyEventType.KeyDown, false, false, false, suppressTextEditingKeys = true, true),
        )
        assertNull(
            DesktopKeys.resolve(Key.DirectionLeft, KeyEventType.KeyDown, false, false, false, suppressTextEditingKeys = true, true),
        )
        assertNull(DesktopKeys.resolve(Key.Delete, KeyEventType.KeyDown, false, false, false, suppressTextEditingKeys = true, true))
        assertNull(DesktopKeys.resolve(Key.Z, KeyEventType.KeyDown, true, false, false, suppressTextEditingKeys = true, true))

        // KeyUp on Spacebar ALWAYS releases SpacePan even when suppression became active mid-hold.
        assertEquals(
            DesktopShortcut.SpacePan(active = false),
            DesktopKeys.resolve(Key.Spacebar, KeyEventType.KeyUp, false, false, false, suppressTextEditingKeys = true, false),
        )

        // Arrow and Delete do not swallow events when nothing is selected; Alt-modified keys are ignored.
        assertNull(
            DesktopKeys.resolve(Key.DirectionDown, KeyEventType.KeyDown, false, false, false, false, hasSelection = false),
        )
        assertNull(DesktopKeys.resolve(Key.Delete, KeyEventType.KeyDown, false, false, false, false, hasSelection = false))
        assertNull(DesktopKeys.resolve(Key.One, KeyEventType.KeyDown, false, false, isAlt = true, false, true))
        // Shift+Space is left untouched for CJK IME half/full-width toggling.
        assertNull(DesktopKeys.resolve(Key.Spacebar, KeyEventType.KeyDown, false, isShift = true, isAlt = false, false, false))
    }
}
