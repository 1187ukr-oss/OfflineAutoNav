package ua.offlineautonav.vision

import ua.offlineautonav.core.LatLon
import ua.offlineautonav.core.LocalFrame
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.tan

/**
 * 3D AR Navigation Engine: перспективна проєкція точок дороги (у системі авто) на екран
 * поверх відео (PreviewView FILL_CENTER). Калібрування: висота горизонту, кут огляду, висота камери.
 */
class ArProjector(
    private val viewW: Float,
    private val viewH: Float,
    frameAspect: Float,
    fovDeg: Float,
    horizonFrac: Float,
    private val cameraHeightM: Float
) {
    private val dispW: Float
    private val dispH: Float
    private val offX: Float
    private val offY: Float
    private val focal: Float
    val horizonY: Float = horizonFrac * viewH

    init {
        // FILL_CENTER: кадр масштабується, щоб повністю покрити view
        val scale = max(viewW / frameAspect, viewH / 1f)
        dispW = frameAspect * scale
        dispH = scale
        offX = (viewW - dispW) / 2f
        offY = (viewH - dispH) / 2f
        focal = (dispW / 2f) / tan(Math.toRadians(fovDeg / 2.0).toFloat())
    }

    /** Нормалізовані координати кадру (0..1) → координати view. */
    fun frameToView(nx: Float, ny: Float): Pair<Float, Float> = Pair(offX + nx * dispW, offY + ny * dispH)

    /**
     * Точка землі: [right] — метри праворуч, [forward] — метри вперед, [heightM] — висота над дорогою.
     * Повертає null, якщо точка позаду камери.
     */
    fun project(right: Double, forward: Double, heightM: Double = 0.0): Pair<Float, Float>? {
        if (forward < 1.0) return null
        val u = viewW / 2f + focal * (right / forward).toFloat()
        val v = horizonY + focal * ((cameraHeightM - heightM) / forward).toFloat()
        return Pair(u, v)
    }

    companion object {
        /** Переведення географічної точки у систему авто (праворуч, вперед). */
        fun toVehicle(car: LatLon, headingDeg: Double, p: LatLon): Pair<Double, Double> {
            val f = LocalFrame(car)
            val d = f.toLocal(p)
            val h = Math.toRadians(headingDeg)
            val forward = d.x * sin(h) + d.y * cos(h)
            val right = d.x * cos(h) - d.y * sin(h)
            return Pair(right, forward)
        }
    }
}
