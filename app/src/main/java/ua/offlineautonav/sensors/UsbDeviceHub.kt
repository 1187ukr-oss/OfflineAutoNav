package ua.offlineautonav.sensors

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import ua.offlineautonav.core.BlackBoxLogger
import ua.offlineautonav.core.LogCat

/**
 * Автовизначення USB CDC-пристроїв: зондує протокол і передає порт потрібному провайдеру
 * (ESP32-IMU → UsbImuProvider, CANable slcan → UsbCanProvider, ELM327 → Elm327Provider).
 */
class UsbDeviceHub(
    private val context: Context,
    private val imu: UsbImuProvider,
    private val can: UsbCanProvider,
    private val elm: Elm327Provider,
    private val log: BlackBoxLogger
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val um = context.getSystemService(Context.USB_SERVICE) as? UsbManager
    private val hasUsbHost = um != null &&
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST)
    private val claimed = HashSet<Int>()
    private var permReceiver: BroadcastReceiver? = null
    private var attachReceiver: BroadcastReceiver? = null

    fun start() {
        if (!hasUsbHost) {
            log.i(LogCat.SYSTEM, "USB-хост відсутній на пристрої: USB-датчики вимкнено")
            return
        }
        try {
            startInternal()
        } catch (t: Throwable) {
            log.w(LogCat.SYSTEM, "USB не запущено: ${t.message}")
        }
    }

    private fun startInternal() {
        permReceiver = UsbSerial.registerPermissionReceiver(context) { dev -> probe(dev) }
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val dev: UsbDevice? = if (Build.VERSION.SDK_INT >= 33)
                    i.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                else @Suppress("DEPRECATION") i.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                when (i.action) {
                    UsbManager.ACTION_USB_DEVICE_ATTACHED -> dev?.let { handle(it) }
                    UsbManager.ACTION_USB_DEVICE_DETACHED -> dev?.let {
                        synchronized(claimed) { claimed.remove(it.deviceId) }
                        log.i(LogCat.SYSTEM, "USB від'єднано: ${it.productName ?: it.deviceName}")
                    }
                }
            }
        }
        val f = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(context, r, f, ContextCompat.RECEIVER_EXPORTED)
        attachReceiver = r
        rescan()
    }

    fun rescan() {
        val m = um ?: return
        if (!hasUsbHost) return
        runCatching { m.deviceList.values.toList() }.getOrDefault(emptyList()).forEach { d ->
            runCatching { handle(d) }.onFailure { log.w(LogCat.SYSTEM, "USB-пристрій пропущено: ${it.message}") }
        }
    }

    private fun handle(dev: UsbDevice) {
        if (!UsbSerial.isCdc(dev)) return
        synchronized(claimed) { if (dev.deviceId in claimed) return }
        val m = um ?: return
        if (m.hasPermission(dev)) probe(dev) else UsbSerial.requestPermission(context, dev)
    }

    private fun probe(dev: UsbDevice) {
        synchronized(claimed) {
            if (dev.deviceId in claimed) return
            claimed.add(dev.deviceId)
        }
        scope.launch {
            val label = dev.productName ?: dev.deviceName
            try {
                // 1) ESP32-IMU: потік рядків "IMU,..."
                var port = UsbSerial.open(context, dev) ?: throw IllegalStateException("не відкрито")
                port.setBaud(115200)
                val text = readFor(port, 1500)
                if (text.contains("IMU,")) {
                    log.i(LogCat.IMU, "USB: виявлено гіроскоп ($label)")
                    imu.attach(port, text.substringAfterLast('\n'))
                    return@launch
                }
                // 2) slcan (CANable): команда версії
                port.write("C\r")
                port.write("V\r")
                val v = readFor(port, 600)
                if (Regex("V[0-9A-Fa-f]{4}").containsMatchIn(v)) {
                    log.i(LogCat.CAN, "USB: виявлено slcan CAN-адаптер ($label, $v)")
                    can.attach(port)
                    return@launch
                }
                port.close()
                // 3) ELM327 з CDC
                port = UsbSerial.open(context, dev) ?: throw IllegalStateException("не відкрито")
                port.setBaud(38400)
                port.write("ATI\r")
                val e = readFor(port, 1500)
                if (e.uppercase().contains("ELM")) {
                    log.i(LogCat.CAN, "USB: виявлено ELM327 ($label)")
                    elm.attachUsb(port)
                    return@launch
                }
                port.close()
                log.i(LogCat.SYSTEM, "USB-пристрій $label не розпізнано")
                synchronized(claimed) { claimed.remove(dev.deviceId) }
            } catch (t: Throwable) {
                log.e(LogCat.SYSTEM, "USB-зондування $label", t)
                synchronized(claimed) { claimed.remove(dev.deviceId) }
            }
        }
    }

    private fun readFor(port: UsbSerial, ms: Long): String {
        val sb = StringBuilder()
        val buf = ByteArray(512)
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end && sb.length < 4096) {
            val n = port.read(buf, 100)
            for (k in 0 until maxOf(n, 0)) sb.append(buf[k].toInt().toChar())
        }
        return sb.toString()
    }

    fun stop() {
        permReceiver?.let { runCatching { context.unregisterReceiver(it) } }
        attachReceiver?.let { runCatching { context.unregisterReceiver(it) } }
        permReceiver = null
        attachReceiver = null
    }
}
