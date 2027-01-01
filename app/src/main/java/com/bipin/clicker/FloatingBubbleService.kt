package com.bipin.clicker

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlin.math.abs

/**
 * Draggable round floating bubble (TYPE_APPLICATION_OVERLAY).
 * - Tap = open MainActivity
 * - Long-press = pause / resume Auto-Accept
 */
class FloatingBubbleService : Service() {

    companion object {
        @Volatile
        var isRunning: Boolean = false
            private set
    }

    private var windowManager: WindowManager? = null
    private var bubbleView: TextView? = null
    private lateinit var params: WindowManager.LayoutParams
    private val handler = Handler(Looper.getMainLooper())
    private var longPressTriggered = false
    private var lastBubbleKey = ""

    private val statusUpdater = object : Runnable {
        override fun run() {
            refreshStatus()
            handler.postDelayed(this, 600L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        try {
            startForegroundWithNotification()
        } catch (e: Exception) {
            isRunning = false
            stopSelf()
            return
        }

        if (!PermissionManager.isOverlayPermissionGranted(this)) {
            isRunning = false
            stopSelf()
            return
        }

        isRunning = true
        setRunningFlag(true)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        val dp = resources.displayMetrics.density
        val sizePx = (58 * dp).toInt()

        val view = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            text = "ON"
            background = roundBg("#10B981", "#064E3B", dp)
        }
        bubbleView = view

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        }

        params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (12 * dp).toInt()
            y = (280 * dp).toInt()
            alpha = 0.8f // Android 12+ untrusted touch safety
        }

        var downRawX = 0f
        var downRawY = 0f
        var downX = 0
        var downY = 0
        var moved = false

        val longPressRunnable = Runnable {
            longPressTriggered = true
            val nextPaused = !AreaPrefs.isPaused(this)
            AreaPrefs.setPaused(this, nextPaused)
            Toast.makeText(
                this,
                if (nextPaused) "Auto-Accept PAUSED" else "Auto-Accept READY",
                Toast.LENGTH_SHORT
            ).show()
            refreshStatus()
        }

        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    downX = params.x
                    downY = params.y
                    moved = false
                    longPressTriggered = false
                    handler.postDelayed(longPressRunnable, 550L)
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    if (abs(dx) > 10 || abs(dy) > 10) {
                        moved = true
                        handler.removeCallbacks(longPressRunnable)
                    }
                    params.x = downX + dx
                    params.y = downY + dy
                    runCatching { windowManager?.updateViewLayout(view, params) }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    handler.removeCallbacks(longPressRunnable)
                    if (!moved && !longPressTriggered) {
                        openMainApp()
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPressRunnable)
                    true
                }

                else -> false
            }
        }

        runCatching { windowManager?.addView(view, params) }
        handler.post(statusUpdater)
    }

    private fun roundBg(fillHex: String, strokeHex: String, dp: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor(fillHex))
            setStroke((2 * dp).toInt().coerceAtLeast(2), Color.parseColor(strokeHex))
        }

    private fun refreshStatus() {
        val paused = AreaPrefs.isPaused(this)
        val status = getSharedPreferences("clicker_live_status", Context.MODE_PRIVATE)
            .getString("status", if (paused) "PAUSED" else "READY") ?: "READY"
        val key = "$status:$paused"
        if (key == lastBubbleKey) return
        lastBubbleKey = key

        val dp = resources.displayMetrics.density
        bubbleView?.apply {
            when {
                paused || status == "OFF" || status == "PAUSED" -> {
                    text = "OFF"
                    background = roundBg("#EF4444", "#7F1D1D", dp)
                }
                status == "ORDER ACCEPTED" -> {
                    text = "OK!"
                    background = roundBg("#10B981", "#065F46", dp)
                }
                status == "ORDER REJECTED" -> {
                    text = "REJ"
                    background = roundBg("#F59E0B", "#92400E", dp)
                }
                else -> {
                    text = "ON"
                    background = roundBg("#10B981", "#064E3B", dp)
                }
            }
        }
    }

    private fun openMainApp() {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        try {
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
            PendingIntent.getActivity(this, 0, intent, flags).send()
        } catch (_: Exception) {
            runCatching { startActivity(intent) }
        }
    }

    private fun startForegroundWithNotification() {
        val channelId = "bipin_clicker_bubble"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "SwiftGate Bubble",
                NotificationManager.IMPORTANCE_MIN
            )
            getSystemService(NotificationManager::class.java)
                ?.createNotificationChannel(channel)
        }
        val notification = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_service_on)
            .setContentTitle("SwiftGate active")
            .setContentText("Tap bubble to open · Long-press to pause/resume")
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            ServiceCompat.startForeground(
                this,
                777,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(777, notification)
        }
    }

    private fun setRunningFlag(running: Boolean) {
        getSharedPreferences("clicker_area_prefs", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("bubble_running", running)
            .apply()
    }

    override fun onDestroy() {
        isRunning = false
        handler.removeCallbacksAndMessages(null)
        setRunningFlag(false)
        bubbleView?.let { runCatching { windowManager?.removeView(it) } }
        bubbleView = null
        super.onDestroy()
    }
}
