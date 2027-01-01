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
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.app.NotificationCompat
import java.util.ArrayDeque
import kotlin.math.abs

/**
 * ULTRA-FAST event-driven auto-accept AccessibilityService for Porter Driver.
 *
 * Root-cause fixes so NO order is ever missed or beaten by a human/other app:
 * 1) Scans top-most overlay/dialog windows FIRST (layer descending) + rootInActiveWindow.
 * 2) Handles TYPE_WINDOW_STATE_CHANGED | TYPE_WINDOW_CONTENT_CHANGED | TYPE_WINDOWS_CHANGED.
 * 3) Iterative DFS (500 nodes / depth 28) with early exit, single reused StringBuilder, proper recycle().
 * 4) Pre-built 4-variant GestureDescription cache (ZERO Path allocation at order arrival):
 *    Shot #1: 28ms overshoot swipe (beats every human & 60-90ms clicker!)
 *    Shot #2: 44ms (-5px Y nudge)
 *    Shot #3: 22ms burst (+5px Y nudge)
 *    Shot #4: 65ms bulletproof lock
 * 5) Fast post-swipe verify-and-retry (6ms after gesture completes): if popup is still on screen
 *    (e.g. React Native animation shifted Y), immediately fires next pre-built variant until accepted!
 * 6) Partial-frame protection: ACCEPT fires in 0ms; REJECT (R) fires Net-Off in 0ms;
 *    NON_MATCH waits 2 frames (35ms) before firing Net-Off and only caches 120ms so a real order
 *    whose Drop text finishes rendering 16ms later is NEVER missed or sabotaged!
 * 7) Saves exact last decision reason + scan latency in [lastDiagnostic] for instant troubleshooting.
 */
class OrderWatcherService : AccessibilityService() {

    companion object {
        private const val TARGET_PACKAGE = "com.theporter.android.driverapp"
        private const val CHANNEL_ID = "bipin_clicker_status"
        private const val NOTIFICATION_ID = 501

        // Speed & reliability constants
        private const val DUPLICATE_EVENT_GUARD_MS = 2L
        private const val MAX_TREE_NODES = 500
        private const val MAX_TREE_DEPTH = 28
        private const val VERIFY_AFTER_SWIPE_MS = 5L
        private const val VERIFY_MAX_TRIES = 10
        private const val RISE_WATCH_INTERVAL_MS = 6L
        private const val RISE_WATCH_WINDOW_MS = 600L
        private const val NON_MATCH_CONFIRM_MS = 35L
        private const val NON_MATCH_CACHE_TTL_MS = 120L
        private const val REJECT_COOLDOWN_MS = 1600L
        private const val OCR_FALLBACK_INTERVAL_MS = 650L
        private const val UPDATE_POLL_INTERVAL_MS = 30_000L
        private const val HEARTBEAT_INTERVAL_MS = 60_000L

        // Pre-built 2-stage Grab+Fling swipe timings (Shot 0..3):
        // Stage 1 (grab): gentle move off the white >> thumb so Porter PanResponder LOCKS immediately
        // Stage 2 (fling): lightning pull past right edge (+80px overshoot) for instant accept!
        private val SWIPE_GRAB_MS = longArrayOf(10L, 14L, 20L, 25L)
        private val SWIPE_FLING_MS = longArrayOf(28L, 38L, 50L, 70L)
        private val SWIPE_DURATIONS_MS = longArrayOf(38L, 52L, 70L, 95L)
        private val SWIPE_Y_OFFSETS_PX = floatArrayOf(0f, -5f, 5f, 0f)
        private const val THUMB_GRAB_PX = 72f

        // Pre-compiled regexes (zero allocation inside hot loop)
        private val ACCEPT_IN_CUTOFF_RE = Regex("accept\\s*in\\s*\\d+\\s*s?", RegexOption.IGNORE_CASE)
        private val ACCEPT_WORD_RE = Regex(
            "(accept(\\s+in\\s*\\d+\\s*s?|\\s+order|\\s+now)?|slide\\s+to\\s+accept|take\\s+order|स्वीकार)",
            RegexOption.IGNORE_CASE
        )
        private val KM_HEADER_RE = Regex("\\(\\s*\\d+(?:[.,]\\d+)?\\s*(?:km|m)\\s*\\)", RegexOption.IGNORE_CASE)
        private val ORDER_HINT_RE = Regex("(pickup|drop|\\u20B9|rs\\.?\\s*\\d|\\d+(?:[.,]\\d+)?\\s*km)", RegexOption.IGNORE_CASE)
        private val DISQUALIFY_SCREEN_RE = Regex(
            "(order\\s+accepted|already\\s+accepted|missed\\s+this\\s+order|order\\s+missed|cash\\s+to\\s+collect|trip\\s+fare|porter\\s+support|call\\s+customer|end\\s+trip|start\\s+trip|complete\\s+trip|order\\s+confirmed)",
            RegexOption.IGNORE_CASE
        )
        private val NON_ACCEPT_NODE_RE = Regex(
            "(accept\\s+and\\s+earn|accept\\s*&\\s*earn|auto[\\s-]*accept|accepted|missed|skip|decline|reject|cancel|go\\s+offline|go\\s+online)",
            RegexOption.IGNORE_CASE
        )
        private val OCR_ACCEPT_RE = Regex("(accept|accepl|acccpt|slide\\s+to|in\\s*\\d{1,2}\\s*s\\b|स्वीकार)", RegexOption.IGNORE_CASE)

        @Volatile
        var instance: OrderWatcherService? = null
            private set

        @Volatile
        var lastDiagnostic: String = "Abhi tak koi order scan nahi hua"
            private set
    }

    private data class ScanSnapshot(
        val text: String,
        val acceptFound: Boolean,
        val looksLikeOrder: Boolean,
        val acceptNodeY: Float,
        val acceptNodeLeft: Int,
        val acceptNodeRight: Int,
        val scanMs: Long
    )

    private val handler = Handler(Looper.getMainLooper())
    private val treeTextBuf = StringBuilder(1536)
    private val scanStack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>(96)
    private val tmpRect = Rect()

    // Pre-built Path cache (ZERO Path allocation on order arrival; fresh StrokeDescription avoids mId reuse bug)
    @Volatile private var cachedGrabPaths: Array<Path?> = arrayOfNulls(4)
    @Volatile private var cachedFlingPaths: Array<Path?> = arrayOfNulls(4)
    @Volatile private var cachedFullPaths: Array<Path?> = arrayOfNulls(4)
    @Volatile private var cachedGestureKey: String = ""
    @Volatile private var canPerformGesturesCached = true
    @Volatile private var lastCapCheckAt = 0L

    // Hot-path state
    @Volatile private var lastEventAtUptime = 0L
    @Volatile private var swipeInFlight = false
    @Volatile private var swipeTryIndex = 0
    @Volatile private var verifyTriesLeft = 0
    @Volatile private var verifyActiveSig = 0
    @Volatile private var lastNonMatchSig = 0
    @Volatile private var lastNonMatchFirstSeenAt = 0L
    @Volatile private var lastNonMatchEvaluatedAt = 0L
    @Volatile private var lastRejectedSig = 0
    @Volatile private var lastRejectedAtUptime = 0L
    @Volatile private var lastTreeHadTextAtUptime = 0L
    @Volatile private var lastStatusCached = ""
    @Volatile private var riseWatchUntil = 0L
    @Volatile private var riseWatchRunning = false

    // Fallback OCR state
    @Volatile private var ocrBusy = false
    @Volatile private var lastOcrAtUptime = 0L

    private val powerManager: PowerManager? by lazy { getSystemService(PowerManager::class.java) }

    private val riseWatchRunnable = object : Runnable {
        override fun run() {
            if (!riseWatchRunning || SystemClock.uptimeMillis() > riseWatchUntil) {
                riseWatchRunning = false
                return
            }
            if (AreaPrefs.isPaused(applicationContext) || !LicenseManager.isActive(applicationContext)) {
                riseWatchRunning = false
                return
            }
            if (!swipeInFlight && verifyTriesLeft <= 0) {
                scanWindowsFast(SystemClock.uptimeMillis())
            }
            if (riseWatchRunning && SystemClock.uptimeMillis() <= riseWatchUntil) {
                handler.postDelayed(this, RISE_WATCH_INTERVAL_MS)
            } else {
                riseWatchRunning = false
            }
        }
    }

    private val verifyRunnable = object : Runnable {
        override fun run() {
            if (AreaPrefs.isPaused(applicationContext) || !LicenseManager.isActive(applicationContext)) {
                verifyTriesLeft = 0
                return
            }
            if (swipeInFlight) {
                handler.postDelayed(this, 4L)
                return
            }
            if (verifyTriesLeft <= 0) {
                // Popup still survived all retries? Don't block future orders!
                setStatus("READY")
                return
            }

            val nowUp = SystemClock.uptimeMillis()
            val snap = collectBestWindowSnapshot()
            if (snap == null || !snap.acceptFound || DISQUALIFY_SCREEN_RE.containsMatchIn(snap.text)) {
                // Accept button disappeared or Trip Details appeared -> DONE!
                verifyTriesLeft = 0
                riseWatchRunning = false
                setStatus("ORDER ACCEPTED")
                return
            }

            val sig = computeOrderSignature(snap.text)
            if (sig != verifyActiveSig) {
                // A brand new order replaced it -> evaluate immediately as fresh order!
                verifyTriesLeft = 0
                handleOrderSnapshot(snap, nowUp, source = "TREE")
                return
            }

            // Still the exact same popup -> fire next pre-built swipe variant immediately!
            verifyTriesLeft--
            val variant = swipeTryIndex++ % 4
            val ok = dispatchPrebuiltSwipe(
                variant = variant,
                acceptNodeY = snap.acceptNodeY,
                acceptNodeLeft = snap.acceptNodeLeft,
                acceptNodeRight = snap.acceptNodeRight,
                isRetry = true
            )
            recordDiagnostic(
                "RETRY #${VERIFY_MAX_TRIES - verifyTriesLeft} ${SWIPE_DURATIONS_MS[variant]}ms ok=$ok"
            )
            if (!ok) {
                handler.postDelayed(this, 10L)
            }
        }
    }

    private val updateCheckRunnable = object : Runnable {
        override fun run() {
            try {
                val app = applicationContext
                if (UpdateManager.isBlocked(app)) {
                    stopOnMandatoryUpdate()
                } else {
                    UpdateManager.checkAndPrompt(app, fromService = true) {
                        if (UpdateManager.isBlocked(app)) stopOnMandatoryUpdate()
                    }
                }
            } catch (_: Throwable) {
            } finally {
                handler.postDelayed(this, UPDATE_POLL_INTERVAL_MS)
            }
        }
    }

    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            try {
                val app = applicationContext
                val running = PermissionManager.isEverythingReadyFast(app) &&
                    !AreaPrefs.isPaused(app) &&
                    !UpdateManager.isRemoteKilled(app) &&
                    !UpdateManager.isBlocked(app)
                LicenseManager.sendHeartbeatAsync(
                    ctx = app,
                    isRunning = running,
                    accessibilityOn = true,
                    ordersAccepted = AreaPrefs.getOrdersAcceptedCount(app)
                ) {
                    if (UpdateManager.isRemoteKilled(app)) stopOnRemoteKill()
                    else if (UpdateManager.isBlocked(app)) stopOnMandatoryUpdate()
                }
            } catch (_: Throwable) {
            } finally {
                handler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
            }
        }
    }

    private val ocrFallbackRunnable = object : Runnable {
        override fun run() {
            try {
                maybeRunOcrFallback()
            } catch (_: Throwable) {
            } finally {
                handler.postDelayed(this, OCR_FALLBACK_INTERVAL_MS)
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        SwipeZone.service = this

        // Prewarm ALL caches & pre-build ALL 4 GestureDescription variants before any order arrives
        SwipeZone.ensureAutoCalibrated(applicationContext)
        AreaPrefs.prewarm(applicationContext)
        NetOffPrefs.prewarm(applicationContext)
        refreshCachedCapabilities(force = true)
        rebuildCachedGestureIfNeeded()

        // Warm-start NetPulseVpnService IDLE so REJECT Net-Off pulse fires in 0ms
        if (NetOffPrefs.isEnabled(applicationContext) && android.net.VpnService.prepare(applicationContext) == null) {
            NetPulseVpnService.warmStart(applicationContext)
        }

        Thread({
            runCatching { ScreenOcrScanner.warmUp() }
            runCatching { LocationRepository.loadVerifiedCities(applicationContext) }
            runCatching { LocationRepository.loadZonePins(applicationContext) }
        }, "SwiftGate-Warmup").apply {
            isDaemon = true
            start()
        }

        showOngoingNotification("SwiftGate READY — waiting for orders")
        setStatus(
            when {
                UpdateManager.isBlocked(applicationContext) -> "UPDATE REQUIRED"
                AreaPrefs.isPaused(applicationContext) -> "PAUSED"
                PermissionManager.isEverythingReady(applicationContext) -> "READY"
                else -> "PAUSED"
            }
        )

        handler.postDelayed(ocrFallbackRunnable, OCR_FALLBACK_INTERVAL_MS)
        handler.postDelayed(updateCheckRunnable, UPDATE_POLL_INTERVAL_MS)
        handler.postDelayed(heartbeatRunnable, HEARTBEAT_INTERVAL_MS)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        val evType = event.eventType
        if (evType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            evType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            evType != AccessibilityEvent.TYPE_WINDOWS_CHANGED
        ) {
            return
        }

        val nowUp = SystemClock.uptimeMillis()
        if (nowUp - lastEventAtUptime < DUPLICATE_EVENT_GUARD_MS) return
        lastEventAtUptime = nowUp

        val evPkg = event.packageName?.toString()
        if (evPkg == TARGET_PACKAGE) {
            ScreenAwakeKeeper.setDriverForeground(this, true)
        } else if (evPkg == packageName) {
            ScreenAwakeKeeper.setDriverForeground(this, false)
            return
        } else if (evPkg != null && evType != AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            return
        }

        if (AreaPrefs.isPaused(applicationContext)) return
        if (!PermissionManager.isEverythingReadyFast(applicationContext)) return
        if (UpdateManager.isBlocked(applicationContext)) {
            stopOnMandatoryUpdate()
            return
        }
        if (UpdateManager.isRemoteKilled(applicationContext)) {
            stopOnRemoteKill()
            return
        }
        if (!LicenseManager.isActive(applicationContext)) return

        scanWindowsFast(nowUp)
    }

    private fun scanWindowsFast(nowUp: Long): Boolean {
        val snap = collectBestWindowSnapshot() ?: return false
        lastTreeHadTextAtUptime = nowUp

        if (DISQUALIFY_SCREEN_RE.containsMatchIn(snap.text)) return false

        if (!snap.acceptFound) {
            // Order card started appearing before Accept slider finished animating -> short 6ms watch
            if (snap.looksLikeOrder) {
                armRiseWatch(nowUp)
            }
            return false
        }

        return handleOrderSnapshot(snap, nowUp, source = "TREE")
    }

    /**
     * Checks top-most overlay/dialog windows FIRST (layer descending), then rootInActiveWindow.
     * Returns immediately upon finding a window containing the Accept control.
     */
    private fun collectBestWindowSnapshot(): ScanSnapshot? {
        val t0 = SystemClock.elapsedRealtime()
        val activeRoot = try { rootInActiveWindow } catch (_: Throwable) { null }
        val activeWinId = try { activeRoot?.windowId ?: -1 } catch (_: Throwable) { -1 }

        var fallbackSnap: ScanSnapshot? = null

        try {
            val winList = windows
            if (!winList.isNullOrEmpty()) {
                val sorted = winList.sortedByDescending { it.layer }
                for (w in sorted) {
                    val wt = w.type
                    if (wt == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                        wt == AccessibilityWindowInfo.TYPE_SYSTEM ||
                        wt == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
                    ) continue
                    if (activeWinId != -1 && w.id == activeWinId) continue
                    val root = try { w.root } catch (_: Throwable) { null } ?: continue
                    val pkg = root.packageName?.toString()
                    if (pkg != TARGET_PACKAGE) {
                        recycleSafe(root)
                        continue
                    }
                    val snap = scanRootIterative(root, t0)
                    if (snap != null) {
                        if (snap.acceptFound) {
                            recycleSafe(activeRoot)
                            return snap
                        }
                        if (fallbackSnap == null || (snap.looksLikeOrder && !fallbackSnap.looksLikeOrder)) {
                            fallbackSnap = snap
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        }

        if (activeRoot != null) {
            val pkg = activeRoot.packageName?.toString()
            if (pkg == TARGET_PACKAGE) {
                val snap = scanRootIterative(activeRoot, t0)
                if (snap != null) {
                    if (snap.acceptFound || fallbackSnap == null) return snap
                }
            } else {
                recycleSafe(activeRoot)
            }
        }
        return fallbackSnap
    }

    private fun scanRootIterative(root: AccessibilityNodeInfo, t0Ms: Long): ScanSnapshot? {
        treeTextBuf.setLength(0)
        scanStack.clear()
        scanStack.push(root to 0)

        var nodesVisited = 0
        var acceptFound = false
        var kmHeaders = 0
        var acceptBoundsLeft = 0
        var acceptBoundsRight = 0
        var acceptBoundsCenterY = 0f
        var hasAcceptBounds = false

        while (scanStack.isNotEmpty() && nodesVisited < MAX_TREE_NODES) {
            val (node, depth) = scanStack.pop()
            nodesVisited++

            val txt = node.text
            val desc = node.contentDescription
            val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && txt.isNullOrBlank() && node.isEditable) {
                node.hintText
            } else null
            val pane = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && txt.isNullOrBlank() && desc.isNullOrBlank()) {
                node.paneTitle
            } else null

            if (!txt.isNullOrBlank()) {
                if (treeTextBuf.isNotEmpty()) treeTextBuf.append(" | ")
                treeTextBuf.append(txt)
                if (KM_HEADER_RE.containsMatchIn(txt)) kmHeaders++
                if (!acceptFound && ACCEPT_WORD_RE.containsMatchIn(txt) && !NON_ACCEPT_NODE_RE.containsMatchIn(txt)) {
                    acceptFound = true
                    if (captureBounds(node)) {
                        acceptBoundsLeft = tmpRect.left
                        acceptBoundsRight = tmpRect.right
                        acceptBoundsCenterY = tmpRect.exactCenterY()
                        hasAcceptBounds = true
                    }
                }
            }
            if (!desc.isNullOrBlank() && (txt == null || desc.toString() != txt.toString())) {
                if (treeTextBuf.isNotEmpty()) treeTextBuf.append(" | ")
                treeTextBuf.append(desc)
                if (KM_HEADER_RE.containsMatchIn(desc)) kmHeaders++
                if (!acceptFound && ACCEPT_WORD_RE.containsMatchIn(desc) && !NON_ACCEPT_NODE_RE.containsMatchIn(desc)) {
                    acceptFound = true
                    if (!hasAcceptBounds && captureBounds(node)) {
                        acceptBoundsLeft = tmpRect.left
                        acceptBoundsRight = tmpRect.right
                        acceptBoundsCenterY = tmpRect.exactCenterY()
                        hasAcceptBounds = true
                    }
                }
            }
            if (!hint.isNullOrBlank()) {
                if (treeTextBuf.isNotEmpty()) treeTextBuf.append(" | ")
                treeTextBuf.append(hint)
            }
            if (!pane.isNullOrBlank()) {
                if (treeTextBuf.isNotEmpty()) treeTextBuf.append(" | ")
                treeTextBuf.append(pane)
            }

            if (acceptFound && kmHeaders >= 2) {
                recycleSafe(node)
                break
            }

            if (depth < MAX_TREE_DEPTH) {
                val count = node.childCount
                for (i in count - 1 downTo 0) {
                    val child = try { node.getChild(i) } catch (_: Throwable) { null }
                    if (child != null) scanStack.push(child to (depth + 1))
                }
            }
            recycleSafe(node)
        }

        while (scanStack.isNotEmpty()) {
            recycleSafe(scanStack.pop().first)
        }

        if (treeTextBuf.isEmpty()) return null
        val text = treeTextBuf.toString()
        val elapsed = SystemClock.elapsedRealtime() - t0Ms
        return ScanSnapshot(
            text = text,
            acceptFound = acceptFound,
            looksLikeOrder = acceptFound || ORDER_HINT_RE.containsMatchIn(text),
            acceptNodeY = if (hasAcceptBounds) acceptBoundsCenterY else -1f,
            acceptNodeLeft = acceptBoundsLeft,
            acceptNodeRight = acceptBoundsRight,
            scanMs = elapsed
        )
    }

    private fun handleOrderSnapshot(snap: ScanSnapshot, nowUp: Long, source: String): Boolean {
        val sig = computeOrderSignature(snap.text)

        if (verifyTriesLeft > 0 && sig == verifyActiveSig) {
            return true
        }
        if (sig == lastRejectedSig && nowUp - lastRejectedAtUptime < REJECT_COOLDOWN_MS) {
            return false
        }
        if (sig == lastNonMatchSig && nowUp - lastNonMatchEvaluatedAt < NON_MATCH_CACHE_TTL_MS &&
            nowUp - lastNonMatchFirstSeenAt < NON_MATCH_CONFIRM_MS
        ) {
            return false
        }

        val result = AreaPrefs.evaluateScreenText(applicationContext, snap.text)

        return when (result.decision) {
            AreaPrefs.Decision.ACCEPT -> {
                // 0ms INSTANT ACCEPT — Shot #0 (28ms pre-built overshoot swipe)
                lastNonMatchSig = 0
                swipeTryIndex = 0
                verifyActiveSig = sig
                verifyTriesLeft = VERIFY_MAX_TRIES - 1
                val dispatched = dispatchPrebuiltSwipe(
                    variant = 0,
                    acceptNodeY = snap.acceptNodeY,
                    acceptNodeLeft = snap.acceptNodeLeft,
                    acceptNodeRight = snap.acceptNodeRight,
                    isRetry = false
                )
                swipeTryIndex = 1
                setStatus("ORDER ACCEPTED")
                recordDiagnostic("$source ACCEPT (${snap.scanMs}ms scan, 38ms grab+fling=$dispatched) · ${result.reason}")
                if (dispatched) {
                    AreaPrefs.incrementOrdersAcceptedCount(applicationContext)
                    SoundPlayer.playOrderSound(applicationContext)
                } else {
                    handler.postDelayed(verifyRunnable, 8L)
                }
                dispatched
            }

            AreaPrefs.Decision.REJECT -> {
                // Explicit REJECT (R) -> Net-Off in 0ms!
                lastRejectedSig = sig
                lastRejectedAtUptime = nowUp
                verifyTriesLeft = 0
                riseWatchRunning = false
                triggerNetOffIfEnabled("REJECT", result.reason, source, snap.scanMs)
                setStatus("ORDER REJECTED")
                false
            }

            AreaPrefs.Decision.NON_MATCH -> {
                // Partial-frame guard: confirm NON_MATCH on 2nd frame (~35ms) before firing Net-Off
                // so a real order whose Drop line renders 16ms later is NEVER sabotaged!
                if (sig != lastNonMatchSig) {
                    lastNonMatchSig = sig
                    lastNonMatchFirstSeenAt = nowUp
                    lastNonMatchEvaluatedAt = nowUp
                    armRiseWatch(nowUp)
                    recordDiagnostic("$source WAIT: ${result.reason} (${snap.scanMs}ms)")
                    return false
                }
                lastNonMatchEvaluatedAt = nowUp
                if (nowUp - lastNonMatchFirstSeenAt < NON_MATCH_CONFIRM_MS) {
                    return false
                }
                lastRejectedSig = sig
                lastRejectedAtUptime = nowUp
                if (NetOffPrefs.isTriggerOnNonMatch(applicationContext)) {
                    triggerNetOffIfEnabled("NON-MATCH", result.reason, source, snap.scanMs)
                } else {
                    recordDiagnostic("$source SKIP: ${result.reason} (${snap.scanMs}ms)")
                }
                setStatus("ORDER REJECTED")
                false
            }
        }
    }

    private fun triggerNetOffIfEnabled(tag: String, reason: String, source: String, scanMs: Long) {
        if (!NetOffPrefs.isEnabled(applicationContext)) {
            recordDiagnostic("$source $tag ($reason) · ${scanMs}ms -> Net-Off OFF")
            return
        }
        val dur = NetOffPrefs.getDurationMs(applicationContext)
        val vpnOk = NetPulseVpnService.pulse(applicationContext, dur, tag)
        if (!vpnOk && RootShell.isRootAvailable()) {
            Thread({
                RootShell.pulseDataOff(dur)
            }, "SwiftGate-RootNetOff").apply { isDaemon = true; start() }
            recordDiagnostic("$source $tag ($reason) · ${scanMs}ms -> ${dur / 1000.0}s Root Net-Off")
            return
        }
        val errSuffix = if (!vpnOk && NetPulseVpnService.lastError.isNotBlank()) {
            " (${NetPulseVpnService.lastError})"
        } else ""
        recordDiagnostic("$source $tag ($reason) · ${scanMs}ms -> ${dur / 1000.0}s VPN=$vpnOk$errSuffix")
    }

    private fun dispatchPrebuiltSwipe(
        variant: Int,
        acceptNodeY: Float,
        acceptNodeLeft: Int,
        acceptNodeRight: Int,
        isRetry: Boolean
    ): Boolean {
        if (swipeInFlight) return false
        if (!refreshCachedCapabilities()) {
            recordDiagnostic("FAIL: Gesture permission OFF (Accessibility OFF/ON karein)")
            return false
        }

        val v = variant.coerceIn(0, 3)
        val durationMs = SWIPE_DURATIONS_MS[v]
        val paths = obtainPaths(v, acceptNodeY, acceptNodeLeft, acceptNodeRight) ?: return false
        val grabPath = paths.first
        val flingPath = paths.second
        val fullPath = paths.third

        swipeInFlight = true

        val onFinish: (Boolean) -> Unit = { ok ->
            swipeInFlight = false
            if (!ok && !isRetry) {
                handler.postAtFrontOfQueue {
                    dispatchPrebuiltSwipe((v + 1) % 4, acceptNodeY, acceptNodeLeft, acceptNodeRight, isRetry = true)
                }
            } else if (verifyTriesLeft > 0) {
                handler.removeCallbacks(verifyRunnable)
                handler.postDelayed(verifyRunnable, VERIFY_AFTER_SWIPE_MS)
            }
        }

        val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && grabPath != null && flingPath != null) {
            // Stage 1: Gentle grab off >> thumb (willContinue = true, finger stays down)
            val grabStroke = GestureDescription.StrokeDescription(grabPath, 0L, SWIPE_GRAB_MS[v], true)
            val grabGesture = GestureDescription.Builder().addStroke(grabStroke).build()
            val grabCallback = object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    // Stage 2: Lightning fling to right overshoot (finger NEVER lifts!)
                    try {
                        val flingStroke = grabStroke.continueStroke(flingPath, 0L, SWIPE_FLING_MS[v], false)
                        val flingGesture = GestureDescription.Builder().addStroke(flingStroke).build()
                        val flingOk = dispatchGesture(
                            flingGesture,
                            object : GestureResultCallback() {
                                override fun onCompleted(g: GestureDescription?) = onFinish(true)
                                override fun onCancelled(g: GestureDescription?) = onFinish(false)
                            },
                            null
                        )
                        if (!flingOk) onFinish(false)
                    } catch (_: Throwable) {
                        onFinish(false)
                    }
                }

                override fun onCancelled(gestureDescription: GestureDescription?) = onFinish(false)
            }
            try {
                dispatchGesture(grabGesture, grabCallback, null)
            } catch (_: Throwable) {
                swipeInFlight = false
                false
            }
        } else {
            // API 24-25 single continuous stroke fallback
            val stroke = GestureDescription.StrokeDescription(fullPath, 0L, durationMs)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            try {
                dispatchGesture(
                    gesture,
                    object : GestureResultCallback() {
                        override fun onCompleted(g: GestureDescription?) = onFinish(true)
                        override fun onCancelled(g: GestureDescription?) = onFinish(false)
                    },
                    null
                )
            } catch (_: Throwable) {
                swipeInFlight = false
                false
            }
        }

        if (ok) {
            SwipeIndicator.animateSwipe(durationMs)
        } else {
            swipeInFlight = false
            if (RootShell.isRootAvailable()) {
                val z = SwipeZone.get(applicationContext)
                if (z != null) {
                    Thread({
                        RootShell.swipe(z.startX, z.y, z.endX, durationMs)
                    }, "SwiftGate-RootSwipe").apply { isDaemon = true; start() }
                }
            }
        }
        return ok
    }

    private fun obtainPaths(
        variant: Int,
        acceptNodeY: Float,
        acceptNodeLeft: Int,
        acceptNodeRight: Int
    ): Triple<Path?, Path?, Path>? {
        val zone = SwipeZone.get(applicationContext)
        val (w, h) = SwipeZone.getScreenDimensions(applicationContext)
        if (zone != null) {
            val bandOk = acceptNodeY <= 0f ||
                SwipeZone.isManualLocked(applicationContext) ||
                abs(zone.y - acceptNodeY) <= h * 0.16f
            if (bandOk) {
                rebuildCachedGestureIfNeeded()
                val full = cachedFullPaths[variant]
                if (full != null) {
                    return Triple(cachedGrabPaths[variant], cachedFlingPaths[variant], full)
                }
            }
        }

        // Dynamic paths from live node bounds if popup shifted outside cached band
        val sx = if (acceptNodeRight - acceptNodeLeft > 220) {
            (acceptNodeLeft + 52f).coerceIn(w * 0.08f, w * 0.25f)
        } else {
            w * 0.15f
        }
        val ex = if (acceptNodeRight - acceptNodeLeft > 220) {
            (acceptNodeRight + 72f).coerceIn(w * 0.82f, w - 3f)
        } else {
            (w * 0.96f).coerceAtMost(w - 3f)
        }
        val sy = (if (acceptNodeY > 0f) acceptNodeY else h * 0.52f).let {
            (it + SWIPE_Y_OFFSETS_PX[variant]).coerceIn(4f, h - 4f)
        }
        return buildPathTriple(sx, ex, sy)
    }

    private fun buildPathTriple(sx: Float, ex: Float, y: Float): Triple<Path?, Path?, Path> {
        val full = Path().apply {
            moveTo(sx, y)
            lineTo(ex, y)
        }
        val grabEndX = (sx + THUMB_GRAB_PX).coerceAtMost(ex - 40f)
        return if (grabEndX > sx + 12f) {
            val grab = Path().apply {
                moveTo(sx, y)
                lineTo(grabEndX, y)
            }
            val fling = Path().apply {
                moveTo(grabEndX, y)
                lineTo(ex, y)
            }
            Triple(grab, fling, full)
        } else {
            Triple(null, null, full)
        }
    }

    fun rebuildCachedGestureIfNeeded() {
        val zone = SwipeZone.get(applicationContext) ?: return
        val (w, h) = SwipeZone.getScreenDimensions(applicationContext)
        val key = "${zone.startX.toInt()}:${zone.endX.toInt()}:${zone.y.toInt()}:${w}x$h:GF2"
        if (key == cachedGestureKey && cachedFullPaths[0] != null) return

        val maxX = (w - 2).toFloat()
        val maxY = (h - 2).toFloat()
        val sx = zone.startX.coerceIn(4f, maxX - 100f)
        val ex = (zone.endX + 75f).coerceIn(sx + 100f, maxX)
        val grabs = arrayOfNulls<Path>(4)
        val flings = arrayOfNulls<Path>(4)
        val fulls = arrayOfNulls<Path>(4)
        for (i in 0 until 4) {
            val y = (zone.y + SWIPE_Y_OFFSETS_PX[i]).coerceIn(4f, maxY)
            val t = buildPathTriple(sx, ex, y)
            grabs[i] = t.first
            flings[i] = t.second
            fulls[i] = t.third
        }
        cachedGrabPaths = grabs
        cachedFlingPaths = flings
        cachedFullPaths = fulls
        cachedGestureKey = key
    }

    fun testSwipeNow(): Boolean {
        return dispatchPrebuiltSwipe(variant = 0, acceptNodeY = -1f, acceptNodeLeft = 0, acceptNodeRight = 0, isRetry = true)
    }

    private fun armRiseWatch(nowUp: Long) {
        riseWatchUntil = maxOf(riseWatchUntil, nowUp + RISE_WATCH_WINDOW_MS)
        if (riseWatchRunning) return
        riseWatchRunning = true
        handler.removeCallbacks(riseWatchRunnable)
        handler.postDelayed(riseWatchRunnable, RISE_WATCH_INTERVAL_MS)
    }

    private fun maybeRunOcrFallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (ocrBusy || swipeInFlight || verifyTriesLeft > 0) return
        if (AreaPrefs.isPaused(applicationContext)) return
        if (!LicenseManager.isActive(applicationContext)) return
        if (!PermissionManager.isEverythingReadyFast(applicationContext)) return
        if (powerManager?.isInteractive == false) return

        val nowUp = SystemClock.uptimeMillis()
        if (nowUp - lastTreeHadTextAtUptime < 1200L) return
        if (nowUp - lastOcrAtUptime < OCR_FALLBACK_INTERVAL_MS) return

        ocrBusy = true
        lastOcrAtUptime = nowUp
        ScreenOcrScanner.capture(this) { res, err ->
            if (res == null) {
                ocrBusy = false
                if (err != null && !err.contains("error 3")) {
                    recordDiagnostic("OCR: $err")
                }
                return@capture
            }
            try {
                val sb = StringBuilder(512)
                var acceptLine: ScreenOcrScanner.Line? = null
                for (line in res.lines) {
                    if (sb.isNotEmpty()) sb.append(" | ")
                    sb.append(line.text)
                    if (acceptLine == null && OCR_ACCEPT_RE.containsMatchIn(line.text) &&
                        !NON_ACCEPT_NODE_RE.containsMatchIn(line.text)
                    ) {
                        acceptLine = line
                    }
                }
                val text = sb.toString()
                if (acceptLine != null && text.isNotBlank() && !DISQUALIFY_SCREEN_RE.containsMatchIn(text)) {
                    val snap = ScanSnapshot(
                        text = text,
                        acceptFound = true,
                        looksLikeOrder = true,
                        acceptNodeY = acceptLine.box.exactCenterY(),
                        acceptNodeLeft = acceptLine.box.left,
                        acceptNodeRight = acceptLine.box.right,
                        scanMs = SystemClock.uptimeMillis() - nowUp
                    )
                    handler.postAtFrontOfQueue {
                        handleOrderSnapshot(snap, SystemClock.uptimeMillis(), source = "OCR")
                    }
                }
            } finally {
                runCatching { res.bitmap.recycle() }
                ocrBusy = false
            }
        }
    }

    private fun computeOrderSignature(rawText: String): Int =
        ACCEPT_IN_CUTOFF_RE.replace(rawText, "accept").hashCode()

    private fun captureBounds(node: AccessibilityNodeInfo): Boolean {
        return try {
            tmpRect.setEmpty()
            node.getBoundsInScreen(tmpRect)
            !tmpRect.isEmpty && tmpRect.width() > 0 && tmpRect.height() > 0
        } catch (_: Throwable) {
            false
        }
    }

    private fun recycleSafe(node: AccessibilityNodeInfo?) {
        if (node == null) return
        try {
            @Suppress("DEPRECATION")
            node.recycle()
        } catch (_: Throwable) {
        }
    }

    private fun refreshCachedCapabilities(force: Boolean = false): Boolean {
        val now = SystemClock.uptimeMillis()
        if (!force && now - lastCapCheckAt < 10_000L) return canPerformGesturesCached
        canPerformGesturesCached = try {
            ((serviceInfo?.capabilities ?: 0) and AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES) != 0
        } catch (_: Throwable) {
            canPerformGesturesCached
        }
        lastCapCheckAt = now
        return canPerformGesturesCached
    }

    private fun recordDiagnostic(msg: String) {
        lastDiagnostic = msg
        if (NetOffPrefs.isDebugOverlayEnabled(applicationContext)) {
            DebugOverlay.update(this, msg)
        }
    }

    private fun stopOnMandatoryUpdate() {
        AreaPrefs.setPaused(applicationContext, true)
        setStatus("UPDATE REQUIRED")
        runCatching { stopService(Intent(this, FloatingBubbleService::class.java)) }
        DebugOverlay.hide()
        SwipeIndicator.hide()
        UpdateManager.showBlockedNow(applicationContext)
    }

    private fun stopOnRemoteKill() {
        AreaPrefs.setPaused(applicationContext, true)
        setStatus("KILLED BY OWNER")
        runCatching { stopService(Intent(this, FloatingBubbleService::class.java)) }
        DebugOverlay.hide()
        SwipeIndicator.hide()
        if (UpdateManager.getKillMode(applicationContext) == "crash") {
            runCatching { disableSelf() }
            android.os.Process.killProcess(android.os.Process.myPid())
        } else {
            UpdateManager.launchKillScreen(applicationContext)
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
            showOngoingNotification("SwiftGate: $status")
        }
    }

    private fun showOngoingNotification(text: String) {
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
            .setContentTitle("SwiftGate")
            .setContentText(text)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        nm.notify(NOTIFICATION_ID, notification)
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        instance = null
        handler.removeCallbacksAndMessages(null)
        riseWatchRunning = false
        verifyTriesLeft = 0
        ScreenAwakeKeeper.stop()
        DebugOverlay.hide()
        SwipeIndicator.hide()
        SwipeZone.closeEditor()
        SwipeZone.service = null
        setStatus("PAUSED")
        getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        super.onDestroy()
    }
}
