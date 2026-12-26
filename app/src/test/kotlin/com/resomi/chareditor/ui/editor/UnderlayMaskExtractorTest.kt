package com.resomi.chareditor.ui.editor

import android.graphics.Color
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UnderlayMaskExtractorTest {
    @Test
    fun extractFromArgbPixels_blankWhiteImageProducesEmptyMask() {
        val w = 32
        val h = 32
        val pixels = IntArray(w * h) { Color.WHITE }
        val mask = UnderlayMaskExtractor.extractFromArgbPixels(pixels, w, h)
        assertTrue(mask.ink.none { it })
    }

    @Test
    fun extractFromArgbPixels_blueInkOnWhitePaperAndShadedPaperSeparatesCleanly() {
        val w = 64
        val h = 64
        // Background border is white (255,255,255); interior paper shadow is gray (195,195,195, dist=60);
        // blue calligraphy ink is (0, 20, 220, dist=255). Otsu valley midpoint must exclude shadow pixels!
        val shadow = Color.rgb(195, 195, 195)
        val blueInk = Color.rgb(0, 20, 220)
        val pixels = IntArray(w * h) { Color.WHITE }
        for (y in 8..55) {
            for (x in 8..55) {
                pixels[y * w + x] = shadow
            }
        }
        for (y in 28..36) {
            for (x in 12..52) {
                pixels[y * w + x] = blueInk
            }
        }

        val mask = UnderlayMaskExtractor.extractFromArgbPixels(pixels, w, h)
        assertTrue("Center ink pixel must be detected", mask.ink[32 * w + 32])
        assertFalse("Shaded paper pixel (dist=60) must NOT be misclassified as ink", mask.ink[12 * w + 12])
        assertFalse("White border must NOT be classified as ink", mask.ink[0])
    }

    @Test
    fun extractFromArgbPixels_transparentPngWithInkTouchingBorderDetectsForegroundViaAlpha() {
        val w = 64
        val h = 64
        val pixels = IntArray(w * h) { Color.TRANSPARENT }
        val blueInk = Color.argb(255, 10, 30, 210)
        // Draw a vertical stroke running all the way to the top and bottom borders (y = 0..63).
        for (y in 0 until h) {
            for (x in 28..35) {
                pixels[y * w + x] = blueInk
            }
        }

        val mask = UnderlayMaskExtractor.extractFromArgbPixels(pixels, w, h)
        assertTrue("Ink touching top border must be detected", mask.ink[0 * w + 31])
        assertTrue("Ink in center must be detected", mask.ink[32 * w + 31])
        assertFalse("Transparent background must not be ink", mask.ink[32 * w + 4])
    }
}
