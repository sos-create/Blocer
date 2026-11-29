package ru.soscreate.blocer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import java.io.FileInputStream
import java.util.concurrent.atomic.AtomicBoolean

class IsolationVpnService : VpnService() {
    private var tunnel: ParcelFileDescriptor? = null
    private var reader: Thread? = null
    private val running = AtomicBoolean(false)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopFirewall()
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION_ID, notification())
        val packages = intent?.getStringArrayListExtra(EXTRA_PACKAGES).orEmpty()
        configureTunnel(packages)
        return START_STICKY
    }

    private fun configureTunnel(packages: List<String>) {
        stopTunnelOnly()
        if (packages.isEmpty()) {
            stopSelf()
            return
        }
        try {
            val builder = Builder()
                .setSession("Blocer — изоляция приложений")
                .setMtu(1500)
                .addAddress("10.77.0.1", 32)
                .addRoute("0.0.0.0", 0)
                .addAddress("fd77:bloc:er::1", 128)
                .addRoute("::", 0)
            var added = 0
            packages.forEach { pkg ->
                try {
                    builder.addAllowedApplication(pkg)
                    added++
                } catch (_: Exception) { }
            }
            if (added == 0) {
                stopSelf()
                return
            }
            tunnel = builder.establish()
            if (tunnel == null) {
                stopSelf()
                return
            }
            running.set(true)
            val fd = tunnel!!.fileDescriptor
            reader = Thread {
                val input = FileInputStream(fd)
                val buffer = ByteArray(32767)
                try {
                    while (running.get()) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        // Deliberately discard packets: no packet is forwarded to the network.
                    }
                } catch (_: Exception) {
                } finally {
                    runCatching { input.close() }
                }
            }.apply { name = "Blocer-VpnDrop"; isDaemon = true; start() }
        } catch (_: Exception) {
            stopTunnelOnly()
            stopSelf()
        }
    }

    private fun stopTunnelOnly() {
        running.set(false)
        runCatching { tunnel?.close() }
        tunnel = null
        reader = null
    }

    private fun stopFirewall() {
        stopTunnelOnly()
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
        private const val NOTIFICATION_ID = 11
    }
}
