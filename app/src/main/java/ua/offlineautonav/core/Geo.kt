package ua.offlineautonav.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/** Географічна точка у градусах WGS-84. */
data class LatLon(val lat: Double, val lon: Double)

/** Точка в локальній плоскій системі координат (метри; x — схід, y — північ). */
data class Vec2(val x: Double, val y: Double) {
    operator fun plus(o: Vec2) = Vec2(x + o.x, y + o.y)
    operator fun minus(o: Vec2) = Vec2(x - o.x, y - o.y)
    operator fun times(k: Double) = Vec2(x * k, y * k)
    fun length() = hypot(x, y)
    fun dot(o: Vec2) = x * o.x + y * o.y
}

object Geo {
    const val EARTH_R = 6_371_008.8

    fun toRad(d: Double) = d * PI / 180.0
    fun toDeg(r: Double) = r * 180.0 / PI

    /** Відстань великого кола (метри). */
    fun distance(a: LatLon, b: LatLon): Double = distance(a.lat, a.lon, b.lat, b.lon)

    fun distance(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = toRad(lat2 - lat1)
        val dLon = toRad(lon2 - lon1)
        val h = sin(dLat / 2).let { it * it } +
            cos(toRad(lat1)) * cos(toRad(lat2)) * sin(dLon / 2).let { it * it }
        return 2 * EARTH_R * asin(sqrt(h.coerceIn(0.0, 1.0)))
    }

    /** Початковий азимут з a на b (градуси 0..360, за годинниковою від півночі). */
    fun bearing(a: LatLon, b: LatLon): Double {
        val p1 = toRad(a.lat)
        val p2 = toRad(b.lat)
        val dl = toRad(b.lon - a.lon)
        val y = sin(dl) * cos(p2)
        val x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl)
        return normalizeDeg(toDeg(atan2(y, x)))
    }

    /** Точка на відстані [dist] метрів за азимутом [bearingDeg]. */
    fun destination(from: LatLon, bearingDeg: Double, dist: Double): LatLon {
        val d = dist / EARTH_R
        val br = toRad(bearingDeg)
        val p1 = toRad(from.lat)
        val l1 = toRad(from.lon)
        val p2 = asin(sin(p1) * cos(d) + cos(p1) * sin(d) * cos(br))
        val l2 = l1 + atan2(sin(br) * sin(d) * cos(p1), cos(d) - sin(p1) * sin(p2))
        return LatLon(toDeg(p2), normalizeLon(toDeg(l2)))
    }

    fun normalizeDeg(d: Double): Double {
        var r = d % 360.0
        if (r < 0) r += 360.0
        return r
    }

    fun normalizeLon(d: Double): Double {
        var r = (d + 180.0) % 360.0
        if (r < 0) r += 360.0
        return r - 180.0
    }

    /** Найменша різниця кутів (-180..180]. */
    fun angleDiff(a: Double, b: Double): Double {
        var d = (a - b) % 360.0
        if (d > 180) d -= 360.0
        if (d <= -180) d += 360.0
        return d
    }

    /** Приблизний bbox навколо точки: [minLat, maxLat, minLon, maxLon]. */
    fun bbox(center: LatLon, radiusM: Double): DoubleArray {
        val dLat = toDeg(radiusM / EARTH_R)
        val dLon = toDeg(radiusM / (EARTH_R * cos(toRad(center.lat)).coerceAtLeast(0.01)))
        return doubleArrayOf(center.lat - dLat, center.lat + dLat, center.lon - dLon, center.lon + dLon)
    }

    /** Відстань від точки p до відрізка ab у локальних координатах + параметр t проєкції. */
    fun pointSegment(p: Vec2, a: Vec2, b: Vec2): Pair<Double, Double> {
        val ab = b - a
        val len2 = ab.dot(ab)
        if (len2 < 1e-9) return Pair((p - a).length(), 0.0)
        val t = ((p - a).dot(ab) / len2).coerceIn(0.0, 1.0)
        val proj = a + ab * t
        return Pair((p - proj).length(), t)
    }

    /** Кодування полілінії у компактний текст "lat,lon;lat,lon". */
    fun encodePolyline(points: List<LatLon>): String =
        points.joinToString(";") { "%.6f,%.6f".format(java.util.Locale.US, it.lat, it.lon) }

    fun decodePolyline(text: String?): List<LatLon> {
        if (text.isNullOrBlank()) return emptyList()
        val out = ArrayList<LatLon>()
        for (part in text.split(';')) {
            val c = part.indexOf(',')
            if (c <= 0) continue
            val lat = part.substring(0, c).toDoubleOrNull() ?: continue
            val lon = part.substring(c + 1).toDoubleOrNull() ?: continue
            out.add(LatLon(lat, lon))
        }
        return out
    }

    fun polylineLength(points: List<LatLon>): Double {
        var s = 0.0
        for (i in 1 until points.size) s += distance(points[i - 1], points[i])
        return s
    }

    fun circularMeanDeg(values: DoubleArray, weights: DoubleArray): Double {
        var sx = 0.0
        var sy = 0.0
        for (i in values.indices) {
            sx += cos(toRad(values[i])) * weights[i]
            sy += sin(toRad(values[i])) * weights[i]
        }
        if (abs(sx) < 1e-12 && abs(sy) < 1e-12) return 0.0
        return normalizeDeg(toDeg(atan2(sy, sx)))
    }
}

/** Локальна система координат ENU навколо початку [origin] (точність ~1 м у радіусі 50 км). */
class LocalFrame(val origin: LatLon) {
    private val cosLat = cos(Geo.toRad(origin.lat))

    fun toLocal(p: LatLon): Vec2 = Vec2(
        Geo.toRad(p.lon - origin.lon) * Geo.EARTH_R * cosLat,
        Geo.toRad(p.lat - origin.lat) * Geo.EARTH_R
    )

    fun toLocal(lat: Double, lon: Double): Vec2 = Vec2(
        Geo.toRad(lon - origin.lon) * Geo.EARTH_R * cosLat,
        Geo.toRad(lat - origin.lat) * Geo.EARTH_R
    )

    fun toGeo(v: Vec2): LatLon = LatLon(
        origin.lat + Geo.toDeg(v.y / Geo.EARTH_R),
        origin.lon + Geo.toDeg(v.x / (Geo.EARTH_R * cosLat))
    )
}
