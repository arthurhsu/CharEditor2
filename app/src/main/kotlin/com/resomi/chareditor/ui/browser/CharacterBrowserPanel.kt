package com.resomi.chareditor.ui.browser

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.resomi.chareditor.data.local.CachedCharSummary
import com.resomi.chareditor.data.local.DraftEntity
import com.resomi.chareditor.data.local.WordPriorityEntity
import com.resomi.chareditor.domain.model.GlyphTag
import com.resomi.chareditor.ui.editor.displayLabel

private val COMPACT_BTN_PADDING = PaddingValues(horizontal = 8.dp, vertical = 4.dp)

/**
 * Tabbed Character Browser for the Right Studio Panel:
 * - Priority Queue (`word.txt`): missing high-frequency characters first + Random Top 50 + SAF import.
 * - Drafts: local Room drafts with tag filtering and 2-step delete.
 * - GitHub (`data/`): synced tree entries with local Room tag filter and index coverage counter.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CharacterBrowserPanel(
    browserState: BrowserUiState,
    drafts: List<DraftEntity>,
    currentCode: String,
    isLoadingRemote: Boolean,
    onOpenOrCreateCharacter: (String) -> Boolean,
    onLoadFromGitHub: (String) -> Boolean,
    onOpenDraft: (String) -> Unit,
    onDeleteDraft: (String) -> Unit,
    onSyncGitHubIndex: () -> Unit,
    onImportWordListClick: () -> Unit,
    onSearchFocusChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    onSyncFullZipIndex: () -> Unit = {},
) {
    var activeTab by rememberSaveable { mutableStateOf(BrowserTab.PRIORITY) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var selectedTagNames by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var pendingDeleteCode by rememberSaveable { mutableStateOf<String?>(null) }
    val focusManager = LocalFocusManager.current

    DisposableEffect(Unit) {
        onDispose { onSearchFocusChanged(false) }
    }

    val selectedTags =
        remember(selectedTagNames) {
            selectedTagNames.mapNotNull { name -> GlyphTag.entries.firstOrNull { it.name == name } }.toSet()
        }

    Column(
        modifier = modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            BrowserSubTabButton(
                label = "Queue",
                selected = activeTab == BrowserTab.PRIORITY,
                onClick = { activeTab = BrowserTab.PRIORITY },
                modifier = Modifier.weight(1f),
            )
            BrowserSubTabButton(
                label = "Drafts",
                selected = activeTab == BrowserTab.DRAFTS,
                onClick = { activeTab = BrowserTab.DRAFTS },
                modifier = Modifier.weight(1f),
            )
            BrowserSubTabButton(
                label = "GitHub",
                selected = activeTab == BrowserTab.GITHUB,
                onClick = { activeTab = BrowserTab.GITHUB },
                modifier = Modifier.weight(1f),
            )
        }

        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            label = { Text("Search char or hex") },
            singleLine = true,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .onFocusChanged { onSearchFocusChanged(it.hasFocus) },
        )

        if (activeTab == BrowserTab.DRAFTS || activeTab == BrowserTab.GITHUB) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                for (tag in GlyphTag.entries) {
                    val isSelected = tag in selectedTags
                    FilterChip(
                        selected = isSelected,
                        onClick = {
                            selectedTagNames =
                                if (isSelected) {
                                    selectedTagNames - tag.name
                                } else {
                                    selectedTagNames + tag.name
                                }
                        },
                        label = { Text(tag.label, maxLines = 1) },
                    )
                }
            }
        }

        HorizontalDivider()

        when (activeTab) {
            BrowserTab.PRIORITY -> {
                val draftCodes = remember(drafts) { drafts.mapTo(HashSet(drafts.size)) { it.code } }
                val cachedCodes =
                    remember(browserState.cachedChars) {
                        browserState.cachedChars.mapTo(HashSet(browserState.cachedChars.size)) { it.code }
                    }
                val prioritySnapshot =
                    remember(browserState.priorities, draftCodes, cachedCodes, searchQuery) {
                        BrowserFilters.computePriorityQueue(
                            priorities = browserState.priorities,
                            draftCodes = draftCodes,
                            cachedCodes = cachedCodes,
                            query = searchQuery,
                        )
                    }
                PriorityQueueTabContent(
                    snapshot = prioritySnapshot,
                    currentCode = currentCode,
                    hasSearchQuery = searchQuery.isNotBlank(),
                    onImportWordListClick = onImportWordListClick,
                    onOpenOrCreateCharacter = { code ->
                        focusManager.clearFocus()
                        onOpenOrCreateCharacter(code)
                    },
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            }
            BrowserTab.DRAFTS -> {
                val filteredDrafts =
                    remember(drafts, searchQuery, selectedTags) {
                        BrowserFilters.filterDrafts(drafts, searchQuery, selectedTags)
                    }
                DraftsTabContent(
                    drafts = filteredDrafts,
                    currentCode = currentCode,
                    pendingDeleteCode = pendingDeleteCode,
                    onRequestDelete = { pendingDeleteCode = it },
                    onCancelDelete = { pendingDeleteCode = null },
                    onConfirmDelete = { code ->
                        pendingDeleteCode = null
                        onDeleteDraft(code)
                    },
                    onOpenDraft = { code ->
                        focusManager.clearFocus()
                        onOpenDraft(code)
                    },
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            }
            BrowserTab.GITHUB -> {
                val filteredCached =
                    remember(browserState.cachedChars, searchQuery, selectedTags) {
                        BrowserFilters.filterCachedChars(browserState.cachedChars, searchQuery, selectedTags)
                    }
                GitHubTabContent(
                    cachedChars = filteredCached,
                    indexedCount = browserState.indexedGitHubCount,
                    totalCount = browserState.totalGitHubCount,
                    isSyncingIndex = browserState.isSyncingIndex,
                    isSyncingFullZip = browserState.isSyncingFullZip,
                    isLoadingRemote = isLoadingRemote,
                    hasTagFilter = selectedTags.isNotEmpty(),
                    onSyncGitHubIndex = onSyncGitHubIndex,
                    onSyncFullZipIndex = onSyncFullZipIndex,
                    onLoadFromGitHub = { code ->
                        focusManager.clearFocus()
                        onLoadFromGitHub(code)
                    },
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun BrowserSubTabButton(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (selected) {
        Button(
            onClick = onClick,
            contentPadding = COMPACT_BTN_PADDING,
            modifier = modifier,
        ) {
            Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    } else {
        OutlinedButton(
            onClick = onClick,
            contentPadding = COMPACT_BTN_PADDING,
            modifier = modifier,
        ) {
            Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun PriorityQueueTabContent(
    snapshot: PriorityQueueSnapshot,
    currentCode: String,
    hasSearchQuery: Boolean,
    onImportWordListClick: () -> Unit,
    onOpenOrCreateCharacter: (String) -> Boolean,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val statusText =
            if (snapshot.totalCount == 0) {
                "No word.txt imported yet"
            } else {
                "Progress: ${snapshot.completedCount} / ${snapshot.totalCount} done"
            }
        Text(
            text = statusText,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            OutlinedButton(
                onClick = onImportWordListClick,
                contentPadding = COMPACT_BTN_PADDING,
                modifier = Modifier.weight(1f),
            ) {
                Text("Import word.txt", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Button(
                onClick = {
                    val picked =
                        BrowserFilters.pickRandomFromTopN(
                            missing = snapshot.missing,
                            excludeCode = currentCode,
                        )
                    if (picked != null) {
                        onOpenOrCreateCharacter(picked.code)
                    }
                },
                enabled = snapshot.missing.isNotEmpty(),
                contentPadding = COMPACT_BTN_PADDING,
                modifier = Modifier.weight(1f),
            ) {
                Text("Random Top 50", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (snapshot.missing.isEmpty()) {
            val emptyHint =
                when {
                    snapshot.totalCount == 0 ->
                        "Import a UTF-8 word.txt list to see frequency-ordered missing characters."
                    !hasSearchQuery ->
                        "All ${snapshot.totalCount} priority characters are covered."
                    else ->
                        "No missing priority characters match the current search."
                }
            Text(
                text = emptyHint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                items(snapshot.missing, key = { it.code }) { item ->
                    PriorityCharRow(
                        item = item,
                        isCurrent = item.code == currentCode,
                        onClick = { onOpenOrCreateCharacter(item.code) },
                    )
                }
            }
        }
    }
}

@Composable
private fun PriorityCharRow(
    item: WordPriorityEntity,
    isCurrent: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(vertical = 6.dp, horizontal = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val openMarker = if (isCurrent) " (open)" else ""
        Text(
            text = "#${item.priorityRank + 1}  ${item.text}  ${item.code}$openMarker",
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun DraftsTabContent(
    drafts: List<DraftEntity>,
    currentCode: String,
    pendingDeleteCode: String?,
    onRequestDelete: (String) -> Unit,
    onCancelDelete: () -> Unit,
    onConfirmDelete: (String) -> Unit,
    onOpenDraft: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (drafts.isEmpty()) {
        Text(
            text = "No matching local drafts.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = modifier,
        )
        return
    }
    LazyColumn(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        items(drafts, key = { it.code }) { draft ->
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clickable { onOpenDraft(draft.code) }
                        .padding(vertical = 6.dp, horizontal = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    val activeSuffix = if (draft.code == currentCode) " (open)" else ""
                    Text(
                        text = "${draft.text}  ${draft.code}$activeSuffix",
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val tagLabel = draft.tagsCsv.ifBlank { "no tags" }
                    Text(
                        text = "${draft.status.displayLabel()} · $tagLabel",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (pendingDeleteCode == draft.code) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { onConfirmDelete(draft.code) }) {
                            Text("Confirm", color = MaterialTheme.colorScheme.error)
                        }
                        TextButton(onClick = onCancelDelete) {
                            Text("Cancel")
                        }
                    }
                } else {
                    TextButton(onClick = { onRequestDelete(draft.code) }) {
                        Text("Delete")
                    }
                }
            }
        }
    }
}

@Composable
private fun GitHubTabContent(
    cachedChars: List<CachedCharSummary>,
    indexedCount: Int,
    totalCount: Int,
    isSyncingIndex: Boolean,
    isSyncingFullZip: Boolean,
    isLoadingRemote: Boolean,
    hasTagFilter: Boolean,
    onSyncGitHubIndex: () -> Unit,
    onSyncFullZipIndex: () -> Unit,
    onLoadFromGitHub: (String) -> Boolean,
    modifier: Modifier = Modifier,
) {
    val isAnySyncRunning = isSyncingIndex || isSyncingFullZip
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "Indexed $indexedCount / $totalCount GitHub chars",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            OutlinedButton(
                onClick = onSyncGitHubIndex,
                enabled = !isAnySyncRunning,
                contentPadding = COMPACT_BTN_PADDING,
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = if (isSyncingIndex) "Syncing..." else "Sync Index",
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            OutlinedButton(
                onClick = onSyncFullZipIndex,
                enabled = !isAnySyncRunning,
                contentPadding = COMPACT_BTN_PADDING,
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = if (isSyncingFullZip) "Indexing ZIP..." else "Full ZIP Sync",
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (cachedChars.isEmpty()) {
            val emptyMsg =
                when {
                    totalCount == 0 -> "Tap Sync Index to fetch GitHub data/4..9 characters."
                    hasTagFilter && indexedCount < totalCount ->
                        "No locally indexed GitHub characters match selected tags. Tap Full ZIP Sync to index all tags."
                    hasTagFilter -> "No locally indexed GitHub characters match selected tags."
                    else -> "No GitHub characters match the current search."
                }
            Text(
                text = emptyMsg,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                items(cachedChars, key = { it.code }) { row ->
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !isLoadingRemote) { onLoadFromGitHub(row.code) }
                                .padding(vertical = 6.dp, horizontal = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "${row.text}  ${row.code}",
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val tagSubtitle =
                                when {
                                    row.tagsCsv == null -> "not yet indexed locally"
                                    row.tagsCsv.isEmpty() -> "indexed · no tags"
                                    else -> row.tagsCsv
                                }
                            Text(
                                text = tagSubtitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}
