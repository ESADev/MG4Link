package com.andrerinas.openheadunit.aap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClusterDecodeGateTest {

    @Test
    fun startupWithoutInitialPictureAlwaysDecodes() {
        val gate = ClusterDecodeGate(hiddenIdrRefreshMs = 5_000L, resumeKeyframeWaitMaxMs = 4_000L)
        assertTrue(gate.onConfigReceived(tileVisible = false, hasInitialPicture = false))
        assertEquals(
            ClusterDecodeGate.Decision.DECODE,
            gate.decideFrame(tileVisible = false, hasInitialPicture = false, isKeyframe = false, nowMs = 1_000L, resumeRequestedAtMs = 0L),
        )
        assertEquals(
            ClusterDecodeGate.Decision.DECODE,
            gate.decideFrame(tileVisible = false, hasInitialPicture = false, isKeyframe = true, nowMs = 1_033L, resumeRequestedAtMs = 0L),
        )
    }

    @Test
    fun hiddenWithInitialPictureSkipsPFramesAndRefreshesIdrEveryInterval() {
        val gate = ClusterDecodeGate(hiddenIdrRefreshMs = 5_000L, resumeKeyframeWaitMaxMs = 4_000L)

        // First hidden frame arms the refresh timer instead of decoding immediately.
        assertEquals(
            ClusterDecodeGate.Decision.SKIP,
            gate.decideFrame(tileVisible = false, hasInitialPicture = true, isKeyframe = false, nowMs = 10_000L, resumeRequestedAtMs = 0L),
        )
        assertEquals(
            ClusterDecodeGate.Decision.SKIP,
            gate.decideFrame(tileVisible = false, hasInitialPicture = true, isKeyframe = true, nowMs = 12_000L, resumeRequestedAtMs = 0L),
        )
        // Once interval elapses, allow one IDR and reset timer.
        assertEquals(
            ClusterDecodeGate.Decision.DECODE,
            gate.decideFrame(tileVisible = false, hasInitialPicture = true, isKeyframe = true, nowMs = 15_000L, resumeRequestedAtMs = 0L),
        )
        gate.onFrameQueued(tileVisible = false, hasInitialPicture = true, isKeyframe = true, nowMs = 15_000L)

        assertEquals(
            ClusterDecodeGate.Decision.SKIP,
            gate.decideFrame(tileVisible = false, hasInitialPicture = true, isKeyframe = true, nowMs = 18_000L, resumeRequestedAtMs = 0L),
        )
        assertEquals(
            ClusterDecodeGate.Decision.DECODE,
            gate.decideFrame(tileVisible = false, hasInitialPicture = true, isKeyframe = true, nowMs = 20_000L, resumeRequestedAtMs = 0L),
        )
    }

    @Test
    fun configWhileHiddenIsDeferredAndReplayedEvenIfVisibleBeforeNextSkip() {
        val gate = ClusterDecodeGate(hiddenIdrRefreshMs = 5_000L, resumeKeyframeWaitMaxMs = 4_000L)

        // Config arrives while hidden before any frame was skipped.
        assertFalse(gate.onConfigReceived(tileVisible = false, hasInitialPicture = true))
        // Tile becomes visible before any hidden frame is skipped -> must still wait/replay config.
        assertEquals(
            ClusterDecodeGate.Decision.SKIP,
            gate.decideFrame(tileVisible = true, hasInitialPicture = true, isKeyframe = false, nowMs = 10_500L, resumeRequestedAtMs = 10_200L),
        )
        assertEquals(
            ClusterDecodeGate.Decision.DECODE_WITH_SAVED_CONFIG,
            gate.decideFrame(tileVisible = true, hasInitialPicture = true, isKeyframe = true, nowMs = 11_000L, resumeRequestedAtMs = 10_200L),
        )
        gate.onConfigQueued()
        gate.onFrameQueued(tileVisible = true, hasInitialPicture = true, isKeyframe = true, nowMs = 11_000L)

        assertEquals(
            ClusterDecodeGate.Decision.DECODE,
            gate.decideFrame(tileVisible = true, hasInitialPicture = true, isKeyframe = false, nowMs = 11_033L, resumeRequestedAtMs = 10_200L),
        )
    }

    @Test
    fun configDuringResumeIdrWaitIsDeferredAndReplayed() {
        val gate = ClusterDecodeGate(hiddenIdrRefreshMs = 5_000L, resumeKeyframeWaitMaxMs = 4_000L)

        assertEquals(
            ClusterDecodeGate.Decision.SKIP,
            gate.decideFrame(tileVisible = false, hasInitialPicture = true, isKeyframe = false, nowMs = 10_000L, resumeRequestedAtMs = 0L),
        )
        // Tile is now visible, waiting for IDR.
        assertFalse(gate.onConfigReceived(tileVisible = true, hasInitialPicture = true))
        assertEquals(
            ClusterDecodeGate.Decision.SKIP,
            gate.decideFrame(tileVisible = true, hasInitialPicture = true, isKeyframe = false, nowMs = 11_500L, resumeRequestedAtMs = 11_000L),
        )
        assertEquals(
            ClusterDecodeGate.Decision.DECODE_WITH_SAVED_CONFIG,
            gate.decideFrame(tileVisible = true, hasInitialPicture = true, isKeyframe = true, nowMs = 12_000L, resumeRequestedAtMs = 11_000L),
        )
    }

    @Test
    fun resumeWaitsForIdrThenDecodesSubsequentPFrames() {
        val gate = ClusterDecodeGate(hiddenIdrRefreshMs = 5_000L, resumeKeyframeWaitMaxMs = 4_000L)

        assertEquals(
            ClusterDecodeGate.Decision.SKIP,
            gate.decideFrame(tileVisible = false, hasInitialPicture = true, isKeyframe = false, nowMs = 10_000L, resumeRequestedAtMs = 0L),
        )
        // Tile becomes visible at 11_000 ms; P-frame arrives 500 ms later -> wait for IDR.
        assertEquals(
            ClusterDecodeGate.Decision.SKIP,
            gate.decideFrame(tileVisible = true, hasInitialPicture = true, isKeyframe = false, nowMs = 11_500L, resumeRequestedAtMs = 11_000L),
        )
        // IDR arrives -> decode immediately and resume normal P-frame decoding.
        assertEquals(
            ClusterDecodeGate.Decision.DECODE,
            gate.decideFrame(tileVisible = true, hasInitialPicture = true, isKeyframe = true, nowMs = 12_000L, resumeRequestedAtMs = 11_000L),
        )
        gate.onFrameQueued(tileVisible = true, hasInitialPicture = true, isKeyframe = true, nowMs = 12_000L)

        assertEquals(
            ClusterDecodeGate.Decision.DECODE,
            gate.decideFrame(tileVisible = true, hasInitialPicture = true, isKeyframe = false, nowMs = 12_033L, resumeRequestedAtMs = 11_000L),
        )
    }

    @Test
    fun resumeSafetyTimeoutFallsBackToDecodeWithoutIdr() {
        val gate = ClusterDecodeGate(hiddenIdrRefreshMs = 5_000L, resumeKeyframeWaitMaxMs = 4_000L)

        assertFalse(gate.onConfigReceived(tileVisible = false, hasInitialPicture = true))
        assertEquals(
            ClusterDecodeGate.Decision.SKIP,
            gate.decideFrame(tileVisible = false, hasInitialPicture = true, isKeyframe = false, nowMs = 10_000L, resumeRequestedAtMs = 0L),
        )
        assertEquals(
            ClusterDecodeGate.Decision.SKIP,
            gate.decideFrame(tileVisible = true, hasInitialPicture = true, isKeyframe = false, nowMs = 14_999L, resumeRequestedAtMs = 11_000L),
        )
        assertEquals(
            ClusterDecodeGate.Decision.DECODE_WITH_SAVED_CONFIG,
            gate.decideFrame(tileVisible = true, hasInitialPicture = true, isKeyframe = false, nowMs = 15_000L, resumeRequestedAtMs = 11_000L),
        )
    }

    @Test
    fun resumeWithZeroTimestampUsesLazyInternalTimeout() {
        val gate = ClusterDecodeGate(hiddenIdrRefreshMs = 5_000L, resumeKeyframeWaitMaxMs = 4_000L)

        assertEquals(
            ClusterDecodeGate.Decision.SKIP,
            gate.decideFrame(tileVisible = false, hasInitialPicture = true, isKeyframe = false, nowMs = 10_000L, resumeRequestedAtMs = 0L),
        )
        assertEquals(
            ClusterDecodeGate.Decision.SKIP,
            gate.decideFrame(tileVisible = true, hasInitialPicture = true, isKeyframe = false, nowMs = 12_000L, resumeRequestedAtMs = 0L),
        )
        assertEquals(
            ClusterDecodeGate.Decision.SKIP,
            gate.decideFrame(tileVisible = true, hasInitialPicture = true, isKeyframe = false, nowMs = 15_999L, resumeRequestedAtMs = 0L),
        )
        assertEquals(
            ClusterDecodeGate.Decision.DECODE,
            gate.decideFrame(tileVisible = true, hasInitialPicture = true, isKeyframe = false, nowMs = 16_000L, resumeRequestedAtMs = 0L),
        )
    }

    @Test
    fun failedQueueWhileHiddenPreservesSkippedStateAndDeferredConfig() {
        val gate = ClusterDecodeGate(hiddenIdrRefreshMs = 5_000L, resumeKeyframeWaitMaxMs = 4_000L)

        assertFalse(gate.onConfigReceived(tileVisible = false, hasInitialPicture = true))
        assertEquals(
            ClusterDecodeGate.Decision.SKIP,
            gate.decideFrame(tileVisible = false, hasInitialPicture = true, isKeyframe = false, nowMs = 10_000L, resumeRequestedAtMs = 0L),
        )
        assertEquals(
            ClusterDecodeGate.Decision.DECODE_WITH_SAVED_CONFIG,
            gate.decideFrame(tileVisible = false, hasInitialPicture = true, isKeyframe = true, nowMs = 15_000L, resumeRequestedAtMs = 0L),
        )
        gate.onFrameDropAfterDecision(tileVisible = false, hasInitialPicture = true)

        assertEquals(
            ClusterDecodeGate.Decision.SKIP,
            gate.decideFrame(tileVisible = true, hasInitialPicture = true, isKeyframe = false, nowMs = 16_000L, resumeRequestedAtMs = 15_500L),
        )
        assertEquals(
            ClusterDecodeGate.Decision.DECODE_WITH_SAVED_CONFIG,
            gate.decideFrame(tileVisible = true, hasInitialPicture = true, isKeyframe = true, nowMs = 16_000L, resumeRequestedAtMs = 15_500L),
        )
    }

    @Test
    fun briefVisibleHideBounceReArmsHiddenTimer() {
        val gate = ClusterDecodeGate(hiddenIdrRefreshMs = 5_000L, resumeKeyframeWaitMaxMs = 4_000L)

        assertEquals(
            ClusterDecodeGate.Decision.SKIP,
            gate.decideFrame(tileVisible = false, hasInitialPicture = true, isKeyframe = false, nowMs = 10_000L, resumeRequestedAtMs = 0L),
        )
        assertEquals(
            ClusterDecodeGate.Decision.SKIP,
            gate.decideFrame(tileVisible = true, hasInitialPicture = true, isKeyframe = false, nowMs = 13_000L, resumeRequestedAtMs = 12_500L),
        )
        // Hidden again before IDR arrived -> timer re-arms at 14_000 ms.
        assertEquals(
            ClusterDecodeGate.Decision.SKIP,
            gate.decideFrame(tileVisible = false, hasInitialPicture = true, isKeyframe = true, nowMs = 14_000L, resumeRequestedAtMs = 0L),
        )
        assertEquals(
            ClusterDecodeGate.Decision.SKIP,
            gate.decideFrame(tileVisible = false, hasInitialPicture = true, isKeyframe = true, nowMs = 18_999L, resumeRequestedAtMs = 0L),
        )
        assertEquals(
            ClusterDecodeGate.Decision.DECODE,
            gate.decideFrame(tileVisible = false, hasInitialPicture = true, isKeyframe = true, nowMs = 19_000L, resumeRequestedAtMs = 0L),
        )
    }

    @Test
    fun resetClearsAllState() {
        val gate = ClusterDecodeGate(hiddenIdrRefreshMs = 5_000L, resumeKeyframeWaitMaxMs = 4_000L)
        assertFalse(gate.onConfigReceived(tileVisible = false, hasInitialPicture = true))
        assertEquals(
            ClusterDecodeGate.Decision.SKIP,
            gate.decideFrame(tileVisible = false, hasInitialPicture = true, isKeyframe = false, nowMs = 10_000L, resumeRequestedAtMs = 0L),
        )
        gate.reset()
        assertTrue(gate.onConfigReceived(tileVisible = false, hasInitialPicture = false))
        assertEquals(
            ClusterDecodeGate.Decision.DECODE,
            gate.decideFrame(tileVisible = true, hasInitialPicture = true, isKeyframe = false, nowMs = 11_000L, resumeRequestedAtMs = 10_500L),
        )
    }
}
