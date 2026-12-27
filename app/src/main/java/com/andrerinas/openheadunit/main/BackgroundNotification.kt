package com.andrerinas.openheadunit.main

import android.app.PendingIntent
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.aap.AapProjectionActivity
import com.andrerinas.openheadunit.aap.protocol.proto.MediaPlayback
import com.andrerinas.openheadunit.contract.MediaKeyIntent
import com.andrerinas.openheadunit.utils.protoUint32ToLong

class BackgroundNotification(private val context: Context) {

    companion object {
        private const val NOTIFICATION_MEDIA = 2
        const val mediaChannel = "media_v2"
    }

    private val broadcastFlags: Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }

    private val playPauseIntent: PendingIntent by lazy {
        PendingIntent.getBroadcast(context, 1, MediaKeyIntent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)), broadcastFlags)
    }
    private val nextIntent: PendingIntent by lazy {
        PendingIntent.getBroadcast(context, 2, MediaKeyIntent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT)), broadcastFlags)
    }
    private val prevIntent: PendingIntent by lazy {
        PendingIntent.getBroadcast(context, 3, MediaKeyIntent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PREVIOUS)), broadcastFlags)
    }
    private val contentIntent: PendingIntent by lazy {
        PendingIntent.getActivity(context, 0, AapProjectionActivity.intent(context), broadcastFlags)
    }

    private var lastKey: String? = null
    private var lastArtIdentity: Int = 0

    @Synchronized
    fun notify(
        metadata: MediaPlayback.MediaMetaData,
        playbackSeconds: Long = 0L,
        isPlaying: Boolean = false,
        albumArtBitmap: Bitmap? = null
    ) {
        // Avoid re-parceling the notification + Bitmap across Binder every 1s playback tick when
        // neither track metadata, play state, nor artwork changed.
        val key = "${metadata.song}|${metadata.artist}|$isPlaying"
        val artId = if (albumArtBitmap != null) System.identityHashCode(albumArtBitmap) else 0
        if (key == lastKey && artId == lastArtIdentity) return
        lastKey = key
        lastArtIdentity = artId

        val durationSeconds = if (metadata.hasDurationSeconds()) metadata.durationSeconds.protoUint32ToLong() else 0L
        val clampedPlayback = playbackSeconds.coerceAtLeast(0L).coerceAtMost(durationSeconds.takeIf { it > 0 } ?: playbackSeconds.coerceAtLeast(0L))
        val progressText = if (durationSeconds > 0) {
            "${formatAsMmSs(clampedPlayback)} / ${formatAsMmSs(durationSeconds)}"
        } else {
            formatAsMmSs(clampedPlayback)
        }

        val notification = NotificationCompat.Builder(context, mediaChannel)
                .setContentTitle(metadata.song)
                .setAutoCancel(false)
                .setOngoing(true)
                .setContentText(metadata.artist)
                .setSubText(progressText)
                .setSmallIcon(R.drawable.ic_stat_aa)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setContentIntent(contentIntent)
                .addAction(R.drawable.ic_skip_previous_black_24dp, context.getString(R.string.media_action_previous), prevIntent)
                .addAction(
                    R.drawable.ic_play_arrow_black_24dp,
                    context.getString(if (isPlaying) R.string.media_action_pause else R.string.media_action_play),
                    playPauseIntent
                )
                .addAction(R.drawable.ic_skip_next_black_24dp, context.getString(R.string.media_action_next), nextIntent)


        if (albumArtBitmap != null) {
            notification.setLargeIcon(albumArtBitmap)
        }
        App.provide(context).notificationManager.notify(NOTIFICATION_MEDIA, notification.build())
    }

    @Synchronized
    fun cancel() {
        lastKey = null
        lastArtIdentity = 0
        App.provide(context).notificationManager.cancel(NOTIFICATION_MEDIA)
    }

    private fun formatAsMmSs(totalSeconds: Long): String {
        val clamped = totalSeconds.coerceAtLeast(0L)
        val minutes = clamped / 60
        val seconds = clamped % 60
        return String.format("%02d:%02d", minutes, seconds)
    }

}
