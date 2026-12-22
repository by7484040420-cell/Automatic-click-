package com.bipin.clicker

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import java.net.HttpURLConnection
import java.net.URL

/**
 * Fast Mandatory Automatic Update + Remote Control + Kill Switch + Broadcast system.
 *
 * Reads BOTH:
 * 1) Server app-control / heartbeat payload (`LicenseManager`)
 * 2) GitHub repo (`by7484040420-cell/bipin-licenses/main/update.txt`)
 *
 * Supported update.txt keys:
 *   #BIPIN-UPDATE
 *   VERSION_CODE=4
 *   VERSION_NAME=1.4
 *   MIN_VERSION=4
 *   FORCE_UPDATE=ON          (default ON: har naya GitHub update zaroori hoga, jab tak OFF na likha ho)
 *   URL=https://github.com/by7484040420-cell/Automatic-click-/releases/latest/download/SwiftGate.apk
 *   NOTES=0ms instant action | 10-15ms swipe | Mandatory auto-update
 *   KILL_SWITCH=OFF          (ON/TRUE/1 = app band/lock ya crash)
 *   KILL_MODE=lock           (lock = Owner Block Screen, crash = turant band/exit)
 *   KILL_MESSAGE=App temporarily disabled by Owner.
 *   BROADCAST=Optional notice banner for riders
 */
object UpdateManager {

    private const val UPDATE_URL =
        "https://raw.githubusercontent.com/by7484040420-cell/bipin-licenses/main/update.txt"
    const val DEFAULT_APK_URL =
        "https://github.com/by7484040420-cell/Automatic-click-/releases/latest/download/SwiftGate.apk"

    private const val PREFS = "update_prefs"
    private const val K_SNOOZE_CODE = "snooze_code"
    private const val K_SNOOZE_UNTIL = "snooze_until"
    private const val SNOOZE_MS = 6L * 60L * 60L * 1000L
    private const val MARKER = "#BIPIN-UPDATE"

    // ZAROORI update (FORCE_UPDATE / MIN_VERSION) ka saved record
    private const val K_BLOCK_MIN = "block_min"
    private const val K_BLOCK_CODE = "block_code"
    private const val K_BLOCK_NAME = "block_name"
    private const val K_BLOCK_URL = "block_url"
    private const val K_BLOCK_NOTES = "block_notes"
    private const val K_BLOCK_FORCED = "block_forced"

    // Remote Kill Switch & Broadcast record
    private const val K_REMOTE_KILLED = "remote_killed"
    private const val K_KILL_MODE = "kill_mode"
    private const val K_KILL_MSG = "kill_msg"
    private const val K_BROADCAST = "broadcast_msg"

    class Info(
        val code: Int,
        val name: String,
        val minCode: Int,
        val url: String,
        val notes: List<String>,
        val forceUpdate: Boolean = true,
        val killSwitch: Boolean = false,
        val killMode: String = "lock",
        val killMessage: String = "",
        val broadcastMessage: String = ""
    ) {
        fun isForced(cur: Int) = code > cur && (forceUpdate || minCode > cur)
        fun hasUpdatePayload() = code > 0 && url.startsWith("https://")
    }

    @Volatile private var checking = false
    @Volatile private var showing = false
    @Volatile private var blockLoaded = false
    @Volatile private var blockMin = 0
    @Volatile private var blockCode = 0
    @Volatile private var blockForcedFlag = false
    @Volatile private var curCode = -1
    @Volatile private var lastBlockedLaunchAt = 0L

    @Volatile private var controlLoaded = false
    @Volatile private var remoteKilledFlag = false
    @Volatile private var killModeVal = "lock"
    @Volatile private var killMsgVal = "App temporarily disabled by Owner."
    @Volatile private var broadcastMsgVal = ""

    private fun ensureBlock(ctx: Context) {
        val app = ctx.applicationContext
        if (curCode < 0) curCode = currentCode(app)
        if (blockLoaded) return
        synchronized(this) {
            if (blockLoaded) return
            val p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            blockMin = p.getInt(K_BLOCK_MIN, 0)
            blockCode = p.getInt(K_BLOCK_CODE, 0)
            blockForcedFlag = p.getBoolean(K_BLOCK_FORCED, false)
            blockLoaded = true
        }
    }

    private fun ensureControl(ctx: Context) {
        if (controlLoaded) return
        synchronized(this) {
            if (controlLoaded) return
            val p = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            remoteKilledFlag = p.getBoolean(K_REMOTE_KILLED, false)
            killModeVal = p.getString(K_KILL_MODE, "lock") ?: "lock"
            killMsgVal = p.getString(K_KILL_MSG, "App temporarily disabled by Owner.")
                ?: "App temporarily disabled by Owner."
            broadcastMsgVal = p.getString(K_BROADCAST, "") ?: ""
            controlLoaded = true
        }
    }

    /**
     * true = zaroori update aa chuka hai aur ye purana version hai (bina update ke app nahi chalega).
     */
    fun isBlocked(ctx: Context): Boolean {
        ensureBlock(ctx)
        val cur = currentCode(ctx.applicationContext)
        curCode = cur
        if (blockMin > cur) return true
        if (blockForcedFlag && blockCode > cur) return true
        return false
    }

    fun isRemoteKilled(ctx: Context): Boolean {
        ensureControl(ctx)
        return remoteKilledFlag
    }

    fun getKillMode(ctx: Context): String {
        ensureControl(ctx)
        return if (killModeVal.equals("crash", ignoreCase = true)) "crash" else "lock"
    }

    fun getKillMessage(ctx: Context): String {
        ensureControl(ctx)
        return killMsgVal.ifBlank { "App temporarily disabled by Owner." }
    }

    fun getBroadcastMessage(ctx: Context): String {
        ensureControl(ctx)
        return broadcastMsgVal
    }

    private fun saveRemoteControl(
        app: Context,
        killed: Boolean,
        killMode: String,
        killMsg: String,
        broadcast: String
    ) {
        val cleanMode = if (killMode.equals("crash", ignoreCase = true)) "crash" else "lock"
        val cleanMsg = killMsg.trim().ifBlank { "App temporarily disabled by Owner." }
        val cleanBroadcast = broadcast.trim()
        remoteKilledFlag = killed
        killModeVal = cleanMode
        killMsgVal = cleanMsg
        broadcastMsgVal = cleanBroadcast
        controlLoaded = true
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(K_REMOTE_KILLED, killed)
            .putString(K_KILL_MODE, cleanMode)
            .putString(K_KILL_MSG, cleanMsg)
            .putString(K_BROADCAST, cleanBroadcast)
            .apply()
    }

    fun applyServerKillAndBroadcast(
        ctx: Context,
        killed: Boolean,
        killMode: String,
        killMsg: String,
        broadcast: String
    ) {
        saveRemoteControl(ctx.applicationContext, killed, killMode, killMsg, broadcast)
    }

    /**
     * Called by LicenseManager whenever heartbeat returns full appControl + update payload.
     */
    fun applyServerControl(
        ctx: Context,
        killed: Boolean,
        killMode: String,
        killMsg: String,
        broadcast: String,
        updateCode: Int = 0,
        updateName: String = "",
        minCode: Int = 0,
        url: String = "",
        notes: List<String> = emptyList(),
        forceUpdate: Boolean = true
    ) {
        val app = ctx.applicationContext
        saveRemoteControl(app, killed, killMode, killMsg, broadcast)
        val cur = currentCode(app)
        curCode = cur
        if (updateCode > 0 && url.startsWith("https://")) {
            val i = Info(
                code = updateCode,
                name = updateName.ifBlank { updateCode.toString() },
                minCode = maxOf(minCode, if (forceUpdate) updateCode else minCode),
                url = url,
                notes = notes,
                forceUpdate = forceUpdate
            )
            if (i.isForced(cur)) {
                saveBlock(app, i)
                Handler(Looper.getMainLooper()).post { showBlockedNow(app) }
            } else if (updateCode <= cur) {
                clearBlock(app)
            }
        } else if (updateCode > 0 && updateCode <= cur && minCode <= cur) {
            clearBlock(app)
        }
    }

    /**
     * Stops watcher/bubble immediately when remote kill switch is ON.
     * In 'crash' mode, terminates the process immediately; in 'lock' mode, shows non-dismissible lock screen.
     */
    fun enforceKillSwitchIfNeeded(ctx: Context, activity: Activity? = null): Boolean {
        if (!isRemoteKilled(ctx)) return false
        val app = ctx.applicationContext
        AreaPrefs.setPaused(app, true)
        runCatching { app.stopService(Intent(app, FloatingBubbleService::class.java)) }
        runCatching { DebugOverlay.hide() }
        runCatching { SwipeIndicator.hide() }

        if (getKillMode(app) == "crash") {
            if (activity != null) {
                runCatching { activity.finishAffinity() }
            }
            Process.killProcess(Process.myPid())
            return true
        }

        if (activity !is UpdateActivity) {
            launchKillScreen(app)
            if (activity != null && !activity.isFinishing) {
                runCatching { activity.finish() }
            }
        }
        return true
    }

    fun launchKillScreen(ctx: Context) {
        val app = ctx.applicationContext
        val it = Intent(app, UpdateActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(UpdateActivity.EXTRA_IS_KILL, true)
            putExtra(UpdateActivity.EXTRA_FORCED, true)
            putExtra(UpdateActivity.EXTRA_KILL_MESSAGE, getKillMessage(app))
        }
        try {
            showing = true
            app.startActivity(it)
        } catch (_: Exception) {
            showing = false
        }
    }

    private fun saveBlock(app: Context, i: Info) {
        val effectiveMin = maxOf(i.minCode, if (i.forceUpdate) i.code else i.minCode)
        blockMin = effectiveMin
        blockCode = i.code
        blockForcedFlag = i.forceUpdate || i.minCode > currentCode(app)
        blockLoaded = true
        curCode = currentCode(app)
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(K_BLOCK_MIN, effectiveMin)
            .putInt(K_BLOCK_CODE, i.code)
            .putString(K_BLOCK_NAME, i.name)
            .putString(K_BLOCK_URL, i.url)
            .putString(K_BLOCK_NOTES, i.notes.joinToString("|"))
            .putBoolean(K_BLOCK_FORCED, blockForcedFlag)
            .apply()

        // Immediately stop auto-accept & bubble while mandatory update is pending
        AreaPrefs.setPaused(app, true)
        runCatching { app.stopService(Intent(app, FloatingBubbleService::class.java)) }
        runCatching { DebugOverlay.hide() }
        runCatching { SwipeIndicator.hide() }
    }

    private fun clearBlock(app: Context) {
        blockMin = 0
        blockCode = 0
        blockForcedFlag = false
        blockLoaded = true
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(K_BLOCK_MIN)
            .remove(K_BLOCK_CODE)
            .remove(K_BLOCK_FORCED)
            .apply()
    }

    private fun launch(
        app: Context,
        code: Int,
        name: String,
        url: String,
        notes: List<String>,
        forced: Boolean
    ) {
        val now = System.currentTimeMillis()
        if (showing && (!forced || now - lastBlockedLaunchAt < 1200L)) return
        showing = true
        if (forced) lastBlockedLaunchAt = now
        val it = Intent(app, UpdateActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
            putExtra(UpdateActivity.EXTRA_IS_KILL, false)
            putExtra(UpdateActivity.EXTRA_CODE, code)
            putExtra(UpdateActivity.EXTRA_NAME, name)
            putExtra(UpdateActivity.EXTRA_URL, url)
            putExtra(UpdateActivity.EXTRA_NOTES, ArrayList(notes))
            putExtra(UpdateActivity.EXTRA_FORCED, forced)
        }
        try {
            app.startActivity(it)
        } catch (_: Exception) {
            showing = false
        }
    }

    /** Internet ke bina bhi: pehle se mila zaroori update ya kill screen turant dikhao. */
    fun showBlockedNow(ctx: Context): Boolean {
        if (isRemoteKilled(ctx)) {
            enforceKillSwitchIfNeeded(ctx, ctx as? Activity)
            return true
        }
        if (!isBlocked(ctx)) return false
        val app = ctx.applicationContext
        val p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val url = p.getString(K_BLOCK_URL, "")?.takeIf { it.startsWith("https://") } ?: DEFAULT_APK_URL
        launch(
            app,
            p.getInt(K_BLOCK_CODE, 0),
            p.getString(K_BLOCK_NAME, "") ?: "",
            url,
            (p.getString(K_BLOCK_NOTES, "") ?: "").split("|").filter { it.isNotBlank() },
            true
        )
        return true
    }

    fun currentCode(ctx: Context): Int = try {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode.toInt()
        else @Suppress("DEPRECATION") pi.versionCode
    } catch (_: Exception) {
        0
    }

    fun currentName(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
    } catch (_: Exception) {
        ""
    }

    /** UpdateActivity band hone par flag hatao. */
    fun markClosed() {
        showing = false
    }

    /** "Baad me" dabaya: sirf optional update ke liye 6 ghante snooze. */
    fun snooze(ctx: Context, code: Int) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(K_SNOOZE_CODE, code)
            .putLong(K_SNOOZE_UNTIL, System.currentTimeMillis() + SNOOZE_MS)
            .apply()
    }

    private fun isSnoozed(ctx: Context, code: Int): Boolean {
        val p = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return p.getInt(K_SNOOZE_CODE, -1) == code && System.currentTimeMillis() < p.getLong(K_SNOOZE_UNTIL, 0L)
    }

    /**
     * Background me turant GitHub update.txt check karo (Mandatory Update + Kill Switch + Broadcast).
     * Naya VERSION_CODE milte hi (jab tak explicitly FORCE_UPDATE=OFF na ho) non-dismissible popup lock ho jayega.
     */
    fun checkAndPrompt(ctx: Context, fromService: Boolean = false, onChecked: (() -> Unit)? = null) {
        val app = ctx.applicationContext
        if (checking) {
            onChecked?.let { Handler(Looper.getMainLooper()).post(it) }
            return
        }
        checking = true
        Thread {
            var info: Info? = null
            try {
                info = fetch()
            } catch (_: Exception) {
                // internet/server dikkat: ignore, cached block state enforced rahega
            } finally {
                checking = false
            }

            val main = Handler(Looper.getMainLooper())
            val i = info
            if (i == null) {
                if (isBlocked(app)) {
                    main.post {
                        showBlockedNow(app)
                        onChecked?.invoke()
                    }
                } else {
                    onChecked?.let { main.post(it) }
                }
                return@Thread
            }

            ensureControl(app)
            val effectiveKill = i.killSwitch || (remoteKilledFlag && !i.killSwitch && i.killMessage.isBlank())
            if (i.killSwitch) {
                saveRemoteControl(app, true, i.killMode, i.killMessage, i.broadcastMessage)
                main.post {
                    enforceKillSwitchIfNeeded(app, ctx as? Activity)
                    onChecked?.invoke()
                }
                return@Thread
            } else if (i.broadcastMessage.isNotBlank()) {
                saveRemoteControl(app, effectiveKill, killModeVal, killMsgVal, i.broadcastMessage)
            }

            val cur = currentCode(app)
            curCode = cur
            if (i.hasUpdatePayload()) {
                val newer = i.code > cur
                val forced = newer && i.isForced(cur)
                if (forced) {
                    saveBlock(app, i)
                } else if (!newer && i.minCode <= cur) {
                    clearBlock(app)
                }
                if (newer && (forced || (!fromService && !isSnoozed(app, i.code)))) {
                    main.post {
                        launch(app, i.code, i.name, i.url, i.notes, forced)
                        onChecked?.invoke()
                    }
                    return@Thread
                }
            } else if (i.code > 0 && i.code <= cur && i.minCode <= cur) {
                clearBlock(app)
            }

            main.post { onChecked?.invoke() }
        }.start()
    }

    private fun fetch(): Info? {
        val conn = URL("$UPDATE_URL?t=${System.currentTimeMillis()}").openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 4000
            conn.readTimeout = 4000
            conn.useCaches = false
            conn.setRequestProperty("Cache-Control", "no-cache, no-store")
            conn.setRequestProperty("Pragma", "no-cache")
            conn.setRequestProperty("User-Agent", "SwiftGate-Updater")
            if (conn.responseCode != 200) return null
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            if (!body.contains(MARKER)) return null
            return parse(body)
        } finally {
            conn.disconnect()
        }
    }

    private fun parse(body: String): Info? {
        val m = HashMap<String, String>()
        for (raw in body.lines()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val idx = line.indexOf('=')
            if (idx <= 0) continue
            m[line.substring(0, idx).trim().uppercase()] = line.substring(idx + 1).trim()
        }
        val code = m["VERSION_CODE"]?.toIntOrNull() ?: 0
        val rawUrl = m["URL"] ?: ""
        val safeUrl = when {
            rawUrl.startsWith("https://") -> rawUrl
            code > 0 -> DEFAULT_APK_URL
            else -> ""
        }
        val forceRaw = (m["FORCE_UPDATE"] ?: "").trim().uppercase()
        // Default MANDATORY whenever a newer VERSION_CODE is pushed on GitHub,
        // unless owner explicitly writes FORCE_UPDATE=OFF (or FALSE/0)
        val forceUpdate = when (forceRaw) {
            "OFF", "FALSE", "0", "NO" -> false
            else -> true
        }
        val killRaw = (m["KILL_SWITCH"] ?: "OFF").trim().uppercase()
        val killOn = killRaw == "ON" || killRaw == "TRUE" || killRaw == "1" || killRaw == "CRASH"
        val killModeRaw = (m["KILL_MODE"] ?: if (killRaw == "CRASH") "crash" else "lock").trim().lowercase()
        val killMode = if (killModeRaw == "crash") "crash" else "lock"
        val killMsg = m["KILL_MESSAGE"] ?: ""
        val broadcast = m["BROADCAST"] ?: ""

        if (code <= 0 && !killOn && broadcast.isBlank()) return null

        return Info(
            code = code,
            name = m["VERSION_NAME"] ?: if (code > 0) code.toString() else "",
            minCode = m["MIN_VERSION"]?.toIntOrNull() ?: if (forceUpdate) code else 0,
            url = safeUrl,
            notes = (m["NOTES"] ?: "").split("|").map { it.trim() }.filter { it.isNotEmpty() },
            forceUpdate = forceUpdate,
            killSwitch = killOn,
            killMode = killMode,
            killMessage = killMsg,
            broadcastMessage = broadcast
        )
    }
}
