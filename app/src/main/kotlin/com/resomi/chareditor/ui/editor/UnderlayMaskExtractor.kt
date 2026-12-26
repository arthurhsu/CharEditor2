package com.resomi.chareditor.ui.editor

import android.graphics.Color
import com.resomi.chareditor.data.local.FileUnderlayStore
import com.resomi.chareditor.domain.math.BinaryInkMask
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Decodes a cached reference underlay image and extracts a [BinaryInkMask].
 * - Transparent-background PNGs (border predominantly transparent) segment directly via alpha.
 * - Opaque scans/photos sample the border median background color and separate ink via Otsu's
 *   valley-midpoint threshold over background color/luminance distance.
 */
object UnderlayMaskExtractor {
    const val DEFAULT_MAX_MASK_DIM_PX: Int = 256
    private const val MIN_INK_ALPHA: Int = 64
    private const val MIN_DISTANCE_THRESHOLD: Int = 48
    private const val MAX_DISTANCE_THRESHOLD: Int = 180
    private const val BORDER_SAMPLE_RING_PX: Int = 2
    private const val OTSU_TIE_EPSILON: Double = 1e-9

    fun extractInkMask(
        file: File,
        maxDimensionPx: Int = DEFAULT_MAX_MASK_DIM_PX,
    ): BinaryInkMask? {
        val bitmap = FileUnderlayStore.decodeDownsampledBitmap(file, maxDimensionPx = maxDimensionPx) ?: return null
        return try {
            val w = bitmap.width
            val h = bitmap.height
            if (w <= 0 || h <= 0) return null
            val pixels = IntArray(w * h)
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            extractFromArgbPixels(pixels, w, h)
        } finally {
            bitmap.recycle()
        }
    }

    internal fun extractFromArgbPixels(
        pixels: IntArray,
        width: Int,
        height: Int,
    ): BinaryInkMask {
        val total = width * height
        val borderStats = analyzeBorder(pixels, width, height)

        // Transparent-background PNG (even if ink touches part of the border): foreground is opaque ink.
        if (borderStats.transparentCount * 2 >= borderStats.totalCount) {
            val ink = BooleanArray(total) { i -> Color.alpha(pixels[i]) >= MIN_INK_ALPHA }
            return BinaryInkMask(width = width, height = height, ink = ink)
        }

        val bgR = borderStats.bgR
        val bgG = borderStats.bgG
        val bgB = borderStats.bgB
        val lumaBg = (299 * bgR + 587 * bgG + 114 * bgB) / 1000

        val distances = IntArray(total)
        val hist = IntArray(256)
        for (i in 0 until total) {
            val argb = pixels[i]
            val a = Color.alpha(argb)
            if (a < MIN_INK_ALPHA) {
                distances[i] = 0
                hist[0]++
                continue
            }
            val r = Color.red(argb)
            val g = Color.green(argb)
            val b = Color.blue(argb)
            // Max-channel + luminance difference catches both colored ink (e.g. blue) and gray/black ink.
            val maxDiff = max(abs(r - bgR), max(abs(g - bgG), abs(b - bgB)))
            val lumaPx = (299 * r + 587 * g + 114 * b) / 1000
            val dist = max(maxDiff, abs(lumaBg - lumaPx)).coerceIn(0, 255)
            distances[i] = dist
            hist[dist]++
        }

        val threshold = computeOtsuThreshold(hist, total).coerceIn(MIN_DISTANCE_THRESHOLD, MAX_DISTANCE_THRESHOLD)
        val ink =
            BooleanArray(total) { i ->
                Color.alpha(pixels[i]) >= MIN_INK_ALPHA && distances[i] > threshold
            }
        return BinaryInkMask(width = width, height = height, ink = ink)
    }

    private data class BorderStats(
        val totalCount: Int,
        val transparentCount: Int,
        val bgR: Int,
        val bgG: Int,
        val bgB: Int,
    )

    private fun analyzeBorder(
        pixels: IntArray,
        width: Int,
        height: Int,
    ): BorderStats {
        val rs = ArrayList<Int>(width * 4)
        val gs = ArrayList<Int>(width * 4)
        val bs = ArrayList<Int>(width * 4)
        val ring = min(BORDER_SAMPLE_RING_PX, min(width, height) / 2).coerceAtLeast(1)
        var totalBorder = 0
        var transparentBorder = 0

        for (y in 0 until height) {
            val isTopOrBottom = y < ring || y >= height - ring
            for (x in 0 until width) {
                if (!isTopOrBottom && x >= ring && x < width - ring) continue
                totalBorder++
                val argb = pixels[y * width + x]
                if (Color.alpha(argb) < MIN_INK_ALPHA) {
                    transparentBorder++
                    continue
                }
                rs.add(Color.red(argb))
                gs.add(Color.green(argb))
                bs.add(Color.blue(argb))
            }
        }
        if (rs.isEmpty()) {
            return BorderStats(totalBorder, transparentBorder, 255, 255, 255)
        }
        rs.sort()
        gs.sort()
        bs.sort()
        val mid = rs.size / 2
        return BorderStats(totalBorder, transparentBorder, rs[mid], gs[mid], bs[mid])
    }

    /**
     * Standard Otsu threshold returning the midpoint of any optimal plateau (`0..t` background,
     * `(t + 1)..255` foreground) so shaded background pixels are not misclassified on valley edges.
     */
    private fun computeOtsuThreshold(
        hist: IntArray,
        totalCount: Int,
    ): Int {
        if (totalCount <= 0) return MIN_DISTANCE_THRESHOLD
        var sumAll = 0.0
        for (i in 0..255) {
            sumAll += i.toDouble() * hist[i]
        }
        var sumB = 0.0
        var wB = 0
        var maxBetween = -1.0
        var bestLow = MIN_DISTANCE_THRESHOLD
        var bestHigh = MIN_DISTANCE_THRESHOLD

        for (t in 0..255) {
            wB += hist[t]
            if (wB == 0) continue
            val wF = totalCount - wB
            if (wF == 0) break
            sumB += t.toDouble() * hist[t]
            val mB = sumB / wB
            val mF = (sumAll - sumB) / wF
            val diff = mB - mF
            val between = wB.toDouble() * wF.toDouble() * diff * diff
            if (between > maxBetween + OTSU_TIE_EPSILON) {
                maxBetween = between
                bestLow = t
                bestHigh = t
            } else if (maxBetween >= 0.0 && abs(between - maxBetween) <= OTSU_TIE_EPSILON) {
                bestHigh = t
            }
        }
        return (bestLow + bestHigh) / 2
    }
}
