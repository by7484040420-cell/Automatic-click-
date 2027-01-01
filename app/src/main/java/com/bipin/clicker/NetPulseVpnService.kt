package com.bipin.clicker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * Warm-started VPN blackhole service for instant 0ms Auto Net-Off pulses.
 *
 * Key guarantees:
 * 1) Started IDLE when AccessibilityService connects so `pulse()` calls the live instance directly.
 * 2) Order of operations on pulse:
 *    establish() FIRST -> schedule restore timer SECOND -> update notification LAST.
 * 3) Fast-fail blackhole replies to every IPv4/IPv6 TCP packet with a properly checksummed TCP RST
 *    and drops UDP, so the target app immediately sees "no internet".
 * 4) Generation counter + 50ms Os.poll timeout guarantees the loop stops and internet restores safely.
 */
class NetPulseVpnService : VpnService() {

    companion object {
        private const val CHANNEL_ID = "swiftgate_net_pulse"
        private const val NOTIFICATION_ID = 909
        private const val ACTION_WARM = "com.bipin.clicker.action.VPN_WARM"
        private const val ACTION_PULSE = "com.bipin.clicker.action.VPN_PULSE"
        private const val EXTRA_DURATION_MS = "duration_ms"
        private const val EXTRA_REASON = "reason"

        @Volatile
        var instance: NetPulseVpnService? = null
            private set

        @Volatile
        var isPulsing: Boolean = false
            private set

        @Volatile
        var lastError: String = ""
            private set

        @Volatile
        var lastPulseLabel: String = ""
            private set

        /** Warm-start service idle so future pulses fire with 0ms start-up delay. */
        fun warmStart(context: Context) {
            val app = context.applicationContext
            if (instance != null) return
            val intent = Intent(app, NetPulseVpnService::class.java).apply {
                action = ACTION_WARM
            }
            try {
                app.startService(intent)
            } catch (_: Throwable) {
                try {
                    ContextCompat.startForegroundService(app, intent)
                } catch (e: Throwable) {
                    lastError = "Warm start fail: ${e.message}"
                }
            }
        }

        /**
         * Trigger an immediate Net-Off pulse.
         * Returns true if VPN pulse launched (or false with `lastError` populated).
         */
        fun pulse(
            context: Context,
            durationMs: Long = NetOffPrefs.getDurationMs(context),
            reason: String = "REJECT"
        ): Boolean {
            val app = context.applicationContext
            if (prepare(app) != null) {
                lastError = "VPN permission nahi mili"
                return false
            }
            val live = instance
            if (live != null) {
                return live.executePulse(durationMs, reason)
            }
            val intent = Intent(app, NetPulseVpnService::class.java).apply {
                action = ACTION_PULSE
                putExtra(EXTRA_DURATION_MS, durationMs)
                putExtra(EXTRA_REASON, reason)
            }
            return try {
                app.startService(intent)
                true
            } catch (_: Throwable) {
                try {
                    ContextCompat.startForegroundService(app, intent)
                    true
                } catch (e: Throwable) {
                    lastError = "VPN start fail: ${e.message}"
                    false
                }
            }
        }

        fun stopPulseNow() {
            instance?.stopPulse(expectedGen = -1)
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val pulseGeneration = AtomicInteger(0)
    private val tunLock = Any()

    @Volatile
    private var tunInterface: ParcelFileDescriptor? = null

    @Volatile
    private var blackholeThread: Thread? = null

    private var restoreRunnable: Runnable? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        ensureForeground(buildNotification("Net-Off ready (idle)"))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        instance = this
        ensureForeground(buildNotification(if (isPulsing) "Net-Off ACTIVE..." else "Net-Off ready (idle)"))
        when (intent?.action) {
            ACTION_PULSE -> {
                val dur = intent.getLongExtra(EXTRA_DURATION_MS, NetOffPrefs.getDurationMs(this))
                val reason = intent.getStringExtra(EXTRA_REASON) ?: "ORDER"
                executePulse(dur, reason)
            }
        }
        return START_STICKY
    }

    override fun onRevoke() {
        lastError = "VPN permission revoke ho gayi"
        stopPulse(expectedGen = -1)
        super.onRevoke()
    }

    override fun onDestroy() {
        stopPulse(expectedGen = -1)
        instance = null
        super.onDestroy()
    }

    private fun executePulse(durationMs: Long, reason: String): Boolean {
        val safeDuration = durationMs.coerceIn(300L, 5000L)
        if (prepare(this) != null) {
            lastError = "VPN permission nahi mili"
            return false
        }

        val mode = NetOffPrefs.getMode(this)
        val selectedPkgs = if (mode == NetOffPrefs.MODE_SELECTED) {
            NetOffPrefs.getSelectedPackages(this)
                .filter { it.isNotBlank() && it != packageName }
        } else {
            emptyList()
        }

        if (mode == NetOffPrefs.MODE_SELECTED && selectedPkgs.isEmpty()) {
            lastError = "Selected apps khali"
            return false
        }

        // 1) ESTABLISH VPN FIRST (0ms before timer starts)
        val gen = pulseGeneration.incrementAndGet()
        val pfd = try {
            val builder = Builder()
                .setSession("SwiftGate-NetOff")
                .setMtu(1500)
                .addAddress("10.215.173.1", 32)
                .addAddress("fd00:1:fd00:1::1", 128)
                .addRoute("0.0.0.0", 0)
                .addRoute("::", 0)
                .addDnsServer("10.215.173.2")
                .setBlocking(false)

            if (mode == NetOffPrefs.MODE_SELECTED) {
                for (pkg in selectedPkgs) {
                    runCatching { builder.addAllowedApplication(pkg) }
                }
            } else {
                runCatching { builder.addDisallowedApplication(packageName) }
            }

            builder.establish()
        } catch (e: Throwable) {
            lastError = "VPN establish fail: ${e.message}"
            isPulsing = false
            return false
        }

        if (pfd == null) {
            lastError = "establish()=null"
            isPulsing = false
            return false
        }

        val oldPfd: ParcelFileDescriptor?
        synchronized(tunLock) {
            oldPfd = tunInterface
            tunInterface = pfd
            isPulsing = true
            lastError = ""
            lastPulseLabel = "${safeDuration / 1000.0}s ($reason)"
        }
        runCatching { oldPfd?.close() }

        // Start fast-fail TCP RST blackhole thread
        startBlackholeLoop(pfd, gen)

        // 2) START RESTORE TIMER SECOND (after VPN is already blocking packets)
        restoreRunnable?.let { handler.removeCallbacks(it) }
        val r = Runnable { stopPulse(gen) }
        restoreRunnable = r
        handler.postDelayed(r, safeDuration)

        // 3) UPDATE NOTIFICATION LAST (never delay the cut!)
        handler.post {
            runCatching {
                val nm = getSystemService(NotificationManager::class.java)
                nm?.notify(
                    NOTIFICATION_ID,
                    buildNotification("Net-Off ${safeDuration / 1000.0}s ($reason)")
                )
            }
        }
        return true
    }

    private fun stopPulse(expectedGen: Int) {
        if (expectedGen != -1 && pulseGeneration.get() != expectedGen) return
        if (expectedGen == -1) {
            pulseGeneration.incrementAndGet()
        }
        restoreRunnable?.let { handler.removeCallbacks(it) }
        restoreRunnable = null

        val pfdToClose: ParcelFileDescriptor?
        synchronized(tunLock) {
            isPulsing = false
            pfdToClose = tunInterface
            tunInterface = null
        }
        runCatching { pfdToClose?.close() }
        blackholeThread?.interrupt()
        blackholeThread = null

        handler.post {
            runCatching {
                val nm = getSystemService(NotificationManager::class.java)
                nm?.notify(NOTIFICATION_ID, buildNotification("Net-Off ready (idle)"))
            }
        }
    }

    private fun startBlackholeLoop(pfd: ParcelFileDescriptor, gen: Int) {
        val thread = Thread({
            val fd: FileDescriptor = pfd.fileDescriptor
            val input = FileInputStream(fd)
            val output = FileOutputStream(fd)
            val buf = ByteArray(4096)
            val pollFds = arrayOf(
                StructPollfd().apply {
                    this.fd = fd
                    this.events = OsConstants.POLLIN.toShort()
                }
            )
            try {
                while (isPulsing && pulseGeneration.get() == gen && !Thread.currentThread().isInterrupted) {
                    pollFds[0].revents = 0
                    val rc = try {
                        Os.poll(pollFds, 50)
                    } catch (_: Throwable) {
                        break
                    }
                    if (rc <= 0) continue
                    if (!isPulsing || pulseGeneration.get() != gen) break
                    val len = try {
                        Os.read(fd, buf, 0, buf.size)
                    } catch (_: Throwable) {
                        continue
                    }
                    if (len <= 0) continue
                    val rst = buildTcpRstReply(buf, len)
                    if (rst != null) {
                        try {
                            output.write(rst)
                        } catch (_: Throwable) {
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { input.close() }
                runCatching { output.close() }
            }
        }, "SwiftGate-VpnRst").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
        }
        blackholeThread = thread
        thread.start()
    }

    /**
     * Builds a checksummed TCP RST reply packet for IPv4 or IPv6 TCP packets.
     * Non-TCP packets (e.g., UDP/QUIC) return null and are silently dropped.
     */
    private fun buildTcpRstReply(pkt: ByteArray, len: Int): ByteArray? {
        if (len < 20) return null
        val version = (pkt[0].toInt() ushr 4) and 0x0F
        return when (version) {
            4 -> buildIpv4TcpRst(pkt, len)
            6 -> buildIpv6TcpRst(pkt, len)
            else -> null
        }
    }

    private fun buildIpv4TcpRst(pkt: ByteArray, len: Int): ByteArray? {
        val ihl = (pkt[0].toInt() and 0x0F) * 4
        if (ihl < 20 || len < ihl + 20) return null
        val proto = pkt[9].toInt() and 0xFF
        if (proto != 6) return null // TCP only; drop UDP

        val flags = pkt[ihl + 13].toInt() and 0xFF
        if ((flags and 0x04) != 0) return null // never reply to RST

        val srcPort = readU16(pkt, ihl)
        val dstPort = readU16(pkt, ihl + 2)
        val seq = readU32(pkt, ihl + 4)
        val ack = readU32(pkt, ihl + 8)
        val tcpHeaderLen = ((pkt[ihl + 12].toInt() ushr 4) and 0x0F) * 4
        val totalLen = readU16(pkt, 2).coerceAtMost(len)
        val payloadLen = (totalLen - ihl - tcpHeaderLen).coerceAtLeast(0)
        val isSyn = (flags and 0x02) != 0
        val isFin = (flags and 0x01) != 0

        val out = ByteArray(40)
        // IPv4 header (20 bytes)
        out[0] = 0x45.toByte()
        out[1] = 0x00
        writeU16(out, 2, 40)
        writeU16(out, 4, 0)
        writeU16(out, 6, 0x4000) // DF
        out[8] = 64.toByte()
        out[9] = 6.toByte() // TCP
        writeU16(out, 10, 0)
        // Swap src/dst IP
        System.arraycopy(pkt, 16, out, 12, 4)
        System.arraycopy(pkt, 12, out, 16, 4)
        writeU16(out, 10, ipv4Checksum(out, 0, 20))

        // TCP header (20 bytes)
        writeU16(out, 20, dstPort)
        writeU16(out, 22, srcPort)
        val hasAck = (flags and 0x10) != 0
        val replySeq = if (hasAck) ack else 0L
        val replyAck = seq + payloadLen + (if (isSyn) 1L else 0L) + (if (isFin) 1L else 0L)
        writeU32(out, 24, replySeq)
        writeU32(out, 28, if (hasAck) 0L else replyAck)
        out[32] = 0x50.toByte() // data offset = 5 (20 bytes)
        out[33] = (if (hasAck) 0x04 else 0x14).toByte() // RST or RST+ACK
        writeU16(out, 34, 0)
        writeU16(out, 36, 0)
        writeU16(out, 38, 0)
        writeU16(out, 36, tcpIpv4Checksum(out, 12, 16, out, 20, 20))
        return out
    }

    private fun buildIpv6TcpRst(pkt: ByteArray, len: Int): ByteArray? {
        if (len < 60) return null
        val nextHeader = pkt[6].toInt() and 0xFF
        if (nextHeader != 6) return null // TCP only; drop UDP

        val ipHdrLen = 40
        val flags = pkt[ipHdrLen + 13].toInt() and 0xFF
        if ((flags and 0x04) != 0) return null // never reply to RST

        val srcPort = readU16(pkt, ipHdrLen)
        val dstPort = readU16(pkt, ipHdrLen + 2)
        val seq = readU32(pkt, ipHdrLen + 4)
        val ack = readU32(pkt, ipHdrLen + 8)
        val tcpHeaderLen = ((pkt[ipHdrLen + 12].toInt() ushr 4) and 0x0F) * 4
        val ipPayloadLen = readU16(pkt, 4).coerceAtMost(len - ipHdrLen)
        val dataLen = (ipPayloadLen - tcpHeaderLen).coerceAtLeast(0)
        val isSyn = (flags and 0x02) != 0
        val isFin = (flags and 0x01) != 0

        val out = ByteArray(60)
        // IPv6 header (40 bytes)
        out[0] = 0x60.toByte()
        writeU16(out, 4, 20) // TCP payload length
        out[6] = 6.toByte()  // next header = TCP
        out[7] = 64.toByte() // hop limit
        System.arraycopy(pkt, 24, out, 8, 16)  // src = old dst
        System.arraycopy(pkt, 8, out, 24, 16)  // dst = old src

        // TCP header (20 bytes)
        writeU16(out, 40, dstPort)
        writeU16(out, 42, srcPort)
        val hasAck = (flags and 0x10) != 0
        val replySeq = if (hasAck) ack else 0L
        val replyAck = seq + dataLen + (if (isSyn) 1L else 0L) + (if (isFin) 1L else 0L)
        writeU32(out, 44, replySeq)
        writeU32(out, 48, if (hasAck) 0L else replyAck)
        out[52] = 0x50.toByte()
        out[53] = (if (hasAck) 0x04 else 0x14).toByte()
        writeU16(out, 54, 0)
        writeU16(out, 56, 0)
        writeU16(out, 58, 0)
        writeU16(out, 56, tcpIpv6Checksum(out, 8, 24, out, 40, 20))
        return out
    }

    private fun readU16(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    private fun writeU16(b: ByteArray, off: Int, v: Int) {
        b[off] = ((v ushr 8) and 0xFF).toByte()
        b[off + 1] = (v and 0xFF).toByte()
    }

    private fun readU32(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFF) shl 24) or
            ((b[off + 1].toLong() and 0xFF) shl 16) or
            ((b[off + 2].toLong() and 0xFF) shl 8) or
            (b[off + 3].toLong() and 0xFF)

    private fun writeU32(b: ByteArray, off: Int, v: Long) {
        b[off] = ((v ushr 24) and 0xFF).toByte()
        b[off + 1] = ((v ushr 16) and 0xFF).toByte()
        b[off + 2] = ((v ushr 8) and 0xFF).toByte()
        b[off + 3] = (v and 0xFF).toByte()
    }

    private fun foldChecksum(sumInit: Long): Int {
        var sum = sumInit
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFFL) + (sum ushr 16)
        }
        return (sum.inv() and 0xFFFFL).toInt()
    }

    private fun ipv4Checksum(b: ByteArray, off: Int, len: Int): Int {
        var sum = 0L
        var i = 0
        while (i < len) {
            sum += readU16(b, off + i).toLong()
            i += 2
        }
        return foldChecksum(sum)
    }

    private fun tcpIpv4Checksum(
        pkt: ByteArray, srcOff: Int, dstOff: Int,
        tcp: ByteArray, tcpOff: Int, tcpLen: Int
    ): Int {
        var sum = 0L
        sum += readU16(pkt, srcOff).toLong()
        sum += readU16(pkt, srcOff + 2).toLong()
        sum += readU16(pkt, dstOff).toLong()
        sum += readU16(pkt, dstOff + 2).toLong()
        sum += 6L // TCP proto
        sum += tcpLen.toLong()
        var i = 0
        while (i + 1 < tcpLen) {
            sum += readU16(tcp, tcpOff + i).toLong()
            i += 2
        }
        if (i < tcpLen) sum += ((tcp[tcpOff + i].toInt() and 0xFF) shl 8).toLong()
        return foldChecksum(sum)
    }

    private fun tcpIpv6Checksum(
        pkt: ByteArray, srcOff: Int, dstOff: Int,
        tcp: ByteArray, tcpOff: Int, tcpLen: Int
    ): Int {
        var sum = 0L
        var i = 0
        while (i < 16) {
            sum += readU16(pkt, srcOff + i).toLong()
            sum += readU16(pkt, dstOff + i).toLong()
            i += 2
        }
        sum += tcpLen.toLong()
        sum += 6L // TCP next header
        i = 0
        while (i + 1 < tcpLen) {
            sum += readU16(tcp, tcpOff + i).toLong()
            i += 2
        }
        if (i < tcpLen) sum += ((tcp[tcpOff + i].toInt() and 0xFF) shl 8).toLong()
        return foldChecksum(sum)
    }

    private fun ensureForeground(notification: Notification) {
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Throwable) {
            lastError = "FGS error: ${e.message}"
        }
    }

    private fun buildNotification(text: String): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "SwiftGate Net-Off VPN",
                    NotificationManager.IMPORTANCE_MIN
                )
            )
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_service_on)
            .setContentTitle("SwiftGate Net-Off")
            .setContentText(text)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()
    }
}
