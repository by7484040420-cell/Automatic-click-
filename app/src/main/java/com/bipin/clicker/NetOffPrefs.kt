package com.bipin.clicker

import android.content.Context

/**
 * Cached in-memory settings for Auto Net-Off (VPN), Debug Overlay, and Sound.
 * Rebuilt only when the user updates settings — 0ms reads on the hot accept path.
 */
object NetOffPrefs {

    const val MODE_ALL = "ALL"
    const val MODE_SELECTED = "SELECTED"

    val DEFAULT_TARGET_PACKAGES = setOf(
        "com.theporter.android.driverapp",
        "com.theporter.android.customerapp"
    )

    val TIMER_PRESETS_MS = longArrayOf(500L, 1000L, 1500L, 2000L, 3000L)

    private const val PREFS_NAME = "swiftgate_netoff_prefs"
    private const val KEY_ENABLED = "netoff_enabled"
    private const val KEY_MODE = "netoff_mode"
    private const val KEY_PACKAGES = "netoff_packages"
    private const val KEY_DURATION_MS = "netoff_duration_ms"
    private const val KEY_NON_MATCH = "netoff_on_non_match"
    private const val KEY_DEBUG_OVERLAY = "debug_overlay_enabled"
    private const val KEY_SOUND_ENABLED = "sound_enabled"

    @Volatile private var enabledCache: Boolean? = null
    @Volatile private var modeCache: String? = null
    @Volatile private var packagesCache: Set<String>? = null
    @Volatile private var durationCache: Long? = null
    @Volatile private var nonMatchCache: Boolean? = null
    @Volatile private var debugOverlayCache: Boolean? = null
    @Volatile private var soundEnabledCache: Boolean? = null

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun prewarm(ctx: Context) {
        isEnabled(ctx)
        getMode(ctx)
        getSelectedPackages(ctx)
        getDurationMs(ctx)
        isTriggerOnNonMatch(ctx)
        isDebugOverlayEnabled(ctx)
        isSoundEnabled(ctx)
    }

    fun isEnabled(ctx: Context): Boolean =
        enabledCache ?: prefs(ctx).getBoolean(KEY_ENABLED, true).also { enabledCache = it }

    fun setEnabled(ctx: Context, enabled: Boolean) {
        enabledCache = enabled
        prefs(ctx).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun getMode(ctx: Context): String =
        modeCache ?: (prefs(ctx).getString(KEY_MODE, MODE_SELECTED) ?: MODE_SELECTED)
            .also { modeCache = it }

    fun setMode(ctx: Context, mode: String) {
        val clean = if (mode == MODE_ALL) MODE_ALL else MODE_SELECTED
        modeCache = clean
        prefs(ctx).edit().putString(KEY_MODE, clean).apply()
    }

    fun getSelectedPackages(ctx: Context): Set<String> {
        packagesCache?.let { return it }
        val saved = prefs(ctx).getStringSet(KEY_PACKAGES, null)
        val result = if (saved == null) DEFAULT_TARGET_PACKAGES.toSet() else saved.toSet()
        packagesCache = result
        return result
    }

    fun setSelectedPackages(ctx: Context, pkgs: Set<String>) {
        val clean = pkgs.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        packagesCache = clean
        prefs(ctx).edit().putStringSet(KEY_PACKAGES, clean).apply()
    }

    fun getDurationMs(ctx: Context): Long =
        durationCache ?: prefs(ctx).getLong(KEY_DURATION_MS, 1000L).coerceIn(300L, 5000L)
            .also { durationCache = it }

    fun setDurationMs(ctx: Context, durationMs: Long) {
        val clean = durationMs.coerceIn(300L, 5000L)
        durationCache = clean
        prefs(ctx).edit().putLong(KEY_DURATION_MS, clean).apply()
    }

    fun isTriggerOnNonMatch(ctx: Context): Boolean =
        nonMatchCache ?: prefs(ctx).getBoolean(KEY_NON_MATCH, true).also { nonMatchCache = it }

    fun setTriggerOnNonMatch(ctx: Context, enabled: Boolean) {
        nonMatchCache = enabled
        prefs(ctx).edit().putBoolean(KEY_NON_MATCH, enabled).apply()
    }

    fun isDebugOverlayEnabled(ctx: Context): Boolean =
        debugOverlayCache ?: prefs(ctx).getBoolean(KEY_DEBUG_OVERLAY, false)
            .also { debugOverlayCache = it }

    fun setDebugOverlayEnabled(ctx: Context, enabled: Boolean) {
        debugOverlayCache = enabled
        prefs(ctx).edit().putBoolean(KEY_DEBUG_OVERLAY, enabled).apply()
        if (!enabled) DebugOverlay.hide()
    }

    fun isSoundEnabled(ctx: Context): Boolean =
        soundEnabledCache ?: prefs(ctx).getBoolean(KEY_SOUND_ENABLED, true)
            .also { soundEnabledCache = it }

    fun setSoundEnabled(ctx: Context, enabled: Boolean) {
        soundEnabledCache = enabled
        prefs(ctx).edit().putBoolean(KEY_SOUND_ENABLED, enabled).apply()
    }
}
