package ua.offlineautonav.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ua.offlineautonav.R
import ua.offlineautonav.Services
import ua.offlineautonav.core.AppSettings
import ua.offlineautonav.core.CameraSource
import ua.offlineautonav.core.DeviceMode
import ua.offlineautonav.core.LogCat
import ua.offlineautonav.core.MotionSourceType
import ua.offlineautonav.core.ThemeMode
import ua.offlineautonav.data.AutoSyncWorker
import ua.offlineautonav.loc.NavState
import ua.offlineautonav.sensors.GnssVerdict
import ua.offlineautonav.sensors.LinkState
import ua.offlineautonav.ui.theme.LocalNav
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Екран «Аналітика»: джерела, профіль пристрою/камер, самонавчання та міграція знань. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AnalyticsScreen(s: Services, nav: NavState, settings: AppSettings, locationGranted: Boolean, onRequestPermissions: () -> Unit) {
    var showLogs by remember { mutableStateOf(false) }
    BoxWithConstraints(Modifier.fillMaxSize().padding(8.dp)) {
        val wide = maxWidth > 900.dp
        val medium = maxWidth > 600.dp
        val scroll = rememberScrollState()
        if (wide) {
            Row(Modifier.fillMaxSize().verticalScroll(scroll), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SourcesCard(s, nav, Modifier.weight(1f)) { showLogs = true }
                ProfileCard(s, nav, settings, Modifier.weight(1f))
                LearningCard(s, settings, Modifier.weight(1f))
            }
        } else if (medium) {
            Column(Modifier.fillMaxSize().verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SourcesCard(s, nav, Modifier.weight(1f)) { showLogs = true }
                    LearningCard(s, settings, Modifier.weight(1f))
                }
                ProfileCard(s, nav, settings, Modifier.fillMaxWidth())
            }
        } else {
            Column(Modifier.fillMaxSize().verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SourcesCard(s, nav, Modifier.fillMaxWidth()) { showLogs = true }
                ProfileCard(s, nav, settings, Modifier.fillMaxWidth())
                LearningCard(s, settings, Modifier.fillMaxWidth())
            }
        }
        if (!locationGranted) {
            Box(Modifier.padding(8.dp)) {
 BigButton("Надати дозволи (геолокація, камера)", Modifier.fillMaxWidth(), color = LocalNav.current.orange.copy(alpha = 0.25f)) { onRequestPermissions() }
            }
        }
    }
    if (showLogs) LogsDialog(s) { showLogs = false }
}

@Composable
private fun SourcesCard(s: Services, nav: NavState, modifier: Modifier, onLogs: () -> Unit) {
    val c = LocalNav.current
    val vision by s.vision.state.collectAsStateWithLifecycle()
    val q = nav.gnssQuality
    val ga = nav.gnss
    NavCard(stringResource(R.string.card_sources), modifier) {
        val gpsState = when (ga.verdict) {
            GnssVerdict.CLEAN -> stringResource(R.string.src_gps_clean)
            GnssVerdict.SPOOFED -> "СПУФІНГ"
            GnssVerdict.QUARANTINE -> "карантин ${ga.quarantineLeftSec} с"
            GnssVerdict.JAMMED -> "ГЛУШІННЯ"
            GnssVerdict.NO_SIGNAL -> "немає сигналу"
        } + if (q.dualFrequency) " · " + stringResource(R.string.src_gps_dual) else ""
        StatusBar(
            stringResource(R.string.src_gps, q.satsUsed, q.satsVisible, gpsState),
            (q.satsUsed / 16f).coerceAtMost(1f),
            when (ga.verdict) { GnssVerdict.CLEAN -> c.green; GnssVerdict.SPOOFED, GnssVerdict.QUARANTINE -> c.orange; else -> c.yellow }
        )
        if (q.meanCn0 > 0) Text("C/N0 ${"%.0f".format(q.meanCn0)} дБГц (σ ${"%.1f".format(q.cn0StdDev)})" + (q.agcDb?.let { " · AGC ${"%.1f".format(it)}" } ?: "") + " · " + q.constellations.joinToString(), color = c.sub, fontSize = 12.sp)
        if (ga.reasons.isNotEmpty()) Text("РЕБ: " + ga.reasons.joinToString("; "), color = c.orange, fontSize = 12.sp)

        val m = nav.motion
        val motionLabel = buildString {
            append(m.canName ?: "CANBUS")
            append(" / ")
            append(m.imuName ?: "Гіроскоп")
        }
        val motionDetail = listOfNotNull(
            m.speedMps?.let { "${(it * 3.6).toInt()} км/год (${m.speedSource})" },
            m.steeringDeg?.let { "кермо ${"%.1f".format(it)}°" },
            m.yawRateRad?.let { "рискання ${"%.1f".format(Math.toDegrees(it))}°/с (${m.yawSource})" },
            m.baroRelAltM?.let { "баро ${"%+.1f".format(it)} м" }
        ).joinToString(", ").ifEmpty { "немає даних" }
        StatusBar(
            stringResource(R.string.src_motion, motionLabel, motionDetail),
            when { m.speedSource == "CAN" || m.speedSource == "OBD" -> 1f; m.yawSource != null -> 0.7f; m.canLink == LinkState.SEARCHING -> 0.25f; else -> 0.05f },
            c.blue
        )
        StatusBar(stringResource(R.string.src_camera, vision.fps), (vision.fps / 30f).coerceAtMost(1f), c.cyan)
        if (vision.active) Text(
            "Ґрунт: ${(vision.unpavedScore * 100).toInt()}% · потік ${(vision.flowConfidence * 100).toInt()}% · модель AI: ${if (vision.detectorLoaded) "так" else "ні"}" +
                (vision.lastOcrSettlement?.let { " · OCR: $it" } ?: ""),
            color = c.sub, fontSize = 12.sp
        )
        val r = nav.radio
        StatusBar(
            stringResource(R.string.src_towers, r?.servingMcc?.toString() ?: "—", r?.cells?.size ?: 0),
            ((r?.cells?.size ?: 0) / 6f).coerceAtMost(1f), c.gray
        )
        // Компас і акселерометр смартфона
        val compass by s.phoneImu.compassDeg.collectAsStateWithLifecycle()
        val accel by s.phoneImu.accelMps2.collectAsStateWithLifecycle()
        val compassText = compass?.let { "${it.toInt()}° " + compassDir(it) } ?: if (s.phoneImu.hasCompass) "очікування…" else "немає датчика"
        StatusBar("${stringResource(R.string.src_compass)}: $compassText", if (compass != null) 1f else 0.05f, c.lime)
        StatusBar(
            "${stringResource(R.string.src_accel)}: " + (accel?.let { "%.2f м/с²".format(it) } ?: "немає даних"),
            accel?.let { (it / 3.0).toFloat().coerceIn(0.08f, 1f) } ?: 0.02f, c.blue
        )
        nav.position?.let {
            Text("Позиція ±${it.accuracyM.toInt()} м · курс ${it.headingDeg.toInt()}°" + (nav.roadName?.let { n -> " · $n" } ?: ""), color = c.sub, fontSize = 12.sp)
        }
        BigButton(stringResource(R.string.btn_logs), Modifier.fillMaxWidth(), icon = NavIcons.Document) { onLogs() }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@SuppressLint("BatteryLife")
@Composable
private fun ProfileCard(s: Services, nav: NavState, settings: AppSettings, modifier: Modifier) {
    val c = LocalNav.current
    val context = LocalContext.current
    var teyesDialog by remember { mutableStateOf(false) }
    var elmDialog by remember { mutableStateOf(false) }
    NavCard(stringResource(R.string.card_profile), modifier) {
        Text(s.profile.description, color = c.sub, fontSize = 12.sp)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((mode, label) in listOf(
                DeviceMode.AUTO to stringResource(R.string.profile_auto),
                DeviceMode.PHONE to stringResource(R.string.profile_phone),
                DeviceMode.HEADUNIT to stringResource(R.string.profile_headunit)
            )) {
                SelectTile(label, settings.deviceMode == mode, Modifier.width(150.dp).heightIn(min = 56.dp), icon = if (mode == DeviceMode.PHONE) NavIcons.Phone else if (mode == DeviceMode.HEADUNIT) NavIcons.Car else NavIcons.Compass) {
                    s.settings.update { it.copy(deviceMode = mode) }
                    s.refreshProfile()
                }
            }
        }
        Text("Джерела руху", color = c.text, fontSize = 14.sp)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val m = nav.motion
            val items = listOf(
                MotionSourceType.TEYES_CAN to (stringResource(R.string.motion_teyes) + linkMark(s.teyes.state.value)),
                MotionSourceType.ELM327 to (stringResource(R.string.motion_elm) + linkMark(s.elm.state.value)),
                MotionSourceType.USB_CAN to (stringResource(R.string.motion_usbcan) + linkMark(s.usbCan.state.value)),
                MotionSourceType.USB_IMU to (stringResource(R.string.motion_usbimu) + linkMark(s.usbImu.state.value)),
                MotionSourceType.PHONE_IMU to (stringResource(R.string.motion_phone_imu) + linkMark(s.phoneImu.state.value)),
                MotionSourceType.VISION to stringResource(R.string.motion_vision)
            )
            for ((type, label) in items) {
                val ic = when (type) {
                    MotionSourceType.TEYES_CAN -> NavIcons.Car; MotionSourceType.ELM327 -> NavIcons.Engine
                    MotionSourceType.USB_CAN, MotionSourceType.USB_IMU -> NavIcons.Usb; MotionSourceType.PHONE_IMU -> NavIcons.Phone
                    MotionSourceType.VISION -> NavIcons.Eye
                }
                SelectTile(label, type in settings.motionSources, Modifier.width(150.dp).heightIn(min = 90.dp), accent = c.green, icon = ic) {
                    s.settings.update {
                        it.copy(motionSources = if (type in it.motionSources) it.motionSources - type else it.motionSources + type)
                    }
                    s.motion.restart()
                }
            }
            m.hashCode()
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BigButton(stringResource(R.string.teyes_settings), Modifier.weight(1f), height = 46.dp, fontSize = 13.sp) { teyesDialog = true }
            BigButton(stringResource(R.string.elm_device), Modifier.weight(1f), height = 46.dp, fontSize = 13.sp) { elmDialog = true }
        }
        Text("Камера", color = c.text, fontSize = 14.sp)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((src, label) in listOf(
                CameraSource.MAIN to stringResource(R.string.camera_main),
                CameraSource.EXTERNAL to stringResource(R.string.camera_external),
                CameraSource.OFF to stringResource(R.string.camera_off)
            )) {
                SelectTile(label, settings.cameraSource == src, Modifier.width(150.dp).heightIn(min = 90.dp), icon = if (src == CameraSource.EXTERNAL) NavIcons.Usb else if (src == CameraSource.OFF) NavIcons.Close else NavIcons.Videocam) {
                    s.settings.update { it.copy(cameraSource = src) }
                }
            }
        }
        Text(stringResource(R.string.theme_label), color = c.text, fontSize = 14.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((t, label) in listOf(ThemeMode.AUTO to stringResource(R.string.theme_auto), ThemeMode.DARK to stringResource(R.string.theme_dark), ThemeMode.LIGHT to stringResource(R.string.theme_light))) {
                SelectTile(label, settings.theme == t, Modifier.weight(1f)) { s.settings.update { it.copy(theme = t) } }
            }
        }
        Text(stringResource(R.string.ar_settings), color = c.text, fontSize = 14.sp)
        Text(stringResource(R.string.ar_horizon, (settings.arHorizon * 100).toInt()), color = c.sub, fontSize = 12.sp)
        Slider(settings.arHorizon, { v -> s.settings.update { it.copy(arHorizon = v) } }, valueRange = 0.15f..0.85f, colors = SliderDefaults.colors(thumbColor = c.cyan, activeTrackColor = c.cyan))
        Text(stringResource(R.string.ar_fov, settings.arFovDeg.toInt()), color = c.sub, fontSize = 12.sp)
        Slider(settings.arFovDeg, { v -> s.settings.update { it.copy(arFovDeg = v) } }, valueRange = 40f..140f, colors = SliderDefaults.colors(thumbColor = c.cyan, activeTrackColor = c.cyan))
        Text(stringResource(R.string.ar_height, settings.cameraHeightM), color = c.sub, fontSize = 12.sp)
        Slider(settings.cameraHeightM, { v -> s.settings.update { it.copy(cameraHeightM = v) } }, valueRange = 0.8f..2.2f, colors = SliderDefaults.colors(thumbColor = c.cyan, activeTrackColor = c.cyan))
        BigButton(stringResource(R.string.battery_opt), Modifier.fillMaxWidth(), height = 46.dp, fontSize = 13.sp) {
            val pm = context.getSystemService(PowerManager::class.java)
            if (pm != null && !pm.isIgnoringBatteryOptimizations(context.packageName)) {
                runCatching {
                    context.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}")))
                }
            } else Toast.makeText(context, "Оптимізацію вже вимкнено", Toast.LENGTH_SHORT).show()
        }
    }

    if (teyesDialog) {
        var action by remember { mutableStateOf(settings.teyesAction) }
        var sk by remember { mutableStateOf(settings.teyesSpeedKey) }
        var stk by remember { mutableStateOf(settings.teyesSteerKey) }
        AlertDialog(
            onDismissRequest = { teyesDialog = false },
            title = { Text(stringResource(R.string.teyes_settings)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Отримані ключі broadcast записуються в журнал (категорія CAN).", fontSize = 12.sp)
                    OutlinedTextField(action, { action = it }, label = { Text(stringResource(R.string.teyes_action)) }, singleLine = true)
                    OutlinedTextField(sk, { sk = it }, label = { Text(stringResource(R.string.teyes_speed_key)) }, singleLine = true)
                    OutlinedTextField(stk, { stk = it }, label = { Text(stringResource(R.string.teyes_steer_key)) }, singleLine = true)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    s.settings.update { it.copy(teyesAction = action.trim(), teyesSpeedKey = sk.trim(), teyesSteerKey = stk.trim()) }
                    s.motion.restart()
                    teyesDialog = false
                }) { Text(stringResource(R.string.ok)) }
            },
            dismissButton = { TextButton(onClick = { teyesDialog = false }) { Text(stringResource(R.string.cancel)) } }
        )
    }
    if (elmDialog) {
        val devices = remember { s.elm.pairedDevices() }
        AlertDialog(
            onDismissRequest = { elmDialog = false },
            title = { Text(stringResource(R.string.elm_device)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SelectTile(stringResource(R.string.elm_none), settings.elmAddress.isEmpty(), Modifier.fillMaxWidth()) {
                        s.settings.update { it.copy(elmAddress = "") }
                    }
                    for ((name, addr) in devices) {
                        SelectTile("$name\n$addr", settings.elmAddress == addr, Modifier.fillMaxWidth()) {
                            s.settings.update { it.copy(elmAddress = addr) }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { elmDialog = false; s.elm.stop(); s.elm.start() }) { Text(stringResource(R.string.ok)) }
            }
        )
    }
}

private fun compassDir(d: Double): String =
    listOf("Пн", "ПнСх", "Сх", "ПдСх", "Пд", "ПдЗх", "Зх", "ПнЗх")[(((d + 22.5) % 360) / 45).toInt().coerceIn(0, 7)]

private fun linkMark(l: LinkState) = when (l) {
    LinkState.CONNECTED -> " ●"
    LinkState.SEARCHING -> " …"
    LinkState.ERROR -> " ✕"
    LinkState.OFF -> ""
}

@Composable
private fun LearningCard(s: Services, settings: AppSettings, modifier: Modifier) {
    val c = LocalNav.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var counts by remember { mutableStateOf(intArrayOf(0, 0, 0, 0)) }
    LaunchedEffect(Unit) { counts = withContext(Dispatchers.IO) { s.userDb.counts() } }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openOutputStream(uri)?.use { s.knowledge.export(it) } ?: error("Не вдалося відкрити файл") }
            }
            r.onSuccess { Toast.makeText(context, context.getString(R.string.export_done, it), Toast.LENGTH_LONG).show() }
                .onFailure { Toast.makeText(context, it.message ?: "", Toast.LENGTH_LONG).show() }
        }
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { s.importer.import(uri) } }
            counts = withContext(Dispatchers.IO) { s.userDb.counts() }
            r.onSuccess { Toast.makeText(context, context.getString(R.string.db_import_ok, it), Toast.LENGTH_LONG).show() }
                .onFailure { Toast.makeText(context, context.getString(R.string.db_import_failed, it.message ?: ""), Toast.LENGTH_LONG).show() }
        }
    }

    NavCard(stringResource(R.string.card_learning), modifier) {
        ToggleRow(stringResource(R.string.toggle_walk), checked = settings.walkMode) { on -> s.settings.update { it.copy(walkMode = on) } }
        ToggleRow(stringResource(R.string.toggle_gps_speed_only), checked = settings.gpsSpeedOnly) { on -> s.settings.update { it.copy(gpsSpeedOnly = on) } }
        ToggleRow(stringResource(R.string.toggle_autosync), checked = settings.autoSyncWifi) { on ->
            s.settings.update { it.copy(autoSyncWifi = on) }
            if (on) AutoSyncWorker.schedule(context, wifiOnly = true) else AutoSyncWorker.cancel(context)
        }
        ToggleRow(stringResource(R.string.toggle_cctv), checked = settings.showCctv) { on -> s.settings.update { it.copy(showCctv = on) } }
        ToggleRow(stringResource(R.string.toggle_tolerance), checked = settings.toleranceOn) { on -> s.settings.update { it.copy(toleranceOn = on) } }
        ToggleRow(stringResource(R.string.toggle_offroad), checked = settings.recordOffroad) { on -> s.settings.update { it.copy(recordOffroad = on) } }
        ToggleRow(
            stringResource(R.string.toggle_voice),
            subtitle = if (!s.voice.ukrainianAvailable) "український TTS не знайдено — записи/сигнали" else null,
            checked = settings.voiceOn
        ) { on -> s.settings.update { it.copy(voiceOn = on) } }
        Text(stringResource(R.string.db_learned_stats, counts[0], counts[1], counts[2], counts[3]), color = c.cyan, fontSize = 13.sp)
        BigButton(stringResource(R.string.btn_export_knowledge), Modifier.fillMaxWidth(), icon = NavIcons.Export) {
            exportLauncher.launch(s.knowledge.suggestedFileName())
        }
        BigButton(stringResource(R.string.btn_import_knowledge), Modifier.fillMaxWidth()) {
            importLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
        }
    }
}

@Composable
private fun LogsDialog(s: Services, onClose: () -> Unit) {
    val c = LocalNav.current
    val context = LocalContext.current
    val entries by s.log.recent.collectAsStateWithLifecycle()
    var filter by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val fmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }

    fun share(csv: Boolean) {
        scope.launch {
            val file = withContext(Dispatchers.IO) { s.log.export(csv) }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = if (csv) "text/csv" else "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            runCatching { context.startActivity(Intent.createChooser(send, file.name)) }
            Toast.makeText(context, file.absolutePath, Toast.LENGTH_LONG).show()
        }
    }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.logs_title)) },
        text = {
            Column(Modifier.fillMaxWidth()) {
                androidx.compose.foundation.lazy.LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    item { SelectTile(stringResource(R.string.logs_filter_all), filter == null) { filter = null } }
                    items(LogCat.all) { cat -> SelectTile(cat, filter == cat) { filter = cat } }
                }
                VSpace(8.dp)
                val logsHeight = (androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp * 0.45f).dp
                    .coerceIn(120.dp, 380.dp)
                LazyColumn(Modifier.fillMaxWidth().height(logsHeight).background(c.bg)) {
                    items(entries.filter { filter == null || it.category == filter }.take(800)) { e ->
                        val col = when (e.level) { "E" -> c.red; "W" -> c.orange; else -> c.text }
                        Text(
                            "${fmt.format(Date(e.ts))} ${e.category}: ${e.message}",
                            color = col, fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                        )
                    }
                }
            }
        },
        confirmButton = {
            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                TextButton(onClick = { share(true) }) { Text(stringResource(R.string.logs_export_csv)) }
                TextButton(onClick = { share(false) }) { Text(stringResource(R.string.logs_export_txt)) }
                TextButton(onClick = { s.log.clear() }) { Text(stringResource(R.string.logs_clear)) }
                TextButton(onClick = onClose) { Text(stringResource(R.string.close)) }
            }
        }
    )
}
