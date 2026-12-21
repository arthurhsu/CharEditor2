package com.resomi.chareditor.domain.model

enum class TagCategory {
    SCRIPT_STYLE,
    VARIANT,
    QUALITY,
}

enum class GlyphTag(
    val label: String,
    val category: TagCategory,
) {
    KAI("楷", TagCategory.SCRIPT_STYLE),
    XING("行", TagCategory.SCRIPT_STYLE),
    CAO("草", TagCategory.SCRIPT_STYLE),
    YI("異", TagCategory.VARIANT),
    RI("日", TagCategory.VARIANT),
    JIAN("簡", TagCategory.VARIANT),
    YOU("優", TagCategory.QUALITY),
    GAI("改", TagCategory.QUALITY),
    ;

    companion object {
        private val byLabel: Map<String, GlyphTag> = entries.associateBy { it.label }

        fun fromLabel(label: String): GlyphTag? = byLabel[label]

        fun tagsIn(category: TagCategory): List<GlyphTag> = entries.filter { it.category == category }

        /**
         * Returns the active tag in [category] using the same first-seen precedence as [toggle].
         */
        fun activeIn(
            tags: List<String>,
            category: TagCategory,
        ): GlyphTag? {
            for (raw in tags) {
                val known = fromLabel(raw)
                if (known != null && known.category == category) {
                    return known
                }
            }
            return null
        }

        /**
         * Updates [currentTags] by applying [target] with category mutual exclusivity:
         * - [TagCategory.SCRIPT_STYLE] always keeps 1 active style.
         * - [TagCategory.VARIANT] and [TagCategory.QUALITY] allow 0 or 1 active tag.
         * Unknown legacy tags are preserved verbatim at the end.
         */
        fun toggle(
            currentTags: List<String>,
            target: GlyphTag,
        ): List<String> {
            val selectedByCategory = mutableMapOf<TagCategory, GlyphTag>()
            val unknownTags = mutableListOf<String>()
            for (raw in currentTags) {
                val known = fromLabel(raw)
                if (known == null) {
                    if (raw !in unknownTags) unknownTags += raw
                } else {
                    selectedByCategory.putIfAbsent(known.category, known)
                }
            }

            val existing = selectedByCategory[target.category]
            if (existing == target) {
                if (target.category != TagCategory.SCRIPT_STYLE) {
                    selectedByCategory.remove(target.category)
                }
            } else {
                selectedByCategory[target.category] = target
            }

            if (TagCategory.SCRIPT_STYLE !in selectedByCategory) {
                selectedByCategory[TagCategory.SCRIPT_STYLE] = KAI
            }

            return buildList {
                for (category in TagCategory.entries) {
                    selectedByCategory[category]?.let { add(it.label) }
                }
                addAll(unknownTags)
            }
        }
    }
}
