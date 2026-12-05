package ua.offlineautonav.vision

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import android.hardware.camera2.CameraCharacteristics
import android.util.Size
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import ua.offlineautonav.core.BlackBoxLogger
import ua.offlineautonav.core.CameraSource
import ua.offlineautonav.core.DeviceProfile
import ua.offlineautonav.core.LatLon
import ua.offlineautonav.core.LogCat
import ua.offlineautonav.core.SettingsStore
import ua.offlineautonav.data.Place
import ua.offlineautonav.data.UserDatabase
import ua.offlineautonav.sensors.AdaptiveMotionProvider
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs

enum class DetKind { RADAR, SPEED_SIGN, CCTV, OCR, SIGN }

/** Розпізнаний об'єкт; [box] — нормалізовані координати (0..1) у вертикальній орієнтації кадру. */
data class Detection(
    val kind: DetKind,
    val box: RectF,
    val label: String,
    val confidence: Float,
    val value: Int? = null,
    val ts: Long = System.currentTimeMillis()
)

data class VisionState(
    val active: Boolean = false,
    val fps: Float = 0f,
    val cameraName: String = "",
    val detections: List<Detection> = emptyList(),
    val unpavedScore: Float = 0f,
    val flowConfidence: Float = 0f,
    val brightness: Float = 0f,
    val frameAspect: Float = 4f / 3f,
    val detectorLoaded: Boolean = false,
    val error: String? = null,
    val lastSpeedSign: Int? = null,
    val lastSpeedSignTs: Long = 0,
    val lastOcrSettlement: String? = null
)

/**
 * Універсальний провайдер камери: CameraX (основна камера смартфона з автофокусом/стабілізацією)
 * або зовнішня USB-камера (LENS_FACING_EXTERNAL) + Edge AI + OCR + візуальна одометрія.
 */
class UniversalCameraVisionProvider(
    private val context: Context,
    private val settings: SettingsStore,
    private val profileProvider: () -> DeviceProfile,
    private val motion: AdaptiveMotionProvider,
    private val userDb: UserDatabase,
    private val log: BlackBoxLogger
) {
    private val _state = MutableStateFlow(VisionState())
    val state: StateFlow<VisionState> = _state

    /** Поточна позиція та населені пункти поруч — для звірки OCR. */
    @Volatile var positionProvider: () -> LatLon? = { null }
    @Volatile var settlementsProvider: (LatLon) -> List<Place> = { emptyList() }

    private var executor: ExecutorService = Executors.newSingleThreadExecutor()
    private var cameraProvider: ProcessCameraProvider? = null
    private var handle = 0L
    private val flowOut = FloatArray(7)
    private val circleOut = FloatArray(5 * 8)
    private var frameCount = 0L
    private var fpsWindowStart = 0L
    private var fpsFrames = 0
    private var fps = 0f
    private var lastFrameTs = 0L
    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    private var detector: ObjectDetector? = null
    private var detectorTried = false
    private var tracked = ArrayList<Detection>()
    @Volatile private var lastBitmap: Bitmap? = null
    private var lastAutoSample = 0L
    private var unpavedSmoothed = 0f
    private var settlementsCache: List<Place> = emptyList()
    private var settlementsAt: LatLon? = null

    private val MAX_SAMPLES = 300
    val samplesDir: File get() = File(context.filesDir, "learning_samples").apply { mkdirs() }

    @SuppressLint("UnsafeOptInUsageError")
    fun bind(owner: LifecycleOwner, previewView: PreviewView) {
        val source = settings.value.cameraSource
        if (source == CameraSource.OFF) {
            _state.value = VisionState(active = false, error = "off")
            return
        }
        if (!NativeVision.loaded) log.w(LogCat.CAMERA, "Нативний модуль зору не завантажено")
        val pm = context.packageManager
        val anyCamera = pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA_ANY) ||
            pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA) ||
            pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA_FRONT) ||
            pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA_EXTERNAL)
        // USB-камера на магнітолі може не оголошувати feature, тож лише попереджаємо
        if (!anyCamera) log.w(LogCat.CAMERA, "Система не повідомляє про камеру; пробую знайти будь-яку")
        val future = try {
            ProcessCameraProvider.getInstance(context)
        } catch (t: Throwable) {
            _state.value = VisionState(active = false, error = "Камера недоступна")
            log.e(LogCat.CAMERA, "CameraX не ініціалізовано", t)
            return
        }
        future.addListener({
            try {
                val provider = future.get()
                cameraProvider = provider
                provider.unbindAll()
                val selector = chooseSelector(provider, source)
                if (selector == null) {
                    _state.value = VisionState(active = false, error = "Камера недоступна")
                    log.w(LogCat.CAMERA, "Немає доступної камери ($source)")
                    return@addListener
                }
                val profile = profileProvider()
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                val resSelector = ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(profile.analysisWidth, profile.analysisHeight),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                        )
                    ).build()
                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(resSelector)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                    .build()
                if (executor.isShutdown) executor = Executors.newSingleThreadExecutor()
                analysis.setAnalyzer(executor) { img -> analyze(img) }
                try {
                    provider.bindToLifecycle(owner, selector, preview, analysis)
                } catch (e: IllegalArgumentException) {
                    // Жодна камера не відповідає селектору: пробуємо першу доступну
                    log.w(LogCat.CAMERA, "Камера за селектором не знайдена, пробую будь-яку: ${e.message}")
                    val first = provider.availableCameraInfos.firstOrNull()
                    if (first == null) {
                        _state.value = VisionState(active = false, error = "Камера недоступна")
                        log.w(LogCat.CAMERA, "Камер на пристрої немає: зір вимкнено")
                        return@addListener
                    }
                    provider.unbindAll()
                    val any = CameraSelector.Builder().addCameraFilter { list -> list.filter { it == first } }.build()
                    provider.bindToLifecycle(owner, any, preview, analysis)
                }
                if (handle == 0L && NativeVision.loaded) handle = NativeVision.create()
                _state.value = _state.value.copy(active = true, error = null, cameraName = if (source == CameraSource.EXTERNAL) "USB-камера" else "Основна камера")
                log.i(LogCat.CAMERA, "Камеру запущено: ${_state.value.cameraName}")
            } catch (t: Throwable) {
                _state.value = VisionState(active = false, error = t.message ?: "Помилка камери")
                log.e(LogCat.CAMERA, "Не вдалося запустити камеру", t)
            }
        }, ContextCompat.getMainExecutor(context))
    }

    @androidx.annotation.OptIn(markerClass = [ExperimentalCamera2Interop::class])
    private fun chooseSelector(provider: ProcessCameraProvider, source: CameraSource): CameraSelector? {
        val infos = provider.availableCameraInfos
        if (infos.isEmpty()) return null
        if (source == CameraSource.EXTERNAL) {
            val ext = CameraSelector.Builder().addCameraFilter { list ->
                list.filter {
                    Camera2CameraInfo.from(it).getCameraCharacteristic(CameraCharacteristics.LENS_FACING) ==
                        CameraCharacteristics.LENS_FACING_EXTERNAL
                }
            }.build()
            val hasExt = infos.any {
                Camera2CameraInfo.from(it).getCameraCharacteristic(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_EXTERNAL
            }
            if (hasExt) return ext
            log.w(LogCat.CAMERA, "Зовнішню USB-камеру не знайдено, використовую доступну")
        }
        if (provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) return CameraSelector.DEFAULT_BACK_CAMERA
        // Магнітоли часто реєструють єдину камеру як «фронтальну»
        val first = infos.first()
        return CameraSelector.Builder().addCameraFilter { list -> list.filter { it == first } }.build()
    }

    fun unbind() {
        runCatching { cameraProvider?.unbindAll() }
        _state.value = _state.value.copy(active = false)
    }

    private fun analyze(image: ImageProxy) {
        try {
            val now = System.currentTimeMillis()
            frameCount++
            fpsFrames++
            if (fpsWindowStart == 0L) fpsWindowStart = now
            if (now - fpsWindowStart >= 1000) {
                fps = fpsFrames * 1000f / (now - fpsWindowStart)
                fpsFrames = 0
                fpsWindowStart = now
            }
            val dt = if (lastFrameTs > 0) (now - lastFrameTs) / 1000.0 else 0.033
            lastFrameTs = now
            val rotation = image.imageInfo.rotationDegrees
            val planes = image.planes
            val y = planes[0]
            val u = planes[1]
            val v = planes[2]
            val uprightW = if (rotation % 180 == 0) image.width else image.height
            val uprightH = if (rotation % 180 == 0) image.height else image.width

            // ---- Візуальна одометрія + детектор ґрунту ----
            var flowConf = 0f
            if (handle != 0L) {
                y.buffer.rewind(); u.buffer.rewind(); v.buffer.rewind()
                if (NativeVision.processFlow(
                        handle, y.buffer, u.buffer, v.buffer, image.width, image.height,
                        y.rowStride, u.rowStride, u.pixelStride, rotation, flowOut
                    )
                ) {
                    flowConf = flowOut[2]
                    val fovRad = Math.toRadians(settings.value.arFovDeg.toDouble())
                    val radPerPx = fovRad / uprightW
                    val yaw = if (flowConf > 0.15f && dt > 0) flowOut[0] * radPerPx / dt else null
                    val flowMag = if (flowConf > 0.15f && dt > 0) (flowOut[1] / uprightH) / dt else null
                    val moving = if (flowConf > 0.15f) abs(flowOut[1]) >= 1f || abs(flowOut[0]) >= 2f else null
                    motion.onVisionFlow(yaw, flowMag?.coerceAtLeast(0.0), moving)
                    unpavedSmoothed += 0.05f * (flowOut[3] - unpavedSmoothed)
                }
            }

            // ---- Важке розпізнавання (кожен N-й кадр) ----
            val profile = profileProvider()
            val heavy = frameCount % profile.heavyVisionEvery == 0L
            val fresh = ArrayList<Detection>()
            if (heavy) {
                val bmp = image.toBitmap()
                val upright = rotateBitmap(bmp, rotation)
                if (upright !== bmp) bmp.recycle()
                lastBitmap?.let { if (!it.isRecycled) it.recycle() }
                lastBitmap = upright

                // 1) Круглі знаки обмеження: нативний детектор кандидатів + OCR цифр
                if (NativeVision.loaded) {
                    y.buffer.rewind(); u.buffer.rewind(); v.buffer.rewind()
                    val n = NativeVision.detectRedCircles(
                        y.buffer, u.buffer, v.buffer, image.width, image.height,
                        y.rowStride, u.rowStride, u.pixelStride, circleOut, 8
                    )
                    val candidates = (0 until n).map { i ->
                        val r = RectF(circleOut[i * 5], circleOut[i * 5 + 1], circleOut[i * 5] + circleOut[i * 5 + 2], circleOut[i * 5 + 1] + circleOut[i * 5 + 3])
                        rotateRect(r, image.width.toFloat(), image.height.toFloat(), rotation) to circleOut[i * 5 + 4]
                    }.sortedByDescending { it.second }.take(3)
                    for ((rect, score) in candidates) {
                        val limit = readSpeedLimit(upright, rect) ?: continue
                        fresh.add(
                            Detection(
                                DetKind.SPEED_SIGN,
                                RectF(rect.left / uprightW, rect.top / uprightH, rect.right / uprightW, rect.bottom / uprightH),
                                "ЗНАК $limit", score, limit
                            )
                        )
                        _state.value = _state.value.copy(lastSpeedSign = limit, lastSpeedSignTs = now)
                    }
                }

                // 2) Edge AI детектор радарів / CCTV
                if (!detectorTried) {
                    detectorTried = true
                    detector = ObjectDetector.load(context, if (profile.lowMemory) 2 else 4)
                    log.i(LogCat.CAMERA, if (detector != null) "Модель детектора завантажено (${detector?.labels?.size} класів)" else "Модель детектора відсутня — радари з офлайн-бази")
                }
                detector?.let { det ->
                    for (d in det.detect(upright)) {
                        val l = d.label.lowercase()
                        val kind = when {
                            "speed_camera" in l || "radar" in l -> DetKind.RADAR
                            "cctv" in l || "surveillance" in l -> DetKind.CCTV
                            "5_76" in l || "5.76" in l -> DetKind.RADAR
                            "speed_sign" in l || "limit" in l -> DetKind.SIGN
                            else -> DetKind.SIGN
                        }
                        val label = when (kind) {
                            DetKind.RADAR -> if ("5_76" in l || "5.76" in l) "ЗНАК 5.76" else "РАДАР ${(d.score * 100).toInt()}%"
                            DetKind.CCTV -> "CCTV"
                            else -> d.label.uppercase()
                        }
                        fresh.add(Detection(kind, d.box, label, d.score))
                        if (d.score in 0.35f..0.55f && now - lastAutoSample > 30_000) {
                            lastAutoSample = now
                            saveSample("uncertain_${d.label}", "score=${d.score}")
                        }
                    }
                }

                // 3) OCR вказівників (латинська транслітерація назв населених пунктів)
                val ocrEvery = profile.heavyVisionEvery * 5L
                if (frameCount % ocrEvery == 0L) {
                    ocrSettlements(upright)?.let { fresh.add(it) }
                }
            }

            // ---- Трекінг детекцій із згасанням (щоб рамки не блимали) ----
            val keepMs = 900L
            val merged = ArrayList<Detection>()
            merged.addAll(fresh)
            for (old in tracked) {
                if (now - old.ts > keepMs) continue
                if (fresh.any { it.kind == old.kind && RectF.intersects(it.box, old.box) }) continue
                merged.add(old)
            }
            tracked = merged
            _state.value = _state.value.copy(
                active = true, fps = fps, detections = merged.toList(),
                unpavedScore = unpavedSmoothed, flowConfidence = flowConf, brightness = flowOut[4],
                frameAspect = uprightW.toFloat() / uprightH.toFloat(),
                detectorLoaded = detector != null
            )
        } catch (t: Throwable) {
            log.throttled("vision_err", 30_000, "E", LogCat.CAMERA, "Аналіз кадру: ${t.message}")
        } finally {
            image.close()
        }
    }

    private fun readSpeedLimit(bitmap: Bitmap, rect: RectF): Int? {
        val pad = rect.width() * 0.08f
        val l = (rect.left + pad).toInt().coerceIn(0, bitmap.width - 1)
        val t = (rect.top + pad).toInt().coerceIn(0, bitmap.height - 1)
        val r = (rect.right - pad).toInt().coerceIn(l + 1, bitmap.width)
        val b = (rect.bottom - pad).toInt().coerceIn(t + 1, bitmap.height)
        if (r - l < 12 || b - t < 12) return null
        var crop = Bitmap.createBitmap(bitmap, l, t, r - l, b - t)
        if (crop.width < 96) {
            val k = 96f / crop.width
            val scaled = Bitmap.createScaledBitmap(crop, 96, (crop.height * k).toInt().coerceAtLeast(32), true)
            crop.recycle()
            crop = scaled
        }
        return try {
            val text = Tasks.await(recognizer.process(InputImage.fromBitmap(crop, 0)), 600, TimeUnit.MILLISECONDS)
            val digits = text.text.filter { it.isDigit() }
            val value = digits.toIntOrNull()
            if (value != null && value in VALID_LIMITS) value else null
        } catch (_: Throwable) {
            null
        } finally {
            crop.recycle()
        }
    }

    private fun ocrSettlements(bitmap: Bitmap): Detection? {
        val pos = positionProvider() ?: return null
        val at = settlementsAt
        if (at == null || ua.offlineautonav.core.Geo.distance(at, pos) > 5000) {
            settlementsCache = settlementsProvider(pos)
            settlementsAt = pos
        }
        if (settlementsCache.isEmpty()) return null
        return try {
            val text = Tasks.await(recognizer.process(InputImage.fromBitmap(bitmap, 0)), 1500, TimeUnit.MILLISECONDS)
            for (block in text.textBlocks) {
                for (line in block.lines) {
                    val norm = normalizeLatin(line.text)
                    if (norm.length < 4) continue
                    val match = settlementsCache.firstOrNull { p ->
                        val n = normalizeLatin(p.nameLatin ?: return@firstOrNull false)
                        n.length >= 4 && (n == norm || (norm.contains(n) && n.length >= 5) || (n.length >= 6 && levenshtein(n, norm) <= 1))
                    } ?: continue
                    val bb = line.boundingBox ?: continue
                    _state.value = _state.value.copy(lastOcrSettlement = match.name)
                    log.throttled("ocr_${match.id}", 120_000, "I", LogCat.CAMERA, "OCR вказівника: ${match.name}")
                    return Detection(
                        DetKind.OCR,
                        RectF(bb.left.toFloat() / bitmap.width, bb.top.toFloat() / bitmap.height, bb.right.toFloat() / bitmap.width, bb.bottom.toFloat() / bitmap.height),
                        "OCR: ${match.name.uppercase()}", 0.9f
                    )
                }
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    /** Збереження семпла навчання (останній кадр + мітка) у learning_samples/. */
    fun saveSample(label: String, meta: String): Boolean {
        val bmp = lastBitmap ?: return false
        if (bmp.isRecycled) return false
        return try {
            // Захист пам'яті магнітоли: не зберігати, якщо вільно < 300 МБ; тримати не більше 300 кадрів
            if (context.filesDir.usableSpace < 300L * 1024 * 1024) {
                log.w(LogCat.LEARN, "Мало вільної пам'яті — семпл не збережено")
                return false
            }
            val name = "sample_${System.currentTimeMillis()}_${label.replace(Regex("[^A-Za-z0-9_]"), "_")}.jpg"
            File(samplesDir, name).outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 75, it) }
            samplesDir.listFiles()?.filter { it.isFile && it.name.endsWith(".jpg") }?.sortedByDescending { it.lastModified() }
                ?.drop(MAX_SAMPLES)?.forEach { runCatching { it.delete() } }
            val pos = positionProvider()
            userDb.addSample(name, label, pos?.lat, pos?.lon, meta)
            log.i(LogCat.LEARN, "Семпл навчання збережено: $label")
            true
        } catch (t: Throwable) {
            log.e(LogCat.LEARN, "Не вдалося зберегти семпл", t)
            false
        }
    }

    fun release() {
        unbind()
        executor.shutdown()
        if (handle != 0L) {
            NativeVision.release(handle); handle = 0L
        }
        detector?.close()
    }

    private fun rotateBitmap(src: Bitmap, rotation: Int): Bitmap {
        if (rotation == 0) return src
        val m = Matrix().apply { postRotate(rotation.toFloat()) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
    }

    /** Поворот прямокутника з координат сирого кадру у вертикальну орієнтацію. */
    private fun rotateRect(r: RectF, w: Float, h: Float, rotation: Int): RectF = when (rotation) {
        90 -> RectF(h - r.bottom, r.left, h - r.top, r.right)
        180 -> RectF(w - r.right, h - r.bottom, w - r.left, h - r.top)
        270 -> RectF(r.top, w - r.right, r.bottom, w - r.left)
        else -> RectF(r)
    }

    companion object {
        val VALID_LIMITS = setOf(5, 10, 20, 30, 40, 50, 60, 70, 80, 90, 100, 110, 120, 130)

        fun normalizeLatin(s: String): String = s.uppercase().filter { it in 'A'..'Z' }

        fun levenshtein(a: String, b: String): Int {
            if (abs(a.length - b.length) > 2) return 99
            val dp = IntArray(b.length + 1) { it }
            for (i in 1..a.length) {
                var prev = dp[0]
                dp[0] = i
                for (j in 1..b.length) {
                    val tmp = dp[j]
                    dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1)
                    prev = tmp
                }
            }
            return dp[b.length]
        }
    }
}
