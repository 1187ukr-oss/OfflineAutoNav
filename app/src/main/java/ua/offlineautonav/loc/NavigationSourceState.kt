package ua.offlineautonav.loc

import ua.offlineautonav.core.Geo
import ua.offlineautonav.core.LatLon

/** Бейджі активних джерел орієнтування у верхній статус-панелі. */
data class NavigationSourceState(
    val manual: Boolean = false,
    val gpsActive: Boolean = false,
    /** Підпис GNSS-бейджа: "CAN", "ГІРОСКОП" або null (тільки GPS). */
    val gpsCompanion: String? = null,
    val inertial: Boolean = false,
    val camera: Boolean = false,
    val ground: Boolean = false,
    val towers: Boolean = false,
    val rebBlocked: Boolean = false,
    val jamming: Boolean = false
)

/**
 * «Хлібні крихти»: запис пройденого сліду по ґрунтовці (точка кожні 5 м)
 * та інверсія для маршруту «Назад по сліду».
 */
class BreadcrumbRecorder {
    private val points = ArrayList<LatLon>()
    var recording = false
        private set
    var startedAt = 0L
        private set
    /** Останній завершений слід (навіть якщо не збережено в БД). */
    var lastTrail: List<LatLon> = emptyList()
        private set

    @Synchronized
    fun start() {
        points.clear()
        recording = true
        startedAt = System.currentTimeMillis()
    }

    @Synchronized
    fun add(p: LatLon) {
        if (!recording) return
        val last = points.lastOrNull()
        if (last == null || Geo.distance(last, p) >= 5.0) points.add(p)
    }

    @Synchronized
    fun finish(): List<LatLon> {
        recording = false
        val res = points.toList()
        if (res.size >= 2) lastTrail = res
        points.clear()
        return res
    }

    @Synchronized
    fun snapshot(): List<LatLon> = points.toList()

    /** Зворотний маршрут: поточний (або останній) слід у зворотному порядку. */
    @Synchronized
    fun reversedTrail(): List<LatLon> {
        val src = if (recording && points.size >= 2) points.toList() else lastTrail
        return src.reversed()
    }
}
