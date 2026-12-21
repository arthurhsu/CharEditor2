package com.resomi.chareditor.ui.panels

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.resomi.chareditor.domain.model.GlyphTag
import com.resomi.chareditor.domain.model.TagCategory

/**
 * Categorized 3-group glyph tag picker enforcing [GlyphTag] mutual exclusivity
 * across 書體 (script style), 變體 (variant), and 品質 (quality).
 */
@Composable
fun TagPanel(
    tags: List<String>,
    enabled: Boolean,
    onToggleTag: (GlyphTag) -> Unit,
    modifier: Modifier = Modifier,
) {
    val unknownTags = tags.filter { GlyphTag.fromLabel(it) == null }.distinct()

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "Glyph Tags",
            style = MaterialTheme.typography.titleSmall,
        )

        TagCategoryGroup(
            title = "書體 (Script)",
            category = TagCategory.SCRIPT_STYLE,
            tags = tags,
            enabled = enabled,
            onToggleTag = onToggleTag,
        )
        TagCategoryGroup(
            title = "變體 (Variant)",
            category = TagCategory.VARIANT,
            tags = tags,
            enabled = enabled,
            onToggleTag = onToggleTag,
        )
        TagCategoryGroup(
            title = "品質 (Quality)",
            category = TagCategory.QUALITY,
            tags = tags,
            enabled = enabled,
            onToggleTag = onToggleTag,
        )

        if (unknownTags.isNotEmpty()) {
            Text(
                text = "Legacy tags: ${unknownTags.joinToString(", ")}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TagCategoryGroup(
    title: String,
    category: TagCategory,
    tags: List<String>,
    enabled: Boolean,
    onToggleTag: (GlyphTag) -> Unit,
) {
    val activeTag = GlyphTag.activeIn(tags, category)
    val options = GlyphTag.tagsIn(category)

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            for (tag in options) {
                FilterChip(
                    selected = activeTag == tag,
                    enabled = enabled,
                    onClick = { onToggleTag(tag) },
                    label = { Text(tag.label, maxLines = 1) },
                )
            }
        }
    }
}
