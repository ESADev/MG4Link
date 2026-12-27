package com.andrerinas.openheadunit.aap

/**
 * Pure state machine deciding whether [ClusterVideo] should decode an incoming H.264 frame or
 * config packet. When no tile surface is attached and an initial picture is already cached, most
 * frames are skipped to free the shared hardware video decoder during fullscreen main-screen
 * playback, refreshing only on an IDR every [hiddenIdrRefreshMs]. On resume, decoding waits for
 * a clean IDR (or [resumeKeyframeWaitMaxMs] for idle-GOP streams) and replays any deferred config.
 */
internal class ClusterDecodeGate(
    private val hiddenIdrRefreshMs: Long = 5_000L,
    private val resumeKeyframeWaitMaxMs: Long = 4_000L,
) {
    enum class Decision {
        DECODE,
        DECODE_WITH_SAVED_CONFIG,
        SKIP,
    }

    private var skippedWhileHidden = false
    private var pendingConfigAfterSkip = false
    private var lastHiddenIdrDecodeMs = 0L
    private var resumeWaitStartedMs = 0L

    fun reset() {
        skippedWhileHidden = false
        pendingConfigAfterSkip = false
        lastHiddenIdrDecodeMs = 0L
        resumeWaitStartedMs = 0L
    }

    /**
     * Returns true if the caller should feed the config to MediaCodec now, or false if it should
     * be deferred until decoding resumes.
     */
    fun onConfigReceived(tileVisible: Boolean, hasInitialPicture: Boolean): Boolean {
        if (skippedWhileHidden || (!tileVisible && hasInitialPicture)) {
            skippedWhileHidden = true
            pendingConfigAfterSkip = true
            return false
        }
        return true
    }

    fun decideFrame(
        tileVisible: Boolean,
        hasInitialPicture: Boolean,
        isKeyframe: Boolean,
        nowMs: Long,
        resumeRequestedAtMs: Long,
    ): Decision {
        if (!tileVisible && hasInitialPicture) {
            resumeWaitStartedMs = 0L
            if (lastHiddenIdrDecodeMs == 0L) {
                lastHiddenIdrDecodeMs = nowMs
            }
            if (!isKeyframe || nowMs - lastHiddenIdrDecodeMs < hiddenIdrRefreshMs) {
                skippedWhileHidden = true
                return Decision.SKIP
            }
            return if (pendingConfigAfterSkip) Decision.DECODE_WITH_SAVED_CONFIG else Decision.DECODE
        }

        lastHiddenIdrDecodeMs = 0L
        if (skippedWhileHidden) {
            val waitOriginMs = if (resumeRequestedAtMs > 0L) {
                resumeRequestedAtMs
            } else {
                if (resumeWaitStartedMs == 0L) resumeWaitStartedMs = nowMs
                resumeWaitStartedMs
            }
            val waitedMs = (nowMs - waitOriginMs).coerceAtLeast(0L)
            if (!isKeyframe && waitedMs < resumeKeyframeWaitMaxMs) {
                return Decision.SKIP
            }
            return if (pendingConfigAfterSkip) Decision.DECODE_WITH_SAVED_CONFIG else Decision.DECODE
        }

        resumeWaitStartedMs = 0L
        return if (pendingConfigAfterSkip) Decision.DECODE_WITH_SAVED_CONFIG else Decision.DECODE
    }

    fun onFrameQueued(
        tileVisible: Boolean,
        hasInitialPicture: Boolean,
        isKeyframe: Boolean,
        nowMs: Long,
    ) {
        if (!tileVisible && hasInitialPicture && isKeyframe) {
            lastHiddenIdrDecodeMs = nowMs
        }
        skippedWhileHidden = false
        pendingConfigAfterSkip = false
        resumeWaitStartedMs = 0L
    }

    fun onConfigQueued() {
        pendingConfigAfterSkip = false
    }

    fun onFrameDropAfterDecision(tileVisible: Boolean, hasInitialPicture: Boolean) {
        if (!tileVisible && hasInitialPicture) {
            skippedWhileHidden = true
        }
    }
}
