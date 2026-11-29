package com.syncora.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.UUID

/**
 * Syncora Foreground Service — keeps PhoneFileServer running cleanly while
 * connected to your PC so Phone folders & movies stay accessible over LAN.
 */
class SyncoraBridgeService : Service() {

    companion object {
        const val CHANNEL_ID = "syncora_bridge_channel"
        const val PORT = 8766
        @Volatile var currentToken: String = UUID.randomUUID().toString().replace("-", "").take(16)
        @Volatile var serverUrl: String = ""
    }

    private var fileServer: PhoneFileServer? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val notif = buildNotification()
        startForeground(101, notif)

        val ip = getLocalIpv4()
        serverUrl = "http://$ip:$PORT"
        fileServer = PhoneFileServer(port = PORT, authToken = currentToken).apply { start() }
    }

    override fun onDestroy() {
        fileServer?.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Syncora PC Bridge",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("Syncora Bridge Active")
            .setContentText("Phone storage & companion connected over local Wi-Fi")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .build()
    }

    private fun getLocalIpv4(): String {
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        return addr.hostAddress ?: continue
                    }
                }
            }
        } catch (_: Exception) {}
        return "127.0.0.1"
    }
}
