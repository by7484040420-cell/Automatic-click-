package com.bipin.clicker

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import java.net.HttpURLConnection
import java.net.URL
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Hardened Fast Mandatory Automatic Update + Remote Control + Kill Switch + Broadcast system.
 *
 * - Hot-path zero Binder IPC: `isBlocked(ctx)` reads cached memory fields in nanoseconds
 *   so order detection/swipe stays 5ms fast.
 * - Dual-source enforcement: GitHub `update.txt` + server `/api/public/app-control` / heartbeat.
 * - Tamper-resistant HMAC signature on saved mandatory block state + monotonic version floor.
 * - Optional SHA-256 verification before launching APK installer.
 * - Non-dismissible lock on forced updates (no snooze, blocks service, bubble, and all screens).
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
    private const val MIN_CHECK_INTERVAL_MS = 3_000L

    // ZAROORI update (FORCE_UPDATE / MIN_VERSION) ka signed record
    private const val K_BLOCK_MIN = "block_min"
    private const val K_BLOCK_CODE = "block_code"
    private const val K_BLOCK_NAME = "block_name"
    private const val K_BLOCK_URL = "block_url"
    private const val K_BLOCK_NOTES = "block_notes"
    private const val K_BLOCK_FORCED = "block_forced"
    private const val K_BLOCK_SHA256 = "block_sha256"
    private const val K_BLOCK_SIG = "block_sig"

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
        val sha256: String = "",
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
    @Volatile private var lastCheckUptime = 0L
    @Volatile private var blockLoaded = false
    @Volatile private var blockMin = 0
    @Volatile private var blockCode = 0
    @Volatile private var blockForcedFlag = false
    @Volatile private var blockSha256 = ""
    @Volatile private var curCode = -1
    @Volatile private var lastBlockedLaunchAt = 0L

    @Volatile private var controlLoaded = false
    @Volatile private var remoteKilledFlag = false
    @Volatile private var killModeVal = "lock"
    @Volatile private var killMsgVal = "App temporarily disabled by Owner."
    @Volatile private var broadcastMsgVal = ""

    private fun signBlock(ctx: Context, min: Int, code: Int, forced: Boolean): String {
        return try {
            val mac = Mac.getInstance("HmacSHA256")
            val key = "SG#UPD#${ctx.packageName}#9x2v".toByteArray(Charsets.UTF_8)
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            val raw = "$min|$code|${if (forced) 1 else 0}"
            mac.doFinal(raw.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            ""
        }
    }

    private fun ensureBlock(ctx: Context) {
        val app = ctx.applicationContext
        if (curCode < 0) {
            curCode = currentCode(app)
        }
        if (blockLoaded) return
        synchronized(this) {
            if (blockLoaded) return
            val p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val savedMin = p.getInt(K_BLOCK_MIN, 0)
            val savedCode = p.getInt(K_BLOCK_CODE, 0)
            val savedForced = p.getBoolean(K_BLOCK_FORCED, false)
            val savedSha = p.getString(K_BLOCK_SHA256, "") ?: ""
            val savedSig = p.getString(K_BLOCK_SIG, "") ?: ""
            // Fail-closed: agar prefs tampered ho (sig na mile), tab bhi block_code/block_min preserve rahe
            if (savedMin > 0 || savedCode > 0) {
                val expected = signBlock(app, savedMin, savedCode, savedForced)
                if (savedSig.isNotEmpty() && expected.isNotEmpty() && savedSig != expected) {
                    blockMin = maxOf(savedMin, savedCode)
                    blockCode = maxOf(savedMin, savedCode)
                    blockForcedFlag = true
                } else {
                    blockMin = savedMin
                    blockCode = savedCode
                    blockForcedFlag = savedForced
                }
            }
            blockSha256 = savedSha.trim().lowercase()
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
     * ULTRA-FAST (0.001ms, ZERO Binder IPC) check:
     * true = zaroori update aa chuka hai aur ye purana version hai (bina update ke app nahi chalega).
     */
    fun isBlocked(ctx: Context): Boolean {
        ensureBlock(ctx)
        val cur = curCode
        if (cur <= 0) return false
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

    fun getRequiredSha256(ctx: Context): String {
        ensureBlock(ctx)
        return blockSha256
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
        forceUpdate: Boolean = true,
        sha256: String = ""
    ) {
        val app = ctx.applicationContext
        saveRemoteControl(app, killed, killMode, killMsg, broadcast)
        val cur = refreshCurrentCode(app)
        if (updateCode > 0 && url.startsWith("https://")) {
            val i = Info(
                code = updateCode,
                name = updateName.ifBlank { updateCode.toString() },
                minCode = maxOf(minCode, if (forceUpdate) updateCode else minCode),
                url = url,
                notes = notes,
                forceUpdate = forceUpdate,
                sha256 = sha256.trim().lowercase()
            )
            if (i.isForced(cur)) {
                saveBlock(app, i)
                Handler(Looper.getMainLooper()).post { showBlockedNow(app) }
            } else if (updateCode <= cur && minCode <= cur) {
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
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            )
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
        val cur = refreshCurrentCode(app)
        val effectiveMin = maxOf(blockMin, i.minCode, if (i.forceUpdate) i.code else i.minCode)
        val effectiveCode = maxOf(blockCode, i.code)
        blockMin = effectiveMin
        blockCode = effectiveCode
        blockForcedFlag = i.forceUpdate || effectiveMin > cur
        blockSha256 = i.sha256.trim().lowercase()
        blockLoaded = true
        val sig = signBlock(app, blockMin, blockCode, blockForcedFlag)
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(K_BLOCK_MIN, blockMin)
            .putInt(K_BLOCK_CODE, blockCode)
            .putString(K_BLOCK_NAME, i.name)
            .putString(K_BLOCK_URL, i.url)
            .putString(K_BLOCK_NOTES, i.notes.joinToString("|"))
            .putBoolean(K_BLOCK_FORCED, blockForcedFlag)
            .putString(K_BLOCK_SHA256, blockSha256)
            .putString(K_BLOCK_SIG, sig)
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
        blockSha256 = ""
        blockLoaded = true
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(K_BLOCK_MIN)
            .remove(K_BLOCK_CODE)
            .remove(K_BLOCK_FORCED)
            .remove(K_BLOCK_SHA256)
            .remove(K_BLOCK_SIG)
            .apply()
    }

    private fun launch(
        app: Context,
        code: Int,
        name: String,
        url: String,
        notes: List<String>,
        forced: Boolean,
        sha256: String = ""
    ) {
        val now = System.currentTimeMillis()
        if (showing && (!forced || now - lastBlockedLaunchAt < 1200L)) return
        showing = true
        if (forced) lastBlockedLaunchAt = now
        val it = Intent(app, UpdateActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            )
            putExtra(UpdateActivity.EXTRA_IS_KILL, false)
            putExtra(UpdateActivity.EXTRA_CODE, code)
            putExtra(UpdateActivity.EXTRA_NAME, name)
            putExtra(UpdateActivity.EXTRA_URL, url)
            putExtra(UpdateActivity.EXTRA_NOTES, ArrayList(notes))
            putExtra(UpdateActivity.EXTRA_FORCED, forced)
            putExtra(UpdateActivity.EXTRA_SHA256, sha256)
        }
        try {
            app.startActivity(it)
        } catch (_: Exception) {
            showing = false
        }
    }

    /** Internet ke bina bhi: pehle se mila zaroori update ya kill screen turant dikhao. */
    fun showBlockedNow(ctx: Context): Boolean {
        refreshCurrentCode(ctx.applicationContext)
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
            maxOf(blockCode, p.getInt(K_BLOCK_CODE, 0)),
            p.getString(K_BLOCK_NAME, "") ?: "",
            url,
            (p.getString(K_BLOCK_NOTES, "") ?: "").split("|").filter { it.isNotBlank() },
            true,
            p.getString(K_BLOCK_SHA256, "") ?: blockSha256
        )
        return true
    }

    fun refreshCurrentCode(ctx: Context): Int {
        val code = currentCode(ctx.applicationContext)
        curCode = code
        return code
    }

    fun currentCode(ctx: Context): Int = try {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode.toInt()
        else @Suppress("DEPRECATION") pi.versionCode
    } catch (_: Exception) {
        if (curCode > 0) curCode else 0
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

    /** "Baad me" dabaya: sirf optional update ke liye 6 ghante snooze. Forced update kabhi snooze nahi hota. */
    fun snooze(ctx: Context, code: Int) {
        if (isBlocked(ctx)) return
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
    fun checkAndPrompt(
        ctx: Context,
        fromService: Boolean = false,
        forceCheck: Boolean = false,
        onChecked: (() -> Unit)? = null
    ) {
        val app = ctx.applicationContext
        val nowUp = SystemClock.uptimeMillis()
        if (checking || (!forceCheck && lastCheckUptime > 0L && nowUp - lastCheckUptime < MIN_CHECK_INTERVAL_MS)) {
            onChecked?.let { Handler(Looper.getMainLooper()).post(it) }
            return
        }
        checking = true
        lastCheckUptime = nowUp
        Thread {
            var info: Info? = null
            try {
                info = fetch()
            } catch (_: Exception) {
                // internet/server dikkat: cached block state strictly enforced rahega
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

            val cur = refreshCurrentCode(app)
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
                        launch(app, i.code, i.name, i.url, i.notes, forced, i.sha256)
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
            conn.connectTimeout = 3500
            conn.readTimeout = 3500
            conn.useCaches = false
            conn.setRequestProperty("Cache-Control", "no-cache, no-store, must-revalidate")
            conn.setRequestProperty("Pragma", "no-cache")
            conn.setRequestProperty("User-Agent", "SwiftGate-Updater/1.5")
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
        val rawSha = (m["SHA256"] ?: "").trim().lowercase()
        val sha256 = if (rawSha.length == 64 && rawSha.all { it in '0'..'9' || it in 'a'..'f' }) rawSha else ""

        if (code <= 0 && !killOn && broadcast.isBlank()) return null

        return Info(
            code = code,
            name = m["VERSION_NAME"] ?: if (code > 0) code.toString() else "",
            minCode = m["MIN_VERSION"]?.toIntOrNull() ?: if (forceUpdate) code else 0,
            url = safeUrl,
            notes = (m["NOTES"] ?: "").split("|").map { it.trim() }.filter { it.isNotEmpty() },
            forceUpdate = forceUpdate,
            sha256 = sha256,
            killSwitch = killOn,
            killMode = killMode,
            killMessage = killMsg,
            broadcastMessage = broadcast
        )
    }
}
