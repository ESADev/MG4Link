package com.andrerinas.openheadunit.aap

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhantomDisplayPolicyTest {

    @Test
    fun `blanks SWI69 phantom 800x480 Display 1 when cluster is off, ON, and physical`() {
        assertTrue(
            PhantomDisplayPolicy.shouldBlank(
                clusterVideoOff = true,
                firmwareForced = false,
                clusterReadyProp = null,
                displayId = 1,
                displayValid = true,
                displayState = PhantomDisplayPolicy.DISPLAY_STATE_ON,
                displayType = PhantomDisplayPolicy.DISPLAY_TYPE_HDMI,
                width = 800,
                height = 480,
            )
        )
        // Rotated 90/270 degrees (480x800) and built-in/unknown displayType (null when hidden API absent)
        assertTrue(
            PhantomDisplayPolicy.shouldBlank(
                clusterVideoOff = true,
                firmwareForced = false,
                clusterReadyProp = "",
                displayId = 1,
                displayValid = true,
                displayState = PhantomDisplayPolicy.DISPLAY_STATE_ON,
                displayType = PhantomDisplayPolicy.DISPLAY_TYPE_BUILT_IN,
                width = 480,
                height = 800,
            )
        )
        assertTrue(
            PhantomDisplayPolicy.shouldBlank(
                clusterVideoOff = true,
                firmwareForced = false,
                clusterReadyProp = "false",
                displayId = 1,
                displayValid = true,
                displayState = PhantomDisplayPolicy.DISPLAY_STATE_ON,
                displayType = null,
                width = 800,
                height = 480,
            )
        )
    }

    @Test
    fun `never blanks when cluster video is enabled or firmware was manually forced`() {
        assertFalse(
            PhantomDisplayPolicy.shouldBlank(
                clusterVideoOff = false,
                firmwareForced = false,
                clusterReadyProp = null,
                displayId = 1,
                displayValid = true,
                displayState = PhantomDisplayPolicy.DISPLAY_STATE_ON,
                displayType = PhantomDisplayPolicy.DISPLAY_TYPE_HDMI,
                width = 800,
                height = 480,
            )
        )
        assertFalse(
            PhantomDisplayPolicy.shouldBlank(
                clusterVideoOff = true,
                firmwareForced = true,
                clusterReadyProp = null,
                displayId = 1,
                displayValid = true,
                displayState = PhantomDisplayPolicy.DISPLAY_STATE_ON,
                displayType = PhantomDisplayPolicy.DISPLAY_TYPE_HDMI,
                width = 800,
                height = 480,
            )
        )
    }

    @Test
    fun `never blanks when sys_media_cluster_ready is true regardless of case`() {
        for (prop in listOf("true", "TRUE", "True")) {
            assertFalse(
                "prop=$prop must block blanking",
                PhantomDisplayPolicy.shouldBlank(
                    clusterVideoOff = true,
                    firmwareForced = false,
                    clusterReadyProp = prop,
                    displayId = 1,
                    displayValid = true,
                    displayState = PhantomDisplayPolicy.DISPLAY_STATE_ON,
                    displayType = PhantomDisplayPolicy.DISPLAY_TYPE_HDMI,
                    width = 800,
                    height = 480,
                )
            )
        }
    }

    @Test
    fun `fails closed on every non-ON display state`() {
        // UNKNOWN(0), OFF(1), DOZE(3), DOZE_SUSPEND(4), VR(5), ON_SUSPEND(6)
        for (state in listOf(0, 1, 3, 4, 5, 6)) {
            assertFalse(
                "state=$state must not be blanked",
                PhantomDisplayPolicy.shouldBlank(
                    clusterVideoOff = true,
                    firmwareForced = false,
                    clusterReadyProp = null,
                    displayId = 1,
                    displayValid = true,
                    displayState = state,
                    displayType = PhantomDisplayPolicy.DISPLAY_TYPE_HDMI,
                    width = 800,
                    height = 480,
                )
            )
        }
    }

    @Test
    fun `never blanks virtual, wifi, overlay, or unknown display types`() {
        // UNKNOWN(0), WIFI(3), OVERLAY(4), VIRTUAL(5)
        for (type in listOf(0, 3, 4, 5)) {
            assertFalse(
                "type=$type must not be blanked",
                PhantomDisplayPolicy.shouldBlank(
                    clusterVideoOff = true,
                    firmwareForced = false,
                    clusterReadyProp = null,
                    displayId = 1,
                    displayValid = true,
                    displayState = PhantomDisplayPolicy.DISPLAY_STATE_ON,
                    displayType = type,
                    width = 800,
                    height = 480,
                )
            )
        }
    }

    @Test
    fun `never blanks Display 0, other IDs, invalid displays, or non-800x480 resolutions`() {
        val on = PhantomDisplayPolicy.DISPLAY_STATE_ON
        val hdmi = PhantomDisplayPolicy.DISPLAY_TYPE_HDMI
        assertFalse(PhantomDisplayPolicy.shouldBlank(true, false, null, 0, true, on, hdmi, 800, 480))
        assertFalse(PhantomDisplayPolicy.shouldBlank(true, false, null, 2, true, on, hdmi, 800, 480))
        assertFalse(PhantomDisplayPolicy.shouldBlank(true, false, null, 1, false, on, hdmi, 800, 480))
        assertFalse(PhantomDisplayPolicy.shouldBlank(true, false, null, 1, true, on, hdmi, 1920, 720))
        assertFalse(PhantomDisplayPolicy.shouldBlank(true, false, null, 1, true, on, hdmi, 1280, 720))
    }
}
