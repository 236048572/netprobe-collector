package com.workbuddy.netprobe

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.telephony.TelephonyManager
import org.json.JSONObject

object SignalBus {
    @Volatile var latest: String = "{}"
    @Volatile var serverPort: Int = 8080
    @Volatile var running: Boolean = false
    @Volatile var error: String? = null
}

class ProbeService : Service() {

    private var server: LocalHttpServer? = null
    private val handler = Handler(Looper.getMainLooper())
    private var ticks = 0
    private val tick = object : Runnable {
        override fun run() {
            try {
                val tm = getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
                val snap = SignalCollector.snapshot(tm)
                server?.latestSignal = snap
                SignalBus.latest = snap.toString()
                SignalBus.error = null
                ticks++
                if (ticks % 5 == 0) {
                    val nm = getSystemService(NotificationManager::class.java)
                    nm.notify(1, buildNotification(snap))
                }
            } catch (e: Exception) {
                SignalBus.error = "采样失败：${e.message}"
                SignalBus.latest = JSONObject()
                    .put("rat", "error")
                    .put("ts", System.currentTimeMillis()).toString()
            }
            handler.postDelayed(this, 1000L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android 8+ 必须先 startForeground，再启动耗时组件
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    1, buildNotification(null),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION or ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(1, buildNotification(null))
            }
        } catch (e: Exception) {
            SignalBus.error = "前台服务启动失败：${e.message}"
            SignalBus.running = false
            stopSelf()
            return START_NOT_STICKY
        }

        if (server == null) {
            val tm = getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
            val http = LocalHttpServer(SignalBus.serverPort, tm)
            if (http.start()) {
                server = http
                SignalBus.error = null
                SignalBus.running = true
                handler.removeCallbacksAndMessages(null)
                handler.post(tick)
            } else {
                SignalBus.error = http.lastError
                SignalBus.running = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        server?.stop()
        server = null
        SignalBus.running = false
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "网络路测采集", NotificationManager.IMPORTANCE_LOW)
            ch.description = "持续采集蜂窝信号并提供局域网测速服务"
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun buildNotification(snap: JSONObject?): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val detail = if (snap != null) {
            val rsrp = if (snap.has("rsrp")) "${snap.optInt("rsrp")} dBm" else "无服务小区"
            val sinr = if (snap.has("sinr")) "${snap.optInt("sinr")} dB" else "--"
            "RSRP $rsrp · SINR $sinr · 端口 ${SignalBus.serverPort}"
        } else {
            "局域网端口 ${SignalBus.serverPort} · 正在采集 RSRP / SINR"
        }
        return builder
            .setContentTitle("网络路测采集运行中")
            .setContentText(detail)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "netprobe_channel"

        fun start(context: Context, port: Int = 8080): Boolean {
            SignalBus.serverPort = port
            SignalBus.error = null
            val intent = Intent(context, ProbeService::class.java)
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                true
            } catch (e: Exception) {
                SignalBus.error = "无法启动服务：${e.message}"
                false
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ProbeService::class.java))
        }
    }
}
