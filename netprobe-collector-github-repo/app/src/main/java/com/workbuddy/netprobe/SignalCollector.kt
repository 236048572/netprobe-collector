package com.workbuddy.netprobe

import android.annotation.RequiresApi
import android.annotation.SuppressLint
import android.os.Build
import android.telephony.CellIdentityLte
import android.telephony.CellIdentityNr
import android.telephony.CellInfo
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellSignalStrengthLte
import android.telephony.CellSignalStrengthNr
import android.telephony.TelephonyManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * 读取小区级无线测量值（来自 TelephonyManager.getAllCellInfo()）。
 * 微信小程序标准 API 无法获取 RSRP/SINR/RSRQ/PCI/ARFCN，需由本采集端在局域网内提供。
 *
 * 兼容要点：
 * 1. Android 各厂商 RIL 上报口径存在差异，未知值统一用 Int.MAX_VALUE 表示，
 *    这里全部按合理物理范围过滤，避免把 2147483647 当成"最强信号"写入结果。
 * 2. 所有 NR(5G) 类引用隔离在 @RequiresApi(Q) 方法中，minSdk 26 设备不会触发类解析。
 */
object SignalCollector {

    private const val UNKNOWN = Int.MAX_VALUE

    @SuppressLint("MissingPermission")
    fun snapshot(tm: TelephonyManager): JSONObject {
        val out = JSONObject()
        out.put("ts", System.currentTimeMillis())
        out.put("rat", "unknown")

        val operator = try { tm.networkOperator } catch (_: Exception) { null }
        if (isValidOperator(operator)) {
            out.put("operator", operator!!.substring(0, 3) + "-" + operator.substring(3))
        }

        val cells = safeCells(tm)
        if (cells.isEmpty()) return out

        val registered = cells.filter { isRegistered(it, operator) }
        val pool = if (registered.isNotEmpty()) registered else cells
        val best = pool.maxByOrNull { score(it) } ?: return out
        fillFrom(best, out)
        out.put("cellCount", cells.size)
        return out
    }

    /** 返回当前可见的所有小区，用于 /api/cells 排查邻区与载波聚合情况 */
    @SuppressLint("MissingPermission")
    fun allCells(tm: TelephonyManager): JSONObject {
        val out = JSONObject()
        out.put("ts", System.currentTimeMillis())
        val operator = try { tm.networkOperator } catch (_: Exception) { null }
        val cells = safeCells(tm)
        val arr = JSONArray()
        cells.forEach { info ->
            val item = JSONObject()
            item.put("registered", isRegistered(info, operator))
            fillFrom(info, item)
            arr.put(item)
        }
        out.put("cells", arr)
        return out
    }

    @SuppressLint("MissingPermission")
    private fun safeCells(tm: TelephonyManager): List<CellInfo> {
        return try {
            tm.allCellInfo?.filterNotNull() ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun isValidOperator(op: String?): Boolean {
        if (op == null || op.length < 5) return false
        val mcc = op.substring(0, 3).toIntOrNull() ?: return false
        return mcc in 100..999
    }

    private fun isRegistered(info: CellInfo, operator: String?): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return try { info.isRegistered } catch (_: Exception) { false }
        }
        if (!isValidOperator(operator)) return false
        val mcc = operator!!.substring(0, 3).toInt()
        val mnc = operator.substring(3).toIntOrNull() ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && nrRegistered(info, mcc, mnc)) return true
        val id = info.cellIdentity as? CellIdentityLte ?: return false
        return id.mcc == mcc && id.mnc == mnc
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun nrRegistered(info: CellInfo, mcc: Int, mnc: Int): Boolean {
        val id = info.cellIdentity as? CellIdentityNr ?: return false
        return id.mcc == mcc && id.mnc == mnc
    }

    /** 按 RSRP 选最强；无效值排到最低，避免 Int.MAX_VALUE 抢占 */
    private fun score(info: CellInfo): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            nrRsrp(info)?.let { return it }
        }
        return when (val s = info.cellSignalStrength) {
            is CellSignalStrengthLte -> valid(s.rsrp, -180, -40) ?: Int.MIN_VALUE
            else -> valid(s?.dbm, -180, -20) ?: Int.MIN_VALUE
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun nrRsrp(info: CellInfo): Int? {
        val s = info.cellSignalStrength as? CellSignalStrengthNr ?: return null
        return valid(s.ssRsrp, -180, -40)
    }

    @SuppressLint("MissingPermission")
    private fun fillFrom(info: CellInfo, out: JSONObject) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && fillNr(info, out)) return

        if (info is CellInfoLte) {
            val id = info.cellIdentity ?: return
            val s = info.cellSignalStrength ?: return
            out.put("rat", "LTE")
            putIf(out, "rsrp", valid(s.rsrp, -180, -40))
            // rssnr 即 LTE SNR/SINR(dB)。部分机型 RIL 按 0.1 dB 上报（如 130 表示 13 dB）
            val rawSnr = s.rssnr
            val sinr = if (rawSnr in -40..40) rawSnr else {
                valid(rawSnr / 10, -40, 40)
            }
            putIf(out, "sinr", sinr)
            putIf(out, "rsrq", valid(s.rsrq, -30, 0))
            putIf(out, "rssi", valid(s.rssi, -120, 0))
            putIf(out, "pci", valid(id.pci, 0, 503))
            putIf(out, "arfcn", valid(id.earfcn, 0, 262143))
            putIf(out, "ta", valid(s.timingAdvance, 0, 1282))
            // CellIdentityLte.getBands() 自 API 28 引入
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val bands = try { id.bands } catch (_: Exception) { null }
                if (!bands.isNullOrEmpty()) {
                    out.put("band", "Band " + bands.joinToString("/"))
                }
            }
            return
        }

        out.put("rat", (info.javaClass.simpleName.removePrefix("CellInfo").removeSuffix("Info")).uppercase())
        putIf(out, "rssi", valid(info.cellSignalStrength?.dbm, -180, -20))
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun fillNr(info: CellInfo, out: JSONObject): Boolean {
        if (info !is CellInfoNr) return false
        val id = info.cellIdentity as? CellIdentityNr ?: return false
        val s = info.cellSignalStrength as? CellSignalStrengthNr ?: return false
        out.put("rat", "NR")
        putIf(out, "rsrp", valid(s.ssRsrp, -180, -40))
        putIf(out, "sinr", valid(s.ssSinr, -40, 40))
        putIf(out, "rsrq", valid(s.ssRsrq, -30, 0))
        putIf(out, "rssi", valid(s.ssRssi, -120, 0))
        putIf(out, "pci", valid(id.pci, 0, 1007))
        putIf(out, "arfcn", valid(id.nrarfcn, 0, 3279165))
        // CellIdentityNr.getBands() 自 API 31 引入，优先用系统频段信息
        val bands = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try { id.bands } catch (_: Exception) { null }
        } else {
            null
        }
        out.put("band", if (!bands.isNullOrEmpty()) {
            bands.joinToString("/") { "n$it" }
        } else {
            "n" + bandFromArfcn(id.nrarfcn)
        })
        return true
    }

    private fun valid(v: Int?, min: Int, max: Int): Int? {
        return if (v == null || v == UNKNOWN || v !in min..max) null else v
    }

    private fun putIf(out: JSONObject, key: String, value: Int?) {
        if (value != null) out.put(key, value)
    }

    /**
     * 由 NR ARFCN 推断常见频段（仅作系统未提供 bands 时的兜底，部分频段区间重叠）。
     * 参考 3GPP TS 38.101：FR1 每 5 kHz 一个 ARFCN，FR2 每 120 kHz。
     */
    private fun bandFromArfcn(arfcn: Int): String {
        return when (arfcn) {
            in 0..599999 -> when (arfcn) {
                in 140000..145000 -> "8"
                in 173000..177000 -> "5"
                in 366000..379000 -> "3"
                in 386000..398000 -> "2"
                in 422000..434000 -> "1"
                in 499200..537999 -> "41/7"
                in 620000..653333 -> "78"
                in 653334..680000 -> "77"
                in 690000..704000 -> "79"
                in 926000..966000 -> "28"
                else -> "?"
            }
            in 2000000..2166666 -> when (arfcn) {
                in 2060000..2110000 -> "258"
                in 2110001..2166666 -> "261"
                else -> "?"
            }
            else -> "?"
        }
    }
}
