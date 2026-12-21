package com.resomi.chareditor.domain.model

data class Pt(
    val x: Int,
    val y: Int,
) {
    fun clamped(): Pt =
        Pt(
            x = x.coerceIn(CanvasSpec.MIN_COORD, CanvasSpec.MAX_COORD),
            y = y.coerceIn(CanvasSpec.MIN_COORD, CanvasSpec.MAX_COORD),
        )
}

/**
 * Returns a fresh list with consecutive identical points removed so callers never alias mutable inputs.
 */
fun List<Pt>.deduplicateAdjacent(): List<Pt> {
    if (isEmpty()) return emptyList()
    if (size == 1) return listOf(first())
    val result = ArrayList<Pt>(size)
    for (pt in this) {
        if (result.isEmpty() || result.last() != pt) {
            result.add(pt)
        }
    }
    return result
}
