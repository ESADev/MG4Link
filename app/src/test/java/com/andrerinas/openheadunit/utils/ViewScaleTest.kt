package com.andrerinas.openheadunit.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewScaleTest {
    /** A video pixel must be as wide as it is high on the screen, in every size of view. */
    @Test fun `a picture keeps its shape in a view of any width`() {
        for ((w, h) in listOf(1920 to 1080, 1280 to 720, 800 to 480)) for (view in listOf(800, 1000, 1256, 1556, 1920)) {
            val scale = HeadUnitScreenConfig.uniformFillScale(w, h, view, 720)
            val pixelW = view * HeadUnitScreenConfig.viewScale(w, scale, view) / w
            val pixelH = 720 * HeadUnitScreenConfig.viewScale(h, scale, 720) / h
            assertEquals("${w}x$h in $view", pixelW, pixelH, 0.001f)
        }
    }

    @Test fun `embedded 1080p shrinks to the narrow panel height before computing horizontal margins`() {
        val scale = HeadUnitScreenConfig.uniformFillScale(1920, 1080, 800, 720)
        assertEquals(720f, 1080 * scale, 0.01f)
        assertEquals(1200f, 800 / scale, 0.01f)
    }

    @Test fun `the full screen keeps the scale it had`() {
        assertEquals(1f, HeadUnitScreenConfig.viewScale(1920, 1f, 1920), 0f)
        assertEquals(1.5f, HeadUnitScreenConfig.viewScale(1080, 1f, 720), 0f)
    }

    @Test fun `Dash density grows only until 227 and every viewport fits the video frame`() {
        assertEquals(158, HeadUnitScreenConfig.dashPanelDisplayDensity(720))
        assertEquals(189, HeadUnitScreenConfig.dashPanelDisplayDensity(840))
        assertEquals(214, HeadUnitScreenConfig.dashPanelDisplayDensity(952))
        assertEquals(226, HeadUnitScreenConfig.dashPanelDisplayDensity(1009))
        assertEquals(227, HeadUnitScreenConfig.dashPanelDisplayDensity(1010))
        assertEquals(227, HeadUnitScreenConfig.dashPanelDisplayDensity(1920))
        for ((videoW, videoH) in listOf(1920 to 1080, 1280 to 720, 800 to 480)) {
            val frameDpi = 133 * videoH / 720
            for (width in 720..1920) {
                val scale = HeadUnitScreenConfig.dashPanelScale(videoW, videoH, width, 720, 1920, 720)
                assertEquals(HeadUnitScreenConfig.dashPanelDisplayDensity(width).toFloat(), frameDpi * scale, 0.001f)
                assertTrue(width <= videoW * scale + 0.001f)
                assertTrue(720 <= videoH * scale + 0.001f)
            }
        }
    }
}
