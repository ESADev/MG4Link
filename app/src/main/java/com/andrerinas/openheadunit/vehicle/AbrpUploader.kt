package com.andrerinas.openheadunit.vehicle

import android.content.Context
import android.os.SystemClock
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.location.LocationHolder
import com.andrerinas.openheadunit.utils.AppLog
import com.evsuite.hardware.EVHardware
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Sends the car's live state to ABRP (A Better Routeplanner) over the car's own internet, the
 * T-box, so ABRP plans from the real charge without an OBD dongle or the iSMART gateway.
 *
 * Off unless the user turned it on and entered the token ABRP gives for the car. A reading that
 * cannot be sent is dropped, never queued: a backlog would be sent in one go after a dead zone and
 * eat the T-box's monthly data. How often it sends depends on what the car is doing, see
 * [AbrpSchedule].
 */
object AbrpUploader {
    private const val TAG = "ABRP"
    private const val TICK_MS = 5_000L
    private const val TIMEOUT_MS = 8_000
    private const val HTTP_TOO_MANY_REQUESTS = 429

    @Volatile private var app: Context? = null
    @Volatile private var running = false
    @Volatile private var runGeneration = 0
    private val scheduleLock = Any()
    private var executor: java.util.concurrent.ScheduledExecutorService? = null
    private var tick: ScheduledFuture<*>? = null
    private var lastSentAt = 0L
    private var lastIntervalMs = AbrpSchedule.DRIVING_MS
    private var jitterMs = 0L
    private var failures = 0
    private var reportedFirstSuccess = false

    @Synchronized
    fun start(context: Context) {
        app = context.applicationContext
        if (!App.provide(context.applicationContext).settings.abrpEnabled) {
            stop()
            return
        }
        if (tick != null) {
            synchronized(scheduleLock) { running = true }
            return
        }
        val gen = synchronized(scheduleLock) {
            running = true
            ++runGeneration
        }
        val exec = executor ?: Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "diauto-abrp").apply { isDaemon = true }
        }.also { executor = it }
        tick = exec.scheduleWithFixedDelay({ tickSafely(gen) }, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS)
    }

    @Synchronized
    fun sync(context: Context) {
        if (App.provide(context.applicationContext).settings.abrpEnabled) {
            start(context)
        } else {
            stop()
        }
    }

    @Synchronized
    fun stop() {
        synchronized(scheduleLock) {
            running = false
            runGeneration++
        }
        tick?.cancel(false)
        tick = null
        executor?.shutdownNow()
        executor = null
    }

    private fun tickSafely(gen: Int) {
        if (!running || gen != runGeneration) return
        try {
            tickOnce(gen)
        } catch (t: Throwable) {
            AppLog.w("$TAG: reading or sending failed: ${t.message}")
        }
    }

    private fun tickOnce(gen: Int) {
        val context = app ?: return
        val settings = App.provide(context).settings
        if (!settings.abrpEnabled || gen != runGeneration) return
        val token = settings.abrpToken.trim()
        val apiKey = settings.abrpApiKey.trim()
        if (token.isEmpty() || apiKey.isEmpty()) return

        EVHardware.init(context, telemetryOnly = true)
        val now = SystemClock.elapsedRealtime()
        // Fast-path before reading all 14 vehicle properties: minimum possible cadence is DRIVING_MS,
        // and when parked we only wake early if the car leaves Park or starts charging.
        val (prevSentAt, prevIntervalMs, prevJitterMs) = synchronized(scheduleLock) {
            if (gen != runGeneration) return
            Triple(lastSentAt, lastIntervalMs, jitterMs)
        }
        if (prevSentAt != 0L) {
            val elapsed = now - prevSentAt
            if (elapsed < AbrpSchedule.DRIVING_MS) return
            if (prevIntervalMs >= AbrpSchedule.PARKED_MS && elapsed < prevIntervalMs + prevJitterMs) {
                val parked = EVHardware.isVehicleInPark()
                val plugged = EVHardware.isChargePortConnected()
                val definitelyStillParked = parked == true ||
                    (parked == null && EVHardware.getVehicleSpeedKmh()?.let { kotlin.math.abs(it) <= 1f } == true)
                if (definitelyStillParked && plugged != true) return
            }
        }
        val sample = read(context)
        val shouldSend = synchronized(scheduleLock) {
            if (!running || gen != runGeneration) return
            val interval = AbrpSchedule.intervalMs(sample, failures)
            lastIntervalMs = interval
            if (lastSentAt != 0L && now - lastSentAt < interval + jitterMs) return
            // A new offset for each reading: the cars share one API key and its 2 requests/s.
            jitterMs = AbrpSchedule.jitterMs(kotlin.random.Random.nextDouble())
            if (!AbrpTelemetry.worthSending(sample)) return
            lastSentAt = now
            true
        }
        if (shouldSend) send(apiKey, token, AbrpTelemetry.json(sample), updateScheduleState = true, expectedGen = gen)
    }

    /** What happened to one reading. */
    enum class Outcome { ACCEPTED, REFUSED, RATE_LIMITED, NO_INTERNET, NO_CHARGE }

    /**
     * Sends one reading now with [token], for the settings' test button. Blocking: call it off the
     * main thread. Does not touch the schedule.
     */
    fun test(context: Context, token: String, apiKey: String): Pair<Outcome, String> {
        EVHardware.init(context, telemetryOnly = true)
        val sample = read(context.applicationContext)
        if (!AbrpTelemetry.worthSending(sample)) return Outcome.NO_CHARGE to ""
        return send(apiKey.trim(), token.trim(), AbrpTelemetry.json(sample), updateScheduleState = false)
    }

    private fun read(context: Context): AbrpSample {
        val power = EVHardware.getBatteryPowerKw()?.toDouble()
        val speed = EVHardware.getVehicleSpeedKmh()?.let { kotlin.math.abs(it).toDouble() }
        val fix = LocationHolder.currentLocation(context, maxAgeMs = 60_000L)
        val battery = runCatching { BatteryCapacityResolver.current(context) }.getOrNull()
        // MG4Dash's True SOC while it applies: ABRP takes the energy left as the % of the capacity.
        runCatching { TrueSoc.watch(context) }
        return AbrpSample(
            utc = System.currentTimeMillis() / 1000L,
            soc = EVHardware.getBatterySocPercent()?.toDouble()?.let(TrueSoc::shown),
            powerKw = power,
            speedKmh = speed,
            lat = fix?.latitude,
            lon = fix?.longitude,
            elevation = fix?.takeIf { it.hasAltitude() }?.altitude,
            heading = fix?.takeIf { it.hasBearing() }?.bearing?.toDouble(),
            isCharging = AbrpTelemetry.isCharging(EVHardware.isChargePortConnected(), power),
            isParked = EVHardware.isVehicleInPark(),
            extTempC = EVHardware.getOutsideTempCelsius()?.toDouble(),
            battTempC = EVHardware.getBatteryTemperatureCelsius()?.toDouble(),
            estBatteryRangeKm = EVHardware.getRemainingRangeKm()?.toDouble(),
            odometerKm = EVHardware.getOdometerKm()?.toDouble(),
            soh = battery?.sohPercent?.toDouble(),
            capacityKwh = battery?.netKwh?.toDouble(),
        )
    }

    /** Opens the upload's connection; a test swaps it for one that needs no network. */
    internal var openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection }

    internal fun send(
        apiKey: String,
        token: String,
        tlm: String,
        updateScheduleState: Boolean = true,
        expectedGen: Int = -1,
    ): Pair<Outcome, String> =
        // MG4Dash's 4G data window counts this upload by its socket tag (see DataTag).
        com.andrerinas.openheadunit.utils.DataTag.tagged { post(apiKey, token, tlm, updateScheduleState, expectedGen) }

    private fun post(
        apiKey: String,
        token: String,
        tlm: String,
        updateScheduleState: Boolean = true,
        expectedGen: Int = -1,
    ): Pair<Outcome, String> {
        if (expectedGen != -1) {
            synchronized(scheduleLock) {
                if (!running || expectedGen != runGeneration) return Outcome.REFUSED to "stopped"
            }
        }
        val url = URL(
            AbrpTelemetry.API_URL +
                "?token=" + URLEncoder.encode(token, "UTF-8") +
                "&tlm=" + URLEncoder.encode(tlm, "UTF-8")
        )
        val connection = openConnection(url)
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.setRequestProperty("Authorization", "APIKEY $apiKey")
            connection.setFixedLengthStreamingMode(0)
            connection.doOutput = true
            connection.outputStream.close()
            val code = connection.responseCode
            val body = runCatching {
                (if (code in 200..299) connection.inputStream else connection.errorStream)
                    ?.bufferedReader()?.use { it.readText().take(200) }
            }.getOrNull().orEmpty()
            if (code in 200..299 && !body.contains("\"error\"")) {
                if (updateScheduleState) {
                    synchronized(scheduleLock) {
                        if (expectedGen == -1 || expectedGen == runGeneration) {
                            if (!reportedFirstSuccess || failures > 0) {
                                // Never the position in the log: exported logs end up in public issues.
                                AppLog.i("$TAG: telemetry accepted (${AbrpTelemetry.withoutPosition(tlm)})")
                            }
                            reportedFirstSuccess = true
                            failures = 0
                        }
                    }
                }
                return Outcome.ACCEPTED to ""
            } else {
                if (updateScheduleState) {
                    synchronized(scheduleLock) {
                        if (expectedGen == -1 || expectedGen == runGeneration) {
                            failures++
                            // A wrong token or key fails the same way every time: say so once, then quietly.
                            if (failures == 1 || failures % 60 == 0) {
                                if (code == HTTP_TOO_MANY_REQUESTS) {
                                    AppLog.w("$TAG: rate limit of the API key reached (HTTP 429) - a personal telemetry key avoids it")
                                } else {
                                    AppLog.w("$TAG: ABRP refused the telemetry: HTTP $code $body")
                                }
                            }
                        }
                    }
                }
                return (if (code == HTTP_TOO_MANY_REQUESTS) Outcome.RATE_LIMITED else Outcome.REFUSED) to
                    "HTTP $code $body".trim()
            }
        } catch (e: java.io.IOException) {
            if (updateScheduleState) {
                synchronized(scheduleLock) {
                    if (expectedGen == -1 || expectedGen == runGeneration) {
                        failures++
                        if (failures == 1 || failures % 60 == 0) {
                            AppLog.w("$TAG: no internet for ABRP (${e.javaClass.simpleName}: ${e.message}) - reading dropped")
                        }
                    }
                }
            }
            return Outcome.NO_INTERNET to (e.message ?: e.javaClass.simpleName)
        } finally {
            // Keeps the TLS connection in the pool for the next reading: a new handshake each
            // time would cost the T-box several times the reading itself.
            runCatching { connection.inputStream?.close() }
        }
    }
}

/**
 * How often a reading goes out. Driving needs it often for the plan to follow the car; a parked
 * car changes slowly, and a charging one only needs the charge to move. After repeated failures
 * (no signal, data quota used up) it backs off, so a dead T-box costs nothing.
 */
object AbrpSchedule {
    const val DRIVING_MS = 10_000L
    const val CHARGING_MS = 30_000L
    const val PARKED_MS = 300_000L
    const val BACKOFF_MS = 120_000L

    /** Up to this much added to each interval, so the cars do not all send in the same second. */
    const val MAX_JITTER_MS = 3_000L

    /** [random] in 0..1 (Random.nextDouble), gives 0..[MAX_JITTER_MS]. */
    fun jitterMs(random: Double): Long = (random.coerceIn(0.0, 1.0) * MAX_JITTER_MS).toLong()

    fun intervalMs(sample: AbrpSample, failures: Int): Long {
        val base = when {
            sample.isCharging == true -> CHARGING_MS
            (sample.speedKmh ?: 0.0) > 1.0 -> DRIVING_MS
            sample.isParked == false -> DRIVING_MS
            else -> PARKED_MS
        }
        return if (failures >= 3) maxOf(base, BACKOFF_MS) else base
    }
}
