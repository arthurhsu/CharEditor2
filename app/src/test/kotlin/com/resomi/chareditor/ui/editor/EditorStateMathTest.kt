package com.resomi.chareditor.ui.editor

import com.resomi.chareditor.domain.model.Pt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EditorStateMathTest {
    @Test
    fun canvasViewport_zoomAndPanKeepsFocalPointStableOnNon512StageAndAcrossResize() {
        val stage = 768f
        val initial = CanvasViewport()
        assertEquals(Pt(256, 256), initial.screenToCanvasPt(384f, 384f, stage))

        // Simultaneous 2x zoom + pan (+60, -30) around pre-pan focal point (192, 192) -> canvas Pt(128, 128).
        val transformed =
            initial.zoomAndPan(
                zoomFactor = 2f,
                panDeltaX = 60f,
                panDeltaY = -30f,
                focalX = 192f,
                focalY = 192f,
                stageSizePx = stage,
            )
        assertEquals(2f, transformed.zoom, 1e-5f)
        // After panning (+60, -30), the canvas point under old focal (192, 192) now sits at (252, 162).
        assertEquals(Pt(128, 128), transformed.screenToCanvasPt(252f, 162f, stage))

        // Resizing stage from 768px to 1024px preserves exact relative canvas coordinates with normalized pan.
        assertEquals(Pt(128, 128), transformed.screenToCanvasPt(252f * 1024f / 768f, 162f * 1024f / 768f, 1024f))

        // Invalid inputs (NaN / non-positive stage) do not poison viewport state.
        assertEquals(transformed, transformed.zoomAndPan(Float.NaN, 10f, 10f, 100f, 100f, stage))
        assertEquals(transformed, transformed.zoomAndPan(2f, Float.POSITIVE_INFINITY, 0f, 100f, 100f, stage))
        assertEquals(transformed, transformed.zoomAndPan(2f, 0f, 0f, 100f, 100f, 0f))

        // Extreme zoom clamps to MAX_ZOOM (6f); zooming back to 1f resets pan to (0, 0).
        val clampedHigh = transformed.zoomAndPan(100f, 5000f, -5000f, 384f, 384f, stage)
        assertEquals(CanvasViewport.MAX_ZOOM, clampedHigh.zoom, 1e-5f)
        val reset = clampedHigh.zoomAndPan(0.01f, 0f, 0f, 384f, 384f, stage)
        assertEquals(CanvasViewport(1f, 0f, 0f), reset)

        // Screen-space hit radius scales inversely with zoom so touch targets stay zoom-invariant.
        assertEquals(32.0, CanvasViewport(zoom = 1f).pxToCanvasUnits(48f, stage), 1e-5)
        assertEquals(16.0, CanvasViewport(zoom = 2f).pxToCanvasUnits(48f, stage), 1e-5)
        assertEquals(0.0, CanvasViewport(zoom = 2f).pxToCanvasUnits(-1f, stage), 1e-5)
    }

    @Test
    fun stabilizeTouchSamples_filtersZoomScaledLiftJitterWithinAgeWindowForTouchOnly() {
        val samples =
            listOf(
                TimedTouchSample(Pt(100, 100), uptimeMillis = 1000L),
                TimedTouchSample(Pt(200, 100), uptimeMillis = 1050L),
                TimedTouchSample(Pt(300, 100), uptimeMillis = 1100L),
                // Two tiny cascading roll samples within 30ms of release.
                TimedTouchSample(Pt(301, 101), uptimeMillis = 1108L),
                TimedTouchSample(Pt(302, 102), uptimeMillis = 1116L),
            )
        val stabilizedTouch = stabilizeTouchSamples(samples, releaseUptimeMillis = 1120L, isTouch = true, zoom = 1f)
        assertEquals(listOf(Pt(100, 100), Pt(200, 100), Pt(300, 100)), stabilizedTouch)

        // At 4x zoom, threshold tightens to 1px -> 1.41px delta is preserved as intentional precision movement.
        val highZoom = stabilizeTouchSamples(samples, releaseUptimeMillis = 1120L, isTouch = true, zoom = 4f)
        assertEquals(5, highZoom.size)

        // Samples older than 30ms before release are preserved.
        val oldSamples = stabilizeTouchSamples(samples, releaseUptimeMillis = 1200L, isTouch = true, zoom = 1f)
        assertEquals(5, oldSamples.size)

        // Mouse input keeps exact final point untouched.
        val mouseSamples = stabilizeTouchSamples(samples, releaseUptimeMillis = 1120L, isTouch = false, zoom = 1f)
        assertEquals(5, mouseSamples.size)
    }

    @Test
    fun parseCjkCharacterInput_acceptsSinglePrefixAndRejectsChainedOrOutOfRange() {
        assertEquals("永", parseCjkCharacterInput("永"))
        assertEquals("永", parseCjkCharacterInput("  6C38  "))
        assertEquals("永", parseCjkCharacterInput("6c38"))
        assertEquals("永", parseCjkCharacterInput("U+6C38"))
        assertEquals("永", parseCjkCharacterInput("0x6c38"))
        assertEquals("\u4000", parseCjkCharacterInput("4000"))
        assertEquals("\u9FFF", parseCjkCharacterInput("9FFF"))

        assertNull(parseCjkCharacterInput(""))
        assertNull(parseCjkCharacterInput("U+0x6C38"))
        assertNull(parseCjkCharacterInput("A"))
        assertNull(parseCjkCharacterInput("3FFF"))
        assertNull(parseCjkCharacterInput("A000"))
        assertNull(parseCjkCharacterInput("一二"))
        assertNull(parseCjkCharacterInput("ZZZZ"))
    }
}
