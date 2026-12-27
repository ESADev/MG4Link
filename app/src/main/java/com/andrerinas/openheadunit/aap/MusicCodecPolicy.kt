package com.andrerinas.openheadunit.aap

/**
 * Whether the music comes compressed (AAC) or uncompressed (PCM) in a session. Over USB, bandwidth
 * is unlimited and PCM avoids AAC codec buffering latency, so USB always uses PCM. Over wireless,
 * PCM sounds better and needs ~1.5 Mbit/s more, which 5 GHz carries without trouble (a tester, a
 * week of daily drives with no dropout). So PCM by default, except on a 2.4 GHz hotspot (test,
 * 2026-11-11). A driver who set the option keeps that choice on wireless sessions.
 */
object MusicCodecPolicy {

    /**
     * @param choice the driver's own setting, null when never set
     * @param wireless false over USB, where bandwidth is no question and PCM is forced
     * @param apBand the hotspot's band when known, null when it is not
     */
    fun useAac(choice: Boolean?, wireless: Boolean, apBand: ApBand?): Boolean = when {
        !wireless -> false
        choice != null -> choice
        else -> apBand == ApBand.BAND_2GHZ
    }

    /** The stored legacy band (apBand of WifiConfiguration: 0 = 2.4 GHz, 1 = 5 GHz), or null. */
    fun bandOfLegacy(apBand: Int?): ApBand? = when (apBand) {
        0 -> ApBand.BAND_2GHZ
        1 -> ApBand.BAND_5GHZ
        else -> null
    }

    /** The Wi-Fi client band for a link frequency in MHz (2.4 GHz vs 5/6 GHz), or null. */
    fun bandOfFrequencyMhz(frequencyMhz: Int?): ApBand? = when {
        frequencyMhz == null -> null
        frequencyMhz in 2400..2499 -> ApBand.BAND_2GHZ
        frequencyMhz in 4900..7125 -> ApBand.BAND_5GHZ
        else -> null
    }
}

/** The choice made at service discovery, so the music decoder follows what the phone was told. */
object SessionMusicCodec {
    @Volatile var aac: Boolean = false
}
