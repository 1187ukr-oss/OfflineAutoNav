package ua.offlineautonav.sensors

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
import ua.offlineautonav.core.DeviceProfile
import ua.offlineautonav.core.LogCat
import ua.offlineautonav.core.MotionSourceType
import ua.offlineautonav.core.SettingsStore
import kotlin.math.abs
import kotlin.math.tan

/** Об'єднаний стан руху авто. */
data class MotionState(
    val ts: Long = 0,
    val speedMps: Double? = null,
    val speedSource: String? = null,
    val yawRateRad: Double? = null,
    val yawSource: String? = null,
    val steeringDeg: Double? = null,
    val gear: Gear = Gear.UNKNOWN,
    val baroRelAltM: Double? = null,
    val visionMoving: Boolean? = null,
    val stationary: Boolean = false,
    val canLink: LinkState = LinkState.OFF,
    val canName: String? = null,
    val imuLink: LinkState = LinkState.OFF,
    val imuName: String? = null
)

/**
 * Адаптивний вибір джерел руху:
 *  швидкість: USB-CAN → Teyes CAN → ELM327 → візуальна одометрія (з калібруванням по GNSS);
 *  рискання:  USB-IMU → гіроскоп смартфона → кермо (велосипедна модель) → візуальна одометрія.
 */
class AdaptiveMotionProvider(
    private val settings: SettingsStore,
    private val profileProvider: () -> DeviceProfile,
    val teyes: TeyesCanBroadcastProvider,
    val usbCan: UsbCanProvider,
    val elm: Elm327Provider,
    val phoneImu: PhoneImuProvider,
    val usbImu: UsbImuProvider,
    private val log: BlackBoxLogger
) {
    private val _state = MutableStateFlow(MotionState())
    val state: StateFlow<MotionState> = _state
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null

    // Візуальна одометрія (оновлює провайдер камери)
    @Volatile private var visionYaw: Double? = null
    @Volatile private var visionFlow: Double? = null
    @Volatile private var visionTs = 0L
    @Volatile private var visionScale: Double? = null
    @Volatile private var visionMovingFlag: Boolean? = null

    private var lastSpeedSource: String? = null
    private var lastYawSource: String? = null

    fun start() {
        val s = settings.value.motionSources
        if (MotionSourceType.TEYES_CAN in s) teyes.start()
        if (MotionSourceType.USB_CAN in s) usbCan.start()
        if (MotionSourceType.ELM327 in s) elm.start()
        if (MotionSourceType.PHONE_IMU in s) phoneImu.start()
        if (MotionSourceType.USB_IMU in s) usbImu.start()
        job?.cancel()
        job = scope.launch {
            while (isActive) {
                tick()
                delay(50)
            }
        }
    }

    fun stop() {
        job?.cancel()
        teyes.stop(); usbCan.stop(); elm.stop(); phoneImu.stop(); usbImu.stop()
    }

    fun restart() {
        stop(); start()
    }

    /** Дані optical flow: [yawRate] рад/с, [flowMagnitude] — сирий потік дороги, [moving] — ознака руху. */
    fun onVisionFlow(yawRate: Double?, flowMagnitude: Double?, moving: Boolean?) {
        visionYaw = yawRate
        visionFlow = flowMagnitude
        visionMovingFlag = moving
        visionTs = System.currentTimeMillis()
    }

    /** Калібрування масштабу візуальної одометрії за довіреною швидкістю (GNSS або CAN). */
    fun onReferenceSpeed(speedMps: Double) {
        val f = visionFlow ?: return
        if (speedMps < 4.0 || f < 0.05 || System.currentTimeMillis() - visionTs > 500) return
        val k = speedMps / f
        val cur = visionScale
        visionScale = if (cur == null) k else cur + 0.02 * (k - cur)
    }

    private fun tick() {
        val now = System.currentTimeMillis()
        val enabled = settings.value.motionSources
        fun fresh(ts: Long?, maxAge: Long = 1500) = ts != null && now - ts < maxAge

        // ---- Швидкість ----
        var speed: Double? = null
        var speedSrc: String? = null
        var steering: Double? = null
        var gear = Gear.UNKNOWN
        var canLink = LinkState.OFF
        var canName: String? = null
        val canCandidates = listOf(
            Triple(usbCan, MotionSourceType.USB_CAN, "CAN"),
            Triple(teyes, MotionSourceType.TEYES_CAN, "CAN"),
            Triple(elm, MotionSourceType.ELM327, "OBD")
        )
        for ((p, type, label) in canCandidates) {
            if (type !in enabled) continue
            val st = p.state.value
            if (st == LinkState.CONNECTED && canLink != LinkState.CONNECTED) {
                canLink = st; canName = p.name
            } else if (st == LinkState.SEARCHING && canLink == LinkState.OFF) {
                canLink = st; canName = p.name
            }
            val smp = p.samples.value ?: continue
            if (!fresh(smp.ts, 2000)) continue
            if (speed == null && smp.speedKmh != null) {
                speed = smp.speedKmh / 3.6; speedSrc = label
            }
            if (steering == null && smp.steeringDeg != null) steering = smp.steeringDeg
            if (gear == Gear.UNKNOWN) gear = smp.gear
        }
        val vScale = visionScale
        val vFlow = visionFlow
        if (speed == null && MotionSourceType.VISION in enabled && vScale != null && vFlow != null && fresh(visionTs, 600)) {
            speed = vScale * vFlow
            speedSrc = "КАМЕРА"
        }
        if (gear == Gear.R && speed != null) speed = -abs(speed)

        // ---- Рискання ----
        var yaw: Double? = null
        var yawSrc: String? = null
        var imuLink = LinkState.OFF
        var imuName: String? = null
        var baro: Double? = null
        val imuCandidates = listOf(usbImu to MotionSourceType.USB_IMU, phoneImu to MotionSourceType.PHONE_IMU)
        for ((p, type) in imuCandidates) {
            if (type !in enabled) continue
            val st = p.state.value
            if (st == LinkState.CONNECTED && imuLink != LinkState.CONNECTED) {
                imuLink = st; imuName = p.name
            }
            val smp = p.samples.value
            if (yaw == null && smp != null && fresh(smp.ts, 500)) {
                yaw = smp.yawRateRad; yawSrc = "ГІРОСКОП"
            }
            val b = p.baro.value
            if (baro == null && b != null && fresh(b.ts, 5000)) baro = b.relAltitudeM
        }
        if (yaw == null && steering != null && speed != null) {
            // Велосипедна модель Škoda Octavia A5: колісна база 2.578 м, передавальне число керма ≈ 15.5
            val wheelAngle = Math.toRadians(steering / 15.5)
            yaw = speed * tan(wheelAngle) / 2.578
            yawSrc = "КЕРМО"
        }
        if (yaw == null && MotionSourceType.VISION in enabled && fresh(visionTs, 600)) {
            visionYaw?.let { yaw = it; yawSrc = "КАМЕРА" }
        }

        val stationary = speed != null && abs(speed) < 0.3
        phoneImu.yaw.stationary = stationary
        usbImu.yaw.stationary = stationary

        if (speedSrc != lastSpeedSource) {
            log.i(LogCat.CAN, "Джерело швидкості: ${speedSrc ?: "немає (GNSS)"}")
            lastSpeedSource = speedSrc
        }
        if (yawSrc != lastYawSource) {
            log.i(LogCat.IMU, "Джерело курсу: ${yawSrc ?: "немає (GNSS)"}")
            lastYawSource = yawSrc
        }

        _state.value = MotionState(
            ts = now, speedMps = speed, speedSource = speedSrc, yawRateRad = yaw, yawSource = yawSrc,
            steeringDeg = steering, gear = gear, baroRelAltM = baro,
            visionMoving = if (fresh(visionTs, 1000)) visionMovingFlag else null,
            stationary = stationary, canLink = canLink, canName = canName, imuLink = imuLink, imuName = imuName
        )
        // невикористаний профіль залишено для майбутнього підлаштування частоти
        profileProvider
    }
}
