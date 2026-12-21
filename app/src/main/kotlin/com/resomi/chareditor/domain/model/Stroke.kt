package com.resomi.chareditor.domain.model

data class Stroke(
    val dots: List<Pt>,
) {
    fun deduplicatedDots(): List<Pt> = dots.deduplicateAdjacent()
}
