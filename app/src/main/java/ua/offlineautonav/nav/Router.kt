package ua.offlineautonav.nav

import ua.offlineautonav.core.Geo
import ua.offlineautonav.core.LatLon
import ua.offlineautonav.core.LocalFrame
import ua.offlineautonav.data.RegionRepository
import ua.offlineautonav.data.RoadEdge
import java.util.PriorityQueue

/** Точка маршруту з назвою вулиці відрізка, що з неї виходить. */
data class RoutePoint(val pos: LatLon, val street: String?)

data class RouteResult(
    val points: List<RoutePoint>,
    val lengthM: Double,
    val timeSec: Double,
    val expanded: Int
)

/**
 * Офлайн-маршрутизатор A* по дорожньому графу пакетів регіонів.
 * Вузли — OSM id (спільні між регіонами), тому маршрут може перетинати межі областей.
 */
class Router(private val regions: RegionRepository) {
    private val adjCache = object : LinkedHashMap<Long, List<RoadEdge>>(4096, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, List<RoadEdge>>?): Boolean = size > 60_000
    }

    private fun neighbours(node: Long): List<RoadEdge> = synchronized(adjCache) {
        adjCache[node] ?: regions.edgesFrom(node).also { adjCache[node] = it }
    }

    fun clearCache() = synchronized(adjCache) { adjCache.clear() }

    private data class Snap(val edge: RoadEdge, val point: LatLon, val distA: Double, val distB: Double)

    /** Прив'язка точки до найближчого ребра графа. */
    private fun snap(p: LatLon): Snap? {
        for (r in doubleArrayOf(150.0, 500.0, 1500.0)) {
            val edges = regions.edgesNear(p, r)
            if (edges.isEmpty()) continue
            val frame = LocalFrame(p)
            val lp = frame.toLocal(p)
            var best: Snap? = null
            var bestD = Double.MAX_VALUE
            for (e in edges) {
                if (e.geom.size < 2) continue
                var along = 0.0
                for (i in 1 until e.geom.size) {
                    val a = frame.toLocal(e.geom[i - 1])
                    val b = frame.toLocal(e.geom[i])
                    val (d, t) = Geo.pointSegment(lp, a, b)
                    val segLen = (b - a).length()
                    if (d < bestD) {
                        bestD = d
                        val proj = frame.toGeo(a + (b - a) * t)
                        val da = along + segLen * t
                        best = Snap(e, proj, da, (e.length - da).coerceAtLeast(0.0))
                    }
                    along += segLen
                }
            }
            if (best != null) return best
        }
        return null
    }

    /** Піший режим: однаковий темп ~5 км/год, без обмежень односторонніх доріг, автомагістралі уникаються. */
    @Volatile var walk = false
    private val RoadEdge.ow: Int get() = if (walk) 0 else oneway

    private fun speedFor(e: RoadEdge): Double {
        if (walk) {
            val v = when (e.highway) {
                "motorway", "motorway_link", "trunk", "trunk_link" -> 0.5
                "primary", "primary_link" -> 3.5
                else -> 5.0
            }
            return v / 3.6
        }
        val base = when (e.highway) {
            "motorway", "motorway_link" -> 110.0
            "trunk", "trunk_link" -> 90.0
            "primary", "primary_link" -> 70.0
            "secondary", "secondary_link" -> 60.0
            "tertiary", "tertiary_link" -> 50.0
            "residential", "unclassified" -> 35.0
            "living_street" -> 15.0
            "service" -> 20.0
            "track" -> 20.0
            "path" -> 8.0
            else -> 30.0
        }
        val v = minOf(base, (e.maxspeed ?: 999).toDouble())
        val k = if (e.unpaved) 0.6 else 1.0
        return v * k / 3.6
    }

    private fun canTraverse(e: RoadEdge, from: Long): Boolean = when (e.ow) {
        1 -> e.a == from
        -1 -> e.b == from
        else -> true
    }

    fun route(from: LatLon, to: LatLon, maxExpanded: Int = 400_000, timeoutMs: Long = 25_000): RouteResult? {
        val s = snap(from) ?: return null
        val t = snap(to) ?: return null
        val started = System.currentTimeMillis()

        // Той самий відрізок
        if (s.edge.key == t.edge.key) {
            val pts = sliceEdge(s.edge, s.point, t.point)
            val len = Geo.polylineLength(pts.map { it.pos })
            return RouteResult(pts, len, len / speedFor(s.edge), 0)
        }

        val goalNodes = HashMap<Long, Double>() // вузол -> залишкова вартість до цілі
        val vt = speedFor(t.edge)
        if (t.edge.ow != -1) goalNodes[t.edge.a] = t.distA / vt
        if (t.edge.ow != 1) goalNodes[t.edge.b] = t.distB / vt

        val g = HashMap<Long, Double>()
        val came = HashMap<Long, Pair<Long, RoadEdge>>()
        val nodePos = HashMap<Long, LatLon>()
        val open = PriorityQueue<Pair<Double, Long>>(compareBy { it.first })
        val vs = speedFor(s.edge)
        val startEdgeGeom = s.edge.geom
        nodePos[s.edge.a] = startEdgeGeom.first()
        nodePos[s.edge.b] = startEdgeGeom.last()
        if (s.edge.ow != 1) { // рух до вузла a
            g[s.edge.a] = s.distA / vs
            open.add(h(startEdgeGeom.first(), to) + g[s.edge.a]!! to s.edge.a)
        }
        if (s.edge.ow != -1) { // рух до вузла b
            g[s.edge.b] = s.distB / vs
            open.add(h(startEdgeGeom.last(), to) + g[s.edge.b]!! to s.edge.b)
        }

        var expanded = 0
        var bestGoal: Long? = null
        var bestCost = Double.MAX_VALUE
        val closed = HashSet<Long>()
        while (open.isNotEmpty()) {
            val (f, node) = open.poll() ?: break
            if (f >= bestCost) break
            if (!closed.add(node)) continue
            expanded++
            if (expanded > maxExpanded || System.currentTimeMillis() - started > timeoutMs) break
            val gn = g[node] ?: continue
            goalNodes[node]?.let { rest ->
                if (gn + rest < bestCost) {
                    bestCost = gn + rest; bestGoal = node
                }
            }
            for (e in neighbours(node)) {
                if (!canTraverse(e, node)) continue
                val other = if (e.a == node) e.b else e.a
                if (other in closed) continue
                val cost = gn + e.length / speedFor(e)
                if (cost < (g[other] ?: Double.MAX_VALUE)) {
                    g[other] = cost
                    came[other] = node to e
                    val op = if (e.a == node) e.geom.last() else e.geom.first()
                    nodePos[other] = op
                    open.add(cost + h(op, to) to other)
                }
            }
        }
        val goal = bestGoal ?: return null

        // Відновлення шляху
        val edgesPath = ArrayList<Pair<RoadEdge, Long>>() // ребро + вузол, з якого виходимо
        var cur = goal
        while (true) {
            val (prev, e) = came[cur] ?: break
            edgesPath.add(e to prev)
            cur = prev
        }
        edgesPath.reverse()
        val startNode = cur
        val points = ArrayList<RoutePoint>()
        // Частина стартового ребра: від точки прив'язки до стартового вузла
        val startNodePos = if (startNode == s.edge.a) s.edge.geom.first() else s.edge.geom.last()
        points.addAll(sliceEdge(s.edge, s.point, startNodePos))
        for ((e, fromNode) in edgesPath) {
            val geom = if (e.a == fromNode) e.geom else e.geom.reversed()
            for (p in geom) {
                if (points.isEmpty() || Geo.distance(points.last().pos, p) > 0.5) points.add(RoutePoint(p, e.name))
            }
        }
        val goalPos = if (goal == t.edge.a) t.edge.geom.first() else t.edge.geom.last()
        for (rp in sliceEdge(t.edge, goalPos, t.point)) {
            if (Geo.distance(points.last().pos, rp.pos) > 0.5) points.add(rp)
        }
        val len = Geo.polylineLength(points.map { it.pos })
        return RouteResult(points, len, bestCost, expanded)
    }

    /** Фрагмент геометрії ребра між двома точками на ньому. */
    private fun sliceEdge(e: RoadEdge, from: LatLon, to: LatLon): List<RoutePoint> {
        val geom = e.geom
        if (geom.size < 2) return listOf(RoutePoint(from, e.name), RoutePoint(to, e.name))
        fun indexOf(p: LatLon): Pair<Int, Double> {
            val frame = LocalFrame(p)
            val lp = frame.toLocal(p)
            var bestI = 0
            var bestD = Double.MAX_VALUE
            var bestT = 0.0
            for (i in 1 until geom.size) {
                val (d, t) = Geo.pointSegment(lp, frame.toLocal(geom[i - 1]), frame.toLocal(geom[i]))
                if (d < bestD) { bestD = d; bestI = i - 1; bestT = t }
            }
            return bestI to bestT
        }
        val (i1, t1) = indexOf(from)
        val (i2, t2) = indexOf(to)
        val out = ArrayList<RoutePoint>()
        out.add(RoutePoint(from, e.name))
        if (i1 < i2 || (i1 == i2 && t1 <= t2)) {
            for (i in (i1 + 1)..i2) out.add(RoutePoint(geom[i], e.name))
        } else {
            for (i in i1 downTo (i2 + 1)) out.add(RoutePoint(geom[i], e.name))
        }
        out.add(RoutePoint(to, e.name))
        return out
    }

    private fun h(p: LatLon, goal: LatLon) = Geo.distance(p, goal) / 36.0
}
