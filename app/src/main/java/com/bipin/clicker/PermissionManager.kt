package com.bipin.clicker

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.accessibility.AccessibilityManager

/**
 * Har permission/service ka ASLI status check karta hai - kabhi bhi galat/optimistic
 * "enabled" nahi bolta. Android khud hi restricted permissions (Accessibility, Overlay)
 * ko silently enable nahi hone deta - user ko khud Settings me jaake ON karna padta hai.
 */
object PermissionManager {

    /** Kya humari OrderWatcherService Accessibility Settings me user ne ON ki hai. */
    fun isAccessibilityServiceEnabled(context: Context): Boolean {
        val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
            ?: return false
        val enabledServices = am.getEnabledAccessibilityServiceList(
            AccessibilityServiceInfo.FEEDBACK_ALL_MASK
        )
        return enabledServices.any { info ->
            info.resolveInfo.serviceInfo.packageName == context.packageName &&
                info.resolveInfo.serviceInfo.name == OrderWatcherService::class.java.name
        }
    }

    /** "Display over other apps" - floating bubble aur swipe zone ke liye zaroori hai. */
    fun isOverlayPermissionGranted(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(context)
        } else {
            true
        }
    }

    /** Android 13+ par notification dikhane ke liye permission chahiye hoti hai. */
    fun isNotificationPermissionGranted(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            androidx.core.content.ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.POST_NOTIFICATIONS
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    /** Battery optimization se exempt (Unrestricted) hona zaroori hai warna background service band ho jati hai. */
    fun isBatteryOptimizationIgnored(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
            pm.isIgnoringBatteryOptimizations(context.packageName)
        } catch (_: Exception) {
            true
        }
    }

    /** Net-Off VPN permission check (true = already granted). */
    fun isVpnPermissionGranted(context: Context): Boolean {
        return try {
            android.net.VpnService.prepare(context) == null
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Floating Bubble service abhi chal rahi hai ya nahi - service khud is flag ko
     * onCreate/onDestroy me set/clear karti hai.
     */
    fun isFloatingBubbleRunning(context: Context): Boolean {
        return FloatingBubbleService.isRunning
    }

    @Volatile private var cachedReady: Boolean = false
    @Volatile private var cachedReadyAtUptime: Long = 0L

    fun invalidateReadyCache() {
        cachedReadyAtUptime = 0L
    }

    /** Sab kuch (Accessibility + Overlay + Notification + Battery Unrestricted) set hai ya nahi. */
    fun isEverythingReady(context: Context): Boolean {
        val ready = isAccessibilityServiceEnabled(context) &&
            isOverlayPermissionGranted(context) &&
            isNotificationPermissionGranted(context) &&
            isBatteryOptimizationIgnored(context)
        cachedReady = ready
        cachedReadyAtUptime = android.os.SystemClock.uptimeMillis()
        return ready
    }

    /** Hot-path check (0ms memory hit, refreshes every 1500ms) so accessibility events don't stall on 4 Binder IPCs. */
    fun isEverythingReadyFast(context: Context): Boolean {
        val now = android.os.SystemClock.uptimeMillis()
        if (cachedReadyAtUptime > 0L && now - cachedReadyAtUptime < 1500L) {
            return cachedReady
        }
        return isEverythingReady(context)
    }

    fun missingSettingsList(context: Context): List<String> {
        val missing = mutableListOf<String>()
        if (!isAccessibilityServiceEnabled(context)) missing.add("Accessibility Service")
        if (!isOverlayPermissionGranted(context)) missing.add("Display over other apps")
        if (!isNotificationPermissionGranted(context)) missing.add("Notifications")
        if (!isBatteryOptimizationIgnored(context)) missing.add("Battery Unrestricted")
        return missing
    }
}
