package ua.offlineautonav.sensors

import android.annotation.SuppressLint
import android.content.Context
import android.location.GnssMeasurementsEvent
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.OnNmeaMessageListener
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import ua.offlineautonav.core.BlackBoxLogger
import ua.offlineautonav.core.Geo
import ua.offlineautonav.core.LatLon
import ua.offlineautonav.core.LogCat
import ua.offlineautonav.data.RegionRepository
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/** Опорний стан, з яким звіряється супутниковий фікс (дає ядро локалізації). */
data class GnssReference(
    val position: LatLon?,
    val positionAccuracyM: Double,
    val speedMps: Double?,
    val speedSource: String?,
    val visionMoving: Boolean?,
    val radioEstimate: LatLon?,
    val radioAccuracyM: Double?,
    val servingMcc: Int?
)

enum class GnssVerdict { NO_SIGNAL, CLEAN, JAMMED, SPOOFED, QUARANTINE }

data class GnssAssessment(
    val verdict: GnssVerdict = GnssVerdict.NO_SIGNAL,
    val trusted: Boolean = false,
    val fix: GnssFix? = null,
    val score: Int = 0,
    val reasons: List<String> = emptyList(),
    val quarantineLeftSec: Int = 0
)

/**
 * Читання сирих GNSS (Location, NMEA, GnssStatus, GnssMeasurements з L1+L5) +
 * 5-рівневий фільтр від РЕБ:
 *  1) кінематика (стрибки, розбіжність із CAN/гіроскопом та автономною позицією);
 *  2) геофенс по Cell ID / MCC та межах регіонів;
 *  3) аналіз C/N0 (однорідність = симулятор) та AGC (глушіння);
 *  4) візуальна верифікація руху камерою;
 *  5) карантин 12 с перед поверненням довіри.
 */
class GnssAntiSpoofingProvider(
    private val context: Context,
    private val regions: RegionRepository,
    private val log: BlackBoxLogger
) : GnssRawProvider {

    private val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val handler = Handler(Looper.getMainLooper())

    private val _fixes = MutableStateFlow<GnssFix?>(null)
    override val fixes: StateFlow<GnssFix?> = _fixes
    private val _quality = MutableStateFlow(GnssQuality())
    override val quality: StateFlow<GnssQuality> = _quality
    private val _assessment = MutableStateFlow(GnssAssessment())
    val assessment: StateFlow<GnssAssessment> = _assessment

    /** Постачальник опорного стану (встановлює ядро локалізації). */
    @Volatile var reference: () -> GnssReference? = { null }

    private var lastAccepted: GnssFix? = null
    private var lastRealLocationTs = 0L
    private var quarantineUntil = 0L
    private var goodStreak = 0
    private var speedMismatchStreak = 0
    private var agcBaseline: Double? = null
    private var lastVerdict = GnssVerdict.NO_SIGNAL
    private var started = false

    // Стан NMEA
    private var nmeaLat: Double? = null
    private var nmeaLon: Double? = null
    private var nmeaAlt: Double? = null
    private var nmeaHdop = 2.0
    private var nmeaSpeed: Double? = null
    private var nmeaCourse: Double? = null
    private var nmeaValid = false

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(loc: Location) {
            val mock = if (Build.VERSION.SDK_INT >= 31) loc.isMock else @Suppress("DEPRECATION") loc.isFromMockProvider
            if (mock) return // власна трансляція Mock — ігноруємо, використовуємо NMEA
            lastRealLocationTs = System.currentTimeMillis()
            onFix(
                GnssFix(
                    ts = System.currentTimeMillis(),
                    position = LatLon(loc.latitude, loc.longitude),
                    accuracyM = if (loc.hasAccuracy()) loc.accuracy.toDouble() else 15.0,
                    speedMps = if (loc.hasSpeed()) loc.speed.toDouble() else null,
                    bearingDeg = if (loc.hasBearing() && loc.speed > 1.5f) loc.bearing.toDouble() else null,
                    altitudeM = if (loc.hasAltitude()) loc.altitude else null,
                    fromNmea = false
                )
            )
        }

        @Deprecated("Deprecated in API")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {
            log.w(LogCat.GNSS, "GPS вимкнено в системі")
        }
    }

    private val nmeaListener = OnNmeaMessageListener { msg, _ -> parseNmea(msg) }

    private val statusCallback = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
            var used = 0
            val cn0s = ArrayList<Double>()
            var dual = false
            val cons = HashSet<String>()
            for (i in 0 until status.satelliteCount) {
                if (status.usedInFix(i)) {
                    used++
                    cn0s.add(status.getCn0DbHz(i).toDouble())
                    cons.add(constellationName(status.getConstellationType(i)))
                }
                if (status.hasCarrierFrequencyHz(i)) {
                    val f = status.getCarrierFrequencyHz(i) / 1e6
                    if (f in 1160.0..1195.0) dual = true // L5 / E5a / B2a
                }
            }
            val mean = if (cn0s.isEmpty()) 0.0 else cn0s.average()
            val std = if (cn0s.size < 2) 0.0 else sqrt(cn0s.sumOf { (it - mean) * (it - mean) } / (cn0s.size - 1))
            _quality.value = _quality.value.copy(
                satsVisible = status.satelliteCount, satsUsed = used, meanCn0 = mean,
                cn0StdDev = std, dualFrequency = dual || _quality.value.dualFrequency, constellations = cons
            )
        }

        override fun onStopped() {
            _quality.value = GnssQuality()
        }
    }

    private val measurementsCallback = object : GnssMeasurementsEvent.Callback() {
        @Suppress("DEPRECATION")
        override fun onGnssMeasurementsReceived(event: GnssMeasurementsEvent) {
            val agc = event.measurements.filter { it.hasAutomaticGainControlLevelDb() }
                .map { it.automaticGainControlLevelDb }
            if (agc.isNotEmpty()) {
                val v = agc.average()
                _quality.value = _quality.value.copy(agcDb = v)
                val base = agcBaseline
                agcBaseline = if (base == null) v else base + 0.01 * (v - base)
            }
            val dual = event.measurements.any { it.hasCarrierFrequencyHz() && it.carrierFrequencyHz / 1e6 in 1160.0..1195.0 }
            if (dual && !_quality.value.dualFrequency) {
                _quality.value = _quality.value.copy(dualFrequency = true)
                log.i(LogCat.GNSS, "Двочастотний прийом L1+L5 активний")
            }
        }
    }

    @SuppressLint("MissingPermission")
    override fun start() {
        if (started) return
        try {
            val hasGps = runCatching { lm.allProviders.contains(LocationManager.GPS_PROVIDER) }.getOrDefault(false)
            if (!hasGps) {
                // Планшети без GPS: працюємо від мережевого провайдера, якщо він є
                val hasNet = runCatching { lm.allProviders.contains(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false)
                if (hasNet) {
                    lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 1000L, 0f, locationListener, Looper.getMainLooper())
                    started = true
                    log.w(LogCat.GNSS, "GPS-приймача немає: використовую мережеве місцезнаходження (низька точність)")
                } else {
                    log.w(LogCat.GNSS, "На пристрої немає жодного провайдера місцезнаходження")
                }
                return
            }
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 200L, 0f, locationListener, Looper.getMainLooper())
            started = true
            runCatching { lm.addNmeaListener(nmeaListener, handler) }
                .onFailure { log.w(LogCat.GNSS, "NMEA недоступний: ${it.message}") }
            runCatching { lm.registerGnssStatusCallback(statusCallback, handler) }
                .onFailure { log.w(LogCat.GNSS, "Статус супутників недоступний: ${it.message}") }
            runCatching { lm.registerGnssMeasurementsCallback(measurementsCallback, handler) }
            log.i(LogCat.GNSS, "GNSS запущено (Location + NMEA + статус + вимірювання)")
        } catch (e: SecurityException) {
            log.w(LogCat.GNSS, "Немає дозволу на геолокацію")
        } catch (e: IllegalArgumentException) {
            log.w(LogCat.GNSS, "GPS-провайдер відсутній: ${e.message}")
        } catch (e: Throwable) {
            log.w(LogCat.GNSS, "GNSS не запущено: ${e.message}")
        }
    }

    override fun stop() {
        if (!started) return
        runCatching { lm.removeUpdates(locationListener) }
        runCatching { lm.removeNmeaListener(nmeaListener) }
        runCatching { lm.unregisterGnssStatusCallback(statusCallback) }
        runCatching { lm.unregisterGnssMeasurementsCallback(measurementsCallback) }
        started = false
    }

    // ---------------- NMEA ----------------

    private fun parseNmea(msg: String) {
        val s = msg.trim()
        val star = s.indexOf('*')
        val body = if (star > 0) s.substring(0, star) else s
        val f = body.split(',')
        if (f.isEmpty() || f[0].length < 6) return
        when (f[0].substring(3)) {
            "GGA" -> if (f.size > 9) {
                val q = f[6].toIntOrNull() ?: 0
                nmeaValid = q > 0
                if (q > 0) {
                    nmeaLat = parseCoord(f[2], f[3])
                    nmeaLon = parseCoord(f[4], f[5])
                    nmeaHdop = f[8].toDoubleOrNull() ?: 2.0
                    nmeaAlt = f[9].toDoubleOrNull()
                }
            }
            "RMC" -> if (f.size > 8) {
                if (f[2] == "A") {
                    nmeaLat = parseCoord(f[3], f[4]) ?: nmeaLat
                    nmeaLon = parseCoord(f[5], f[6]) ?: nmeaLon
                    nmeaSpeed = f[7].toDoubleOrNull()?.let { it * 0.514444 }
                    nmeaCourse = f[8].toDoubleOrNull()
                    nmeaValid = true
                    emitNmeaFix()
                } else {
                    nmeaValid = false
                }
            }
        }
    }

    private fun emitNmeaFix() {
        if (System.currentTimeMillis() - lastRealLocationTs < 2000) return
        val lat = nmeaLat ?: return
        val lon = nmeaLon ?: return
        if (!nmeaValid) return
        onFix(
            GnssFix(
                ts = System.currentTimeMillis(),
                position = LatLon(lat, lon),
                accuracyM = (nmeaHdop * 4.0).coerceIn(3.0, 100.0),
                speedMps = nmeaSpeed,
                bearingDeg = if ((nmeaSpeed ?: 0.0) > 1.5) nmeaCourse else null,
                altitudeM = nmeaAlt,
                fromNmea = true
            )
        )
    }

    private fun parseCoord(v: String, hemi: String): Double? {
        if (v.length < 4) return null
        val dot = v.indexOf('.')
        val degLen = if (dot > 0) dot - 2 else return null
        val deg = v.substring(0, degLen).toDoubleOrNull() ?: return null
        val min = v.substring(degLen).toDoubleOrNull() ?: return null
        val r = deg + min / 60.0
        return if (hemi == "S" || hemi == "W") -r else r
    }

    // ---------------- Фільтр РЕБ ----------------

    private fun onFix(fix: GnssFix) {
        _fixes.value = fix
        val now = fix.ts
        val q = _quality.value
        val ref = reference()
        val reasons = ArrayList<String>()
        var score = 0

        // Рівень 1: кінематика
        lastAccepted?.let { last ->
            val dt = (fix.ts - last.ts) / 1000.0
            if (dt in 0.05..10.0) {
                val d = Geo.distance(last.position, fix.position)
                val implied = d / dt
                val refSpeed = ref?.speedMps ?: last.speedMps ?: 30.0
                val limit = max(70.0, refSpeed * 1.8 + 25.0)
                if (implied > limit && d > 60) {
                    score += 3
                    reasons.add("стрибок ${d.toInt()} м за ${"%.1f".format(dt)} с")
                }
            }
        }
        if (ref?.position != null && ref.positionAccuracyM < 400) {
            val d = Geo.distance(ref.position, fix.position)
            val tol = max(150.0, 4 * ref.positionAccuracyM + 3 * fix.accuracyM)
            if (d > tol) {
                score += 2
                reasons.add("відхилення від автономної позиції ${d.toInt()} м")
            }
        }
        val refSpeed = ref?.speedMps
        val fixSpeed = fix.speedMps
        if (refSpeed != null && fixSpeed != null && ref.speedSource != null) {
            if (abs(refSpeed - fixSpeed) > 5.5) speedMismatchStreak++ else speedMismatchStreak = 0
            if (speedMismatchStreak >= 3) {
                score += 2
                reasons.add("швидкість GNSS ${(fixSpeed * 3.6).toInt()} ≠ ${ref.speedSource} ${(refSpeed * 3.6).toInt()} км/год")
            }
        }

        // Рівень 2: геофенс по вишках / регіонах
        if (!regions.isInsideAnyRegion(fix.position, 1.0)) {
            score += 3
            reasons.add("позиція поза встановленими регіонами")
        }
        val mcc = ref?.servingMcc
        if (mcc != null) {
            val box = MCC_BOXES[mcc]
            if (box != null && !(fix.position.lat in box[0]..box[1] && fix.position.lon in box[2]..box[3])) {
                score += 4
                reasons.add("країна за GNSS ≠ мережа MCC $mcc")
            }
        }
        if (ref?.radioEstimate != null) {
            val d = Geo.distance(ref.radioEstimate, fix.position)
            if (d > max(20_000.0, 3 * (ref.radioAccuracyM ?: 5000.0))) {
                score += 3
                reasons.add("далеко від вишок (${(d / 1000).toInt()} км)")
            }
        }

        // Рівень 3: C/N0 та AGC
        var jammed = false
        if (q.satsUsed >= 6 && q.cn0StdDev in 0.01..1.5 && q.meanCn0 > 38) {
            score += 2
            reasons.add("однорідний C/N0 σ=${"%.1f".format(q.cn0StdDev)} (ознака симулятора)")
        }
        val agc = q.agcDb
        val base = agcBaseline
        if (agc != null && base != null && base - agc > 6.0) {
            jammed = true
            reasons.add("падіння AGC ${"%.1f".format(base - agc)} дБ (глушіння)")
        }
        if (q.satsVisible > 0 && q.satsUsed < 4 && q.meanCn0 in 0.01..20.0) jammed = true

        // Рівень 4: візуальна верифікація
        val vm = ref?.visionMoving
        if (vm == true && (fixSpeed ?: 1.0) < 0.3 && refSpeed == null) {
            score += 1; reasons.add("камера бачить рух, GNSS — стоїть")
        }
        if (vm == false && (fixSpeed ?: 0.0) > 8.0 && refSpeed == null) {
            score += 1; reasons.add("камера бачить стоянку, GNSS — рух")
        }

        // Рівень 5: карантин
        val spoofed = score >= 3
        if (spoofed) {
            quarantineUntil = now + QUARANTINE_MS
            goodStreak = 0
        } else if (score == 0) {
            goodStreak++
        }
        val inQuarantine = now < quarantineUntil || (quarantineUntil > 0 && goodStreak < 10 && now - quarantineUntil < 30_000)
        val verdict = when {
            spoofed -> GnssVerdict.SPOOFED
            inQuarantine -> GnssVerdict.QUARANTINE
            jammed -> GnssVerdict.JAMMED
            else -> GnssVerdict.CLEAN
        }
        val trusted = verdict == GnssVerdict.CLEAN && fix.accuracyM < 60
        if (verdict == GnssVerdict.CLEAN) quarantineUntil = 0
        if (trusted) lastAccepted = fix
        if (lastAccepted == null && !spoofed) lastAccepted = fix

        _assessment.value = GnssAssessment(
            verdict = verdict, trusted = trusted, fix = fix, score = score, reasons = reasons,
            quarantineLeftSec = if (inQuarantine) (((quarantineUntil - now).coerceAtLeast(0)) / 1000).toInt() else 0
        )
        if (verdict != lastVerdict) {
            val text = when (verdict) {
                GnssVerdict.SPOOFED -> "СПУФІНГ ВІДСІЧЕНО: ${reasons.joinToString("; ")}"
                GnssVerdict.QUARANTINE -> "Карантин виходу з РЕБ (${QUARANTINE_MS / 1000} с)"
                GnssVerdict.JAMMED -> "Глушіння GNSS: ${reasons.joinToString("; ")}"
                GnssVerdict.CLEAN -> "Супутниковий сигнал чистий (${q.satsUsed}/${q.satsVisible}, C/N0 ${"%.0f".format(q.meanCn0)})"
                GnssVerdict.NO_SIGNAL -> "Немає сигналу GNSS"
            }
            if (verdict == GnssVerdict.CLEAN) log.i(LogCat.GNSS, text) else log.w(LogCat.REB, text)
            lastVerdict = verdict
        }
    }

    /** Викликається ядром, коли фіксів немає довго. */
    fun markNoSignal() {
        if (System.currentTimeMillis() - (_fixes.value?.ts ?: 0L) > 5000 && _assessment.value.verdict != GnssVerdict.NO_SIGNAL) {
            val wasSpoof = _assessment.value.verdict == GnssVerdict.SPOOFED || _assessment.value.verdict == GnssVerdict.QUARANTINE
            _assessment.value = GnssAssessment(
                verdict = if (wasSpoof) GnssVerdict.QUARANTINE else GnssVerdict.NO_SIGNAL,
                trusted = false
            )
            if (!wasSpoof) {
                log.w(LogCat.GNSS, "Сигнал GNSS втрачено")
                lastVerdict = GnssVerdict.NO_SIGNAL
            }
        }
    }

    private fun constellationName(t: Int) = when (t) {
        GnssStatus.CONSTELLATION_GPS -> "GPS"
        GnssStatus.CONSTELLATION_GLONASS -> "ГЛОНАСС"
        GnssStatus.CONSTELLATION_GALILEO -> "Galileo"
        GnssStatus.CONSTELLATION_BEIDOU -> "BeiDou"
        GnssStatus.CONSTELLATION_QZSS -> "QZSS"
        GnssStatus.CONSTELLATION_SBAS -> "SBAS"
        else -> "інше"
    }

    companion object {
        const val QUARANTINE_MS = 12_000L

        /** Межі країн за MCC: minLat, maxLat, minLon, maxLon (з запасом). */
        val MCC_BOXES: Map<Int, DoubleArray> = mapOf(
            255 to doubleArrayOf(43.8, 52.6, 21.9, 40.5),  // Україна
            260 to doubleArrayOf(48.8, 55.0, 13.9, 24.4),  // Польща
            226 to doubleArrayOf(43.4, 48.4, 20.0, 30.0),  // Румунія
            259 to doubleArrayOf(45.3, 48.6, 26.5, 30.3),  // Молдова
            231 to doubleArrayOf(47.6, 49.7, 16.7, 22.7),  // Словаччина
            216 to doubleArrayOf(45.6, 48.7, 16.0, 23.0),  // Угорщина
            257 to doubleArrayOf(51.2, 56.3, 23.0, 32.9),  // Білорусь
            284 to doubleArrayOf(41.1, 44.3, 22.2, 28.7),  // Болгарія
            262 to doubleArrayOf(47.2, 55.1, 5.8, 15.1),   // Німеччина
            230 to doubleArrayOf(48.5, 51.1, 12.0, 18.9)   // Чехія
        )
    }
}
