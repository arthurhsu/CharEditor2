package com.resomi.chareditor.ui.browser

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.resomi.chareditor.data.local.DraftEntity
import com.resomi.chareditor.ui.editor.displayLabel
import com.resomi.chareditor.ui.editor.parseCjkCharacterInput

/**
 * Lightweight Phase 2 character switcher accepting a single BMP CJK character or 4-hex codepoint
 * and listing local Room drafts with two-step delete confirmation.
 */
@Composable
fun OpenCharDialog(
    drafts: List<DraftEntity>,
    currentCode: String?,
    isLoadingRemote: Boolean,
    onOpenOrCreate: (String) -> Boolean,
    onLoadFromGitHub: (String) -> Boolean,
    onOpenDraft: (String) -> Unit,
    onDeleteDraft: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var input by rememberSaveable { mutableStateOf("") }
    var pendingDeleteCode by rememberSaveable { mutableStateOf<String?>(null) }
    val parsed = parseCjkCharacterInput(input)
    val showError = input.isNotBlank() && parsed == null

    fun submitInput() {
        if (parsed != null && !isLoadingRemote && onOpenOrCreate(input)) {
            onDismiss()
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Select Character") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "Opens your local draft or existing GitHub asset, or starts blank to draw.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    label = { Text("CJK char or hex (e.g. 永 / 6C38)") },
                    singleLine = true,
                    isError = showError,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(onGo = { submitInput() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Button(
                        enabled = parsed != null && !isLoadingRemote,
                        onClick = ::submitInput,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (isLoadingRemote) "Loading..." else "Open", maxLines = 1)
                    }
                    OutlinedButton(
                        enabled = parsed != null && !isLoadingRemote,
                        onClick = {
                            if (parsed != null && onLoadFromGitHub(input)) {
                                onDismiss()
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("GitHub Raw", maxLines = 1)
                    }
                }
                if (showError) {
                    Text(
                        text = "Enter one BMP CJK character (U+4000-U+9FFF) or 4-hex code.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                HorizontalDivider()
                Text(
                    text = "Local Drafts (${drafts.size})",
                    style = MaterialTheme.typography.titleSmall,
                )

                if (drafts.isEmpty()) {
                    Text(
                        text = "No saved local drafts yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().heightIn(max = 220.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(drafts, key = { it.code }) { draft ->
                            Row(
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            onOpenDraft(draft.code)
                                            onDismiss()
                                        }.padding(vertical = 6.dp, horizontal = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    val activeSuffix = if (currentCode != null && draft.code == currentCode) " (open)" else ""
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
                                        TextButton(
                                            onClick = {
                                                pendingDeleteCode = null
                                                onDeleteDraft(draft.code)
                                            },
                                        ) {
                                            Text("Confirm", color = MaterialTheme.colorScheme.error)
                                        }
                                        TextButton(onClick = { pendingDeleteCode = null }) {
                                            Text("Cancel")
                                        }
                                    }
                                } else {
                                    TextButton(onClick = { pendingDeleteCode = draft.code }) {
                                        Text("Delete")
                                    }
                                }
                            }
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
