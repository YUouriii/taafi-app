package com.aistudio.breakfree.recovr.monitoring

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.aistudio.breakfree.recovr.R
import com.aistudio.breakfree.recovr.localization.Translations
import com.aistudio.breakfree.recovr.model.AppLanguage
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The on-device half of the DNS shield: a VPN that carries **only DNS queries**.
 */
class DnsFilterVpnService : VpnService() {

    companion object {
        private const val TAG = "DnsFilterVpnService"

        private const val ACTION_START = "com.aistudio.breakfree.recovr.DNS_SHIELD_START"
        private const val ACTION_STOP = "com.aistudio.breakfree.recovr.DNS_SHIELD_STOP"
        private const val ACTION_REFRESH = "com.aistudio.breakfree.recovr.DNS_SHIELD_REFRESH"

        private const val CHANNEL_ID = "dns_shield"
        private const val NOTIFICATION_ID = 0x5D05

        /** Cloudflare for Families: blocks adult content and malware, and logs nothing. */
        private const val UPSTREAM_PRIMARY = "1.1.1.3"
        private const val UPSTREAM_SECONDARY = "1.0.0.3"

        /** The tunnel's own address; it never leaves the device. */
        private const val TUN_ADDRESS = "10.111.222.1"

        private const val MTU = 1500
        private const val UPSTREAM_TIMEOUT_MS = 5000
        private const val RCODE_SERVFAIL = 2

        @Volatile
        private var running = false

        /**
         * True while the tunnel is up. The VPN dies with the process, so this cannot go
         * stale across a restart the way a persisted flag would.
         */
        fun isRunning(): Boolean = running

        fun start(context: Context) {
            val intent = Intent(context, DnsFilterVpnService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, DnsFilterVpnService::class.java))
        }

        /**
         * Re-posts the ongoing notification with the current wording. Used when Stealth
         * Mode is toggled while the tunnel is already up. Does nothing when the filter is
         * off, so it can never start a VPN by accident.
         */
        fun refreshNotification(context: Context) {
            if (!running) return
            try {
                val manager = context.getSystemService(NotificationManager::class.java)
                try { manager?.cancel(GuardForegroundService.COMBINED_ID) } catch (_: Exception) {}
                GuardForegroundService.createChannel(context)
                context.startService(
                    Intent(context, DnsFilterVpnService::class.java).setAction(ACTION_REFRESH)
                )
            } catch (e: Exception) {
                Log.w(TAG, "Could not refresh the DNS notification", e)
            }
        }

        /** PendingIntent that stops the DNS filter. Used by the combined notification. */
        fun stopIntent(context: Context): PendingIntent {
            val intent = Intent(context, DnsFilterVpnService::class.java).setAction(ACTION_STOP)
            return PendingIntent.getService(
                context,
                1,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun currentLanguage(context: Context): AppLanguage {
            val code = context.getSharedPreferences("breakfree_prefs", Context.MODE_PRIVATE)
                .getString("selected_language", "en")
            return when (code) { "ar" -> AppLanguage.ARABIC; "fr" -> AppLanguage.FRENCH; else -> AppLanguage.ENGLISH }
        }
    }

    private var tunnel: ParcelFileDescriptor? = null
    private var reader: Thread? = null
    private val workers = Executors.newFixedThreadPool(4)
    private val writeLock = Any()
    private val preferences by lazy { MonitoringPreferences(this) }

    @Volatile
    private var active = false

    override fun onCreate() {
        super.onCreate()
        GuardForegroundService.createChannel(this)
        createNotificationChannel() // keep the legacy dns_shield channel for compat

        // The bundled list has tens of thousands of domains; parse it off the main
        // thread. Until it is ready the brand-label layer still blocks the obvious names.
        thread(name = "blocklist-loader", isDaemon = true) {
            try {
                if (!DnsBlocklist.isLoaded) DnsBlocklist.load(this)
            } catch (e: Exception) {
                Log.w(TAG, "Could not prepare the domain blocklist", e)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_REFRESH) {
            if (running) {
                startInForeground()
                return START_STICKY
            }
            stopSelf()
            return START_NOT_STICKY
        }

        startInForeground()

        if (!active) {
            if (!establish()) {
                Log.w(TAG, "Could not establish the DNS tunnel")
                stopSelf()
                return START_NOT_STICKY
            }
            active = true
            running = true
            startReading()
        }
        return START_STICKY
    }

    private fun establish(): Boolean {
        val stealth = com.aistudio.breakfree.recovr.stealth.StealthPreferences.isStealthEnabled(this) &&
            com.aistudio.breakfree.recovr.stealth.StealthPreferences.discreetNotifications(this)
        val builder = Builder()
            .setSession(
                if (stealth) Translations.t("stealth_vpn_session", currentLanguage()) else getString(R.string.app_name)
            )
            .setMtu(MTU)
            .addAddress(TUN_ADDRESS, 32)
            .addDnsServer(UPSTREAM_PRIMARY)
            .addDnsServer(UPSTREAM_SECONDARY)
            .addRoute(UPSTREAM_PRIMARY, 32)
            .addRoute(UPSTREAM_SECONDARY, 32)
            .setBlocking(true)

        try {
            builder.addDisallowedApplication(packageName)
        } catch (e: Exception) {
            Log.w(TAG, "Could not exclude our own package from the tunnel", e)
        }

        tunnel = try {
            builder.establish()
        } catch (e: Exception) {
            Log.w(TAG, "establish() failed", e)
            null
        }
        return tunnel != null
    }

    private fun startReading() {
        val descriptor = tunnel ?: return
        val input = FileInputStream(descriptor.fileDescriptor)
        val output = FileOutputStream(descriptor.fileDescriptor)
        val buffer = ByteArray(32767)

        reader = thread(name = "dns-shield-reader", isDaemon = true) {
            try {
                while (active) {
                    val read = input.read(buffer)
                    if (read <= 0) continue
                    val packet = buffer.copyOf(read)
                    workers.execute { handle(packet, read, output) }
                }
            } catch (e: Exception) {
                if (active) Log.w(TAG, "Tunnel reader stopped", e)
            }
        }
    }

    private fun handle(packet: ByteArray, length: Int, output: FileOutputStream) {
        val query = try {
            DnsPacket.parseQuery(packet, length)
        } catch (e: Exception) {
            Log.w(TAG, "Could not parse a DNS query", e)
            null
        } ?: return

        if (DnsBlocklist.isBlocked(query.host)) {
            write(output, DnsPacket.buildNxDomain(query, packet))
            return
        }

        // Pin search engines to their SafeSearch frontend. The address is resolved at
        // runtime, so a provider changing its frontend IP cannot silently disable this.
        val safeTarget = if (preferences.safeSearchEnabled) SafeSearchDns.targetFor(query.host) else null
        if (safeTarget != null) {
            if (query.questionType == 1 || query.questionType == 28) {
                val safeAnswer = resolve(DnsPacket.buildQuery(safeTarget, query.questionType, query.id))
                val addresses = safeAnswer?.let { DnsPacket.extractAddresses(it, query.questionType) }
                    ?: emptyList()
                if (addresses.isNotEmpty()) {
                    write(output, DnsPacket.buildAddressResponse(query, packet, addresses))
                    return
                }
            } else {
                // An HTTPS/SVCB record would hand the client the unfiltered address
                // hints; answer "no such record" so it falls back to the pinned A/AAAA.
                write(output, DnsPacket.buildError(query, packet, 0))
                return
            }
        }

        val answer = resolve(query.payload(packet))
        val reply = if (answer != null) {
            DnsPacket.buildResponse(query, answer)
        } else {
            DnsPacket.buildError(query, packet, RCODE_SERVFAIL)
        }
        write(output, reply)
    }

    private fun resolve(payload: ByteArray): ByteArray? {
        for (upstream in arrayOf(UPSTREAM_PRIMARY, UPSTREAM_SECONDARY)) {
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket()
                if (!protect(socket)) {
                    Log.w(TAG, "Could not protect the upstream socket")
                    socket.close()
                    return null
                }
                socket.soTimeout = UPSTREAM_TIMEOUT_MS

                val address = InetAddress.getByName(upstream)
                socket.send(DatagramPacket(payload, payload.size, address, 53))

                val responseBuffer = ByteArray(4096)
                val response = DatagramPacket(responseBuffer, responseBuffer.size)
                socket.receive(response)
                return response.data.copyOfRange(0, response.length)
            } catch (e: Exception) {
                Log.w(TAG, "Resolver $upstream did not answer", e)
            } finally {
                socket?.close()
            }
        }
        return null
    }

    private fun write(output: FileOutputStream, packet: ByteArray) {
        try {
            synchronized(writeLock) {
                output.write(packet)
            }
        } catch (e: Exception) {
            if (active) Log.w(TAG, "Could not write a DNS answer", e)
        }
    }

    override fun onRevoke() {
        Log.i(TAG, "The VPN was revoked by the system")
        stopSelf()
    }

    override fun onDestroy() {
        active = false
        running = false
        workers.shutdownNow()
        try {
            workers.awaitTermination(1, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        try {
            tunnel?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Could not close the tunnel", e)
        }
        tunnel = null
        reader = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
        try {
            GuardForegroundService.refresh(applicationContext)
        } catch (e: Exception) {
            Log.w(TAG, "Could not refresh the guard notification", e)
        }
        super.onDestroy()
    }

    private fun startInForeground() {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(
            this,
            GuardForegroundService.COMBINED_ID,
            GuardForegroundService.buildCombinedNotification(this),
            type
        )
    }

    private fun currentLanguage(): AppLanguage {
        val code = getSharedPreferences("breakfree_prefs", Context.MODE_PRIVATE)
            .getString("selected_language", "en")
        return when (code) { "ar" -> AppLanguage.ARABIC; "fr" -> AppLanguage.FRENCH; else -> AppLanguage.ENGLISH }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "DNS Shield",
            NotificationManager.IMPORTANCE_LOW
        ).apply { setShowBadge(false) }
        manager.createNotificationChannel(channel)
    }
}