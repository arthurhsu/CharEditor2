package com.resomi.chareditor.domain.model

data class Glyph(
    val tags: List<String> = listOf(GlyphTag.KAI.label),
    val strokes: List<Stroke> = emptyList(),
)
