package com.resomi.chareditor.domain.math

import com.resomi.chareditor.domain.model.Pt
import com.resomi.chareditor.domain.model.deduplicateAdjacent
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.abs

data class CubicSegment(
    val x1: Double,
    val y1: Double,
    val cx1: Double,
    val cy1: Double,
    val cx2: Double,
    val cy2: Double,
    val x2: Double,
    val y2: Double,
)

/**
 * Natural cubic Bezier spline interpolation matching v1 CharEditor and arthurhsu/calligraphy.
 */
object SplineMath {
    private const val ZERO_EPSILON = 0.005

    fun computeSegments(dots: List<Pt>): List<CubicSegment> {
        val pts = dots.deduplicateAdjacent()
        if (pts.size < 2) return emptyList()
        if (pts.size == 2) {
            val a = pts[0]
            val b = pts[1]
            return listOf(
                CubicSegment(
                    x1 = a.x.toDouble(),
                    y1 = a.y.toDouble(),
                    cx1 = a.x.toDouble(),
                    cy1 = a.y.toDouble(),
                    cx2 = b.x.toDouble(),
                    cy2 = b.y.toDouble(),
                    x2 = b.x.toDouble(),
                    y2 = b.y.toDouble(),
                ),
            )
        }

        val xs = DoubleArray(pts.size) { pts[it].x.toDouble() }
        val ys = DoubleArray(pts.size) { pts[it].y.toDouble() }
        val (px1, px2) = computeControlPoints(xs)
        val (py1, py2) = computeControlPoints(ys)

        return List(pts.size - 1) { i ->
            CubicSegment(
                x1 = xs[i],
                y1 = ys[i],
                cx1 = px1[i],
                cy1 = py1[i],
                cx2 = px2[i],
                cy2 = py2[i],
                x2 = xs[i + 1],
                y2 = ys[i + 1],
            )
        }
    }

    fun computeSvgSplines(dots: List<Pt>): List<String> =
        computeSegments(dots).map { seg ->
            "M ${formatNumber(seg.x1)} ${formatNumber(seg.y1)} " +
                "C ${formatNumber(seg.cx1)} ${formatNumber(seg.cy1)} " +
                "${formatNumber(seg.cx2)} ${formatNumber(seg.cy2)} " +
                "${formatNumber(seg.x2)} ${formatNumber(seg.y2)}"
        }

    fun evaluateCubic(
        seg: CubicSegment,
        t: Double,
    ): PointD {
        val u = 1.0 - t
        val uu = u * u
        val tt = t * t
        val b0 = uu * u
        val b1 = 3.0 * uu * t
        val b2 = 3.0 * u * tt
        val b3 = tt * t
        return PointD(
            x = b0 * seg.x1 + b1 * seg.cx1 + b2 * seg.cx2 + b3 * seg.x2,
            y = b0 * seg.y1 + b1 * seg.cy1 + b2 * seg.cy2 + b3 * seg.y2,
        )
    }

    /**
     * Locale-independent compact `#.##` formatter normalizing values in (-0.005, 0.005) to `"0"`.
     */
    fun formatNumber(value: Double): String {
        require(value.isFinite()) { "Spline coordinate must be finite, got $value" }
        if (abs(value) < ZERO_EPSILON) return "0"
        return BigDecimal
            .valueOf(value)
            .setScale(2, RoundingMode.HALF_UP)
            .stripTrailingZeros()
            .toPlainString()
    }

    /**
     * Solves tridiagonal spline equations via the Thomas algorithm (identical to v1 for n >= 2).
     */
    private fun computeControlPoints(k: DoubleArray): Pair<DoubleArray, DoubleArray> {
        val n = k.size - 1
        val p1 = DoubleArray(n)
        val p2 = DoubleArray(n)
        val a = DoubleArray(n)
        val b = DoubleArray(n)
        val c = DoubleArray(n)
        val r = DoubleArray(n)

        // Left-most segment.
        a[0] = 0.0
        b[0] = 2.0
        c[0] = 1.0
        r[0] = k[0] + 2.0 * k[1]

        // Internal segments.
        for (i in 1 until n - 1) {
            a[i] = 1.0
            b[i] = 4.0
            c[i] = 1.0
            r[i] = 4.0 * k[i] + 2.0 * k[i + 1]
        }

        // Right-most segment.
        a[n - 1] = 2.0
        b[n - 1] = 7.0
        c[n - 1] = 0.0
        r[n - 1] = 8.0 * k[n - 1] + k[n]

        // Forward elimination.
        for (i in 1 until n) {
            val m = a[i] / b[i - 1]
            b[i] -= m * c[i - 1]
            r[i] -= m * r[i - 1]
        }

        // Back substitution.
        p1[n - 1] = r[n - 1] / b[n - 1]
        for (i in n - 2 downTo 0) {
            p1[i] = (r[i] - c[i] * p1[i + 1]) / b[i]
        }

        for (i in 0 until n - 1) {
            p2[i] = 2.0 * k[i + 1] - p1[i + 1]
        }
        p2[n - 1] = 0.5 * (k[n] + p1[n - 1])
        return p1 to p2
    }
}
