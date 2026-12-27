package com.andrerinas.openheadunit.aap

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import com.andrerinas.openheadunit.utils.AppLog
import java.nio.ByteBuffer

/**
 * The cluster display's stream (#77): the reduced map and guidance Android Auto draws for a car's
 * instrument cluster, decoded and copied into the tile another app lends ([ProjectionTileService],
 * [ClusterBlit]), and kept current while no tile is lent.
 *
 * The phone draws the tile's exact size inside a larger codec frame ([ClusterGeometry]); only that
 * area reaches the tile, pixel for pixel. The decoder renders into the copy's texture for the whole
 * session: lending or taking back a tile never touches the decoder, and a tile lent later gets the
 * last picture at once.
 *
 * Fed on the poll thread with the cluster channel's messages, reassembled as the main stream is
 * ([VideoFragmentAssembler]); frames are rendered by an output thread as they come.
 */
object ClusterVideo {
    private const val INITIAL_FRAME_BYTES = 256 * 1024
    private const val MAX_FRAME_BYTES = 2 * 1024 * 1024

    /** The cluster map's corner radius, in the 260 px map's pixels (#86), as the testers chose it. */
    const val CLUSTER_CORNER = 12f

    /**
     * How far in the cluster map's edges fade out, in the 260 px map's pixels (#86). Eased, it looks
     * narrower than it is; wider, it would reach into Maps' own panels (#116).
     */
    const val CLUSTER_FADE = 16f
    private const val INPUT_TIMEOUT_US = 10_000L
    private const val OUTPUT_TIMEOUT_US = 100_000L
    private const val FEED_QUEUE_CAPACITY = 8

    private class PendingClusterFrame(val data: ByteArray, val config: Boolean, val generation: Int)

    private val lock = Any()
    private val tileLock = Any()
    private val reassemblyLock = Any()
    private val assembler = VideoFragmentAssembler()
    private var frame: ByteBuffer? = null
    private val feedQueue = ArrayDeque<PendingClusterFrame>(FEED_QUEUE_CAPACITY)
    @Volatile private var feedThread: Thread? = null
    @Volatile private var feedRunning = false
    @Volatile private var stoppingCount = 0
    @Volatile private var sessionActive = false
    @Volatile private var feedGeneration = 0

    private var codec: MediaCodec? = null
    private var outputThread: Thread? = null
    @Volatile private var running = false
    private var width = 0
    private var height = 0
    @Volatile private var layout: ClusterGeometry.Layout? = null
    private var tile: Surface? = null
    @Volatile private var tileVisible = false
    @Volatile private var decodedAnyFrame = false
    @Volatile private var resumeRequestedAtMs = 0L
    private var initialConfigQueued = false
    private val decodeGate = ClusterDecodeGate()
    /** Copies the phone's picture out of the codec frame into the tile; lives as long as the decoder. */
    @Volatile private var blit: ClusterBlit? = null
    /** Only when the copy could not be set up: the stream is then decoded into nothing. */
    private var idleTexture: SurfaceTexture? = null
    private var idleSurface: Surface? = null
    /** The phone's last codec configuration (SPS/PPS): a restarted decoder needs it before any frame. */
    private var codecConfig: ByteArray? = null
    /** The frame being assembled is a codec configuration (media indication, no timestamp). */
    private var assemblingConfig = false
    private var failures = 0
    private var retryAfterMs = 0L
    /** Hardware first; after a failure, Android's software decoder. */
    private var useSoftware = false

    /** Told when the stream starts running (outside the lock), so the tile moves to it. */
    @Volatile var onRunning: (() -> Unit)? = null

    /** Told when the cluster picture starts (with the drawn surface) or stops showing on the tile. */
    @Volatile var listener: ((showing: Boolean, shownSurface: Surface?) -> Unit)? = null

    /** The stream is running this session: the tile should show it rather than the main screen. */
    val active: Boolean get() = running

    /** The stream has run this session: stopped, it is coming back (a decoder restart). */
    @Volatile var ranThisSession = false
        private set

    /**
     * The layout the cluster display was declared with, set at each service discovery. A new
     * session never keeps the previous one's decoder: a late frame of the old session can start one
     * after the session's end, and it would go on copying the old size's area out of the new frames
     * (a 587x411 area of 800x480 taken from a 1280x720 frame, seen on 2026-11-29).
     */
    fun declared(layout: ClusterGeometry.Layout) {
        val stopped = synchronized(lock) {
            val wasRunning = stopLocked()
            synchronized(feedLock) {
                sessionActive = true
                feedGeneration++
                feedQueue.clear()
            }
            ranThisSession = false
            failures = 0
            retryAfterMs = 0L
            useSoftware = false
            codecConfig = null
            decodedAnyFrame = false
            resumeRequestedAtMs = 0L
            initialConfigQueued = false
            decodeGate.reset()
            width = layout.codecWidth
            height = layout.codecHeight
            this.layout = layout
            wasRunning
        }
        if (stopped) listener?.invoke(false, null)
    }

    /** The layout the running copy was made for: what is really drawn. */
    @Volatile private var copyLayout: ClusterGeometry.Layout? = null

    /** The size of the picture on the tile: the running copy's, else the one declared; or null. */
    val picture: Pair<Int, Int>? get() = (copyLayout ?: layout)?.let { it.contentWidth to it.contentHeight }

    /**
     * Called when the phone picks a configuration index in MEDIA_MESSAGE_START (e.g. 1280x720
     * fallback on 2.4 GHz Wi-Fi when 1920x1080 was index 0). Updates the decoder dimensions before
     * decoding begins, or updates the crop if the codec frame size matches.
     */
    fun onConfigurationSelected(selectedLayout: ClusterGeometry.Layout) {
        val stopped = synchronized(lock) {
            if (!sessionActive) return@synchronized false
            if (width == selectedLayout.codecWidth && height == selectedLayout.codecHeight) {
                layout = selectedLayout
                if (blit != null) {
                    copyLayout = selectedLayout
                    blit?.updateCrop(selectedLayout.left, selectedLayout.top, selectedLayout.contentWidth, selectedLayout.contentHeight)
                }
                false
            } else {
                val wasRunning = stopLocked()
                synchronized(reassemblyLock) {
                    assembler.reset()
                    frame = null
                    assemblingConfig = false
                }
                synchronized(feedLock) {
                    feedGeneration++
                    feedQueue.clear()
                }
                codecConfig = null
                decodedAnyFrame = false
                initialConfigQueued = false
                failures = 0
                retryAfterMs = 0L
                useSoftware = false
                decodeGate.reset()
                width = selectedLayout.codecWidth
                height = selectedLayout.codecHeight
                layout = selectedLayout
                copyLayout = null
                wasRunning
            }
        }
        if (stopped) listener?.invoke(false, null)
    }

    /** Live crop update after 0x8009 UpdateUiConfigRequest on the cluster/auxiliary channel. */
    fun updateLayout(newLayout: ClusterGeometry.Layout) = synchronized(lock) {
        if (width != newLayout.codecWidth || height != newLayout.codecHeight) return@synchronized
        layout = newLayout
        copyLayout = newLayout
        blit?.updateCrop(newLayout.left, newLayout.top, newLayout.contentWidth, newLayout.contentHeight)
    }

    /**
     * Lends the tile's surface, or takes it back with null. Returns at once, without waiting for
     * the phone: true when a picture is already decoded and goes on the surface right away. Taking
     * it back is synchronous: once this returns, nothing draws on the old surface.
     */
    fun setTile(surface: Surface?): Boolean {
        var notifyStopped = false
        val drawn = synchronized(tileLock) {
            if (surface === tile) return@synchronized surface != null && blit?.hasFrame == true
            val had = tile != null
            tile = surface
            if (surface != null) {
                if (!had) resumeRequestedAtMs = android.os.SystemClock.elapsedRealtime()
            } else {
                resumeRequestedAtMs = 0L
            }
            tileVisible = surface != null
            val copy = blit
            if (surface == null) {
                copy?.clearOutput()
                notifyStopped = had
                false
            } else {
                // Synchronously detach the previous surface before posting the new one so any
                // concurrent TX_DETACH of the evicted surface sees rendering already stopped.
                if (had) copy?.clearOutput()
                copy?.setOutput(surface) == true
            }
        }
        if (notifyStopped) listener?.invoke(false, null)
        return drawn
    }

    /** True when [surface] is currently the surface owned by ClusterVideo. */
    fun isTile(surface: Surface?): Boolean =
        surface != null && synchronized(tileLock) { tile === surface }

    /** Detaches [expected] only if it is still the active tile surface, leaving any other owner untouched. */
    fun clearTileIf(expected: Surface?) {
        if (expected == null) return
        var notifyStopped = false
        synchronized(tileLock) {
            if (tile !== expected) return
            tile = null
            resumeRequestedAtMs = 0L
            tileVisible = false
            blit?.clearOutput()
            notifyStopped = true
        }
        if (notifyStopped) listener?.invoke(false, null)
    }

    private fun frameBuf(): ByteBuffer =
        frame ?: ByteBuffer.allocate(INITIAL_FRAME_BYTES).also { frame = it }

    private fun ensureFrameCapacity(additionalBytes: Int): ByteBuffer? {
        val current = frameBuf()
        if (current.remaining() >= additionalBytes) return current
        val needed = current.position() + additionalBytes
        if (needed > MAX_FRAME_BYTES) return null
        var cap = current.capacity()
        while (cap < needed) cap *= 2
        val grown = ByteBuffer.allocate(cap.coerceAtMost(MAX_FRAME_BYTES))
        grown.put(current.array(), 0, current.position())
        frame = grown
        return grown
    }

    /** One message of the cluster channel carrying video (codec config, frame or fragment). */
    fun process(message: AapMessage) {
        val buf = message.data
        val len = message.size
        var readyData: ByteArray? = null
        var readyConfig = false
        synchronized(reassemblyLock) {
            val decision = assembler.onMessage(
                message.flags.toInt(),
                startsAt(buf, VideoFragmentAssembler.OFFSET_TIMESTAMP_INDICATION, len),
                startsAt(buf, VideoFragmentAssembler.OFFSET_MEDIA_INDICATION, len),
            )
            when (val action = decision.action) {
                is VideoFragmentAssembler.Action.DecodeWhole -> {
                    frame?.clear()
                    val payloadLen = len - action.payloadOffset
                    if (payloadLen > 0) {
                        readyData = buf.copyOfRange(action.payloadOffset, len)
                        readyConfig = action.payloadOffset == VideoFragmentAssembler.OFFSET_MEDIA_INDICATION
                    }
                }
                is VideoFragmentAssembler.Action.BeginAssembly -> {
                    frameBuf().clear()
                    assemblingConfig = action.payloadOffset == VideoFragmentAssembler.OFFSET_MEDIA_INDICATION
                    put(buf, action.payloadOffset, len - action.payloadOffset)
                }
                VideoFragmentAssembler.Action.Append -> put(buf, 0, len)
                VideoFragmentAssembler.Action.AppendAndDecode -> {
                    if (put(buf, 0, len)) {
                        val f = frame
                        if (f != null && f.position() > 0) {
                            readyData = f.array().copyOfRange(0, f.position())
                            readyConfig = assemblingConfig
                        }
                    }
                    frame?.clear()
                }
                is VideoFragmentAssembler.Action.Discard -> Unit
            }
        }
        val payload = readyData
        if (payload != null) enqueueFrame(payload, readyConfig)
    }

    private fun put(buf: ByteArray, offset: Int, length: Int): Boolean {
        if (length < 0) return false
        val target = ensureFrameCapacity(length)
        if (target == null) {
            frame?.clear()
            assembler.onOverflow()
            return false
        }
        target.put(buf, offset, length)
        return true
    }

    private val feedLock = Object()

    /**
     * Hands a complete cluster frame off the AAP poll thread onto a dedicated feed thread so
     * MediaCodec/EGL startup, dequeueInputBuffer(10 ms), and teardown never stall main video/audio.
     */
    private fun enqueueFrame(copy: ByteArray, config: Boolean) {
        if (copy.isEmpty()) return
        synchronized(feedLock) {
            if (!sessionActive || stoppingCount > 0) return
            ensureFeedThreadLocked()
            val item = PendingClusterFrame(copy, config, feedGeneration)
            if (feedQueue.size >= FEED_QUEUE_CAPACITY) {
                // Queue full: atomically drop oldest non-config frame while preserving SPS/PPS configs.
                val dropIdx = feedQueue.indexOfFirst { !it.config }
                if (dropIdx >= 0) feedQueue.removeAt(dropIdx) else feedQueue.removeFirst()
            }
            feedQueue.addLast(item)
            feedLock.notifyAll()
        }
    }

    private fun ensureFeedThreadLocked() {
        val cur = feedThread
        if (feedRunning && cur != null && cur.isAlive) return
        feedRunning = true
        lateinit var spawned: Thread
        spawned = Thread({
            var lastPrioVisible: Boolean? = null
            while (true) {
                val visible = tileVisible
                if (visible != lastPrioVisible) {
                    lastPrioVisible = visible
                    android.os.Process.setThreadPriority(
                        if (visible) android.os.Process.THREAD_PRIORITY_DISPLAY
                        else android.os.Process.THREAD_PRIORITY_BACKGROUND
                    )
                }
                val item = synchronized(feedLock) {
                    if (!feedRunning || feedThread !== spawned) return@Thread
                    if (feedQueue.isEmpty()) {
                        try {
                            feedLock.wait(200)
                        } catch (_: InterruptedException) {
                            return@Thread
                        }
                    }
                    if (!feedRunning || feedThread !== spawned) return@Thread
                    feedQueue.removeFirstOrNull()
                } ?: continue
                decode(item.data, 0, item.data.size, item.config, item.generation)
            }
        }, "cluster-feed")
        feedThread = spawned
        spawned.start()
    }

    private fun decode(buf: ByteArray, offset: Int, length: Int, config: Boolean, generation: Int) {
        val stopped = synchronized(lock) {
            if (length <= 0 || generation != feedGeneration || stoppingCount > 0) return@synchronized false
            val visible = tileVisible
            val hasInitialPicture = (blit?.hasFrame == true) || (blit == null && decodedAnyFrame)
            if (config) {
                codecConfig = buf.copyOfRange(offset, offset + length)
                if (!decodeGate.onConfigReceived(visible, hasInitialPicture)) return@synchronized false
                val existing = codec
                val current = existing ?: start() ?: return@synchronized false
                if (existing == null) {
                    if (initialConfigQueued) decodeGate.onConfigQueued()
                    return@synchronized false
                }
                return@synchronized try {
                    if (queue(current, buf, offset, length, true)) {
                        decodeGate.onConfigQueued()
                    }
                    false
                } catch (e: Exception) {
                    handleDecodeException(e)
                }
            }

            val nowMs = android.os.SystemClock.elapsedRealtime()
            val isKeyframe = VideoKeyframeScanner.containsKeyframe(buf, offset, length, isHevc = false)
            val decision = decodeGate.decideFrame(
                tileVisible = visible,
                hasInitialPicture = hasInitialPicture,
                isKeyframe = isKeyframe,
                nowMs = nowMs,
                resumeRequestedAtMs = resumeRequestedAtMs,
            )
            if (decision == ClusterDecodeGate.Decision.SKIP) return@synchronized false

            val existing = codec
            val current = existing ?: start() ?: return@synchronized false
            try {
                if (existing == null) {
                    if (initialConfigQueued) decodeGate.onConfigQueued()
                } else if (decision == ClusterDecodeGate.Decision.DECODE_WITH_SAVED_CONFIG) {
                    val cfg = codecConfig
                    if (cfg != null) {
                        if (!queue(current, cfg, 0, cfg.size, true)) {
                            decodeGate.onFrameDropAfterDecision(visible, hasInitialPicture)
                            return@synchronized false
                        }
                    }
                    decodeGate.onConfigQueued()
                }
                val ok = queue(current, buf, offset, length, false)
                if (ok) {
                    decodeGate.onFrameQueued(visible, hasInitialPicture, isKeyframe, nowMs)
                } else {
                    decodeGate.onFrameDropAfterDecision(visible, hasInitialPicture)
                }
                false
            } catch (e: Exception) {
                handleDecodeException(e)
            }
        }
        if (stopped) listener?.invoke(false, null)
    }

    private fun handleDecodeException(e: Exception): Boolean {
        val detail = (e as? MediaCodec.CodecException)?.diagnosticInfo ?: e.message
        failures++
        useSoftware = true
        retryAfterMs = android.os.SystemClock.elapsedRealtime() + RETRY_MS
        AppLog.w("ClusterVideo: decode failed (${e.javaClass.simpleName}: $detail), failure $failures, " +
            "next try with the software decoder")
        return stopLocked()
    }

    private fun queue(current: MediaCodec, buf: ByteArray, offset: Int, length: Int, config: Boolean): Boolean {
        val index = current.dequeueInputBuffer(INPUT_TIMEOUT_US)
        if (index < 0) return false
        val input = current.getInputBuffer(index) ?: return false
        input.clear()
        val size = length.coerceAtMost(input.capacity())
        input.put(buf, offset, size)
        current.queueInputBuffer(index, 0, size, System.nanoTime() / 1000,
            if (config) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0)
        return true
    }

    /** Under the lock: a decoder for the declared size, rendering into the copy's texture. */
    private fun start(): MediaCodec? {
        if (!sessionActive || stoppingCount > 0) return null
        if (width <= 0 || height <= 0) return null
        if (failures >= MAX_FAILURES) return null
        if (android.os.SystemClock.elapsedRealtime() < retryAfterMs) return null
        var created: MediaCodec? = null
        return try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            val surface = output()
            if (!sessionActive || stoppingCount > 0) {
                releaseOutput()
                return null
            }
            created = if (useSoftware) MediaCodec.createByCodecName(SOFTWARE_AVC)
                else MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            created.configure(format, surface, null, 0)
            created.start()
            codec = created
            running = true
            ranThisSession = true
            outputThread = Thread({ drain(created) }, "cluster-video").apply { start() }
            AppLog.i("ClusterVideo: decoder ${created.name} started ${width}x$height (#77)")
            // The configuration first, or the decoder fails on the first frame.
            initialConfigQueued = codecConfig?.let {
                runCatching { queue(created, it, 0, it.size, true) }.getOrDefault(false)
            } ?: false
            // A tile kept from before this decoder: it gets the picture as soon as there is one.
            synchronized(tileLock) { tile?.let { blit?.setOutput(it) } }
            Thread { onRunning?.invoke() }.start()
            created
        } catch (e: Exception) {
            runCatching { created?.release() }
            releaseOutput()
            if (e is InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
            failures++
            retryAfterMs = android.os.SystemClock.elapsedRealtime() + RETRY_MS
            useSoftware = !useSoftware
            AppLog.w("ClusterVideo: could not start a decoder (${e.javaClass.simpleName}: ${e.message}), " +
                "failure $failures" + if (failures >= MAX_FAILURES) ", giving up for this session" else "")
            null
        }
    }

    /**
     * The map's mask for a picture [contentWidth] pixels wide, as its corner radius and the width of
     * its edge fade: rounded by [CLUSTER_CORNER] on the cluster, as its other displays are, and faded
     * out over [CLUSTER_FADE] (both in the 260 px map's pixels) into the cluster's own background; an
     * app's tile has its own frame and gets neither (#86). Without [fade], the corners alone (#108).
     */
    internal fun mask(contentWidth: Int, onCluster: Boolean, fade: Boolean = true): Pair<Float, Float> {
        if (!onCluster) return 0f to 0f
        val scale = contentWidth / 260f
        return CLUSTER_CORNER * scale to if (fade) CLUSTER_FADE * scale else 0f
    }

    /** Under the lock: the surface a new decoder renders into, the copy's texture. */
    private fun output(): Surface {
        releaseOutput()
        val l = layout
        if (l != null) {
            val app = com.andrerinas.openheadunit.App.instance
            val settings = app?.let { com.andrerinas.openheadunit.App.provide(it).settings }
            val onCluster = settings?.mapTarget == com.andrerinas.openheadunit.utils.Settings.MAP_TARGET_CLUSTER
            val mask = mask(l.contentWidth, onCluster, settings?.clusterEdgeFade ?: true)
            val created = ClusterBlit(l.codecWidth, l.codecHeight, l.left, l.top, l.contentWidth, l.contentHeight,
                onShown = { shownSurface ->
                    val cur = layout ?: l
                    ClusterLog.i("picture on the tile: ${cur.contentWidth}x${cur.contentHeight} from ${cur.left},${cur.top} " +
                        "of ${cur.codecWidth}x${cur.codecHeight}")
                    listener?.invoke(true, shownSurface)
                },
                // The battery at arrival over the map, on the cluster and in a tile alike (#86).
                // On DISPLAY_TYPE_AUXILIARY, Google Maps already shows its battery % inside its
                // bottom bar and places its speed limit/speedometer in the bottom-right corner;
                // hide MG4Link's drop there while Maps is providing its forecast (keep it for Waze
                // and for DISPLAY_TYPE_CLUSTER).
                label = {
                    if (ClusterSinkProbe.isAuxiliaryActive &&
                        com.andrerinas.openheadunit.vehicle.MapsEnergyForecast.current() != null
                    ) {
                        null
                    } else {
                        app?.let { com.andrerinas.openheadunit.hud.ArrivalBattery.label(it) }
                    }
                },
                labelScale = com.andrerinas.openheadunit.hud.ArrivalBattery.scale(ClusterSinkProbe.declaredDensity),
                cornerRadius = mask.first,
                edgeFade = mask.second,
            )
            val input = try {
                created.start()
            } catch (t: Throwable) {
                created.release()
                throw t
            }
            if (input != null) {
                synchronized(tileLock) { blit = created }
                copyLayout = l
                return input
            }
            created.release()
            AppLog.w("ClusterVideo: could not set up the copy to the tile, decoding into nothing")
        }
        val texture = SurfaceTexture(0)
        texture.setDefaultBufferSize(width.coerceAtLeast(1), height.coerceAtLeast(1))
        idleTexture = texture
        return Surface(texture).also { idleSurface = it }
    }

    /** A fresh output for each decoder: one a released codec was connected to is refused (-19). */
    private fun releaseOutput() {
        val toRelease = synchronized(tileLock) {
            val cur = blit
            // Detach the tile surface synchronously under tileLock so a concurrent setTile(null)
            // never returns before drawing on the old surface has stopped.
            cur?.clearOutput()
            blit = null
            cur
        }
        toRelease?.release()
        copyLayout = null
        runCatching { idleSurface?.release() }
        runCatching { idleTexture?.release() }
        idleSurface = null
        idleTexture = null
    }

    private fun drain(owner: MediaCodec) {
        var lastPrioVisible: Boolean? = null
        val info = MediaCodec.BufferInfo()
        while (running && codec === owner) {
            val visible = tileVisible
            if (visible != lastPrioVisible) {
                lastPrioVisible = visible
                android.os.Process.setThreadPriority(
                    if (visible) android.os.Process.THREAD_PRIORITY_DISPLAY
                    else android.os.Process.THREAD_PRIORITY_BACKGROUND
                )
            }
            var index = try { owner.dequeueOutputBuffer(info, OUTPUT_TIMEOUT_US) } catch (e: Exception) { break }
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val format = runCatching { owner.outputFormat }.getOrNull()
                ClusterLog.i("decoder output ${format?.getInteger(MediaFormat.KEY_WIDTH)}x${format?.getInteger(MediaFormat.KEY_HEIGHT)}")
                continue
            }
            if (index < 0) continue
            // If multiple decoded frames are already queued, drop older ones so cluster latency stays minimal.
            var skipped = 0
            while (skipped < 8 && running && codec === owner) {
                val next = try { owner.dequeueOutputBuffer(info, 0) } catch (_: Exception) { -1 }
                if (next < 0) break
                runCatching { owner.releaseOutputBuffer(index, false) }
                index = next
                skipped++
            }
            if (!running || codec !== owner) {
                runCatching { owner.releaseOutputBuffer(index, false) }
                break
            }
            // Every frame that passed ClusterDecodeGate is rendered: while hidden the gate already
            // limits input to one IDR per hiddenIdrRefreshMs, so dropping outputs on a second timer
            // in drain() would discard the gated refresh frame.
            val released = runCatching { owner.releaseOutputBuffer(index, true) }
            if (released.isSuccess) decodedAnyFrame = true
        }
    }

    /**
     * Test, from adb ([com.andrerinas.openheadunit.app.AdbVideoTestReceiver]): the last decoded
     * frame, whole, saved as a PNG in the app's external files (cluster/frame-N.png), to see what
     * the phone drew and where in the codec frame.
     */
    fun grab(context: android.content.Context) = synchronized(lock) {
        val copy = blit
        val dir = context.getExternalFilesDir("cluster")
        if (copy == null || dir == null) {
            ClusterLog.i("grab: no cluster stream")
            return@synchronized
        }
        val file = java.io.File(dir, "frame-${System.currentTimeMillis()}.png")
        val w = width
        val h = height
        copy.grab(file) { ok -> ClusterLog.i("grab: ${if (ok) "saved ${file.absolutePath}" else "failed"} (${w}x$h)") }
    }

    private const val RETRY_MS = 2_000L
    private const val MAX_FAILURES = 5
    private const val SOFTWARE_AVC = "OMX.google.h264.decoder"

    /** The session ended: the decoder goes, the tile is kept for the next session. */
    fun stop() {
        val ft = synchronized(feedLock) {
            sessionActive = false
            stoppingCount++
            feedGeneration++
            feedRunning = false
            feedQueue.clear()
            feedLock.notifyAll()
            val t = feedThread
            feedThread = null
            t
        }
        var stopped = false
        try {
            ft?.interrupt()
            if (ft != null && Thread.currentThread() !== ft) {
                runCatching { ft.join(300) }
            }
            synchronized(lock) {
                stopped = stopLocked()
                synchronized(feedLock) {
                    sessionActive = false
                    feedGeneration++
                    feedQueue.clear()
                }
                synchronized(reassemblyLock) {
                    assembler.reset()
                    frame = null
                    assemblingConfig = false
                }
                width = 0
                height = 0
                layout = null
                copyLayout = null
                ranThisSession = false
                failures = 0
                retryAfterMs = 0L
                useSoftware = false
                codecConfig = null
            }
        } finally {
            synchronized(feedLock) { stoppingCount-- }
        }
        if (stopped) listener?.invoke(false, null)
    }

    /** Stops the active codec under [lock]; returns true if a running decoder was stopped. */
    private fun stopLocked(): Boolean {
        val current = codec
        if (current == null) {
            decodedAnyFrame = false
            resumeRequestedAtMs = 0L
            initialConfigQueued = false
            decodeGate.reset()
            releaseOutput()
            return false
        }
        running = false
        codec = null
        synchronized(reassemblyLock) {
            assembler.reset()
            frame?.clear()
            assemblingConfig = false
        }
        outputThread?.interrupt()
        runCatching { outputThread?.join(500) }
        outputThread = null
        decodedAnyFrame = false
        resumeRequestedAtMs = 0L
        initialConfigQueued = false
        decodeGate.reset()
        runCatching { current.stop() }
        runCatching { current.release() }
        // The last picture stays on the tile's surface; the next decoder gets its own copy.
        releaseOutput()
        AppLog.i("ClusterVideo: decoder stopped")
        return true
    }

    private fun startsAt(buf: ByteArray, offset: Int, len: Int): Boolean {
        if (len < offset + 4) return false
        val three = buf[offset] == 0.toByte() && buf[offset + 1] == 0.toByte() && buf[offset + 2] == 1.toByte()
        val four = len >= offset + 5 && buf[offset] == 0.toByte() && buf[offset + 1] == 0.toByte() &&
            buf[offset + 2] == 0.toByte() && buf[offset + 3] == 1.toByte()
        return three || four
    }
}
