package com.andrerinas.openheadunit.utils

/**
 * The car has one Wi-Fi radio for its Wi-Fi client and the access point, so never both at once,
 * in either direction: an access point started while the client is on a 2.4 GHz network comes up
 * on 2.4 GHz instead of 5 GHz (test, 2026-11-11), and a client switched on while the access point
 * is still up drags the next one onto the client's band.
 */
object OneRadioPolicy {

    /** The access point may start only once the client is off, even after asking it to go off. */
    fun mayStartAccessPoint(clientOn: Boolean): Boolean = !clientOn

    /** The client may come back only once the access point is down. */
    fun mayStartClient(accessPointUp: Boolean): Boolean = !accessPointUp

    /** Only remember that we paused the car's Wi-Fi client when it was on/enabling and disabling it succeeded. */
    fun shouldRecordStationPaused(wasActive: Boolean, disableSucceeded: Boolean): Boolean =
        wasActive && disableSucceeded

    /** Restore the car's Wi-Fi client only if MG4Link paused it, unless a mode explicitly requires it (e.g. phone hotspot mode). */
    fun shouldRestoreStation(pausedByUs: Boolean, forceRestore: Boolean): Boolean =
        pausedByUs || forceRestore

    /** Clear the paused flag once the client is already on/enabling or re-enabling succeeded. */
    fun shouldClearStationPaused(alreadyActive: Boolean, enableSucceeded: Boolean): Boolean =
        alreadyActive || enableSucceeded
}
