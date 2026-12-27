package com.andrerinas.openheadunit.aap

import android.app.Activity
import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.view.Display
import android.view.View
import android.view.WindowManager
import com.andrerinas.openheadunit.utils.AppLog
import com.evsuite.hardware.FirmwareInfo

/**
 * Holds a static black non-focusable, non-touchable [Presentation] on the phantom secondary display
 * (`Display 1`, 800x480) while [AapProjectionActivity] is in the foreground on head units where
 * the instrument cluster video link is physically off ([PhantomDisplayPolicy]).
 *
 * This stops SurfaceFlinger from mirroring Display 0's 1080p video SurfaceView onto Display 1 via
 * synchronous `MdpProcess` conversion on every frame.
 *
 * Main-thread only (called from [AapProjectionActivity] lifecycle callbacks).
 */
internal class PhantomDisplayBlanker {

    private var presentation: Presentation? = null
    private var loggedAttach = false

    fun onResume(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed || activity.isInPictureInPictureMode) {
            release()
            return
        }

        val existing = presentation
        if (existing != null) {
            val stillValid = try {
                existing.isShowing && existing.display?.isValid == true
            } catch (_: Exception) {
                false
            }
            if (stillValid) return
            release()
        }

        val clusterVideoOff = try {
            FirmwareInfo.clusterVideoOff()
        } catch (_: Exception) {
            false
        }
        val firmwareForced = try {
            FirmwareInfo.isForced(activity)
        } catch (_: Exception) {
            true
        }
        if (!clusterVideoOff || firmwareForced) return

        val clusterReady = readSystemProperty("sys.media.cluster.ready")
        val dm = activity.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
        val displays = try {
            dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
        } catch (_: Exception) {
            return
        }

        var targetWidth = 0
        var targetHeight = 0
        val target = displays.firstOrNull { display ->
            try {
                val mode = display.mode
                val w = mode.physicalWidth
                val h = mode.physicalHeight
                val type = readDisplayType(display)
                val match = PhantomDisplayPolicy.shouldBlank(
                    clusterVideoOff = clusterVideoOff,
                    firmwareForced = firmwareForced,
                    clusterReadyProp = clusterReady,
                    displayId = display.displayId,
                    displayValid = display.isValid,
                    displayState = display.state,
                    displayType = type,
                    width = w,
                    height = h,
                )
                if (match) {
                    targetWidth = w
                    targetHeight = h
                }
                match
            } catch (_: Exception) {
                false
            }
        } ?: return

        try {
            val pres = object : Presentation(activity, target) {
                override fun onCreate(savedInstanceState: Bundle?) {
                    super.onCreate(savedInstanceState)
                    window?.addFlags(
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    )
                    setContentView(View(context).apply { setBackgroundColor(Color.BLACK) })
                }

                override fun show() {
                    try {
                        super.show()
                    } catch (e: RuntimeException) {
                        // AOSP Dialog.show() calls Presentation.onStart() (which registers an
                        // internal DisplayListener) before WindowManager.addView(). If addView()
                        // throws (InvalidDisplayException / BadTokenException), isShowing stays
                        // false and dismiss() becomes a no-op, leaking the listener and Activity
                        // unless onStop() is invoked to unregister it.
                        if (!isShowing) {
                            try { onStop() } catch (_: Exception) {}
                        }
                        throw e
                    }
                }

                override fun onDisplayRemoved() {
                    if (presentation === this) presentation = null
                    super.onDisplayRemoved()
                }
            }
            pres.show()
            presentation = pres
            if (!loggedAttach) {
                loggedAttach = true
                AppLog.i(
                    "PhantomDisplayBlanker: blanking inactive Display %d (%dx%d) to stop Display 0 video mirroring",
                    target.displayId, targetWidth, targetHeight
                )
            }
        } catch (e: Exception) {
            AppLog.w("PhantomDisplayBlanker: could not attach to Display ${target.displayId}: ${e.message}")
            presentation = null
        }
    }

    fun onPause() {
        release()
    }

    fun release() {
        val current = presentation ?: return
        presentation = null
        try {
            current.dismiss()
        } catch (_: Exception) {
        }
    }

    private fun readDisplayType(display: Display): Int? = try {
        Display::class.java.getMethod("getType").invoke(display) as? Int
    } catch (_: Exception) {
        null
    }

    private fun readSystemProperty(key: String): String? = try {
        val sp = Class.forName("android.os.SystemProperties")
        val get = sp.getMethod("get", String::class.java, String::class.java)
        (get.invoke(null, key, "") as? String)?.takeIf { it.isNotBlank() }
    } catch (_: Exception) {
        null
    }
}
