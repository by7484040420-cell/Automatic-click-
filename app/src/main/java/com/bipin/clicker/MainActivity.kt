package com.bipin.clicker

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.bipin.clicker.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var lastResumeSyncAt = 0L
    private var lastBubbleStartAt = 0L
    private var advancedExpanded = false

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            NetPulseVpnService.warmStart(this)
            val ok = NetPulseVpnService.pulse(this, 1000L, "TEST")
            Toast.makeText(
                this,
                if (ok) "TEST 1s Net-Off chalu!" else "Error: ${NetPulseVpnService.lastError}",
                Toast.LENGTH_SHORT
            ).show()
        } else {
            Toast.makeText(this, "VPN permission nahi mili", Toast.LENGTH_SHORT).show()
        }
        refreshNetOffCard()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        LicenseManager.markOwnUiOpening(2200L)
        super.onCreate(savedInstanceState)
        if (UpdateManager.enforceKillSwitchIfNeeded(this, this)) return
        if (UpdateManager.showBlockedNow(this)) {
            finish()
            return
        }
        if (!LicenseManager.isActive(this)) {
            startActivity(Intent(this, LicenseActivity::class.java))
            finish()
            return
        }
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        Thread {
            runCatching { LocationRepository.loadVerifiedCities(applicationContext) }
            runCatching { LocationRepository.loadZonePins(applicationContext) }
            runCatching { AreaPrefs.prewarm(applicationContext) }
            runCatching { NetOffPrefs.prewarm(applicationContext) }
        }.start()

        requestNotificationPermissionIfNeeded()

        binding.btnStartStop.setOnClickListener { toggleStartStop() }
        binding.btnPermissions.setOnClickListener {
            startActivity(Intent(this, PermissionSetupActivity::class.java))
        }
        binding.btnLicense.setOnClickListener {
            startActivity(Intent(this, LicenseActivity::class.java))
        }
        binding.btnUpdate.setOnClickListener {
            startActivity(Intent(this, UpdateActivity::class.java))
        }
        binding.btnSetArea.setOnClickListener {
            if (!PermissionManager.isEverythingReady(this)) {
                val missing = PermissionManager.missingSettingsList(this).joinToString(", ")
                Toast.makeText(
                    this,
                    "Pehle sabhi settings ON karein ($missing)",
                    Toast.LENGTH_LONG
                ).show()
                startActivity(Intent(this, PermissionSetupActivity::class.java))
                return@setOnClickListener
            }
            startActivity(Intent(this, AreaPreferenceActivity::class.java))
        }
        binding.btnFloatingBubble.setOnClickListener { toggleFloatingBubble() }
        binding.btnSwipeZone.setOnClickListener { openSwipeZoneEditor() }
        binding.btnSwipeZone.setOnLongClickListener {
            autoFixSwipeZone()
            true
        }
        binding.btnWhatsappHelp.setOnClickListener {
            LicenseManager.openWhatsAppSupport(this, isHelp = true)
        }

        // Net-Off (VPN) card controls
        binding.swNetOffEnabled.setOnCheckedChangeListener { _, checked ->
            NetOffPrefs.setEnabled(this, checked)
            if (checked && VpnService.prepare(this) == null) {
                NetPulseVpnService.warmStart(this)
            }
            refreshNetOffCard()
        }
        binding.swNonMatchNetOff.setOnCheckedChangeListener { _, checked ->
            NetOffPrefs.setTriggerOnNonMatch(this, checked)
        }
        binding.btnModeAll.setOnClickListener {
            NetOffPrefs.setMode(this, NetOffPrefs.MODE_ALL)
            refreshNetOffCard()
        }
        binding.btnModeSelected.setOnClickListener {
            NetOffPrefs.setMode(this, NetOffPrefs.MODE_SELECTED)
            refreshNetOffCard()
        }
        binding.btnPickApps.setOnClickListener { showAppPickerDialog() }

        binding.btnT05.setOnClickListener { setNetOffDuration(500L) }
        binding.btnT10.setOnClickListener { setNetOffDuration(1000L) }
        binding.btnT15.setOnClickListener { setNetOffDuration(1500L) }
        binding.btnT20.setOnClickListener { setNetOffDuration(2000L) }
        binding.btnT30.setOnClickListener { setNetOffDuration(3000L) }

        binding.btnTestNetOff.setOnClickListener { triggerTestNetOff() }

        // Advanced collapsible
        binding.btnToggleAdvanced.setOnClickListener {
            advancedExpanded = !advancedExpanded
            binding.advancedContainer.visibility = if (advancedExpanded) View.VISIBLE else View.GONE
            binding.btnToggleAdvanced.text = if (advancedExpanded) "Advanced Settings \u25B4" else "Advanced Settings \u25BE"
        }
        binding.swDebugOverlay.isChecked = NetOffPrefs.isDebugOverlayEnabled(this)
        binding.swDebugOverlay.setOnCheckedChangeListener { _, checked ->
            NetOffPrefs.setDebugOverlayEnabled(this, checked)
            Toast.makeText(
                this,
                if (checked) "Debug overlay ON" else "Debug overlay OFF",
                Toast.LENGTH_SHORT
            ).show()
        }
        binding.swSoundEnabled.isChecked = NetOffPrefs.isSoundEnabled(this)
        binding.swSoundEnabled.setOnCheckedChangeListener { _, checked ->
            NetOffPrefs.setSoundEnabled(this, checked)
        }
        binding.btnTestSwipe.setOnClickListener {
            val svc = OrderWatcherService.instance
            if (svc == null) {
                Toast.makeText(this, "Pehle Accessibility Service ON karein", Toast.LENGTH_SHORT).show()
            } else {
                val ok = svc.testSwipeNow()
                Toast.makeText(this, if (ok) "Test swipe bheja!" else "Swipe failed", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnTestSound.setOnClickListener {
            SoundPlayer.playOrderSound(this, force = true)
        }

        SwipeZone.ensureAutoCalibrated(this)
        if (NetOffPrefs.isEnabled(this) && VpnService.prepare(this) == null) {
            NetPulseVpnService.warmStart(this)
        }
    }

    override fun onResume() {
        LicenseManager.markOwnUiOpening(1800L)
        super.onResume()
        if (!::binding.isInitialized) return
        if (UpdateManager.enforceKillSwitchIfNeeded(this, this)) return
        if (UpdateManager.showBlockedNow(this)) return
        if (!LicenseManager.isActive(this)) {
            startActivity(Intent(this, LicenseActivity::class.java))
            finish()
            return
        }
        val accessibilityOn = PermissionManager.isAccessibilityServiceEnabled(this)
        val allReady = PermissionManager.isEverythingReady(this)
        val runningNow = allReady && !AreaPrefs.isPaused(this)
        val now = System.currentTimeMillis()
        UpdateManager.checkAndPrompt(this) {
            if (!isFinishing && !isDestroyed && UpdateManager.isBlocked(this)) {
                UpdateManager.showBlockedNow(this)
            }
        }
        if (now - lastResumeSyncAt >= 15_000L) {
            lastResumeSyncAt = now
            LicenseManager.sendHeartbeatAsync(
                ctx = this,
                isRunning = runningNow,
                accessibilityOn = accessibilityOn,
                ordersAccepted = AreaPrefs.getOrdersAcceptedCount(this)
            ) {
                if (isFinishing || isDestroyed) return@sendHeartbeatAsync
                if (UpdateManager.enforceKillSwitchIfNeeded(this, this)) return@sendHeartbeatAsync
                if (UpdateManager.showBlockedNow(this)) return@sendHeartbeatAsync
                runCatching { applyWarnAndBroadcast() }
            }
            LicenseManager.refreshAsync(this)
        }
        runCatching { applyWarnAndBroadcast() }
        runCatching { SwipeZone.ensureAutoCalibrated(this) }
        ensureAutoFloatingBubble()
        runCatching { refreshStatus() }
        runCatching { refreshNetOffCard() }
    }

    private fun setNetOffDuration(ms: Long) {
        NetOffPrefs.setDurationMs(this, ms)
        refreshNetOffCard()
    }

    private fun triggerTestNetOff() {
        val prep = VpnService.prepare(this)
        if (prep != null) {
            vpnPermissionLauncher.launch(prep)
            return
        }
        NetPulseVpnService.warmStart(this)
        val ok = NetPulseVpnService.pulse(this, 1000L, "TEST")
        Toast.makeText(
            this,
            if (ok) "1s Net-Off chalu — phone internet abhi restore hoga" else "Error: ${NetPulseVpnService.lastError}",
            Toast.LENGTH_SHORT
        ).show()
        refreshNetOffCard()
    }

    private fun showAppPickerDialog() {
        val pm = packageManager
        val installed = try {
            pm.getInstalledApplications(PackageManager.GET_META_DATA)
                .filter { it.packageName != packageName }
                .map { app ->
                    val label = runCatching { pm.getApplicationLabel(app).toString() }.getOrDefault(app.packageName)
                    label to app.packageName
                }
                .sortedWith(
                    compareByDescending<Pair<String, String>> {
                        it.second in NetOffPrefs.DEFAULT_TARGET_PACKAGES
                    }.thenBy { it.first.lowercase() }
                )
        } catch (_: Exception) {
            NetOffPrefs.DEFAULT_TARGET_PACKAGES.map { it to it }
        }

        val currentSelected = NetOffPrefs.getSelectedPackages(this).toMutableSet()
        val labels = installed.map { "${it.first}\n(${it.second})" }.toTypedArray()
        val checked = BooleanArray(installed.size) { i -> installed[i].second in currentSelected }

        AlertDialog.Builder(this)
            .setTitle("Net-Off ke liye Apps chunein")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                val pkg = installed[which].second
                if (isChecked) currentSelected.add(pkg) else currentSelected.remove(pkg)
            }
            .setPositiveButton("Save") { _, _ ->
                NetOffPrefs.setSelectedPackages(this, currentSelected)
                refreshNetOffCard()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun refreshNetOffCard() {
        val enabled = NetOffPrefs.isEnabled(this)
        val mode = NetOffPrefs.getMode(this)
        val dur = NetOffPrefs.getDurationMs(this)
        val selectedCount = NetOffPrefs.getSelectedPackages(this).size
        val vpnReady = VpnService.prepare(this) == null
        val err = NetPulseVpnService.lastError

        binding.swNetOffEnabled.isChecked = enabled
        binding.swNonMatchNetOff.isChecked = NetOffPrefs.isTriggerOnNonMatch(this)

        val activeAmber = ColorStateList.valueOf(Color.parseColor("#F59E0B"))
        val idle = ColorStateList.valueOf(Color.parseColor("#1B232C"))
        binding.btnModeAll.backgroundTintList = if (mode == NetOffPrefs.MODE_ALL) activeAmber else idle
        binding.btnModeAll.setTextColor(if (mode == NetOffPrefs.MODE_ALL) Color.parseColor("#0A0D10") else Color.WHITE)
        binding.btnModeSelected.backgroundTintList = if (mode == NetOffPrefs.MODE_SELECTED) activeAmber else idle
        binding.btnModeSelected.setTextColor(if (mode == NetOffPrefs.MODE_SELECTED) Color.parseColor("#0A0D10") else Color.WHITE)

        binding.btnPickApps.visibility = if (mode == NetOffPrefs.MODE_SELECTED) View.VISIBLE else View.GONE
        binding.btnPickApps.text = "Apps Chunein ($selectedCount selected)"

        val timerBtns = listOf(
            binding.btnT05 to 500L,
            binding.btnT10 to 1000L,
            binding.btnT15 to 1500L,
            binding.btnT20 to 2000L,
            binding.btnT30 to 3000L
        )
        for ((btn, ms) in timerBtns) {
            val active = dur == ms
            btn.backgroundTintList = if (active) activeAmber else idle
            btn.setTextColor(if (active) Color.parseColor("#0A0D10") else Color.WHITE)
        }

        binding.tvNetOffError.text = when {
            err.isNotBlank() -> "Error: $err"
            !vpnReady -> "VPN permission baaki hai (TEST 1S NET-OFF dabakar allow karein)"
            NetPulseVpnService.instance != null -> "Status: Warm & ready (${dur / 1000.0}s off-duration)"
            else -> "Status: Idle (${dur / 1000.0}s off-duration)"
        }
        binding.tvNetOffError.setTextColor(
            Color.parseColor(
                when {
                    err.isNotBlank() -> "#EF4444"
                    !vpnReady -> "#F59E0B"
                    else -> "#10B981"
                }
            )
        )
    }

    private fun applyWarnAndBroadcast() {
        val broadcast = UpdateManager.getBroadcastMessage(this)
        if (broadcast.isNotBlank()) {
            binding.tvWarn.visibility = View.VISIBLE
            binding.tvWarn.text = "Notice: $broadcast"
        } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            binding.tvWarn.visibility = View.VISIBLE
            binding.tvWarn.text = "Android ${Build.VERSION.RELEASE}: Fast Accessibility tree ON, OCR fallback Android 11+ ke liye hai."
        } else {
            binding.tvWarn.visibility = View.GONE
        }
    }

    private fun ensureAutoFloatingBubble() {
        if (!PermissionManager.isEverythingReady(this)) return
        if (AreaPrefs.isBubbleManuallyOff(this)) return
        if (PermissionManager.isFloatingBubbleRunning(this)) return
        val now = System.currentTimeMillis()
        if (now - lastBubbleStartAt < 2500L) return
        lastBubbleStartAt = now
        try {
            ContextCompat.startForegroundService(this, Intent(this, FloatingBubbleService::class.java))
        } catch (_: Exception) {
        }
    }

    private fun toggleStartStop() {
        if (UpdateManager.showBlockedNow(this)) {
            Toast.makeText(this, "Pehle naya update install karein!", Toast.LENGTH_LONG).show()
            return
        }
        if (!PermissionManager.isEverythingReady(this)) {
            AreaPrefs.setPaused(this, true)
            val missing = PermissionManager.missingSettingsList(this).joinToString(", ")
            Toast.makeText(this, "Pehle sabhi settings ON karein ($missing)", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, PermissionSetupActivity::class.java))
            refreshStatus()
            return
        }
        val nowPaused = !AreaPrefs.isPaused(this)
        AreaPrefs.setPaused(this, nowPaused)
        if (nowPaused) {
            if (PermissionManager.isFloatingBubbleRunning(this)) {
                stopService(Intent(this, FloatingBubbleService::class.java))
            }
        } else {
            AreaPrefs.setBubbleManuallyOff(this, false)
            ensureAutoFloatingBubble()
            if (NetOffPrefs.isEnabled(this) && VpnService.prepare(this) == null) {
                NetPulseVpnService.warmStart(this)
            }
        }
        refreshStatus()
        Toast.makeText(
            this,
            if (nowPaused) "Auto-Accept PAUSED" else "Auto-Accept READY",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun openSwipeZoneEditor() {
        if (!PermissionManager.isEverythingReady(this)) {
            Toast.makeText(this, "Pehle sabhi settings ON karein", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, PermissionSetupActivity::class.java))
            return
        }
        SwipeZone.ensureAutoCalibrated(this)
        SwipeZone.openEditor(this) {
            runCatching { refreshStatus() }
        }
    }

    private fun autoFixSwipeZone() {
        if (!PermissionManager.isEverythingReady(this)) return
        SwipeZone.autoCalibrateAndSave(this)
        val (w, h) = SwipeZone.getScreenDimensions(this)
        runCatching { SwipeIndicator.animateSwipe(140L) }
        refreshStatus()
        Toast.makeText(this, "Swipe Zone auto-fix (${w}x${h})", Toast.LENGTH_SHORT).show()
    }

    private fun toggleFloatingBubble() {
        if (!PermissionManager.isEverythingReady(this)) {
            startActivity(Intent(this, PermissionSetupActivity::class.java))
            return
        }
        try {
            if (PermissionManager.isFloatingBubbleRunning(this)) {
                AreaPrefs.setBubbleManuallyOff(this, true)
                stopService(Intent(this, FloatingBubbleService::class.java))
            } else {
                AreaPrefs.setBubbleManuallyOff(this, false)
                ContextCompat.startForegroundService(this, Intent(this, FloatingBubbleService::class.java))
            }
        } catch (e: Exception) {
            Toast.makeText(this, "Bubble error: ${e.message}", Toast.LENGTH_SHORT).show()
        }
        binding.root.postDelayed({ refreshStatus() }, 300)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    this, Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100
                )
            }
        }
    }

    private fun refreshStatus() {
        val accessibilityOn = PermissionManager.isAccessibilityServiceEnabled(this)
        val overlayOn = PermissionManager.isOverlayPermissionGranted(this)
        val notifOn = PermissionManager.isNotificationPermissionGranted(this)
        val batteryOn = PermissionManager.isBatteryOptimizationIgnored(this)
        val allReady = accessibilityOn && overlayOn && notifOn && batteryOn
        val bubbleOn = PermissionManager.isFloatingBubbleRunning(this)

        if (!allReady && !AreaPrefs.isPaused(this)) {
            AreaPrefs.setPaused(this, true)
        }
        val paused = AreaPrefs.isPaused(this)
        val running = allReady && !paused

        val liveStatus = getSharedPreferences("clicker_live_status", Context.MODE_PRIVATE)
            .getString("status", if (running) "READY" else "PAUSED") ?: "PAUSED"
        val chipLabel = when {
            !running -> "PAUSED"
            liveStatus == "ORDER ACCEPTED" -> "ORDER ACCEPTED"
            liveStatus == "ORDER REJECTED" -> "ORDER REJECTED"
            else -> "READY"
        }
        binding.statusChip.text = chipLabel
        binding.statusChip.setBackgroundColor(
            Color.parseColor(
                when (chipLabel) {
                    "READY", "ORDER ACCEPTED" -> "#10B981"
                    "ORDER REJECTED" -> "#EF4444"
                    else -> "#334155"
                }
            )
        )

        val extraIssues = mutableListOf<String>()
        if (!notifOn) extraIssues.add("\u274C Notification Permission: OFF")
        if (!batteryOn) extraIssues.add("\u274C Battery Unrestricted: OFF")
        binding.statusExtraPerms.visibility = if (extraIssues.isEmpty()) View.GONE else View.VISIBLE
        binding.statusExtraPerms.text = extraIssues.joinToString("\n")

        val pickup = AreaPrefs.getPickupSelections(this)
        val pickupKeywords = AreaPrefs.getPickupKeywords(this)
        val maxPickupKm = AreaPrefs.getMaxPickupKm(this)
        val drop = AreaPrefs.getDropSelections(this)
        val rejCount = AreaPrefs.getTotalRejectCount(this)
        val kmLabel = if (maxPickupKm > 0f) {
            if (maxPickupKm % 1f == 0f) "${maxPickupKm.toInt()} km" else "$maxPickupKm km"
        } else ""
        binding.statusRules.text = buildString {
            val parts = mutableListOf<String>()
            if (pickup.isNotEmpty()) parts.add("${pickup.size} city set")
            if (pickupKeywords.isNotEmpty()) parts.add("${pickupKeywords.size} khaas naam")
            if (kmLabel.isNotEmpty()) parts.add("<= $kmLabel")
            append(
                if (parts.isEmpty()) "Pickup (A): koi restriction nahi"
                else "Pickup (A): ${parts.joinToString(" · ")}"
            )
            append("\n")
            append(
                if (drop.isEmpty()) "Drop (A): ABHI SET NAHI HAI (kuch bhi accept nahi hoga)"
                else "Drop (A): ${drop.size} city set"
            )
            append("\n")
            append("Reject (R): $rejCount")
            append("\n")
            append("Last: ${OrderWatcherService.lastDiagnostic}")
        }

        binding.btnStartStop.text = if (running) "\u25CF ON" else "\u25CB OFF"
        binding.btnStartStop.backgroundTintList =
            ColorStateList.valueOf(Color.parseColor(if (running) "#10B981" else "#EF4444"))

        binding.btnSetArea.text = if (allReady) "LOCATION\n(A / R)" else "\uD83D\uDD12 LOCATION\n(A / R)"
        binding.btnSetArea.backgroundTintList =
            ColorStateList.valueOf(Color.parseColor(if (allReady) "#F59E0B" else "#1B232C"))
        binding.btnSwipeZone.backgroundTintList =
            ColorStateList.valueOf(Color.parseColor(if (allReady) "#F59E0B" else "#1B232C"))

        binding.statusAccessibility.visibility = if (accessibilityOn) View.GONE else View.VISIBLE
        binding.statusAccessibility.text = "\u274C Accessibility Service: OFF"
        binding.statusOverlay.visibility = if (overlayOn) View.GONE else View.VISIBLE
        binding.statusOverlay.text = "\u274C Overlay Permission: OFF"

        binding.btnFloatingBubble.text =
            if (bubbleOn) "\u2705 Floating Bubble: ON" else "Floating Bubble: OFF (ON Karein)"
        binding.btnFloatingBubble.backgroundTintList =
            ColorStateList.valueOf(Color.parseColor(if (bubbleOn) "#10B981" else "#F59E0B"))
        binding.btnSwipeZone.text = when {
            !SwipeZone.isSet(this) -> "SWIPE ZONE"
            SwipeZone.isManualLocked(this) -> "SWIPE ZONE \u2705\n(Manual)"
            else -> "SWIPE ZONE \u2705\n(Auto)"
        }
    }
}
