package com.resomi.chareditor.ui.editor

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type

sealed interface DesktopShortcut {
    data object Undo : DesktopShortcut

    data object Redo : DesktopShortcut

    data class SelectTool(
        val tool: EditorTool,
    ) : DesktopShortcut

    data class Nudge(
        val dx: Int,
        val dy: Int,
    ) : DesktopShortcut

    data object DeleteSelection : DesktopShortcut

    data object SelectAll : DesktopShortcut

    data object ResetZoom : DesktopShortcut

    data class SpacePan(
        val active: Boolean,
    ) : DesktopShortcut
}

/**
 * Resolves Android Desktop hardware keyboard shortcuts while suppressing editor keys
 * whenever a modal dialog or editable text input holds focus.
 */
object DesktopKeys {
    private const val SMALL_NUDGE_PX: Int = 1
    private const val LARGE_NUDGE_PX: Int = 5

    fun resolve(
        event: KeyEvent,
        suppressTextEditingKeys: Boolean,
        hasSelection: Boolean,
    ): DesktopShortcut? =
        resolve(
            key = event.key,
            eventType = event.type,
            isCtrlOrMeta = event.isCtrlPressed || event.isMetaPressed,
            isShift = event.isShiftPressed,
            isAlt = event.isAltPressed,
            suppressTextEditingKeys = suppressTextEditingKeys,
            hasSelection = hasSelection,
        )

    fun resolve(
        key: Key,
        eventType: KeyEventType,
        isCtrlOrMeta: Boolean,
        isShift: Boolean,
        isAlt: Boolean,
        suppressTextEditingKeys: Boolean,
        hasSelection: Boolean,
    ): DesktopShortcut? {
        // Always release Space pan on KeyUp even if focus/dialog state changed mid-hold.
        if (eventType == KeyEventType.KeyUp) {
            return if (key == Key.Spacebar) DesktopShortcut.SpacePan(active = false) else null
        }
        if (eventType != KeyEventType.KeyDown || isAlt) return null
        if (suppressTextEditingKeys) return null

        if (isCtrlOrMeta) {
            return when (key) {
                Key.A -> if (!isShift) DesktopShortcut.SelectAll else null
                Key.Z -> if (isShift) DesktopShortcut.Redo else DesktopShortcut.Undo
                Key.Y -> if (!isShift) DesktopShortcut.Redo else null
                Key.Zero, Key.NumPad0 -> if (!isShift) DesktopShortcut.ResetZoom else null
                else -> null
            }
        }

        val nudgeStep = if (isShift) LARGE_NUDGE_PX else SMALL_NUDGE_PX
        return when (key) {
            Key.One, Key.NumPad1 -> if (!isShift) DesktopShortcut.SelectTool(EditorTool.DRAW) else null
            Key.Two, Key.NumPad2 -> if (!isShift) DesktopShortcut.SelectTool(EditorTool.SELECT) else null
            Key.Three, Key.NumPad3 -> if (!isShift) DesktopShortcut.SelectTool(EditorTool.NODES) else null
            Key.Spacebar -> if (!isShift) DesktopShortcut.SpacePan(active = true) else null
            Key.DirectionUp -> if (hasSelection) DesktopShortcut.Nudge(0, -nudgeStep) else null
            Key.DirectionDown -> if (hasSelection) DesktopShortcut.Nudge(0, nudgeStep) else null
            Key.DirectionLeft -> if (hasSelection) DesktopShortcut.Nudge(-nudgeStep, 0) else null
            Key.DirectionRight -> if (hasSelection) DesktopShortcut.Nudge(nudgeStep, 0) else null
            Key.Delete, Key.Backspace -> if (hasSelection) DesktopShortcut.DeleteSelection else null
            else -> null
        }
    }
}
