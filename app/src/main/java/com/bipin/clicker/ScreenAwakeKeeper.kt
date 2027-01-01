package com.bipin.clicker

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.View
import android.view.WindowManager

/**
 * Keeps CPU awake (PARTIAL_WAKE_LOCK) and screen on (1x1 FLAG_KEEP_SCREEN_ON overlay)
 * ONLY while the target driver app is in the foreground.
 */
object ScreenAwakeKeeper {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var view: View? = null
    private var wm: WindowManager? = null
    private var wakeLock: PowerManager.WakeLock? = null

    fun setDriverForeground(service: AccessibilityService, inForeground: Boolean) {
        if (inForeground) {
            start(service)
        } else {
            stop()
        }
    }

    fun start(service: AccessibilityService) {
        // CPU partial WakeLock with safe timeout (auto-released if service crashes)
        if (wakeLock == null) {
            runCatching {
                val pm = service.getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SwiftGate::HotCpuLock")
                    ?.apply {
                        setReferenceCounted(false)
                        acquire(30L * 60L * 1000L) // 30 min max per foreground stretch
                    }
            }
        } else if (wakeLock?.isHeld == false) {
            runCatching { wakeLock?.acquire(30L * 60L * 1000L) }
        }

        mainHandler.post {
            if (view != null) return@post
            try {
                val v = View(service)
                val lp = WindowManager.LayoutParams(
                    1, 1,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                    PixelFormat.TRANSLUCENT
                )
                val w = service.getSystemService(WindowManager::class.java)
                w?.addView(v, lp)
                wm = w
                view = v
            } catch (_: Exception) {
            }
        }
    }

    fun stop() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        mainHandler.post {
            runCatching { view?.let { v -> wm?.removeView(v) } }
            view = null
            wm = null
        }
    }
}
