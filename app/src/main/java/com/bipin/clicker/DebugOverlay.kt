package com.bipin.clicker

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView

/**
 * Small floating debug overlay showing the last decision & Net-Off error.
 * Runtime-toggled via NetOffPrefs.isDebugOverlayEnabled(context).
 * Alpha is capped at 0.8f to satisfy Android 12+ untrusted-touch rules.
 */
object DebugOverlay {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null
    private var view: TextView? = null
    private var lastText: String? = null

    fun update(context: Context, message: String) {
        if (!NetOffPrefs.isDebugOverlayEnabled(context)) return
        mainHandler.post {
            try {
                if (!NetOffPrefs.isDebugOverlayEnabled(context)) {
                    removeViewNow()
                    return@post
                }
                ensureView(context)
                val vpnErr = NetPulseVpnService.lastError
                val clean = message.lines().filter { it.isNotBlank() }.take(3).joinToString(" | ")
                val text = if (vpnErr.isNotBlank() && !clean.contains(vpnErr)) {
                    "$clean | VPN: $vpnErr"
                } else {
                    clean
                }
                if (text != lastText) {
                    lastText = text
                    view?.text = text
                }
            } catch (_: Exception) {
            }
        }
    }

    fun hide() {
        mainHandler.post { removeViewNow() }
    }

    fun occupiedBottomPx(): Int = view?.let { it.height + 20 } ?: 0

    private fun removeViewNow() {
        view?.let { v -> runCatching { windowManager?.removeView(v) } }
        view = null
        lastText = null
    }

    private fun ensureView(context: Context) {
        if (view != null) return
        windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

        val tv = TextView(context).apply {
            setBackgroundColor(Color.parseColor("#E60A0D10"))
            setTextColor(Color.parseColor("#10B981"))
            textSize = 10f
            setPadding(16, 8, 16, 8)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }

        val overlayType = when {
            context is AccessibilityService -> WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O -> WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else -> @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP
            y = 0
            alpha = 0.8f
        }

        runCatching { windowManager?.addView(tv, params) }
        view = tv
    }
}
