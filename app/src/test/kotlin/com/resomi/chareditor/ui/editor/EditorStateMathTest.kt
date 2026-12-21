package com.resomi.chareditor.ui.editor

import com.resomi.chareditor.domain.model.Pt
import org.junit.Assert.assertEquals
import org.junit.Test

class EditorStateMathTest {
    @Test
    fun screenToCanvasPt_mapsAndClampsCoordinates() {
        assertEquals(Pt(256, 256), screenToCanvasPt(384f, 384f, 768f))
        assertEquals(Pt(0, 0), screenToCanvasPt(-50f, -50f, 768f))
        assertEquals(Pt(511, 511), screenToCanvasPt(900f, 900f, 768f))
        assertEquals(Pt(0, 0), screenToCanvasPt(Float.NaN, 100f, 768f))
        assertEquals(Pt(0, 0), screenToCanvasPt(100f, 100f, 0f))
    }

    @Test
    fun stabilizeTouchSamples_filtersLiftJitterWithinAgeWindowForTouchOnly() {
        val samples =
            listOf(
                TimedTouchSample(Pt(100, 100), uptimeMillis = 1000L),
                TimedTouchSample(Pt(200, 100), uptimeMillis = 1050L),
                TimedTouchSample(Pt(300, 100), uptimeMillis = 1100L),
                TimedTouchSample(Pt(301, 101), uptimeMillis = 1108L),
                TimedTouchSample(Pt(302, 102), uptimeMillis = 1116L),
            )
        val stabilizedTouch = stabilizeTouchSamples(samples, releaseUptimeMillis = 1120L, isTouch = true)
        assertEquals(listOf(Pt(100, 100), Pt(200, 100), Pt(300, 100)), stabilizedTouch)

        val oldSamples = stabilizeTouchSamples(samples, releaseUptimeMillis = 1200L, isTouch = true)
        assertEquals(5, oldSamples.size)

        val mouseSamples = stabilizeTouchSamples(samples, releaseUptimeMillis = 1120L, isTouch = false)
        assertEquals(5, mouseSamples.size)
    }
}
