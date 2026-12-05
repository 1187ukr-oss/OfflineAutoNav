package ua.offlineautonav.diag

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Перевірка камер: відкриваємо кожну, беремо до 5 кадрів за 4 с, рахуємо середню яскравість. */
object CameraTester {

    fun run(ctx: Context, progress: (String) -> Unit, done: (String) -> Unit) {
        Thread {
            val sb = StringBuilder()
            val ht = HandlerThread("camtest").also { it.start() }
            val handler = Handler(ht.looper)
            try {
                if (ctx.checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                    sb.appendLine("Немає дозволу на камеру. Дозвольте доступ у налаштуваннях і повторіть.")
                    Log.w("КАМЕРИ: немає дозволу", true)
                } else {
                    val mgr = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                    val ids = mgr.cameraIdList
                    if (ids.isEmpty()) sb.appendLine("Камер не знайдено.")
                    for (id in ids) {
                        progress("Перевіряємо камеру $id ...")
                        val r = try { testOne(mgr, id, handler) } catch (t: Throwable) { "помилка: ${t.javaClass.simpleName}: ${t.message}" }
                        val face = safe("?") {
                            when (mgr.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)) {
                                CameraCharacteristics.LENS_FACING_FRONT -> "передня"
                                CameraCharacteristics.LENS_FACING_BACK -> "задня"
                                else -> "зовнішня"
                            }
                        }
                        Stats.put("cam.$id", r)
                        Log.w("КАМЕРА id=$id ($face): $r", true)
                        sb.appendLine("Камера $id ($face): $r")
                    }
                }
            } catch (t: Throwable) {
                Log.e("перевірка камер", t)
                sb.appendLine("Помилка: ${t.message}")
            } finally {
                try { ht.quitSafely() } catch (_: Throwable) {}
            }
            Stats.flush()
            done(sb.toString())
        }.start()
    }

    private fun testOne(mgr: CameraManager, id: String, handler: Handler): String {
        val chars = mgr.getCameraCharacteristics(id)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return "немає списку розмірів"
        val sizes = map.getOutputSizes(ImageFormat.YUV_420_888) ?: return "YUV не підтримується"
        val size = sizes.filter { it.width >= 320 && it.height >= 240 }.minByOrNull { it.width * it.height }
            ?: sizes.minByOrNull { it.width * it.height } ?: return "немає розмірів"
        val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 3)
        val frames = intArrayOf(0)
        var bright = 0.0
        val lock = Object()
        reader.setOnImageAvailableListener({ r ->
            val img = try { r.acquireLatestImage() } catch (_: Throwable) { null }
            if (img != null) {
                try {
                    synchronized(lock) {
                        if (frames[0] < 5) {
                            bright += yBrightness(img)
                            frames[0]++
                        }
                    }
                } catch (_: Throwable) {
                } finally { img.close() }
            }
        }, handler)

        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var error: String? = null
        try {
            val opened = CountDownLatch(1)
            @Suppress("MissingPermission")
            mgr.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) { device = d; opened.countDown() }
                override fun onDisconnected(d: CameraDevice) { try { d.close() } catch (_: Throwable) {}; error = error ?: "відключена"; opened.countDown() }
                override fun onError(d: CameraDevice, e: Int) { try { d.close() } catch (_: Throwable) {}; error = "помилка відкриття, код $e"; opened.countDown() }
            }, handler)
            if (!opened.await(4, TimeUnit.SECONDS)) return "не відкрилась за 4 с"
            val dev = device ?: return error ?: "не відкрилась"

            val sessL = CountDownLatch(1)
            @Suppress("DEPRECATION")
            dev.createCaptureSession(listOf(reader.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) { session = s; sessL.countDown() }
                override fun onConfigureFailed(s: CameraCaptureSession) { error = "не вдалося налаштувати сесію"; sessL.countDown() }
            }, handler)
            if (!sessL.await(4, TimeUnit.SECONDS)) return "сесія не створена за 4 с"
            val s = session ?: return error ?: "сесія не створена"
            val req = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(reader.surface) }.build()
            s.setRepeatingRequest(req, null, handler)

            val end = System.currentTimeMillis() + 4000
            while (System.currentTimeMillis() < end && frames[0] < 5) Thread.sleep(100)
        } finally {
            try { session?.close() } catch (_: Throwable) {}
            try { device?.close() } catch (_: Throwable) {}
            try { reader.close() } catch (_: Throwable) {}
        }
        val n = frames[0]
        return if (n > 0) "кадри отримано: $n, яскравість ${fmt1(bright / n)} (з 255), розмір ${size.width}x${size.height}"
        else "кадрів не отримано${if (error != null) " ($error)" else ""}"
    }

    private fun yBrightness(img: android.media.Image): Double {
        val p = img.planes[0]
        val buf = p.buffer
        val rs = p.rowStride
        val ps = p.pixelStride
        var sum = 0L
        var cnt = 0
        var y = 0
        while (y < img.height) {
            var x = 0
            while (x < img.width) {
                val idx = y * rs + x * ps
                if (idx < buf.limit()) { sum += buf.get(idx).toInt() and 0xFF; cnt++ }
                x += 8
            }
            y += 8
        }
        return if (cnt > 0) sum.toDouble() / cnt else 0.0
    }
}
