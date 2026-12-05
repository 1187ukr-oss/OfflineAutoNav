package ua.offlineautonav.nav

import android.content.Context
import ua.offlineautonav.R
import ua.offlineautonav.core.BlackBoxLogger
import ua.offlineautonav.core.Geo
import ua.offlineautonav.core.LatLon
import ua.offlineautonav.core.LogCat
import ua.offlineautonav.core.SettingsStore
import ua.offlineautonav.data.CameraKind
import ua.offlineautonav.data.CameraPoi
import ua.offlineautonav.data.CorrectionType
import ua.offlineautonav.data.LearnedCorrection
import ua.offlineautonav.data.RegionRepository
import ua.offlineautonav.data.RoadEdge
import ua.offlineautonav.data.UserDatabase
import kotlin.math.abs

enum class LimitSource { CAMERA, LEARNED, MAP, DEFAULT }

data class RadarAlert(val camera: CameraPoi, val distanceM: Double, val limit: Int?)

data class LimitRadarState(
    val limit: Int? = null,
    val limitSource: LimitSource = LimitSource.DEFAULT,
    val radar: RadarAlert? = null,
    val overspeed: Boolean = false,
    val camerasAround: List<CameraPoi> = emptyList()
)

/**
 * Контроль ліміту швидкості (камера знаків → самонавчання → карта → типовий за класом дороги)
 * та попередження про камери фіксації швидкості. Звичайні CCTV ніколи не озвучуються.
 */
class SpeedLimitAndRadarManager(
    private val context: Context,
    private val regions: RegionRepository,
    private val userDb: UserDatabase,
    private val settings: SettingsStore,
    private val voice: VoiceAnnouncer,
    private val log: BlackBoxLogger
) {
    private var cameras: List<CameraPoi> = emptyList()
    private var camerasAt: LatLon? = null
    private var camerasTs = 0L
    private var activeLimit: Int? = null
    private var activeSource = LimitSource.DEFAULT
    private var activeSetAt: LatLon? = null
    private var activeDistance = 0.0
    private var lastPos: LatLon? = null
    private var lastEdgeKey: String? = null
    private var lastSignTs = 0L
    private val announced = HashMap<String, MutableSet<Int>>()
    private var lastOverspeedAnnounce = 0L
    private var lastAnnouncedLimit: Int? = null

    fun update(pos: LatLon, headingDeg: Double, speedKmh: Double, edge: RoadEdge?, signValue: Int?, signTs: Long, offroad: Boolean): LimitRadarState {
        val now = System.currentTimeMillis()
        lastPos?.let { activeDistance += Geo.distance(it, pos) }
        lastPos = pos

        // ---- Кеш камер ----
        val ca = camerasAt
        if (ca == null || now - camerasTs > 3000 && Geo.distance(ca, pos) > 120) {
            cameras = loadCameras(pos)
            camerasAt = pos
            camerasTs = now
        }

        // ---- Ліміт швидкості ----
        if (signValue != null && signTs > lastSignTs && now - signTs < 3000) {
            lastSignTs = signTs
            setLimit(signValue, LimitSource.CAMERA, pos)
            log.i(LogCat.RADAR, "Знак з камери: $signValue км/год")
        }
        val learned = userDb.correctionsNear(pos, 40.0, CorrectionType.SPEED_LIMIT)
            .filter { c -> c.bearing == null || abs(Geo.angleDiff(c.bearing, headingDeg)) < 50 }
            .maxByOrNull { it.created }
        if (learned?.value != null && !(activeSource == LimitSource.LEARNED && activeLimit == learned.value && activeDistance < 300)) {
            if (activeSource != LimitSource.CAMERA || activeDistance > 200) setLimit(learned.value, LimitSource.LEARNED, pos)
        }
        val edgeKey = edge?.key
        if (edgeKey != lastEdgeKey) {
            lastEdgeKey = edgeKey
            if (edge?.maxspeed != null && (activeSource == LimitSource.MAP || activeSource == LimitSource.DEFAULT || activeDistance > 2500)) {
                setLimit(edge.maxspeed, LimitSource.MAP, pos)
            }
        }
        if (activeLimit == null || ((activeSource == LimitSource.CAMERA || activeSource == LimitSource.LEARNED) && activeDistance > 2500)) {
            val m = edge?.maxspeed
            if (m != null) setLimit(m, LimitSource.MAP, pos)
            else setLimit(defaultLimit(edge, offroad), LimitSource.DEFAULT, pos)
        } else if (activeSource == LimitSource.DEFAULT && edge != null) {
            val d = defaultLimit(edge, offroad)
            if (d != activeLimit) setLimit(d, LimitSource.DEFAULT, pos)
        }

        // ---- Радари попереду ----
        var alert: RadarAlert? = null
        for (c in cameras) {
            if (c.kind == CameraKind.CCTV) continue
            val d = Geo.distance(pos.lat, pos.lon, c.lat, c.lon)
            if (d > 1000) continue
            val b = Geo.bearing(pos, LatLon(c.lat, c.lon))
            val ahead = d < 40 || abs(Geo.angleDiff(b, headingDeg)) < 40
            if (!ahead) continue
            val dir = c.direction
            if (dir != null) {
                val dd = abs(Geo.angleDiff(dir, headingDeg))
                if (dd in 70.0..110.0) continue
            }
            if (alert == null || d < alert.distanceM) alert = RadarAlert(c, d, c.maxspeed ?: activeLimit)
        }
        alert?.let { a ->
            val set = announced.getOrPut(a.camera.key) { HashSet() }
            val lim = a.limit ?: activeLimit ?: 0
            for (th in intArrayOf(600, 300, 100)) {
                if (a.distanceM <= th && set.add(th)) {
                    if (th == 100) voice.say("radar_near", context.getString(R.string.tts_radar_near, lim), urgent = true)
                    else voice.say("radar_far", context.getString(R.string.tts_radar_far, th, lim), urgent = true)
                    log.i(LogCat.RADAR, "Радар через ${a.distanceM.toInt()} м, ліміт $lim (${a.camera.source})")
                    break
                }
            }
        }
        // Очищення озвучених, коли камера позаду
        announced.keys.retainAll { key -> cameras.any { it.key == key } }

        // ---- Перевищення ----
        val limit = alert?.limit ?: activeLimit
        val tolerance = if (settings.value.toleranceOn) 15 else 3
        val overspeed = limit != null && speedKmh > limit + tolerance
        if (overspeed && now - lastOverspeedAnnounce > 15_000) {
            lastOverspeedAnnounce = now
            voice.say("overspeed", context.getString(R.string.tts_overspeed, limit ?: 0))
            log.throttled("overspeed", 30_000, "W", LogCat.RADAR, "Перевищення: ${speedKmh.toInt()} при ліміті $limit")
        }
        return LimitRadarState(activeLimit, activeSource, alert, overspeed, cameras)
    }

    private fun setLimit(v: Int, src: LimitSource, pos: LatLon) {
        val changed = v != activeLimit
        activeLimit = v
        activeSource = src
        activeSetAt = pos
        activeDistance = 0.0
        if (changed && src != LimitSource.DEFAULT && v != lastAnnouncedLimit) {
            lastAnnouncedLimit = v
            voice.say("limit_$v", context.getString(R.string.tts_new_limit, v))
        }
    }

    private fun defaultLimit(edge: RoadEdge?, offroad: Boolean): Int {
        if (offroad) return 50
        return when (edge?.highway) {
            "motorway", "motorway_link" -> 130
            "trunk", "trunk_link" -> 110
            "primary", "secondary", "tertiary", "primary_link", "secondary_link", "tertiary_link" -> 90
            "residential", "service", "unclassified" -> 50
            "living_street" -> 20
            "track", "path" -> 50
            else -> 50
        }
    }

    private fun loadCameras(pos: LatLon): List<CameraPoi> {
        val list = ArrayList(regions.camerasNear(pos, 1600.0))
        for (s in userDb.syncedCamerasNear(pos, 1600.0)) {
            val kind = when (s.kind) {
                "speed" -> CameraKind.SPEED; "redlight" -> CameraKind.REDLIGHT; "average" -> CameraKind.AVERAGE
                else -> CameraKind.CCTV
            }
            val key = "osm:${s.osmId}"
            if (list.none { it.key == key }) list.add(CameraPoi(key, s.lat, s.lon, kind, s.maxspeed, s.direction, "OSM-синхр."))
        }
        for (c in userDb.correctionsNear(pos, 1600.0, CorrectionType.NEW_RADAR)) {
            list.add(CameraPoi("learn:${c.id}", c.lat, c.lon, CameraKind.SPEED, c.value, c.bearing, "навчання"))
        }
        val falses = userDb.correctionsNear(pos, 1700.0, CorrectionType.FALSE_RADAR)
        return list.filter { cam -> falses.none { Geo.distance(it.lat, it.lon, cam.lat, cam.lon) < 30 } }
    }

    /** «ХИБНИЙ РАДАР»: позначає найближчий радар попереду (≤ 400 м) як хибний. */
    fun markFalseRadar(pos: LatLon, headingDeg: Double, deviceId: String): CameraPoi? {
        val target = cameras.filter { it.kind != CameraKind.CCTV }
            .map { it to Geo.distance(pos.lat, pos.lon, it.lat, it.lon) }
            .filter { (c, d) -> d < 400 && (d < 60 || abs(Geo.angleDiff(Geo.bearing(pos, LatLon(c.lat, c.lon)), headingDeg)) < 60) }
            .minByOrNull { it.second }?.first ?: return null
        userDb.addCorrection(
            LearnedCorrection(type = CorrectionType.FALSE_RADAR, lat = target.lat, lon = target.lon, bearing = headingDeg, value = null, sourceDevice = deviceId, note = target.key)
        )
        cameras = cameras.filter { it.key != target.key }
        log.i(LogCat.LEARN, "Хибний радар: ${target.key} (${target.source})")
        return target
    }

    /** «ЗМІНИТИ ЛІМІТ»: фіксує фактичний ліміт у поточній точці та напрямку. */
    fun changeLimit(pos: LatLon, headingDeg: Double, value: Int, deviceId: String) {
        userDb.addCorrection(
            LearnedCorrection(type = CorrectionType.SPEED_LIMIT, lat = pos.lat, lon = pos.lon, bearing = headingDeg, value = value, sourceDevice = deviceId)
        )
        setLimit(value, LimitSource.LEARNED, pos)
        log.i(LogCat.LEARN, "Ліміт змінено вручну: $value км/год")
    }

    /** Новий радар (довге натискання на карті або підтвердження детектора). */
    fun addLearnedRadar(pos: LatLon, headingDeg: Double?, limit: Int?, deviceId: String) {
        userDb.addCorrection(LearnedCorrection(type = CorrectionType.NEW_RADAR, lat = pos.lat, lon = pos.lon, bearing = headingDeg, value = limit, sourceDevice = deviceId))
        camerasAt = null
        log.i(LogCat.LEARN, "Додано вивчений радар")
    }
}
