package com.andrerinas.openheadunit.aap

import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import android.view.Surface
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.Settings

/**
 * Lets any app lend MG4Link a surface for an Android Auto picture: a map tile on a home screen
 * (#82), whatever its signing key (#107). An app declares [PERMISSION] for MG4Link's settings to
 * offer the tile; binding needs no permission, so an app installed before MG4Link works too.
 *
 * The contract, agreed with MG4 Dash:
 * - The app sends the exact size of its surface, in pixels, and shows the surface as it is: no
 *   scaling, no cropping on its side.
 * - With the extra map on and shown in the app's tile (#77), MG4Link has the phone draw the map at
 *   exactly that size and copies it pixel for pixel: never cut, never stretched. The phone reads the
 *   size when it connects, so a new size takes one reconnection, a few seconds after it settles
 *   (at most [ProjectionTilePolicy.RECONNECT_MAX_IN_WINDOW] in [ProjectionTilePolicy.RECONNECT_WINDOW_MS]);
 *   until then the picture of the previous size is fitted whole into the new surface, with one
 *   scale for both axes.
 * - The tile never shows the main Android Auto picture: it has another shape and came cut
 *   (MG4Dash #164). Without the map, nothing is drawn and MG4Link says why ([reason]).
 *
 * Plain binder calls, no AIDL, on [DESCRIPTOR]:
 * - [TX_ATTACH] (synchronous, returns at once, never waits for the phone): an int 1 then the
 *   Surface (Surface.writeToParcel), then a client binder, then the surface's width and height in
 *   pixels. Replies with an int: 1 when a live picture goes on the surface right away (the map's
 *   last frame, even fitted from another size), else 0 and [CB_STATE] follows; then the reason
 *   int ([REASON_NONE] and the others). A size that changes, even without a new surface, is a
 *   [TX_DETACH] then a new [TX_ATTACH].
 * - [CB_STATE] on the client binder (one-way): showing 0/1, then the width and height of the
 *   picture drawn, then the reason (0 when showing). Showing 1 as long as a picture is on the
 *   surface, including the previous size's during a size change; 0 only when there is none. It is
 *   sent again when the reason changes while nothing shows. The client's death takes the surface back.
 * - [TX_DETACH] (synchronous, a few milliseconds): takes the surface back. Once it returns nothing
 *   renders on it any more: call it from SurfaceHolder.Callback.surfaceDestroyed, before returning.
 *   Only from the app holding the tile: another app's detach leaves it alone (#107).
 *
 * One tile at a time: a new attach replaces the previous one.
 */
class ProjectionTileService : Service() {

    override fun onBind(intent: Intent?): IBinder = binder

    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != TX_ATTACH && code != TX_DETACH) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(DESCRIPTOR)
            when (code) {
                TX_ATTACH -> {
                    val surface = if (data.readInt() != 0) Surface.CREATOR.createFromParcel(data) else null
                    val client = data.readStrongBinder()
                    val size = if (data.dataAvail() >= 8) data.readInt() to data.readInt() else 0 to 0
                    if (surface == null || !surface.isValid) {
                        reply?.writeInt(0)
                        reply?.writeInt(currentReason())
                        return true
                    }
                    val (shownNow, replyReason) = attach(surface, client, Binder.getCallingUid(), size.first, size.second)
                    reply?.writeInt(if (shownNow) 1 else 0)
                    reply?.writeInt(replyReason)
                }
                TX_DETACH -> {
                    // An app that lost the tile to another one and goes away must not cut its map.
                    if (!detach("detached by the app", callerUid = Binder.getCallingUid())) {
                        AppLog.i("ProjectionTile: detach ignored, another app holds the tile (#107)")
                    }
                    reply?.writeInt(0)
                }
            }
            return true
        }
    }

    companion object {
        const val PERMISSION = "com.allgo.app.androidauto.permission.PROJECTION_TILE"
        const val DESCRIPTOR = "com.allgo.app.androidauto.IProjectionTile"
        const val TX_ATTACH = IBinder.FIRST_CALL_TRANSACTION
        const val TX_DETACH = IBinder.FIRST_CALL_TRANSACTION + 1
        const val CB_DESCRIPTOR = "com.allgo.app.androidauto.IProjectionTileClient"
        const val CB_STATE = IBinder.FIRST_CALL_TRANSACTION

        /**
         * Whether another app can lend MG4Link a tile: any installed and enabled one that declares
         * [PERMISSION], MG4 Dash or another home screen, with no list of names (#107). Declared, not
         * granted: Android 9 does not grant a normal permission to an app installed before the one
         * that defines it, and binding needs none. From Android 11, only the apps MG4Link can see,
         * which those that bound it are.
         */
        fun lenderInstalled(packageManager: PackageManager, ownPackage: String): Boolean = try {
            @Suppress("DEPRECATION") // The flags object overload is API 33.
            packageManager.getInstalledPackages(PackageManager.GET_PERMISSIONS).any { info ->
                info.packageName != ownPackage && info.applicationInfo?.enabled != false &&
                    info.requestedPermissions?.contains(PERMISSION) == true
            }
        } catch (_: Exception) { false }

        /** Why no map shows (MG4Dash #164): none in particular (no phone, map on its way). */
        const val REASON_NONE = 0
        /** The extra map is on, but for the instrument cluster. */
        const val REASON_MAP_ON_CLUSTER = 1
        /** The extra map is off. */
        const val REASON_MAP_OFF = 2
        /** The map was declared for the tile and the phone sent no picture in [ProjectionTilePolicy.MAP_WAIT_MS]. */
        const val REASON_NO_MAP = 3

        /** Serializes attach/detach/routeTile against ClusterVideo.setTile/clearTileIf (strictly outside [lock]). */
        private val routeLock = Any()
        private val lock = Any()
        private var client: IBinder? = null
        /** The surface currently handed by ProjectionTileService to ClusterVideo (so DASH->CLUSTER only clears our own). */
        private var routedSurface: Surface? = null
        /** The uid of the app holding the tile, the only one that may give it back (#107). */
        @Volatile private var holderUid: Int? = null
        private var deathRecipient: IBinder.DeathRecipient? = null
        @Volatile private var showing = false
        /** The size the attached tile gave in its ATTACH; 0 x 0 when it gave none. */
        @Volatile private var attachedSize = 0 to 0
        /** What the tile shows now. */
        @Volatile private var source = ProjectionTilePolicy.Source.NONE
        /** Until when a stopped map leaves the tile marked as showing: our own reconnection brings it back. */
        @Volatile private var holdUntilMs = 0L
        /** When the recent reconnections for a size happened, on the main thread only. */
        private val sizeReconnects = ArrayDeque<Long>()
        /** The reason last sent with showing 0, to send it again only when it changes. */
        @Volatile private var sentReason = REASON_NONE

        /** Why no map shows now, from the settings in force (the connected phone's own, #90). */
        private fun currentReason(): Int {
            val settings = settings() ?: return REASON_NONE
            return ProjectionTilePolicy.reason(settings.extraMap, settings.mapTarget == Settings.MAP_TARGET_DASH,
                ClusterVideo.active, ClusterVideo.ranThisSession, ClusterSinkProbe.declaredAgoMs(SystemClock.elapsedRealtime()))
        }

        /** Nothing shows and the reason changed: the app is told. */
        private fun tellReason() {
            synchronized(lock) {
                if (showing || client == null) return
                if (currentReason() != sentReason) notifyLocked(false, 0, 0)
            }
        }

        /** The extra map switched on or off, or sent elsewhere, in MG4Link's settings. */
        private val settingsListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "extra-map" || key == "map-target" || key == Settings.KEY_PHONE_PROFILES) {
                handler.post {
                    routeTile()
                    val s = settings()
                    if (s != null && mapForTile() && ClusterSinkProbe.canResizeLive(s.tileWidth, s.tileHeight)) {
                        ClusterSinkProbe.resizeTileLive(s.tileWidth, s.tileHeight)
                    }
                }
            }
        }

        private fun decoder() = App.instance?.let { App.provide(it).videoDecoder }
        private fun settings() = App.instance?.let { App.provide(it).settings }
        private var surface: Surface? = null

        /** The extra map is on, not refused by the phone, and shown in the lent tile. */
        private fun mapForTile(): Boolean =
            settings()?.let { it.mapTarget == Settings.MAP_TARGET_DASH && it.extraMapDeclared } == true

        /**
         * Layout wanted for the tile against the currently declared session: when the session was
         * declared for a tile (multi-config 1080p/720p), compare inside its negotiated codec frame
         * so a tile <= 1280x720 in a 1080p frame does not look like a mismatch needing reconnect.
         */
        private fun wantedLayoutForActiveSession(settings: Settings): ClusterGeometry.Layout {
            val declared = ClusterSinkProbe.declaredLayout
            return if (declared != null && ClusterSinkProbe.isDeclaredForTile) {
                ClusterGeometry.forTileInFrame(settings.tileWidth, settings.tileHeight, declared.resolution)
            } else {
                settings.extraMapLayout
            }
        }

        private fun persistTileSize(width: Int, height: Int) {
            val settings = settings() ?: return
            if (width <= 0 || height <= 0) return
            if (settings.tileWidth != width || settings.tileHeight != height) {
                settings.setTileSize(width, height)
                ClusterLog.i("tile of ${width}x$height")
            }
        }

        /** Called outside [routeLock] so [routeLock] never nests [ClusterSinkProbe.liveResizeLock]. */
        private fun scheduleResizeCheck() {
            val settings = settings() ?: return
            val (width, height) = synchronized(lock) { attachedSize }
            if (width <= 0 || height <= 0) return
            // Resize live inside the negotiated codec frame via 0x8009 UpdateUiConfigRequest with
            // no reconnection; only fall back to reconnecting when no tile display was declared
            // for this session (e.g. switched from cluster target to tile mid-session). If a tile
            // display is already declared and waiting for MEDIA_MESSAGE_START, onChannelStarted
            // applies the new size via 0x8009 without reconnecting.
            handler.removeCallbacks(liveResizeForSize)
            handler.removeCallbacks(reconnectForSize)
            if (mapForTile() && ClusterSinkProbe.canResizeLive(width, height)) {
                handler.postDelayed(liveResizeForSize, ProjectionTilePolicy.LIVE_RESIZE_SETTLE_MS)
            } else if (!ClusterSinkProbe.isDeclaredForTile &&
                ProjectionTilePolicy.needsReconnect(mapForTile(), ClusterSinkProbe.declaredLayout, wantedLayoutForActiveSession(settings))
            ) {
                handler.postDelayed(reconnectForSize, ProjectionTilePolicy.RECONNECT_SETTLE_MS)
            }
        }

        private val handler = android.os.Handler(android.os.Looper.getMainLooper())
        private val liveResizeForSize = Runnable {
            val app = App.instance ?: return@Runnable
            val settings = App.provide(app).settings
            if (!App.provide(app).commManager.isConnected || !mapForTile()) return@Runnable
            val w = settings.tileWidth
            val h = settings.tileHeight
            if (w <= 0 || h <= 0) return@Runnable
            if (!ClusterSinkProbe.resizeTileLive(w, h) &&
                !ClusterSinkProbe.isDeclaredForTile &&
                ProjectionTilePolicy.needsReconnect(mapForTile(), ClusterSinkProbe.declaredLayout, wantedLayoutForActiveSession(settings))
            ) {
                handler.postDelayed(reconnectForSize, ProjectionTilePolicy.RECONNECT_SETTLE_MS)
            }
        }
        private val reconnectForSize = object : Runnable {
            override fun run() {
                val app = App.instance ?: return
                val settings = App.provide(app).settings
                // Not connected: the next connection declares the new size by itself.
                if (!App.provide(app).commManager.isConnected) return
                // Tile display already declared for this session: never force a reconnect —
                // resize live via 0x8009 now if started, or wait for onChannelStarted catch-up.
                if (ClusterSinkProbe.isDeclaredForTile) {
                    if (mapForTile() && ClusterSinkProbe.canResizeLive(settings.tileWidth, settings.tileHeight)) {
                        ClusterSinkProbe.resizeTileLive(settings.tileWidth, settings.tileHeight)
                    }
                    return
                }
                if (!ProjectionTilePolicy.needsReconnect(mapForTile(), ClusterSinkProbe.declaredLayout, wantedLayoutForActiveSession(settings))) return
                val now = SystemClock.elapsedRealtime()
                val wait = ProjectionTilePolicy.reconnectDelay(now, sizeReconnects)
                if (wait > 0) {
                    handler.postDelayed(this, wait)
                    return
                }
                sizeReconnects.addLast(now)
                while (sizeReconnects.size > ProjectionTilePolicy.RECONNECT_MAX_IN_WINDOW) sizeReconnects.removeFirst()
                // The picture stays on the tile while the phone comes back with the new size.
                if (showing && source == ProjectionTilePolicy.Source.MAP) {
                    holdUntilMs = now + ProjectionTilePolicy.HOLD_MS
                    handler.postDelayed(endHold, ProjectionTilePolicy.HOLD_MS)
                }
                ProjectionReconnect.reconnect(app, "the tile's new size (${settings.tileWidth}x${settings.tileHeight})")
            }
        }

        /** The reconnection for a new size did not bring the map back in time: say so. */
        private val endHold = Runnable {
            synchronized(lock) {
                holdUntilMs = 0L
                if (showing && (source != ProjectionTilePolicy.Source.MAP || !ClusterVideo.active)) {
                    notifyLocked(false, 0, 0)
                }
            }
        }

        private val routeAgain = Runnable { routeTile() }


        /**
         * Gives the tile the cluster map, or nothing, and tells the app why when nothing shows. True
         * when the map's last picture goes on the tile right away.
         */
        private fun routeTile(): Boolean = synchronized(routeLock) { routeTileLocked() }

        /** Must be called while holding [routeLock]. */
        private fun routeTileLocked(notifyReason: Boolean = true): Boolean {
            val decoder = decoder()
            val forTile = mapForTile()
            var prevRouted: Surface? = null
            var wasShowing = false
            val (tile, wanted) = synchronized(lock) {
                val t = surface
                wasShowing = showing
                prevRouted = routedSurface
                val w = if (t == null) ProjectionTilePolicy.Source.NONE else ProjectionTilePolicy.source(
                    forTile, ClusterVideo.active, ClusterVideo.ranThisSession,
                    ClusterSinkProbe.declaredAgoMs(SystemClock.elapsedRealtime()))
                if (w != source) AppLog.i("ProjectionTile: the tile shows ${w.name.lowercase()}")
                source = w
                routedSurface = if (w == ProjectionTilePolicy.Source.MAP) t else null
                t to w
            }
            // The main picture never goes on the tile any more.
            decoder?.setTile(null)
            val drawn = when (wanted) {
                ProjectionTilePolicy.Source.MAP -> ClusterVideo.setTile(tile)
                ProjectionTilePolicy.Source.NONE -> {
                    val toClear = prevRouted
                    if (toClear != null) ClusterVideo.clearTileIf(toClear)
                    if (!forTile) {
                        holdUntilMs = 0L
                        handler.removeCallbacks(endHold)
                    }
                    if (wasShowing && !ProjectionTilePolicy.holdShowing(SystemClock.elapsedRealtime(), holdUntilMs)) {
                        notify(false, 0, 0)
                    }
                    false
                }
            }
            if (notifyReason && !drawn) tellReason()
            return drawn
        }

        init {
            App.instance?.getSharedPreferences(Settings.PREFS_NAME, android.content.Context.MODE_PRIVATE)
                ?.registerOnSharedPreferenceChangeListener(settingsListener)
            // The session ended: a reason tied to it goes.
            ClusterSinkProbe.onEnded = { handler.post { routeTile() } }
            ClusterVideo.listener = { on, shownSurface -> if (on) onMapShowing(shownSurface) else onMapStopped() }
            ClusterVideo.onRunning = { routeTile() }
            // A new session: the map is coming, the tile waits for it; if none came in time, the app
            // is told the phone sends none.
            ClusterSinkProbe.onDeclared = {
                routeTile()
                handler.removeCallbacks(routeAgain)
                handler.postDelayed(routeAgain, ProjectionTilePolicy.MAP_WAIT_MS + 200)
            }
            ClusterSinkProbe.onChannelStarted = {
                handler.post {
                    if (!ClusterSinkProbe.isDeclaredForTile) return@post
                    handler.removeCallbacks(liveResizeForSize)
                    handler.removeCallbacks(reconnectForSize)
                    val s = settings() ?: return@post
                    if (mapForTile() && s.tileWidth > 0 && s.tileHeight > 0) {
                        ClusterSinkProbe.resizeTileLive(s.tileWidth, s.tileHeight)
                    }
                }
            }
            ClusterSinkProbe.onLiveResized = { layout ->
                handler.post {
                    synchronized(lock) {
                        if (ClusterSinkProbe.declaredLayout != layout) return@synchronized
                        val (w, h) = ClusterVideo.picture ?: (layout.contentWidth to layout.contentHeight)
                        notifyLocked(true, w, h, requireShowingMap = true)
                    }
                }
            }
        }

        private fun onMapShowing(shownSurface: Surface?) {
            if (shownSurface == null) return
            val sent = synchronized(lock) {
                val (w, h) = ClusterVideo.picture ?: (0 to 0)
                if (notifyLocked(true, w, h, requireActiveMap = true, expectedSurface = shownSurface)) w to h else null
            } ?: return
            val (width, height) = sent
            holdUntilMs = 0L
            handler.removeCallbacks(endHold)
            val (tileWidth, tileHeight) = attachedSize
            ClusterLog.i("tile ${tileWidth}x$tileHeight shows the map at ${width}x$height" +
                if (tileWidth == width && tileHeight == height) ", exact" else ", fitted until the phone reconnects")
        }

        /** The map left the tile: the stream stopped, or the tile was taken back. */
        private fun onMapStopped() {
            synchronized(routeLock) {
                val currentRouted = synchronized(lock) {
                    if (source != ProjectionTilePolicy.Source.MAP) return
                    routedSurface
                }
                // Stale stop callback from an evicted surface/session while the current tile is live.
                if (ClusterVideo.active && ClusterVideo.isTile(currentRouted)) return
                routeTileLocked()
            }
        }

        private fun attach(surface: Surface, newClient: IBinder?, uid: Int, width: Int, height: Int): Pair<Boolean, Int> {
            val result = synchronized(routeLock) {
                val decoder = decoder() ?: return@synchronized (false to currentReason())
                synchronized(lock) {
                    unlink()
                    client = newClient
                    holderUid = uid
                    deathRecipient = newClient?.let { binder ->
                        IBinder.DeathRecipient { detach("the app holding the tile died", expectedClient = binder) }.also {
                            runCatching { binder.linkToDeath(it, 0) }
                        }
                    }
                    this.surface = surface
                    attachedSize = width to height
                    showing = false
                }
                persistTileSize(width, height)
                decoder.tileListener = null
                AppLog.i("ProjectionTile: surface lent by another app (#82)")
                // The map's last picture is drawn on the new surface at once: the reply says so, and
                // the app's placeholder never shows between a detach and an attach.
                val drawn = routeTileLocked(notifyReason = false)
                synchronized(lock) {
                    if ((showing || (drawn && ClusterVideo.active)) && this.surface === surface && client === newClient) {
                        showing = true
                        sentReason = REASON_NONE
                        true to REASON_NONE
                    } else {
                        if (source == ProjectionTilePolicy.Source.MAP && !ClusterVideo.active) {
                            source = ProjectionTilePolicy.Source.NONE
                            routedSurface = null
                        }
                        val reason = currentReason()
                        sentReason = reason
                        false to reason
                    }
                }
            }
            handler.post { scheduleResizeCheck() }
            return result
        }

        private fun detach(why: String, callerUid: Int? = null, expectedClient: IBinder? = null): Boolean =
            synchronized(routeLock) {
                val decoder = decoder()
                var allowed = false
                var oldSurface: Surface? = null
                var oldRouted: Surface? = null
                synchronized(lock) {
                    if (callerUid != null && !ProjectionTilePolicy.mayDetach(callerUid, holderUid)) return@synchronized
                    if (expectedClient != null && client !== expectedClient) return@synchronized
                    allowed = true
                    oldSurface = surface
                    oldRouted = routedSurface
                    unlink()
                    client = null
                    surface = null
                    routedSurface = null
                    holderUid = null
                    source = ProjectionTilePolicy.Source.NONE
                    showing = false
                }
                if (!allowed) return@synchronized false
                holdUntilMs = 0L
                handler.removeCallbacks(endHold)
                ClusterVideo.clearTileIf(oldRouted ?: oldSurface)
                decoder?.setTile(null)
                AppLog.i("ProjectionTile: surface taken back ($why) (#82)")
                true
            }

        private fun unlink() {
            val c = client ?: return
            deathRecipient?.let { runCatching { c.unlinkToDeath(it, 0) } }
            deathRecipient = null
        }

        private fun notify(
            on: Boolean,
            width: Int,
            height: Int,
            requireActiveMap: Boolean = false,
            requireShowingMap: Boolean = false,
            expectedSurface: Surface? = null,
        ): Boolean = synchronized(lock) {
            notifyLocked(on, width, height, requireActiveMap, requireShowingMap, expectedSurface)
        }

        /** Must be called while holding [lock]. */
        private fun notifyLocked(
            on: Boolean,
            width: Int,
            height: Int,
            requireActiveMap: Boolean = false,
            requireShowingMap: Boolean = false,
            expectedSurface: Surface? = null,
        ): Boolean {
            val activeClient = client
            if (activeClient == null) {
                showing = false
                return false
            }
            if (expectedSurface != null && surface !== expectedSurface) {
                return false
            }
            if ((requireActiveMap || requireShowingMap) &&
                (surface == null || source != ProjectionTilePolicy.Source.MAP || !ClusterVideo.active)
            ) {
                return false
            }
            if (requireShowingMap && !showing) {
                return false
            }
            showing = on
            val data = Parcel.obtain()
            try {
                data.writeInterfaceToken(CB_DESCRIPTOR)
                data.writeInt(if (on) 1 else 0)
                data.writeInt(width)
                data.writeInt(height)
                val reason = if (on) REASON_NONE else currentReason()
                data.writeInt(reason)
                if (!on) sentReason = reason
                activeClient.transact(CB_STATE, data, null, IBinder.FLAG_ONEWAY)
                return true
            } catch (e: Exception) {
                AppLog.w("ProjectionTile: could not tell the app: ${e.message}")
                return false
            } finally {
                data.recycle()
            }
        }
    }
}

/** What the lent tile shows and when the phone must connect again: the decisions, without Android. */
internal object ProjectionTilePolicy {
    enum class Source { MAP, NONE }

    /** A session that declared the cluster display gets this long to start its stream. */
    const val MAP_WAIT_MS = 8_000L
    /** A new tile size settles briefly before a live 0x8009 resize (no reconnection). */
    const val LIVE_RESIZE_SETTLE_MS = 200L
    /** A new tile size must hold this long before the phone is made to connect again. */
    const val RECONNECT_SETTLE_MS = 2_000L
    /** At most one reconnection for a size in this time: each one cuts the sound for a moment. */
    const val RECONNECT_MIN_INTERVAL_MS = 20_000L
    /**
     * And at most this many in [RECONNECT_WINDOW_MS]: an app that keeps sending new sizes cannot cut
     * the sound every [RECONNECT_MIN_INTERVAL_MS] (#107). Meanwhile the picture is fitted whole.
     */
    const val RECONNECT_MAX_IN_WINDOW = 3
    const val RECONNECT_WINDOW_MS = 10 * 60_000L
    /** How long the tile stays marked as showing while our own reconnection brings the map back. */
    const val HOLD_MS = 15_000L

    /**
     * [mapForTile]: the extra map is on and meant for the tile. Then the tile shows the map as soon
     * as its stream runs; otherwise nothing, never the main picture, which has another shape and
     * came cut (MG4Dash #164).
     */
    fun source(mapForTile: Boolean, mapRunning: Boolean, mapRanThisSession: Boolean, declaredAgoMs: Long?): Source =
        if (mapForTile && mapRunning) Source.MAP else Source.NONE

    /**
     * Why the tile has no map, for the app to say (MG4Dash #164): the map off, the map meant for the
     * cluster, or declared for the tile without a picture after [MAP_WAIT_MS]. [ProjectionTileService.REASON_NONE]
     * while the map runs or is on its way, and with no session.
     */
    fun reason(extraMap: Boolean, forTile: Boolean, mapRunning: Boolean, mapRanThisSession: Boolean, declaredAgoMs: Long?): Int = when {
        mapRunning -> ProjectionTileService.REASON_NONE
        !extraMap -> ProjectionTileService.REASON_MAP_OFF
        !forTile -> ProjectionTileService.REASON_MAP_ON_CLUSTER
        !mapRanThisSession && declaredAgoMs != null && declaredAgoMs >= MAP_WAIT_MS -> ProjectionTileService.REASON_NO_MAP
        else -> ProjectionTileService.REASON_NONE
    }

    /** The phone drew for another size (or for none) than the tile now has. */
    fun needsReconnect(mapForTile: Boolean, declared: ClusterGeometry.Layout?, wanted: ClusterGeometry.Layout): Boolean =
        mapForTile && declared != wanted

    /**
     * How long a reconnection for a size still has to wait, after the [recentMs] ones (oldest first):
     * [RECONNECT_MIN_INTERVAL_MS] after the last, and [RECONNECT_WINDOW_MS] after the one
     * [RECONNECT_MAX_IN_WINDOW] back; 0 when it may go.
     */
    fun reconnectDelay(nowMs: Long, recentMs: Collection<Long>): Long {
        val last = recentMs.lastOrNull() ?: return 0L
        val spacing = last + RECONNECT_MIN_INTERVAL_MS - nowMs
        val window = if (recentMs.size < RECONNECT_MAX_IN_WINDOW) 0L
            else recentMs.elementAt(recentMs.size - RECONNECT_MAX_IN_WINDOW) + RECONNECT_WINDOW_MS - nowMs
        return maxOf(spacing, window, 0L)
    }

    /** Only the app holding the tile gives it back; with none, a detach changes nothing anyway. */
    fun mayDetach(callerUid: Int, holderUid: Int?): Boolean = holderUid == null || callerUid == holderUid

    fun holdShowing(nowMs: Long, holdUntilMs: Long): Boolean = nowMs < holdUntilMs
}
