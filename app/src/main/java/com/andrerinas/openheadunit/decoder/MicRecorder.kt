package com.andrerinas.openheadunit.decoder

import android.Manifest
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.andrerinas.openheadunit.utils.AppLog

/** Records the car's microphone at [SAMPLE_RATE], mono 16-bit, from the default source. */
class MicRecorder(private val context: Context) {

    private val micSampleRate = SAMPLE_RATE
    private var audioRecord: AudioRecord? = null

    private val micBufferSize: Int
    private var micAudioBuf: ByteArray

    // Indicates whether mic recording is available on this device
    val isAvailable: Boolean

    init {
        val minSize = AudioRecord.getMinBufferSize(micSampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minSize <= 0) {
            // Device doesn't support the requested audio config (common on API 16)
            AppLog.w("MicRecorder: getMinBufferSize returned $minSize, mic recording unavailable")
            micBufferSize = 0
            micAudioBuf = ByteArray(0)
            isAvailable = false
        } else {
            micBufferSize = minSize
            micAudioBuf = ByteArray(minSize)
            isAvailable = true
        }
    }

    private val stateLock = Any()
    private var stopGeneration = 0
    @Volatile private var threadMicAudioActive = false
    @Volatile private var threadMicAudio: Thread? = null
    @Volatile var listener: Listener? = null

    companion object {
        /** The rate announced to the phone for the microphone channel. */
        const val SAMPLE_RATE = 16_000
        private const val SILENCE_CHECK_MS = 1_500L
        @Volatile private var lastSilenceWarningMs = 0L
        @Volatile private var lastLockedWarningMs = 0L
    }

    interface Listener {
        fun onMicDataAvailable(mic_buf: ByteArray, mic_audio_len: Int)
    }

    // Level of what this listening session captured, logged at stop: tells a silent car mic
    // (peak 0) apart from a phone that closed the mic on a working one.
    @Volatile private var levelPeak = 0
    @Volatile private var levelBytes = 0L
    @Volatile private var levelZeroSamples = 0L

    private fun noteLevel(buf: ByteArray, len: Int) {
        var peak = levelPeak
        var zeros = 0L
        var i = 0
        while (i + 1 < len) {
            val s = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xFF)).toShort().toInt()
            val a = if (s < 0) -s else s
            if (a > peak) peak = a
            if (s == 0) zeros++
            i += 2
        }
        levelPeak = peak
        levelZeroSamples += zeros
        levelBytes += len
    }

    private fun logLevelAndReset() {
        if (levelBytes > 0) {
            val samples = levelBytes / 2
            AppLog.i("MicRecorder: captured ${samples * 1000 / 16000}ms, peak=$levelPeak/32767, " +
                "zero samples=${levelZeroSamples * 100 / samples}%")
        }
        levelPeak = 0
        levelBytes = 0L
        levelZeroSamples = 0L
    }

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val silenceCheck = Runnable { checkSilence() }

    /**
     * Nothing at all from the car's mic a moment after the start: on cars with "Hello MG", the
     * car's own assistant can keep the mic for its wake word, and the phone only hears silence
     * (issue #16). The driver is told once in a while how to free it.
     */
    private fun checkSilence() {
        if (!threadMicAudioActive || levelPeak > 0) return
        AppLog.w("MicRecorder: no sound from the car mic after $SILENCE_CHECK_MS ms (bytes=$levelBytes) - another app may hold it")
        val now = android.os.SystemClock.elapsedRealtime()
        if (!com.andrerinas.openheadunit.aap.VoiceSessionPolicy.micWarningDue(lastSilenceWarningMs, now)) return
        lastSilenceWarningMs = now
        com.andrerinas.openheadunit.utils.ToastUtils.showToast(
            context, context.getString(com.andrerinas.openheadunit.R.string.mic_silent_hello_mg), android.widget.Toast.LENGTH_LONG)
    }

    /**
     * The phone closed the mic right after opening it. Android does this when Android Auto
     * connected while the phone was locked: the Google app (Gemini) is not allowed to record
     * ("FAILED_OPENING_OP_NOT_ALLOWED" in the phone's log) until the phone is unlocked once.
     */
    fun phoneClosedMicAtOnce(openMs: Long) {
        AppLog.w("MicRecorder: the phone closed the mic after $openMs ms - it may need unlocking once")
        val now = android.os.SystemClock.elapsedRealtime()
        if (!com.andrerinas.openheadunit.aap.VoiceSessionPolicy.micWarningDue(lastLockedWarningMs, now)) return
        lastLockedWarningMs = now
        handler.post {
            com.andrerinas.openheadunit.utils.ToastUtils.showToast(
                context, context.getString(com.andrerinas.openheadunit.R.string.mic_phone_locked), android.widget.Toast.LENGTH_LONG)
        }
    }

    fun stop() {
        val t: Thread?
        val rec: AudioRecord?
        synchronized(stateLock) {
            stopGeneration++
            handler.removeCallbacks(silenceCheck)
            AppLog.i("MicRecorder: Stopping. Active: $threadMicAudioActive")
            logLevelAndReset()
            CarVoicePath.disable(context)

            threadMicAudioActive = false
            t = threadMicAudio
            threadMicAudio = null
            rec = audioRecord
            audioRecord = null
            rec?.let {
                try { it.stop() } catch (_: Exception) {}
            }
            t?.interrupt()
        }
        // Join outside stateLock so mic_audio's fatal-exit cleanup cannot stall waiting
        // on stateLock while stop() waits for mic_audio to exit.
        if (t != null && Thread.currentThread() !== t) {
            try { t.join(300) } catch (_: InterruptedException) {}
        }
        rec?.let {
            try {
                it.release()
            } catch (e: Exception) {
                AppLog.e("MicRecorder: Error releasing AudioRecord", e)
            }
        }
    }

    private fun micAudioRead(aud_buf: ByteArray, max_len: Int): Int {
        val currentAudioRecord = audioRecord ?: return 0
        val currentListener = listener ?: return 0
        
        val len = currentAudioRecord.read(aud_buf, 0, max_len)
        if (len <= 0) {
            if (len == AudioRecord.ERROR_INVALID_OPERATION && threadMicAudioActive) {
                AppLog.e("MicRecorder: Unexpected interruption error: $len")
            }
            return len
        }

        noteLevel(aud_buf, len)
        currentListener.onMicDataAvailable(aud_buf, len)
        return len
    }

    /**
     * @return 0 on success (AudioRecord initialized), -3 permission, -4 unavailable,
     * -7 internal / init failure.
     */
    fun start(): Int {
        if (!isAvailable) {
            AppLog.w("MicRecorder: Cannot start, mic not available on this device")
            return -4
        }

        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            AppLog.e("MicRecorder: No RECORD_AUDIO permission")
            return -3
        }

        if (audioRecord?.state == AudioRecord.STATE_INITIALIZED && threadMicAudioActive) {
            AppLog.i("MicRecorder: already recording")
            return 0
        }

        CarVoicePath.enable(context, com.andrerinas.openheadunit.App.provide(context).commManager.isWirelessSession)
        val configuredSource = MediaRecorder.AudioSource.DEFAULT
        val ok = startRecording(configuredSource)

        return if (ok && audioRecord?.state == AudioRecord.STATE_INITIALIZED) {
            AppLog.i("MicRecorder: start OK (source=${getAudioSourceName(configuredSource)})")
            handler.removeCallbacks(silenceCheck)
            handler.postDelayed(silenceCheck, SILENCE_CHECK_MS)
            0
        } else {
            AppLog.e("MicRecorder: start failed — AudioRecord not initialized")
            CarVoicePath.disable(context)
            -7
        }
    }

    @SuppressLint("MissingPermission") // RECORD_AUDIO checked immediately above / in start()
    private fun startRecording(source: Int): Boolean {
        val gen = synchronized(stateLock) {
            if (audioRecord != null) return audioRecord?.state == AudioRecord.STATE_INITIALIZED
            stopGeneration
        }
        var rec: AudioRecord? = null
        try {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                AppLog.e("MicRecorder: No RECORD_AUDIO permission when starting AudioRecord")
                return false
            }

            AppLog.i(
                "MicRecorder: Initializing AudioRecord with source: ${getAudioSourceName(source)} ($source), " +
                    "SampleRate: $micSampleRate, BufferSize: $micBufferSize",
            )
            val created = AudioRecord(
                source,
                micSampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                micBufferSize,
            )
            rec = created

            if (created.state != AudioRecord.STATE_INITIALIZED) {
                AppLog.e("MicRecorder: Failed to initialize AudioRecord")
                created.release()
                rec = null
                return false
            }

            created.startRecording()

            val t = Thread({
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
                var consecutiveErrors = 0
                while (threadMicAudioActive && threadMicAudio === Thread.currentThread()) {
                    val read = micAudioRead(micAudioBuf, micBufferSize)
                    if (read <= 0) {
                        consecutiveErrors++
                        if (read == AudioRecord.ERROR_DEAD_OBJECT || consecutiveErrors >= 25) {
                            if (!threadMicAudioActive || threadMicAudio !== Thread.currentThread()) break
                            AppLog.w("MicRecorder: stopping capture loop after read=$read (errors=$consecutiveErrors)")
                            synchronized(stateLock) {
                                if (threadMicAudio !== Thread.currentThread()) return@synchronized
                                threadMicAudioActive = false
                                threadMicAudio = null
                                audioRecord?.let { r ->
                                    runCatching { r.stop() }
                                    runCatching { r.release() }
                                }
                                audioRecord = null
                                CarVoicePath.disable(context)
                            }
                            break
                        }
                        try { Thread.sleep(20) } catch (_: InterruptedException) { break }
                    } else {
                        consecutiveErrors = 0
                    }
                }
            }, "mic_audio")
            val committed = synchronized(stateLock) {
                if (gen != stopGeneration || audioRecord != null) {
                    false
                } else {
                    audioRecord = created
                    threadMicAudioActive = true
                    threadMicAudio = t
                    true
                }
            }
            if (!committed) {
                runCatching { created.stop() }
                runCatching { created.release() }
                rec = null
                return false
            }
            t.start()

            return true
        } catch (e: Exception) {
            AppLog.e("MicRecorder: Error during startRecording", e)
            synchronized(stateLock) {
                if (rec != null && audioRecord === rec) {
                    audioRecord = null
                    threadMicAudioActive = false
                    threadMicAudio = null
                }
            }
            rec?.let { r ->
                runCatching { r.stop() }
                runCatching { r.release() }
            }
            return false
        }
    }

    private fun getAudioSourceName(source: Int): String {
        return when (source) {
            MediaRecorder.AudioSource.DEFAULT -> "DEFAULT"
            MediaRecorder.AudioSource.MIC -> "MIC"
            MediaRecorder.AudioSource.VOICE_UPLINK -> "VOICE_UPLINK"
            MediaRecorder.AudioSource.VOICE_DOWNLINK -> "VOICE_DOWNLINK"
            MediaRecorder.AudioSource.VOICE_CALL -> "VOICE_CALL"
            MediaRecorder.AudioSource.CAMCORDER -> "CAMCORDER"
            MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION"
            MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "VOICE_COMMUNICATION"
            MediaRecorder.AudioSource.REMOTE_SUBMIX -> "REMOTE_SUBMIX"
            MediaRecorder.AudioSource.UNPROCESSED -> "UNPROCESSED"
            else -> "UNKNOWN ($source)"
        }
    }
}
