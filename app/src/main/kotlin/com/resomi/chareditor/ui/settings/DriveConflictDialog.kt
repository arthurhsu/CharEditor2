package com.resomi.chareditor.ui.settings

import android.content.IntentSender
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.resomi.chareditor.data.repository.DriveConflictChoice
import com.resomi.chareditor.data.repository.DriveConflictItem

data class DriveSyncUiState(
    val isLinked: Boolean = false,
    val isSyncing: Boolean = false,
    val pendingConflicts: List<DriveConflictItem> = emptyList(),
    val pendingConsentIntent: IntentSender? = null,
    val statusMessage: String? = null,
    val isStatusError: Boolean = false,
)

data class DriveSyncCallbacks(
    val onLinkOrSyncDrive: () -> Unit = {},
    val onUnlinkDrive: () -> Unit = {},
    val onResolveConflict: (DriveConflictItem, DriveConflictChoice) -> Unit = { _, _ -> },
    val onDismissConflicts: () -> Unit = {},
)

/**
 * Clean 2-choice Google Drive conflict prompt (`Keep Local` vs `Use Drive`) displayed whenever
 * a dirty local draft's remote `stage/{CODE}.json` changed on another device.
 */
@Composable
fun DriveConflictDialog(
    conflicts: List<DriveConflictItem>,
    isBusy: Boolean,
    onResolve: (DriveConflictItem, DriveConflictChoice) -> Unit,
    onDismiss: () -> Unit,
) {
    val active = conflicts.firstOrNull() ?: return
    val remaining = conflicts.size

    AlertDialog(
        onDismissRequest = { if (!isBusy) onDismiss() },
        title = { Text("Drive Sync Conflict (${active.text} ${active.code})") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text =
                        "Both this device and Google Drive have different edits for " +
                            "${active.text} (${active.code}). Choose which version to keep.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (remaining > 1) {
                    Text(
                        text = "$remaining conflicts remaining in this sync.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        enabled = !isBusy,
                        onClick = { onResolve(active, DriveConflictChoice.KEEP_LOCAL) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Keep Local", maxLines = 1)
                    }
                    OutlinedButton(
                        enabled = !isBusy,
                        onClick = { onResolve(active, DriveConflictChoice.USE_DRIVE) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Use Drive", maxLines = 1)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, enabled = !isBusy) {
                Text("Later")
            }
        },
    )
}
