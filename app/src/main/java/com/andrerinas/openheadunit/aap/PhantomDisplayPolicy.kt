package com.andrerinas.openheadunit.aap

/**
 * Pure policy deciding whether Android's secondary presentation display (`Display 1`) is the
 * inactive MG4 dummy panel (`LVDS-1` `auo,g133han01`, 800x480 @ 30 Hz) that mirrors Display 0 in
 * software (`SurfaceFlinger` `MdpProcess`) when left empty.
 *
 * On SWI69 and SWI131 (`clusterVideoOff == true` and not manually forced), the bootloader/kernel
 * disables the LVDS video link to the instrument cluster, yet Android keeps Display 1 `ON` and
 * empty, forcing `surfaceflinger` to convert and downscale every 1080p Android Auto frame for
 * nothing (~40-48 % CPU). Showing a static black Presentation on Display 1 stops that mirroring
 * without touching Display 0 or MG4Dash's virtual tile.
 *
 * Strictly gated so cars with a working cluster video link (SWI68, SWI132, SWI173, SWI86, ...),
 * manually forced compatibility modes, virtual/Wi-Fi displays, or non-ON displays are never touched.
 */
internal object PhantomDisplayPolicy {
    const val PHANTOM_DISPLAY_ID = 1
    const val PHANTOM_WIDTH = 800
    const val PHANTOM_HEIGHT = 480

    /** Matches `android.view.Display.STATE_ON`. */
    const val DISPLAY_STATE_ON = 2

    /** Matches hidden `android.view.Display.TYPE_BUILT_IN` / `TYPE_HDMI`. */
    const val DISPLAY_TYPE_BUILT_IN = 1
    const val DISPLAY_TYPE_HDMI = 2

    fun shouldBlank(
        clusterVideoOff: Boolean,
        firmwareForced: Boolean,
        clusterReadyProp: String?,
        displayId: Int,
        displayValid: Boolean,
        displayState: Int,
        displayType: Int?,
        width: Int,
        height: Int,
    ): Boolean {
        if (!clusterVideoOff || firmwareForced) return false
        if (clusterReadyProp.equals("true", ignoreCase = true)) return false
        if (displayId != PHANTOM_DISPLAY_ID) return false
        if (!displayValid || displayState != DISPLAY_STATE_ON) return false
        if (displayType != null && displayType != DISPLAY_TYPE_BUILT_IN && displayType != DISPLAY_TYPE_HDMI) {
            return false
        }
        return maxOf(width, height) == PHANTOM_WIDTH && minOf(width, height) == PHANTOM_HEIGHT
    }
}
