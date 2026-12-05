package ua.offlineautonav.core

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Build

/**
 * Профіль пристрою: смартфон у тримачі чи автомагнітола.
 * Визначається автоматично (ОЗП, наявність гіроскопа/телефонії, виробник) або вручну.
 */
data class DeviceProfile(
    val isHeadUnit: Boolean,
    val lowMemory: Boolean,
    val totalRamMb: Long,
    val hasGyro: Boolean,
    val hasBarometer: Boolean,
    val hasTelephony: Boolean,
    val autoDetectedHeadUnit: Boolean,
    val description: String
) {
    /** Кількість частинок фільтра (адаптивний пул пам'яті). */
    val particleCount: Int get() = if (lowMemory) 150 else 400

    /** Аналізувати кожен N-й кадр для важкого розпізнавання. */
    val heavyVisionEvery: Int get() = if (lowMemory) 8 else 3

    /** Роздільність кадру аналізу. */
    val analysisWidth: Int get() = if (lowMemory) 640 else 1280
    val analysisHeight: Int get() = if (lowMemory) 480 else 720

    companion object {
        fun detect(context: Context, mode: DeviceMode): DeviceProfile {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val mi = ActivityManager.MemoryInfo()
            runCatching { am?.getMemoryInfo(mi) }
            // totalMem доступний з API 16; 0 означає, що система не повідомила обсяг
            val ramMb = mi.totalMem / (1024 * 1024)
            val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            val gyro = runCatching { sm?.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null }.getOrDefault(false)
            val baro = runCatching { sm?.getDefaultSensor(Sensor.TYPE_PRESSURE) != null }.getOrDefault(false)
            val tel = context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
            val brand = (Build.MANUFACTURER + " " + Build.BRAND + " " + Build.MODEL + " " + Build.HARDWARE).lowercase()
            val headUnitHint = listOf("teyes", "syu", "fyt", "sc9853", "ums512", "uis7862", "ums9230", "tsapp")
                .any { brand.contains(it) }
            val autoHead = headUnitHint || (!gyro && ramMb < 4096) || (!tel && !gyro)
            val head = when (mode) {
                DeviceMode.AUTO -> autoHead
                DeviceMode.PHONE -> false
                DeviceMode.HEADUNIT -> true
            }
            // Реальний totalMem 3-гігабайтних пристроїв ~2,7-2,9 ГБ, тому поріг 3500 МБ охоплює все до 3 ГБ включно
            val lowRamFlag = runCatching { am?.isLowRamDevice == true }.getOrDefault(false)
            val low = lowRamFlag || (ramMb in 1..3499) || ramMb == 0L
            val desc = "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, " +
                "ОЗП ${ramMb} МБ, ABI ${Build.SUPPORTED_ABIS.firstOrNull() ?: "?"}"
            return DeviceProfile(head, low, ramMb, gyro, baro, tel, autoHead, desc)
        }
    }
}
