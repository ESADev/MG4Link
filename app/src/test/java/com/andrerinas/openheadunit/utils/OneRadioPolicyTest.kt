package com.andrerinas.openheadunit.utils

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OneRadioPolicyTest {

    @Test
    fun `no access point while the car's Wi-Fi client is still on`() {
        assertFalse(OneRadioPolicy.mayStartAccessPoint(clientOn = true))
        assertTrue(OneRadioPolicy.mayStartAccessPoint(clientOn = false))
    }

    @Test
    fun `no Wi-Fi client while the access point is still up`() {
        assertFalse(OneRadioPolicy.mayStartClient(accessPointUp = true))
        assertTrue(OneRadioPolicy.mayStartClient(accessPointUp = false))
    }

    @Test
    fun `only record station paused when it was active and disabling succeeded`() {
        assertTrue(OneRadioPolicy.shouldRecordStationPaused(wasActive = true, disableSucceeded = true))
        assertFalse(OneRadioPolicy.shouldRecordStationPaused(wasActive = false, disableSucceeded = true))
        assertFalse(OneRadioPolicy.shouldRecordStationPaused(wasActive = true, disableSucceeded = false))
        assertFalse(OneRadioPolicy.shouldRecordStationPaused(wasActive = false, disableSucceeded = false))
    }

    @Test
    fun `only restore Wi-Fi client if MG4Link paused it or mode requires it`() {
        // #119: Wi-Fi off before session stays off after Disconnect.
        assertFalse(OneRadioPolicy.shouldRestoreStation(pausedByUs = false, forceRestore = false))
        // Wi-Fi on before session is restored.
        assertTrue(OneRadioPolicy.shouldRestoreStation(pausedByUs = true, forceRestore = false))
        // Phone hotspot mode explicitly requires the Wi-Fi client.
        assertTrue(OneRadioPolicy.shouldRestoreStation(pausedByUs = false, forceRestore = true))
        assertTrue(OneRadioPolicy.shouldRestoreStation(pausedByUs = true, forceRestore = true))
    }

    @Test
    fun `only clear paused flag when Wi-Fi is already active or re-enabling succeeded`() {
        assertTrue(OneRadioPolicy.shouldClearStationPaused(alreadyActive = true, enableSucceeded = false))
        assertTrue(OneRadioPolicy.shouldClearStationPaused(alreadyActive = false, enableSucceeded = true))
        assertTrue(OneRadioPolicy.shouldClearStationPaused(alreadyActive = true, enableSucceeded = true))
        assertFalse(OneRadioPolicy.shouldClearStationPaused(alreadyActive = false, enableSucceeded = false))
    }
}
