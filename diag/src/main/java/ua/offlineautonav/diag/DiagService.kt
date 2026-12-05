package ua.offlineautonav.diag

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.usb.UsbManager
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import java.io.File
import kotlin.math.abs

class DiagService : Service() {

    companion object {
        @Volatile var running = false
        private const val CH = "diag"

        fun start(ctx: Context) {
            try {
                ctx.getSharedPreferences("diag", Context.MODE_PRIVATE).edit().putBoolean("enabled", true).apply()
                val i = Intent(ctx, DiagService::class.java)
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
            } catch (t: Throwable) {
                Log.e("старт служби", t)
            }
        }

        fun stop(ctx: Context) {
            try {
                ctx.getSharedPreferences("diag", Context.MODE_PRIVATE).edit().putBoolean("enabled", false).apply()
                ctx.stopService(Intent(ctx, DiagService::class.java))
            } catch (t: Throwable) {
                Log.e("зупинка служби", t)
            }
        }
    }

    private lateinit var ht: HandlerThread
    private lateinit var h: Handler
    private var begun = false
    private var tickN = 0
    private lateinit var lm: LocationManager
    private var sm: SensorManager? = null

    // GNSS
    @Volatile private var satVis = 0
    @Volatile private var satUsed = 0
    @Volatile private var cn0Mean = 0.0
    @Volatile private var constel = ""
    private var gnssCb: Any? = null
    private var nmeaCb: Any? = null
    private var nmeaMinute = 0
    private val nmeaTypes = LinkedHashSet<String>()
    private var lastLoc: Location? = null
    private var lastFixLogMs = 0L
    private var fixesMinute = 0
    private var lastSpeed = 0f
    private var lastBearing = 0f
    private var lastAcc = 0f
    private var firstFixLogged = false

    private val canLast = HashMap<String, Long>()

    // ---------- Життєвий цикл ----------
    override fun onCreate() {
        super.onCreate()
        try {
            Log.init(this)
            Stats.init(this)
            ht = HandlerThread("diag").also { it.start() }
            h = Handler(ht.looper)
            lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
            sm = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        } catch (t: Throwable) {
            Log.e("onCreate", t)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            goForeground()
            running = true
            getSharedPreferences("diag", Context.MODE_PRIVATE).edit().putBoolean("enabled", true).apply()
            if (!begun) {
                begun = true
                if (Stats.get("t_first") == null) Stats.put("t_first", System.currentTimeMillis().toString())
                h.post { begin() }
            } else {
                h.post { registerGnss() } // після видачі дозволів
            }
        } catch (t: Throwable) {
            Log.e("onStartCommand", t)
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        try {
            Log.w("=== ЗБІР ЗУПИНЕНО ===", true)
            running = false
            try { unregisterReceiver(canRx) } catch (_: Throwable) {}
            try { unregisterReceiver(sysRx) } catch (_: Throwable) {}
            try { lm.removeUpdates(locL) } catch (_: Throwable) {}
            unregisterGnss()
            try { sm?.unregisterListener(turnL) } catch (_: Throwable) {}
            try { sm?.unregisterListener(winL) } catch (_: Throwable) {}
            h.removeCallbacksAndMessages(null)
            writeSummary()
            Stats.flush()
            ht.quitSafely()
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    private fun goForeground() {
        val ch = CH
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.createNotificationChannel(NotificationChannel(ch, "Діагностика авто", NotificationManager.IMPORTANCE_LOW))
            }
        } catch (_: Throwable) {}
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val nb = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, ch) else @Suppress("DEPRECATION") Notification.Builder(this)
        val n = nb.setContentTitle("Діагностика авто: збір даних")
            .setContentText("Програма збирає дані про авто. Не закривайте її.")
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
        val fine = checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val attempts = ArrayList<() -> Unit>()
        if (Build.VERSION.SDK_INT >= 29) {
            if (fine) attempts.add { startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION or ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) }
            attempts.add { startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) }
        }
        attempts.add { startForeground(1, n) }
        for (a in attempts) {
            try { a(); return } catch (t: Throwable) { Log.e("startForeground", t) }
        }
        Log.w("Працюємо без постійного сповіщення", true)
    }

    // ---------- Початок ----------
    private fun begin() {
        try {
            Log.w("=== ЗБІР РОЗПОЧАТО === ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}", true)
            val snap = safe("") { Collectors.snapshot(this) }
            try { File(Log.dir(this), "snapshot.txt").writeText(snap) } catch (t: Throwable) { Log.e("snapshot", t) }
            Log.w("Знімок пристрою збережено (${snap.length} символів)", true)
            registerReceivers()
            registerGnss()
            startTurnListener()
            slowTasks()
            usbTask()
            h.postDelayed({ sensorWindow() }, 5000)
            h.postDelayed(tick, 60_000)
        } catch (t: Throwable) {
            Log.e("begin", t)
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            try {
                tickN++
                Stats.inc("dur_ms", 60000.0)
                gnssMinute()
                if (tickN % 5 == 0) { sensorWindow(); usbTask(); Stats.flush() }
                if (tickN % 10 == 0) slowTasks()
                if (tickN % 30 == 0) { writeSummary(); Log.w("--- підсумок оновлено ---") }
            } catch (t: Throwable) {
                Log.e("tick", t)
            }
            try { h.postDelayed(this, 60_000) } catch (_: Throwable) {}
        }
    }

    private fun writeSummary() {
        try {
            File(Log.dir(this), "summary.txt").writeText(ReportBuilder.verdict(this))
        } catch (t: Throwable) {
            Log.e("summary", t)
        }
    }

    private fun slowTasks() {
        Log.w(Collectors.telephony(this))
        Log.w(Collectors.network(this))
        Log.w(Collectors.wifi(this))
        Log.w(Collectors.bluetooth(this))
        Log.w(Collectors.battery(this))
        Thread { Log.w(Collectors.internetCheck()) }.also { it.isDaemon = true }.start()
    }

    private fun usbTask() {
        val u = Collectors.usbInfo(this)
        Log.w(u.trimEnd())
        Stats.put("usb_last", Collectors.usbSummary(this))
        Log.w(Collectors.serialPorts().trimEnd())
    }

    // ---------- Приймачі ----------
    private val canRx = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            try {
                val a = i.action ?: return
                Stats.inc("can.$a")
                val now = System.currentTimeMillis()
                if (now - (canLast[a] ?: 0L) < 2000) return
                canLast[a] = now
                val ex = StringBuilder()
                safe(Unit) {
                    val b = i.extras
                    if (b != null) for (k in b.keySet()) {
                        val v = safe("?") { b.get(k).toString() }.take(60)
                        ex.append(" $k=$v")
                    }
                }
                val line = "CAN/BROADCAST $a${if (ex.isEmpty()) " (без extras)" else ex.toString()}"
                Log.w(line.take(1500))
                Stats.put("canlast.$a", ex.toString().trim().take(120))
            } catch (t: Throwable) {
                Log.e("canRx", t)
            }
        }
    }

    private val sysRx = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            try {
                when (val a = i.action) {
                    Intent.ACTION_POWER_CONNECTED -> { Stats.inc("pwr_conn"); Log.w("ЖИВЛЕННЯ підключено (можливо ACC увімкнено)", true) }
                    Intent.ACTION_POWER_DISCONNECTED -> { Stats.inc("pwr_disc"); Log.w("ЖИВЛЕННЯ відключено (можливо ACC вимкнено)", true) }
                    Intent.ACTION_SCREEN_ON -> { Stats.inc("scr_on"); Log.w("ЕКРАН увімкнено", true) }
                    Intent.ACTION_SCREEN_OFF -> { Stats.inc("scr_off"); Log.w("ЕКРАН вимкнено", true) }
                    Intent.ACTION_SHUTDOWN -> { Stats.inc("shutdown"); Log.w("ВИМКНЕННЯ пристрою (SHUTDOWN)", true); Stats.flush() }
                    UsbManager.ACTION_USB_DEVICE_ATTACHED, UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                        Log.w("USB подія: $a")
                        usbTask()
                    }
                    Intent.ACTION_BATTERY_CHANGED -> {}
                }
            } catch (t: Throwable) {
                Log.e("sysRx", t)
            }
        }
    }

    private fun registerReceivers() {
        try {
            val f = IntentFilter()
            Collectors.CAN_ACTIONS.forEach { f.addAction(it) }
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(canRx, f, null, h, Context.RECEIVER_EXPORTED)
            else registerReceiver(canRx, f, null, h)
        } catch (t: Throwable) { Log.e("реєстрація CAN-приймача", t) }
        try {
            val f = IntentFilter().apply {
                addAction(Intent.ACTION_POWER_CONNECTED); addAction(Intent.ACTION_POWER_DISCONNECTED)
                addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SHUTDOWN)
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED); addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(sysRx, f, null, h, Context.RECEIVER_EXPORTED)
            else registerReceiver(sysRx, f, null, h)
        } catch (t: Throwable) { Log.e("реєстрація системного приймача", t) }
    }

    // ---------- GNSS ----------
    private val locL = object : LocationListener {
        override fun onLocationChanged(loc: Location) {
            try {
                Stats.inc("gps_fix")
                fixesMinute++
                lastSpeed = if (loc.hasSpeed()) loc.speed else -1f
                lastBearing = if (loc.hasBearing()) loc.bearing else -1f
                lastAcc = if (loc.hasAccuracy()) loc.accuracy else -1f
                if (loc.hasSpeed()) {
                    Stats.put("gps_has_speed", "1")
                    Stats.maxD("max_kmh", loc.speed * 3.6)
                }
                val prev = lastLoc
                if (prev != null && loc.hasSpeed() && loc.speed > 1.0f && (!loc.hasAccuracy() || loc.accuracy <= 30f)) {
                    val dt = (loc.time - prev.time)
                    if (dt in 1..30000) Stats.inc("dist_m", prev.distanceTo(loc).toDouble())
                }
                lastLoc = loc
                if (!firstFixLogged) {
                    firstFixLogged = true
                    Log.w("GPS: перша позиція отримана, точність=${lastAcc} м", true)
                }
            } catch (t: Throwable) {
                Log.e("onLocationChanged", t)
            }
        }
        @Deprecated("old") override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
        override fun onProviderEnabled(p: String) { Log.w("GPS провайдер увімкнено: $p") }
        override fun onProviderDisabled(p: String) { Log.w("GPS провайдер вимкнено: $p") }
    }

    private fun registerGnss() {
        try {
            if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                Log.w("GPS: немає дозволу на геолокацію", true)
                Stats.put("gps_err", "немає дозволу")
                return
            }
            Stats.put("gps_err", "")
            try { lm.removeUpdates(locL) } catch (_: Throwable) {}
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 5000L, 0f, locL, h.looper)
            unregisterGnss()
            if (Build.VERSION.SDK_INT >= 24) registerGnssCallbacks()
            Log.w("GPS: підписку на оновлення створено", true)
        } catch (t: Throwable) {
            Log.e("GPS підписка", t)
            Stats.put("gps_err", "${t.javaClass.simpleName}")
        }
    }

    private fun registerGnssCallbacks() {
        try {
            val cb = object : GnssStatus.Callback() {
                override fun onSatelliteStatusChanged(st: GnssStatus) {
                    try {
                        val n = st.satelliteCount
                        var used = 0
                        var cn = 0.0
                        var cnN = 0
                        val cs = HashSet<Int>()
                        for (i in 0 until n) {
                            if (st.usedInFix(i)) used++
                            val c = st.getCn0DbHz(i)
                            if (c > 0) { cn += c; cnN++ }
                            cs.add(st.getConstellationType(i))
                        }
                        satVis = n; satUsed = used
                        cn0Mean = if (cnN > 0) cn / cnN else 0.0
                        constel = cs.sorted().joinToString(",") { constName(it) }
                        Stats.maxD("gps_sat_max", n.toDouble())
                        Stats.maxD("gps_used_max", used.toDouble())
                    } catch (_: Throwable) {}
                }
            }
            gnssCb = cb
            lm.registerGnssStatusCallback(cb, h)
        } catch (t: Throwable) { Log.e("GnssStatus", t) }
        try {
            val nl = android.location.OnNmeaMessageListener { msg, _ ->
                try {
                    nmeaMinute++
                    Stats.inc("nmea_total")
                    val t = msg.trim().take(6)
                    if (nmeaTypes.size < 20 && nmeaTypes.add(t)) Stats.put("nmea_types", nmeaTypes.joinToString(","))
                } catch (_: Throwable) {}
            }
            nmeaCb = nl
            lm.addNmeaListener(nl, h)
        } catch (t: Throwable) { Log.e("NMEA", t) }
    }

    private fun unregisterGnss() {
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                (gnssCb as? GnssStatus.Callback)?.let { lm.unregisterGnssStatusCallback(it) }
                (nmeaCb as? android.location.OnNmeaMessageListener)?.let { lm.removeNmeaListener(it) }
            }
        } catch (_: Throwable) {}
        gnssCb = null; nmeaCb = null
    }

    private fun constName(t: Int) = when (t) {
        GnssStatus.CONSTELLATION_GPS -> "GPS"
        GnssStatus.CONSTELLATION_GLONASS -> "ГЛОНАСС"
        GnssStatus.CONSTELLATION_GALILEO -> "Galileo"
        GnssStatus.CONSTELLATION_BEIDOU -> "BeiDou"
        GnssStatus.CONSTELLATION_QZSS -> "QZSS"
        GnssStatus.CONSTELLATION_SBAS -> "SBAS"
        else -> "інше$t"
    }

    private fun gnssMinute() {
        Log.w("GPS за хвилину: фіксів=$fixesMinute швидкість=${if (lastSpeed >= 0) fmt1(lastSpeed * 3.6) + " км/год" else "н/д"} " +
            "курс=${if (lastBearing >= 0) fmt1(lastBearing.toDouble()) else "н/д"} точність=${if (lastAcc >= 0) fmt1(lastAcc.toDouble()) else "н/д"} м; " +
            "супутників видно=$satVis використано=$satUsed (${constel}) CN0=${fmt1(cn0Mean)}; NMEA рядків=$nmeaMinute; " +
            "пройдено ${fmt1(Stats.num("dist_m") / 1000)} км, макс ${fmt1(Stats.num("max_kmh"))} км/год")
        fixesMinute = 0
        nmeaMinute = 0
        if (satVis > 0) Stats.put("cn0_last", fmt1(cn0Mean))
        if (constel.isNotEmpty()) Stats.put("constel", constel)
    }

    // ---------- Датчики ----------
    private val turnL = object : SensorEventListener {
        var turning = false
        override fun onSensorChanged(e: SensorEvent) {
            try {
                val z = abs(e.values[2])
                if (!turning && z > 0.15f) { turning = true; Stats.inc("gyro_turns") }
                else if (turning && z < 0.07f) turning = false
                Stats.maxD("gyro_maxz", z.toDouble())
            } catch (_: Throwable) {}
        }
        override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    }

    private fun startTurnListener() {
        try {
            val g = sm?.getDefaultSensor(Sensor.TYPE_GYROSCOPE) ?: return
            sm?.registerListener(turnL, g, SensorManager.SENSOR_DELAY_NORMAL, h)
        } catch (t: Throwable) { Log.e("гіроскоп", t) }
    }

    private class Acc { var n = 0; val mn = FloatArray(3) { Float.MAX_VALUE }; val mx = FloatArray(3) { -Float.MAX_VALUE }; val sum = DoubleArray(3) }
    private val acc = HashMap<Int, Acc>()
    private val winL = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            try {
                val a = acc.getOrPut(e.sensor.type) { Acc() }
                a.n++
                for (i in 0 until minOf(3, e.values.size)) {
                    val v = e.values[i]
                    if (v < a.mn[i]) a.mn[i] = v
                    if (v > a.mx[i]) a.mx[i] = v
                    a.sum[i] += v.toDouble()
                }
            } catch (_: Throwable) {}
        }
        override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    }

    private val sensorTypes = listOf(
        Sensor.TYPE_ACCELEROMETER to "акселерометр", Sensor.TYPE_GYROSCOPE to "гіроскоп",
        Sensor.TYPE_MAGNETIC_FIELD to "магнітометр", Sensor.TYPE_ROTATION_VECTOR to "вектор повороту",
        Sensor.TYPE_PRESSURE to "барометр", Sensor.TYPE_GRAVITY to "гравітація",
        Sensor.TYPE_LINEAR_ACCELERATION to "лінійне прискорення"
    )

    private fun sensorWindow() {
        try {
            val s = sm ?: return
            acc.clear()
            var any = false
            for ((t, _) in sensorTypes) {
                val sen = s.getDefaultSensor(t) ?: continue
                try { if (s.registerListener(winL, sen, SensorManager.SENSOR_DELAY_NORMAL, h)) any = true } catch (_: Throwable) {}
            }
            if (!any) return
            h.postDelayed({
                try {
                    s.unregisterListener(winL)
                    val sb = StringBuilder("ДАТЧИКИ (10 с):")
                    for ((t, name) in sensorTypes) {
                        val a = acc[t] ?: continue
                        val k = minOf(3, if (t == Sensor.TYPE_PRESSURE) 1 else 3)
                        sb.append("\n  $name: ${fmt1(a.n / 10.0)} под/с")
                        for (i in 0 until k) if (a.n > 0)
                            sb.append(" [${"xyz"[i]} мін=${fmt1(a.mn[i].toDouble())} макс=${fmt1(a.mx[i].toDouble())} сер=${fmt1(a.sum[i] / a.n)}]")
                        Stats.put("sens_rate.$t", fmt1(a.n / 10.0))
                    }
                    Log.w(sb.toString())
                } catch (t: Throwable) { Log.e("вікно датчиків", t) }
            }, 10_000)
        } catch (t: Throwable) {
            Log.e("sensorWindow", t)
        }
    }
}
