package com.andrerinas.openheadunit.aap

import android.content.Context
import android.provider.Settings

/**
 * Whether Android Auto takes the screen once the phone has connected. With the setting off it stays
 * in the background, unless the driver is already looking at it (a reconnect behind its overlay) or
 * at DiAuto's home screen.
 */
object ProjectionOpenPolicy {
    fun dashOwnsPanel(context: Context): Boolean =
        Settings.Global.getInt(context.contentResolver, "mg4dash.aa_panel", 0) == 1

    /** [dashPanel]: MG4Dash's home shows Android Auto in its own panel, so a connection does not take the screen. */
    fun shouldOpen(settingOn: Boolean, projectionInFront: Boolean, homeInFront: Boolean, dashPanel: Boolean = false): Boolean =
        !dashPanel && (settingOn || projectionInFront || homeInFront)
}
