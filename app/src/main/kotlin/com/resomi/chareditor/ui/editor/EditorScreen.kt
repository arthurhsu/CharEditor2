package com.resomi.chareditor.ui.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.resomi.chareditor.domain.model.Pt
import kotlin.math.roundToInt

private val RAIL_BUTTON_PADDING = PaddingValues(horizontal = 8.dp, vertical = 6.dp)

/**
 * Core Tablet & Android Desktop Draw studio with Left Rail and guaranteed-square 512x512 stage.
 */
@Composable
fun EditorScreen(
    uiState: EditorUiState,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onUpdateViewport: ((CanvasViewport) -> CanvasViewport) -> Unit,
    onResetViewport: () -> Unit,
    onStrokeCommitted: (List<Pt>) -> Unit,
    onMessageShown: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(uiState.message) {
        val msg = uiState.message ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        onMessageShown()
    }

    Scaffold(
        modifier = modifier.fillMaxSize().safeDrawingPadding(),
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
    ) { innerPadding ->
        Row(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            LeftStudioRail(
                uiState = uiState,
                onUndo = onUndo,
                onRedo = onRedo,
            )

            VerticalDivider()

            CenterCanvasStage(
                uiState = uiState,
                onUpdateViewport = onUpdateViewport,
                onResetViewport = onResetViewport,
                onStrokeCommitted = onStrokeCommitted,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
        }
    }
}

@Composable
private fun LeftStudioRail(
    uiState: EditorUiState,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
) {
    Column(
        modifier =
            Modifier
                .width(104.dp)
                .fillMaxHeight()
                .background(MaterialTheme.colorScheme.surface)
                .verticalScroll(rememberScrollState())
                .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "Draw",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
        )

        HorizontalDivider()

        OutlinedButton(
            onClick = onUndo,
            enabled = uiState.canUndo,
            contentPadding = RAIL_BUTTON_PADDING,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Undo", maxLines = 1)
        }
        OutlinedButton(
            onClick = onRedo,
            enabled = uiState.canRedo,
            contentPadding = RAIL_BUTTON_PADDING,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Redo", maxLines = 1)
        }
    }
}

@Composable
private fun CenterCanvasStage(
    uiState: EditorUiState,
    onUpdateViewport: ((CanvasViewport) -> CanvasViewport) -> Unit,
    onResetViewport: () -> Unit,
    onStrokeCommitted: (List<Pt>) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.background(MaterialTheme.colorScheme.background).padding(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "${uiState.character.text}  ${uiState.character.code}",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = onResetViewport,
                enabled = uiState.viewport.zoom > 1.01f,
            ) {
                Text("${(uiState.viewport.zoom * 100).roundToInt()}%")
            }
        }

        BoxWithConstraints(
            modifier = Modifier.weight(1f).fillMaxWidth().padding(top = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            val stageSide = minOf(maxWidth, maxHeight)
            CalligraphyCanvas(
                strokes = uiState.activeGlyph.strokes,
                viewport = uiState.viewport,
                onUpdateViewport = onUpdateViewport,
                onStrokeCommitted = onStrokeCommitted,
                modifier = Modifier.size(stageSide),
            )
        }
    }
}
