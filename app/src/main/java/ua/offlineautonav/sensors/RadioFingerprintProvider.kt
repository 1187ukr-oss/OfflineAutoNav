package ua.offlineautonav.sensors

import android.content.pm.PackageManager
import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.telephony.CellInfo
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.CellIdentityNr
import android.telephony.TelephonyManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import ua.offlineautonav.core.BlackBoxLogger
import ua.offlineautonav.core.LatLon
import ua.offlineautonav.core.LogCat
import ua.offlineautonav.data.RegionRepository
import kotlin.math.pow

/**
 * Cell ID (5G/4G/3G/2G) та Wi-Fi BSSID: холодний старт без GPS і геофенс проти спуфінгу.
 * Координати вишок — з таблиці cells пакета регіону (імпорт OpenCellID).
 */
class RadioFingerprintProvider(
    private val context: Context,
    private val regions: RegionRepository,
    private val log: BlackBoxLogger
) : RadioLocationProvider {
    private val _snapshot = MutableStateFlow<RadioSnapshot?>(null)
    override val snapshot: StateFlow<RadioSnapshot?> = _snapshot
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var lastMcc: Int? = null

    override fun start() {
        if (job?.isActive == true) return
        job = scope.launch {
            while (isActive) {
                runCatching { scan() }.onFailure {
                    log.throttled("radio", 300_000, "W", LogCat.GNSS, "Сканування вишок: ${it.message}")
                }
                delay(5000)
            }
        }
    }

    override fun stop() {
        job?.cancel()
        job = null
    }

    @SuppressLint("MissingPermission")
    private fun scan() {
        val hasTel = context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
        val tm = if (hasTel) context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager else null
        val cells = ArrayList<CellObservation>()
        val infos: List<CellInfo> = try {
            tm?.allCellInfo ?: emptyList()
        } catch (e: Throwable) {
            emptyList()
        }
        for (ci in infos) parse(ci)?.let { cells.add(it) }
        val wifiCount = try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI)) wm?.scanResults?.size ?: 0 else 0
        } catch (e: Throwable) {
            0
        }
        // Зважений центроїд відомих вишок
        var sw = 0.0
        var lat = 0.0
        var lon = 0.0
        var accSum = 0.0
        for (c in cells) {
            val loc = regions.cellLocation(c.mcc, c.mnc, c.area, c.cid) ?: continue
            val w = (1.0 / loc.second) * 10.0.pow((c.dbm + 120).coerceIn(0, 80) / 40.0)
            lat += loc.first.lat * w
            lon += loc.first.lon * w
            accSum += loc.second * w
            sw += w
        }
        val est = if (sw > 0) LatLon(lat / sw, lon / sw) else null
        val acc = if (sw > 0) accSum / sw else null
        val snap = RadioSnapshot(System.currentTimeMillis(), cells, wifiCount, est, acc)
        _snapshot.value = snap
        val mcc = snap.servingMcc
        if (mcc != null && mcc != lastMcc) {
            log.i(LogCat.GNSS, "Мережа: MCC $mcc, вишок ${cells.size}, Wi-Fi ${wifiCount}")
            lastMcc = mcc
        }
    }

    @Suppress("DEPRECATION")
    private fun parse(ci: CellInfo): CellObservation? {
        return when {
            ci is CellInfoLte -> {
                val id = ci.cellIdentity
                val mcc = if (Build.VERSION.SDK_INT >= 28) id.mccString?.toIntOrNull() else id.mcc.takeIf { it in 1..999 }
                val mnc = if (Build.VERSION.SDK_INT >= 28) id.mncString?.toIntOrNull() else id.mnc.takeIf { it in 0..999 }
                if (mcc == null || mnc == null || id.ci == Int.MAX_VALUE) null
                else CellObservation(mcc, mnc, id.tac, id.ci.toLong(), ci.cellSignalStrength.dbm, "4G", ci.isRegistered)
            }
            Build.VERSION.SDK_INT >= 29 && ci is CellInfoNr -> {
                val id = ci.cellIdentity as CellIdentityNr
                val mcc = id.mccString?.toIntOrNull()
                val mnc = id.mncString?.toIntOrNull()
                if (mcc == null || mnc == null) null
                else CellObservation(mcc, mnc, id.tac, id.nci, ci.cellSignalStrength.dbm, "5G", ci.isRegistered)
            }
            ci is CellInfoWcdma -> {
                val id = ci.cellIdentity
                val mcc = if (Build.VERSION.SDK_INT >= 28) id.mccString?.toIntOrNull() else id.mcc.takeIf { it in 1..999 }
                val mnc = if (Build.VERSION.SDK_INT >= 28) id.mncString?.toIntOrNull() else id.mnc.takeIf { it in 0..999 }
                if (mcc == null || mnc == null || id.cid == Int.MAX_VALUE) null
                else CellObservation(mcc, mnc, id.lac, id.cid.toLong(), ci.cellSignalStrength.dbm, "3G", ci.isRegistered)
            }
            ci is CellInfoGsm -> {
                val id = ci.cellIdentity
                val mcc = if (Build.VERSION.SDK_INT >= 28) id.mccString?.toIntOrNull() else id.mcc.takeIf { it in 1..999 }
                val mnc = if (Build.VERSION.SDK_INT >= 28) id.mncString?.toIntOrNull() else id.mnc.takeIf { it in 0..999 }
                if (mcc == null || mnc == null || id.cid == Int.MAX_VALUE) null
                else CellObservation(mcc, mnc, id.lac, id.cid.toLong(), ci.cellSignalStrength.dbm, "2G", ci.isRegistered)
            }
            else -> null
        }
    }
}
