package ua.offlineautonav.core

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import ua.offlineautonav.BuildConfig

enum class DeviceMode { AUTO, PHONE, HEADUNIT }
enum class CameraSource { MAIN, EXTERNAL, OFF }
enum class ThemeMode { AUTO, DARK, LIGHT }

/** Джерела руху, які користувач може вмикати/вимикати. */
enum class MotionSourceType { TEYES_CAN, ELM327, USB_CAN, USB_IMU, PHONE_IMU, VISION }

data class AppSettings(
    val deviceMode: DeviceMode = DeviceMode.AUTO,
    val motionSources: Set<MotionSourceType> = MotionSourceType.values().toSet(),
    val cameraSource: CameraSource = CameraSource.MAIN,
    val theme: ThemeMode = ThemeMode.DARK,
    val autoSyncWifi: Boolean = true,
    val showCctv: Boolean = true,
    val toleranceOn: Boolean = true,
    val recordOffroad: Boolean = true,
    val voiceOn: Boolean = true,
    /** Піший режим: прогулянки лісом, постійний запис треку, маршрути пішки, без радарів і камери. */
    val walkMode: Boolean = false,
    /** Тест без супутникових координат: від GPS береться лише швидкість, позиція — рахується сама. */
    val gpsSpeedOnly: Boolean = false,
    val muted: Boolean = false,
    val elmAddress: String = "",
    val teyesAction: String = "",
    val teyesSpeedKey: String = "speed",
    val teyesSteerKey: String = "steer",
    val arHorizon: Float = 0.45f,
    val arFovDeg: Float = 62f,
    val cameraHeightM: Float = 1.3f,
    val catalogUrl: String = BuildConfig.REGION_CATALOG_URL,
    val deviceId: String = ""
)

/** Сховище налаштувань на SharedPreferences з реактивним StateFlow. */
class SettingsStore(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("offline_auto_nav", Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(load())
    val state: StateFlow<AppSettings> = _state.asStateFlow()
    val value: AppSettings get() = _state.value

    fun update(block: (AppSettings) -> AppSettings) {
        val next = block(_state.value)
        _state.value = next
        save(next)
    }

    private fun load(): AppSettings {
        val d = AppSettings()
        var id = prefs.getString("deviceId", "") ?: ""
        if (id.isEmpty()) {
            id = java.util.UUID.randomUUID().toString().substring(0, 8)
            prefs.edit().putString("deviceId", id).apply()
        }
        return AppSettings(
            deviceMode = enumOr(prefs.getString("deviceMode", null), d.deviceMode),
            motionSources = prefs.getStringSet("motionSources", null)
                ?.mapNotNull { s -> MotionSourceType.values().firstOrNull { it.name == s } }
                ?.toSet() ?: d.motionSources,
            cameraSource = enumOr(prefs.getString("cameraSource", null), d.cameraSource),
            theme = enumOr(prefs.getString("theme", null), d.theme),
            autoSyncWifi = prefs.getBoolean("autoSyncWifi", d.autoSyncWifi),
            showCctv = prefs.getBoolean("showCctv", d.showCctv),
            toleranceOn = prefs.getBoolean("toleranceOn", d.toleranceOn),
            recordOffroad = prefs.getBoolean("recordOffroad", d.recordOffroad),
            voiceOn = prefs.getBoolean("voiceOn", d.voiceOn),
            walkMode = prefs.getBoolean("walkMode", d.walkMode),
            gpsSpeedOnly = prefs.getBoolean("gpsSpeedOnly", d.gpsSpeedOnly),
            muted = prefs.getBoolean("muted", d.muted),
            elmAddress = prefs.getString("elmAddress", d.elmAddress) ?: "",
            teyesAction = prefs.getString("teyesAction", d.teyesAction) ?: "",
            teyesSpeedKey = prefs.getString("teyesSpeedKey", d.teyesSpeedKey) ?: d.teyesSpeedKey,
            teyesSteerKey = prefs.getString("teyesSteerKey", d.teyesSteerKey) ?: d.teyesSteerKey,
            arHorizon = prefs.getFloat("arHorizon", d.arHorizon),
            arFovDeg = prefs.getFloat("arFovDeg", d.arFovDeg),
            cameraHeightM = prefs.getFloat("cameraHeightM", d.cameraHeightM),
            catalogUrl = prefs.getString("catalogUrl", d.catalogUrl) ?: d.catalogUrl,
            deviceId = id
        )
    }

    private fun save(s: AppSettings) {
        prefs.edit()
            .putString("deviceMode", s.deviceMode.name)
            .putStringSet("motionSources", s.motionSources.map { it.name }.toSet())
            .putString("cameraSource", s.cameraSource.name)
            .putString("theme", s.theme.name)
            .putBoolean("autoSyncWifi", s.autoSyncWifi)
            .putBoolean("showCctv", s.showCctv)
            .putBoolean("toleranceOn", s.toleranceOn)
            .putBoolean("recordOffroad", s.recordOffroad)
            .putBoolean("voiceOn", s.voiceOn)
            .putBoolean("walkMode", s.walkMode)
            .putBoolean("gpsSpeedOnly", s.gpsSpeedOnly)
            .putBoolean("muted", s.muted)
            .putString("elmAddress", s.elmAddress)
            .putString("teyesAction", s.teyesAction)
            .putString("teyesSpeedKey", s.teyesSpeedKey)
            .putString("teyesSteerKey", s.teyesSteerKey)
            .putFloat("arHorizon", s.arHorizon)
            .putFloat("arFovDeg", s.arFovDeg)
            .putFloat("cameraHeightM", s.cameraHeightM)
            .putString("catalogUrl", s.catalogUrl)
            .apply()
    }

    private inline fun <reified T : Enum<T>> enumOr(name: String?, def: T): T =
        enumValues<T>().firstOrNull { it.name == name } ?: def
}
