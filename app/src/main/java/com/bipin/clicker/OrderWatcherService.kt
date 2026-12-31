package com.bipin.clicker

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import androidx.core.app.NotificationCompat

/**
 * Reads the live order screen and tries the accept control as soon as it is actionable.
 */
class OrderWatcherService : AccessibilityService() {

    companion object {
        private const val TAG = "OrderWatcherService"
        private const val CHANNEL_ID = "bipin_clicker_status"
        private const val NOTIFICATION_ID = 501

        @Volatile
        var instance: OrderWatcherService? = null

        private const val FAST_RETRY_MS = 1L
        private const val FAST_RETRY_WINDOW_MS = 1100L
        private const val RISE_WATCH_MS = 2L
        // Lightweight live watchdog (12ms idle / 4ms turbo) — events still wake up in 0ms!
        private const val ACTIVE_WATCH_IDLE_MS = 8L
        private const val ACTIVE_WATCH_TURBO_MS = 3L
        private const val CLICK_COOLDOWN_MS = 0L
        private const val SAME_ORDER_RETRY_COOLDOWN_MS = 0L
        // Keep OS takeScreenshot quota FRESH on home screen so when an order event arrives,
        // burst OCR fires in 0ms WITHOUT hitting Android error 3 rate-limit cooldown!
        private const val OCR_INTERVAL_MS = 120L
        private const val OCR_TURBO_INTERVAL_MS = 0L
        private const val OCR_RATE_LIMIT_IDLE_MS = 80L
        private const val OCR_RATE_LIMIT_TURBO_MS = 10L
        // Positive match stays cached for 3.5s; negative match expires in 220ms so partial
        // animation frames NEVER block a real order from being picked up!
        private const val PREMATCH_POS_TTL_MS = 3500L
        private const val PREMATCH_NEG_TTL_MS = 220L
        // Self-healing watchdog timeouts: long sessions (morning -> evening) me agar Android
        // koi callback drop kar de to bhi OCR, verify ya swipe kabhi permanently hang nahi hoga!
        private const val OCR_STUCK_TIMEOUT_MS = 2500L
        private const val VERIFY_STUCK_TIMEOUT_MS = 3000L
        // Ek order (popup) par fast retry limit
        private const val MAX_TRIES_PER_POPUP = 20
        // Strict single-shot fast swipe (no retry spam): 0ms wait -> 1 clean 20ms swipe
        private const val SWIPE_MS = 20L
        private const val SINGLE_SWIPE_LOCK_MS = 2800L
        private const val PREMATCH_ARM_TTL_MS = 1500L

        private val COUNTDOWN_STRIP_RE = Regex("accept\\s*in\\s*\\d+\\s*s?", RegexOption.IGNORE_CASE)
        private val ACCEPT_TAIL_RE = Regex("\\|\\s*(?:accept|confirm|take\\s+order).*$", RegexOption.IGNORE_CASE)
        private val SKIP_TAIL_RE = Regex("\\|\\s*skip(?:\\s*x)?\\b", RegexOption.IGNORE_CASE)
        private val OCR_COUNTDOWN_RE = Regex("\\bin\\s*\\d{1,2}\\s*s\\b", RegexOption.IGNORE_CASE)
        private val FARE_DIGITS_RE = Regex("₹\\s*([0-9,]+)")

        private const val VERIFY_INTERVAL_MS = 3L
        private const val VERIFY_MAX_ATTEMPTS = 18
        private const val VERIFY_AFTER_DONE_MS = 2L

        private const val UPDATE_POLL_INTERVAL_MS = 10_000L
        private const val HEARTBEAT_INTERVAL_MS = 60_000L

        private val ACCEPT_WORDS = listOf(
            "accept", "confirm", "take order", "accept order", "accept now"
        )
        private val ACCEPT_WORDS_COMPACT = listOf(
            "accept", "confirm", "takeorder", "acceptorder", "acceptnow"
        )
    }

    private data class PreMatchEntry(
        val signature: String,
        val matched: Boolean,
        val settingsVersion: Long,
        val firstSeenUptime: Long,
        var lastSeenUptime: Long,
        var lastSliderCenterY: Float,
        var lastSliderWidth: Int,
        var stableFrames: Int
    )

    private val handler = Handler(Looper.getMainLooper())

    // FAST MANDATORY UPDATE CHECK: har 15 second me GitHub update.txt check
    private val updateCheckRunnable = object : Runnable {
        override fun run() {
            try {
                val app = applicationContext
                if (UpdateManager.isBlocked(app)) {
                    stopServiceOnMandatoryUpdate()
                } else {
                    UpdateManager.checkAndPrompt(app, fromService = true) {
                        if (UpdateManager.isBlocked(app)) {
                            stopServiceOnMandatoryUpdate()
                        }
                    }
                }
            } catch (e: Throwable) {
                Log.e(TAG, "updateCheckRunnable error", e)
            } finally {
                handler.postDelayed(this, UPDATE_POLL_INTERVAL_MS)
            }
        }
    }

    // APPROVAL + FLEET HEARTBEAT + KILL SWITCH: har 1 minute me server + GitHub check
    private val licenseRunnable = object : Runnable {
        override fun run() {
            try {
                val app = applicationContext
                val runningNow = PermissionManager.isEverythingReady(app) &&
                    !AreaPrefs.isPaused(app) &&
                    !UpdateManager.isRemoteKilled(app) &&
                    !UpdateManager.isBlocked(app)
                LicenseManager.sendHeartbeatAsync(
                    ctx = app,
                    isRunning = runningNow,
                    accessibilityOn = true,
                    ordersAccepted = AreaPrefs.getOrdersAcceptedCount(app)
                ) {
                    if (UpdateManager.isRemoteKilled(app)) {
                        stopServiceOnRemoteKill()
                    } else if (UpdateManager.isBlocked(app)) {
                        stopServiceOnMandatoryUpdate()
                    }
                }
                LicenseManager.refreshAsync(app) {
                    if (UpdateManager.isRemoteKilled(app)) {
                        stopServiceOnRemoteKill()
                    }
                }
            } catch (e: Throwable) {
                Log.e(TAG, "licenseRunnable error", e)
            } finally {
                handler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
            }
        }
    }

    private fun stopServiceOnMandatoryUpdate() {
        val app = applicationContext
        AreaPrefs.setPaused(app, true)
        verifyAttemptsLeft = 0
        retryRunning = false
        riseWatchRunning = false
        setStatus("UPDATE REQUIRED")
        runCatching { app.stopService(Intent(app, FloatingBubbleService::class.java)) }
        runCatching { DebugOverlay.hide() }
        runCatching { SwipeIndicator.hide() }
        UpdateManager.showBlockedNow(app)
    }

    private fun stopServiceOnRemoteKill() {
        val app = applicationContext
        AreaPrefs.setPaused(app, true)
        verifyAttemptsLeft = 0
        retryRunning = false
        riseWatchRunning = false
        setStatus("KILLED BY OWNER")
        runCatching { app.stopService(Intent(app, FloatingBubbleService::class.java)) }
        runCatching { DebugOverlay.hide() }
        runCatching { SwipeIndicator.hide() }
        if (UpdateManager.getKillMode(app) == "crash") {
            runCatching { disableSelf() }
            android.os.Process.killProcess(android.os.Process.myPid())
        } else {
            UpdateManager.launchKillScreen(app)
        }
    }
    private var retryUntil = 0L
    private var retryRunning = false
    private var riseWatchUntil = 0L
    private var riseWatchRunning = false
    private var lastActionAt = 0L
    private var lastSignature: String? = null
    private var lastOcrSignature: String? = null
    @Volatile private var turboOcrUntil = 0L
    @Volatile private var lastPreMatch: PreMatchEntry? = null
    @Volatile private var lastOcrPreMatch: PreMatchEntry? = null
    @Volatile private var preMatchArmedUntilUptime = 0L
    @Volatile private var preMatchArmedVersion = -1L
    @Volatile private var lastSwipedSignature: String? = null
    @Volatile private var lastSwipedAtUptime = 0L
    @Volatile private var lastSwipedCoreKey: String? = null

    @Volatile private var verifyAttemptsLeft = 0
    @Volatile private var verifyMissStreak = 0
    private val powerManager: PowerManager? by lazy { getSystemService(PowerManager::class.java) }

    // FIX: scan throttle + gesture overlap guard + debug spam guard
    private var lastScanAt = 0L
    private var pendingScanScheduled = false
    private val pendingScanRunnable = Runnable {
        pendingScanScheduled = false
        scanNow(forceImmediate = true)
    }
    private val ocrLock = Any()
    @Volatile private var ocrBusy = false
    @Volatile private var ocrBusySinceUptime = 0L
    @Volatile private var verifyStartedAtUptime = 0L
    @Volatile private var lastOcrHeartbeat = 0L
    private var ocrNoSupportShown = false
    @Volatile private var slideInFlightUntil = 0L
    @Volatile private var lastSwipeDurationMs = SWIPE_MS
    private val firstShotSwipeMs: Long by lazy {
        val hz = try {
            val wm = getSystemService(android.content.Context.WINDOW_SERVICE) as? android.view.WindowManager
            @Suppress("DEPRECATION")
            val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                display?.refreshRate ?: wm?.defaultDisplay?.refreshRate ?: 60f
            } else {
                wm?.defaultDisplay?.refreshRate ?: 60f
            }
            r
        } catch (_: Exception) { 60f }
        when {
            hz >= 110f -> 18L
            hz >= 80f -> 24L
            else -> 32L
        }
    }
    @Volatile private var lastStatusCached = ""
    private var lastReportMsg = ""
    private var lastReportAt = 0L
    private var verifySwipesDone = 0
    private var ocrAttempts = 0
    private var treeDoneAt = 0L
    private var ocrLastSeenAt = 0L
    private var swipeTry = 0

    @Volatile private var canPerformGesturesCached = true
    @Volatile private var lastCapRefreshUptime = 0L
    @Volatile private var lastEventOcrKickAt = 0L

    private fun refreshCachedCapabilities(force: Boolean = false): Boolean {
        val now = SystemClock.uptimeMillis()
        val capTtl = if (canPerformGesturesCached) 10_000L else 1_000L
        if (!force && now - lastCapRefreshUptime < capTtl) {
            return canPerformGesturesCached
        }
        val canGesture = try {
            ((serviceInfo?.capabilities ?: 0) and AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES) != 0
        } catch (_: Exception) {
            canPerformGesturesCached
        }
        canPerformGesturesCached = canGesture
        lastCapRefreshUptime = now
        return canGesture
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        SwipeZone.service = this
        ocrBusy = false
        ocrBusySinceUptime = 0L
        verifyAttemptsLeft = 0
        verifyMissStreak = 0
        verifyStartedAtUptime = 0L
        slideInFlightUntil = 0L
        lastSignature = null
        lastOcrSignature = null
        lastPreMatch = null
        lastOcrPreMatch = null
        preMatchArmedUntilUptime = 0L
        preMatchArmedVersion = -1L
        lastSwipedSignature = null
        lastSwipedAtUptime = 0L
        lastSwipedCoreKey = null
        retryRunning = false
        riseWatchRunning = false
        SwipeZone.ensureAutoCalibrated(applicationContext)
        refreshCachedCapabilities(force = true)
        UpdateManager.refreshCurrentCode(applicationContext)
        UpdateManager.isBlocked(applicationContext)
        Thread {
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_MORE_FAVORABLE)
                AreaPrefs.prewarm(applicationContext)
                SwipeZone.get(applicationContext)
                PermissionManager.isEverythingReady(applicationContext)
                ScreenOcrScanner.warmUp()
            } catch (_: Exception) {
            }
        }.apply {
            name = "SwiftGate-Warmup"
            isDaemon = true
            start()
        }
        handler.post(updateCheckRunnable)
        handler.post(licenseRunnable)
        showOnNotification()
        setStatus(
            when {
                UpdateManager.isBlocked(applicationContext) -> "UPDATE REQUIRED"
                PermissionManager.isEverythingReady(applicationContext) && !AreaPrefs.isPaused(applicationContext) -> "READY"
                else -> "OFF"
            }
        )
        // Lightweight live watchdog (20ms idle / 6ms turbo) — events wake up in 0ms!
        handler.postDelayed(activeWatchRunnable, ACTIVE_WATCH_IDLE_MS)
        // OCR backup starts calmly so OS screenshot quota stays fresh for instant order burst
        handler.postDelayed(ocrRunnable, OCR_INTERVAL_MS)

        // Sabhi settings ready hon to Floating Bubble khud-ba-khud ON kar do
        try {
            if (PermissionManager.isEverythingReady(applicationContext) &&
                !AreaPrefs.isBubbleManuallyOff(applicationContext) &&
                !PermissionManager.isFloatingBubbleRunning(applicationContext)
            ) {
                androidx.core.content.ContextCompat.startForegroundService(
                    this,
                    Intent(this, FloatingBubbleService::class.java)
                )
            }
        } catch (_: Exception) {
        }

        // FIX (naya): runtime par check karo ki gesture injection ka permission
        // SAHI SE mila hai ya nahi. Agar false hai to service chal to rahi hai
        // par touch kabhi nahi kar payegi.
        try {
            val canGesture = refreshCachedCapabilities(force = true)
            val canRead = serviceInfo?.canRetrieveWindowContent == true
            reportDebug("Service connected.\ncanPerformGestures=$canGesture\ncanRetrieveWindowContent=$canRead")
            if (!canGesture) {
                Toast.makeText(
                    this,
                    "GALTI: Gesture permission nahi mila! Accessibility OFF karke dubara ON karein",
                    Toast.LENGTH_LONG
                ).show()
            }
        } catch (e: Exception) {
            Log.e(TAG, "serviceInfo check failed", e)
        }
    }

    private fun isIgnoredPackage(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return false
        if (pkg == packageName) return true
        val lp = pkg.lowercase()
        return lp == "com.android.systemui" ||
            lp == "com.oplus.screenrecorder" ||
            lp.contains("inputmethod") ||
            lp.contains("keyboard") ||
            lp.contains("gboard") ||
            lp.contains("swiftkey") ||
            lp.contains("honeyboard")
    }

    private fun isOwnAppInForeground(): Boolean {
        val activePkg = try { rootInActiveWindow?.packageName?.toString() } catch (_: Exception) { null }
        return activePkg == packageName
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val evPkg = event.packageName?.toString()
        if (evPkg == packageName || isIgnoredPackage(evPkg)) return
        if (LicenseManager.isOwnUiOpening() && isOwnAppInForeground()) return
        if (AreaPrefs.isPaused(applicationContext)) return
        // Transient OEM/Doze flicker par kabhi bhi permanently setPaused(true) mat karo!
        // Sirf is event ko skip karo; agla event aate hi service khud wapas chalegi.
        if (!PermissionManager.isEverythingReadyFast(applicationContext)) {
            return
        }
        if (UpdateManager.isBlocked(applicationContext)) {
            stopServiceOnMandatoryUpdate()
            return
        }
        if (UpdateManager.isRemoteKilled(applicationContext)) {
            stopServiceOnRemoteKill()
            return
        }
        if (!LicenseManager.isActive(applicationContext)) return

        val evType = event.eventType
        when (evType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                val isCriticalEvent = evType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                    evType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
                if (!isCriticalEvent && (SystemClock.uptimeMillis() - lastScanAt) < 5L) {
                    return
                }
                val acted = scanNow(forceImmediate = true)
                if (acted) {
                    // Live order turant uth gaya! Pending OCR kick hata do taaki study me time waste na ho
                    handler.removeCallbacks(ocrRunnable)
                } else if (evType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                    evType == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
                    evType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                ) {
                    val nowUp = SystemClock.uptimeMillis()
                    turboOcrUntil = maxOf(turboOcrUntil, nowUp + 1200L)
                    if (evType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                        evType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
                    ) {
                        startRiseWatch()
                    }
                    if (ocrBusy && (nowUp - ocrBusySinceUptime > OCR_STUCK_TIMEOUT_MS)) {
                        ocrBusy = false
                        ocrBusySinceUptime = 0L
                    }
                    if (!ocrBusy) {
                        lastEventOcrKickAt = nowUp
                        scheduleNextOcr(0L)
                    }
                }
            }
            AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> {
                // Early wake: kick 2ms rise-watch & turbo scan the instant an order alert/heads-up fires
                val nowUp = SystemClock.uptimeMillis()
                turboOcrUntil = maxOf(turboOcrUntil, nowUp + 1200L)
                startRiseWatch()
                scanNow(forceImmediate = true)
            }
            AccessibilityEvent.TYPE_VIEW_CLICKED -> scanNow(forceImmediate = true)
            else -> Unit
        }
    }

    private fun computeCardSignature(pkg: String?, screenText: String): String {
        val noCountdown = COUNTDOWN_STRIP_RE.replace(screenText, "accept in")
        val noAcceptTail = ACCEPT_TAIL_RE.replace(noCountdown, "")
        val cardCore = SKIP_TAIL_RE.replace(noAcceptTail, "").trim()
        val keyBase = if (cardCore.length >= 8) cardCore else noCountdown
        return "${pkg.orEmpty()}:${keyBase.hashCode()}"
    }

    private fun extractOrderCoreKey(screenText: String): String {
        val digits = FARE_DIGITS_RE.find(screenText)?.groupValues?.getOrNull(1)?.replace(",", "")
        return if (!digits.isNullOrBlank()) "fare:$digits" else ""
    }

    private fun isSingleSwipeLocked(signature: String, coreKey: String, nowUp: Long): Boolean {
        val age = nowUp - lastSwipedAtUptime
        if (lastSwipedAtUptime <= 0L || age >= SINGLE_SWIPE_LOCK_MS) return false
        if (signature == lastSwipedSignature) return true
        if (coreKey.isNotEmpty() && coreKey == lastSwipedCoreKey && age < 1800L) return true
        return false
    }

    private fun lockSingleSwipe(signature: String, coreKey: String, nowUp: Long) {
        lastSwipedSignature = signature
        lastSwipedCoreKey = coreKey.ifEmpty { null }
        lastSwipedAtUptime = nowUp
    }

    private fun looksLikeOrderCardText(screenText: String): Boolean {
        val raw = screenText.lowercase()
        if (screenHasAcceptWord(raw)) return true
        return raw.contains("pickup") ||
            raw.contains("drop") ||
            (raw.contains("km") && (raw.contains("₹") || raw.contains("rs") || raw.contains("india") || raw.contains("sector")))
    }

    private fun inspectRootForOrder(root: AccessibilityNodeInfo, tNow: Long): Boolean {
        try {
            val pk = root.packageName?.toString()
            if (isIgnoredPackage(pk)) return false

            val texts = ArrayList<String>(24)
            val acceptNodes = ArrayList<AccessibilityNodeInfo>(2)
            collectOrderTree(root, texts, acceptNodes)
            val screenText = texts.joinToString(" | ")

            if (screenText.isBlank()) return false

            // Order accept ho chuka ya trip chal rahi hai (Cash to Collect / End Trip / Drop at):
            // yahan kabhi bhi match ya tap/swipe nahi karna
            if (isTripDetailsScreen(screenText)) {
                preMatchArmedUntilUptime = 0L
                lastSwipedSignature = null
                lastSwipedCoreKey = null
                reportDebug("Ongoing trip screen - yaha touch band (order pehle hi uth chuka)")
                return false
            }

            // Bottom/rising pre-read: agar card ka pickup/drop text dikh gaya ho (Accept slider
            // poora aane se pehle bhi), to niche hi padh kar cache kar lo taaki upar aate hi 0ms swipe ho!
            val hasAccept = acceptNodes.isNotEmpty() || screenHasAcceptWord(screenText)
            if (!hasAccept && !looksLikeOrderCardText(screenText)) return false

            val signature = computeCardSignature(pk, screenText)
            val curVer = AreaPrefs.settingsVersion
            val coreKey = extractOrderCoreKey(screenText)
            val armedHit = hasAccept &&
                preMatchArmedVersion == curVer &&
                tNow < preMatchArmedUntilUptime &&
                !isSingleSwipeLocked(signature, coreKey, tNow)

            val cached = lastPreMatch
            val cacheTtl = if (cached?.matched == true) PREMATCH_POS_TTL_MS else PREMATCH_NEG_TTL_MS
            val matched: Boolean
            if (armedHit) {
                // Popup chhote/rising stage me hi match ho chuka tha -> 0ms seedha swipe!
                matched = true
            } else if (cached != null && cached.settingsVersion == curVer && cached.signature == signature && (tNow - cached.lastSeenUptime) < cacheTtl) {
                matched = cached.matched
                cached.lastSeenUptime = tNow
            } else {
                matched = AreaPrefs.matchesScreenText(applicationContext, screenText)
                lastPreMatch = PreMatchEntry(
                    signature = signature,
                    matched = matched,
                    settingsVersion = curVer,
                    firstSeenUptime = tNow,
                    lastSeenUptime = tNow,
                    lastSliderCenterY = -1f,
                    lastSliderWidth = 0,
                    stableFrames = 0
                )
                if (matched && !hasAccept) {
                    // Card chhota/rising stage me hi match ho gaya! Arm 0ms trigger + turbo OCR + 2ms watch
                    preMatchArmedUntilUptime = tNow + PREMATCH_ARM_TTL_MS
                    preMatchArmedVersion = curVer
                    turboOcrUntil = maxOf(turboOcrUntil, tNow + 1200L)
                    startRiseWatch()
                    scheduleNextOcr(0L)
                    setStatus("ORDER PRE-MATCHED")
                }
            }

            if (!matched) {
                if (hasAccept) {
                    reportDebug(
                        "Scan (${root.packageName}):\n\"${screenText.take(150)}\"\n-> NOT match"
                    )
                }
                return false
            }

            if (!hasAccept) return false

            // STRICT SINGLE SWIPE LOCK: ek hi order popup par kabhi dubara retry swipe mat maaro
            // (warna Porter slider reset ho kar 3-4 second lag jaate hain!)
            if (isSingleSwipeLocked(signature, coreKey, tNow)) {
                return true
            }

            swipeTry = 0
            val accepted = if (acceptNodes.isNotEmpty()) {
                acceptFromNodes(acceptNodes)
            } else {
                findAndAccept(root)
            }
            if (accepted) {
                val now = System.currentTimeMillis()
                lockSingleSwipe(signature, coreKey, tNow)
                preMatchArmedUntilUptime = 0L
                treeDoneAt = now
                lastSignature = signature
                lastActionAt = now
                riseWatchRunning = false
                turboOcrUntil = 0L
                verifyAttemptsLeft = 0
                handler.removeCallbacks(verifyRunnable)
                handler.removeCallbacks(ocrRunnable)
                setStatus("ORDER SWIPED (20ms)")
                reportDebug("SINGLE 20ms SWIPE fired (0ms wait, retry OFF)")
                return true
            } else {
                reportDebug("Accept control nahi mila - fast watch chalu")
                startFastRetry()
            }
            return false
        } catch (e: Exception) {
            Log.e(TAG, "scan error", e)
            return false
        } finally {
            try { root.recycle() } catch (_: Exception) {}
        }
    }

    private fun scanNow(forceImmediate: Boolean = false): Boolean {
        if (AreaPrefs.isPaused(applicationContext)) return false
        if (UpdateManager.isBlocked(applicationContext)) {
            stopServiceOnMandatoryUpdate()
            return false
        }
        if (UpdateManager.isRemoteKilled(applicationContext)) {
            stopServiceOnRemoteKill()
            return false
        }
        if (!LicenseManager.isActive(applicationContext)) return false
        if (!PermissionManager.isEverythingReadyFast(applicationContext)) return false

        val tNow = SystemClock.uptimeMillis()
        if (pendingScanScheduled) {
            pendingScanScheduled = false
            handler.removeCallbacks(pendingScanRunnable)
        }
        lastScanAt = tNow

        // Check top-most overlay/dialog windows FIRST when multiple windows exist
        // (Porter order popup opens in an overlay layer ABOVE the home screen — scanning the
        // home screen first wastes precious ms!).
        val activeRoot = try { rootInActiveWindow } catch (_: Exception) { null }
        val activePkg = try { activeRoot?.packageName?.toString() } catch (_: Exception) { null }
        if (LicenseManager.isOwnUiOpening() && activePkg == packageName) {
            try { activeRoot?.recycle() } catch (_: Exception) {}
            return false
        }
        val activeWindowId = try { activeRoot?.windowId ?: -1 } catch (_: Exception) { -1 }

        val topOverlayRoots = currentExtraRoots(skipWindowId = activeWindowId)
        for (i in topOverlayRoots.indices) {
            if (inspectRootForOrder(topOverlayRoots[i], tNow)) {
                for (j in (i + 1) until topOverlayRoots.size) {
                    try { topOverlayRoots[j].recycle() } catch (_: Exception) {}
                }
                try { activeRoot?.recycle() } catch (_: Exception) {}
                return true
            }
        }

        if (activeRoot != null) {
            if (inspectRootForOrder(activeRoot, tNow)) {
                return true
            }
        }
        return false
    }

    // Continuous lightweight Accessibility-tree watchdog (zero screenshot overhead)
    // taaki agar target app events suppress bhi kare, to bhi 8-16ms ke andar order turant pakda jaye.
    private val activeWatchRunnable = object : Runnable {
        override fun run() {
            var nextDelay = ACTIVE_WATCH_IDLE_MS
            try {
                val app = applicationContext
                val nowUp = SystemClock.uptimeMillis()
                // Self-heal any stuck transient guards after long sessions
                if (verifyAttemptsLeft > 0 && verifyStartedAtUptime > 0L && (nowUp - verifyStartedAtUptime > VERIFY_STUCK_TIMEOUT_MS)) {
                    verifyAttemptsLeft = 0
                    verifyMissStreak = 0
                    verifyStartedAtUptime = 0L
                    lastSignature = null
                }
                if (slideInFlightUntil > 0L && (nowUp >= slideInFlightUntil || slideInFlightUntil - nowUp > 250L)) {
                    slideInFlightUntil = 0L
                }
                if (ocrBusy && ocrBusySinceUptime > 0L && (nowUp - ocrBusySinceUptime > OCR_STUCK_TIMEOUT_MS)) {
                    ocrBusy = false
                    ocrBusySinceUptime = 0L
                    scheduleNextOcr(0L)
                }
                val pm = powerManager
                if (pm != null && !pm.isInteractive) {
                    nextDelay = 500L
                    return
                }
                if (AreaPrefs.isPaused(app) ||
                    !LicenseManager.isActive(app) ||
                    UpdateManager.isBlocked(app) ||
                    UpdateManager.isRemoteKilled(app) ||
                    LicenseManager.isOwnUiOpening()
                ) {
                    nextDelay = 250L
                    return
                }
                if (verifyAttemptsLeft <= 0 && nowUp >= slideInFlightUntil) {
                    scanNow(forceImmediate = true)
                }
                nextDelay = if (nowUp < turboOcrUntil) ACTIVE_WATCH_TURBO_MS else ACTIVE_WATCH_IDLE_MS
            } catch (e: Throwable) {
                Log.e(TAG, "activeWatchRunnable error", e)
                nextDelay = 50L
            } finally {
                handler.postDelayed(this, nextDelay)
            }
        }
    }

    private val riseWatchRunnable = object : Runnable {
        override fun run() {
            try {
                if (AreaPrefs.isPaused(applicationContext) || !LicenseManager.isActive(applicationContext)) {
                    riseWatchRunning = false
                    return
                }
                if (SystemClock.uptimeMillis() > riseWatchUntil) {
                    riseWatchRunning = false
                    return
                }
                scanNow(forceImmediate = true)
            } catch (e: Throwable) {
                Log.e(TAG, "riseWatchRunnable error", e)
            } finally {
                if (riseWatchRunning && SystemClock.uptimeMillis() <= riseWatchUntil) {
                    handler.postDelayed(this, RISE_WATCH_MS)
                } else {
                    riseWatchRunning = false
                }
            }
        }
    }

    private fun startRiseWatch() {
        riseWatchUntil = maxOf(riseWatchUntil, SystemClock.uptimeMillis() + 500L)
        if (riseWatchRunning) return
        riseWatchRunning = true
        handler.removeCallbacks(riseWatchRunnable)
        handler.postDelayed(riseWatchRunnable, RISE_WATCH_MS)
    }

    // ------------------------------------------------------------------
    // Swipe ke baad verify + auto-retry (event par depend nahi karta)
    // ------------------------------------------------------------------
    private val verifyRunnable: Runnable = object : Runnable {
        override fun run() {
            if (AreaPrefs.isPaused(applicationContext)) {
                verifyAttemptsLeft = 0
                setStatus("OFF")
                return
            }
            val nowUp = SystemClock.uptimeMillis()
            if (nowUp < slideInFlightUntil) {
                handler.postDelayed(this, (slideInFlightUntil - nowUp).coerceIn(1L, 4L))
                return
            }
            if (verifyAttemptsLeft-- <= 0) {
                lastSignature = null
                // Don't go blind! Re-kick fast rise watch so if popup is still on screen it retries instantly.
                turboOcrUntil = maxOf(turboOcrUntil, SystemClock.uptimeMillis() + 800L)
                startRiseWatch()
                setStatus("READY")
                reportDebug("Verify retries done - fast watch dubara chalu")
                return
            }

            val roots = currentRoots()
            var stillAcceptVisible = false
            var matchRoot: AccessibilityNodeInfo? = null
            var matchAcceptNodes: List<AccessibilityNodeInfo> = emptyList()

            for (root in roots) {
                try {
                    if (root.packageName == packageName) continue
                    val texts = ArrayList<String>(24)
                    val acceptNodes = ArrayList<AccessibilityNodeInfo>(2)
                    collectOrderTree(root, texts, acceptNodes)
                    val screenText = texts.joinToString(" | ")
                    if (screenText.isBlank()) continue

                    // Trip Details / Order Confirmed screen = order accept ho gaya, turant ruko
                    if (isTripDetailsScreen(screenText)) {
                        verifyAttemptsLeft = 0
                        verifyMissStreak = 0
                        verifyStartedAtUptime = 0L
                        lastSignature = null
                        setStatus("ACTION RESULT UNKNOWN")
                        try { root.recycle() } catch (_: Exception) {}
                        return
                    }
                    if (acceptNodes.isEmpty() && !screenHasAcceptWord(screenText)) continue

                    if (!AreaPrefs.matchesScreenText(applicationContext, screenText)) continue

                    stillAcceptVisible = true
                    matchRoot = root
                    matchAcceptNodes = acceptNodes
                    break
                } catch (e: Exception) {
                    Log.e(TAG, "verify error", e)
                } finally {
                    if (matchRoot !== root) {
                        try { root.recycle() } catch (_: Exception) {}
                    }
                }
            }

            if (!stillAcceptVisible) {
                verifyMissStreak++
                if (verifyMissStreak < 2) {
                    // Ek flaky/animation frame par retry mat todo — 4ms me ek baar aur confirm karo!
                    handler.postDelayed(this, VERIFY_INTERVAL_MS)
                    return
                }
                verifyAttemptsLeft = 0
                verifyMissStreak = 0
                verifyStartedAtUptime = 0L
                lastSignature = null
                setStatus("ACTION RESULT UNKNOWN")
                reportDebug(
                    "Accept control screen se gayab ho gaya. " +
                        "Gesture complete hua, lekin Accessibility se acceptance confirm nahi ki ja sakti."
                )
                matchRoot?.let { try { it.recycle() } catch (_: Exception) {} }
                return
            }

            verifyMissStreak = 0
            var nextDelay = VERIFY_INTERVAL_MS
            matchRoot?.let { r ->
                try {
                    verifySwipesDone++
                    val done = (matchAcceptNodes.isNotEmpty() && acceptFromNodes(matchAcceptNodes)) ||
                        findAndAccept(r) ||
                        (verifySwipesDone % 5 == 0 && clickNodeOrParent(r))
                    lastActionAt = System.currentTimeMillis()
                    if (done) {
                        nextDelay = lastSwipeDurationMs + 1L
                    }
                    reportDebug("Verify retry #$verifySwipesDone -> action=$done (${lastSwipeDurationMs}ms)")
                } catch (e: Exception) {
                    Log.e(TAG, "verify retry error", e)
                } finally {
                    try { r.recycle() } catch (_: Exception) {}
                }
            }

            handler.postDelayed(this, nextDelay)
        }
    }

    private fun startVerifyRetry(initialDelayMs: Long = VERIFY_INTERVAL_MS) {
        verifyAttemptsLeft = VERIFY_MAX_ATTEMPTS
        verifySwipesDone = 0
        verifyMissStreak = 0
        verifyStartedAtUptime = SystemClock.uptimeMillis()
        handler.removeCallbacks(verifyRunnable)
        handler.postDelayed(verifyRunnable, initialDelayMs.coerceAtLeast(1L))
    }

    /**
     * Order ACCEPT HONE KE BAAD wali screens:
     * 1) Trip Details sheet (Cash to Collect, Trip Fare, View Details, Call Customer, Porter support, Flat no.)
     * 2) Active navigation / drop screen (End Trip >>>, Start Trip >>>, Customer's Flat no./Shop name, Drop at)
     * In screens par koi bhi tap/swipe kabhi NAHI chalna chahiye.
     */
    private fun isTripDetailsScreen(screenText: String): Boolean {
        val raw = screenText.lowercase()
        val strongMarkers = listOf(
            "cash to collect",
            "trip fare",
            "porter support",
            "call customer",
            "avoid calling the customer",
            "this fare may change",
            "flat no./floor no./shop no.",
            "flat no./shop name",
            "customer's flat no",
            "end trip",
            "start trip",
            "complete trip",
            "arrived at pickup",
            "arrived at drop",
            "reached pickup",
            "reached drop",
            "collect cash",
            "order confirmed"
        )
        if (strongMarkers.any { raw.contains(it) }) return true
        val softMarkers = listOf("view details", "drop at", "pickup from", "trip started")
        return softMarkers.count { raw.contains(it) } >= 2
    }

    private fun compactAlphaNum(s: String): String {
        val sb = StringBuilder(s.length)
        for (i in 0 until s.length) {
            val c = s[i]
            if (c in 'a'..'z' || c in '0'..'9') {
                sb.append(c)
            } else if (c in 'A'..'Z') {
                sb.append((c.code + 32).toChar())
            }
        }
        return sb.toString()
    }

    private fun isNonOrderAcceptText(rawLower: String): Boolean {
        return rawLower.contains("accept and earn") ||
            rawLower.contains("accept & earn") ||
            rawLower.contains("auto accept") ||
            rawLower.contains("auto-accept") ||
            rawLower.contains("accepted") ||
            rawLower.contains("missed") ||
            rawLower.contains("skip") ||
            rawLower.contains("go offline") ||
            rawLower.contains("go online") ||
            rawLower.contains("cancel") ||
            rawLower.contains("decline") ||
            rawLower.contains("reject") ||
            rawLower.contains("confirm location") ||
            rawLower.contains("confirm pickup") ||
            rawLower.contains("confirm drop") ||
            rawLower.contains("terms") ||
            rawLower.contains("privacy")
    }

    private fun screenHasAcceptWord(screenText: String): Boolean {
        val raw = screenText.lowercase()
        // If the target app has already moved to a missed/accepted state,
        // do not treat the old card text as an active Accept control.
        if (raw.contains("missed this order") ||
            raw.contains("order missed") ||
            raw.contains("already accepted") ||
            raw.contains("order accepted")) {
            return false
        }

        val cleaned = raw
            .replace("accept and earn", " ")
            .replace("accept & earn", " ")
            .replace("auto-accept", " ")
            .replace("auto accept", " ")

        for (word in ACCEPT_WORDS) {
            if (cleaned.contains(word)) return true
        }
        val compact = compactAlphaNum(cleaned)
        for (cw in ACCEPT_WORDS_COMPACT) {
            if (compact.contains(cw)) return true
        }
        return false
    }

    private fun currentExtraRoots(skipWindowId: Int): List<AccessibilityNodeInfo> {
        val roots = ArrayList<AccessibilityNodeInfo>(4)
        try {
            windows?.sortedByDescending { it.layer }?.forEach { window ->
                val wType = window.type
                if (wType == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                    wType == AccessibilityWindowInfo.TYPE_SYSTEM ||
                    wType == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) return@forEach
                if (skipWindowId != -1 && window.id == skipWindowId) return@forEach
                window.root?.let { root ->
                    if (isIgnoredPackage(root.packageName?.toString())) {
                        try { root.recycle() } catch (_: Exception) {}
                    } else {
                        roots.add(root)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return roots
    }

    private fun currentRoots(): List<AccessibilityNodeInfo> {
        val roots = LinkedHashSet<AccessibilityNodeInfo>()
        // Top-most overlay/dialog windows ko hamesha pehle layer descending se scan karo
        try {
            windows?.sortedByDescending { it.layer }?.forEach { window ->
                val wType = window.type
                if (wType == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                    wType == AccessibilityWindowInfo.TYPE_SYSTEM ||
                    wType == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) return@forEach
                window.root?.let { root ->
                    if (!isIgnoredPackage(root.packageName?.toString())) roots.add(root)
                }
            }
        } catch (_: Exception) {
        }
        rootInActiveWindow?.let {
            if (!isIgnoredPackage(it.packageName?.toString())) roots.add(it)
        }
        return roots.toList()
    }

    private fun startFastRetry() {
        retryUntil = maxOf(
            retryUntil,
            System.currentTimeMillis() + FAST_RETRY_WINDOW_MS
        )

        if (retryRunning) return
        retryRunning = true

        handler.post(object : Runnable {
            override fun run() {
                if (AreaPrefs.isPaused(applicationContext)) {
                    retryRunning = false
                    setStatus("OFF")
                    return
                }

                if (System.currentTimeMillis() > retryUntil) {
                    retryRunning = false
                    setStatus("READY")
                    return
                }

                scanNow(forceImmediate = true)
                handler.postDelayed(this, FAST_RETRY_MS)
            }
        })
    }

    private fun acceptFromNodes(acceptNodes: List<AccessibilityNodeInfo>): Boolean {
        for (node in acceptNodes) {
            if (tryAcceptNode(node)) return true
        }
        return false
    }

    private fun tryAcceptNode(node: AccessibilityNodeInfo): Boolean {
        if (SystemClock.uptimeMillis() < slideInFlightUntil) return false

        val manualLocked = SwipeZone.isManualLocked(applicationContext)
        val zone = SwipeZone.get(applicationContext)
        // Instant Cached-Zone Fast Path: manual lock OR first shot with a valid cached/learned zone
        // skips recursive findSliderLikeAncestor + findThumbChild Binder IPCs (saves ~5-20ms)!
        if (zone != null && (manualLocked || swipeTry == 0)) {
            val nodeRect = Rect()
            try { node.getBoundsInScreen(nodeRect) } catch (_: Exception) {}
            val screenH = resources.displayMetrics.heightPixels.toFloat().coerceAtLeast(1f)
            val sameBand = if (nodeRect.isEmpty) {
                true
            } else if (manualLocked) {
                kotlin.math.abs(zone.y - nodeRect.exactCenterY()) <= screenH * 0.10f
            } else {
                // Tight check: cached zone must lie strictly on/inside the actual Accept bar
                // so it never misses a variable-height card or touches "Skip X" below it.
                val pad = 32f
                zone.y in (nodeRect.top - pad)..(nodeRect.bottom + pad) &&
                    kotlin.math.abs(zone.y - nodeRect.exactCenterY()) <= screenH * 0.08f
            }
            if (sameBand && slideGesture(zone.startX, zone.y, zone.endX, if (manualLocked) "MANUAL_ZONE" else "FAST_ZONE")) {
                return true
            }
        }

        val swiped = swipeAcceptControl(node)
        if (swiped) return true

        if (geometricSlideFromNode(node)) return true
        if (zone != null) {
            val nodeRect = Rect()
            try { node.getBoundsInScreen(nodeRect) } catch (_: Exception) {}
            // Dual-Porter safety: Zone fallback sirf tab jab matched Accept node ke paas hi ho
            val sameBand = nodeRect.isEmpty ||
                kotlin.math.abs(zone.y - nodeRect.exactCenterY()) <= resources.displayMetrics.heightPixels * 0.18f
            if (sameBand && slideGesture(0f, 0f, 0f, "ZONE")) return true
        }

        if (SystemClock.uptimeMillis() < slideInFlightUntil) return false
        val clicked = clickNodeOrParent(node, tapFallback = true)
        reportDebug("SWIPE dispatch nahi hua; CLICK fallback=$clicked")
        return clicked
    }

    private fun isAcceptControlNode(node: AccessibilityNodeInfo): Boolean {
        val raw = nodeText(node).lowercase().trim()
        if (raw.isEmpty() || raw.contains("pickup") || raw.contains("drop") || isNonOrderAcceptText(raw)) return false
        for (word in ACCEPT_WORDS) {
            if (raw.contains(word)) return true
        }
        val compact = compactAlphaNum(raw)
        for (cw in ACCEPT_WORDS_COMPACT) {
            if (compact.contains(cw)) return true
        }
        return false
    }

    private fun findAndAccept(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false

        if (isAcceptControlNode(node)) {
            if (tryAcceptNode(node)) return true
        }

        for (i in 0 until node.childCount) {
            val child = try { node.getChild(i) } catch (_: Exception) { null } ?: continue
            val hit = findAndAccept(child)
            try { child.recycle() } catch (_: Exception) {}
            if (hit) return true
        }

        return false
    }

    private fun nodeText(node: AccessibilityNodeInfo): String {
        return buildString {
            node.text?.toString()?.let { append(it).append(' ') }
            node.contentDescription?.toString()?.let { append(it).append(' ') }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                node.hintText?.toString()?.let { append(it).append(' ') }
            }
            node.viewIdResourceName?.let { append(it).append(' ') }
        }.trim()
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo, tapFallback: Boolean = false): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0

        while (current != null && depth < 8) {
            if (current.isEnabled && current.isClickable) {
                try {
                    if (current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        Log.d(TAG, "ACTION_CLICK succeeded")
                        return true
                    }
                } catch (_: Exception) {
                }
            }

            current = try { current.parent } catch (_: Exception) { null }
            depth++
        }

        // FIX: ACTION_CLICK kaam nahi karta (React Native / custom view). Node ke beech me
        // real screen tap bhejo.
        return if (tapFallback) tapNodeCenter(node) else false
    }

    // ------------------------------------------------------------------
    // OCR: screenshot -> text -> "Accept" dhoondo -> slide / tap
    // ------------------------------------------------------------------
    private val ocrRunnable = object : Runnable {
        override fun run() {
            try {
                runOcrOnce()
            } catch (e: Throwable) {
                Log.e(TAG, "ocrRunnable error", e)
                ocrBusy = false
                ocrBusySinceUptime = 0L
                scheduleNextOcr(OCR_INTERVAL_MS)
            }
        }
    }

    @Volatile private var ocrPendingImmediate = false

    private fun scheduleNextOcr(delayMs: Long = OCR_INTERVAL_MS) {
        handler.removeCallbacks(ocrRunnable)
        if (delayMs <= 0L) {
            if (ocrBusy) {
                ocrPendingImmediate = true
                return
            }
            handler.postAtFrontOfQueue(ocrRunnable)
        } else {
            handler.postDelayed(ocrRunnable, delayMs)
        }
    }

    private fun nextOcrDelayMs(): Long {
        return if (SystemClock.uptimeMillis() < turboOcrUntil) OCR_TURBO_INTERVAL_MS else OCR_INTERVAL_MS
    }

    private data class OcrSwipeAction(
        val matchedSig: String,
        val coreKey: String,
        val startX: Float,
        val y: Float,
        val endX: Float,
        val label: String
    )

    private fun runOcrOnce() {
        if (LicenseManager.isOwnUiOpening() || isOwnAppInForeground()) {
            scheduleNextOcr(350L)
            return
        }
        if (AreaPrefs.isPaused(applicationContext)) {
            scheduleNextOcr(400L)
            return
        }
        if (UpdateManager.isBlocked(applicationContext)) {
            stopServiceOnMandatoryUpdate()
            return
        }
        if (UpdateManager.isRemoteKilled(applicationContext)) {
            stopServiceOnRemoteKill()
            return
        }
        if (!LicenseManager.isActive(applicationContext) ||
            !PermissionManager.isEverythingReadyFast(applicationContext)
        ) {
            scheduleNextOcr(400L)
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            if (!ocrNoSupportShown) {
                ocrNoSupportShown = true
                reportDebug("OCR ke liye Android 11+ chahiye (is phone par band)")
            }
            return
        }
        val nowUp = SystemClock.uptimeMillis()
        if (verifyAttemptsLeft > 0 || nowUp < slideInFlightUntil) {
            val waitMs = if (nowUp < slideInFlightUntil) (slideInFlightUntil - nowUp).coerceAtLeast(1L) else 1L
            scheduleNextOcr(waitMs)
            return
        }
        val pm = powerManager
        if (pm != null && !pm.isInteractive) {
            scheduleNextOcr(500L)
            return
        }

        synchronized(ocrLock) {
            if (ocrBusy) {
                if (ocrBusySinceUptime > 0L && (nowUp - ocrBusySinceUptime > OCR_STUCK_TIMEOUT_MS)) {
                    // Android takeScreenshot callback kabhi dropped reh gaya ho -> auto-recover!
                    ocrBusy = false
                    ocrBusySinceUptime = 0L
                } else {
                    ocrPendingImmediate = true
                    scheduleNextOcr(120L)
                    return
                }
            }
            ocrBusy = true
            ocrBusySinceUptime = nowUp
            ocrPendingImmediate = false
        }
        val ignoreAboveY = DebugOverlay.occupiedBottomPx()
        ScreenOcrScanner.capture(this) { res, err ->
            if (res == null) {
                handler.post {
                    ocrBusy = false
                    ocrBusySinceUptime = 0L
                    val isRateLimited = err?.contains("error 3") == true
                    if (err != null && !isRateLimited) reportDebug("OCR: $err")
                    val turboActive = SystemClock.uptimeMillis() < turboOcrUntil
                    val delay = when {
                        isRateLimited && turboActive -> OCR_RATE_LIMIT_TURBO_MS
                        isRateLimited -> OCR_RATE_LIMIT_IDLE_MS
                        ocrPendingImmediate -> 0L
                        else -> nextOcrDelayMs()
                    }
                    ocrPendingImmediate = false
                    scheduleNextOcr(delay)
                }
            } else {
                // Live Accessibility swipe pehle hi fire ho chuka ho to OCR study turant skip (0ms waste!)
                if (verifyAttemptsLeft > 0 || SystemClock.uptimeMillis() < slideInFlightUntil) {
                    try { res.bitmap.recycle() } catch (_: Exception) {}
                    handler.post {
                        ocrBusy = false
                        ocrBusySinceUptime = 0L
                        ocrPendingImmediate = false
                        scheduleNextOcr(1L)
                    }
                    return@capture
                }
                // Background executor thread par hi card match + pixel slider scan complete karo
                // taaki main thread ke front par 0ms wait me dispatchGesture bheja ja sake!
                var action: OcrSwipeAction? = null
                var preMatchedEarly = false
                try {
                    val prep = prepareOcrAction(res, ignoreAboveY)
                    action = prep.first
                    preMatchedEarly = prep.second
                } catch (e: Exception) {
                    Log.e(TAG, "ocr prepare error", e)
                } finally {
                    try { res.bitmap.recycle() } catch (_: Exception) {}
                }

                val commit = Runnable {
                    ocrBusy = false
                    ocrBusySinceUptime = 0L
                    val kickNow = ocrPendingImmediate
                    ocrPendingImmediate = false
                    if (preMatchedEarly) {
                        startRiseWatch()
                        setStatus("ORDER PRE-MATCHED")
                    }
                    if (action != null) {
                        executePreparedOcrAction(action)
                    }
                    scheduleNextOcr(if (kickNow) 0L else nextOcrDelayMs())
                }
                if (action != null) {
                    handler.postAtFrontOfQueue(commit)
                } else {
                    handler.post(commit)
                }
            }
        }
    }

    private fun prepareOcrAction(
        res: ScreenOcrScanner.Result,
        ignoreAboveY: Int
    ): Pair<OcrSwipeAction?, Boolean> {
        if (res.lines.isEmpty()) return null to false
        val lines = res.lines.filter { it.box.top >= ignoreAboveY }
        if (lines.isEmpty()) return null to false

        val hb = SystemClock.uptimeMillis()
        if (hb - lastOcrHeartbeat > 3000L) {
            lastOcrHeartbeat = hb
            reportDebug("OCR chal raha hai: ${lines.size} lines padhi")
        }

        val sortedLines = lines.sortedBy { it.box.top }
        val acceptCandidates = sortedLines.filter { isOcrAcceptCandidate(it.text) }
        if (acceptCandidates.isEmpty()) {
            val earlyText = sortedLines.joinToString(" | ") { it.text }
            if (earlyText.isNotBlank() &&
                !isTripDetailsScreen(earlyText) &&
                looksLikeOrderCardText(earlyText) &&
                AreaPrefs.matchesScreenText(applicationContext, earlyText)
            ) {
                val earlySig = computeCardSignature("ocr", earlyText)
                lastOcrPreMatch = PreMatchEntry(earlySig, true, AreaPrefs.settingsVersion, hb, hb, -1f, res.bitmap.width, 0)
                preMatchArmedUntilUptime = hb + PREMATCH_ARM_TTL_MS
                preMatchArmedVersion = AreaPrefs.settingsVersion
                turboOcrUntil = hb + 1200L
                return null to true
            }
            return null to false
        }

        var matchedCard: Triple<ScreenOcrScanner.Line, String, String>? = null
        for (candidate in acceptCandidates) {
            val cardLines = extractPopupCardLines(sortedLines, candidate, res.bitmap.height)
            val cardText = cardLines.joinToString(" | ") { it.text }
            if (cardText.isBlank()) continue
            if (isTripDetailsScreen(cardText)) {
                continue
            }
            val ocrVer = AreaPrefs.settingsVersion
            val ocrSig = computeCardSignature("ocr", cardText)
            val cached = lastOcrPreMatch
            val ocrTtl = if (cached?.matched == true) PREMATCH_POS_TTL_MS else PREMATCH_NEG_TTL_MS
            val isMatch = if (preMatchArmedVersion == ocrVer && hb < preMatchArmedUntilUptime) {
                true
            } else if (cached != null && cached.settingsVersion == ocrVer && cached.signature == ocrSig && (hb - cached.lastSeenUptime) < ocrTtl) {
                cached.lastSeenUptime = hb
                cached.matched
            } else {
                val m = AreaPrefs.matchesScreenText(applicationContext, cardText)
                lastOcrPreMatch = PreMatchEntry(ocrSig, m, ocrVer, hb, hb, candidate.box.exactCenterY(), res.bitmap.width, 0)
                m
            }
            if (isMatch) {
                matchedCard = Triple(candidate, cardText, ocrSig)
                break
            }
        }
        val (acceptLine, matchedText, matchedSig) = matchedCard ?: return null to false
        val coreKey = extractOrderCoreKey(matchedText)

        if (verifyAttemptsLeft > 0) return null to false
        val bmpW = res.bitmap.width.toFloat()
        val slider = ScreenOcrScanner.estimateSlider(res.bitmap, acceptLine.box)

        return if (slider != null && slider.width() >= bmpW * 0.35f) {
            val h = slider.height().toFloat()
            val thumbX = ScreenOcrScanner.findThumbCenterX(res.bitmap, slider)?.toFloat()
                ?: (slider.left + h * 0.50f).coerceIn(slider.left + h * 0.35f, slider.left + slider.width() * 0.16f)
            val endX = slider.right - h * 0.16f
            val centerY = slider.exactCenterY()
            SwipeZone.learnFromDetectedSlider(applicationContext, thumbX, endX, centerY)
            OcrSwipeAction(
                matchedSig = matchedSig,
                coreKey = coreKey,
                startX = thumbX,
                y = centerY,
                endX = endX,
                label = "SLIDER pixel se"
            ) to false
        } else {
            val zone = SwipeZone.get(applicationContext)
            val useManual = SwipeZone.isManualLocked(applicationContext) &&
                zone != null &&
                kotlin.math.abs(zone.y - acceptLine.box.exactCenterY()) <= res.bitmap.height * 0.24f
            val sx = if (useManual && zone != null) zone.startX else (zone?.startX?.coerceIn(bmpW * 0.12f, bmpW * 0.18f) ?: (bmpW * 0.155f))
            val ex = if (useManual && zone != null) zone.endX else (zone?.endX?.coerceIn(bmpW * 0.85f, bmpW * 0.96f) ?: (bmpW * 0.92f))
            val sy = if (useManual && zone != null) zone.y else acceptLine.box.exactCenterY()
            OcrSwipeAction(
                matchedSig = matchedSig,
                coreKey = coreKey,
                startX = sx,
                y = sy,
                endX = ex,
                label = if (useManual) "MANUAL-ZONE se" else "TEXT-y se"
            ) to false
        }
    }

    private fun executePreparedOcrAction(action: OcrSwipeAction) {
        val nowUp = SystemClock.uptimeMillis()
        if (nowUp < slideInFlightUntil) return
        if (isSingleSwipeLocked(action.matchedSig, action.coreKey, nowUp)) return

        swipeTry = 0
        val ok = slideGesture(
            action.startX,
            action.y,
            action.endX,
            "${action.label} (single 20ms)"
        )
        if (ok) {
            lockSingleSwipe(action.matchedSig, action.coreKey, nowUp)
            preMatchArmedUntilUptime = 0L
            lastOcrSignature = action.matchedSig
            ocrLastSeenAt = System.currentTimeMillis()
            lastActionAt = ocrLastSeenAt
            riseWatchRunning = false
            turboOcrUntil = 0L
            verifyAttemptsLeft = 0
            handler.removeCallbacks(verifyRunnable)
            setStatus("ORDER SWIPED (20ms)")
        }
    }

    private fun isOcrAcceptCandidate(rawLine: String): Boolean {
        val t = rawLine.lowercase().trim()
        if (t.isEmpty() || t.length > 36) return false
        if (isNonOrderAcceptText(t) || t.contains("please") ||
            t.contains("as early") || t.contains("end trip") || t.contains("start trip")
        ) {
            return false
        }
        if (t.contains("accept") || t.contains("accepl") || t.contains("acccpt") ||
            t.contains("take order") || t == "confirm"
        ) {
            return true
        }
        return OCR_COUNTDOWN_RE.containsMatchIn(t)
    }

    /**
     * Ek acceptLine ke theek upar maujood popup card ki lines nikalta hai.
     * Badi khali jagah (split-screen divider / map) ya ongoing trip line aate hi ruk jata hai,
     * isliye neeche ya upar chal rahe doosre Porter app ka address mix nahi hota.
     */
    private fun extractPopupCardLines(
        sortedLines: List<ScreenOcrScanner.Line>,
        acceptLine: ScreenOcrScanner.Line,
        screenH: Int
    ): List<ScreenOcrScanner.Line> {
        val maxLookbackY = (acceptLine.box.top - screenH * 0.62f).toInt()
        val maxBottomY = acceptLine.box.bottom + (screenH * 0.02f).toInt()
        val maxGapPx = (screenH * 0.22f).toInt()

        val idx = sortedLines.indexOf(acceptLine)
        if (idx < 0) return listOf(acceptLine)

        val picked = ArrayList<ScreenOcrScanner.Line>()
        picked.add(acceptLine)

        // Include any line on roughly the same band as acceptLine up to maxBottomY
        for (j in (idx + 1) until sortedLines.size) {
            val l = sortedLines[j]
            if (l.box.top <= maxBottomY) picked.add(l) else break
        }

        // Walk upward from acceptLine within the same card
        var anchorTop = acceptLine.box.top
        for (j in (idx - 1) downTo 0) {
            val l = sortedLines[j]
            if (l.box.top < maxLookbackY) break
            if (anchorTop - l.box.bottom > maxGapPx) break
            if (isTripDetailsScreen(l.text)) break
            val lt = l.text.lowercase().trim()
            // "Skip" aksar card ke top-right par Pickup ke paas hota hai -> sirf Skip hatao, loop mat todo!
            if (lt == "skip" || lt.startsWith("skip ")) continue
            picked.add(0, l)
            if (l.box.top < anchorTop) anchorTop = l.box.top
        }
        return picked
    }

    private fun tapAt(x: Float, y: Float): Boolean {
        if (SystemClock.uptimeMillis() < slideInFlightUntil) return false
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 60L))
            .build()
        val ok = try { dispatchGesture(gesture, null, null) } catch (_: Exception) { false }
        reportDebug("OCR TAP at ${x.toInt()},${y.toInt()} dispatched=$ok")
        return ok
    }

    /**
     * Kai apps slider ka container Accessibility tree me expose nahi karte - sirf "Accept in 7s"
     * text node milta hai. Slider text ke theek peeche, screen ke beech me hota hai: isliye text ki
     * height (y) par thumb se right tak slide karo.
     */
    private fun geometricSlideFromNode(node: AccessibilityNodeInfo): Boolean {
        val r = Rect()
        try { node.getBoundsInScreen(r) } catch (_: Exception) { return false }
        if (r.width() <= 0 || r.height() <= 0 || r.height() > 300) return false
        val (wInt, hInt) = SwipeZone.getScreenDimensions(applicationContext)
        val w = wInt.toFloat()
        val zone = SwipeZone.get(applicationContext)
        val sx = zone?.startX?.coerceIn(w * 0.12f, w * 0.18f) ?: (w * 0.155f)
        val ex = zone?.endX?.coerceIn(w * 0.85f, w * 0.96f) ?: (w * 0.92f)
        val sy = if (SwipeZone.isManualLocked(applicationContext) && zone != null &&
            kotlin.math.abs(zone.y - r.exactCenterY()) <= hInt * 0.24f
        ) zone.y else r.exactCenterY()
        SwipeZone.learnFromDetectedSlider(applicationContext, sx, ex, r.exactCenterY())
        return slideGesture(sx, sy, ex, "GEOM text=$r")
    }

    private fun tapNodeCenter(node: AccessibilityNodeInfo): Boolean {
        if (SystemClock.uptimeMillis() < slideInFlightUntil) return false
        val r = Rect()
        try { node.getBoundsInScreen(r) } catch (_: Exception) { return false }
        if (r.width() <= 0 || r.height() <= 0) return false
        // Safety: poori screen jaisa bada node ho to beech me tap mat karo
        val dm = resources.displayMetrics
        if (r.height() > dm.heightPixels * 0.5f || r.width() > dm.widthPixels * 0.98f && r.height() > dm.heightPixels * 0.25f) return false

        val path = Path().apply { moveTo(r.exactCenterX(), r.exactCenterY()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 45L))
            .build()
        val ok = try { dispatchGesture(gesture, null, null) } catch (_: Exception) { false }
        reportDebug("TAP fallback at ${r.centerX()},${r.centerY()} dispatched=$ok")
        return ok
    }

    private fun swipeAcceptControl(node: AccessibilityNodeInfo): Boolean {
        val target = findSliderLikeAncestor(node) ?: return false
        val bounds = Rect()

        try {
            target.getBoundsInScreen(bounds)
        } catch (_: Exception) {
            return false
        }

        if (bounds.width() < 140 || bounds.height() < 28) return false

        val thumb = findThumbChild(target, bounds)
        val hF = bounds.height().toFloat()
        // Exact center of the circular white ">>" thumb inside the blue Accept pill (video 00:02)
        val thumbRatio = 0.50f
        val thumbCenterX = thumb?.centerX()?.toFloat()
            ?.coerceIn(bounds.left + hF * 0.30f, bounds.left + hF * 0.72f)
            ?: (bounds.left + hF * thumbRatio).coerceIn(
                bounds.left + hF * 0.32f,
                bounds.left + bounds.width() * 0.18f
            )
        val thumbCenterY = thumb?.centerY()?.toFloat()
            ?: bounds.centerY().toFloat()

        val startX = thumbCenterX
        val endX = (bounds.right - hF * 0.14f).toFloat()
        val y = thumbCenterY.coerceIn(
            bounds.top + hF * 0.25f,
            bounds.bottom - hF * 0.25f
        )

        if (endX <= startX + 80f) return false

        val info = "bounds=$bounds\nstart=${startX.toInt()},${y.toInt()}\nend=${endX.toInt()}\nthumb=${thumb?.let { "${it.centerX()},${it.centerY()}" } ?: "fallback"}"
        val ok = slideGesture(startX, y, endX, info)
        if (ok) {
            SwipeZone.learnFromDetectedSlider(applicationContext, startX, endX, y)
        }
        return ok
    }

    private var swipeStyle = 0
    private var lastSwipeResult = "-"

    /**
     * Ultra-fast 10-15ms Swipe (0ms wait):
     * Pehli koshish par seedha white >> thumb ke center se right edge (overshoot) tak 12ms swipe,
     * aur retry me 10ms / 15ms / 20ms + halke vertical nudge ke saath turant lock.
     */
    private fun slideGesture(startX0: Float, y0: Float, endX0: Float, info0: String): Boolean {
        if (!LicenseManager.isActive(applicationContext)) return false
        if (UpdateManager.isBlocked(applicationContext)) return false
        if (SwipeZone.isEditing()) {
            SwipeZone.closeEditor()
        }

        val (realW, realH) = SwipeZone.getScreenDimensions(applicationContext)
        val maxX = realW.toFloat() - 1f
        val maxY = realH.toFloat() - 1f

        val auto = y0 > 0f && endX0 > startX0 + 130f
        val startX: Float
        val endX: Float
        val baseY: Float
        val src: String
        if (auto) {
            startX = startX0.coerceIn(0f, maxX)
            endX = endX0.coerceIn(0f, maxX)
            baseY = y0.coerceIn(1f, maxY)
            src = "AUTO"
        } else {
            val zone = SwipeZone.get(applicationContext)
            if (zone == null) {
                reportDebug("SWIPE ROKA: slider ki jagah nahi mili aur Swipe Zone bhi set nahi hai")
                return false
            }
            startX = zone.startX.coerceIn(0f, maxX)
            endX = zone.endX.coerceIn(0f, maxX)
            baseY = zone.y.coerceIn(1f, maxY)
            src = "ZONE"
        }

        if (endX <= startX + 130f) {
            reportDebug("SWIPE ROKA: swipe line bahut chhoti hai")
            return false
        }

        if (SystemClock.uptimeMillis() < slideInFlightUntil) return false

        if (!refreshCachedCapabilities()) {
            reportDebug("Gesture permission missing. Accessibility OFF karke ON karein.")
            return false
        }

        swipeTry = 1
        val y = baseY.coerceIn(1f, maxY)
        val tag = "$src 20ms"
        val effStartX = startX.coerceIn(1f, maxX)
        val overshoot = (endX + 75f).coerceAtMost(maxX)
        val t0 = SystemClock.uptimeMillis()
        // Strict single 20ms straight fast swipe (no retry spam canceling Porter's slider!)
        val expectedMs = SWIPE_MS
        lastSwipeDurationMs = expectedMs
        slideInFlightUntil = t0 + expectedMs

        fun fin(ok: Boolean, what: String) {
            slideInFlightUntil = 0L
            lastSwipeResult = "$tag ${if (ok) "DONE" else what}"
            val elapsed = SystemClock.uptimeMillis() - t0
            handler.post {
                reportDebug("SWIPE $lastSwipeResult ${elapsed}ms\n$tag start=${effStartX.toInt()},${y.toInt()} end=${overshoot.toInt()} | $info0")
                if (ok) {
                    AreaPrefs.incrementOrdersAcceptedCount(applicationContext)
                    SoundPlayer.playOrderSound(applicationContext)
                }
            }
            if (!ok) {
                // Only if Android OS cancelled the gesture before Porter saw it, unlock for a clean scan
                lastSwipedSignature = null
                lastSwipedCoreKey = null
                lastSwipedAtUptime = 0L
            }
        }

        val midX = (effStartX + overshoot) * 0.5f
        val path = Path().apply {
            moveTo(effStartX, y)
            lineTo(midX, y)
            lineTo(overshoot, y)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, expectedMs))
            .build()
        val callback = object : GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) { fin(true, "") }
            override fun onCancelled(g: GestureDescription?) { fin(false, "CANCELLED") }
        }

        // Dispatch gesture FIRST with zero string/UI work before Binder IPC
        val dispatched = try {
            dispatchGesture(gesture, callback, null)
        } catch (e: Exception) {
            reportDebug("SWIPE exception: ${e.message}")
            false
        }

        if (dispatched) {
            SwipeIndicator.animateSwipe(expectedMs)
        } else {
            slideInFlightUntil = 0L
            lastSwipeResult = "$tag REJECTED"
            handler.post {
                reportDebug("SWIPE $tag REJECTED\n$tag start=${startX.toInt()},${y.toInt()} end=${overshoot.toInt()} | $info0")
            }
        }
        return dispatched
    }

    private fun findThumbChild(container: AccessibilityNodeInfo, containerBounds: Rect): Rect? {
        var best: Rect? = null
        var bestDiff = Int.MAX_VALUE

        fun visit(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 4) return
            val r = Rect()
            try {
                node.getBoundsInScreen(r)
            } catch (_: Exception) {
                return
            }
            if (r.width() in 30..containerBounds.height() * 2 &&
                r.height() in 20..containerBounds.height() &&
                r.left <= containerBounds.left + containerBounds.height()
            ) {
                val diff = kotlin.math.abs(r.width() - r.height())
                if (diff < bestDiff) {
                    bestDiff = diff
                    best = Rect(r)
                }
            }
            for (i in 0 until node.childCount) {
                val child = try { node.getChild(i) } catch (_: Exception) { null }
                visit(child, depth + 1)
            }
        }

        visit(container, 0)
        return best
    }

    private fun findSliderLikeAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node
        var best: AccessibilityNodeInfo? = null
        var bestScore = Int.MIN_VALUE
        var depth = 0
        val dm = resources.displayMetrics
        val density = dm.density.coerceAtLeast(1f)
        val minPillH = (36f * density).toInt()
        val maxPillH = (115f * density).toInt().coerceAtMost((dm.heightPixels * 0.12f).toInt())
        val minPillW = (dm.widthPixels * 0.45f).toInt().coerceAtLeast(200)
        val idealPillH = (60f * density).toInt()

        while (current != null && depth < 8) {
            val r = Rect()
            try {
                current.getBoundsInScreen(r)
            } catch (_: Exception) {
                current = try { current.parent } catch (_: Exception) { null }
                depth++
                continue
            }

            val width = r.width()
            val height = r.height()
            val ratio = if (height > 0) width.toFloat() / height else 0f

            if (width >= minPillW && height in minPillH..maxPillH && ratio >= 2.6f) {
                val heightPenalty = kotlin.math.abs(height - idealPillH) * 6
                val score = width - heightPenalty + if (current.isClickable) 400 else 0
                if (score > bestScore) {
                    best = current
                    bestScore = score
                }
            }

            current = try { current.parent } catch (_: Exception) { null }
            depth++
        }

        return best
    }

    private fun collectOrderTree(
        node: AccessibilityNodeInfo?,
        textsOut: MutableList<String>,
        acceptNodesOut: MutableList<AccessibilityNodeInfo>
    ) {
        if (node == null) return

        val txt = node.text?.toString()?.takeIf { it.isNotBlank() }
        val desc = node.contentDescription?.toString()?.takeIf { it.isNotBlank() }
        val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && txt == null && node.isEditable) {
            node.hintText?.toString()?.takeIf { it.isNotBlank() }
        } else null
        val pane = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && txt == null && desc == null) {
            node.paneTitle?.toString()?.takeIf { it.isNotBlank() }
        } else null

        if (txt != null) textsOut.add(txt)
        if (desc != null) textsOut.add(desc)
        if (hint != null) textsOut.add(hint)
        if (pane != null) textsOut.add(pane)

        if (txt != null || desc != null || hint != null) {
            val combined = if (desc == null && hint == null && txt != null) {
                txt.lowercase()
            } else {
                buildString {
                    if (txt != null) append(txt).append(' ')
                    if (desc != null) append(desc).append(' ')
                    if (hint != null) append(hint)
                }.lowercase()
            }
            var hit = false
            for (word in ACCEPT_WORDS) {
                if (combined.contains(word)) {
                    hit = true
                    break
                }
            }
            if (!hit && combined.length <= 40) {
                val compact = compactAlphaNum(combined)
                for (cw in ACCEPT_WORDS_COMPACT) {
                    if (compact.contains(cw)) {
                        hit = true
                        break
                    }
                }
            }
            if (hit && !combined.contains("pickup") && !combined.contains("drop") && !isNonOrderAcceptText(combined)) {
                // Prioritize explicit countdown/action labels ("accept in", "accept order", "take order") first
                if (combined.contains("accept in") || combined.contains("accept order") || combined.contains("take order")) {
                    acceptNodesOut.add(0, node)
                } else {
                    acceptNodesOut.add(node)
                }
            }
        }

        val count = node.childCount
        for (i in 0 until count) {
            val child = try { node.getChild(i) } catch (_: Exception) { null }
            if (child != null) collectOrderTree(child, textsOut, acceptNodesOut)
        }
    }

    private fun collectText(node: AccessibilityNodeInfo?, out: MutableList<String>) {
        if (node == null) return

        node.text?.toString()?.takeIf { it.isNotBlank() }?.let(out::add)
        node.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let(out::add)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            node.hintText?.toString()?.takeIf { it.isNotBlank() }?.let(out::add)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            node.paneTitle?.toString()?.takeIf { it.isNotBlank() }?.let(out::add)
        }

        for (i in 0 until node.childCount) {
            val child = try { node.getChild(i) } catch (_: Exception) { null }
            if (child != null) collectText(child, out)
        }
    }

    private fun reportDebug(message: String) {
        // FIX: UI/Notification Binder IPC ko post karke hot accept path ko 0ms lag-free rakho
        val now = SystemClock.uptimeMillis()
        if (message == lastReportMsg && now - lastReportAt < 1500L) return
        if (message.startsWith("Scan (") && now - lastReportAt < 1000L) return
        lastReportMsg = message
        lastReportAt = now
        val full = if (lastSwipeResult != "-" && !message.startsWith("SWIPE")) "$message\n[last: $lastSwipeResult]" else message
        handler.post {
            DebugOverlay.update(this, full)
            if (!message.startsWith("OCR chal raha hai") && !message.startsWith("Scan (")) {
                updateStatusNotification(full)
            }
        }
    }

    private fun setStatus(status: String) {
        if (status == lastStatusCached) return
        lastStatusCached = status
        handler.post {
            getSharedPreferences("clicker_live_status", MODE_PRIVATE)
                .edit()
                .putString("status", status)
                .apply()
        }
    }

    private fun showDebugToast(message: String) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun showOnNotification() {
        val nm = getSystemService(NotificationManager::class.java) ?: return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "SwiftGate Status",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_service_on)
            .setContentTitle("SwiftGate: ON")
            .setContentText("Live order reading is active")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        nm.notify(NOTIFICATION_ID, notification)
    }

    private fun updateStatusNotification(message: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_service_on)
            .setContentTitle("SwiftGate")
            .setContentText(message.take(60))
            .setStyle(NotificationCompat.BigTextStyle().bigText(message.take(500)))
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        nm.notify(NOTIFICATION_ID, notification)
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        instance = null
        handler.removeCallbacksAndMessages(null)
        verifyAttemptsLeft = 0
        setStatus("OFF")
        DebugOverlay.hide()
        SwipeIndicator.hide()
        SwipeZone.closeEditor()
        SwipeZone.service = null
        getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        super.onDestroy()
    }
}
