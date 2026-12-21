package com.resomi.chareditor

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.resomi.chareditor.ui.editor.EditorScreen
import com.resomi.chareditor.ui.editor.EditorViewModel
import com.resomi.chareditor.ui.theme.CharEditorTheme

class MainActivity : ComponentActivity() {
    private val editorViewModel: EditorViewModel by viewModels {
        (application as CharEditorApplication).container.editorViewModelFactory()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            CharEditorTheme {
                val uiState by editorViewModel.uiState.collectAsStateWithLifecycle()
                EditorScreen(
                    uiState = uiState,
                    onUndo = editorViewModel::undo,
                    onRedo = editorViewModel::redo,
                    onUpdateViewport = editorViewModel::updateViewport,
                    onResetViewport = editorViewModel::resetViewport,
                    onStrokeCommitted = editorViewModel::commitDrawnStroke,
                    onUpdateGuides = editorViewModel::updateGuides,
                    onTogglePreviewBackground = editorViewModel::togglePreviewBackground,
                    onToggleRightPanel = editorViewModel::toggleRightPanel,
                    onOpenOrCreateCharacter = editorViewModel::openOrCreateCharacter,
                    onOpenDraft = editorViewModel::openDraft,
                    onDeleteDraft = editorViewModel::deleteDraft,
                    onMessageShown = editorViewModel::clearMessage,
                )
            }
        }
    }

    override fun onStop() {
        super.onStop()
        editorViewModel.flushNow()
    }
}
