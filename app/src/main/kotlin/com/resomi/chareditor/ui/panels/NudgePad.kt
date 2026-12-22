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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private val NUDGE_BUTTON_PADDING = PaddingValues(horizontal = 6.dp, vertical = 4.dp)

/**
 * Finger-friendly move, enlarge/shrink, and rotate control pad for a selected node,
 * selected stroke(s), or the whole glyph.
 */
@Composable
fun NudgePad(
    targetLabel: String,
    enabled: Boolean,
    onNudge: (dx: Int, dy: Int) -> Unit,
    modifier: Modifier = Modifier,
    onScale: ((scalePercent: Double) -> Unit)? = null,
    onRotate: ((rotateDegrees: Double) -> Unit)? = null,
    onOpenNumericTransform: (() -> Unit)? = null,
) {
    var fineStep by rememberSaveable { mutableStateOf(false) }
    val moveStepPx = if (fineStep) 1 else 5
    val scaleDeltaPct = if (fineStep) 2.0 else 5.0
    val rotateStepDeg = if (fineStep) 1.0 else 5.0

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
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
                onClick = { fineStep = !fineStep },
                enabled = enabled,
                contentPadding = NUDGE_BUTTON_PADDING,
            ) {
                val label =
                    if (onScale != null) {
                        if (fineStep) "Fine (1px/2%)" else "Step (5px/5%)"
                    } else {
                        "Step: ${moveStepPx}px"
                    }
                Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false)
            }
        }

        OutlinedButton(
            onClick = { onNudge(0, -moveStepPx) },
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
                onClick = { onNudge(-moveStepPx, 0) },
                enabled = enabled,
                contentPadding = NUDGE_BUTTON_PADDING,
                modifier = Modifier.width(64.dp),
            ) {
                Text("←")
            }
            OutlinedButton(
                onClick = { onNudge(moveStepPx, 0) },
                enabled = enabled,
                contentPadding = NUDGE_BUTTON_PADDING,
                modifier = Modifier.width(64.dp),
            ) {
                Text("→")
            }
        }

        OutlinedButton(
            onClick = { onNudge(0, moveStepPx) },
            enabled = enabled,
            contentPadding = NUDGE_BUTTON_PADDING,
            modifier = Modifier.width(64.dp),
        ) {
            Text("↓")
        }

        if (onScale != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedButton(
                    onClick = { onScale(100.0 - scaleDeltaPct) },
                    enabled = enabled,
                    contentPadding = NUDGE_BUTTON_PADDING,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = "− Shrink",
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                OutlinedButton(
                    onClick = { onScale(100.0 + scaleDeltaPct) },
                    enabled = enabled,
                    contentPadding = NUDGE_BUTTON_PADDING,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = "+ Enlarge",
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        if (onRotate != null || onOpenNumericTransform != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (onRotate != null) {
                    OutlinedButton(
                        onClick = { onRotate(-rotateStepDeg) },
                        enabled = enabled,
                        contentPadding = NUDGE_BUTTON_PADDING,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            text = "↺ ${rotateStepDeg.toInt()}°",
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    OutlinedButton(
                        onClick = { onRotate(rotateStepDeg) },
                        enabled = enabled,
                        contentPadding = NUDGE_BUTTON_PADDING,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            text = "↻ ${rotateStepDeg.toInt()}°",
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (onOpenNumericTransform != null) {
                    OutlinedButton(
                        onClick = onOpenNumericTransform,
                        enabled = enabled,
                        contentPadding = NUDGE_BUTTON_PADDING,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            text = "Exact...",
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}
