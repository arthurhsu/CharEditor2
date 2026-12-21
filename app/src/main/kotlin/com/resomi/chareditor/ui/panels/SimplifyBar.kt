package com.resomi.chareditor.ui.panels

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.resomi.chareditor.ui.editor.MAX_SIMPLIFY_TOLERANCE
import java.util.Locale

/**
 * Interactive non-destructive stroke optimization bar showing live point reduction,
 * max spline deviation error, and a real-time tolerance slider.
 */
@Composable
fun SimplifyBar(
    baselinePointCount: Int,
    currentPointCount: Int,
    maxErrorPx: Double,
    tolerance: Double,
    hasRawDetailRecovery: Boolean,
    onToleranceChange: (Double) -> Unit,
    onToleranceCommit: () -> Unit,
    onCancelPreview: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val latestOnCancelPreview by rememberUpdatedState(onCancelPreview)
    DisposableEffect(Unit) {
        onDispose { latestOnCancelPreview() }
    }

    val errText = String.format(Locale.US, "%.1f", maxErrorPx)
    val tolText = String.format(Locale.US, "%.1f", tolerance)
    val maxTolFloat = MAX_SIMPLIFY_TOLERANCE.toFloat()

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = "Optimize Points",
            style = MaterialTheme.typography.titleSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = "$baselinePointCount pts → $currentPointCount pts · max err ${errText}px",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )

        Slider(
            value = tolerance.toFloat().coerceIn(0f, maxTolFloat),
            onValueChange = { onToleranceChange(it.toDouble()) },
            onValueChangeFinished = onToleranceCommit,
            enabled = baselinePointCount > 2,
            valueRange = 0f..maxTolFloat,
        )

        val hint =
            when {
                baselinePointCount <= 2 -> "Minimum 2 points reached"
                hasRawDetailRecovery -> "Tolerance ${tolText}px (drag left to recover detail)"
                else -> "Tolerance ${tolText}px"
            }
        Text(
            text = hint,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
