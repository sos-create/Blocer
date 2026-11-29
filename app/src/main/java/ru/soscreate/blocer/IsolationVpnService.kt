package ru.soscreate.blocer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import java.io.FileInputStream
import java.util.concurrent.atomic.AtomicBoolean

class IsolationVpnService : VpnService() {
    private var tunnel: ParcelFileDescriptor? = null
    private var reader: Thread? = null
    private val running = AtomicBoolean(false)
    private val prefs by lazy { getSharedPreferences(PREFS_NAME, MODE_PRIVATE) }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopFirewall()
            stopSelf()
            return START_NOT_STICKY
        }

        // Android can start this service itself in Always-on VPN mode, with a null intent.
        startForeground(NOTIFICATION_ID, notification())
        val packages = if (intent?.hasExtra(EXTRA_PACKAGES) == true) {
            intent.getStringArrayListExtra(EXTRA_PACKAGES).orEmpty()
        } else {
            prefs.getStringSet(KEY_BLOCKED, emptySet()).orEmpty().toList()
        }
        configureTunnel(packages)
        return START_STICKY
    }

    private fun configureTunnel(packages: List<String>) {
        stopTunnelOnly()
        try {
            val builder = Builder()
                .setSession("Blocer — изоляция приложений")
                .setMtu(1500)
                .addAddress("10.77.0.1", 32)
                .addRoute("0.0.0.0", 0)
                .addAddress("fd77::1", 128)
                .addRoute("::", 0)

            // With an empty/obsolete list keep a harmless VPN containing only Blocer itself.
            // This lets Always-on remain connected without routing other apps into the tunnel.
            val requestedPackages = packages
                .asSequence()
                .filter { it.isNotBlank() && it != packageName }
                .distinct()
                .toList()
            val routedPackages = requestedPackages.ifEmpty { listOf(packageName) }

            var added = 0
            routedPackages.forEach { appPackage ->
                try {
                    builder.addAllowedApplication(appPackage)
                    added++
                } catch (_: Exception) {
                    // Ignore apps that have since been uninstalled.
                }
            }
            if (added == 0) builder.addAllowedApplication(packageName)

            val established = builder.establish()
            if (established == null) {
                setVpnEnabled(false)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return
            }

            tunnel = established
            setVpnEnabled(true)

            val descriptor = established.fileDescriptor
            running.set(true)
            reader = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                FileInputStream(descriptor).use { input ->
                    // MTU is 1500, so a small reusable buffer is enough; read() blocks while idle.
                    val buffer = ByteArray(2048)
                    try {
                        while (running.get()) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            // Deliberately discard packets. No packet is forwarded to the network.
                        }
                    } catch (_: Exception) {
                        // Closing the TUN descriptor while stopping the service is expected.
                    }
                }
            }, "Blocer-VpnDrop").apply {
                isDaemon = true
                start()
            }
        } catch (_: Exception) {
            stopTunnelOnly()
            setVpnEnabled(false)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun setVpnEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_VPN_ENABLED, enabled).apply()
    }

    private fun stopTunnelOnly() {
        running.set(false)
        runCatching { tunnel?.close() }
        tunnel = null
        reader = null
    }

    private fun stopFirewall() {
        stopTunnelOnly()
        setVpnEnabled(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun notification(): Notification {
        val channelId = "blocer_firewall"
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(channelId, "Blocer", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, channelId)
            else @Suppress("DEPRECATION") Notification.Builder(this)
        return builder.setContentTitle("Blocer активен")
            .setContentText("Сетевой доступ выбранных приложений заблокирован")
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentIntent(openApp)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        stopFirewall()
        super.onDestroy()
    }

    override fun onRevoke() {
        stopFirewall()
        stopSelf()
        super.onRevoke()
    }

    companion object {
        const val ACTION_START = "ru.soscreate.blocer.START"
        const val ACTION_STOP = "ru.soscreate.blocer.STOP"
        const val EXTRA_PACKAGES = "packages"
        private const val PREFS_NAME = "blocer"
        private const val KEY_BLOCKED = "blocked_packages"
        private const val KEY_VPN_ENABLED = "vpn_enabled"
        private const val NOTIFICATION_ID = 11
    }
}
