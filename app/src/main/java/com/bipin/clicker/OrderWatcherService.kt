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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * ZERO-DELAY Auto-Accept AccessibilityService for Porter Partner (including Dual/Cloned apps!).
 *
 * Key performance & reliability optimizations:
 * 1) Dual-App / Cloned Porter Partner popups appear over the Home Screen launcher ->
 *    Scans ALL top-most overlay windows layer-descending FIRST, then rootInActiveWindow.
 * 2) 0ms action dispatch + smooth natural 20ms–25ms GestureDuration (22ms primary default):
 *    Single atomic curved StrokeDescription (startTime=0ms) delivers smooth ACTION_MOVE
 *    samples across 60Hz–120Hz displays so Porter reliably accepts on Shot #0:
 *    Shot #0: 22ms primary (subtle natural arc, zero allocation, zero Binder gap!)
 *    Shot #1: 24ms (-4px Y nudge)
 *    Shot #2: 20ms (+4px Y nudge)
 *    Shot #3: 25ms (-2px Y nudge)
 * 3) Filtered Node Search via `findAccessibilityNodeInfosByViewId()` with safe full-tree fallback:
 *    Never locks out an order if cached View IDs only capture partial text (e.g. Pickup without Drop).
 * 4) Background Coroutines on `Dispatchers.Default` with rescan-on-busy queue & swipe deadline guard
 *    so system banners (e.g. Low Battery heads-up) or mid-animation frames never stall an order.
 */
class OrderWatcherService : AccessibilityService() {

    companion object {
        private const val CHANNEL_ID = "bipin_clicker_status"
        private const val NOTIFICATION_ID = 501
        private const val PREF_VIEW_ID_CACHE = "clicker_view_id_cache"
        private const val KEY_ACCEPT_VIEW_IDS = "accept_view_ids"
        private const val KEY_ORDER_TEXT_VIEW_IDS = "order_text_view_ids"
        private const val MAX_CACHED_VIEW_IDS = 12

        // 0ms action & ultra-fast reliability constants
        private const val DUPLICATE_EVENT_GUARD_MS = 0L
        private const val TREE_WATCH_IDLE_MS = 5L
        private const val TREE_WATCH_TURBO_MS = 2L
        private const val MAX_TREE_NODES = 500
        private const val MAX_TREE_DEPTH = 28
        private const val VERIFY_AFTER_SWIPE_MS = 8L
        private const val VERIFY_MAX_TRIES = 12
        private const val NON_MATCH_CONFIRM_MS = 0L
        private const val REJECT_COOLDOWN_MS = 300L
        private const val SWIPE_CALLBACK_TIMEOUT_PAD_MS = 55L
        private const val OCR_FALLBACK_INTERVAL_MS = 180L
        private const val UPDATE_POLL_INTERVAL_MS = 30_000L
        private const val HEARTBEAT_INTERVAL_MS = 60_000L

        // Smooth natural swipe duration bounds strictly 20ms–25ms (22ms primary default)
        private const val MIN_SWIPE_DURATION_MS = 20L
        private const val MAX_SWIPE_DURATION_MS = 25L
        private const val PRIMARY_SWIPE_DURATION_MS = 22L
        private val SWIPE_DURATIONS_MS = longArrayOf(PRIMARY_SWIPE_DURATION_MS, 24L, 20L, 25L)
        private val SWIPE_Y_OFFSETS_PX = floatArrayOf(0f, -4f, 4f, -2f)
        private val SWIPE_ARC_OFFSETS_PX = floatArrayOf(-2.5f, 2.0f, -1.8f, 2.8f)

        private fun clampSwipeDuration(durationMs: Long): Long =
            durationMs.coerceIn(MIN_SWIPE_DURATION_MS, MAX_SWIPE_DURATION_MS)

        // Pre-compiled regexes (zero allocation inside hot loop)
        private val ACCEPT_IN_CUTOFF_RE = Regex("accept\\s*in\\s*\\d+\\s*s?", RegexOption.IGNORE_CASE)
        private val ACCEPT_WORD_RE = Regex(
            "(accept(\\s+in\\s*\\d+\\s*s?|\\s+order|\\s+now)?|slide\\s+to\\s+accept|take\\s+order|स्वीकार)",
            RegexOption.IGNORE_CASE
        )
        private val KM_HEADER_RE = Regex("\\(\\s*\\d+(?:[.,]\\d+)?\\s*(?:km|m)\\s*\\)", RegexOption.IGNORE_CASE)
        private val PICKUP_HINT_RE = Regex("\\bpick[\\s-]*up\\b", RegexOption.IGNORE_CASE)
        private val DROP_HINT_RE = Regex("\\bdrop(?:[\\s-]*off)?\\b", RegexOption.IGNORE_CASE)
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

    private class ScanScratch {
        val textBuf = StringBuilder(1536)
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>(96)
        val rect = Rect()
    }

    private data class ScanSnapshot(
        val text: String,
        val acceptFound: Boolean,
        val looksLikeOrder: Boolean,
        val acceptNodeY: Float,
        val acceptNodeLeft: Int,
        val acceptNodeRight: Int,
        val scanMs: Long,
        val viaViewId: Boolean = false
    )

    private val handler = Handler(Looper.getMainLooper())

    // Background coroutine worker on Dispatchers.Default (never blocks Main UI Thread)
    private val serviceJob = SupervisorJob()
    private val workerScope = CoroutineScope(Dispatchers.Default + serviceJob)
    private var treeWatchJob: Job? = null
    private var verifyJob: Job? = null
    private val scanInProgress = AtomicBoolean(false)
    private val rescanRequested = AtomicBoolean(false)
    private val gestureLock = Any()

    // Thread-local scratch buffers: zero hot-path allocation + 100% thread-safe on Dispatchers.Default
    private val scanScratch = object : ThreadLocal<ScanScratch>() {
        override fun initialValue(): ScanScratch = ScanScratch()
    }

    // Cached View IDs for ultra-fast findAccessibilityNodeInfosByViewId() lookups
    private val acceptViewIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val orderTextViewIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val viewIdPersistScheduled = AtomicBoolean(false)

    // 4 pre-built atomic GestureDescription objects (ZERO allocation at order time!)
    @Volatile private var cachedGestures: Array<GestureDescription?> = arrayOfNulls(4)
    @Volatile private var cachedGestureKey: String = ""
    @Volatile private var canPerformGesturesCached = true
    @Volatile private var lastCapCheckAt = 0L

    // Hot-path state
    @Volatile private var lastEventAtUptime = 0L
    @Volatile private var swipeInFlight = false
    @Volatile private var swipeInFlightUntilUptime = 0L
    @Volatile private var swipeTryIndex = 0
    @Volatile private var verifyTriesLeft = 0
    @Volatile private var verifyActiveSig = 0
    @Volatile private var lastRejectedSig = 0
    @Volatile private var lastRejectedAtUptime = 0L
    @Volatile private var lastOrderTreeSeenAtUptime = 0L
    @Volatile private var lastStatusCached = ""
    @Volatile private var turboUntilUptime = 0L

    // Fallback OCR state
    @Volatile private var ocrBusy = false
    @Volatile private var lastOcrAtUptime = 0L

    private val powerManager: PowerManager? by lazy { getSystemService(PowerManager::class.java) }

    private fun isSwipeLocked(nowUp: Long = SystemClock.uptimeMillis()): Boolean {
        if (!swipeInFlight) return false
        if (nowUp >= swipeInFlightUntilUptime) {
            swipeInFlight = false
            return false
        }
        return true
    }

    // Background 5ms tree-only watchdog (2ms turbo) running on Dispatchers.Default
    private fun startTreeWatchLoop() {
        treeWatchJob?.cancel()
        treeWatchJob = workerScope.launch {
            while (isActive) {
                var nextDelay = TREE_WATCH_IDLE_MS
                try {
                    if (powerManager?.isInteractive == false) {
                        nextDelay = 300L
                    } else {
                        val app = applicationContext
                        if (AreaPrefs.isPaused(app) ||
                            !LicenseManager.isActive(app) ||
                            !PermissionManager.isEverythingReadyFast(app) ||
                            UpdateManager.isBlocked(app) ||
                            UpdateManager.isRemoteKilled(app)
                        ) {
                            nextDelay = 200L
                        } else {
                            val nowUp = SystemClock.uptimeMillis()
                            if (!isSwipeLocked(nowUp) && verifyTriesLeft <= 0) {
                                scanWindowsFast(nowUp)
                            }
                            nextDelay = if (nowUp < turboUntilUptime) TREE_WATCH_TURBO_MS else TREE_WATCH_IDLE_MS
                        }
                    }
                } catch (_: Throwable) {
                    nextDelay = 12L
                }
                delay(nextDelay)
            }
        }
    }

    private fun scheduleVerify(delayMs: Long) {
        verifyJob?.cancel()
        verifyJob = workerScope.launch {
            if (delayMs > 0L) delay(delayMs)
            runVerifyStep()
        }
    }

    private fun runVerifyStep() {
        if (AreaPrefs.isPaused(applicationContext) || !LicenseManager.isActive(applicationContext)) {
            verifyTriesLeft = 0
            return
        }
        if (isSwipeLocked()) {
            scheduleVerify(4L)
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
            handleOrderSnapshot(snap, nowUp, source = if (snap.viaViewId) "ID" else "TREE")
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
        val dur = clampSwipeDuration(SWIPE_DURATIONS_MS[variant])
        handler.post {
            recordDiagnostic("RETRY #${VERIFY_MAX_TRIES - verifyTriesLeft} ${dur}ms ok=$ok")
        }
        if (!ok) {
            scheduleVerify(6L)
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
        loadCachedViewIds()
        SwipeZone.ensureAutoCalibrated(applicationContext)
        AreaPrefs.prewarm(applicationContext)
        NetOffPrefs.prewarm(applicationContext)
        refreshCachedCapabilities(force = true)
        rebuildCachedGestureIfNeeded()

        workerScope.launch {
            runCatching { ScreenOcrScanner.warmUp() }
            runCatching { LocationRepository.loadVerifiedCities(applicationContext) }
            runCatching { LocationRepository.loadZonePins(applicationContext) }
        }

        showOngoingNotification("SwiftGate READY — 0ms / ${PRIMARY_SWIPE_DURATION_MS}ms active")
        setStatus(
            when {
                UpdateManager.isBlocked(applicationContext) -> "UPDATE REQUIRED"
                AreaPrefs.isPaused(applicationContext) -> "PAUSED"
                PermissionManager.isEverythingReady(applicationContext) -> "READY"
                else -> "PAUSED"
            }
        )

        startTreeWatchLoop()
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
        if (DUPLICATE_EVENT_GUARD_MS > 0L && nowUp - lastEventAtUptime < DUPLICATE_EVENT_GUARD_MS) return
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

        if (evType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || evType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            turboUntilUptime = maxOf(turboUntilUptime, nowUp + 800L)
        }

        // Offload screen reading & evaluation to Dispatchers.Default with 0ms rescan queue
        workerScope.launch {
            scanWindowsFast(nowUp)
        }
    }

    private fun scanWindowsFast(nowUp: Long): Boolean {
        if (!scanInProgress.compareAndSet(false, true)) {
            rescanRequested.set(true)
            return false
        }
        var acted = false
        try {
            var passes = 0
            do {
                rescanRequested.set(false)
                val passNow = if (passes == 0) nowUp else SystemClock.uptimeMillis()
                acted = scanWindowsPass(passNow, forceFullTree = false)
                passes++
            } while (!acted && rescanRequested.get() && passes < 3)
        } finally {
            scanInProgress.set(false)
        }
        return acted
    }

    private fun scanWindowsPass(nowUp: Long, forceFullTree: Boolean): Boolean {
        val snap = collectBestWindowSnapshot(forceFullTree) ?: return false
        if (snap.looksLikeOrder) {
            lastOrderTreeSeenAtUptime = nowUp
        }

        if (DISQUALIFY_SCREEN_RE.containsMatchIn(snap.text)) return false

        if (!snap.acceptFound) {
            if (snap.looksLikeOrder) {
                turboUntilUptime = maxOf(turboUntilUptime, nowUp + 600L)
            }
            return false
        }

        val acted = handleOrderSnapshot(snap, nowUp, source = if (snap.viaViewId) "ID" else "TREE")
        // If cached View IDs returned a non-matching (possibly partial) snapshot,
        // verify immediately against the FULL tree on the very same tick (0ms penalty).
        if (!acted && snap.viaViewId && !forceFullTree) {
            val fullSnap = collectBestWindowSnapshot(forceFullTree = true) ?: return false
            if (fullSnap.looksLikeOrder) {
                lastOrderTreeSeenAtUptime = nowUp
            }
            if (DISQUALIFY_SCREEN_RE.containsMatchIn(fullSnap.text) || !fullSnap.acceptFound) return false
            return handleOrderSnapshot(fullSnap, nowUp, source = "TREE")
        }
        return acted
    }

    /**
     * Scans ALL non-ignored top-most overlay/dialog windows FIRST (layer descending),
     * then rootInActiveWindow. Catches main Porter, Dual-App clones, AND overlays on Home Screen!
     */
    private fun collectBestWindowSnapshot(forceFullTree: Boolean = false): ScanSnapshot? {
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
                    val snap = scanRootWithIdFilter(root, pkg, t0, forceFullTree)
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
                val snap = scanRootWithIdFilter(activeRoot, pkg, t0, forceFullTree)
                if (snap != null) {
                    if (snap.acceptFound || fallbackSnap == null) return snap
                }
            } else {
                recycleSafe(activeRoot)
            }
        }
        return fallbackSnap
    }

    /**
     * Filtered View ID fast path: queries only cached Accept & order-text View IDs via
     * `findAccessibilityNodeInfosByViewId()` (~10x faster than scanning the entire screen tree).
     * Automatically falls back to iterative DFS (and learns new IDs) if IDs are incomplete,
     * not cached yet, or if the target app updated its resource IDs.
     */
    private fun scanRootWithIdFilter(
        root: AccessibilityNodeInfo,
        rootPkg: String?,
        t0Ms: Long,
        forceFullTree: Boolean = false
    ): ScanSnapshot? {
        val scratch = scanScratch.get() ?: ScanScratch()
        if (!forceFullTree) {
            val fastSnap = tryFindOrderByViewId(root, rootPkg, t0Ms, scratch)
            if (fastSnap != null) {
                recycleSafe(root)
                return fastSnap
            }
        }
        return scanRootIterative(root, t0Ms, scratch)
    }

    private fun tryFindOrderByViewId(
        root: AccessibilityNodeInfo,
        rootPkg: String?,
        t0Ms: Long,
        scratch: ScanScratch
    ): ScanSnapshot? {
        if (acceptViewIds.isEmpty() || orderTextViewIds.isEmpty()) return null

        var acceptFound = false
        var acceptBoundsLeft = 0
        var acceptBoundsRight = 0
        var acceptBoundsCenterY = 0f
        var hasAcceptBounds = false

        for (viewId in acceptViewIds) {
            if (!viewIdMatchesPackage(viewId, rootPkg)) continue
            val nodes = try {
                root.findAccessibilityNodeInfosByViewId(viewId)
            } catch (_: Throwable) {
                continue
            }
            if (nodes.isNullOrEmpty()) continue
            for (node in nodes) {
                if (!acceptFound) {
                    val txt = node.text
                    val desc = node.contentDescription
                    val matchesAccept =
                        (!txt.isNullOrBlank() && ACCEPT_WORD_RE.containsMatchIn(txt) && !NON_ACCEPT_NODE_RE.containsMatchIn(txt)) ||
                            (!desc.isNullOrBlank() && ACCEPT_WORD_RE.containsMatchIn(desc) && !NON_ACCEPT_NODE_RE.containsMatchIn(desc))
                    if (matchesAccept) {
                        acceptFound = true
                        if (captureBounds(node, scratch.rect)) {
                            acceptBoundsLeft = scratch.rect.left
                            acceptBoundsRight = scratch.rect.right
                            acceptBoundsCenterY = scratch.rect.exactCenterY()
                            hasAcceptBounds = true
                        }
                    }
                }
                recycleSafe(node)
            }
            if (acceptFound) break
        }

        if (!acceptFound) return null

        val buf = scratch.textBuf
        buf.setLength(0)
        var kmHeaders = 0

        for (viewId in orderTextViewIds) {
            if (!viewIdMatchesPackage(viewId, rootPkg)) continue
            val nodes = try {
                root.findAccessibilityNodeInfosByViewId(viewId)
            } catch (_: Throwable) {
                continue
            }
            if (nodes.isNullOrEmpty()) continue
            for (node in nodes) {
                val txt = node.text
                val desc = node.contentDescription
                if (!txt.isNullOrBlank()) {
                    if (buf.isNotEmpty()) buf.append(" | ")
                    buf.append(txt)
                    if (KM_HEADER_RE.containsMatchIn(txt)) kmHeaders++
                } else if (!desc.isNullOrBlank()) {
                    if (buf.isNotEmpty()) buf.append(" | ")
                    buf.append(desc)
                    if (KM_HEADER_RE.containsMatchIn(desc)) kmHeaders++
                }
                recycleSafe(node)
            }
        }

        if (buf.isEmpty()) return null
        val text = buf.toString()
        val hasBothLegs = kmHeaders >= 2 ||
            (PICKUP_HINT_RE.containsMatchIn(text) && DROP_HINT_RE.containsMatchIn(text))
        if (!hasBothLegs) {
            return null
        }

        val elapsed = SystemClock.elapsedRealtime() - t0Ms
        return ScanSnapshot(
            text = text,
            acceptFound = true,
            looksLikeOrder = true,
            acceptNodeY = if (hasAcceptBounds) acceptBoundsCenterY else -1f,
            acceptNodeLeft = acceptBoundsLeft,
            acceptNodeRight = acceptBoundsRight,
            scanMs = elapsed,
            viaViewId = true
        )
    }

    private fun viewIdMatchesPackage(viewId: String, rootPkg: String?): Boolean {
        if (rootPkg.isNullOrBlank()) return true
        val colonIdx = viewId.indexOf(':')
        if (colonIdx <= 0) return true
        return viewId.regionMatches(0, rootPkg, 0, colonIdx, ignoreCase = false)
    }

    private fun loadCachedViewIds() {
        runCatching {
            val prefs = getSharedPreferences(PREF_VIEW_ID_CACHE, MODE_PRIVATE)
            prefs.getStringSet(KEY_ACCEPT_VIEW_IDS, emptySet())
                ?.filter { it.isNotBlank() && it.contains(":id/") }
                ?.take(MAX_CACHED_VIEW_IDS)
                ?.let { acceptViewIds.addAll(it) }
            prefs.getStringSet(KEY_ORDER_TEXT_VIEW_IDS, emptySet())
                ?.filter { it.isNotBlank() && it.contains(":id/") }
                ?.take(MAX_CACHED_VIEW_IDS)
                ?.let { orderTextViewIds.addAll(it) }
        }
    }

    private fun rememberViewId(target: MutableSet<String>, viewId: String?) {
        if (viewId.isNullOrBlank() || !viewId.contains(":id/")) return
        if (target.size >= MAX_CACHED_VIEW_IDS || !target.add(viewId)) return
        if (viewIdPersistScheduled.compareAndSet(false, true)) {
            workerScope.launch {
                try {
                    delay(1500L)
                    getSharedPreferences(PREF_VIEW_ID_CACHE, MODE_PRIVATE)
                        .edit()
                        .putStringSet(KEY_ACCEPT_VIEW_IDS, acceptViewIds.toSet())
                        .putStringSet(KEY_ORDER_TEXT_VIEW_IDS, orderTextViewIds.toSet())
                        .apply()
                } catch (_: Throwable) {
                } finally {
                    viewIdPersistScheduled.set(false)
                }
            }
        }
    }

    private fun scanRootIterative(
        root: AccessibilityNodeInfo,
        t0Ms: Long,
        scratch: ScanScratch = scanScratch.get() ?: ScanScratch()
    ): ScanSnapshot? {
        val treeTextBuf = scratch.textBuf
        val scanStack = scratch.stack
        val rect = scratch.rect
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

            var isOrderTextNode = false

            if (!txt.isNullOrBlank()) {
                if (treeTextBuf.isNotEmpty()) treeTextBuf.append(" | ")
                treeTextBuf.append(txt)
                if (KM_HEADER_RE.containsMatchIn(txt)) {
                    kmHeaders++
                    isOrderTextNode = true
                } else if (ORDER_HINT_RE.containsMatchIn(txt)) {
                    isOrderTextNode = true
                }
                if (!acceptFound && ACCEPT_WORD_RE.containsMatchIn(txt) && !NON_ACCEPT_NODE_RE.containsMatchIn(txt)) {
                    acceptFound = true
                    rememberViewId(acceptViewIds, node.viewIdResourceName)
                    if (captureBounds(node, rect)) {
                        acceptBoundsLeft = rect.left
                        acceptBoundsRight = rect.right
                        acceptBoundsCenterY = rect.exactCenterY()
                        hasAcceptBounds = true
                    }
                }
            }
            if (!desc.isNullOrBlank() && (txt == null || desc.toString() != txt.toString())) {
                if (treeTextBuf.isNotEmpty()) treeTextBuf.append(" | ")
                treeTextBuf.append(desc)
                if (KM_HEADER_RE.containsMatchIn(desc)) {
                    kmHeaders++
                    isOrderTextNode = true
                } else if (ORDER_HINT_RE.containsMatchIn(desc)) {
                    isOrderTextNode = true
                }
                if (!acceptFound && ACCEPT_WORD_RE.containsMatchIn(desc) && !NON_ACCEPT_NODE_RE.containsMatchIn(desc)) {
                    acceptFound = true
                    rememberViewId(acceptViewIds, node.viewIdResourceName)
                    if (!hasAcceptBounds && captureBounds(node, rect)) {
                        acceptBoundsLeft = rect.left
                        acceptBoundsRight = rect.right
                        acceptBoundsCenterY = rect.exactCenterY()
                        hasAcceptBounds = true
                    }
                }
            }
            if (isOrderTextNode) {
                rememberViewId(orderTextViewIds, node.viewIdResourceName)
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
            scanMs = elapsed,
            viaViewId = false
        )
    }

    private fun hasCompleteOrderLegs(text: String): Boolean {
        val kmCount = KM_HEADER_RE.findAll(text).take(2).count()
        if (kmCount >= 2) return true
        return PICKUP_HINT_RE.containsMatchIn(text) && DROP_HINT_RE.containsMatchIn(text)
    }

    private fun handleOrderSnapshot(snap: ScanSnapshot, nowUp: Long, source: String): Boolean {
        val sig = computeOrderSignature(snap.text)

        if (verifyTriesLeft > 0 && sig == verifyActiveSig) {
            return true
        }
        if (sig == lastRejectedSig && nowUp - lastRejectedAtUptime < REJECT_COOLDOWN_MS) {
            return false
        }

        val result = AreaPrefs.evaluateScreenText(applicationContext, snap.text)

        return when (result.decision) {
            AreaPrefs.Decision.ACCEPT -> {
                // 0ms ZERO-OVERHEAD DISPATCH: fire pre-built 22ms curved atomic swipe FIRST,
                // do sound/prefs/logging AFTER Binder IPC!
                lastRejectedSig = 0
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
                    recordDiagnostic("$source ACCEPT (${snap.scanMs}ms scan, 0ms act, ${PRIMARY_SWIPE_DURATION_MS}ms swipe=$dispatched) · ${result.reason}")
                    if (dispatched) {
                        AreaPrefs.incrementOrdersAcceptedCount(applicationContext)
                        SoundPlayer.playOrderSound(applicationContext)
                    } else {
                        scheduleVerify(5L)
                    }
                }
                dispatched
            }

            AreaPrefs.Decision.REJECT,
            AreaPrefs.Decision.NON_MATCH -> {
                // Never lock out incomplete mid-animation cards or partial View-ID fast-path scans!
                val isComplete = hasCompleteOrderLegs(snap.text)
                if (!isComplete || source == "ID" || NON_MATCH_CONFIRM_MS > 0L) {
                    turboUntilUptime = maxOf(turboUntilUptime, nowUp + 600L)
                    if (!isComplete || source == "ID") return false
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
     * Dispatches a SINGLE ATOMIC pre-built GestureDescription (22ms Shot #0, strictly 20–25ms).
     */
    private fun dispatchAtomicSwipe(
        variant: Int,
        acceptNodeY: Float,
        acceptNodeLeft: Int,
        acceptNodeRight: Int,
        isRetry: Boolean
    ): Boolean {
        val nowUp = SystemClock.uptimeMillis()
        if (isSwipeLocked(nowUp)) return false
        if (!refreshCachedCapabilities()) {
            handler.post { recordDiagnostic("FAIL: Gesture permission OFF (Accessibility OFF/ON karein)") }
            return false
        }

        val v = variant.coerceIn(0, 3)
        val durationMs = clampSwipeDuration(SWIPE_DURATIONS_MS[v])
        val gesture = obtainAtomicGesture(v, acceptNodeY, acceptNodeLeft, acceptNodeRight) ?: return false
        swipeInFlight = true
        swipeInFlightUntilUptime = nowUp + durationMs + SWIPE_CALLBACK_TIMEOUT_PAD_MS

        val callback = object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                swipeInFlight = false
                swipeInFlightUntilUptime = 0L
                if (verifyTriesLeft > 0) {
                    scheduleVerify(VERIFY_AFTER_SWIPE_MS)
                }
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                swipeInFlight = false
                swipeInFlightUntilUptime = 0L
                if (!isRetry) {
                    workerScope.launch {
                        dispatchAtomicSwipe((v + 1) % 4, acceptNodeY, acceptNodeLeft, acceptNodeRight, isRetry = true)
                    }
                } else if (verifyTriesLeft > 0) {
                    scheduleVerify(VERIFY_AFTER_SWIPE_MS)
                }
            }
        }

        val ok = try {
            dispatchGesture(gesture, callback, handler)
        } catch (_: Throwable) {
            swipeInFlight = false
            swipeInFlightUntilUptime = 0L
            false
        }

        if (ok) {
            handler.post { SwipeIndicator.animateSwipe(durationMs) }
        } else {
            swipeInFlight = false
            swipeInFlightUntilUptime = 0L
            if (RootShell.isRootAvailable()) {
                val z = SwipeZone.get(applicationContext)
                if (z != null) {
                    workerScope.launch {
                        RootShell.swipe(z.startX, z.y, z.endX, durationMs)
                    }
                }
            }
        }
        return ok
    }

    /**
     * Smooth single-stroke natural curved path (startTime=0ms, total duration 20–25ms).
     * Subtle micro-arc gives realistic ACTION_MOVE sampling so Porter registers the slide
     * reliably on the very first shot without any start delay.
     */
    private fun buildNaturalSwipePath(sx: Float, sy: Float, ex: Float, variant: Int, maxY: Float): Path {
        val midX = sx + (ex - sx) * 0.52f
        val arcY = (sy + SWIPE_ARC_OFFSETS_PX[variant]).coerceIn(4f, maxY)
        val endY = (sy + SWIPE_ARC_OFFSETS_PX[variant] * 0.25f).coerceIn(4f, maxY)
        return Path().apply {
            moveTo(sx, sy)
            quadTo(midX, arcY, ex, endY)
        }
    }

    private fun obtainAtomicGesture(
        variant: Int,
        acceptNodeY: Float,
        acceptNodeLeft: Int,
        acceptNodeRight: Int
    ): GestureDescription? {
        val zone = SwipeZone.get(applicationContext)
        val (w, h) = SwipeZone.getScreenDimensions(applicationContext)
        val maxX = (w - 2).toFloat()
        val maxY = (h - 2).toFloat()
        if (zone != null) {
            val bandOk = acceptNodeY <= 0f ||
                SwipeZone.isManualLocked(applicationContext) ||
                abs(zone.y - acceptNodeY) <= h * 0.16f
            if (bandOk) {
                rebuildCachedGestureIfNeeded()
                cachedGestures[variant]?.let { return it }
            }
        }

        // Only trust node X bounds when the node truly spans the full slider pill (not centered text)
        val looksLikeFullPill = acceptNodeLeft <= w * 0.22f && acceptNodeRight >= w * 0.72f
        val sx = if (looksLikeFullPill) {
            (acceptNodeLeft + 52f).coerceIn(w * 0.08f, w * 0.22f)
        } else {
            w * 0.145f
        }
        val ex = if (looksLikeFullPill) {
            (acceptNodeRight + 75f).coerceIn(w * 0.85f, maxX)
        } else {
            (w * 0.96f).coerceAtMost(maxX)
        }
        val sy = (if (acceptNodeY > 0f) acceptNodeY else h * 0.52f).let {
            (it + SWIPE_Y_OFFSETS_PX[variant]).coerceIn(4f, maxY)
        }
        val path = buildNaturalSwipePath(sx, sy, ex, variant, maxY)
        val durationMs = clampSwipeDuration(SWIPE_DURATIONS_MS[variant])
        return GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
            .build()
    }

    fun rebuildCachedGestureIfNeeded() {
        val zone = SwipeZone.get(applicationContext) ?: return
        val (w, h) = SwipeZone.getScreenDimensions(applicationContext)
        val key = "${zone.startX.toInt()}:${zone.endX.toInt()}:${zone.y.toInt()}:${w}x$h:$PRIMARY_SWIPE_DURATION_MS"
        if (key == cachedGestureKey && cachedGestures[0] != null) return

        synchronized(gestureLock) {
            if (key == cachedGestureKey && cachedGestures[0] != null) return
            val maxX = (w - 2).toFloat()
            val maxY = (h - 2).toFloat()
            val sx = zone.startX.coerceIn(4f, maxX - 100f)
            val ex = (zone.endX + 75f).coerceIn(sx + 100f, maxX)
            val arr = arrayOfNulls<GestureDescription>(4)
            for (i in 0 until 4) {
                val y = (zone.y + SWIPE_Y_OFFSETS_PX[i]).coerceIn(4f, maxY)
                val path = buildNaturalSwipePath(sx, y, ex, i, maxY)
                val durationMs = clampSwipeDuration(SWIPE_DURATIONS_MS[i])
                arr[i] = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
                    .build()
            }
            cachedGestures = arr
            cachedGestureKey = key
        }
    }

    fun testSwipeNow(): Boolean {
        return dispatchAtomicSwipe(variant = 0, acceptNodeY = -1f, acceptNodeLeft = 0, acceptNodeRight = 0, isRetry = true)
    }

    private fun maybeRunOcrFallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (ocrBusy || isSwipeLocked() || verifyTriesLeft > 0) return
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
            workerScope.launch {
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
                        handleOrderSnapshot(snap, SystemClock.uptimeMillis(), source = "OCR")
                    }
                } finally {
                    runCatching { res.bitmap.recycle() }
                    ocrBusy = false
                }
            }
        }
    }

    private fun computeOrderSignature(rawText: String): Int =
        ACCEPT_IN_CUTOFF_RE.replace(rawText, "accept").hashCode()

    private fun captureBounds(node: AccessibilityNodeInfo, outRect: Rect): Boolean {
        return try {
            outRect.setEmpty()
            node.getBoundsInScreen(outRect)
            !outRect.isEmpty && outRect.width() > 0 && outRect.height() > 0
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
        treeWatchJob?.cancel()
        verifyJob?.cancel()
        workerScope.cancel()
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
