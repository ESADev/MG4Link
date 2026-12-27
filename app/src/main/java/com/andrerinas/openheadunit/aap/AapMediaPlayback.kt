package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.aap.protocol.messages.Messages
import com.andrerinas.openheadunit.aap.protocol.proto.MediaPlayback
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.protoUint32ToLong
import java.nio.ByteBuffer

class AapMediaPlayback(
    private val onAaMediaMetadata: ((MediaPlayback.MediaMetaData) -> Unit)?,
    private val onAaPlaybackStatus: ((MediaPlayback.MediaPlaybackStatus) -> Unit)?
) {
    private var messageBuffer = ByteBuffer.allocate(INITIAL_BUFFER_BYTES)
    private var started = false

    private fun ensureCapacity(additionalBytes: Int): Boolean {
        if (messageBuffer.remaining() >= additionalBytes) return true
        val needed = messageBuffer.position() + additionalBytes
        if (needed > MAX_BUFFER_BYTES) return false
        var cap = messageBuffer.capacity()
        while (cap < needed) cap *= 2
        val grown = ByteBuffer.allocate(cap.coerceAtMost(MAX_BUFFER_BYTES))
        grown.put(messageBuffer.array(), 0, messageBuffer.position())
        messageBuffer = grown
        return true
    }

    /** Whether a fragment with [flags] continues a title and cover message being put together. */
    fun takesContinuation(flags: Int): Boolean =
        started && (flags == FLAG_MIDDLE_FRAGMENT || flags == FLAG_LAST_FRAGMENT)

    fun process(message: AapMessage) {

        val flags = message.flags.toInt()

        // A continuation fragment carries no message type: its first two bytes are album art or
        // metadata, read as a type by chance. When they happened to read as the status or input
        // type, the fragment went there, was lost, and the whole title and cover failed to parse
        // (#28). Inside a fragmented metadata message, middle and last fragments always continue it.
        if (started && (flags == FLAG_MIDDLE_FRAGMENT || flags == FLAG_LAST_FRAGMENT)) {
            processMetadataPacket(message, flags)
            return
        }

        when (message.type) {
            MSG_MEDIA_PLAYBACK_METADATA -> processMetadataPacket(message, flags)
            MSG_MEDIA_PLAYBACK_STATUS -> processStatusPacket(message)
            MSG_MEDIA_PLAYBACK_INPUT -> Unit
            else -> {
                AppLog.e("Unsupported %s", message.toString())
            }
        }
    }

    private fun processStatusPacket(message: AapMessage) {
        try {
            val status = message.parse(MediaPlayback.MediaPlaybackStatus.newBuilder()).build()
            onAaPlaybackStatus?.invoke(status)
            AppLog.d(
                "AapMediaPlayback: status mediaSource='${status.mediaSource}', " +
                    "playbackSeconds(u32)=${status.playbackSeconds.protoUint32ToLong()}, state=${status.state}"
            )
        } catch (e: Exception) {
            AppLog.w("AapMediaPlayback: Failed to parse playback status: ${e.message}")
        }
    }

    private fun processMetadataPacket(message: AapMessage, flags: Int) {
        when (flags) {
            FLAG_FIRST_FRAGMENT -> {
                messageBuffer.clear()
                val len = message.size - message.dataOffset
                if (len > 0 && ensureCapacity(len)) {
                    messageBuffer.put(message.data, message.dataOffset, len)
                    started = true
                } else {
                    started = false
                }
            }

            FLAG_MIDDLE_FRAGMENT -> {
                if (!started) return
                if (!ensureCapacity(message.size)) {
                    started = false
                    messageBuffer.clear()
                    return
                }
                messageBuffer.put(message.data, 0, message.size)
            }

            FLAG_LAST_FRAGMENT -> {
                if (!started) return
                if (!ensureCapacity(message.size)) {
                    started = false
                    messageBuffer.clear()
                    return
                }
                messageBuffer.put(message.data, 0, message.size)
                messageBuffer.flip()
                try {
                    val request = MediaPlayback.MediaMetaData.newBuilder()
                        .mergeFrom(messageBuffer.array(), 0, messageBuffer.limit())
                        .build()
                    notifyRequest(request)
                } catch (e: Exception) {
                    AppLog.w("AapMediaPlayback: Failed to parse metadata (fragmented): ${e.message}")
                } finally {
                    started = false
                    messageBuffer.clear()
                }
            }

            else -> {
                try {
                    val request = message.parse(MediaPlayback.MediaMetaData.newBuilder()).build()
                    notifyRequest(request)
                } catch (e: Exception) {
                    AppLog.w("AapMediaPlayback: Failed to parse metadata (single packet): ${e.message}")
                }
            }
        }
    }

    private fun notifyRequest(request: MediaPlayback.MediaMetaData) {
        onAaMediaMetadata?.invoke(request)
    }

    private companion object {
        // Based on AA protocol enum MediaPlaybackStatusMessageId from protos.proto.
        const val MSG_MEDIA_PLAYBACK_STATUS = 32769
        const val MSG_MEDIA_PLAYBACK_INPUT = 32770
        const val MSG_MEDIA_PLAYBACK_METADATA = 32771

        // AAP fragmentation flags used by incoming payload packets.
        const val FLAG_FIRST_FRAGMENT = 0x09
        const val FLAG_MIDDLE_FRAGMENT = 0x08
        const val FLAG_LAST_FRAGMENT = 0x0A
        const val INITIAL_BUFFER_BYTES = 64 * 1024
        const val MAX_BUFFER_BYTES = 2 * 1024 * 1024
    }
}
