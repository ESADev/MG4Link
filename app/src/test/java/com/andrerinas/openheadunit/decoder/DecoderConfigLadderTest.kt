package com.andrerinas.openheadunit.decoder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rules for trying optional decoder keys.
 *
 * The property that matters more than any individual key: the last rung is always empty, so whatever
 * the ladder decides, the fallback is the behaviour that shipped before it existed.
 */
class DecoderConfigLadderTest {

    private val mtk = "OMX.MTK.VIDEO.DECODER.HEVC"
    private val qcom = "OMX.qcom.video.decoder.avc"
    private val exynos = "OMX.Exynos.avc.dec"
    private val amlogic = "OMX.amlogic.hevc.decoder"
    private val hisi = "OMX.hisi.video.decoder.avc"
    private val unknown = "OMX.rk.video_decoder.avc"

    @Test
    fun `the last rung is always empty, whatever else is offered`() {
        val cases = listOf(mtk, qcom, exynos, amlogic, hisi, unknown, "")
        for (name in cases) {
            for (sdk in listOf(16, 21, 27, 29, 30, 34)) {
                for (feature in listOf(true, false)) {
                    for (requested in listOf(true, false)) {
                        for (noReorder in listOf(true, false)) {
                            val tiers = DecoderConfigLadder.tiers(name, sdk, feature, requested, noReorder)
                            assertTrue("$name/$sdk: no rungs at all", tiers.isNotEmpty())
                            assertEquals(
                                "$name/$sdk/feature=$feature/requested=$requested/noReorder=$noReorder must end with no optional keys",
                                DecoderConfigLadder.NO_OPTIONAL_KEYS,
                                tiers.last()
                            )
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `not asking for low latency is exactly the shipped behaviour`() {
        val tiers = DecoderConfigLadder.tiers(mtk, 34, advertisesLowLatencyFeature = true, lowLatencyRequested = false)
        assertEquals(listOf(DecoderConfigLadder.NO_OPTIONAL_KEYS), tiers)
    }

    @Test
    fun `the official key is preferred where the component advertises it`() {
        val tiers = DecoderConfigLadder.tiers(qcom, 34, advertisesLowLatencyFeature = true, lowLatencyRequested = true)
        assertEquals(2, tiers.size)
        assertEquals(mapOf(DecoderConfigLadder.KEY_LOW_LATENCY to 1), tiers[0].integerKeys)
    }

    @Test
    fun `the official key is not used below the API that has it, even if the feature is claimed`() {
        val tiers = DecoderConfigLadder.tiers(qcom, 29, advertisesLowLatencyFeature = true, lowLatencyRequested = true)
        assertEquals(
            "should fall back to the vendor spelling",
            mapOf(DecoderConfigLadder.QUALCOMM_LOW_LATENCY to 1),
            tiers[0].integerKeys
        )
    }

    @Test
    fun `the vendor spelling is used when the component does not advertise the feature`() {
        // The case that matters for #839: a MediaTek component on API 27, where the official key does
        // not exist at all.
        val tiers = DecoderConfigLadder.tiers(mtk, 27, advertisesLowLatencyFeature = false, lowLatencyRequested = true)
        assertEquals(2, tiers.size)
        assertEquals(mapOf(DecoderConfigLadder.MTK_LOW_LATENCY to 1), tiers[0].integerKeys)
    }

    @Test
    fun `the two spellings are never combined`() {
        for (name in listOf(mtk, qcom, exynos, amlogic, hisi)) {
            for (sdk in listOf(27, 30, 34)) {
                for (feature in listOf(true, false)) {
                    for (noReorder in listOf(true, false)) {
                        val rich = DecoderConfigLadder.tiers(name, sdk, feature, lowLatencyRequested = true, mtkNoReorder = noReorder).first()
                        assertTrue(
                            "$name/$sdk/feature=$feature/noReorder=$noReorder set both spellings: ${rich.integerKeys.keys}",
                            !(rich.integerKeys.containsKey(DecoderConfigLadder.KEY_LOW_LATENCY) &&
                                rich.integerKeys.keys.any { it != DecoderConfigLadder.KEY_LOW_LATENCY })
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `an unknown vendor gets nothing rather than a guess`() {
        val tiers = DecoderConfigLadder.tiers(unknown, 27, advertisesLowLatencyFeature = false, lowLatencyRequested = true)
        assertEquals(listOf(DecoderConfigLadder.NO_OPTIONAL_KEYS), tiers)
        assertTrue(DecoderConfigLadder.vendorLowLatencyKeys(unknown).isEmpty())
        assertTrue(DecoderConfigLadder.vendorLowLatencyKeys("").isEmpty())
    }

    @Test
    fun `each vendor family is matched by its component name`() {
        assertEquals(mapOf(DecoderConfigLadder.MTK_LOW_LATENCY to 1), DecoderConfigLadder.vendorLowLatencyKeys(mtk))
        assertEquals(mapOf(DecoderConfigLadder.QUALCOMM_LOW_LATENCY to 1), DecoderConfigLadder.vendorLowLatencyKeys(qcom))
        assertEquals(mapOf(DecoderConfigLadder.EXYNOS_LOW_LATENCY to 1), DecoderConfigLadder.vendorLowLatencyKeys(exynos))
        assertEquals(mapOf(DecoderConfigLadder.AMLOGIC_LOW_LATENCY to 1), DecoderConfigLadder.vendorLowLatencyKeys(amlogic))
        assertEquals(
            mapOf(
                DecoderConfigLadder.HISILICON_LOW_LATENCY_REQ to 1,
                DecoderConfigLadder.HISILICON_LOW_LATENCY_RDY to -1,
            ),
            DecoderConfigLadder.vendorLowLatencyKeys(hisi)
        )
    }

    @Test
    fun `the Codec2 spellings of the same families are matched too`() {
        assertEquals(mapOf(DecoderConfigLadder.MTK_LOW_LATENCY to 1), DecoderConfigLadder.vendorLowLatencyKeys("c2.mtk.hevc.decoder"))
        assertEquals(mapOf(DecoderConfigLadder.QUALCOMM_LOW_LATENCY to 1), DecoderConfigLadder.vendorLowLatencyKeys("c2.qti.avc.decoder"))
        assertEquals(mapOf(DecoderConfigLadder.EXYNOS_LOW_LATENCY to 1), DecoderConfigLadder.vendorLowLatencyKeys("c2.exynos.hevc.decoder"))
    }

    @Test
    fun `mtkNoReorder adds enableDecNoReorder on pre-API-30 MTK OMX decoders with empty fallback`() {
        val tiers = DecoderConfigLadder.tiers(
            codecName = "OMX.MTK.VIDEO.DECODER.AVC",
            sdkInt = 28,
            advertisesLowLatencyFeature = false,
            lowLatencyRequested = false,
            mtkNoReorder = true,
        )
        assertEquals(2, tiers.size)
        assertEquals("mtk-no-reorder", tiers[0].label)
        assertEquals(mapOf(DecoderConfigLadder.MTK_NO_REORDER to 1), tiers[0].integerKeys)
        assertEquals(DecoderConfigLadder.NO_OPTIONAL_KEYS, tiers[1])
    }

    @Test
    fun `mtkNoReorder is ignored on non-MTK, Codec2, or API 30+ decoders`() {
        val cases = listOf(
            "OMX.qcom.video.decoder.avc" to 28,
            "c2.mtk.avc.decoder" to 28,
            "OMX.MTK.VIDEO.DECODER.AVC" to 30,
            "OMX.MTK.VIDEO.DECODER.AVC" to 34,
        )
        for ((name, sdk) in cases) {
            val tiers = DecoderConfigLadder.tiers(
                codecName = name,
                sdkInt = sdk,
                advertisesLowLatencyFeature = false,
                lowLatencyRequested = false,
                mtkNoReorder = true,
            )
            assertEquals("$name/$sdk should not get mtkNoReorder", listOf(DecoderConfigLadder.NO_OPTIONAL_KEYS), tiers)
        }
    }

    @Test
    fun `mtkNoReorder combines with vendor low-latency tier and keeps standalone vendor fallback`() {
        val tiers = DecoderConfigLadder.tiers(
            codecName = "OMX.MTK.VIDEO.DECODER.AVC",
            sdkInt = 28,
            advertisesLowLatencyFeature = false,
            lowLatencyRequested = true,
            mtkNoReorder = true,
        )
        assertEquals(4, tiers.size)
        assertEquals("vendor+mtk-no-reorder", tiers[0].label)
        assertEquals(
            mapOf(DecoderConfigLadder.MTK_LOW_LATENCY to 1, DecoderConfigLadder.MTK_NO_REORDER to 1),
            tiers[0].integerKeys
        )
        assertEquals("vendor", tiers[1].label)
        assertEquals(mapOf(DecoderConfigLadder.MTK_LOW_LATENCY to 1), tiers[1].integerKeys)
        assertEquals("mtk-no-reorder", tiers[2].label)
        assertEquals(mapOf(DecoderConfigLadder.MTK_NO_REORDER to 1), tiers[2].integerKeys)
        assertEquals(DecoderConfigLadder.NO_OPTIONAL_KEYS, tiers[3])
    }

    @Test
    fun `API 30+ lowLatencyRequested without feature keeps vendor key without mtkNoReorder`() {
        val tiers = DecoderConfigLadder.tiers(
            codecName = "OMX.MTK.VIDEO.DECODER.AVC",
            sdkInt = 30,
            advertisesLowLatencyFeature = false,
            lowLatencyRequested = true,
            mtkNoReorder = true,
        )
        assertEquals(2, tiers.size)
        assertEquals(mapOf(DecoderConfigLadder.MTK_LOW_LATENCY to 1), tiers[0].integerKeys)
        assertEquals(DecoderConfigLadder.NO_OPTIONAL_KEYS, tiers[1])
    }

    @Test
    fun `isMtkOmxVideoDecoder matches only MTK OMX video decoders`() {
        assertTrue(DecoderConfigLadder.isMtkOmxVideoDecoder("OMX.MTK.VIDEO.DECODER.AVC"))
        assertTrue(DecoderConfigLadder.isMtkOmxVideoDecoder("omx.mtk.video.decoder.hevc"))
        assertEquals(false, DecoderConfigLadder.isMtkOmxVideoDecoder("OMX.MTK.VIDEO.ENCODER.AVC"))
        assertEquals(false, DecoderConfigLadder.isMtkOmxVideoDecoder("OMX.MTK.AUDIO.DECODER.AAC"))
        assertEquals(false, DecoderConfigLadder.isMtkOmxVideoDecoder("c2.mtk.avc.decoder"))
    }

    @Test
    fun `isZeroReorderH264 accepts zero-reorder streams and rejects B-frame or unparsed streams`() {
        val aaBaseline = ParameterSetInspector.H264Sps(
            profileIdc = 66, levelIdc = 40, picOrderCntType = 2, maxNumRefFrames = 1,
            width = 1920, height = 1080, vuiPresent = true, bitstreamRestrictionPresent = true,
            maxNumReorderFrames = 0, maxDecFrameBuffering = 1,
        )
        val baselineNoVui = aaBaseline.copy(vuiPresent = false, bitstreamRestrictionPresent = false, maxNumReorderFrames = null, maxDecFrameBuffering = null)
        val baselineDeclaredReorder = aaBaseline.copy(maxNumReorderFrames = 1)
        val mainPoc2 = baselineNoVui.copy(profileIdc = 77, picOrderCntType = 2)
        val highDeclaredZero = aaBaseline.copy(profileIdc = 100, picOrderCntType = 0, maxNumReorderFrames = 0)
        val mainWithReorder = aaBaseline.copy(profileIdc = 77, picOrderCntType = 0, maxNumReorderFrames = 2)
        val highNoVuiPoc0 = baselineNoVui.copy(profileIdc = 100, picOrderCntType = 0)

        assertTrue(DecoderConfigLadder.isZeroReorderH264(aaBaseline))
        assertTrue(DecoderConfigLadder.isZeroReorderH264(baselineNoVui))
        assertTrue(DecoderConfigLadder.isZeroReorderH264(mainPoc2))
        assertTrue(DecoderConfigLadder.isZeroReorderH264(highDeclaredZero))
        assertEquals(false, DecoderConfigLadder.isZeroReorderH264(baselineDeclaredReorder))
        assertEquals(false, DecoderConfigLadder.isZeroReorderH264(mainWithReorder))
        assertEquals(false, DecoderConfigLadder.isZeroReorderH264(highNoVuiPoc0))
        assertEquals(false, DecoderConfigLadder.isZeroReorderH264(null))
    }
}
