package ua.offlineautonav

import android.app.Application
import androidx.work.Configuration
import androidx.work.WorkManager
import ua.offlineautonav.core.BlackBoxLogger
import ua.offlineautonav.core.DeviceProfile
import ua.offlineautonav.core.LogCat
import ua.offlineautonav.core.SettingsStore
import ua.offlineautonav.data.AutoSyncWorker
import ua.offlineautonav.data.KnowledgeTransferManager
import ua.offlineautonav.data.LocalTileServer
import ua.offlineautonav.data.PackageImporter
import ua.offlineautonav.data.RegionRepository
import ua.offlineautonav.data.UserDatabase
import ua.offlineautonav.loc.LocalizationEngine
import ua.offlineautonav.nav.MockLocationPublisher
import ua.offlineautonav.nav.Router
import ua.offlineautonav.nav.SpeedLimitAndRadarManager
import ua.offlineautonav.nav.VoiceAnnouncer
import ua.offlineautonav.sensors.AdaptiveMotionProvider
import ua.offlineautonav.sensors.Elm327Provider
import ua.offlineautonav.sensors.GnssAntiSpoofingProvider
import ua.offlineautonav.sensors.PhoneImuProvider
import ua.offlineautonav.sensors.RadioFingerprintProvider
import ua.offlineautonav.sensors.TeyesCanBroadcastProvider
import ua.offlineautonav.sensors.UsbCanProvider
import ua.offlineautonav.sensors.UsbDeviceHub
import ua.offlineautonav.sensors.UsbImuProvider
import ua.offlineautonav.vision.UniversalCameraVisionProvider
import java.io.File

/** Контейнер залежностей (Service Locator) — один екземпляр на процес. */
class Services(val app: App) {
    val settings = SettingsStore(app)
    val userDb = UserDatabase(app)
    val log = BlackBoxLogger(app, userDb)

    @Volatile var profile: DeviceProfile = DeviceProfile.detect(app, settings.value.deviceMode)
        private set

    val regions = RegionRepository(app, settings, log)
    val knowledge = KnowledgeTransferManager(app, userDb, settings, log)
    val importer = PackageImporter(app, regions, knowledge, log)
    val tileServer = LocalTileServer(regions, File(app.filesDir, "fonts"), log, app.assets)

    val voice = VoiceAnnouncer(app, settings, log)
    val mock = MockLocationPublisher(app, log)

    val teyes = TeyesCanBroadcastProvider(app, settings, log)
    val usbCan = UsbCanProvider(log)
    val elm = Elm327Provider(app, settings, log)
    val phoneImu = PhoneImuProvider(app, log)
    val usbImu = UsbImuProvider(log)
    val usbHub = UsbDeviceHub(app, usbImu, usbCan, elm, log)
    val motion = AdaptiveMotionProvider(settings, { profile }, teyes, usbCan, elm, phoneImu, usbImu, log)
    val gnss = GnssAntiSpoofingProvider(app, regions, log)
    val radio = RadioFingerprintProvider(app, regions, log)
    val vision = UniversalCameraVisionProvider(app, settings, { profile }, motion, userDb, log)
    val speedManager = SpeedLimitAndRadarManager(app, regions, userDb, settings, voice, log)
    val router = Router(regions)

    val engine = LocalizationEngine(
        app, settings, { profile }, regions, userDb, log,
        gnss, motion, radio, vision, speedManager, router, voice, mock
    )

    fun refreshProfile() {
        profile = DeviceProfile.detect(app, settings.value.deviceMode)
        engine.onProfileChanged()
        log.i(LogCat.SYSTEM, "Профіль: ${if (profile.isHeadUnit) "автомагнітола" else "смартфон"}, " +
            "економія пам'яті: ${if (profile.lowMemory) "так" else "ні"}")
    }
}

class App : Application(), Configuration.Provider {
    lateinit var services: Services
        private set

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setMinimumLoggingLevel(android.util.Log.WARN).build()

    override fun onCreate() {
        super.onCreate()
        WorkManager.initialize(this, workManagerConfiguration)
        services = Services(this)
        val s = services
        s.log.i(LogCat.SYSTEM, "Старт OfflineAutoNav ${BuildConfig.VERSION_NAME}: ${s.profile.description}")
        s.log.i(LogCat.SYSTEM, "Профіль: ${if (s.profile.isHeadUnit) "автомагнітола" else "смартфон у тримачі"}, частинок ${s.profile.particleCount}")
        s.tileServer.start()
        s.voice.init()
        if (s.settings.value.autoSyncWifi) AutoSyncWorker.schedule(this, wifiOnly = true)
        Thread.setDefaultUncaughtExceptionHandler(CrashLogger(s, Thread.getDefaultUncaughtExceptionHandler()))
    }
}

/** Запис аварійних завершень у чорну скриньку. */
private class CrashLogger(private val s: Services, private val prev: Thread.UncaughtExceptionHandler?) : Thread.UncaughtExceptionHandler {
    override fun uncaughtException(t: Thread, e: Throwable) {
        runCatching {
            s.log.e(LogCat.SYSTEM, "АВАРІЯ у потоці ${t.name}: ${e.stackTraceToString().take(1500)}")
            s.log.flush()
        }
        prev?.uncaughtException(t, e)
    }
}
