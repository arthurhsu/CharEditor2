package com.resomi.chareditor.ui.browser

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.resomi.chareditor.data.local.DraftEntity
import com.resomi.chareditor.domain.codec.CharacterJsonCodec
import com.resomi.chareditor.domain.model.Stroke
import com.resomi.chareditor.ui.editor.StudioPalette
import com.resomi.chareditor.ui.editor.drawCachedStrokes
import com.resomi.chareditor.ui.editor.precomputeStrokeGeometry

data class PublishQueueCallbacks(
    val onToggleCurrentReady: () -> Unit = {},
    val onSetDraftReady: (String, Boolean) -> Unit = { _, _ -> },
)

data class QueuedCharPreview(
    val code: String,
    val text: String,
    val glyphCount: Int,
    val strokeCount: Int,
    val pointCount: Int,
    val tagsLabel: String,
    val primaryStrokes: List<Stroke>,
    val isCorrupted: Boolean = false,
)

/**
 * Decodes queued `READY_TO_PUBLISH` drafts into lightweight contact-sheet tile previews,
 * falling back gracefully without crashing if a stored JSON row is corrupted.
 */
fun buildQueuedCharPreviews(readyDrafts: List<DraftEntity>): List<QueuedCharPreview> =
    readyDrafts.map { draft ->
        try {
            val decoded = CharacterJsonCodec.decode(draft.jsonBody)
            require(decoded.code == draft.code) { "Stored draft code mismatch" }
            val totalStrokes = decoded.glyphs.sumOf { it.strokes.size }
            val totalPoints = decoded.glyphs.sumOf { g -> g.strokes.sumOf { it.dots.size } }
            val primaryStrokes =
                decoded.glyphs
                    .firstOrNull { it.strokes.isNotEmpty() }
                    ?.strokes
                    .orEmpty()
            QueuedCharPreview(
                code = draft.code,
                text = draft.text,
                glyphCount = decoded.glyphs.size,
                strokeCount = totalStrokes,
                pointCount = totalPoints,
                tagsLabel = draft.tagsCsv.ifBlank { "no tags" },
                primaryStrokes = primaryStrokes,
            )
        } catch (_: Exception) {
            QueuedCharPreview(
                code = draft.code,
                text = draft.text,
                glyphCount = 0,
                strokeCount = 0,
                pointCount = 0,
                tagsLabel = "corrupted JSON",
                primaryStrokes = emptyList(),
                isCorrupted = true,
            )
        }
    }

/**
 * Visual Contact Sheet Grid of queued `READY_TO_PUBLISH` characters.
 * Tap any tile to jump straight back into the editor to polish before batch PR submission.
 */
@Composable
fun PublishQueueDialog(
    readyDrafts: List<DraftEntity>,
    onOpenDraft: (String) -> Unit,
    onUnmarkReady: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val previews = remember(readyDrafts) { buildQueuedCharPreviews(readyDrafts) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("PR Queue (${readyDrafts.size} ready)") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text =
                        if (previews.isEmpty()) {
                            "No characters marked ready yet. Use 'Mark Ready' on finished drafts (target 10–20 per PR)."
                        } else {
                            "Target 10–20 characters per PR. Tap any tile to jump back and polish."
                        },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (previews.isNotEmpty()) {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(minSize = 132.dp),
                        contentPadding = PaddingValues(vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                    ) {
                        items(previews, key = { it.code }) { item ->
                            ContactSheetTile(
                                item = item,
                                onEdit = {
                                    onOpenDraft(item.code)
                                    onDismiss()
                                },
                                onUnmark = { onUnmarkReady(item.code) },
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Close")
            }
        },
    )
}

@Composable
private fun ContactSheetTile(
    item: QueuedCharPreview,
    onEdit: () -> Unit,
    onUnmark: () -> Unit,
) {
    val cachedGeometry = remember(item.primaryStrokes) { precomputeStrokeGeometry(item.primaryStrokes) }
    val reusablePath = remember { Path() }

    Surface(
        shape = MaterialTheme.shapes.small,
        border =
            BorderStroke(
                width = 1.dp,
                color =
                    if (item.isCorrupted) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.outlineVariant
                    },
            ),
        modifier = Modifier.fillMaxWidth().clickable(onClick = onEdit),
    ) {
        Column(
            modifier = Modifier.padding(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Canvas(
                modifier =
                    Modifier
                        .size(72.dp)
                        .clipToBounds()
                        .background(StudioPalette.PaperLight)
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                drawCachedStrokes(
                    cachedStrokes = cachedGeometry,
                    inkColor = StudioPalette.InkLight,
                    reusablePath = reusablePath,
                )
            }
            Text(
                text = "${item.text}  ${item.code}",
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text =
                    if (item.isCorrupted) {
                        "Corrupted draft"
                    } else {
                        "${item.glyphCount}g · ${item.strokeCount}s · ${item.pointCount}p"
                    },
                style = MaterialTheme.typography.labelSmall,
                color =
                    if (item.isCorrupted) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = item.tagsLabel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            TextButton(
                onClick = onUnmark,
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
            ) {
                Text("Unmark", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}
