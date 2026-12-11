package ua.offlineautonav.ui

import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ua.offlineautonav.R
import ua.offlineautonav.Services
import ua.offlineautonav.core.AppSettings
import ua.offlineautonav.core.CameraSource
import ua.offlineautonav.core.LatLon
import ua.offlineautonav.data.OffroadTrack
import ua.offlineautonav.loc.NavState
import ua.offlineautonav.nav.ManeuverType
import ua.offlineautonav.nav.MockState
import ua.offlineautonav.nav.RouteMode
import ua.offlineautonav.ui.theme.LocalNav

/** Екран «Карта»: Split-Screen камера з AR + офлайн-карта (50/50 альбом, 45/55 портрет). */
@Composable
fun MapScreen(s: Services, nav: NavState, settings: AppSettings, cameraGranted: Boolean, controller: MapController, onOpenSearch: () -> Unit = {}) {
    BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = 8.dp)) {
        val landscape = maxWidth > maxHeight
        val showCamera = settings.cameraSource != CameraSource.OFF && !settings.walkMode
        if (landscape) {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (showCamera) CameraPane(s, nav, settings, cameraGranted, Modifier.weight(1f).fillMaxSize())
                MapPane(s, nav, settings, controller, Modifier.weight(1f).fillMaxSize(), onOpenSearch)
            }
        } else {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (showCamera) CameraPane(s, nav, settings, cameraGranted, Modifier.weight(0.45f).fillMaxWidth())
                MapPane(s, nav, settings, controller, Modifier.weight(0.55f).fillMaxWidth(), onOpenSearch)
            }
        }
    }
}

@Composable
private fun CameraPane(s: Services, nav: NavState, settings: AppSettings, cameraGranted: Boolean, modifier: Modifier) {
    val c = LocalNav.current
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val vision by s.vision.state.collectAsStateWithLifecycle()
    var calibrating by remember { mutableStateOf(false) }
    var limitDialog by remember { mutableStateOf(false) }
    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }
    DisposableEffect(cameraGranted, settings.cameraSource) {
        if (cameraGranted) s.vision.bind(owner, previewView)
        onDispose { s.vision.unbind() }
    }

    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(
            Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(androidx.compose.ui.graphics.Color.Black)
        ) {
            if (cameraGranted) {
                AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
                DetectionOverlay(
                    modifier = Modifier.fillMaxSize().pointerInput(calibrating) {
                        detectTapGestures(
                            onLongPress = { calibrating = true },
                            onTap = { off ->
                                if (calibrating) {
                                    val frac = (off.y / size.height).coerceIn(0.15f, 0.85f)
                                    s.settings.update { it.copy(arHorizon = frac) }
                                    calibrating = false
                                }
                            }
                        )
                    },
                    detections = vision.detections,
                    frameAspect = vision.frameAspect,
                    position = nav.position,
                    ahead = nav.ahead,
                    nextManeuver = nav.guidance?.next,
                    cameras = nav.limitRadar.camerasAround,
                    showCctv = settings.showCctv,
                    fovDeg = settings.arFovDeg,
                    horizonFrac = settings.arHorizon,
                    cameraHeightM = settings.cameraHeightM,
                    backByTrack = nav.guidance?.mode == RouteMode.BACK_BY_TRACK
                )
                if (!vision.active) {
                    Text(
                        vision.error ?: stringResource(R.string.camera_disabled), color = c.sub,
                        modifier = Modifier.align(Alignment.Center).padding(16.dp)
                    )
                }
            } else {
                Text(stringResource(R.string.camera_permission_needed), color = c.sub, modifier = Modifier.align(Alignment.Center))
            }
            // Картка маневру (відстань + вулиця)
            val g = nav.guidance
            if (g != null && g.next != null) {
                Row(
                    Modifier.align(Alignment.TopStart).padding(10.dp).clip(RoundedCornerShape(14.dp))
                        .background(c.card.copy(alpha = 0.88f)).border(1.dp, c.border, RoundedCornerShape(14.dp))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(maneuverGlyph(g.next.type), color = c.cyan, fontSize = 34.sp, fontWeight = FontWeight.Bold)
                    HSpace(10.dp)
                    Column {
                        Text(formatDistance(g.distanceToNextM), color = c.text, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                        val street = if (g.next.type == ManeuverType.ARRIVE) stringResource(R.string.maneuver_arrive) else g.next.street
                        if (street != null) Text(street, color = c.sub, fontSize = 14.sp, maxLines = 1)
                    }
                }
            }
            if (calibrating) {
                Text(
                    stringResource(R.string.calibrate_horizon), color = c.yellow, fontSize = 14.sp,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(8.dp).background(c.card.copy(alpha = 0.85f)).padding(8.dp)
                )
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BigButton(
                stringResource(R.string.btn_false_radar), Modifier.weight(1f),
                color = c.red.copy(alpha = 0.16f), textColor = if (c.dark) androidx.compose.ui.graphics.Color(0xFFFFB4B4) else c.red, borderColor = c.red.copy(alpha = 0.6f),
                icon = NavIcons.Close
            ) {
                val p = nav.position
                val target = if (p != null) s.speedManager.markFalseRadar(p.pos, p.headingDeg, settings.deviceId) else null
                if (target != null) {
                    s.vision.saveSample("false_radar", "camera=${target.key}")
                    Toast.makeText(context, R.string.false_radar_saved, Toast.LENGTH_SHORT).show()
                } else Toast.makeText(context, R.string.no_radar_nearby, Toast.LENGTH_SHORT).show()
            }
            BigButton(stringResource(R.string.btn_change_limit), Modifier.weight(1f), icon = NavIcons.Shield) { limitDialog = true }
        }
    }

    if (limitDialog) {
        AlertDialog(
            onDismissRequest = { limitDialog = false },
            title = { Text(stringResource(R.string.choose_limit)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (row in listOf(listOf(20, 30, 40, 50), listOf(60, 70, 80, 90), listOf(100, 110, 120, 130))) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for (v in row) {
                                Box(
                                    Modifier.clickable {
                                        val p = nav.position
                                        if (p != null) {
                                            s.speedManager.changeLimit(p.pos, p.headingDeg, v, settings.deviceId)
                                            s.vision.saveSample("speed_limit_$v", "manual")
                                            Toast.makeText(context, context.getString(R.string.limit_saved, v), Toast.LENGTH_SHORT).show()
                                        }
                                        limitDialog = false
                                    }
                                ) { LimitSign(v, 56.dp) }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { limitDialog = false }) { Text(stringResource(R.string.cancel)) } }
        )
    }
}

@Composable
private fun MapPane(s: Services, nav: NavState, settings: AppSettings, controller: MapController, modifier: Modifier, onOpenSearch: () -> Unit) {
    val c = LocalNav.current
    val context = LocalContext.current
    val regions by s.regions.installed.collectAsStateWithLifecycle()
    val regionsVersion by s.regions.version.collectAsStateWithLifecycle()
    var follow by remember { mutableStateOf(true) }
    var destDialog by remember { mutableStateOf<LatLon?>(null) }
    var learnedTracks by remember { mutableStateOf<List<OffroadTrack>>(emptyList()) }
    var mockHint by remember { mutableStateOf(false) }
    var destSearch by remember { mutableStateOf(false) }
    val darkMap = c.dark

    LaunchedEffect(regionsVersion) { s.tileServer.invalidate(); s.router.clearCache() }
    // Збережені ґрунтові треки у видимій області (оновлення раз на 10 с)
    LaunchedEffect(nav.position?.pos?.let { (it.lat * 100).toInt() to (it.lon * 100).toInt() }) {
        val box = controller.visibleBox() ?: nav.position?.pos?.let {
            doubleArrayOf(it.lat - 0.1, it.lat + 0.1, it.lon - 0.15, it.lon + 0.15)
        } ?: return@LaunchedEffect
        learnedTracks = withContext(Dispatchers.IO) { s.userDb.tracksInBox(box[0] - 0.05, box[1] + 0.05, box[2] - 0.05, box[3] + 0.05) }
    }

    Box(modifier.clip(RoundedCornerShape(16.dp)).background(c.card)) {
        OfflineMap(
            modifier = Modifier.fillMaxSize(),
            regions = regions,
            regionsVersion = regionsVersion,
            baseUrl = s.tileServer.baseUrl,
            darkTheme = darkMap,
            position = nav.position,
            follow = follow,
            routePoints = nav.routePoints,
            trail = nav.trail,
            cameras = nav.limitRadar.camerasAround,
            showCctv = settings.showCctv,
            learnedTracks = learnedTracks,
            controller = controller,
            onUserGesture = { follow = false },
            onLongPress = { p -> destDialog = p }
        )
        if (regions.isEmpty()) {
            Text(
                stringResource(R.string.no_regions_installed), color = c.text, fontSize = 15.sp,
                modifier = Modifier.align(Alignment.Center).padding(24.dp).background(c.card.copy(alpha = 0.9f)).padding(12.dp)
            )
        }
        if (!follow) {
            // Приціл центру карти для «Я ТУТ»
            Text("✛", color = c.orange, fontSize = 34.sp, modifier = Modifier.align(Alignment.Center))
        }
        Column(Modifier.align(Alignment.TopEnd).padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp), horizontalAlignment = Alignment.End) {
            // Піший режим (прогулянки лісом): запис треку + повернення назад по сліду
            BigButton(
                stringResource(R.string.btn_walk), Modifier.widthIn(max = 150.dp), height = 42.dp, fontSize = 13.sp,
                color = if (settings.walkMode) c.lime.copy(alpha = 0.22f) else c.card.copy(alpha = 0.92f),
                textColor = if (settings.walkMode) c.lime else c.text,
                borderColor = if (settings.walkMode) c.lime else null,
                icon = NavIcons.Walk
            ) {
                val on = !settings.walkMode
                s.settings.update { it.copy(walkMode = on) }
                Toast.makeText(context, if (on) R.string.walk_on else R.string.walk_off, Toast.LENGTH_LONG).show()
            }
            if (settings.walkMode) {
                val walked = ua.offlineautonav.core.Geo.polylineLength(nav.trail)
                Text(
                    stringResource(R.string.walk_recorded, formatDistance(walked)), color = c.lime, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(c.card.copy(alpha = 0.9f)).padding(horizontal = 10.dp, vertical = 6.dp)
                )
            }
            if (nav.speedOnlyTest) {
                val d = nav.testDeviationM
                Text(
                    if (d != null) stringResource(R.string.speed_only_dev, formatDistance(d)) else stringResource(R.string.speed_only_on),
                    color = c.orange, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(c.card.copy(alpha = 0.9f)).padding(horizontal = 10.dp, vertical = 6.dp)
                )
            }
            if (!follow) BigButton(stringResource(R.string.btn_follow), Modifier.widthIn(max = 130.dp), height = 42.dp, fontSize = 13.sp) { follow = true }
            if (nav.guidance != null || nav.routePoints.isNotEmpty()) {
                BigButton(stringResource(R.string.btn_stop_route), Modifier.widthIn(max = 130.dp), height = 42.dp, fontSize = 13.sp) { s.engine.stopRoute() }
            }
        }
        // Рядок «Куди їдемо?» — пошук пункту призначення прямо на карті
        Column(Modifier.align(Alignment.TopStart).padding(8.dp).widthIn(max = 320.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                Modifier.clip(RoundedCornerShape(50)).background(c.card.copy(alpha = 0.94f))
                    .border(1.5.dp, c.cyan.copy(alpha = 0.6f), RoundedCornerShape(50))
                    .clickable { onOpenSearch() }.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                NavIcon(NavIcons.Search, c.cyan, 22.dp)
                HSpace(8.dp)
                Text(stringResource(R.string.where_to), color = c.sub, fontSize = 16.sp, maxLines = 1)
            }
            if (nav.routing) {
                Text(
                    stringResource(R.string.route_building), color = c.cyan,
                    modifier = Modifier.background(c.card.copy(alpha = 0.9f)).padding(8.dp)
                )
            }
        }
        Row(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            BigButton(stringResource(R.string.btn_i_am_here), Modifier.weight(1f), color = c.blue.copy(alpha = 0.22f), borderColor = c.blue.copy(alpha = 0.6f), icon = NavIcons.Navigation) {
                val center = controller.center()
                if (center != null && !follow) {
                    s.engine.setManualPosition(center)
                    follow = true
                    Toast.makeText(context, R.string.manual_point_set, Toast.LENGTH_SHORT).show()
                } else {
                    follow = false
                    Toast.makeText(context, R.string.i_am_here_hint, Toast.LENGTH_LONG).show()
                }
            }
            BigButton(
                stringResource(R.string.btn_back_by_track), Modifier.weight(1f),
                color = c.card.copy(alpha = 0.92f), borderColor = if (nav.offroad) c.brown else null
            ) {
                if (s.engine.backByTrack()) Toast.makeText(context, R.string.route_by_track_started, Toast.LENGTH_SHORT).show()
                else Toast.makeText(context, R.string.no_track_to_return, Toast.LENGTH_SHORT).show()
            }
            val mockOn = nav.mock == MockState.ACTIVE
            if (!settings.walkMode || mockOn) BigButton(
                if (mockOn) stringResource(R.string.btn_mock_stop) else stringResource(R.string.btn_mock_start),
                Modifier.weight(1f),
                color = if (mockOn) c.cardHigh else c.green.copy(alpha = 0.22f),
                textColor = if (mockOn) c.text else c.green,
                borderColor = c.green.copy(alpha = 0.7f),
                icon = NavIcons.Gps
            ) {
                if (mockOn) s.engine.stopMock()
                else if (s.engine.startMock() == MockState.NOT_ALLOWED) mockHint = true
            }
        }
    }

    destDialog?.let { p ->
        AlertDialog(
            onDismissRequest = { destDialog = null },
            title = { Text(stringResource(R.string.route_set_destination)) },
            text = { Text("%.5f, %.5f".format(p.lat, p.lon)) },
            confirmButton = {
                TextButton(onClick = {
                    destDialog = null
                    if (nav.position == null) Toast.makeText(context, R.string.route_failed, Toast.LENGTH_SHORT).show()
                    else s.engine.routeTo(p)
                }) { Text(stringResource(R.string.go_route)) }
            },
            dismissButton = {
                TextButton(onClick = {
                    destDialog = null
                    s.userDb.addBookmark("Точка %.4f, %.4f".format(p.lat, p.lon), p.lat, p.lon)
                    Toast.makeText(context, R.string.bookmark_saved, Toast.LENGTH_SHORT).show()
                }) { Text(stringResource(R.string.bookmark_add)) }
            }
        )
    }
    if (destSearch) {
        DestinationSearchDialog(s, nav, onDismiss = { destSearch = false }) { p ->
            destSearch = false
            if (nav.position == null) Toast.makeText(context, R.string.route_failed, Toast.LENGTH_SHORT).show()
            else { follow = true; s.engine.routeTo(p) }
        }
    }
    if (mockHint) {
        AlertDialog(
            onDismissRequest = { mockHint = false },
            text = { Text(stringResource(R.string.mock_not_allowed)) },
            confirmButton = {
                TextButton(onClick = {
                    mockHint = false
                    runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                }) { Text(stringResource(R.string.open_dev_settings)) }
            },
            dismissButton = { TextButton(onClick = { mockHint = false }) { Text(stringResource(R.string.cancel)) } }
        )
    }
}

/** Пошук пункту призначення: офлайн-база регіону + закладки; вибір одразу будує маршрут. */
@Composable
private fun DestinationSearchDialog(s: Services, nav: NavState, onDismiss: () -> Unit, onPick: (LatLon) -> Unit) {
    val c = LocalNav.current
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<ua.offlineautonav.data.Place>>(emptyList()) }
    val here = nav.position?.pos
    LaunchedEffect(query) {
        if (query.trim().length < 2) { results = emptyList(); return@LaunchedEffect }
        kotlinx.coroutines.delay(250)
        results = withContext(Dispatchers.IO) { s.regions.search(query, here, 30) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.where_to)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                androidx.compose.material3.OutlinedTextField(
                    value = query, onValueChange = { query = it }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(stringResource(R.string.search_hint)) },
                    leadingIcon = { NavIcon(NavIcons.Search, c.cyan, 22.dp) },
                    textStyle = androidx.compose.ui.text.TextStyle(fontSize = 18.sp, color = c.text)
                )
                val h = (androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp * 0.45f).dp.coerceIn(120.dp, 360.dp)
                androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxWidth().heightIn(max = h), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (query.trim().length >= 2 && results.isEmpty()) {
                        item { Text(stringResource(R.string.search_nothing), color = c.sub) }
                    }
                    items(results.size) { i ->
                        val p = results[i]
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.cardHigh)
                                .clickable { onPick(LatLon(p.lat, p.lon)) }.padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            NavIcon(NavIcons.Place, c.cyan, 22.dp)
                            HSpace(8.dp)
                            Column(Modifier.weight(1f)) {
                                Text(p.name, color = c.text, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                                val sub = listOfNotNull(p.addr, p.settlement).joinToString(" · ")
                                if (sub.isNotBlank()) Text(sub, color = c.sub, fontSize = 12.sp, maxLines = 1)
                            }
                            here?.let { Text(formatDistance(ua.offlineautonav.core.Geo.distance(it.lat, it.lon, p.lat, p.lon)), color = c.cyan, fontSize = 13.sp) }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } }
    )
}

fun maneuverGlyph(t: ManeuverType): String = when (t) {
    ManeuverType.LEFT, ManeuverType.SHARP_LEFT -> "↰"
    ManeuverType.RIGHT, ManeuverType.SHARP_RIGHT -> "↱"
    ManeuverType.SLIGHT_LEFT -> "↖"
    ManeuverType.SLIGHT_RIGHT -> "↗"
    ManeuverType.UTURN -> "↶"
    ManeuverType.ARRIVE -> "🏁"
    ManeuverType.STRAIGHT -> "↑"
}

fun formatDistance(m: Double): String = when {
    m >= 1000 -> "%.1f км".format(m / 1000)
    m >= 100 -> "${(m / 10).toInt() * 10} м"
    else -> "${m.toInt()} м"
}
