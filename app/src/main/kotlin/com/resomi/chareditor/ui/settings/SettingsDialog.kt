package com.resomi.chareditor.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.resomi.chareditor.data.github.PatDiagnosticReport
import com.resomi.chareditor.data.local.DataStoreGitHubPatStore

data class SettingsUiState(
    val hasGitHubPat: Boolean = false,
    val isTestingPat: Boolean = false,
    val patDiagnostic: PatDiagnosticReport? = null,
    val statusMessage: String? = null,
    val isStatusError: Boolean = false,
)

data class SettingsCallbacks(
    val onSavePat: (String) -> Unit = {},
    val onClearPat: () -> Unit = {},
    val onTestPat: (String?) -> Unit = {},
    val onClearPatDiagnostic: () -> Unit = {},
)

/**
 * Settings dialog for configuring an AndroidKeyStore-encrypted Fine-Grained GitHub PAT
 * and running live scope diagnostics against `arthurhsu/calligraphy`.
 */
@Composable
fun SettingsDialog(
    settingsState: SettingsUiState,
    driveState: DriveSyncUiState,
    callbacks: SettingsCallbacks,
    driveCallbacks: DriveSyncCallbacks,
    onDismiss: () -> Unit,
) {
    // Keep entered PAT strictly in transient memory (never rememberSaveable / SavedInstanceState).
    var patInput by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = {
            patInput = ""
            callbacks.onClearPatDiagnostic()
            onDismiss()
        },
        title = { Text("GitHub & Drive Settings") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text =
                        if (settingsState.hasGitHubPat) {
                            "GitHub PAT: Saved (AES-256-GCM encrypted)"
                        } else {
                            "GitHub PAT: Not configured"
                        },
                    style = MaterialTheme.typography.titleSmall,
                    color =
                        if (settingsState.hasGitHubPat) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                )
                Text(
                    text =
                        "Use a Fine-Grained PAT scoped strictly to arthurhsu/calligraphy " +
                            "with Contents (Read & Write) and Pull requests (Read & Write).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = patInput,
                    onValueChange = { patInput = it },
                    label = { Text("Fine-Grained PAT (github_pat_...)") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions =
                        KeyboardOptions(
                            keyboardType = KeyboardType.Password,
                            autoCorrectEnabled = false,
                        ),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        enabled = patInput.isNotBlank() && !settingsState.isTestingPat,
                        onClick = {
                            val toSave = patInput
                            if (DataStoreGitHubPatStore.isValidPatFormat(toSave)) {
                                patInput = ""
                            }
                            callbacks.onSavePat(toSave)
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Save PAT", maxLines = 1)
                    }
                    OutlinedButton(
                        enabled =
                            (patInput.isNotBlank() || settingsState.hasGitHubPat) &&
                                !settingsState.isTestingPat,
                        onClick = { callbacks.onTestPat(patInput.takeIf { it.isNotBlank() }) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (settingsState.isTestingPat) "Testing..." else "Test PAT", maxLines = 1)
                    }
                }
                if (settingsState.hasGitHubPat) {
                    TextButton(
                        enabled = !settingsState.isTestingPat,
                        onClick = {
                            patInput = ""
                            callbacks.onClearPat()
                        },
                    ) {
                        Text("Clear Saved PAT", color = MaterialTheme.colorScheme.error)
                    }
                }

                val status = settingsState.statusMessage
                if (status != null) {
                    Text(
                        text = status,
                        style = MaterialTheme.typography.bodySmall,
                        color =
                            if (settingsState.isStatusError) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                    )
                }

                val report = settingsState.patDiagnostic
                if (report != null) {
                    HorizontalDivider()
                    Text(
                        text = report.summary,
                        style = MaterialTheme.typography.bodySmall,
                        color =
                            if (report.isValid) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.error
                            },
                    )
                    if (report.userLogin != null) {
                        val pushMark = if (report.hasRepoPush) "OK" else "Missing"
                        val pullsMark = if (report.hasPullsRead) "OK" else "Missing"
                        Text(
                            text = "User: @${report.userLogin} · Push: $pushMark · PR Read: $pullsMark",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                HorizontalDivider()

                Text(
                    text =
                        if (driveState.isLinked) {
                            "Google Drive Stage Sync: Linked (DRIVE_FILE)"
                        } else {
                            "Google Drive Stage Sync: Not linked"
                        },
                    style = MaterialTheme.typography.titleSmall,
                    color =
                        if (driveState.isLinked) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                )
                Text(
                    text =
                        "Syncs CharEditor/stage/*.json and word.txt across Tablet and Android Desktop " +
                            "using non-sensitive DRIVE_FILE scope.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        enabled = !driveState.isSyncing,
                        onClick = driveCallbacks.onLinkOrSyncDrive,
                        modifier = Modifier.weight(1f),
                    ) {
                        val label =
                            when {
                                driveState.isSyncing -> "Syncing..."
                                driveState.isLinked -> "Sync Drive Now"
                                else -> "Link Google Drive"
                            }
                        Text(label, maxLines = 1)
                    }
                    if (driveState.isLinked) {
                        OutlinedButton(
                            enabled = !driveState.isSyncing,
                            onClick = driveCallbacks.onUnlinkDrive,
                        ) {
                            Text("Unlink", maxLines = 1)
                        }
                    }
                }
                val driveMsg = driveState.statusMessage
                if (driveMsg != null) {
                    Text(
                        text = driveMsg,
                        style = MaterialTheme.typography.bodySmall,
                        color =
                            if (driveState.isStatusError) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    patInput = ""
                    callbacks.onClearPatDiagnostic()
                    onDismiss()
                },
            ) {
                Text("Close")
            }
        },
    )
}
