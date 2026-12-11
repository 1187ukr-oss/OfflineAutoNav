package ua.offlineautonav.loc

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import ua.offlineautonav.R
import ua.offlineautonav.core.BlackBoxLogger
import ua.offlineautonav.core.DeviceProfile
import ua.offlineautonav.core.Geo
import ua.offlineautonav.core.LatLon
import ua.offlineautonav.core.LocalFrame
import ua.offlineautonav.core.LogCat
import ua.offlineautonav.core.SettingsStore
import ua.offlineautonav.data.RegionRepository
import ua.offlineautonav.data.RoadEdge
import ua.offlineautonav.data.UserDatabase
import ua.offlineautonav.nav.GuidanceState
import ua.offlineautonav.nav.LimitRadarState
import ua.offlineautonav.nav.ManeuverType
import ua.offlineautonav.nav.MockLocationPublisher
import ua.offlineautonav.nav.MockState
import ua.offlineautonav.nav.RouteGuidance
import ua.offlineautonav.nav.RouteMode
import ua.offlineautonav.nav.RoutePoint
import ua.offlineautonav.nav.Router
import ua.offlineautonav.nav.SpeedLimitAndRadarManager
import ua.offlineautonav.nav.VoiceAnnouncer
import ua.offlineautonav.sensors.AdaptiveMotionProvider
import ua.offlineautonav.sensors.GnssAntiSpoofingProvider
import ua.offlineautonav.sensors.GnssAssessment
import ua.offlineautonav.sensors.GnssQuality
import ua.offlineautonav.sensors.GnssReference
import ua.offlineautonav.sensors.GnssVerdict
import ua.offlineautonav.sensors.MotionState
import ua.offlineautonav.sensors.RadioFingerprintProvider
import ua.offlineautonav.sensors.RadioSnapshot
import ua.offlineautonav.vision.UniversalCameraVisionProvider
import ua.offlineautonav.vision.VisionState
import kotlin.math.max

data class NavPosition(val pos: LatLon, val headingDeg: Double, val speedMps: Double, val accuracyM: Double, val ts: Long)

data class NavState(
    val position: NavPosition? = null,
    val sources: NavigationSourceState = NavigationSourceState(),
    val speedKmh: Double = 0.0,
    val limitRadar: LimitRadarState = LimitRadarState(),
    val guidance: GuidanceState? = null,
    val routePoints: List<LatLon> = emptyList(),
    val ahead: List<LatLon> = emptyList(),
    val offroad: Boolean = false,
    val trail: List<LatLon> = emptyList(),
    val gnss: GnssAssessment = GnssAssessment(),
    val gnssQuality: GnssQuality = GnssQuality(),
    val motion: MotionState = MotionState(),
    val radio: RadioSnapshot? = null,
    val mock: MockState = MockState.OFF,
    val roadName: String? = null,
    val routing: Boolean = false,
    val unpavedScore: Float = 0f,
    /** Режим «лише швидкість з GPS»: наскільки розрахована позиція відійшла від справжньої GPS (м). */
    val speedOnlyTest: Boolean = false,
    val testDeviationM: Double? = null
)

/**
 * Ядро локалізації: злиття GNSS (з анти-РЕБ), CAN/OBD, гіроскопа, барометра, камери та вишок
 * у фільтрі частинок з адаптивним map matching (асфальт / бездоріжжя), «хлібні крихти»,
 * маршрути, ліміти/радари, Mock Location.
 */
class LocalizationEngine(
    private val context: Context,
    private val settings: SettingsStore,
    private val profileProvider: () -> DeviceProfile,
    private val regions: RegionRepository,
    private val userDb: UserDatabase,
    private val log: BlackBoxLogger,
    val gnss: GnssAntiSpoofingProvider,
    val motion: AdaptiveMotionProvider,
    val radio: RadioFingerprintProvider,
    val vision: UniversalCameraVisionProvider,
    val speedManager: SpeedLimitAndRadarManager,
    val router: Router,
    val voice: VoiceAnnouncer,
    val mock: MockLocationPublisher
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    private val _state = MutableStateFlow(NavState())
    val state: StateFlow<NavState> = _state

    private val pf = ParticleFilter(profileProvider().particleCount)
    private var frame: LocalFrame? = null
    private val matcher = MapMatcher(regions)
    val breadcrumbs = BreadcrumbRecorder()
    val guidance = RouteGuidance()
    private val prefs = context.getSharedPreferences("engine_state", Context.MODE_PRIVATE)

    private var lastTick = 0L
    private var lastFixTs = 0L
    private var lastTrustedTs = 0L
    private var manualUntil = 0L
    private var lastSpeed = 0.0
    private var offroad = false
    private var offCandidateSince = 0L
    private var onCandidateSince = 0L
    private var lastVerdict = GnssVerdict.NO_SIGNAL
    private var lastSave = 0L
    private var lastPublish = 0L
    private var lastReroute = 0L
    private var confident = false
    @Volatile private var routing = false
    private var currentEdge: RoadEdge? = null
    private var lastDeclUpdate = 0L

    private fun phoneImuCompass(): Double? {
        val imu = motion.phoneImu
        val c = imu.compassDeg.value ?: return null
        return if (System.currentTimeMillis() - imu.compassTs < 2000) c else null
    }

    fun start() {
        if (job?.isActive == true) return
        restoreLastPosition()
        gnss.reference = { buildReference() }
        vision.positionProvider = { _state.value.position?.pos }
        vision.settlementsProvider = { p -> regions.settlementsNear(p, 40_000.0) }
        gnss.start()
        motion.start()
        radio.start()
        job = scope.launch {
            while (isActive) {
                try {
                    tick()
                } catch (t: Throwable) {
                    log.throttled("engine_tick", 30_000, "E", LogCat.NAV, "Помилка ядра: ${t.message}")
                }
                delay(100)
            }
        }
        log.i(LogCat.NAV, "Ядро локалізації запущено (частинок: ${pf.n})")
    }

    fun stop() {
        job?.cancel()
        gnss.stop()
        motion.stop()
        radio.stop()
        mock.stop()
        saveLastPosition(force = true)
    }

    private fun buildReference(): GnssReference? {
        val ms = motion.state.value
        val r = radio.snapshot.value
        val p = _state.value.position
        val manual = System.currentTimeMillis() < manualUntil
        val usePos = p != null && confident
        return GnssReference(
            position = if (usePos) p?.pos else null,
            positionAccuracyM = when {
                manual -> 500.0
                p != null -> max(p.accuracyM, 15.0)
                else -> 10_000.0
            },
            speedMps = ms.speedMps,
            speedSource = ms.speedSource,
            visionMoving = ms.visionMoving,
            radioEstimate = r?.estimate,
            radioAccuracyM = r?.estimateAccuracyM,
            servingMcc = r?.servingMcc
        )
    }

    private fun tick() {
        val now = System.currentTimeMillis()
        val dt = if (lastTick == 0L) 0.1 else ((now - lastTick) / 1000.0).coerceIn(0.0, 1.0)
        lastTick = now
        gnss.markNoSignal()

        val ms = motion.state.value
        val ga = gnss.assessment.value
        val q = gnss.quality.value
        val rs = radio.snapshot.value
        val vs: VisionState = vision.state.value
        val fix = ga.fix
        val freshFix = fix != null && fix.ts != lastFixTs

        // ---- Ініціалізація / повторна ініціалізація ----
        val speedOnly = settings.value.gpsSpeedOnly
        if (ga.trusted && fix != null && freshFix) {
            val f = frame
            // У тесті «лише швидкість» GPS задає тільки стартову точку, далі позиція рахується без нього
            val needInit = !pf.initialized || f == null || (!speedOnly &&
                pf.estimate().spreadM > 250 ||
                Geo.distance(f.toGeo(pf.estimate().pos), fix.position) > 300)
            if (needInit) {
                val nf = LocalFrame(fix.position)
                frame = nf
                pf.init(nf.toLocal(fix.position), max(fix.accuracyM, 5.0), fix.bearingDeg, if (fix.bearingDeg != null) 10.0 else 180.0)
                log.i(LogCat.NAV, "Позицію ініціалізовано за GNSS (±${fix.accuracyM.toInt()} м)")
            }
        } else if (!pf.initialized) {
            val est = rs?.estimate
            if (est != null) {
                val nf = LocalFrame(est)
                frame = nf
                pf.init(nf.toLocal(est), max(rs.estimateAccuracyM ?: 2000.0, 300.0), null)
                log.i(LogCat.NAV, "Холодний старт за вишками (±${(rs.estimateAccuracyM ?: 2000.0).toInt()} м)")
            }
        }
        val f = frame
        if (!pf.initialized || f == null) {
            publish(now, null, ms, ga, q, rs, vs, 0.0)
            return
        }

        // ---- Прогноз ----
        val gnssSpeed = if (ga.trusted && fix != null && now - fix.ts < 2000) fix.speedMps else null
        val speed: Double
        val speedSigma: Double
        when {
            ms.speedMps != null -> {
                speed = ms.speedMps
                speedSigma = if (ms.speedSource == "КАМЕРА") 1.5 else 0.3
            }
            gnssSpeed != null -> {
                speed = gnssSpeed; speedSigma = 0.7
            }
            else -> {
                lastSpeed *= 0.995
                speed = lastSpeed; speedSigma = 2.5
            }
        }
        lastSpeed = speed
        val yawSigma = when (ms.yawSource) {
            "ГІРОСКОП" -> 0.01
            "КЕРМО" -> 0.03
            "КАМЕРА" -> 0.06
            else -> 0.1
        }
        pf.predict(dt, speed, speedSigma, ms.yawRateRad, yawSigma)

        // ---- Корекція GNSS ----
        if (ga.trusted && fix != null && freshFix) {
            if (!speedOnly) {
                pf.updateGaussian(f.toLocal(fix.position), max(fix.accuracyM, 4.0))
                fix.bearingDeg?.let { if (speed > 3) pf.updateHeading(it, 12.0) }
            }
            fix.speedMps?.let { motion.onReferenceSpeed(it) }
            lastTrustedTs = now
            if (now < manualUntil && now - manualUntil > -9 * 60_000L) manualUntil = 0 // GNSS довірений — ручна точка не потрібна
        }
        if (freshFix && fix != null) lastFixTs = fix.ts
        if (ms.speedSource == "CAN" || ms.speedSource == "OBD") ms.speedMps?.let { motion.onReferenceSpeed(it) }

        // ---- Вишки, коли супутників немає довго ----
        val est0 = pf.estimate()
        if (!ga.trusted && rs?.estimate != null && now - lastTrustedTs > 120_000 && est0.spreadM > 400 && now > manualUntil) {
            pf.updateGaussian(f.toLocal(rs.estimate), max(rs.estimateAccuracyM ?: 1500.0, 800.0))
        }

        // ---- Map matching / бездоріжжя ----
        val estPos = f.toGeo(est0.pos)
        matcher.refresh(estPos, f)
        val match = matcher.nearest(est0.pos, est0.headingDeg)
        currentEdge = match?.edge
        if (settings.value.walkMode) syncWalkMode() else { if (walkActive) syncWalkMode(); updateOffroad(now, match, vs, ga.trusted) }
        if (!offroad && !walkActive && matcher.hasRoads() && speed > 1.0) {
            val baro = ms.baroRelAltM
            val elevated = baro?.let { if (it > 3.5) true else if (it < 1.0) false else null }
            val sigma = if (ga.trusted) 8.0 else 5.0
            pf.updateWith { x, y, h -> matcher.likelihood(x, y, h, sigma, elevated) }
        }
        pf.resampleIfNeeded()
        val est = pf.estimate()

        // Перенесення початку системи координат
        if (est.pos.length() > 30_000) {
            val newOrigin = f.toGeo(est.pos)
            val nf = LocalFrame(newOrigin)
            val off = f.toLocal(newOrigin)
            pf.translate(-off.x, -off.y)
            frame = nf
        }
        val pos = (frame ?: f).toGeo(if (est.pos.length() > 30_000) ua.offlineautonav.core.Vec2(0.0, 0.0) else est.pos)
        // На стоянці / повільно: курс із компаса (якщо є і свіжий), інакше — останній відомий
        val compass = phoneImuCompass()
        val heading = when {
            speed < 1.5 && compass != null -> compass
            speed < 1.0 && _state.value.position != null -> _state.value.position!!.headingDeg
            else -> est.headingDeg
        }
        if (speed < 1.5 && compass != null) pf.updateHeading(compass, 30.0)
        if (now - lastDeclUpdate > 600_000) {
            lastDeclUpdate = now
            runCatching {
                motion.phoneImu.declinationDeg = android.hardware.GeomagneticField(pos.lat.toFloat(), pos.lon.toFloat(), 0f, now).declination.toDouble()
            }
        }
        confident = est.spreadM < 200 && (now - lastTrustedTs < 600_000 || now < manualUntil)

        if (breadcrumbs.recording) breadcrumbs.add(pos)

        // ---- Ліміти та радари ----
        val lr = if (walkActive) ua.offlineautonav.nav.LimitRadarState() else speedManager.update(pos, heading, speed * 3.6, currentEdge, vs.lastSpeedSign, vs.lastSpeedSignTs, offroad)

        // ---- Ведення по маршруту ----
        val gs = guidance.update(pos, speed)
        if (gs != null) handleGuidance(gs, pos)

        // ---- РЕБ: голосові події ----
        if (ga.verdict != lastVerdict) {
            if (ga.verdict == GnssVerdict.SPOOFED) voice.say("reb", context.getString(R.string.tts_reb), urgent = true)
            if (ga.verdict == GnssVerdict.CLEAN && (lastVerdict == GnssVerdict.QUARANTINE || lastVerdict == GnssVerdict.SPOOFED))
                voice.say("reb_clear", context.getString(R.string.tts_reb_clear))
            lastVerdict = ga.verdict
        }

        val accuracy = max(est.spreadM, if (ga.trusted && fix != null) fix.accuracyM else 0.0)
        val navPos = NavPosition(pos, heading, speed, accuracy, now)

        // ---- Mock Location ----
        if (mock.state.value == MockState.ACTIVE && now - lastPublish >= 200) {
            mock.publish(pos.lat, pos.lon, accuracy.toFloat().coerceIn(3f, 500f), speed.toFloat(), heading.toFloat(), fix?.altitudeM)
        }
        saveLastPosition()
        publish(now, navPos, ms, ga, q, rs, vs, speed, lr, gs)
    }

    private var walkActive = false

    /** Увімкнення / вимкнення пішого режиму: безперервний запис треку прогулянки та збереження його в БД. */
    private fun syncWalkMode() {
        val want = settings.value.walkMode
        if (want == walkActive) return
        walkActive = want
        router.walk = want
        if (want) {
            if (offroad) { offroad = false; breadcrumbs.finish() }
            breadcrumbs.start()
            log.i(LogCat.NAV, "Піший режим: запис треку прогулянки")
        } else {
            val trail = breadcrumbs.finish()
            val len = Geo.polylineLength(trail)
            if (len > 50) {
                val name = "Прогулянка ${java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale("uk")).format(java.util.Date())}"
                userDb.saveOffroadTrack(name, trail)
                log.i(LogCat.LEARN, "Збережено трек прогулянки: ${len.toInt()} м, ${trail.size} точок")
            }
        }
    }

    private fun updateOffroad(now: Long, match: RoadMatch?, vs: VisionState, trusted: Boolean) {
        val hasRegions = regions.installed.value.isNotEmpty()
        val farFromRoad = hasRegions && (match == null || match.distanceM > 30) && (trusted || confident)
        val unpavedRoad = match != null && match.distanceM < 20 && match.edge.unpaved
        val visual = vs.active && vs.unpavedScore > 0.62f
        val candidate = farFromRoad || unpavedRoad || (visual && (match == null || !isMajor(match.edge)))
        if (candidate) {
            onCandidateSince = 0
            if (offCandidateSince == 0L) offCandidateSince = now
            if (!offroad && now - offCandidateSince > 6000) {
                offroad = true
                breadcrumbs.start()
                voice.say("offroad", context.getString(R.string.tts_offroad))
                log.i(LogCat.NAV, "З'їзд на ґрунт: запис сліду (" +
                    listOfNotNull(if (farFromRoad) "поза графом" else null, if (unpavedRoad) "ґрунтова дорога" else null, if (visual) "камера" else null).joinToString() + ")")
            }
        } else {
            offCandidateSince = 0
            if (onCandidateSince == 0L) onCandidateSince = now
            if (offroad && now - onCandidateSince > 8000) {
                offroad = false
                val trail = breadcrumbs.finish()
                val len = Geo.polylineLength(trail)
                if (settings.value.recordOffroad && len > 100) {
                    val name = "Ґрунтовка ${java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale("uk")).format(java.util.Date())}"
                    userDb.saveOffroadTrack(name, trail)
                    log.i(LogCat.LEARN, "Збережено ґрунтовий трек: ${len.toInt()} м, ${trail.size} точок")
                } else {
                    log.i(LogCat.NAV, "Повернення на асфальт (слід ${len.toInt()} м)")
                }
            }
        }
    }

    private fun isMajor(e: RoadEdge) = e.highway in setOf("motorway", "trunk", "primary", "secondary", "motorway_link", "trunk_link", "primary_link")

    private fun handleGuidance(gs: GuidanceState, pos: LatLon) {
        val next = gs.next
        if (gs.arrived) {
            voice.say("arrive", context.getString(R.string.tts_arrive))
            log.i(LogCat.NAV, "Прибуття")
            guidance.clear()
            return
        }
        if (next != null && next.type != ManeuverType.ARRIVE) {
            val d = gs.distanceToNextM
            for (th in intArrayOf(500, 200, 50)) {
                if (d <= th && d > th * 0.4 && guidance.shouldAnnounce(next, th)) {
                    val dist = (d / 10).toInt() * 10
                    val (key, res) = when (next.type) {
                        ManeuverType.LEFT, ManeuverType.SHARP_LEFT -> "turn_left" to R.string.tts_turn_left
                        ManeuverType.RIGHT, ManeuverType.SHARP_RIGHT -> "turn_right" to R.string.tts_turn_right
                        ManeuverType.SLIGHT_LEFT -> "slight_left" to R.string.tts_slight_left
                        ManeuverType.SLIGHT_RIGHT -> "slight_right" to R.string.tts_slight_right
                        ManeuverType.UTURN -> "uturn" to R.string.tts_uturn
                        else -> "turn" to R.string.tts_turn_right
                    }
                    voice.say(key, context.getString(res, dist.coerceAtLeast(10)) + (next.street?.let { ", $it" } ?: ""))
                    break
                }
            }
        }
        if (gs.offRoute && gs.mode == RouteMode.ADDRESS && System.currentTimeMillis() - lastReroute > 15_000) {
            lastReroute = System.currentTimeMillis()
            guidance.destination?.let { dest ->
                log.i(LogCat.NAV, "Сходження з маршруту — перебудова")
                routeTo(dest, reroute = true)
            }
        }
    }

    private fun publish(
        now: Long, pos: NavPosition?, ms: MotionState, ga: GnssAssessment, q: GnssQuality, rs: RadioSnapshot?, vs: VisionState,
        speed: Double, lr: LimitRadarState = _state.value.limitRadar, gs: GuidanceState? = null
    ) {
        val sources = NavigationSourceState(
            manual = now < manualUntil,
            gpsActive = ga.trusted,
            gpsCompanion = when {
                ms.speedSource == "CAN" || ms.speedSource == "OBD" -> "CAN"
                ms.yawSource == "ГІРОСКОП" -> "ГІРОСКОП"
                else -> null
            },
            inertial = !ga.trusted && pos != null && (ms.speedSource != null || ms.yawSource != null),
            camera = vs.active && vs.fps > 2f,
            ground = offroad,
            towers = rs != null && rs.cells.isNotEmpty() && rs.estimate != null,
            rebBlocked = ga.verdict == GnssVerdict.SPOOFED || ga.verdict == GnssVerdict.QUARANTINE,
            jamming = ga.verdict == GnssVerdict.JAMMED
        )
        _state.value = NavState(
            position = pos,
            sources = sources,
            speedKmh = speed * 3.6,
            limitRadar = lr,
            guidance = gs,
            routePoints = if (guidance.active) guidance.points.map { it.pos } else emptyList(),
            ahead = if (guidance.active) guidance.aheadPolyline() else emptyList(),
            offroad = offroad,
            trail = if (breadcrumbs.recording) breadcrumbs.snapshot() else emptyList(),
            gnss = ga,
            gnssQuality = q,
            motion = ms,
            radio = rs,
            mock = mock.state.value,
            roadName = currentEdge?.name,
            routing = routing,
            unpavedScore = vs.unpavedScore,
            speedOnlyTest = settings.value.gpsSpeedOnly,
            testDeviationM = if (settings.value.gpsSpeedOnly && pos != null && ga.trusted) ga.fix?.let { Geo.distance(pos.pos, it.position) } else null
        )
    }

    // ======================= Дії користувача =======================

    /** «Я ТУТ»: ручна прив'язка позиції. */
    fun setManualPosition(p: LatLon) {
        val nf = LocalFrame(p)
        frame = nf
        val heading = _state.value.position?.headingDeg
        pf.init(nf.toLocal(p), 15.0, heading, if (heading != null) 25.0 else 180.0)
        manualUntil = System.currentTimeMillis() + 10 * 60_000L
        confident = true
        log.i(LogCat.NAV, "Ручна точка «Я тут»: ${"%.5f".format(p.lat)}, ${"%.5f".format(p.lon)}")
    }

    fun routeTo(dest: LatLon, reroute: Boolean = false) {
        val from = _state.value.position?.pos ?: return
        routing = true
        scope.launch {
            val r = try {
                router.route(from, dest)
            } catch (t: Throwable) {
                log.e(LogCat.NAV, "Маршрутизатор", t); null
            }
            routing = false
            if (r == null) {
                log.w(LogCat.NAV, "Маршрут не знайдено")
                return@launch
            }
            guidance.setRoute(r.points, RouteMode.ADDRESS, dest)
            log.i(LogCat.NAV, "Маршрут: ${(r.lengthM / 1000).let { "%.1f".format(it) }} км, ~${(r.timeSec / 60).toInt()} хв (вузлів ${r.expanded})")
            if (reroute) voice.say("reroute", context.getString(R.string.tts_reroute))
        }
    }

    /** «НАЗАД ПО СЛІДУ»: зворотний маршрут по поточному / останньому сліду або останньому збереженому треку. */
    fun backByTrack(): Boolean {
        var trail = breadcrumbs.reversedTrail()
        if (trail.size < 2) trail = userDb.lastTrack()?.points?.reversed() ?: emptyList()
        if (trail.size < 2) return false
        // Почати з найближчої точки сліду
        val pos = _state.value.position?.pos
        val startIdx = if (pos != null) trail.indices.minByOrNull { Geo.distance(trail[it], pos) } ?: 0 else 0
        val pts = trail.drop(startIdx).map { RoutePoint(it, null) }
        if (pts.size < 2) return false
        guidance.setRoute(pts, RouteMode.BACK_BY_TRACK, pts.last().pos)
        log.i(LogCat.NAV, "Назад по сліду: ${Geo.polylineLength(pts.map { it.pos }).toInt()} м")
        return true
    }

    fun stopRoute() {
        guidance.clear()
    }

    fun startMock(): MockState = mock.start()
    fun stopMock() = mock.stop()

    private fun saveLastPosition(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastSave < 30_000) return
        val p = _state.value.position ?: return
        if (!confident) return
        lastSave = now
        prefs.edit().putFloat("lat", p.pos.lat.toFloat()).putFloat("lon", p.pos.lon.toFloat())
            .putFloat("heading", p.headingDeg.toFloat()).putLong("ts", now).apply()
    }

    private fun restoreLastPosition() {
        if (!prefs.contains("lat")) return
        val p = LatLon(prefs.getFloat("lat", 0f).toDouble(), prefs.getFloat("lon", 0f).toDouble())
        val nf = LocalFrame(p)
        frame = nf
        val age = System.currentTimeMillis() - prefs.getLong("ts", 0)
        // Авто зазвичай вмикається там, де його вимкнули: невелика невизначеність
        val sigma = if (age < 12 * 3600_000L) 80.0 else 400.0
        pf.init(nf.toLocal(p), sigma, prefs.getFloat("heading", 0f).toDouble(), 90.0)
        log.i(LogCat.NAV, "Відновлено останню позицію (±${sigma.toInt()} м)")
    }

    fun onProfileChanged() {
        pf.resize(profileProvider().particleCount)
        restoreLastPosition()
    }
}
