package com.workbuddy.netprobe

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var tvAddress: TextView
    private lateinit var tvSignal: TextView
    private lateinit var tvStatus: TextView
    private lateinit var btnToggle: Button

    private val refresh = object : Runnable {
        override fun run() {
            if (SignalBus.running) {
                try {
                    val o = JSONObject(SignalBus.latest)
                    tvSignal.text = buildReadout(o)
                } catch (_: Exception) {
                    tvSignal.text = "等待首次采样..."
                }
                val err = SignalBus.error
                if (err != null) {
                    tvStatus.text = "状态：$err"
                }
                handler.postDelayed(this, 1000L)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvAddress = findViewById(R.id.tvAddress)
        tvSignal = findViewById(R.id.tvSignal)
        tvStatus = findViewById(R.id.tvStatus)
        btnToggle = findViewById(R.id.btnToggle)

        tvAddress.text = "本机地址：" + localIp() + ":" + SignalBus.serverPort
        btnToggle.setOnClickListener {
            if (SignalBus.running) stopCollector() else startCollector()
        }
        requestPermissionsIfNeeded()
    }

    override fun onResume() {
        super.onResume()
        syncUi()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun syncUi() {
        if (SignalBus.running) {
            btnToggle.text = "停止采集服务"
            tvStatus.text = "状态：运行中 · 在小程序「监测」页填入上方地址"
            handler.removeCallbacks(refresh)
            handler.post(refresh)
        } else {
            btnToggle.text = "启动采集服务"
            val err = SignalBus.error
            if (err != null) {
                tvStatus.text = "状态：$err"
            } else if (!hasLocationPermission()) {
                tvStatus.text = "状态：未启动（请先授予定位权限）"
            } else {
                tvStatus.text = "状态：权限已就绪，点击启动采集"
            }
        }
    }

    private fun hasLocationPermission(): Boolean {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestPermissionsIfNeeded() {
        val needed = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = needed.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 1001)
        } else {
            syncUi()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != 1001) return
        var fineGranted = false
        var coarseGranted = false
        permissions.forEachIndexed { i, p ->
            val ok = i < grantResults.size && grantResults[i] == PackageManager.PERMISSION_GRANTED
            if (p == Manifest.permission.ACCESS_FINE_LOCATION && ok) fineGranted = true
            if (p == Manifest.permission.ACCESS_COARSE_LOCATION && ok) coarseGranted = true
        }
        if (fineGranted || coarseGranted) {
            if (!fineGranted) {
                Toast.makeText(this, "建议授予「精确位置」以获取完整小区测量值", Toast.LENGTH_LONG).show()
            }
            syncUi()
        } else {
            tvStatus.text = "状态：缺少定位权限，无法读取小区信号"
            Toast.makeText(this, "需要定位权限才能读取蜂窝小区测量值", Toast.LENGTH_LONG).show()
        }
    }

    private fun startCollector() {
        if (!hasLocationPermission()) {
            requestPermissionsIfNeeded()
            return
        }
        val ok = ProbeService.start(this, SignalBus.serverPort)
        if (ok) {
            syncUi()
        } else {
            tvStatus.text = "状态：${SignalBus.error ?: "启动失败"}"
            Toast.makeText(this, SignalBus.error ?: "启动失败", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopCollector() {
        handler.removeCallbacksAndMessages(null)
        ProbeService.stop(this)
        SignalBus.running = false
        tvSignal.text = "—"
        syncUi()
    }

    private fun buildReadout(o: JSONObject): String {
        fun show(key: String, suffix: String): String {
            return if (o.has(key)) "${o.optInt(key)} $suffix" else "--"
        }
        return "制式：${o.optString("rat", "unknown").uppercase()}    运营商：${o.optString("operator", "--")}\n" +
            "RSRP：${show("rsrp", "dBm")}    SINR：${show("sinr", "dB")}\n" +
            "RSRQ：${show("rsrq", "dB")}    RSSI：${show("rssi", "dBm")}\n" +
            "PCI：${show("pci", "")}    ARFCN：${show("arfcn", "")}    TA：${show("ta", "")}\n" +
            "频段：${o.optString("band", "--")}    可见小区：${o.optInt("cellCount", 0)}"
    }

    private fun localIp(): String {
        try {
            val en = NetworkInterface.getNetworkInterfaces()
            while (en.hasMoreElements()) {
                val ni = en.nextElement()
                if (ni.isLoopback || !ni.isUp || ni.name.startsWith("dummy") || ni.name.contains("vpn")) continue
                val addrs = ni.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address && !a.isLoopbackAddress && !a.isLinkLocalAddress) {
                        return a.hostAddress ?: "未获取"
                    }
                }
            }
        } catch (_: Exception) {}
        return "未获取（请连接 Wi-Fi）"
    }
}
