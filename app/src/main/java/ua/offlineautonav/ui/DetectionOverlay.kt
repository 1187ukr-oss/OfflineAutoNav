package ua.offlineautonav.ui

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import ua.offlineautonav.core.Geo
import ua.offlineautonav.core.LatLon
import ua.offlineautonav.data.CameraKind
import ua.offlineautonav.data.CameraPoi
import ua.offlineautonav.loc.NavPosition
import ua.offlineautonav.nav.Maneuver
import ua.offlineautonav.vision.ArProjector
import ua.offlineautonav.vision.DetKind
import ua.offlineautonav.vision.Detection
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * DetectionOverlayView: кольорові рамки розпізнаних об'єктів (червона — радар, жовта — знак,
 * сіра — CCTV, зелена — OCR) + 3D AR-коридор і шеврони маршруту / зворотного сліду.
 */
@Composable
fun DetectionOverlay(
    modifier: Modifier,
    detections: List<Detection>,
    frameAspect: Float,
    position: NavPosition?,
    ahead: List<LatLon>,
    nextManeuver: Maneuver?,
    cameras: List<CameraPoi>,
    showCctv: Boolean,
    fovDeg: Float,
    horizonFrac: Float,
    cameraHeightM: Float,
    backByTrack: Boolean
) {
    val textPaint = Paint().apply {
        isAntiAlias = true
        typeface = Typeface.DEFAULT_BOLD
        textSize = 30f
        color = android.graphics.Color.BLACK
    }
    Canvas(modifier) {
        val proj = ArProjector(size.width, size.height, frameAspect, fovDeg, horizonFrac, cameraHeightM)

        // ---- AR-коридор ----
        if (position != null) {
            val path: List<Pair<Double, Double>> = if (ahead.size >= 2) {
                ahead.map { ArProjector.toVehicle(position.pos, position.headingDeg, it) }
            } else {
                // Без маршруту — короткий прямий коридор по курсу
                listOf(0.0 to 2.0, 0.0 to 35.0)
            }
            val color = if (backByTrack) Color(0xFF1DE9B6) else Color(0xFF29B6F6)
            drawCorridor(proj, densify(path, 3.0).filter { it.second < 120 }, color, if (ahead.size >= 2) 0.38f else 0.16f)
            if (ahead.size >= 2) drawChevrons(proj, densify(path, 3.0), color)
            nextManeuver?.let { m ->
                val (r, f) = ArProjector.toVehicle(position.pos, position.headingDeg, m.pos)
                if (f in 4.0..140.0) drawManeuverArrow(proj, r, f, m, color)
            }
        }

        // ---- Радари з офлайн-бази, спроєктовані на відео (якщо детектор не бачить) ----
        if (position != null) {
            for (c in cameras) {
                if (c.kind == CameraKind.CCTV && !showCctv) continue
                val d = Geo.distance(position.pos.lat, position.pos.lon, c.lat, c.lon)
                if (d > 300) continue
                val (r, f) = ArProjector.toVehicle(position.pos, position.headingDeg, LatLon(c.lat, c.lon))
                if (f < 8) continue
                val base = proj.project(r, f, 0.0) ?: continue
                val top = proj.project(r, f, 6.0) ?: continue
                val h = (base.second - top.second).coerceAtLeast(16f)
                val w = h * 0.45f
                if (top.first < -w || top.first > size.width + w) continue
                val isCctv = c.kind == CameraKind.CCTV
                val col = if (isCctv) Color(0xFFB0BEC5) else Color(0xFFFF3D3D)
                val label = if (isCctv) "CCTV" else "РАДАР ${d.toInt()}м"
                drawBox(top.first - w / 2, top.second, w, h * 0.55f, col, label, textPaint, dashed = true)
            }
        }

        // ---- Рамки детекцій ----
        for (d in detections) {
            if (d.kind == DetKind.CCTV && !showCctv) continue
            val (x0, y0) = proj.frameToView(d.box.left, d.box.top)
            val (x1, y1) = proj.frameToView(d.box.right, d.box.bottom)
            val col = when (d.kind) {
                DetKind.RADAR -> Color(0xFFFF3D3D)
                DetKind.SPEED_SIGN, DetKind.SIGN -> Color(0xFFFFD600)
                DetKind.CCTV -> Color(0xFFB0BEC5)
                DetKind.OCR -> Color(0xFF00E676)
            }
            drawBox(x0, y0, x1 - x0, y1 - y0, col, d.label, textPaint, dashed = false)
        }
    }
}

private fun densify(path: List<Pair<Double, Double>>, step: Double): List<Pair<Double, Double>> {
    if (path.size < 2) return path
    val out = ArrayList<Pair<Double, Double>>()
    for (i in 1 until path.size) {
        val a = path[i - 1]
        val b = path[i]
        val len = hypot(b.first - a.first, b.second - a.second)
        val n = (len / step).toInt().coerceAtLeast(1)
        for (k in 0 until n) {
            val t = k.toDouble() / n
            out.add(Pair(a.first + (b.first - a.first) * t, a.second + (b.second - a.second) * t))
        }
    }
    out.add(path.last())
    return out
}

private fun DrawScope.drawCorridor(proj: ArProjector, pts: List<Pair<Double, Double>>, color: Color, alpha: Float) {
    if (pts.size < 2) return
    val halfW = 1.6
    val left = ArrayList<Offset>()
    val right = ArrayList<Offset>()
    for (i in pts.indices) {
        val p = pts[i]
        if (p.second < 1.5) continue
        val q = if (i + 1 < pts.size) pts[i + 1] else pts[i - 1]
        var dx = q.first - p.first
        var dy = q.second - p.second
        if (i + 1 >= pts.size) { dx = -dx; dy = -dy }
        val len = hypot(dx, dy).coerceAtLeast(1e-6)
        val nx = dy / len
        val ny = -dx / len
        val l = proj.project(p.first - nx * halfW, p.second - ny * halfW) ?: continue
        val r = proj.project(p.first + nx * halfW, p.second + ny * halfW) ?: continue
        left.add(Offset(l.first, l.second)); right.add(Offset(r.first, r.second))
    }
    if (left.size < 2) return
    val path = Path().apply {
        moveTo(left.first().x, left.first().y)
        for (o in left) lineTo(o.x, o.y)
        for (o in right.reversed()) lineTo(o.x, o.y)
        close()
    }
    drawPath(path, Brush.verticalGradient(listOf(color.copy(alpha = alpha * 0.25f), color.copy(alpha = alpha))))
    val edge = Path().apply {
        moveTo(left.first().x, left.first().y); for (o in left) lineTo(o.x, o.y)
    }
    val edge2 = Path().apply {
        moveTo(right.first().x, right.first().y); for (o in right) lineTo(o.x, o.y)
    }
    drawPath(edge, color.copy(alpha = alpha + 0.3f), style = Stroke(width = 4f))
    drawPath(edge2, color.copy(alpha = alpha + 0.3f), style = Stroke(width = 4f))
}

private fun DrawScope.drawChevrons(proj: ArProjector, pts: List<Pair<Double, Double>>, color: Color) {
    var acc = 0.0
    for (i in 1 until pts.size) {
        val a = pts[i - 1]
        val b = pts[i]
        acc += hypot(b.first - a.first, b.second - a.second)
        if (acc < 10.0 || b.second < 6) continue
        acc = 0.0
        val ang = atan2(b.first - a.first, b.second - a.second)
        val tip = Pair(b.first + sin(ang) * 1.2, b.second + cos(ang) * 1.2)
        val l = Pair(b.first - cos(ang) * 1.0, b.second + sin(ang) * 1.0)
        val r = Pair(b.first + cos(ang) * 1.0, b.second - sin(ang) * 1.0)
        val pt = proj.project(tip.first, tip.second) ?: continue
        val pl = proj.project(l.first, l.second) ?: continue
        val pr = proj.project(r.first, r.second) ?: continue
        val path = Path().apply {
            moveTo(pl.first, pl.second); lineTo(pt.first, pt.second); lineTo(pr.first, pr.second)
        }
        drawPath(path, color.copy(alpha = 0.9f), style = Stroke(width = 6f))
        if (b.second > 100) break
    }
}

private fun DrawScope.drawManeuverArrow(proj: ArProjector, right: Double, forward: Double, m: Maneuver, color: Color) {
    val dir = when (m.type) {
        ua.offlineautonav.nav.ManeuverType.LEFT, ua.offlineautonav.nav.ManeuverType.SHARP_LEFT -> -1.0
        ua.offlineautonav.nav.ManeuverType.RIGHT, ua.offlineautonav.nav.ManeuverType.SHARP_RIGHT -> 1.0
        ua.offlineautonav.nav.ManeuverType.SLIGHT_LEFT -> -0.5
        ua.offlineautonav.nav.ManeuverType.SLIGHT_RIGHT -> 0.5
        else -> 0.0
    }
    // Стрілка «піднята» над дорогою на 1.2–2.5 м, з тінню (3D)
    val h0 = 1.4
    val pts = listOf(
        Triple(right - 1.2, forward, h0), Triple(right + 1.2, forward, h0),
        Triple(right + 1.2 + dir * 2, forward + 4, h0), Triple(right + dir * 4.5, forward + 4 + abs(dir) * 0.0, h0 + 0.3)
    )
    val tipX = right + dir * 6.0
    val tipY = forward + if (dir == 0.0) 8.0 else 4.0
    val a = proj.project(pts[0].first, pts[0].second, pts[0].third) ?: return
    val b = proj.project(pts[1].first, pts[1].second, pts[1].third) ?: return
    val tip = proj.project(tipX, tipY, h0 + 0.4) ?: return
    val mid = proj.project(right + dir * 2.0, forward + 2.5, h0 + 0.2) ?: return
    val shadowA = proj.project(pts[0].first, pts[0].second, 0.0) ?: return
    val shadowB = proj.project(pts[1].first, pts[1].second, 0.0) ?: return
    val shadowTip = proj.project(tipX, tipY, 0.0) ?: return
    drawPath(Path().apply {
        moveTo(shadowA.first, shadowA.second); lineTo(shadowTip.first, shadowTip.second); lineTo(shadowB.first, shadowB.second); close()
    }, Color.Black.copy(alpha = 0.25f))
    val arrow = Path().apply {
        moveTo(a.first, a.second); lineTo(mid.first, mid.second); lineTo(tip.first, tip.second)
        lineTo(b.first, b.second); close()
    }
    drawPath(arrow, Brush.verticalGradient(listOf(color, color.copy(alpha = 0.6f))))
    drawPath(arrow, Color.White.copy(alpha = 0.8f), style = Stroke(width = 3f))
}

private fun DrawScope.drawBox(x: Float, y: Float, w: Float, h: Float, color: Color, label: String, paint: Paint, dashed: Boolean) {
    drawRect(
        color = color, topLeft = Offset(x, y), size = Size(w, h),
        style = Stroke(width = 5f, pathEffect = if (dashed) androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(14f, 10f)) else null)
    )
    val tw = paint.measureText(label) + 16f
    val th = 38f
    val ly = (y - th - 4f).coerceAtLeast(0f)
    drawRoundRect(color, topLeft = Offset(x, ly), size = Size(tw, th), cornerRadius = CornerRadius(6f, 6f))
    paint.color = if (color == Color(0xFFFF3D3D)) android.graphics.Color.WHITE else Color.Black.toArgb()
    drawContext.canvas.nativeCanvas.drawText(label, x + 8f, ly + th - 10f, paint)
}
