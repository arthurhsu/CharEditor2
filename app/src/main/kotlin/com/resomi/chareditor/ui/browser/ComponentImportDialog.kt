package com.resomi.chareditor.ui.browser

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.resomi.chareditor.data.local.CachedCharSummary
import com.resomi.chareditor.data.local.DraftEntity
import com.resomi.chareditor.domain.model.Character
import com.resomi.chareditor.domain.model.Stroke
import com.resomi.chareditor.ui.editor.StudioPalette
import com.resomi.chareditor.ui.editor.drawCachedStrokes
import com.resomi.chareditor.ui.editor.precomputeStrokeGeometry

data class ComponentImportUiState(
    val isOpen: Boolean = false,
    val isLoading: Boolean = false,
    val sourceCharacter: Character? = null,
    val sourceOrigin: String? = null,
    val sourceLoadId: Long = 0L,
    val errorMessage: String? = null,
)

data class ComponentImportCallbacks(
    val onOpenDialog: () -> Unit = {},
    val onDismissDialog: () -> Unit = {},
    val onLoadSourceCharacter: (rawInput: String, preferLocalDraft: Boolean) -> Unit = { _, _ -> },
    val onInsertStrokes: (List<Stroke>) -> Unit = {},
)

private data class QuickSourceCandidate(
    val code: String,
    val text: String,
    val isDraft: Boolean,
)

private val COMPACT_ACTION_PADDING = PaddingValues(horizontal = 8.dp, vertical = 4.dp)

/**
 * Smarter Component / Radical Import dialog: loads any local draft or cached/GitHub character,
 * lets the user choose a glyph variant and toggle All or specific strokes with a live highlighted
 * preview, and inserts the selected strokes into the active glyph pre-selected for direct transform.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ComponentImportDialog(
    state: ComponentImportUiState,
    drafts: List<DraftEntity>,
    cachedChars: List<CachedCharSummary>,
    darkPreviewBackground: Boolean,
    callbacks: ComponentImportCallbacks,
) {
    var queryText by rememberSaveable { mutableStateOf("") }
    var activeGlyphIndex by rememberSaveable(state.sourceLoadId) { mutableIntStateOf(0) }

    val quickCandidates =
        remember(drafts, cachedChars, queryText) {
            val q = queryText.trim()
            val seen = HashSet<String>()
            buildList {
                for (d in drafts) {
                    if (BrowserFilters.matchesQuery(d.code, d.text, q) && seen.add(d.code)) {
                        add(QuickSourceCandidate(d.code, d.text, isDraft = true))
                    }
                    if (size >= MAX_QUICK_CANDIDATES) break
                }
                if (size < MAX_QUICK_CANDIDATES) {
                    for (c in cachedChars) {
                        if (c.hasJson && BrowserFilters.matchesQuery(c.code, c.text, q) && seen.add(c.code)) {
                            add(QuickSourceCandidate(c.code, c.text, isDraft = false))
                        }
                        if (size >= MAX_QUICK_CANDIDATES) break
                    }
                }
            }
        }

    val srcChar = state.sourceCharacter
    val safeGlyphIdx = if (srcChar != null) activeGlyphIndex.coerceIn(0, srcChar.glyphs.lastIndex) else 0
    val activeGlyph = srcChar?.glyphs?.getOrNull(safeGlyphIdx)
    val glyphStrokes = activeGlyph?.strokes.orEmpty()
    var selectedStrokeList by rememberSaveable(state.sourceLoadId, safeGlyphIdx) {
        mutableStateOf(glyphStrokes.indices.toList())
    }
    val selectedStrokeSet = remember(selectedStrokeList) { selectedStrokeList.toSet() }
    val validSelectedIndices =
        remember(selectedStrokeSet, glyphStrokes.size) {
            selectedStrokeSet.filter { it in glyphStrokes.indices }.sorted()
        }
    val cachedGeometry = remember(glyphStrokes) { precomputeStrokeGeometry(glyphStrokes) }
    val reusablePath = remember { Path() }
    val bgColor = if (darkPreviewBackground) StudioPalette.PaperDark else StudioPalette.PaperLight
    val baseInkColor = (if (darkPreviewBackground) StudioPalette.InkDark else StudioPalette.InkLight).copy(alpha = 0.22f)
    val borderColor = MaterialTheme.colorScheme.outlineVariant

    AlertDialog(
        onDismissRequest = callbacks.onDismissDialog,
        title = { Text("Import Component / Radical") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = queryText,
                        onValueChange = { queryText = it },
                        label = { Text("Char or hex (e.g. 木, 6C38)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions =
                            KeyboardActions(
                                onSearch = {
                                    if (!state.isLoading && queryText.isNotBlank()) {
                                        callbacks.onLoadSourceCharacter(queryText, true)
                                    }
                                },
                            ),
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        onClick = { callbacks.onLoadSourceCharacter(queryText, true) },
                        enabled = !state.isLoading && queryText.isNotBlank(),
                        contentPadding = COMPACT_ACTION_PADDING,
                    ) {
                        Text(if (state.isLoading) "..." else "Load")
                    }
                }

                if (quickCandidates.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        for (item in quickCandidates) {
                            AssistChip(
                                onClick = {
                                    queryText = item.text
                                    callbacks.onLoadSourceCharacter(item.code, item.isDraft)
                                },
                                enabled = !state.isLoading,
                                label = {
                                    Text(
                                        text = if (item.isDraft) "${item.text}*" else item.text,
                                        maxLines = 1,
                                    )
                                },
                            )
                        }
                    }
                }

                val err = state.errorMessage
                if (err != null) {
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                if (srcChar != null && activeGlyph != null) {
                    HorizontalDivider()

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val originLabel = state.sourceOrigin?.let { " · $it" }.orEmpty()
                        Text(
                            text = "${srcChar.text} (${srcChar.code})$originLabel",
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = "${validSelectedIndices.size} / ${glyphStrokes.size} strokes",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    if (srcChar.glyphs.size > 1) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            srcChar.glyphs.forEachIndexed { gIdx, glyph ->
                                val tagSuffix =
                                    glyph.tags
                                        .firstOrNull()
                                        ?.let { " $it" }
                                        .orEmpty()
                                FilterChip(
                                    selected = gIdx == safeGlyphIdx,
                                    onClick = { activeGlyphIndex = gIdx },
                                    label = { Text("#$gIdx$tagSuffix", maxLines = 1) },
                                )
                            }
                        }
                    }

                    Canvas(
                        modifier =
                            Modifier
                                .size(144.dp)
                                .align(Alignment.CenterHorizontally)
                                .clipToBounds()
                                .background(bgColor)
                                .border(1.dp, borderColor),
                    ) {
                        drawCachedStrokes(
                            cachedStrokes = cachedGeometry,
                            inkColor = baseInkColor,
                            reusablePath = reusablePath,
                            selectedStrokeIndices = validSelectedIndices.toSet(),
                            selectedStrokeColor = StudioPalette.SelectionAccent,
                        )
                    }

                    if (glyphStrokes.isEmpty()) {
                        Text(
                            text = "This glyph variant has no strokes.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            OutlinedButton(
                                onClick = { selectedStrokeList = glyphStrokes.indices.toList() },
                                contentPadding = COMPACT_ACTION_PADDING,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Select All", style = MaterialTheme.typography.labelSmall)
                            }
                            OutlinedButton(
                                onClick = { selectedStrokeList = emptyList() },
                                contentPadding = COMPACT_ACTION_PADDING,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Clear", style = MaterialTheme.typography.labelSmall)
                            }
                        }

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            for (sIdx in glyphStrokes.indices) {
                                val checked = sIdx in selectedStrokeSet
                                FilterChip(
                                    selected = checked,
                                    onClick = {
                                        selectedStrokeList =
                                            if (checked) {
                                                selectedStrokeList.filterNot { it == sIdx }
                                            } else {
                                                (selectedStrokeList + sIdx).distinct().sorted()
                                            }
                                    },
                                    label = { Text("#${sIdx + 1}", maxLines = 1) },
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val chosen = validSelectedIndices.map { glyphStrokes[it] }
                    if (chosen.isNotEmpty()) {
                        callbacks.onInsertStrokes(chosen)
                    }
                },
                enabled = validSelectedIndices.isNotEmpty() && !state.isLoading,
            ) {
                Text("Insert (${validSelectedIndices.size})")
            }
        },
        dismissButton = {
            TextButton(onClick = callbacks.onDismissDialog) {
                Text("Cancel")
            }
        },
    )
}

private const val MAX_QUICK_CANDIDATES: Int = 10
