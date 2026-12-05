package ua.offlineautonav.sensors

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Мінімальний драйвер USB CDC-ACM (без сторонніх бібліотек):
 * CANable (slcan), ESP32-IMU, ELM327 з CDC-інтерфейсом.
 */
class UsbSerial(private val connection: UsbDeviceConnection, private val dataIf: UsbInterface, private val commIf: UsbInterface?) {
    private val epIn: UsbEndpoint
    private val epOut: UsbEndpoint

    init {
        var i: UsbEndpoint? = null
        var o: UsbEndpoint? = null
        for (k in 0 until dataIf.endpointCount) {
            val ep = dataIf.getEndpoint(k)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.direction == UsbConstants.USB_DIR_IN) i = ep else o = ep
            }
        }
        epIn = i ?: throw IllegalStateException("Немає bulk IN")
        epOut = o ?: throw IllegalStateException("Немає bulk OUT")
        commIf?.let { connection.claimInterface(it, true) }
        connection.claimInterface(dataIf, true)
    }

    fun setBaud(baud: Int) {
        val ifIndex = commIf?.id ?: 0
        val lineCoding = byteArrayOf(
            (baud and 0xff).toByte(), (baud shr 8 and 0xff).toByte(),
            (baud shr 16 and 0xff).toByte(), (baud shr 24 and 0xff).toByte(),
            0, 0, 8
        )
        connection.controlTransfer(0x21, 0x20, 0, ifIndex, lineCoding, lineCoding.size, 1000)
        // DTR + RTS
        connection.controlTransfer(0x21, 0x22, 0x03, ifIndex, null, 0, 1000)
    }

    fun write(data: ByteArray): Int = connection.bulkTransfer(epOut, data, data.size, 1000)

    fun write(text: String): Int = write(text.toByteArray(Charsets.US_ASCII))

    /** Читання з таймаутом; повертає кількість байтів або -1. */
    fun read(buf: ByteArray, timeoutMs: Int = 200): Int = connection.bulkTransfer(epIn, buf, buf.size, timeoutMs)

    fun close() {
        runCatching { connection.releaseInterface(dataIf) }
        commIf?.let { runCatching { connection.releaseInterface(it) } }
        runCatching { connection.close() }
    }

    companion object {
        const val ACTION_USB_PERMISSION = "ua.offlineautonav.USB_PERMISSION"

        fun isCdc(device: UsbDevice): Boolean = findInterfaces(device).first != null

        /** Повертає пару (data interface, comm interface). */
        fun findInterfaces(device: UsbDevice): Pair<UsbInterface?, UsbInterface?> {
            var data: UsbInterface? = null
            var comm: UsbInterface? = null
            for (k in 0 until device.interfaceCount) {
                val itf = device.getInterface(k)
                when (itf.interfaceClass) {
                    UsbConstants.USB_CLASS_CDC_DATA -> if (data == null) data = itf
                    UsbConstants.USB_CLASS_COMM -> if (comm == null) comm = itf
                    UsbConstants.USB_CLASS_VENDOR_SPEC -> {
                        // Деякі прошивки (ESP32-S3 JTAG/serial) мають vendor-інтерфейс з bulk-ендпоінтами
                        if (data == null && itf.endpointCount >= 2) data = itf
                    }
                }
            }
            return data to comm
        }

        fun open(context: Context, device: UsbDevice): UsbSerial? {
            val um = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return null
            if (!um.hasPermission(device)) return null
            val (data, comm) = findInterfaces(device)
            if (data == null) return null
            val conn = um.openDevice(device) ?: return null
            return try {
                UsbSerial(conn, data, comm)
            } catch (t: Throwable) {
                conn.close()
                null
            }
        }

        fun requestPermission(context: Context, device: UsbDevice) {
            val um = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return
            if (um.hasPermission(device)) return
            val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(context, device.deviceId, intent, flags)
            um.requestPermission(device, pi)
        }

        /** Реєструє приймач дозволу USB; [onGranted] викликається з пристроєм. */
        fun registerPermissionReceiver(context: Context, onGranted: (UsbDevice) -> Unit): BroadcastReceiver {
            val r = object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    val dev: UsbDevice? = if (Build.VERSION.SDK_INT >= 33)
                        i.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    else @Suppress("DEPRECATION") i.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    if (dev != null && i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) onGranted(dev)
                }
            }
            ContextCompat.registerReceiver(context, r, IntentFilter(ACTION_USB_PERMISSION), ContextCompat.RECEIVER_NOT_EXPORTED)
            return r
        }
    }
}
