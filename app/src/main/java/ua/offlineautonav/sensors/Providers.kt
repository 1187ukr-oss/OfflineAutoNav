package ua.offlineautonav.sensors

import kotlinx.coroutines.flow.StateFlow
import ua.offlineautonav.core.LatLon

/** Стан підключення джерела. */
enum class LinkState { OFF, SEARCHING, CONNECTED, ERROR }

/** Дані з CAN-шини / OBD: швидкість, кут керма, селектор. */
data class CanSample(
    val ts: Long,
    val speedKmh: Double?,
    val steeringDeg: Double?,
    val gear: Gear = Gear.UNKNOWN
)

enum class Gear { UNKNOWN, P, R, N, D }

/** Інерціальні дані: кутова швидкість рискання навколо вертикалі (рад/с, + проти год. стрілки). */
data class ImuSample(val ts: Long, val yawRateRad: Double, val forwardAccel: Double?)

/** Барометр: тиск та відносна висота. */
data class BaroSample(val ts: Long, val pressureHpa: Double, val relAltitudeM: Double)

/** Сирий супутниковий фікс. */
data class GnssFix(
    val ts: Long,
    val position: LatLon,
    val accuracyM: Double,
    val speedMps: Double?,
    val bearingDeg: Double?,
    val altitudeM: Double?,
    val fromNmea: Boolean
)

/** Якість супутникового сигналу. */
data class GnssQuality(
    val satsVisible: Int = 0,
    val satsUsed: Int = 0,
    val meanCn0: Double = 0.0,
    val cn0StdDev: Double = 0.0,
    val dualFrequency: Boolean = false,
    val agcDb: Double? = null,
    val constellations: Set<String> = emptySet()
)

/** Стратегія CAN-шини (Teyes broadcast, USB-CAN slcan, ELM327). */
interface CanBusProvider {
    val name: String
    val state: StateFlow<LinkState>
    val samples: StateFlow<CanSample?>
    fun start()
    fun stop()
}

/** Стратегія інерціального датчика (гіроскоп смартфона, USB-IMU). */
interface ImuProvider {
    val name: String
    val state: StateFlow<LinkState>
    val samples: StateFlow<ImuSample?>
    val baro: StateFlow<BaroSample?>
    fun start()
    fun stop()
}

/** Сирі дані GNSS. */
interface GnssRawProvider {
    val fixes: StateFlow<GnssFix?>
    val quality: StateFlow<GnssQuality>
    fun start()
    fun stop()
}

/** Стільникові вишки та Wi-Fi. */
data class CellObservation(val mcc: Int, val mnc: Int, val area: Int, val cid: Long, val dbm: Int, val tech: String, val registered: Boolean)

data class RadioSnapshot(
    val ts: Long,
    val cells: List<CellObservation>,
    val wifiCount: Int,
    val estimate: LatLon?,
    val estimateAccuracyM: Double?
) {
    val servingMcc: Int? get() = cells.firstOrNull { it.registered }?.mcc ?: cells.firstOrNull()?.mcc
}

interface RadioLocationProvider {
    val snapshot: StateFlow<RadioSnapshot?>
    fun start()
    fun stop()
}
