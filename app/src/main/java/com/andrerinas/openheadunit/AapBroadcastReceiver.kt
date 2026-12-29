package com.andrerinas.openheadunit

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.Intent.FLAG_ACTIVITY_NEW_TASK
import android.content.IntentFilter
import android.view.KeyEvent
import com.andrerinas.openheadunit.aap.AapProjectionActivity
import com.andrerinas.openheadunit.aap.ProjectionOpenPolicy
import com.andrerinas.openheadunit.aap.protocol.messages.LocationUpdateEvent
import com.andrerinas.openheadunit.connection.CommManager
import com.andrerinas.openheadunit.contract.KeyIntent
import com.andrerinas.openheadunit.contract.LocationUpdateIntent
import com.andrerinas.openheadunit.contract.MediaKeyIntent
import com.andrerinas.openheadunit.contract.ProjectionActivityRequest
import android.os.UserManager
import android.os.Build

class AapBroadcastReceiver : BroadcastReceiver() {

    companion object {
        private const val LOCATION_SAVE_MIN_DISTANCE_M = 5_000f
        private const val LOCATION_SAVE_MIN_INTERVAL_MS = 15 * 60_000L

        val filter: IntentFilter by lazy {
            val filter = IntentFilter()
            filter.addAction(LocationUpdateIntent.action)
            filter.addAction(MediaKeyIntent.action)
            filter.addAction(ProjectionActivityRequest.action)
            filter
        }
    }

    private var fixes = 0
    private var lastLocationSaveMs = 0L

    /**
     * One line every 5 fixes: what the phone gets, without the coordinates (#75). Not the heading
     * either: with the speed, it would draw the shape of the trip.
     */
    private fun logSentFix(location: android.location.Location) {
        if (fixes++ % 5 != 0) return
        val age = System.currentTimeMillis() - location.time
        com.andrerinas.openheadunit.utils.AppLog.i(
            "[GPS] sent: provider=${location.provider} accuracy=${if (location.hasAccuracy()) "%.0f m".format(location.accuracy) else "none"} " +
                "age=${age} ms speed=${if (location.hasSpeed()) "%.1f m/s".format(location.speed) else "none"} " +
                "bearing=${if (location.hasBearing()) "yes" else "none"} " +
                com.andrerinas.openheadunit.aap.VehicleSensors.lastSent)
    }

    override fun onReceive(context: Context, intent: Intent) {
        val isLocked = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && 
                      !(context.getSystemService(Context.USER_SERVICE) as UserManager).isUserUnlocked
        
        if (isLocked) return

        val component = App.provide(context)
        if (intent.action == LocationUpdateIntent.action) {
            val location = LocationUpdateIntent.extractLocation(intent)

            // Feed the single source of truth for the car's position.
            com.andrerinas.openheadunit.location.LocationHolder.update(location)

            component.commManager.send(LocationUpdateEvent(location))
            logSentFix(location)

            if (location.latitude != 0.0 && location.longitude != 0.0) {
                // Persist only when first fix, moved > 5 km, or >= 15 min elapsed: sunrise/sunset
                // only needs rough coordinates, avoiding constant SharedPreferences eMMC rewrites.
                val nowMs = android.os.SystemClock.elapsedRealtime()
                val stored = component.settings.lastKnownLocation
                val noStored = !component.settings.hasSunriseLocation
                if (noStored ||
                    stored.distanceTo(location) >= LOCATION_SAVE_MIN_DISTANCE_M ||
                    nowMs - lastLocationSaveMs >= LOCATION_SAVE_MIN_INTERVAL_MS
                ) {
                    lastLocationSaveMs = nowMs
                    component.settings.lastKnownLocation = location
                }
            }
        } else if (intent.action == MediaKeyIntent.action) {
            val event: KeyEvent? = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(KeyIntent.extraEvent, KeyEvent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(KeyIntent.extraEvent)
            }
            event?.let {
                component.commManager.sendKey(
                    it.keyCode, it.action == KeyEvent.ACTION_DOWN, it.downTime, "media-key-intent"
                )
            }
        } else if (intent.action == ProjectionActivityRequest.action){
            if (!ProjectionOpenPolicy.dashOwnsPanel(context) &&
                component.commManager.connectionState.value is CommManager.ConnectionState.TransportStarted) {
                val aapIntent = AapProjectionActivity.intent(context)
                aapIntent.putExtra(AapProjectionActivity.EXTRA_FOCUS, true)
                context.startActivity(aapIntent)
            }
        }
    }
}

