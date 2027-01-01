package com.bipin.clicker

import java.util.concurrent.TimeUnit

/**
 * Optional root fallback helper.
 * - Never crashes if the device is NOT rooted.
 * - Checks `su` once lazily and caches the result.
 * - Provides fast `input swipe` fallback and `svc data` net-off pulse fallback.
 */
object RootShell {

    @Volatile
    private var rootChecked = false

    @Volatile
    private var rootAvailable = false

    fun isRootAvailable(): Boolean {
        if (rootChecked) return rootAvailable
        synchronized(this) {
            if (rootChecked) return rootAvailable
            rootAvailable = try {
                val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "id"))
                val exited = p.waitFor(1200L, TimeUnit.MILLISECONDS)
                val ok = exited && p.exitValue() == 0
                runCatching { p.destroy() }
                ok
            } catch (_: Throwable) {
                false
            }
            rootChecked = true
            return rootAvailable
        }
    }

    fun runCommand(cmd: String, timeoutMs: Long = 1500L): Boolean {
        if (!isRootAvailable()) return false
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
            val exited = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            val ok = exited && p.exitValue() == 0
            runCatching { p.destroy() }
            ok
        } catch (_: Throwable) {
            false
        }
    }

    /** Optional root swipe fallback using `input swipe`. */
    fun swipe(startX: Float, y: Float, endX: Float, durationMs: Long): Boolean {
        if (!isRootAvailable()) return false
        val sx = startX.toInt()
        val sy = y.toInt()
        val ex = endX.toInt()
        val d = durationMs.coerceIn(40L, 250L)
        return runCommand("input swipe $sx $sy $ex $sy $d")
    }

    /** Optional root net-off pulse (mobile data off -> delay -> on). */
    fun pulseDataOff(durationMs: Long): Boolean {
        if (!isRootAvailable()) return false
        val sec = (durationMs.coerceIn(300L, 5000L) / 1000.0)
        return runCommand("svc data disable; sleep $sec; svc data enable", durationMs + 2000L)
    }
}
