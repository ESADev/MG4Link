package com.andrerinas.openheadunit.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class ViewScaleTest {
    /** A video pixel must be as wide as it is high on the screen, in every size of view. */
    @Test fun `a picture keeps its shape in a view of any width`() {
        for ((w, h) in listOf(1920 to 1080, 1280 to 720)) for (view in listOf(800, 1000, 1256, 1556, 1920)) {
            val scale = maxOf(1f, view.toFloat() / w, 720f / h)
            val pixelW = view * HeadUnitScreenConfig.viewScale(w, scale, view) / w
            val pixelH = 720 * HeadUnitScreenConfig.viewScale(h, scale, 720) / h
            assertEquals("${w}x$h in $view", pixelW, pixelH, 0.001f)
        }
    }

    @Test fun `the full screen keeps the scale it had`() {
        assertEquals(1f, HeadUnitScreenConfig.viewScale(1920, 1f, 1920), 0f)
        assertEquals(1.5f, HeadUnitScreenConfig.viewScale(1080, 1f, 720), 0f)
    }
}
