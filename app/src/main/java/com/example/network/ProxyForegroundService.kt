package com.example.network

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.R

/**
 * 前台保活服务：防止手机A 锁屏或切到后台时，HTTP/HTTPS 代理 Socket 被系统休眠回收。
 */
class ProxyForegroundService : Service() {

    companion object {
        private const val CHANNEL_ID = "relaylink_proxy_channel"
        private const val NOTIF_ID = 1001
        private const val EXTRA_ENDPOINT = "extra_endpoint"
        private const val ACTION_STOP = "com.example.action.STOP_PROXY_NOTIF"

        fun start(context: Context, endpoint: String) {
            val intent = Intent(context, ProxyForegroundService::class.java).apply {
                putExtra(EXTRA_ENDPOINT, endpoint)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ProxyForegroundService::class.java))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        createNotificationChannel()
        val endpoint = intent?.getStringExtra(EXTRA_ENDPOINT) ?: "192.168.49.1:8080"
        val notification = buildNotification(endpoint)
        startForeground(NOTIF_ID, notification)
        return START_STICKY
    }

    private fun buildNotification(endpoint: String): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingOpen = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_relay_notif)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText("监听地址: $endpoint · 正在转发手机B网络流量")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pendingOpen)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "保持 Wi-Fi Direct HTTP/HTTPS 代理服务在后台持续运行"
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }
}
