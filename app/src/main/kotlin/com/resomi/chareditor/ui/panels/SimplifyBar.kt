package com.resomi.chareditor.ui.panels

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.resomi.chareditor.domain.math.StrokeSimplifier
import com.resomi.chareditor.domain.model.Pt
import com.resomi.chareditor.ui.editor.MAX_SIMPLIFY_TOLERANCE
import java.util.Locale

/**
 * Interactive non-destructive stroke optimization bar showing live point reduction,
 * max spline deviation error, a real-time tolerance slider, and "Prune 1 Safest Point".
 */
@Composable
fun SimplifyBar(
    baselinePointCount: Int,
    currentStrokeDots: List<Pt>,
    maxErrorPx: Double,
    tolerance: Double,
    hasRawDetailRecovery: Boolean,
    isTransientPreview: Boolean,
    onToleranceChange: (Double) -> Unit,
    onToleranceCommit: () -> Unit,
    onCancelPreview: () -> Unit,
    onPruneSafestPoint: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val latestOnCancelPreview by rememberUpdatedState(onCancelPreview)
    DisposableEffect(Unit) {
        onDispose { latestOnCancelPreview() }
    }

    val pruneCandidate =
        remember(currentStrokeDots, isTransientPreview) {
            if (isTransientPreview) null else StrokeSimplifier.findSafestPointToPrune(currentStrokeDots)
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
            text = "$baselinePointCount pts → ${currentStrokeDots.size} pts · max err ${errText}px",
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

        val pruneLabel =
            when {
                isTransientPreview -> "Prune 1 Safest Point"
                pruneCandidate != null -> {
                    val deltaText = String.format(Locale.US, "%.1f", pruneCandidate.error)
                    "Prune 1 Safest Point (+${deltaText}px)"
                }
                else -> "No Removable Interior Points"
            }
        OutlinedButton(
            onClick = onPruneSafestPoint,
            enabled = pruneCandidate != null,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(text = pruneLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
