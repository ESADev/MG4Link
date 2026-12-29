package com.andrerinas.openheadunit.aap

/**
 * Whether Android Auto takes the screen once the phone has connected. With the setting off it stays
 * in the background, unless the driver is already looking at it (a reconnect behind its overlay) or
 * at DiAuto's home screen.
 */
object ProjectionOpenPolicy {
    /** [dashPanel]: MG4Dash's home shows Android Auto in its own panel, so a connection does not take the screen. */
    fun shouldOpen(settingOn: Boolean, projectionInFront: Boolean, homeInFront: Boolean, dashPanel: Boolean = false): Boolean =
        (settingOn && !dashPanel) || projectionInFront || homeInFront
}
