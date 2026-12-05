package ua.offlineautonav.loc

import ua.offlineautonav.core.Geo
import ua.offlineautonav.core.Vec2
import java.util.Random
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Фільтр частинок у локальній системі (метри). Стан частинки: x, y, курс (градуси за год. стрілкою від півночі).
 * Підтримує адаптивний розмір пулу (150 на магнітолі з 2 ГБ ОЗП, 400 на смартфоні).
 */
class ParticleFilter(size: Int) {
    var n = size
        private set
    private var x = DoubleArray(n)
    private var y = DoubleArray(n)
    private var h = DoubleArray(n)
    private var w = DoubleArray(n) { 1.0 / n }
    private val rnd = Random()
    var initialized = false
        private set

    fun resize(newSize: Int) {
        if (newSize == n) return
        n = newSize
        x = DoubleArray(n); y = DoubleArray(n); h = DoubleArray(n); w = DoubleArray(n) { 1.0 / n }
        initialized = false
    }

    fun init(center: Vec2, sigmaM: Double, headingDeg: Double?, headingSigmaDeg: Double = 20.0) {
        for (i in 0 until n) {
            x[i] = center.x + rnd.nextGaussian() * sigmaM
            y[i] = center.y + rnd.nextGaussian() * sigmaM
            h[i] = if (headingDeg != null) Geo.normalizeDeg(headingDeg + rnd.nextGaussian() * headingSigmaDeg)
            else rnd.nextDouble() * 360.0
            w[i] = 1.0 / n
        }
        initialized = true
    }

    /**
     * Прогноз руху. [yawRateRad] — рискання (+ проти год. стрілки); якщо невідоме, курс дифундує сильніше.
     */
    fun predict(dt: Double, speedMps: Double, speedSigma: Double, yawRateRad: Double?, yawSigmaRad: Double) {
        if (!initialized || dt <= 0) return
        val headingNoise = if (yawRateRad == null) 6.0 * sqrt(dt) else Math.toDegrees(yawSigmaRad) * dt
        for (i in 0 until n) {
            val v = speedMps + rnd.nextGaussian() * speedSigma
            val dh = if (yawRateRad != null) -Math.toDegrees(yawRateRad) * dt else 0.0
            h[i] = Geo.normalizeDeg(h[i] + dh + rnd.nextGaussian() * headingNoise)
            val hr = Math.toRadians(h[i])
            x[i] += v * dt * sin(hr) + rnd.nextGaussian() * 0.15 * dt
            y[i] += v * dt * cos(hr) + rnd.nextGaussian() * 0.15 * dt
        }
    }

    fun updateGaussian(obs: Vec2, sigmaM: Double) {
        val inv = 1.0 / (2 * sigmaM * sigmaM)
        for (i in 0 until n) {
            val dx = x[i] - obs.x
            val dy = y[i] - obs.y
            w[i] *= exp(-(dx * dx + dy * dy) * inv) + 1e-12
        }
        normalize()
    }

    fun updateHeading(obsDeg: Double, sigmaDeg: Double) {
        val inv = 1.0 / (2 * sigmaDeg * sigmaDeg)
        for (i in 0 until n) {
            val d = Geo.angleDiff(h[i], obsDeg)
            w[i] *= exp(-d * d * inv) + 1e-12
        }
        normalize()
    }

    /** Довільна функція правдоподібності (map matching, мости, бездоріжжя). */
    inline fun updateWith(crossinline likelihood: (Double, Double, Double) -> Double) {
        updateRaw { i, px, py, ph -> likelihood(px, py, ph) }
    }

    fun updateRaw(likelihood: (Int, Double, Double, Double) -> Double) {
        for (i in 0 until n) w[i] *= likelihood(i, x[i], y[i], h[i]) + 1e-12
        normalize()
    }

    private fun normalize() {
        var s = 0.0
        for (i in 0 until n) s += w[i]
        if (s <= 0 || s.isNaN()) {
            for (i in 0 until n) w[i] = 1.0 / n
            return
        }
        for (i in 0 until n) w[i] /= s
    }

    fun effectiveSize(): Double {
        var s = 0.0
        for (i in 0 until n) s += w[i] * w[i]
        return if (s > 0) 1.0 / s else 0.0
    }

    /** Систематичне перевибірку, коли ефективний розмір < n/2. */
    fun resampleIfNeeded() {
        if (effectiveSize() >= n / 2.0) return
        val nx = DoubleArray(n)
        val ny = DoubleArray(n)
        val nh = DoubleArray(n)
        val step = 1.0 / n
        var u = rnd.nextDouble() * step
        var c = w[0]
        var j = 0
        for (i in 0 until n) {
            while (u > c && j < n - 1) {
                j++; c += w[j]
            }
            nx[i] = x[j]; ny[i] = y[j]; nh[i] = h[j]
            u += step
        }
        x = nx; y = ny; h = nh
        for (i in 0 until n) w[i] = 1.0 / n
    }

    data class Estimate(val pos: Vec2, val headingDeg: Double, val spreadM: Double, val headingSpreadDeg: Double)

    fun estimate(): Estimate {
        var mx = 0.0
        var my = 0.0
        for (i in 0 until n) {
            mx += x[i] * w[i]; my += y[i] * w[i]
        }
        var v = 0.0
        for (i in 0 until n) {
            val dx = x[i] - mx
            val dy = y[i] - my
            v += (dx * dx + dy * dy) * w[i]
        }
        val heading = Geo.circularMeanDeg(h, w)
        var hv = 0.0
        for (i in 0 until n) {
            val d = Geo.angleDiff(h[i], heading)
            hv += d * d * w[i]
        }
        return Estimate(Vec2(mx, my), heading, sqrt(v), sqrt(hv))
    }

    /** Перенесення частинок при зміні початку локальної системи. */
    fun translate(dx: Double, dy: Double) {
        for (i in 0 until n) {
            x[i] += dx; y[i] += dy
        }
    }
}
