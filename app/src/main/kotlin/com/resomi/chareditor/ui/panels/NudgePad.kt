package com.resomi.chareditor.ui.panels

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private val NUDGE_BUTTON_PADDING = PaddingValues(horizontal = 4.dp, vertical = 4.dp)

/**
 * Finger-friendly 1px / 5px micro-nudge D-pad for fine-tuning a selected node or stroke.
 */
@Composable
fun NudgePad(
    targetLabel: String,
    enabled: Boolean,
    onNudge: (dx: Int, dy: Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    var stepPx by rememberSaveable { mutableIntStateOf(1) }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = targetLabel,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = { stepPx = if (stepPx == 1) 5 else 1 },
                enabled = enabled,
            ) {
                Text("Step: ${stepPx}px", maxLines = 1)
            }
        }

        OutlinedButton(
            onClick = { onNudge(0, -stepPx) },
            enabled = enabled,
            contentPadding = NUDGE_BUTTON_PADDING,
            modifier = Modifier.width(64.dp),
        ) {
            Text("↑")
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedButton(
                onClick = { onNudge(-stepPx, 0) },
                enabled = enabled,
                contentPadding = NUDGE_BUTTON_PADDING,
                modifier = Modifier.width(64.dp),
            ) {
                Text("←")
            }
            OutlinedButton(
                onClick = { onNudge(stepPx, 0) },
                enabled = enabled,
                contentPadding = NUDGE_BUTTON_PADDING,
                modifier = Modifier.width(64.dp),
            ) {
                Text("→")
            }
        }

        OutlinedButton(
            onClick = { onNudge(0, stepPx) },
            enabled = enabled,
            contentPadding = NUDGE_BUTTON_PADDING,
            modifier = Modifier.width(64.dp),
        ) {
            Text("↓")
        }
    }
}
