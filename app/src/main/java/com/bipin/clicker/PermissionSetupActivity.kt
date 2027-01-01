package com.bipin.clicker

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import com.bipin.clicker.databinding.ActivityPermissionSetupBinding

class PermissionSetupActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPermissionSetupBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPermissionSetupBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnAutoSetup.setOnClickListener {
            SetupWizard.start(this, forceAll = true)
            if (!SetupWizard.runNext(this)) {
                refreshStatuses()
            }
        }

        binding.btnOpenAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        binding.btnOpenOverlay.setOnClickListener {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        }

        binding.btnOpenNotification.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ActivityCompat.requestPermissions(
                    this, arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 100
                )
            } else {
                val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                startActivity(intent)
            }
        }

        binding.btnOpenBattery.setOnClickListener {
            DeviceAutoStartHelper.openBatteryOptimizationSettings(this)
        }

        binding.btnOpenAutostart.setOnClickListener {
            DeviceAutoStartHelper.openBestAvailableAutoStartScreen(this)
        }

        binding.btnDone.setOnClickListener {
            if (!PermissionManager.isEverythingReady(this)) {
                val missing = PermissionManager.missingSettingsList(this).joinToString(", ")
                Toast.makeText(
                    this,
                    "Abhi bhi baaki hai: $missing",
                    Toast.LENGTH_LONG
                ).show()
            }
            finish()
        }
    }

    override fun onResume() {
        super.onResume()
        if (UpdateManager.enforceKillSwitchIfNeeded(this, this) || UpdateManager.showBlockedNow(this)) {
            return
        }
        SetupWizard.runNext(this)
        refreshStatuses()
    }

    private fun refreshStatuses() {
        val acc = PermissionManager.isAccessibilityServiceEnabled(this)
        val ovl = PermissionManager.isOverlayPermissionGranted(this)
        val notif = PermissionManager.isNotificationPermissionGranted(this)
        val bat = PermissionManager.isBatteryOptimizationIgnored(this)
        val allReady = acc && ovl && notif && bat

        setRow(binding.statusAccessibility, acc, "Accessibility Service: ON", "Accessibility Service: OFF")
        setRow(binding.statusOverlay, ovl, "Display over other apps: Allowed", "Display over other apps: Not Allowed")
        setRow(binding.statusNotification, notif, "Notifications: Allowed", "Notifications: Not Allowed")
        setRow(binding.statusBattery, bat, "Battery Optimization: Unrestricted", "Battery Optimization: Restricted")

        binding.statusOcr.text = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            "\u2705 Screen Capture (OCR Fallback): Accessibility takeScreenshot available (Android ${Build.VERSION.RELEASE})"
        } else {
            "\u26A0 OCR Fallback: Android 11+ chahiye (Fast Accessibility tree is phone par bhi chalega)"
        }

        binding.tvGateNotice.text = if (allReady) {
            "\u2705 Sabhi zaroori settings ON hain! Ab aap Location aur App ON kar sakte hain."
        } else {
            "Upar ki sabhi 4 main settings ON karein."
        }
        binding.tvGateNotice.setTextColor(
            Color.parseColor(if (allReady) "#10B981" else "#F59E0B")
        )
    }

    private fun setRow(view: TextView, granted: Boolean, okText: String, badText: String) {
        view.text = if (granted) "\u2705 $okText" else "\u274C $badText"
    }
}
