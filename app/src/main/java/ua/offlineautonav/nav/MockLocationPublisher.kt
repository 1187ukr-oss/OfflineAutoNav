package ua.offlineautonav.nav

import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import ua.offlineautonav.core.BlackBoxLogger
import ua.offlineautonav.core.LogCat

enum class MockState { OFF, ACTIVE, NOT_ALLOWED, ERROR }

/**
 * Трансляція очищених координат у систему через Android Mock Location API
 * (Waze, Google Maps, OsmAnd). Додаток має бути вибраний у «Для розробників →
 * Додаток для фіктивних місцезнаходжень». Власні реальні дані GNSS після цього
 * читаються з NMEA (не підміняються тестовим провайдером).
 */
class MockLocationPublisher(private val context: Context, private val log: BlackBoxLogger) {
    private val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    private val _state = MutableStateFlow(MockState.OFF)
    val state: StateFlow<MockState> = _state
    private val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
    private var added = HashSet<String>()

    fun start(): MockState {
        val lm = lm
        if (lm == null) {
            _state.value = MockState.ERROR
            log.w(LogCat.MOCK, "Служба геолокації недоступна: Mock GPS не запущено")
            return _state.value
        }
        try {
            for (p in providers) {
                runCatching { lm.removeTestProvider(p) }
                @Suppress("DEPRECATION")
                lm.addTestProvider(
                    p, false, false, false, false, true, true, true,
                    android.location.Criteria.POWER_LOW, android.location.Criteria.ACCURACY_FINE
                )
                lm.setTestProviderEnabled(p, true)
                added.add(p)
            }
            _state.value = MockState.ACTIVE
            log.i(LogCat.MOCK, "Mock GPS запущено (GPS + мережа)")
        } catch (e: SecurityException) {
            stop()
            _state.value = MockState.NOT_ALLOWED
            log.w(LogCat.MOCK, "Mock GPS не дозволено: оберіть додаток у налаштуваннях розробника")
        } catch (t: Throwable) {
            stop()
            _state.value = MockState.ERROR
            log.e(LogCat.MOCK, "Mock GPS помилка", t)
        }
        return _state.value
    }

    fun publish(lat: Double, lon: Double, accuracyM: Float, speedMps: Float, bearingDeg: Float, altitude: Double?) {
        if (_state.value != MockState.ACTIVE) return
        for (p in added) {
            try {
                val loc = Location(p).apply {
                    latitude = lat
                    longitude = lon
                    accuracy = accuracyM
                    speed = speedMps.coerceAtLeast(0f)
                    bearing = bearingDeg
                    altitude?.let { this.altitude = it }
                    time = System.currentTimeMillis()
                    elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
                    if (android.os.Build.VERSION.SDK_INT >= 26) {
                        bearingAccuracyDegrees = 10f
                        speedAccuracyMetersPerSecond = 1f
                        verticalAccuracyMeters = 10f
                    }
                }
                lm?.setTestProviderLocation(p, loc)
            } catch (e: SecurityException) {
                _state.value = MockState.NOT_ALLOWED
                return
            } catch (t: Throwable) {
                log.throttled("mock_pub", 60_000, "E", LogCat.MOCK, "Mock: ${t.message}")
            }
        }
    }

    fun stop() {
        for (p in added) {
            runCatching { lm?.setTestProviderEnabled(p, false) }
            runCatching { lm?.removeTestProvider(p) }
        }
        added.clear()
        if (_state.value == MockState.ACTIVE) log.i(LogCat.MOCK, "Mock GPS зупинено")
        _state.value = MockState.OFF
    }
}
