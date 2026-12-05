package ua.offlineautonav.sensors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import ua.offlineautonav.core.BlackBoxLogger
import ua.offlineautonav.core.LogCat
import kotlin.math.sqrt

/**
 * Проєкція кутової швидкості на вертикаль: працює за будь-якої орієнтації тримача
 * (портрет / альбом / нахил). Оцінка дрейфу гіроскопа під час стоянки.
 */
class YawEstimator {
    private val up = doubleArrayOf(0.0, 0.0, 1.0)
    private var bias = 0.0
    @Volatile var stationary = false

    fun onGravity(x: Double, y: Double, z: Double, alpha: Double = 1.0) {
        val n = sqrt(x * x + y * y + z * z)
        if (n < 1e-3) return
        up[0] += alpha * (x / n - up[0])
        up[1] += alpha * (y / n - up[1])
        up[2] += alpha * (z / n - up[2])
        val m = sqrt(up[0] * up[0] + up[1] * up[1] + up[2] * up[2])
        up[0] /= m; up[1] /= m; up[2] /= m
    }

    /** Повертає кутову швидкість рискання (рад/с, + проти годинникової стрілки, вигляд зверху). */
    fun onGyro(gx: Double, gy: Double, gz: Double): Double {
        val raw = gx * up[0] + gy * up[1] + gz * up[2]
        if (stationary) bias += 0.02 * (raw - bias)
        return raw - bias
    }
}

/** Відносна висота з барометра: швидка мінус повільна складова (виявлення мостів / естакад). */
class BaroFilter {
    private var fast = Double.NaN
    private var slow = Double.NaN
    fun update(pressureHpa: Double): Double {
        val alt = SensorManager.getAltitude(SensorManager.PRESSURE_STANDARD_ATMOSPHERE, pressureHpa.toFloat()).toDouble()
        if (fast.isNaN()) { fast = alt; slow = alt }
        fast += 0.2 * (alt - fast)
        slow += 0.002 * (alt - slow)
        return fast - slow
    }
}

/** Гіроскоп + гравітація + барометр смартфона (Xiaomi 17 та інші). */
class PhoneImuProvider(private val context: Context, private val log: BlackBoxLogger) : ImuProvider, SensorEventListener {
    override val name = "Гіроскоп + барометр смартфона"
    private val _state = MutableStateFlow(LinkState.OFF)
    override val state: StateFlow<LinkState> = _state
    private val _samples = MutableStateFlow<ImuSample?>(null)
    override val samples: StateFlow<ImuSample?> = _samples
    private val _baro = MutableStateFlow<BaroSample?>(null)
    override val baro: StateFlow<BaroSample?> = _baro
    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    val yaw = YawEstimator()
    private val baroFilter = BaroFilter()
    private var smoothedYaw = 0.0
    private var lastPublish = 0L

    /** Компас: магнітний азимут (°, 0 = північ) з урахуванням схилення; null — немає магнітометра. */
    private val _compassDeg = MutableStateFlow<Double?>(null)
    val compassDeg: StateFlow<Double?> = _compassDeg
    @Volatile var compassTs = 0L
        private set
    /** Магнітне схилення для поточної місцевості (°), оновлюється ядром за позицією. */
    @Volatile var declinationDeg = 7.0
    /** Лінійне прискорення (м/с², без гравітації) — для перевірки акселерометра. */
    private val _accelMps2 = MutableStateFlow<Double?>(null)
    val accelMps2: StateFlow<Double?> = _accelMps2
    val hasCompass: Boolean get() = sm?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) != null ||
        sm?.getDefaultSensor(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR) != null ||
        (sm?.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD) != null && sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null)
    private val rot = FloatArray(9)
    private val lastAccel = FloatArray(3)
    private val lastMag = FloatArray(3)
    private var haveAccel = false
    private var haveMag = false
    private var useRotationVector = false
    private var gravLp = DoubleArray(3)
    private var compassSmooth = Double.NaN
    private var lastCompassPublish = 0L

    override fun start() {
        val sm = sm
        if (sm == null) {
            _state.value = LinkState.OFF
            log.w(LogCat.IMU, "Служба датчиків недоступна")
            return
        }
        try {
            val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
            if (gyro == null) {
                _state.value = LinkState.OFF
                log.i(LogCat.IMU, "Гіроскоп відсутній на пристрої")
            } else {
                sm.registerListener(this, gyro, SensorManager.SENSOR_DELAY_GAME)
                val grav = sm.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
                grav?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
                _state.value = LinkState.CONNECTED
                log.i(LogCat.IMU, "Гіроскоп смартфона активний: ${gyro.name}")
            }
            // Акселерометр — завжди (навіть без гіроскопа): гравітація та перевірка руху
            sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
                sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
                if (gyro == null) log.i(LogCat.IMU, "Акселерометр активний: ${it.name}")
            }
            // Компас: вектор обертання (найточніше) → геомагнітний вектор → магнітометр + акселерометр
            val rv = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) ?: sm.getDefaultSensor(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR)
            if (rv != null) {
                useRotationVector = true
                sm.registerListener(this, rv, SensorManager.SENSOR_DELAY_UI)
                log.i(LogCat.IMU, "Компас активний (вектор обертання): ${rv.name}")
            } else sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)?.let {
                sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
                log.i(LogCat.IMU, "Компас активний (магнітометр): ${it.name}")
            } ?: log.i(LogCat.IMU, "Магнітометр відсутній — компаса немає")
            sm.getDefaultSensor(Sensor.TYPE_PRESSURE)?.let {
                sm.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
                log.i(LogCat.IMU, "Барометр активний: ${it.name}")
            }
        } catch (t: Throwable) {
            _state.value = LinkState.OFF
            log.w(LogCat.IMU, "Датчики не запущено: ${t.message}")
        }
    }

    override fun stop() {
        runCatching { sm?.unregisterListener(this) }
        _state.value = LinkState.OFF
    }

    override fun onSensorChanged(e: SensorEvent) {
        when (e.sensor.type) {
            Sensor.TYPE_GRAVITY -> yaw.onGravity(e.values[0].toDouble(), e.values[1].toDouble(), e.values[2].toDouble(), 0.3)
            Sensor.TYPE_ACCELEROMETER -> {
                yaw.onGravity(e.values[0].toDouble(), e.values[1].toDouble(), e.values[2].toDouble(), 0.02)
                System.arraycopy(e.values, 0, lastAccel, 0, 3); haveAccel = true
                for (i in 0..2) gravLp[i] += 0.1 * (e.values[i] - gravLp[i])
                val lx = e.values[0] - gravLp[0]; val ly = e.values[1] - gravLp[1]; val lz = e.values[2] - gravLp[2]
                _accelMps2.value = sqrt(lx * lx + ly * ly + lz * lz)
                if (!useRotationVector && haveMag) computeCompassFromAccelMag()
            }
            Sensor.TYPE_MAGNETIC_FIELD -> {
                System.arraycopy(e.values, 0, lastMag, 0, 3); haveMag = true
                if (haveAccel) computeCompassFromAccelMag()
            }
            Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR -> {
                runCatching { SensorManager.getRotationMatrixFromVector(rot, e.values) }.onSuccess { publishCompass() }
            }
            Sensor.TYPE_GYROSCOPE -> {
                val y = yaw.onGyro(e.values[0].toDouble(), e.values[1].toDouble(), e.values[2].toDouble())
                smoothedYaw += 0.25 * (y - smoothedYaw)
                val now = System.currentTimeMillis()
                if (now - lastPublish >= 20) {
                    lastPublish = now
                    _samples.value = ImuSample(now, smoothedYaw, null)
                }
            }
            Sensor.TYPE_PRESSURE -> {
                val p = e.values[0].toDouble()
                _baro.value = BaroSample(System.currentTimeMillis(), p, baroFilter.update(p))
            }
        }
    }

    private fun computeCompassFromAccelMag() {
        if (SensorManager.getRotationMatrix(rot, null, lastAccel, lastMag)) publishCompass()
    }

    /**
     * Азимут «вперед» з матриці обертання (пристрій → світ: X схід, Y північ, Z вгору).
     * Пристрій вертикально в тримачі — вперед дивиться задня камера (вісь -Z);
     * пристрій лежить пласко — вперед верх екрана (вісь Y).
     */
    private fun publishCompass() {
        val upright = kotlin.math.abs(rot[8]) < 0.7f
        val east = if (upright) -rot[2] else rot[1]
        val north = if (upright) -rot[5] else rot[4]
        if (kotlin.math.hypot(east, north) < 0.2f) return
        val az = (Math.toDegrees(kotlin.math.atan2(east.toDouble(), north.toDouble())) + declinationDeg + 360.0) % 360.0
        compassSmooth = if (compassSmooth.isNaN()) az else {
            val d = ((az - compassSmooth + 540.0) % 360.0) - 180.0
            (compassSmooth + 0.15 * d + 360.0) % 360.0
        }
        val now = System.currentTimeMillis()
        compassTs = now
        if (now - lastCompassPublish >= 100) {
            lastCompassPublish = now
            _compassDeg.value = compassSmooth
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}

/**
 * USB-гіроскоп (ESP32 + MPU6050/BMI160) через CDC, 115200 бод.
 * Протокол рядків: "IMU,gx,gy,gz,ax,ay,az" (рад/с, м/с²), "BARO,hPa".
 * Скетч прошивки: tools/esp32_imu/esp32_imu.ino
 */
class UsbImuProvider(private val log: BlackBoxLogger) : ImuProvider {
    override val name = "USB-гіроскоп (ESP32)"
    private val _state = MutableStateFlow(LinkState.OFF)
    override val state: StateFlow<LinkState> = _state
    private val _samples = MutableStateFlow<ImuSample?>(null)
    override val samples: StateFlow<ImuSample?> = _samples
    private val _baro = MutableStateFlow<BaroSample?>(null)
    override val baro: StateFlow<BaroSample?> = _baro
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var serial: UsbSerial? = null
    val yaw = YawEstimator()
    private val baroFilter = BaroFilter()

    override fun start() {
        if (serial == null) _state.value = LinkState.SEARCHING
    }

    fun attach(port: UsbSerial, pending: String = "") {
        detach()
        serial = port
        _state.value = LinkState.CONNECTED
        log.i(LogCat.IMU, "USB-гіроскоп підключено")
        job = scope.launch {
            val buf = ByteArray(1024)
            val line = StringBuilder(pending)
            var smoothed = 0.0
            try {
                while (isActive) {
                    val n = port.read(buf, 300)
                    for (k in 0 until maxOf(n, 0)) {
                        val ch = buf[k].toInt().toChar()
                        if (ch == '\n') {
                            val parts = line.toString().trim().split(',')
                            line.setLength(0)
                            if (parts.size >= 7 && parts[0] == "IMU") {
                                val v = parts.drop(1).map { it.toDoubleOrNull() ?: 0.0 }
                                yaw.onGravity(v[3], v[4], v[5], 0.02)
                                val y = yaw.onGyro(v[0], v[1], v[2])
                                smoothed += 0.25 * (y - smoothed)
                                _samples.value = ImuSample(System.currentTimeMillis(), smoothed, null)
                            } else if (parts.size >= 2 && parts[0] == "BARO") {
                                parts[1].toDoubleOrNull()?.let { p ->
                                    _baro.value = BaroSample(System.currentTimeMillis(), p, baroFilter.update(p))
                                }
                            }
                        } else if (line.length < 200) line.append(ch)
                    }
                }
            } catch (t: Throwable) {
                log.e(LogCat.IMU, "USB-гіроскоп помилка", t)
                _state.value = LinkState.ERROR
            }
        }
    }

    fun detach() {
        job?.cancel()
        serial?.close()
        serial = null
    }

    override fun stop() {
        detach()
        _state.value = LinkState.OFF
    }
}
