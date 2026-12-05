package ua.offlineautonav.nav

import ua.offlineautonav.core.Geo
import ua.offlineautonav.core.LatLon
import ua.offlineautonav.core.LocalFrame
import kotlin.math.abs

enum class ManeuverType { STRAIGHT, SLIGHT_LEFT, LEFT, SHARP_LEFT, SLIGHT_RIGHT, RIGHT, SHARP_RIGHT, UTURN, ARRIVE }
enum class RouteMode { ADDRESS, BACK_BY_TRACK }

data class Maneuver(val index: Int, val cumDist: Double, val type: ManeuverType, val street: String?, val pos: LatLon)

data class GuidanceState(
    val mode: RouteMode,
    val next: Maneuver?,
    val distanceToNextM: Double,
    val remainingM: Double,
    val etaSec: Double,
    val offRoute: Boolean,
    val arrived: Boolean
)

/**
 * Ведення по маршруту: маневри (кути повороту), відстань до маневру, сходження з маршруту,
 * ділянка шляху попереду для 3D AR-проєкції.
 */
class RouteGuidance {
    var mode: RouteMode = RouteMode.ADDRESS
        private set
    var points: List<RoutePoint> = emptyList()
        private set
    private var cum = DoubleArray(0)
    var maneuvers: List<Maneuver> = emptyList()
        private set
    var destination: LatLon? = null
        private set
    private var lastIndex = 0
    private var along = 0.0
    private var offSince = 0L
    private val announced = HashSet<String>()

    val active: Boolean get() = points.size >= 2

    fun setRoute(pts: List<RoutePoint>, m: RouteMode, dest: LatLon?) {
        points = pts
        mode = m
        destination = dest
        cum = DoubleArray(pts.size)
        for (i in 1 until pts.size) cum[i] = cum[i - 1] + Geo.distance(pts[i - 1].pos, pts[i].pos)
        maneuvers = computeManeuvers()
        lastIndex = 0
        along = 0.0
        offSince = 0
        announced.clear()
    }

    fun clear() {
        points = emptyList(); maneuvers = emptyList(); destination = null; cum = DoubleArray(0); announced.clear()
    }

    private fun computeManeuvers(): List<Maneuver> {
        val out = ArrayList<Maneuver>()
        if (points.size < 3) {
            if (points.isNotEmpty()) out.add(Maneuver(points.size - 1, cum.last(), ManeuverType.ARRIVE, null, points.last().pos))
            return out
        }
        var lastCum = -1000.0
        for (i in 1 until points.size - 1) {
            val inB = bearingBack(i, 15.0) ?: continue
            val outB = bearingAhead(i, 15.0) ?: continue
            val turn = Geo.angleDiff(outB, inB) // + праворуч
            val a = abs(turn)
            if (a < 28) continue
            if (cum[i] - lastCum < 25 && out.isNotEmpty()) continue
            val type = when {
                a > 150 -> ManeuverType.UTURN
                turn > 0 && a < 50 -> ManeuverType.SLIGHT_RIGHT
                turn > 0 && a < 120 -> ManeuverType.RIGHT
                turn > 0 -> ManeuverType.SHARP_RIGHT
                a < 50 -> ManeuverType.SLIGHT_LEFT
                a < 120 -> ManeuverType.LEFT
                else -> ManeuverType.SHARP_LEFT
            }
            out.add(Maneuver(i, cum[i], type, points[i].street, points[i].pos))
            lastCum = cum[i]
        }
        out.add(Maneuver(points.size - 1, cum.last(), ManeuverType.ARRIVE, null, points.last().pos))
        return out
    }

    private fun bearingBack(i: Int, dist: Double): Double? {
        var j = i - 1
        while (j > 0 && cum[i] - cum[j] < dist) j--
        if (Geo.distance(points[j].pos, points[i].pos) < 2) return null
        return Geo.bearing(points[j].pos, points[i].pos)
    }

    private fun bearingAhead(i: Int, dist: Double): Double? {
        var j = i + 1
        while (j < points.size - 1 && cum[j] - cum[i] < dist) j++
        if (Geo.distance(points[i].pos, points[j].pos) < 2) return null
        return Geo.bearing(points[i].pos, points[j].pos)
    }

    /** Оновлення по поточній позиції. Повертає стан ведення. */
    fun update(pos: LatLon, speedMps: Double): GuidanceState? {
        if (!active) return null
        val frame = LocalFrame(pos)
        val p = frame.toLocal(pos)
        var bestD = Double.MAX_VALUE
        var bestI = lastIndex
        var bestT = 0.0
        val from = (lastIndex - 5).coerceAtLeast(0)
        val to = (lastIndex + 60).coerceAtMost(points.size - 1)
        fun scan(a: Int, b: Int) {
            for (i in a until b) {
                val (d, t) = Geo.pointSegment(p, frame.toLocal(points[i].pos), frame.toLocal(points[i + 1].pos))
                if (d < bestD) { bestD = d; bestI = i; bestT = t }
            }
        }
        scan(from, to)
        if (bestD > 60) scan(0, points.size - 1)
        lastIndex = bestI
        along = cum[bestI] + (cum[bestI + 1] - cum[bestI]) * bestT
        val now = System.currentTimeMillis()
        val off = bestD > 45
        if (off) {
            if (offSince == 0L) offSince = now
        } else offSince = 0
        val offRoute = off && now - offSince > 5000
        val next = maneuvers.firstOrNull { it.cumDist > along + 3 }
        val remaining = (cum.last() - along).coerceAtLeast(0.0)
        val arrived = remaining < 25
        val v = if (speedMps > 2) speedMps else 12.0
        return GuidanceState(mode, next, next?.let { it.cumDist - along } ?: remaining, remaining, remaining / v, offRoute, arrived)
    }

    /** Чи треба озвучити маневр на порозі [threshold] м (повертає true один раз). */
    fun shouldAnnounce(m: Maneuver, threshold: Int): Boolean = announced.add("${m.index}:$threshold")

    /** Ділянка маршруту попереду від поточної проєкції (для AR-коридору). */
    fun aheadPolyline(maxDist: Double = 160.0): List<LatLon> {
        if (!active) return emptyList()
        val out = ArrayList<LatLon>()
        val i0 = lastIndex
        val p0 = points[i0].pos
        val p1 = points[(i0 + 1).coerceAtMost(points.size - 1)].pos
        val segLen = cum[(i0 + 1).coerceAtMost(points.size - 1)] - cum[i0]
        val t = if (segLen > 0) ((along - cum[i0]) / segLen).coerceIn(0.0, 1.0) else 0.0
        out.add(LatLon(p0.lat + (p1.lat - p0.lat) * t, p0.lon + (p1.lon - p0.lon) * t))
        var i = i0 + 1
        while (i < points.size && cum[i] - along < maxDist) {
            out.add(points[i].pos); i++
        }
        return out
    }
}
