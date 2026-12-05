package ua.offlineautonav.loc

import ua.offlineautonav.core.Geo
import ua.offlineautonav.core.LatLon
import ua.offlineautonav.core.LocalFrame
import ua.offlineautonav.core.Vec2
import ua.offlineautonav.data.RegionRepository
import ua.offlineautonav.data.RoadEdge
import kotlin.math.atan2
import kotlin.math.exp

/** Відрізок дороги у локальних координатах. */
class RoadSegment(val a: Vec2, val b: Vec2, val bearingDeg: Double, val edge: RoadEdge)

data class RoadMatch(val edge: RoadEdge, val distanceM: Double, val segmentBearing: Double, val forward: Boolean)

/**
 * Адаптивний map matching: на асфальті — «примагнічування» частинок до дорожнього графа з урахуванням
 * напрямку та одностороннього руху; барометр підсилює мости / естакади.
 */
class MapMatcher(private val regions: RegionRepository) {
    private var frame: LocalFrame? = null
    private var cacheCenter: LatLon? = null
    private var cacheTs = 0L
    @Volatile var segments: List<RoadSegment> = emptyList()
        private set

    /** Оновлює кеш доріг довкола [center] (раз на 2 с або після зсуву на 60 м). */
    fun refresh(center: LatLon, localFrame: LocalFrame) {
        val now = System.currentTimeMillis()
        val cc = cacheCenter
        val frameChanged = frame !== localFrame
        if (!frameChanged && cc != null && now - cacheTs < 2000 && Geo.distance(cc, center) < 60) return
        frame = localFrame
        cacheCenter = center
        cacheTs = now
        val edges = regions.edgesNear(center, 180.0)
        val segs = ArrayList<RoadSegment>(edges.size * 4)
        for (e in edges) {
            for (i in 1 until e.geom.size) {
                val a = localFrame.toLocal(e.geom[i - 1])
                val b = localFrame.toLocal(e.geom[i])
                val br = Geo.normalizeDeg(Math.toDegrees(atan2(b.x - a.x, b.y - a.y)))
                segs.add(RoadSegment(a, b, br, e))
            }
        }
        segments = segs
    }

    fun hasRoads(): Boolean = segments.isNotEmpty()

    /** Найближча дорога з урахуванням курсу. */
    fun nearest(p: Vec2, headingDeg: Double?): RoadMatch? {
        var best: RoadMatch? = null
        var bestCost = Double.MAX_VALUE
        for (s in segments) {
            val (d, _) = Geo.pointSegment(p, s.a, s.b)
            if (d > 80) continue
            var forward = true
            var hd = 0.0
            if (headingDeg != null) {
                val dF = kotlin.math.abs(Geo.angleDiff(headingDeg, s.bearingDeg))
                val dB = kotlin.math.abs(Geo.angleDiff(headingDeg, s.bearingDeg + 180))
                forward = dF <= dB
                hd = minOf(dF, if (s.edge.oneway == 0) dB else 180.0)
            }
            val cost = d + hd * 0.4
            if (cost < bestCost) {
                bestCost = cost
                best = RoadMatch(s.edge, d, if (forward) s.bearingDeg else Geo.normalizeDeg(s.bearingDeg + 180), forward)
            }
        }
        return best
    }

    /**
     * Правдоподібність частинки: відстань до найближчого відрізка + узгодженість курсу.
     * [elevated] — барометр показує підйом (міст/естакада) або null, якщо невідомо.
     */
    fun likelihood(px: Double, py: Double, ph: Double, sigmaM: Double, elevated: Boolean?): Double {
        if (segments.isEmpty()) return 1.0
        val p = Vec2(px, py)
        var best = 0.0
        for (s in segments) {
            val (d, _) = Geo.pointSegment(p, s.a, s.b)
            if (d > 4 * sigmaM) continue
            val pos = exp(-(d * d) / (2 * sigmaM * sigmaM))
            val dF = kotlin.math.abs(Geo.angleDiff(ph, s.bearingDeg))
            val diff = when (s.edge.oneway) {
                1 -> dF
                -1 -> kotlin.math.abs(Geo.angleDiff(ph, s.bearingDeg + 180))
                else -> minOf(dF, kotlin.math.abs(Geo.angleDiff(ph, s.bearingDeg + 180)))
            }
            val head = 0.25 + 0.75 * exp(-(diff * diff) / (2 * 35.0 * 35.0))
            val bridge = when {
                elevated == null -> 1.0
                elevated && s.edge.bridge -> 1.6
                elevated && !s.edge.bridge -> 0.7
                !elevated && s.edge.bridge -> 0.6
                else -> 1.0
            }
            val l = pos * head * bridge
            if (l > best) best = l
        }
        return 0.05 + best
    }
}
