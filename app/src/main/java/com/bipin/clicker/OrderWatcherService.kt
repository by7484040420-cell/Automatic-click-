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
 * ULTRA-FAST 20-30ms Auto-Accept AccessibilityService for Porter Partner (including Dual/Cloned apps!).
 *
 * Root causes fixed from live screen recording:
 * 1) Dual-App / Cloned Porter Partner popups appear over the Home Screen launcher ->
 *    Removed strict `pkg == com.theporter.android.driverapp` filter (now only skips own app, IME, SystemUI)
 *    and scans ALL top-most overlay windows layer-descending FIRST.
 * 2) Eliminated 2-stage continueStroke() IPC gap -> uses SINGLE ATOMIC pre-built GestureDescription:
 *    Shot #0: 22ms overshoot swipe (0 allocation, zero Binder chaining gap!)
 *    Shot #1: 30ms (-5px Y nudge)
 *    Shot #2: 18ms burst (+5px Y nudge)
 *    Shot #3: 45ms bulletproof lock
 * 3) Lightweight 8ms tree-only watchdog (zero screenshot overhead) wakes instantly even if a cloned
 *    Porter window suppresses accessibility events over the launcher.
 * 4) dispatchGesture() runs FIRST with ZERO logging/sound/SharedPrefs work before Binder IPC.
 * 5) OCR fallback no longer blocked by launcher text (1200ms bug fixed) and triggers every 220ms
 *    when the order popup renders without exposing tree text.
 */
class OrderWatcherService : AccessibilityService() {

    companion object {
        private const val CHANNEL_ID = "bipin_clicker_status"
        private const val NOTIFICATION_ID = 501

        // Ultra-fast speed & reliability constants
        private const val DUPLICATE_EVENT_GUARD_MS = 1L
        private const val TREE_WATCH_IDLE_MS = 8L
        private const val TREE_WATCH_TURBO_MS = 4L
        private const val MAX_TREE_NODES = 500
        private const val MAX_TREE_DEPTH = 28
        private const val VERIFY_AFTER_SWIPE_MS = 4L
        private const val VERIFY_MAX_TRIES = 12
        private const val NON_MATCH_CONFIRM_MS = 20L
        private const val NON_MATCH_CACHE_TTL_MS = 120L
        private const val REJECT_COOLDOWN_MS = 1600L
        private const val OCR_FALLBACK_INTERVAL_MS = 220L
        private const val UPDATE_POLL_INTERVAL_MS = 30_000L
        private const val HEARTBEAT_INTERVAL_MS = 60_000L

        // Single atomic pre-built swipe durations (20-30ms primary target!)
        private val SWIPE_DURATIONS_MS = longArrayOf(22L, 30L, 18L, 45L)
        private val SWIPE_Y_OFFSETS_PX = floatArrayOf(0f, -5f, 5f, 0f)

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

    // 4 pre-built atomic GestureDescription objects (ZERO allocation at order time!)
    @Volatile private var cachedGestures: Array<GestureDescription?> = arrayOfNulls(4)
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
    @Volatile private var lastOrderTreeSeenAtUptime = 0L
    @Volatile private var lastStatusCached = ""
    @Volatile private var turboUntilUptime = 0L

    // Fallback OCR state
    @Volatile private var ocrBusy = false
    @Volatile private var lastOcrAtUptime = 0L

    private val powerManager: PowerManager? by lazy { getSystemService(PowerManager::class.java) }

    // Lightweight 8ms tree-only watchdog (4ms turbo when order card starts appearing)
    // Guarantees instant popup pickup over Home Screen & across Dual-App cloned Porter instances!
    private val treeWatchRunnable = object : Runnable {
        override fun run() {
            var nextDelay = TREE_WATCH_IDLE_MS
            try {
                if (powerManager?.isInteractive == false) {
                    nextDelay = 300L
                    return
                }
                val app = applicationContext
                if (AreaPrefs.isPaused(app) ||
                    !LicenseManager.isActive(app) ||
                    !PermissionManager.isEverythingReadyFast(app) ||
                    UpdateManager.isBlocked(app) ||
                    UpdateManager.isRemoteKilled(app)
                ) {
                    nextDelay = 200L
                    return
                }
                val nowUp = SystemClock.uptimeMillis()
                if (!swipeInFlight && verifyTriesLeft <= 0) {
                    scanWindowsFast(nowUp)
                }
                nextDelay = if (nowUp < turboUntilUptime) TREE_WATCH_TURBO_MS else TREE_WATCH_IDLE_MS
            } catch (_: Throwable) {
                nextDelay = 25L
            } finally {
                handler.postDelayed(this, nextDelay)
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
                handler.postDelayed(this, 3L)
                return
            }
            if (verifyTriesLeft <= 0) {
                setStatus("READY")
                return
            }

            val nowUp = SystemClock.uptimeMillis()
            val snap = collectBestWindowSnapshot()
            if (snap == null || !snap.acceptFound || DISQUALIFY_SCREEN_RE.containsMatchIn(snap.text)) {
                verifyTriesLeft = 0
                setStatus("ORDER ACCEPTED")
                return
            }

            val sig = computeOrderSignature(snap.text)
            if (sig != verifyActiveSig) {
                verifyTriesLeft = 0
                handleOrderSnapshot(snap, nowUp, source = "TREE")
                return
            }

            verifyTriesLeft--
            val variant = swipeTryIndex++ % 4
            val ok = dispatchAtomicSwipe(
                variant = variant,
                acceptNodeY = snap.acceptNodeY,
                acceptNodeLeft = snap.acceptNodeLeft,
                acceptNodeRight = snap.acceptNodeRight,
                isRetry = true
            )
            handler.post {
                recordDiagnostic("RETRY #${VERIFY_MAX_TRIES - verifyTriesLeft} ${SWIPE_DURATIONS_MS[variant]}ms ok=$ok")
            }
            if (!ok) {
                handler.postDelayed(this, 6L)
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

        // Prewarm ALL caches & pre-build ALL 4 atomic GestureDescriptions before any order arrives
        SwipeZone.ensureAutoCalibrated(applicationContext)
        AreaPrefs.prewarm(applicationContext)
        NetOffPrefs.prewarm(applicationContext)
        refreshCachedCapabilities(force = true)
        rebuildCachedGestureIfNeeded()

        Thread({
            runCatching { ScreenOcrScanner.warmUp() }
            runCatching { LocationRepository.loadVerifiedCities(applicationContext) }
            runCatching { LocationRepository.loadZonePins(applicationContext) }
        }, "SwiftGate-Warmup").apply {
            isDaemon = true
            start()
        }

        showOngoingNotification("SwiftGate READY — 22ms turbo active")
        setStatus(
            when {
                UpdateManager.isBlocked(applicationContext) -> "UPDATE REQUIRED"
                AreaPrefs.isPaused(applicationContext) -> "PAUSED"
                PermissionManager.isEverythingReady(applicationContext) -> "READY"
                else -> "PAUSED"
            }
        )

        handler.postDelayed(treeWatchRunnable, TREE_WATCH_IDLE_MS)
        handler.postDelayed(ocrFallbackRunnable, OCR_FALLBACK_INTERVAL_MS)
        handler.postDelayed(updateCheckRunnable, UPDATE_POLL_INTERVAL_MS)
        handler.postDelayed(heartbeatRunnable, HEARTBEAT_INTERVAL_MS)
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

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        val evType = event.eventType
        if (evType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            evType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            evType != AccessibilityEvent.TYPE_WINDOWS_CHANGED
        ) {
            return
        }

        val evPkg = event.packageName?.toString()
        if (isIgnoredPackage(evPkg)) return

        // Track wake lock for any Porter Partner package (including Dual/Cloned variants)
        if (evPkg != null && evPkg.lowercase().contains("porter")) {
            ScreenAwakeKeeper.setDriverForeground(this, true)
        } else if (evPkg == packageName) {
            ScreenAwakeKeeper.setDriverForeground(this, false)
            return
        }

        val nowUp = SystemClock.uptimeMillis()
        if (nowUp - lastEventAtUptime < DUPLICATE_EVENT_GUARD_MS) return
        lastEventAtUptime = nowUp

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

        val acted = scanWindowsFast(nowUp)
        if (!acted && (evType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || evType == AccessibilityEvent.TYPE_WINDOWS_CHANGED)) {
            turboUntilUptime = maxOf(turboUntilUptime, nowUp + 600L)
        }
    }

    private fun scanWindowsFast(nowUp: Long): Boolean {
        val snap = collectBestWindowSnapshot() ?: return false
        if (snap.looksLikeOrder) {
            lastOrderTreeSeenAtUptime = nowUp
        }

        if (DISQUALIFY_SCREEN_RE.containsMatchIn(snap.text)) return false

        if (!snap.acceptFound) {
            if (snap.looksLikeOrder) {
                turboUntilUptime = maxOf(turboUntilUptime, nowUp + 500L)
            }
            return false
        }

        return handleOrderSnapshot(snap, nowUp, source = "TREE")
    }

    /**
     * Scans ALL non-ignored top-most overlay/dialog windows FIRST (layer descending),
     * then rootInActiveWindow. Catches main Porter, Dual-App clones, AND overlays on Home Screen!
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
                    if (isIgnoredPackage(pkg)) {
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
            if (!isIgnoredPackage(pkg)) {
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
                // 0ms ZERO-OVERHEAD DISPATCH: fire pre-built 22ms atomic swipe FIRST,
                // do sound/prefs/logging AFTER Binder IPC!
                lastNonMatchSig = 0
                swipeTryIndex = 1
                verifyActiveSig = sig
                verifyTriesLeft = VERIFY_MAX_TRIES - 1
                val dispatched = dispatchAtomicSwipe(
                    variant = 0,
                    acceptNodeY = snap.acceptNodeY,
                    acceptNodeLeft = snap.acceptNodeLeft,
                    acceptNodeRight = snap.acceptNodeRight,
                    isRetry = false
                )
                handler.post {
                    setStatus("ORDER ACCEPTED")
                    recordDiagnostic("$source ACCEPT (${snap.scanMs}ms scan, 22ms swipe=$dispatched) · ${result.reason}")
                    if (dispatched) {
                        AreaPrefs.incrementOrdersAcceptedCount(applicationContext)
                        SoundPlayer.playOrderSound(applicationContext)
                    } else {
                        handler.postDelayed(verifyRunnable, 5L)
                    }
                }
                dispatched
            }

            AreaPrefs.Decision.REJECT,
            AreaPrefs.Decision.NON_MATCH -> {
                if (sig != lastNonMatchSig) {
                    lastNonMatchSig = sig
                    lastNonMatchFirstSeenAt = nowUp
                    lastNonMatchEvaluatedAt = nowUp
                    turboUntilUptime = maxOf(turboUntilUptime, nowUp + 400L)
                    return false
                }
                lastNonMatchEvaluatedAt = nowUp
                if (nowUp - lastNonMatchFirstSeenAt < NON_MATCH_CONFIRM_MS) {
                    return false
                }
                lastRejectedSig = sig
                lastRejectedAtUptime = nowUp
                setStatus("READY")
                handler.post { recordDiagnostic("$source SKIP: ${result.reason} (${snap.scanMs}ms)") }
                false
            }
        }
    }

    /**
     * Dispatches a SINGLE ATOMIC pre-built GestureDescription (22ms Shot #0, zero IPC chaining gap!).
     */
    private fun dispatchAtomicSwipe(
        variant: Int,
        acceptNodeY: Float,
        acceptNodeLeft: Int,
        acceptNodeRight: Int,
        isRetry: Boolean
    ): Boolean {
        if (swipeInFlight) return false
        if (!refreshCachedCapabilities()) {
            handler.post { recordDiagnostic("FAIL: Gesture permission OFF (Accessibility OFF/ON karein)") }
            return false
        }

        val v = variant.coerceIn(0, 3)
        val durationMs = SWIPE_DURATIONS_MS[v]
        val gesture = obtainAtomicGesture(v, acceptNodeY, acceptNodeLeft, acceptNodeRight) ?: return false
        swipeInFlight = true

        val callback = object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                swipeInFlight = false
                if (verifyTriesLeft > 0) {
                    handler.removeCallbacks(verifyRunnable)
                    handler.postDelayed(verifyRunnable, VERIFY_AFTER_SWIPE_MS)
                }
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                swipeInFlight = false
                if (!isRetry) {
                    handler.postAtFrontOfQueue {
                        dispatchAtomicSwipe((v + 1) % 4, acceptNodeY, acceptNodeLeft, acceptNodeRight, isRetry = true)
                    }
                } else if (verifyTriesLeft > 0) {
                    handler.removeCallbacks(verifyRunnable)
                    handler.postDelayed(verifyRunnable, VERIFY_AFTER_SWIPE_MS)
                }
            }
        }

        val ok = try {
            dispatchGesture(gesture, callback, null)
        } catch (_: Throwable) {
            swipeInFlight = false
            false
        }

        if (ok) {
            SwipeIndicator.animateSwipe(durationMs)
        } else if (RootShell.isRootAvailable()) {
            val z = SwipeZone.get(applicationContext)
            if (z != null) {
                Thread({
                    RootShell.swipe(z.startX, z.y, z.endX, durationMs)
                }, "SwiftGate-RootSwipe").apply { isDaemon = true; start() }
            }
        }
        return ok
    }

    private fun obtainAtomicGesture(
        variant: Int,
        acceptNodeY: Float,
        acceptNodeLeft: Int,
        acceptNodeRight: Int
    ): GestureDescription? {
        val zone = SwipeZone.get(applicationContext)
        val (w, h) = SwipeZone.getScreenDimensions(applicationContext)
        if (zone != null) {
            val bandOk = acceptNodeY <= 0f ||
                SwipeZone.isManualLocked(applicationContext) ||
                abs(zone.y - acceptNodeY) <= h * 0.16f
            if (bandOk) {
                rebuildCachedGestureIfNeeded()
                cachedGestures[variant]?.let { return it }
            }
        }

        val sx = if (acceptNodeRight - acceptNodeLeft > 220) {
            (acceptNodeLeft + 52f).coerceIn(w * 0.08f, w * 0.25f)
        } else {
            w * 0.15f
        }
        val ex = if (acceptNodeRight - acceptNodeLeft > 220) {
            (acceptNodeRight + 75f).coerceIn(w * 0.82f, w - 2f)
        } else {
            (w * 0.96f).coerceAtMost(w - 2f)
        }
        val sy = (if (acceptNodeY > 0f) acceptNodeY else h * 0.52f).let {
            (it + SWIPE_Y_OFFSETS_PX[variant]).coerceIn(4f, h - 4f)
        }
        val path = Path().apply {
            moveTo(sx, sy)
            lineTo(ex, sy)
        }
        return GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, SWIPE_DURATIONS_MS[variant]))
            .build()
    }

    fun rebuildCachedGestureIfNeeded() {
        val zone = SwipeZone.get(applicationContext) ?: return
        val (w, h) = SwipeZone.getScreenDimensions(applicationContext)
        val key = "${zone.startX.toInt()}:${zone.endX.toInt()}:${zone.y.toInt()}:${w}x$h:22"
        if (key == cachedGestureKey && cachedGestures[0] != null) return

        val maxX = (w - 2).toFloat()
        val maxY = (h - 2).toFloat()
        val sx = zone.startX.coerceIn(4f, maxX - 100f)
        val ex = (zone.endX + 75f).coerceIn(sx + 100f, maxX)
        val arr = arrayOfNulls<GestureDescription>(4)
        for (i in 0 until 4) {
            val y = (zone.y + SWIPE_Y_OFFSETS_PX[i]).coerceIn(4f, maxY)
            val path = Path().apply {
                moveTo(sx, y)
                lineTo(ex, y)
            }
            arr[i] = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, SWIPE_DURATIONS_MS[i]))
                .build()
        }
        cachedGestures = arr
        cachedGestureKey = key
    }

    fun testSwipeNow(): Boolean {
        return dispatchAtomicSwipe(variant = 0, acceptNodeY = -1f, acceptNodeLeft = 0, acceptNodeRight = 0, isRetry = true)
    }

    private fun maybeRunOcrFallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (ocrBusy || swipeInFlight || verifyTriesLeft > 0) return
        if (AreaPrefs.isPaused(applicationContext)) return
        if (!LicenseManager.isActive(applicationContext)) return
        if (!PermissionManager.isEverythingReadyFast(applicationContext)) return
        if (powerManager?.isInteractive == false) return

        val nowUp = SystemClock.uptimeMillis()
        // Only skip OCR when an actual ORDER tree was seen recently (NOT Home Screen launcher!)
        if (nowUp - lastOrderTreeSeenAtUptime < 350L) return
        if (nowUp - lastOcrAtUptime < OCR_FALLBACK_INTERVAL_MS) return

        ocrBusy = true
        lastOcrAtUptime = nowUp
        ScreenOcrScanner.capture(this) { res, err ->
            if (res == null) {
                ocrBusy = false
                if (err != null && !err.contains("error 3")) {
                    handler.post { recordDiagnostic("OCR: $err") }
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
