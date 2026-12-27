package com.andrerinas.openheadunit.utils

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings as SystemSettings
import androidx.core.content.ContextCompat
import com.andrerinas.openheadunit.aap.Mg4DashContract
import com.andrerinas.openheadunit.contract.LocationUpdateIntent
import com.andrerinas.openheadunit.location.LocationHolder
import java.util.Calendar

class NightModeManager(
    private val context: Context,
    private val settings: Settings,
    private val onUpdate: (Boolean) -> Unit
) {

    private var nightModeCalculator = NightMode(settings, false)
    
    // State
    private var lastEmittedValue: Boolean? = null
    private var isCarSignalObserverRegistered = false
    private var isCarSkinObserverRegistered = false
    private var lastGpsRecalcMs = 0L
    @Volatile private var started = false
    @Volatile private var cachedCarLights: Boolean? = null
    private var lightsReadPending = false
    private var initialLightsRead = false

    private val handler = Handler(Looper.getMainLooper())

    // Debouncing
    private var pendingValue: Boolean? = null
    private val debounceRunnable = Runnable {
        pendingValue?.let { newValue ->
            if (lastEmittedValue != newValue) {
                lastEmittedValue = newValue
                onUpdate(newValue)
            }
        }
    }

    // Car ILL+ is a binary signal already debounced by the car hardware, so emit
    // immediately instead of going through the 2s debounce.
    private val carSignalObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            update(debounce = false)
        }
    }

    // The car's own day/night skin (headlights or its night-mode setting): follow it at once.
    private val carSkinObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            update(debounce = false)
        }
    }

    // MG4Dash's own light or dark theme: both switch at the same moment.
    private val dashThemeObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            if (settings.nightMode == Settings.NightMode.AUTO) update(debounce = false)
        }
    }

    private var sessionGeneration = 0

    // The car's lights have no change callback here: read them off the Main thread every few seconds.
    private val lightsPoll = object : Runnable {
        override fun run() {
            if (!started) return
            if (!lightsReadPending) {
                lightsReadPending = true
                val gen = sessionGeneration
                ioExecutor.execute {
                    val value = try { com.evsuite.hardware.EVHardware.getLightsOn() } catch (_: Throwable) { null }
                    handler.post {
                        if (!started || gen != sessionGeneration) return@post
                        lightsReadPending = false
                        cachedCarLights = value
                        val isFirst = !initialLightsRead
                        if (value != null) initialLightsRead = true
                        if (isFirst && value != null && lastEmittedValue != null && lastEmittedValue != value &&
                            settings.nightMode == Settings.NightMode.AUTO && dashNight(context) == null) {
                            // First async lights read arrived right after start(): apply immediately
                            // instead of waiting CAR_MS (5 s) when headlights were already on at boot.
                            lastEmittedValue = null
                        }
                        update(debounce = false)
                    }
                }
            }
            handler.postDelayed(this, LIGHTS_POLL_MS)
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == LocationUpdateIntent.action) {
                val now = android.os.SystemClock.elapsedRealtime()
                // Sunrise/sunset angle changes slowly: no need to re-run IPCs on every 1 Hz GPS fix.
                if (lastGpsRecalcMs != 0L && now - lastGpsRecalcMs < GPS_RECALC_INTERVAL_MS) return
                lastGpsRecalcMs = now
                nightModeCalculator = NightMode(settings, true)
            }
            update()
        }
    }

    fun start() {
        sessionGeneration++
        started = true
        lightsReadPending = false
        initialLightsRead = false
        cachedCarLights = null
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(LocationUpdateIntent.action)
        }
        
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        
        context.contentResolver.registerContentObserver(
            SystemSettings.Global.getUriFor(Mg4DashContract.GLOBAL_THEME), false, dashThemeObserver)

        // Initial setup of observers based on current settings
        refreshListeners()

        // Initial update immediately
        // Reset lastEmittedValue to ensure initial state is sent
        lastEmittedValue = null
        update(debounce = false)
    }

    fun stop() {
        sessionGeneration++
        started = false
        lightsReadPending = false
        cachedCarLights = null
        try { context.unregisterReceiver(receiver) } catch (e: Exception) {}
        context.contentResolver.unregisterContentObserver(dashThemeObserver)
        if (isCarSignalObserverRegistered) {
            context.contentResolver.unregisterContentObserver(carSignalObserver)
            isCarSignalObserverRegistered = false
        }
        if (isCarSkinObserverRegistered) {
            context.contentResolver.unregisterContentObserver(carSkinObserver)
            isCarSkinObserverRegistered = false
        }
        handler.removeCallbacks(debounceRunnable)
        handler.removeCallbacks(lightsPoll)
    }

    fun resendCurrentState() {
        // Force a fresh check and SEND even if value hasn't changed (e.g. new connection)
        nightModeCalculator = NightMode(settings, true)

        refreshListeners()
        lastEmittedValue = null // Invalidate cache to force emission
        update(debounce = false)
    }

    private fun refreshListeners() {
        // 1. Car Headlight Signal Observer (Settings.System.car_mode: 0 = day, 1 = night)
        if (settings.nightMode == Settings.NightMode.CAR_SIGNAL) {
            if (!isCarSignalObserverRegistered) {
                context.contentResolver.registerContentObserver(
                    SystemSettings.System.getUriFor("car_mode"),
                    false,
                    carSignalObserver
                )
                isCarSignalObserverRegistered = true
            }
        } else {
            if (isCarSignalObserverRegistered) {
                context.contentResolver.unregisterContentObserver(carSignalObserver)
                isCarSignalObserverRegistered = false
            }
        }

        // 2. The car's lights, for Auto (Like the car): poll immediately on start, then every 3 s.
        handler.removeCallbacks(lightsPoll)
        if (settings.nightMode == Settings.NightMode.AUTO) {
            handler.post(lightsPoll)
        } else {
            sessionGeneration++
            lightsReadPending = false
            cachedCarLights = null
            initialLightsRead = false
        }

        // 3. The car's day/night skin, for Auto on cars that have one
        if (settings.nightMode == Settings.NightMode.AUTO && carSkinNight(context) != null) {
            if (!isCarSkinObserverRegistered) {
                context.contentResolver.registerContentObserver(
                    SystemSettings.System.getUriFor(CAR_SKIN_KEY), false, carSkinObserver
                )
                isCarSkinObserverRegistered = true
            }
        } else if (isCarSkinObserverRegistered) {
            context.contentResolver.unregisterContentObserver(carSkinObserver)
            isCarSkinObserverRegistered = false
        }
    }

    companion object {
        /**
         * The MG4's day/night skin, written by the car's CarAdapterService (AutoSkinObserver) from
         * its night-mode setting and the headlights: 0 = dark, 1 = light. The launcher, top bar
         * and the stock Android Auto follow it. Read at start too, so a car started with the
         * lights already on comes up dark.
         */
        const val CAR_SKIN_KEY = "SKIN_THEME_CONFIG"
        private const val LIGHTS_POLL_MS = 3_000L
        private const val GPS_RECALC_INTERVAL_MS = 5 * 60_000L
        private const val DASH_PKG_CACHE_MS = 60_000L

        private val ioExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "NightMode-IO").apply { isDaemon = true }
        }

        @Volatile private var cachedDashAppContext: Context? = null
        @Volatile private var cachedDashInstalled: Boolean? = null
        @Volatile private var cachedDashCheckedAtMs = 0L

        private fun isDashEnabled(context: Context): Boolean {
            val appCtx = context.applicationContext ?: context
            val now = android.os.SystemClock.elapsedRealtime()
            val cached = cachedDashInstalled
            if (cached != null && cachedDashAppContext === appCtx && now - cachedDashCheckedAtMs in 0 until DASH_PKG_CACHE_MS) {
                return cached
            }
            val enabled = try {
                appCtx.packageManager.getApplicationInfo(Mg4DashContract.MG4DASH_PACKAGE, 0).enabled
            } catch (_: Exception) {
                false
            }
            cachedDashAppContext = appCtx
            cachedDashInstalled = enabled
            cachedDashCheckedAtMs = now
            return enabled
        }

        /**
         * Like the car: the lights first (the skin can be pinned to dark or light in the car's
         * settings and then never follows them), then the car's skin, else null.
         */
        fun carNight(context: Context): Boolean? =
            try { com.evsuite.hardware.EVHardware.getLightsOn() } catch (_: Throwable) { null }
                ?: carSkinNight(context)

        /**
         * MG4Dash's theme when it is installed and enabled (one fixed to light or dark included):
         * true in dark, false in light, null without it or when it does not say.
         */
        fun dashNight(context: Context): Boolean? = try {
            if (!isDashEnabled(context)) null
            else Mg4DashContract.themeNight(
                SystemSettings.Global.getString(context.contentResolver, Mg4DashContract.GLOBAL_THEME))
        } catch (_: Exception) {
            null
        }

        /**
         * Like the car: MG4Dash's theme first, which already follows the lights. Without it,
         * dark when the car's lights are on, and also from sunset to sunrise (as MG4Dash does), so stopping with the lights off at night stays dark. The sun only counts
         * with a real position; without the car's lights at all, the sun decides alone.
         */
        fun autoNight(context: Context, settings: Settings, sunNight: () -> Boolean): Boolean {
            dashNight(context)?.let { return it }
            val car = carNight(context) ?: return sunNight()
            return car || (settings.hasSunriseLocation && sunNight())
        }

        /** True at night, false by day, null on a head unit without the key. */
        fun carSkinNight(context: Context): Boolean? = try {
            SystemSettings.System.getInt(context.contentResolver, CAR_SKIN_KEY) == 0
        } catch (_: Exception) {
            null
        }
    }

    // Made public so Service can force an update
    fun update(debounce: Boolean = true) {
        var isNight = false
        var dashActive = false

        when (settings.nightMode) {
            Settings.NightMode.CAR_SIGNAL -> {
                // Many Chinese aftermarket head units (e.g. OLEDPRO) expose the car's
                // ILL+ headlight signal as Settings.System.car_mode (0 = day, 1 = night).
                val carMode = try {
                    SystemSettings.System.getInt(context.contentResolver, "car_mode")
                } catch (_: Exception) { -1 }
                if (carMode >= 0) {
                    isNight = carMode != 0
                    AppLog.d("NightModeManager: CAR_SIGNAL car_mode=$carMode isNight=$isNight")
                } else {
                    AppLog.w("NightModeManager: CAR_SIGNAL key 'car_mode' not present; keeping previous state")
                    isNight = lastEmittedValue ?: false
                }
            }
            // Auto follows the car's own day/night skin where there is one.
            Settings.NightMode.AUTO -> {
                val dash = dashNight(context)
                if (dash != null) {
                    dashActive = true
                    isNight = dash
                } else {
                    val car = cachedCarLights ?: carSkinNight(context)
                    isNight = if (car == null) {
                        nightModeCalculator.isSunriseSunsetNight
                    } else {
                        car || (settings.hasSunriseLocation && nightModeCalculator.isSunriseSunsetNight)
                    }
                }
            }
            // Delegate to standard calculator for other modes (Sun, Day, Night)
            else -> {
                // Ensure calculator has latest settings reference/values
                isNight = nightModeCalculator.current
            }
        }

        // Apply
        val wait = NightHold.waitMs(settings.nightMode, lastEmittedValue, debounce, dash = dashActive)
        if (wait > 0) {
            if (isNight == lastEmittedValue) {
                // Back as it was before the wait ended (a bridge, a short tunnel): nothing changes.
                pendingValue = null
                handler.removeCallbacks(debounceRunnable)
            } else if (pendingValue != isNight) {
                pendingValue = isNight
                handler.removeCallbacks(debounceRunnable)
                handler.postDelayed(debounceRunnable, wait)
            }
        } else {
            // Immediate update
            handler.removeCallbacks(debounceRunnable) // Cancel any pending debounce
            pendingValue = null
            if (lastEmittedValue != isNight) {
                lastEmittedValue = isNight
                onUpdate(isNight)
            }
        }
    }

    /** How long a new day/night value must hold before it applies. */
    object NightHold {
        /** Like the car: the lights must stay on or off this long, as MG4Dash does (no flicker under a bridge). */
        const val CAR_MS = 5_000L
        /** The other modes, on a clock tick or a new position, as before. */
        const val SENSOR_MS = 2_000L

        /**
         * 0 applies at once: the first value, the signals the car already debounces, and [dash],
         * MG4Dash's theme, which has already waited its own 5 s.
         */
        fun waitMs(mode: Settings.NightMode, lastEmitted: Boolean?, debounce: Boolean, dash: Boolean = false): Long = when {
            lastEmitted == null || dash -> 0L
            mode == Settings.NightMode.AUTO -> CAR_MS
            debounce -> SENSOR_MS
            else -> 0L
        }
    }

}