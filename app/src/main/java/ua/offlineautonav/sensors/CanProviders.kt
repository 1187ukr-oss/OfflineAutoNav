package ua.offlineautonav.sensors

import android.content.pm.PackageManager
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import androidx.core.content.ContextCompat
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
import ua.offlineautonav.core.LogCat
import ua.offlineautonav.core.SettingsStore
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

// =====================================================================================
//  Teyes / SYU CAN broadcast — штатний CAN-декодер магнітоли
// =====================================================================================

/**
 * Читає швидкість і кут керма з системних broadcast-повідомлень штатного CAN-декодера Teyes.
 * Назва intent action та ключі задаються в налаштуваннях (залежать від прошивки/декодера),
 * а всі отримані ключі пишуться в «Чорну скриньку», щоб їх можна було знайти.
 */
class TeyesCanBroadcastProvider(
    private val context: Context,
    private val settings: SettingsStore,
    private val log: BlackBoxLogger
) : CanBusProvider {
    override val name = "Teyes CANBUS"
    private val _state = MutableStateFlow(LinkState.OFF)
    override val state: StateFlow<LinkState> = _state
    private val _samples = MutableStateFlow<CanSample?>(null)
    override val samples: StateFlow<CanSample?> = _samples
    private var receiver: BroadcastReceiver? = null
    private var loggedKeys = 0

    override fun start() {
        val action = settings.value.teyesAction.trim()
        if (action.isEmpty()) {
            _state.value = LinkState.OFF
            return
        }
        stop()
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                val extras = intent.extras ?: return
                if (loggedKeys < 5) {
                    loggedKeys++
                    log.i(LogCat.CAN, "Teyes broadcast ключі: " + extras.keySet().joinToString { k -> "$k=${extras.get(k)}" })
                }
                val s = settings.value
                // Broadcast може надіслати будь-який застосунок на пристрої, тому дані вважаються
                // малодовіреними: відкидаємо фізично неможливі значення та стрибки.
                val now = System.currentTimeMillis()
                val prev = _samples.value
                val speed = readNumber(extras, s.teyesSpeedKey)?.takeIf { plausibleSpeed(it, prev, now) }
                val steer = readNumber(extras, s.teyesSteerKey)?.takeIf { it in -900.0..900.0 }
                if (speed != null || steer != null) {
                    _samples.value = CanSample(now, speed ?: prev?.speedKmh, steer ?: prev?.steeringDeg)
                    _state.value = LinkState.CONNECTED
                } else if (readNumber(extras, s.teyesSpeedKey) != null) {
                    rejected++
                    if (rejected % 50 == 1) log.w(LogCat.CAN, "Teyes broadcast: неправдоподібна швидкість відкинута ($rejected)")
                }
            }
        }
        ContextCompat.registerReceiver(context, r, IntentFilter(action), ContextCompat.RECEIVER_EXPORTED)
        receiver = r
        _state.value = LinkState.SEARCHING
        log.i(LogCat.CAN, "Очікування Teyes broadcast: $action")
    }

    private var rejected = 0

    /** Швидкість 0..260 км/год і зміна не швидше за ~40 км/год за секунду (з запасом на пропуски). */
    private fun plausibleSpeed(v: Double, prev: CanSample?, now: Long): Boolean {
        if (v.isNaN() || v < 0.0 || v > 260.0) return false
        val p = prev?.speedKmh ?: return true
        val dt = ((now - prev.ts) / 1000.0).coerceAtLeast(0.05)
        if (dt > 3.0) return true
        return kotlin.math.abs(v - p) <= 40.0 * dt + 5.0
    }

    @Suppress("DEPRECATION")
    private fun readNumber(b: Bundle, key: String): Double? {
        if (key.isBlank() || !b.containsKey(key)) return null
        return when (val v = b.get(key)) {
            is Number -> v.toDouble()
            is String -> v.replace(',', '.').toDoubleOrNull()
            else -> null
        }
    }

    override fun stop() {
        receiver?.let { runCatching { context.unregisterReceiver(it) } }
        receiver = null
        _state.value = LinkState.OFF
    }
}

// =====================================================================================
//  USB-CAN адаптер (CANable / slcan) — пряме читання CAN Škoda Octavia A5 (PQ35)
// =====================================================================================

/**
 * Протокол slcan: "S6\r" (500 кбіт/с), "O\r" — відкрити канал, кадри "tIIILDD..\r".
 * Декодування PQ35 (Drivetrain CAN):
 *   0x1A0 Bremse_1: швидкість = ((b3<<8|b2)>>1) * 0.01 км/год
 *   0x0C2 Lenkwinkel_1: кут = ((b1&0x7F)<<8|b0) * 0.04375°, знак — біт 7 байта 1
 * Невідомі кадри рахуються та пишуться в журнал для діагностики.
 */
class UsbCanProvider(private val log: BlackBoxLogger) : CanBusProvider {
    override val name = "USB-CAN (slcan)"
    private val _state = MutableStateFlow(LinkState.OFF)
    override val state: StateFlow<LinkState> = _state
    private val _samples = MutableStateFlow<CanSample?>(null)
    override val samples: StateFlow<CanSample?> = _samples
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var serial: UsbSerial? = null

    override fun start() {
        if (serial == null) _state.value = LinkState.SEARCHING
    }

    fun attach(port: UsbSerial) {
        detach()
        serial = port
        _state.value = LinkState.CONNECTED
        log.i(LogCat.CAN, "USB-CAN підключено, 500 кбіт/с")
        job = scope.launch {
            try {
                port.write("C\r")
                port.write("S6\r")
                port.write("O\r")
                val buf = ByteArray(512)
                val line = StringBuilder()
                var speed: Double? = null
                var steer: Double? = null
                var frames = 0L
                var lastLog = System.currentTimeMillis()
                while (isActive) {
                    val n = port.read(buf, 300)
                    if (n < 0) continue
                    for (k in 0 until n) {
                        val ch = buf[k].toInt().toChar()
                        if (ch == '\r') {
                            val f = line.toString()
                            line.setLength(0)
                            if (f.length >= 5 && f[0] == 't') {
                                frames++
                                val id = f.substring(1, 4).toIntOrNull(16) ?: continue
                                val dlc = f[4].digitToIntOrNull() ?: continue
                                if (f.length < 5 + dlc * 2) continue
                                val d = IntArray(dlc) { i -> f.substring(5 + i * 2, 7 + i * 2).toInt(16) }
                                when (id) {
                                    0x1A0 -> if (dlc >= 4) speed = (((d[3] shl 8) or d[2]) shr 1) * 0.01
                                    0x0C2 -> if (dlc >= 2) {
                                        val raw = ((d[1] and 0x7F) shl 8) or d[0]
                                        val a = raw * 0.04375
                                        steer = if (d[1] and 0x80 != 0) -a else a
                                    }
                                }
                                _samples.value = CanSample(System.currentTimeMillis(), speed, steer)
                            }
                        } else if (line.length < 64) {
                            line.append(ch)
                        }
                    }
                    val now = System.currentTimeMillis()
                    if (now - lastLog > 60_000) {
                        log.i(LogCat.CAN, "USB-CAN: кадрів $frames, швидкість ${speed?.let { "%.1f".format(it) } ?: "—"}, кермо ${steer?.let { "%.1f".format(it) } ?: "—"}")
                        lastLog = now
                    }
                }
            } catch (t: Throwable) {
                log.e(LogCat.CAN, "USB-CAN помилка", t)
                _state.value = LinkState.ERROR
            }
        }
    }

    fun detach() {
        job?.cancel()
        serial?.let { runCatching { it.write("C\r") }; it.close() }
        serial = null
    }

    override fun stop() {
        detach()
        _state.value = LinkState.OFF
    }
}

// =====================================================================================
//  OBD-II ELM327 (Bluetooth SPP або USB CDC)
// =====================================================================================

private interface ElmTransport {
    fun write(s: String)
    fun readUntilPrompt(timeoutMs: Long): String
    fun close()
}

private class BtTransport(private val socket: BluetoothSocket) : ElmTransport {
    private val input: InputStream = socket.inputStream
    private val output: OutputStream = socket.outputStream
    override fun write(s: String) {
        output.write(s.toByteArray(Charsets.US_ASCII)); output.flush()
    }

    override fun readUntilPrompt(timeoutMs: Long): String {
        val sb = StringBuilder()
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (input.available() > 0) {
                val c = input.read()
                if (c < 0) break
                if (c.toChar() == '>') return sb.toString()
                sb.append(c.toChar())
            } else Thread.sleep(5)
        }
        return sb.toString()
    }

    override fun close() {
        runCatching { socket.close() }
    }
}

private class UsbElmTransport(private val port: UsbSerial) : ElmTransport {
    private val buf = ByteArray(256)
    override fun write(s: String) {
        port.write(s)
    }

    override fun readUntilPrompt(timeoutMs: Long): String {
        val sb = StringBuilder()
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val n = port.read(buf, 100)
            for (k in 0 until maxOf(n, 0)) {
                val ch = buf[k].toInt().toChar()
                if (ch == '>') return sb.toString()
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    override fun close() = port.close()
}

class Elm327Provider(
    private val context: Context,
    private val settings: SettingsStore,
    private val log: BlackBoxLogger
) : CanBusProvider {
    override val name = "OBD-II ELM327"
    private val _state = MutableStateFlow(LinkState.OFF)
    override val state: StateFlow<LinkState> = _state
    private val _samples = MutableStateFlow<CanSample?>(null)
    override val samples: StateFlow<CanSample?> = _samples
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    @Volatile private var transport: ElmTransport? = null

    /** Список спарених Bluetooth-пристроїв (для вибору в налаштуваннях). */
    @SuppressLint("MissingPermission")
    fun pairedDevices(): List<Pair<String, String>> = try {
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH)) {
            emptyList()
        } else {
            val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            bm?.adapter?.bondedDevices?.map { (it.name ?: it.address) to it.address } ?: emptyList()
        }
    } catch (_: Throwable) {
        emptyList()
    }

    override fun start() {
        if (job?.isActive == true) return
        _state.value = LinkState.SEARCHING
        job = scope.launch {
            while (isActive) {
                val t = transport ?: connectBluetooth()
                if (t == null) {
                    _state.value = LinkState.SEARCHING
                    delay(15_000)
                    continue
                }
                transport = t
                try {
                    runSession(t)
                } catch (e: Throwable) {
                    log.w(LogCat.CAN, "ELM327 зв'язок втрачено: ${e.message}")
                }
                runCatching { t.close() }
                transport = null
                _state.value = LinkState.SEARCHING
                delay(5_000)
            }
        }
    }

    /** Підключення ELM327 через USB (передає UsbDeviceHub). */
    fun attachUsb(port: UsbSerial) {
        port.setBaud(38400)
        transport?.close()
        transport = UsbElmTransport(port)
        if (job?.isActive != true) start()
    }

    @SuppressLint("MissingPermission")
    private fun connectBluetooth(): ElmTransport? {
        return try {
            if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH)) return null
            val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return null
            val adapter = bm.adapter ?: return null
            if (!adapter.isEnabled) return null
            val saved = settings.value.elmAddress
            val device: BluetoothDevice = adapter.bondedDevices.firstOrNull { it.address == saved }
                ?: adapter.bondedDevices.firstOrNull { d ->
                    val n = (d.name ?: "").uppercase()
                    n.contains("OBD") || n.contains("ELM") || n.contains("V-LINK") || n.contains("VLINK") || n.contains("KONNWEI")
                } ?: return null
            adapter.cancelDiscovery()
            val socket = try {
                device.createRfcommSocketToServiceRecord(SPP).also { it.connect() }
            } catch (e: Throwable) {
                device.createInsecureRfcommSocketToServiceRecord(SPP).also { it.connect() }
            }
            log.i(LogCat.CAN, "ELM327 Bluetooth підключено: ${device.name ?: device.address}")
            BtTransport(socket)
        } catch (e: SecurityException) {
            log.throttled("elm_perm", 120_000, "W", LogCat.CAN, "Немає дозволу Bluetooth для ELM327")
            null
        } catch (e: Throwable) {
            log.throttled("elm_conn", 60_000, "W", LogCat.CAN, "ELM327 не підключено: ${e.message}")
            null
        }
    }

    private fun runSession(t: ElmTransport) {
        fun cmd(c: String, timeout: Long = 1500): String {
            t.write("$c\r")
            return t.readUntilPrompt(timeout)
        }
        val id = cmd("ATZ", 3000)
        cmd("ATE0"); cmd("ATL0"); cmd("ATS0"); cmd("ATH0")
        cmd("ATSP0", 3000)
        cmd("0100", 6000) // ініціалізація протоколу
        log.i(LogCat.CAN, "ELM327 ініціалізовано: ${id.replace("\r", " ").replace("\n", " ").trim()}")
        _state.value = LinkState.CONNECTED
        var errors = 0
        while (job?.isActive == true) {
            val r = cmd("010D", 1000).replace(" ", "").replace("\r", "").replace("\n", "").uppercase()
            val idx = r.indexOf("410D")
            if (idx >= 0 && r.length >= idx + 6) {
                val kmh = r.substring(idx + 4, idx + 6).toIntOrNull(16)
                if (kmh != null) {
                    _samples.value = CanSample(System.currentTimeMillis(), kmh.toDouble(), null)
                    errors = 0
                }
            } else {
                errors++
                if (errors > 20) throw IllegalStateException("немає відповіді 010D: $r")
            }
            Thread.sleep(100)
        }
    }

    override fun stop() {
        job?.cancel()
        job = null
        transport?.close()
        transport = null
        _state.value = LinkState.OFF
    }

    companion object {
        private val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }
}
