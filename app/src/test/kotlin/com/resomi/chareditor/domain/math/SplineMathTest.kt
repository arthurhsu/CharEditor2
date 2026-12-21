package com.resomi.chareditor.domain.math

import com.resomi.chareditor.domain.model.Pt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class SplineMathTest {
    @Test
    fun computeSvgSplines_matchesV1Fixture4E8C_exactly() {
        val stroke1 = listOf(Pt(167, 187), Pt(228, 195), Pt(289, 179), Pt(332, 162))
        val expected1 =
            listOf(
                "M 167 187 C 186.93 191.78 206.87 196.56 228 195",
                "M 228 195 C 249.13 193.44 271.47 185.56 289 179",
                "M 289 179 C 306.53 172.44 319.27 167.22 332 162",
            )
        assertEquals(expected1, SplineMath.computeSvgSplines(stroke1))

        val stroke2 =
            listOf(
                Pt(66, 358),
                Pt(129, 345),
                Pt(191, 333),
                Pt(256, 321),
                Pt(319, 308),
                Pt(390, 305),
                Pt(443, 321),
            )
        // Compact #.## strips trailing zeros from .20/.50/.70/.30 while preserving exact values.
        val expected2 =
            listOf(
                "M 66 358 C 87.2 353.59 108.39 349.19 129 345",
                "M 129 345 C 149.61 340.81 169.63 336.85 191 333",
                "M 191 333 C 212.37 329.15 235.08 325.41 256 321",
                "M 256 321 C 276.92 316.59 296.06 311.5 319 308",
                "M 319 308 C 341.94 304.5 368.7 302.57 390 305",
                "M 390 305 C 411.3 307.43 427.15 314.21 443 321",
            )
        assertEquals(expected2, SplineMath.computeSvgSplines(stroke2))
    }

    @Test
    fun computeSvgSplines_edgeCases_zeroOneAndTwoPoints() {
        assertTrue(SplineMath.computeSvgSplines(emptyList()).isEmpty())
        assertTrue(SplineMath.computeSvgSplines(listOf(Pt(100, 200))).isEmpty())
        assertEquals(
            listOf("M 10 20 C 10 20 400 500 400 500"),
            SplineMath.computeSvgSplines(listOf(Pt(10, 20), Pt(400, 500))),
        )
    }

    @Test
    fun computeSvgSplines_deduplicatesAdjacentButPreservesClosedLoop() {
        val allSame = listOf(Pt(50, 50), Pt(50, 50), Pt(50, 50))
        assertTrue(SplineMath.computeSvgSplines(allSame).isEmpty())

        val withDuplicates = listOf(Pt(0, 0), Pt(0, 0), Pt(256, 256), Pt(511, 511), Pt(511, 511))
        val clean = listOf(Pt(0, 0), Pt(256, 256), Pt(511, 511))
        assertEquals(SplineMath.computeSvgSplines(clean), SplineMath.computeSvgSplines(withDuplicates))

        // Non-adjacent duplicate endpoint (closed loop) must produce all 3 segments.
        val closedLoop = listOf(Pt(100, 100), Pt(300, 100), Pt(200, 300), Pt(100, 100))
        assertEquals(3, SplineMath.computeSegments(closedLoop).size)
    }

    @Test
    fun formatNumber_isLocaleIndependentHandlesHalfUpAndZeroBoundaries() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.FRANCE)
            assertEquals("123.45", SplineMath.formatNumber(123.454))
            assertEquals("123.46", SplineMath.formatNumber(123.456))
            assertEquals("232.43", SplineMath.formatNumber(232.425))
            assertEquals("123.4", SplineMath.formatNumber(123.400))
            assertEquals("100", SplineMath.formatNumber(100.0))
            assertEquals("123", SplineMath.formatNumber(123.001))
            assertEquals("0", SplineMath.formatNumber(-0.0))
            assertEquals("0", SplineMath.formatNumber(-0.004))
            assertEquals("-0.01", SplineMath.formatNumber(-0.005))
            assertEquals("-0.01", SplineMath.formatNumber(-0.006))
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun formatNumber_rejectsNaN() {
        SplineMath.formatNumber(Double.NaN)
    }

    @Test(expected = IllegalArgumentException::class)
    fun formatNumber_rejectsInfinity() {
        SplineMath.formatNumber(Double.POSITIVE_INFINITY)
    }

    @Test
    fun computeSegments_preservesCanvasBoundaryEndpoints() {
        val dots = listOf(Pt(0, 0), Pt(255, 128), Pt(511, 511))
        val segments = SplineMath.computeSegments(dots)
        assertEquals(2, segments.size)
        assertEquals(0.0, segments.first().x1, 0.0)
        assertEquals(0.0, segments.first().y1, 0.0)
        assertEquals(511.0, segments.last().x2, 0.0)
        assertEquals(511.0, segments.last().y2, 0.0)
    }
}
