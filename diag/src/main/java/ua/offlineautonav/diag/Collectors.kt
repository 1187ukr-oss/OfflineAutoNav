package ua.offlineautonav.diag

import android.app.ActivityManager
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.usb.UsbManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.telephony.CellInfo
import android.telephony.CellInfoCdma
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoWcdma
import android.telephony.TelephonyManager
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Збирачі статичної та періодичної інформації. Кожна функція повертає текст і не кидає винятків. */
object Collectors {

    val CAN_ACTIONS = listOf(
        "com.syu.canbus.action", "com.syu.ms.canbus", "com.syu.radio", "com.fyt.boot.ACCON", "com.fyt.boot.ACCOFF",
        "com.glsx.boot.ACCON", "com.glsx.boot.ACCOFF", "android.intent.action.ACC_ON", "android.intent.action.ACC_OFF",
        "com.teyes.canbus", "com.teyes.can.data", "com.ts.can.BROADCAST", "com.android.canbus", "com.canbus.data",
        "com.microntek.canbus", "com.microntek.irkeyDown", "com.microntek.bootcheck", "com.hzbhd.canbus", "com.nwd.can",
        "com.car.canbus", "android.intent.action.CANBUS", "com.syu.steer", "com.syu.speed",
        "android.intent.action.REVERSE_ON", "android.intent.action.REVERSE_OFF", "com.fyt.reverse", "com.android.rearview",
        "android.intent.action.MEDIA_BUTTON", "com.zjinnova.zlink", "com.android.music.metachanged"
    )

    private fun has(ctx: Context, perm: String) =
        safe(false) { ctx.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED }

    // ---------- Пристрій ----------
    fun deviceInfo(ctx: Context): String {
        val sb = StringBuilder()
        sb.appendLine("Виробник: ${Build.MANUFACTURER}; Модель: ${Build.MODEL}; Бренд: ${Build.BRAND}")
        sb.appendLine("BOARD=${Build.BOARD} HARDWARE=${Build.HARDWARE} PRODUCT=${Build.PRODUCT} DEVICE=${Build.DEVICE}")
        sb.appendLine("DISPLAY=${Build.DISPLAY}")
        sb.appendLine("FINGERPRINT=${Build.FINGERPRINT}")
        sb.appendLine("ABI: ${Build.SUPPORTED_ABIS.joinToString(", ")}")
        sb.appendLine("Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}), security patch ${safe("?") { Build.VERSION.SECURITY_PATCH }}")
        safe(Unit) {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            sb.appendLine("ОЗП: усього ${mi.totalMem / 1048576} МБ, вільно ${mi.availMem / 1048576} МБ, isLowRamDevice=${am.isLowRamDevice}")
        }
        safe(Unit) {
            val st = StatFs(Environment.getDataDirectory().path)
            sb.appendLine("Пам'ять: вільно ${st.availableBytes / 1048576} МБ із ${st.totalBytes / 1048576} МБ")
        }
        safe(Unit) {
            val dm = ctx.resources.displayMetrics
            sb.appendLine("Екран: ${dm.widthPixels}x${dm.heightPixels}, density=${dm.density} (${dm.densityDpi} dpi)")
        }
        sb.appendLine("Ядер процесора: ${Runtime.getRuntime().availableProcessors()}")
        return sb.toString()
    }

    fun getprop(): String {
        val sb = StringBuilder()
        try {
            val p = Runtime.getRuntime().exec("getprop")
            p.inputStream.bufferedReader().useLines { seq ->
                var n = 0
                for (l in seq) {
                    if (n++ >= 300) break
                    sb.appendLine(l)
                }
            }
        } catch (t: Throwable) {
            sb.appendLine("getprop недоступний: ${t.message}")
        }
        return sb.toString()
    }

    // ---------- Пакети ----------
    private val WEAK = listOf("can", "canbus", "syu", "fyt", "teyes", "car", "obd", "avm", "360", "dvr", "camera", "cam",
        "radio", "bt", "bluetooth", "gps", "navi", "mcu", "vehicle", "auto")
    private val STRONG = Regex("(canbus|(^|[._ -])can([._ -]|$)|syu|fyt|teyes|obd|avm|mcu|vehicle|glsx|microntek|hzbhd|nwd|zlink|carlink|rearview|reverse)")

    fun packagesScan(ctx: Context): String {
        val sb = StringBuilder()
        try {
            val pm = ctx.packageManager
            val all = pm.getInstalledPackages(0)
            var n = 0
            sb.appendLine("Усього встановлено пакетів: ${all.size}")
            for (pi in all) {
                if (n >= 90) { sb.appendLine("... (обмежено 90)"); break }
                val pkg = pi.packageName
                if (pkg == ctx.packageName) continue
                val label = safe("") { pm.getApplicationLabel(pi.applicationInfo!!).toString() }
                val hay = (pkg + " " + label).lowercase()
                if (WEAK.none { hay.contains(it) }) continue
                n++
                val strong = STRONG.containsMatchIn(hay)
                sb.appendLine("* $pkg | $label | v${pi.versionName}${if (strong) " | [ВАЖЛИВО]" else ""}")
                if (strong) sb.append(packageDetails(ctx, pkg))
            }
        } catch (t: Throwable) {
            sb.appendLine("помилка сканування пакетів: ${t.message}")
        }
        return sb.toString()
    }

    fun packageDetails(ctx: Context, pkg: String): String {
        val sb = StringBuilder()
        try {
            val flags = PackageManager.GET_RECEIVERS or PackageManager.GET_SERVICES or
                PackageManager.GET_PROVIDERS or PackageManager.GET_PERMISSIONS
            val pi = ctx.packageManager.getPackageInfo(pkg, flags)
            var left = 40
            fun add(kind: String, v: String?) {
                if (left-- > 0 && v != null) sb.appendLine("    $kind: $v")
            }
            pi.receivers?.filter { it.exported }?.forEach { add("receiver", it.name) }
            pi.services?.filter { it.exported }?.forEach { add("service", it.name) }
            pi.providers?.forEach { add("provider", it.authority) }
            pi.permissions?.forEach { add("оголошує дозвіл", it.name) }
            pi.requestedPermissions?.forEach { add("запитує дозвіл", it) }
        } catch (t: Throwable) {
            sb.appendLine("    (деталі недоступні: ${t.message})")
        }
        return sb.toString()
    }

    /** Короткий перелік пакетів для підсумку (суворі збіги). */
    fun carPackages(ctx: Context): List<String> = safe(emptyList()) {
        val pm = ctx.packageManager
        pm.getInstalledPackages(0).map { it.packageName }
            .filter { it != ctx.packageName && STRONG.containsMatchIn(it.lowercase()) }.take(15)
    }

    // ---------- Датчики ----------
    fun sensorsList(ctx: Context): String {
        val sb = StringBuilder()
        safe(Unit) {
            val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
            val l = sm.getSensorList(Sensor.TYPE_ALL)
            sb.appendLine("Датчиків: ${l.size}")
            for (s in l) {
                sb.appendLine("type=${s.type} (${safe("") { s.stringType }}) ${s.name} | ${s.vendor} | max=${s.maximumRange} res=${s.resolution} minDelay=${s.minDelay}")
            }
        }
        return sb.toString()
    }

    fun hasSensor(ctx: Context, type: Int): Boolean = safe(false) {
        (ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager).getDefaultSensor(type) != null
    }

    // ---------- Камери ----------
    private fun facingName(f: Int?) = when (f) {
        CameraCharacteristics.LENS_FACING_FRONT -> "передня"
        CameraCharacteristics.LENS_FACING_BACK -> "задня"
        CameraCharacteristics.LENS_FACING_EXTERNAL -> "зовнішня"
        else -> "невідомо"
    }

    fun cameraInfo(ctx: Context): String {
        val sb = StringBuilder()
        try {
            val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val ids = cm.cameraIdList
            sb.appendLine("Camera2: ${ids.size} камер(и)")
            for (id in ids) {
                try {
                    val c = cm.getCameraCharacteristics(id)
                    val sizes = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                        ?.getOutputSizes(ImageFormat.YUV_420_888)?.sortedByDescending { it.width * it.height }?.take(3)
                        ?.joinToString(",") { "${it.width}x${it.height}" }
                    val lvl = c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
                    sb.appendLine("  id=$id: ${facingName(c.get(CameraCharacteristics.LENS_FACING))}, рівень=$lvl, розміри: $sizes")
                } catch (t: Throwable) {
                    sb.appendLine("  id=$id: помилка ${t.message}")
                }
            }
        } catch (t: Throwable) {
            sb.appendLine("Camera2 недоступна: ${t.message}")
        }
        safe(Unit) { sb.appendLine("Старе API Camera: ${@Suppress("DEPRECATION") android.hardware.Camera.getNumberOfCameras()} камер(и)") }
        return sb.toString()
    }

    fun cameraSummary(ctx: Context): String = safe("недоступно") {
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val ids = cm.cameraIdList
        if (ids.isEmpty()) "немає" else ids.joinToString("; ", "${ids.size} (", ")") { id ->
            val f = facingName(cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING))
            val t = Stats.get("cam.$id")
            "id$id $f" + (if (t != null) ": $t" else ": не перевірялась")
        }
    }

    // ---------- USB / порти ----------
    fun usbInfo(ctx: Context): String {
        val sb = StringBuilder()
        try {
            val um = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
            val l = um.deviceList.values
            sb.appendLine("USB-пристроїв: ${l.size}")
            for (d in l) {
                val ifs = (0 until d.interfaceCount).joinToString(",") { "0x" + Integer.toHexString(d.getInterface(it).interfaceClass) }
                val man = safe("?") { d.manufacturerName ?: "?" }
                val prod = safe("?") { d.productName ?: "?" }
                sb.appendLine("  ${d.deviceName} VID=0x${Integer.toHexString(d.vendorId)} PID=0x${Integer.toHexString(d.productId)} клас=${d.deviceClass} інтерфейси=[$ifs] $man / $prod" +
                    (if (ifs.contains("0xe")) " <- відеокамера UVC" else "") +
                    (if (ifs.contains("0xa") || ifs.contains("0x2")) " <- послідовний порт CDC" else ""))
            }
        } catch (t: Throwable) {
            sb.appendLine("USB недоступний: ${t.message}")
        }
        return sb.toString()
    }

    fun usbSummary(ctx: Context): String = safe("недоступно") {
        val um = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
        val l = um.deviceList.values
        if (l.isEmpty()) "немає підключених" else l.joinToString("; ") {
            "VID ${Integer.toHexString(it.vendorId)}:PID ${Integer.toHexString(it.productId)} ${safe("") { it.productName ?: "" }}"
        }
    }

    fun serialPorts(): String {
        val sb = StringBuilder()
        safe(Unit) {
            val pref = listOf("ttyS", "ttyUSB", "ttyACM", "ttyMT", "ttyHS", "ttyAMA", "can")
            val fs = File("/dev").listFiles()?.filter { f -> pref.any { f.name.startsWith(it) } }?.sortedBy { it.name }.orEmpty()
            sb.appendLine("Послідовні порти / CAN у /dev: ${fs.size}")
            for (f in fs.take(60)) sb.appendLine("  ${f.name}: читання=${f.canRead()} запис=${f.canWrite()}")
        }
        return sb.toString()
    }

    fun portsSummary(): String = safe("?") {
        val pref = listOf("ttyS", "ttyUSB", "ttyACM", "ttyMT", "ttyHS", "can")
        val fs = File("/dev").listFiles()?.filter { f -> pref.any { f.name.startsWith(it) } }.orEmpty()
        val readable = fs.filter { it.canRead() }
        "${fs.size} знайдено, доступних для читання ${readable.size}" +
            (if (readable.isNotEmpty()) " (" + readable.take(8).joinToString(",") { it.name } + ")" else "")
    }

    // ---------- Зв'язок ----------
    private fun netTypeName(t: Int) = when (t) {
        TelephonyManager.NETWORK_TYPE_LTE -> "4G LTE"
        TelephonyManager.NETWORK_TYPE_UMTS, TelephonyManager.NETWORK_TYPE_HSPA, TelephonyManager.NETWORK_TYPE_HSDPA,
        TelephonyManager.NETWORK_TYPE_HSUPA, TelephonyManager.NETWORK_TYPE_HSPAP -> "3G"
        TelephonyManager.NETWORK_TYPE_EDGE, TelephonyManager.NETWORK_TYPE_GPRS -> "2G"
        20 -> "5G"
        else -> "тип $t"
    }

    fun telephony(ctx: Context): String {
        val sb = StringBuilder()
        try {
            val tm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            if (tm == null) { sb.append("Телефонія: немає"); return sb.toString() }
            val sim = safe(-1) { tm.simState }
            val op = safe("?") { tm.networkOperatorName }
            val mccmnc = safe("?") { tm.networkOperator }
            val nt = safe(-1) { tm.networkType }
            val ds = safe(-1) { tm.dataState }
            sb.append("Телефонія: SIM=$sim оператор=$op MCC/MNC=$mccmnc мережа=${netTypeName(nt)} дані=$ds")
            var best = Int.MIN_VALUE
            if (has(ctx, android.Manifest.permission.ACCESS_FINE_LOCATION)) {
                try {
                    val ci: List<CellInfo>? = tm.allCellInfo
                    if (ci != null) {
                        val groups = ci.groupBy { it.javaClass.simpleName.removePrefix("CellInfo") }
                        sb.append("; комірки: ")
                        sb.append(groups.entries.joinToString(", ") { (k, v) ->
                            val dbm = v.map { dbmOf(it) }.filter { it != Int.MAX_VALUE && it != 0 }
                            if (dbm.isNotEmpty()) best = maxOf(best, dbm.max())
                            "$k x${v.size} (${dbm.maxOrNull() ?: "?"} дБм)"
                        })
                    }
                } catch (t: Throwable) {
                    sb.append("; комірки: помилка ${t.javaClass.simpleName}")
                }
            } else sb.append("; комірки: немає дозволу на геолокацію")
            Stats.put("op", "$op ${netTypeName(nt)}".trim())
            Stats.put("cell_dbm", if (best != Int.MIN_VALUE) "$best" else "")
        } catch (t: Throwable) {
            sb.append("Телефонія: помилка ${t.message}")
        }
        return sb.toString()
    }

    private fun dbmOf(ci: CellInfo): Int = safe(Int.MAX_VALUE) {
        if (Build.VERSION.SDK_INT >= 29) ci.cellSignalStrength.dbm
        else when (ci) {
            is CellInfoLte -> ci.cellSignalStrength.dbm
            is CellInfoGsm -> ci.cellSignalStrength.dbm
            is CellInfoWcdma -> ci.cellSignalStrength.dbm
            is CellInfoCdma -> ci.cellSignalStrength.dbm
            else -> Int.MAX_VALUE
        }
    }

    fun network(ctx: Context): String {
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val n = cm.activeNetwork
            val c = if (n != null) cm.getNetworkCapabilities(n) else null
            val s = if (c == null) "Інтернет-мережа: немає активної" else {
                val t = listOf(
                    NetworkCapabilities.TRANSPORT_WIFI to "Wi-Fi", NetworkCapabilities.TRANSPORT_CELLULAR to "мобільна",
                    NetworkCapabilities.TRANSPORT_ETHERNET to "Ethernet", NetworkCapabilities.TRANSPORT_BLUETOOTH to "Bluetooth",
                    NetworkCapabilities.TRANSPORT_VPN to "VPN"
                ).filter { c.hasTransport(it.first) }.joinToString("+") { it.second }
                val ok = c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                "Інтернет-мережа: $t, перевірена системою=$ok"
            }
            Stats.put("net_last", s.removePrefix("Інтернет-мережа: "))
            s
        } catch (t: Throwable) {
            "Інтернет-мережа: помилка ${t.message}"
        }
    }

    fun internetCheck(): String {
        val t0 = System.currentTimeMillis()
        return try {
            val c = URL("https://www.google.com/generate_204").openConnection() as HttpURLConnection
            c.connectTimeout = 5000
            c.readTimeout = 5000
            c.useCaches = false
            val code = c.responseCode
            c.disconnect()
            val ms = System.currentTimeMillis() - t0
            val r = if (code == 204 || code == 200) "ОК $ms мс" else "код $code, $ms мс"
            if (code == 204 || code == 200) Stats.inc("google_ok") else Stats.inc("google_fail")
            Stats.put("google_last", r)
            "Перевірка google: $r"
        } catch (t: Throwable) {
            Stats.inc("google_fail")
            Stats.put("google_last", "немає з'єднання (${t.javaClass.simpleName})")
            "Перевірка google: помилка ${t.javaClass.simpleName}: ${t.message}"
        }
    }

    fun wifi(ctx: Context): String = try {
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val ssid = safe("?") { @Suppress("DEPRECATION") wm.connectionInfo?.ssid ?: "?" }
        "Wi-Fi: увімкнено=${wm.isWifiEnabled} мережа=$ssid"
    } catch (t: Throwable) {
        "Wi-Fi: помилка ${t.message}"
    }

    // ---------- Bluetooth ----------
    private val OBD = Regex("obd|elm|v-?link|vgate|icar|veepeak|konnwei|viecar|carista", RegexOption.IGNORE_CASE)

    fun bluetooth(ctx: Context): String {
        val sb = StringBuilder()
        try {
            @Suppress("DEPRECATION") val ad = BluetoothAdapter.getDefaultAdapter()
            if (ad == null) { sb.append("Bluetooth: адаптера немає"); return sb.toString() }
            sb.append("Bluetooth: увімкнено=${safe("?") { ad.isEnabled }}")
            try {
                val b = ad.bondedDevices
                sb.append("; з'єднаних пристроїв: ${b.size}")
                for (d in b) {
                    sb.append("\n  ${d.name} ${d.address} клас=0x${Integer.toHexString(safe(0) { d.bluetoothClass.deviceClass })}")
                }
            } catch (t: SecurityException) {
                sb.append("; немає дозволу BLUETOOTH_CONNECT")
            }
        } catch (t: Throwable) {
            sb.append("Bluetooth: помилка ${t.message}")
        }
        return sb.toString()
    }

    fun btObdSummary(ctx: Context): String = safe("не вдалося перевірити") {
        @Suppress("DEPRECATION") val ad = BluetoothAdapter.getDefaultAdapter() ?: return@safe "Bluetooth відсутній"
        val found = ad.bondedDevices.filter { OBD.containsMatchIn(it.name ?: "") }
        if (found.isEmpty()) "ні" else "знайдено " + found.joinToString(", ") { "«${it.name}»" }
    }

    // ---------- Живлення ----------
    fun battery(ctx: Context): String = try {
        val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (i == null) "Батарея: немає даних" else {
            val lvl = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val sc = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            "Батарея: ${lvl * 100 / sc}% живлення=${i.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)} " +
                "напруга=${i.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)} мВ температура=${i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) / 10.0} °C"
        }
    } catch (t: Throwable) {
        "Батарея: помилка ${t.message}"
    }

    fun gnssProviders(ctx: Context): String = try {
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        "Провайдери геолокації: " + lm.allProviders.joinToString(", ") { "$it=${safe("?") { lm.isProviderEnabled(it) }}" }
    } catch (t: Throwable) {
        "Провайдери геолокації: помилка ${t.message}"
    }

    /** Повний знімок «на старті». */
    fun snapshot(ctx: Context): String {
        val sb = StringBuilder()
        fun sec(t: String, body: String) { sb.appendLine("=== $t ==="); sb.appendLine(body.trimEnd()); sb.appendLine() }
        sec("ПРИСТРІЙ", deviceInfo(ctx))
        sec("ДАТЧИКИ", sensorsList(ctx))
        sec("КАМЕРИ", cameraInfo(ctx))
        sec("USB", usbInfo(ctx))
        sec("ПОСЛІДОВНІ ПОРТИ", serialPorts())
        sec("BLUETOOTH", bluetooth(ctx))
        sec("ГЕОЛОКАЦІЯ", gnssProviders(ctx))
        sec("ЗВ'ЯЗОК", telephony(ctx) + "\n" + network(ctx) + "\n" + wifi(ctx))
        sec("ПАКЕТИ (авто / CAN / камери)", packagesScan(ctx))
        sec("GETPROP", getprop())
        return sb.toString().take(250_000)
    }
}
