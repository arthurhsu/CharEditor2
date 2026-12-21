package com.resomi.chareditor.ui.panels

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.resomi.chareditor.domain.model.Stroke
import com.resomi.chareditor.ui.editor.CachedStrokeGeometry
import com.resomi.chareditor.ui.editor.StudioPalette
import com.resomi.chareditor.ui.editor.drawCachedStrokes
import com.resomi.chareditor.ui.editor.precomputeStrokeGeometry

/**
 * Simultaneous Small (36dp), Medium (72dp), and Large (140dp) live optical-balance previews.
 */
@Composable
fun PreviewStrip(
    strokes: List<Stroke>,
    darkBackground: Boolean,
    onToggleBackground: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bgColor = if (darkBackground) StudioPalette.PaperDark else StudioPalette.PaperLight
    val inkColor = if (darkBackground) StudioPalette.InkDark else StudioPalette.InkLight
    val borderColor = MaterialTheme.colorScheme.outlineVariant
    val cachedStrokes = remember(strokes) { precomputeStrokeGeometry(strokes) }
    val totalPoints = remember(strokes) { strokes.sumOf { it.dots.size } }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Previews · ${strokes.size} st · $totalPoints pts",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = onToggleBackground) {
                Text(text = if (darkBackground) "Light BG" else "Dark BG")
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.Bottom,
        ) {
            PreviewTile(
                label = "36dp",
                tileSize = 36.dp,
                cachedStrokes = cachedStrokes,
                bgColor = bgColor,
                inkColor = inkColor,
                borderColor = borderColor,
            )
            PreviewTile(
                label = "72dp",
                tileSize = 72.dp,
                cachedStrokes = cachedStrokes,
                bgColor = bgColor,
                inkColor = inkColor,
                borderColor = borderColor,
            )
            PreviewTile(
                label = "140dp",
                tileSize = 140.dp,
                cachedStrokes = cachedStrokes,
                bgColor = bgColor,
                inkColor = inkColor,
                borderColor = borderColor,
            )
        }
    }
}

@Composable
private fun PreviewTile(
    label: String,
    tileSize: Dp,
    cachedStrokes: List<CachedStrokeGeometry>,
    bgColor: Color,
    inkColor: Color,
    borderColor: Color,
) {
    val reusablePath = remember { Path() }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Canvas(
            modifier =
                Modifier
                    .size(tileSize)
                    .clipToBounds()
                    .background(bgColor)
                    .border(1.dp, borderColor),
        ) {
            drawCachedStrokes(
                cachedStrokes = cachedStrokes,
                inkColor = inkColor,
                reusablePath = reusablePath,
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
