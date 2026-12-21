package com.resomi.chareditor.ui.panels

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.resomi.chareditor.domain.model.Glyph

/**
 * Glyph variant selector showing indexed chips with tag badges (`#0 楷`, `#1 行 異`)
 * plus `+ New`, `Duplicate`, and `Delete` (blocked when only one glyph remains).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GlyphVariantBar(
    glyphs: List<Glyph>,
    activeGlyphIndex: Int,
    enabled: Boolean,
    onSelectGlyph: (Int) -> Unit,
    onAddGlyph: () -> Unit,
    onDuplicateGlyph: () -> Unit,
    onDeleteGlyph: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            glyphs.forEachIndexed { idx, glyph ->
                val tagSuffix = glyph.tags.joinToString(" ").ifBlank { "—" }
                FilterChip(
                    selected = idx == activeGlyphIndex,
                    enabled = enabled,
                    onClick = { onSelectGlyph(idx) },
                    label = { Text("#$idx $tagSuffix", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onAddGlyph, enabled = enabled) {
                Text("+ New", maxLines = 1)
            }
            TextButton(onClick = onDuplicateGlyph, enabled = enabled) {
                Text("Duplicate", maxLines = 1)
            }
            TextButton(
                onClick = onDeleteGlyph,
                enabled = enabled && glyphs.size > 1,
            ) {
                Text(
                    text = "Delete",
                    maxLines = 1,
                    color =
                        if (enabled && glyphs.size > 1) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                        },
                )
            }
        }
    }
}
