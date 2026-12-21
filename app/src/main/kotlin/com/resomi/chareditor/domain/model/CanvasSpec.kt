package com.resomi.chareditor.domain.model

/**
 * Shared 512x512 canvas geometry and rendering constants matching v1 CharEditor and arthurhsu/calligraphy.
 */
object CanvasSpec {
    const val GRID_SIZE: Int = 512
    const val MIN_COORD: Int = 0
    const val MAX_COORD: Int = GRID_SIZE - 1
    const val CENTER: Int = GRID_SIZE / 2

    // Verified against v1 SVGMLPath (width=16, round cap) and calligraphy stroke.js.
    const val DEFAULT_STROKE_WIDTH: Float = 16f
}
