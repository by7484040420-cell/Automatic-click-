package com.bipin.clicker

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Hardened Mandatory Update & Kill Switch Screen:
 * - Forced update me Back button / predictive back gesture / dismiss completely blocked.
 * - Direct APK download me 3 automatic retry attempts, redirect handling, ZIP magic bytes check,
 *   aur optional SHA-256 checksum verification hoti hai.
 * - Download complete hote hi ya Install unknown apps allow hote hi installer auto-khulta hai.
 */
class UpdateActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_CODE = "code"
        const val EXTRA_NAME = "name"
        const val EXTRA_URL = "url"
        const val EXTRA_NOTES = "notes"
        const val EXTRA_FORCED = "forced"
        const val EXTRA_SHA256 = "sha256"
        const val EXTRA_IS_KILL = "is_kill"
        const val EXTRA_KILL_MESSAGE = "kill_message"
        private const val MAX_DOWNLOAD_RETRIES = 3
        private const val MIN_APK_BYTES = 100_000L
    }

    private var forced = false
    private var isKillScreen = false
    private var targetCode = 0
    private var expectedSha256 = ""
    private var downloading = false
    private var lastDownloadedApk: File? = null
    private var progressBar: ProgressBar? = null
    private var progressLabel: TextView? = null
    private var updateBtn: Button? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        LicenseManager.markOwnUiOpening(2500L)
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Block Android 13+ predictive back gesture on mandatory update / kill screen
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!forced && !isKillScreen) {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                } else {
                    Toast.makeText(
                        this@UpdateActivity,
                        if (isKillScreen) "App owner dwara band hai" else "Update karna zaroori hai! Bina update ke app nahi chalega.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        })

        isKillScreen = intent.getBooleanExtra(EXTRA_IS_KILL, false) || UpdateManager.isRemoteKilled(this)
        if (isKillScreen) {
            if (UpdateManager.getKillMode(this) == "crash") {
                UpdateManager.enforceKillSwitchIfNeeded(this, this)
                return
            }
            renderKillScreen()
            return
        }

        targetCode = intent.getIntExtra(EXTRA_CODE, 0)
        val name = intent.getStringExtra(EXTRA_NAME) ?: ""
        val url = intent.getStringExtra(EXTRA_URL)?.takeIf { it.startsWith("https://") }
            ?: UpdateManager.DEFAULT_APK_URL
        val notes = intent.getStringArrayListExtra(EXTRA_NOTES) ?: arrayListOf()
        forced = intent.getBooleanExtra(EXTRA_FORCED, true) || UpdateManager.isBlocked(this)
        expectedSha256 = (intent.getStringExtra(EXTRA_SHA256) ?: UpdateManager.getRequiredSha256(this))
            .trim()
            .lowercase()

        val d = resources.displayMetrics.density
        val pad = (20 * d).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.parseColor("#121212"))
            setPadding(pad, pad * 2, pad, pad)
        }

        root.addView(TextView(this).apply {
            text = if (forced) "Zaroori Update Available" else "Naya Update Available"
            textSize = 22f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
        })

        root.addView(TextView(this).apply {
            text = "Aapka version: v${UpdateManager.currentName(this@UpdateActivity)}\nNaya version: v$name"
            textSize = 15f
            setTextColor(Color.parseColor("#CFD8DC"))
            gravity = Gravity.CENTER
            setPadding(0, pad / 2, 0, pad / 2)
        })

        if (forced) {
            root.addView(TextView(this).apply {
                text = "Ye mandatory update hai. Bina update install kiye app, bubble aur auto-accept sab LOCK rahenge."
                textSize = 14f
                setTextColor(Color.parseColor("#FFB74D"))
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, pad / 2)
            })
        }

        if (notes.isNotEmpty()) {
            val sv = ScrollView(this)
            sv.addView(TextView(this).apply {
                text = notes.joinToString("\n") { "• $it" }
                textSize = 15f
                setTextColor(Color.WHITE)
                setPadding(pad / 2, pad / 2, pad / 2, pad / 2)
            })
            root.addView(
                sv,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
                )
            )
        } else {
            root.addView(
                View(this),
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
                )
            )
        }

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (12 * d).toInt()
            ).apply { bottomMargin = (6 * d).toInt() }
        }
        root.addView(progressBar)

        progressLabel = TextView(this).apply {
            text = ""
            textSize = 13f
            setTextColor(Color.parseColor("#81C784"))
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(0, 0, 0, (10 * d).toInt())
        }
        root.addView(progressLabel)

        val btn = Button(this).apply {
            text = "Abhi Update Karein (Direct Download)"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#2E7D32"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (8 * d).toInt() }
            setOnClickListener {
                startDirectDownloadOrOpen(url)
            }
        }
        updateBtn = btn
        root.addView(btn)

        root.addView(Button(this).apply {
            text = "Browser se Download Karein"
            setTextColor(Color.parseColor("#CFD8DC"))
            setBackgroundColor(Color.parseColor("#2A2A2A"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (8 * d).toInt() }
            setOnClickListener { openExternalUrl(url) }
        })

        root.addView(Button(this).apply {
            text = "Update Check Karein"
            setTextColor(Color.parseColor("#81C784"))
            setBackgroundColor(Color.parseColor("#1D3324"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (8 * d).toInt() }
            setOnClickListener {
                Toast.makeText(this@UpdateActivity, "GitHub se fresh check ho raha hai...", Toast.LENGTH_SHORT).show()
                UpdateManager.checkAndPrompt(this@UpdateActivity, forceCheck = true) {
                    if (!isFinishing && !isDestroyed && !UpdateManager.isBlocked(this@UpdateActivity)) {
                        cleanupCachedApk()
                        goHome()
                    }
                }
            }
        })

        if (!forced) {
            root.addView(Button(this).apply {
                text = "Baad Me"
                setOnClickListener {
                    UpdateManager.snooze(this@UpdateActivity, targetCode)
                    finish()
                }
            })
        }

        setContentView(root)
    }

    override fun onResume() {
        LicenseManager.markOwnUiOpening(2000L)
        super.onResume()
        val cur = UpdateManager.refreshCurrentCode(this)
        // If user just updated the APK or owner lifted the forced update, clean up & leave screen automatically
        if (!isKillScreen && !UpdateManager.isBlocked(this) &&
            (targetCode <= 0 || cur >= targetCode)
        ) {
            cleanupCachedApk()
            goHome()
            return
        }
        // If user returned from "Install unknown apps" permission screen with downloaded APK ready
        val readyApk = lastDownloadedApk
        if (!isKillScreen && readyApk != null && readyApk.exists() && canInstallUnknownApps()) {
            launchInstaller(readyApk)
        }
    }

    private fun cleanupCachedApk() {
        try {
            val outDir = File(cacheDir, "updates")
            if (outDir.exists()) {
                outDir.listFiles()?.forEach { runCatching { it.delete() } }
            }
        } catch (_: Exception) {
        }
    }

    private fun canInstallUnknownApps(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    private fun isValidApkFile(file: File): Boolean {
        if (!file.exists() || file.length() < MIN_APK_BYTES) return false
        return try {
            FileInputStream(file).use { fis ->
                val magic = ByteArray(4)
                val read = fis.read(magic)
                // Valid APK/ZIP starts with PK\x03\x04
                read == 4 &&
                    magic[0] == 0x50.toByte() &&
                    magic[1] == 0x4B.toByte() &&
                    magic[2] == 0x03.toByte() &&
                    magic[3] == 0x04.toByte()
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun computeFileSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16 * 1024)
        FileInputStream(file).use { fis ->
            var read: Int
            while (fis.read(buf).also { read = it } != -1) {
                md.update(buf, 0, read)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun startDirectDownloadOrOpen(url: String) {
        if (downloading) return
        val looksLikeApk = url.lowercase().contains(".apk") ||
            url.lowercase().contains("/releases/latest/download/")
        if (!looksLikeApk) {
            openExternalUrl(url)
            return
        }

        downloading = true
        updateBtn?.isEnabled = false
        updateBtn?.text = "Download ho raha hai..."
        progressBar?.visibility = View.VISIBLE
        progressBar?.progress = 0
        progressLabel?.visibility = View.VISIBLE
        progressLabel?.text = "Update download shuru..."

        Thread {
            var apkFile: File? = null
            var errorMsg: String? = null
            val outDir = File(cacheDir, "updates").apply { mkdirs() }
            val dest = File(outDir, "SwiftGate-update.apk")

            for (attempt in 1..MAX_DOWNLOAD_RETRIES) {
                var conn: HttpURLConnection? = null
                try {
                    if (attempt > 1) {
                        mainHandler.post {
                            progressLabel?.text = "Retry $attempt/$MAX_DOWNLOAD_RETRIES..."
                            progressBar?.progress = 0
                        }
                        Thread.sleep(700L * attempt)
                    }
                    if (dest.exists()) dest.delete()

                    var currentUrl = if (url.contains('?')) "$url&t=${System.currentTimeMillis()}" else "$url?t=${System.currentTimeMillis()}"
                    var redirects = 0
                    while (redirects < 8) {
                        val c = URL(currentUrl).openConnection() as HttpURLConnection
                        c.instanceFollowRedirects = false
                        c.connectTimeout = 9000
                        c.readTimeout = 25000
                        c.useCaches = false
                        c.setRequestProperty("Cache-Control", "no-cache, no-store")
                        c.setRequestProperty("User-Agent", "SwiftGate-Updater/1.5")
                        val code = c.responseCode
                        if (code in 300..399) {
                            val loc = c.getHeaderField("Location")
                            c.disconnect()
                            if (loc.isNullOrBlank()) {
                                throw IllegalStateException("Redirect location empty")
                            }
                            currentUrl = loc
                            redirects++
                            continue
                        }
                        conn = c
                        break
                    }

                    val activeConn = conn ?: throw IllegalStateException("Too many redirects")
                    if (activeConn.responseCode !in 200..299) {
                        throw IllegalStateException("HTTP ${activeConn.responseCode}")
                    }
                    val total = activeConn.contentLengthLong
                    var downloaded = 0L
                    val buf = ByteArray(32 * 1024)
                    val startedAt = System.currentTimeMillis()
                    activeConn.inputStream.use { input ->
                        FileOutputStream(dest).use { output ->
                            var read: Int
                            var lastUiPct = -1
                            var lastUiTime = 0L
                            while (input.read(buf).also { read = it } != -1) {
                                output.write(buf, 0, read)
                                downloaded += read
                                val now = System.currentTimeMillis()
                                if (total > 0L) {
                                    val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                                    if (pct != lastUiPct && (now - lastUiTime >= 80L || pct == 100)) {
                                        lastUiPct = pct
                                        lastUiTime = now
                                        val elapsedSec = ((now - startedAt).coerceAtLeast(1L)) / 1000.0
                                        val mbDone = downloaded / (1024.0 * 1024.0)
                                        val speedKb = (downloaded / 1024.0) / elapsedSec
                                        val label = String.format("Download: %d%% (%.1f MB · %.0f KB/s)", pct, mbDone, speedKb)
                                        mainHandler.post {
                                            progressBar?.progress = pct
                                            progressLabel?.text = label
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (!isValidApkFile(dest)) {
                        throw IllegalStateException("Downloaded file valid APK nahi hai")
                    }
                    if (expectedSha256.length == 64) {
                        val actualSha = computeFileSha256(dest).lowercase()
                        if (actualSha != expectedSha256) {
                            dest.delete()
                            throw IllegalStateException("APK SHA-256 verification fail (tampered/corrupt)")
                        }
                    }
                    apkFile = dest
                    errorMsg = null
                    break
                } catch (e: Exception) {
                    errorMsg = e.message ?: "Download failed"
                } finally {
                    try { conn?.disconnect() } catch (_: Exception) {}
                }
            }

            mainHandler.post {
                downloading = false
                updateBtn?.isEnabled = true
                updateBtn?.text = "Abhi Update Karein (Direct Download)"
                if (apkFile != null) {
                    lastDownloadedApk = apkFile
                    progressBar?.progress = 100
                    progressLabel?.text = if (expectedSha256.length == 64) {
                        "Verified (SHA-256 OK)! Installer khul raha hai..."
                    } else {
                        "Download complete! Installer khul raha hai..."
                    }
                    launchInstaller(apkFile)
                } else {
                    progressLabel?.text = "Direct download fail ($errorMsg) — browser khul raha hai"
                    openExternalUrl(url)
                }
            }
        }.start()
    }

    private fun launchInstaller(apk: File) {
        if (!canInstallUnknownApps() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Toast.makeText(
                this,
                "Install allow karein ('Install unknown apps') aur wapas aayein",
                Toast.LENGTH_LONG
            ).show()
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (_: Exception) {
                openExternalUrl(UpdateManager.DEFAULT_APK_URL)
            }
            return
        }
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apk)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "Installer nahi khula: ${e.message}", Toast.LENGTH_LONG).show()
            openExternalUrl(UpdateManager.DEFAULT_APK_URL)
        }
    }

    private fun openExternalUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            Toast.makeText(this, "Link nahi khul paya", Toast.LENGTH_LONG).show()
        }
    }

    private fun goHome() {
        val nextIntent = Intent(
            this,
            if (LicenseManager.isActive(this)) MainActivity::class.java else LicenseActivity::class.java
        ).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(nextIntent)
        finish()
    }

    private fun renderKillScreen() {
        forced = true
        val d = resources.displayMetrics.density
        val pad = (22 * d).toInt()
        val msg = intent.getStringExtra(EXTRA_KILL_MESSAGE)
            ?.takeIf { it.isNotBlank() }
            ?: UpdateManager.getKillMessage(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#180A0A"))
            setPadding(pad, pad * 2, pad, pad * 2)
        }

        root.addView(TextView(this).apply {
            text = "App Owner Dwara Band Kiya Gaya"
            textSize = 22f
            setTextColor(Color.parseColor("#FF8A80"))
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, (12 * d).toInt())
        })

        root.addView(TextView(this).apply {
            text = msg
            textSize = 15f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, (18 * d).toInt())
        })

        root.addView(TextView(this).apply {
            text = "Device Code: ${LicenseManager.deviceId(this@UpdateActivity)}"
            textSize = 13f
            setTextColor(Color.parseColor("#B0BEC5"))
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, (24 * d).toInt())
        })

        val statusLabel = TextView(this).apply {
            text = ""
            textSize = 13f
            setTextColor(Color.parseColor("#FFB74D"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, (14 * d).toInt())
        }
        root.addView(statusLabel)

        root.addView(Button(this).apply {
            text = "Status Dobara Check Karein"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#C62828"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (10 * d).toInt() }
            setOnClickListener {
                statusLabel.text = "Server se status check ho raha hai..."
                val app = applicationContext
                LicenseManager.sendHeartbeatAsync(
                    ctx = app,
                    isRunning = false,
                    accessibilityOn = PermissionManager.isAccessibilityServiceEnabled(app),
                    ordersAccepted = AreaPrefs.getOrdersAcceptedCount(app)
                ) {
                    UpdateManager.checkAndPrompt(app, forceCheck = true)
                    if (UpdateManager.isRemoteKilled(app)) {
                        if (UpdateManager.getKillMode(app) == "crash") {
                            UpdateManager.enforceKillSwitchIfNeeded(app, this@UpdateActivity)
                        } else {
                            statusLabel.text = UpdateManager.getKillMessage(app)
                        }
                    } else {
                        goHome()
                    }
                }
            }
        })

        root.addView(Button(this).apply {
            text = "WhatsApp Support (${LicenseManager.OWNER_WHATSAPP_DISPLAY})"
            setTextColor(Color.parseColor("#81C784"))
            setBackgroundColor(Color.parseColor("#1D3324"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                LicenseManager.openWhatsAppSupport(this@UpdateActivity, isHelp = true)
            }
        })

        setContentView(root)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!forced && !isKillScreen) {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        UpdateManager.markClosed()
    }
}
