package ua.offlineautonav.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ua.offlineautonav.R
import ua.offlineautonav.Services
import ua.offlineautonav.loc.NavState
import ua.offlineautonav.ui.theme.LocalNav

enum class Tab { MAP, SEARCH, DATABASES, ANALYTICS }

@Composable
fun AppRoot(s: Services, cameraGranted: Boolean, locationGranted: Boolean, onRequestPermissions: () -> Unit) {
    val c = LocalNav.current
    val nav by s.engine.state.collectAsStateWithLifecycle()
    val settings by s.settings.state.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableStateOf(Tab.MAP) }
    var searchFocus by remember { mutableStateOf(false) }
    LaunchedEffect(tab) { if (tab != Tab.SEARCH) searchFocus = false }
    val mapController = remember { MapController() }

    Column(
        Modifier.fillMaxSize().background(c.bg).windowInsetsPadding(WindowInsets.safeDrawing)
    ) {
        TopStatusPanel(
            nav = nav,
            muted = settings.muted,
            onMute = {
                s.settings.update { it.copy(muted = !it.muted) }
                if (!settings.muted) s.voice.stopNow()
            },
            onManualBadge = { tab = Tab.MAP },
            onMenu = { tab = Tab.ANALYTICS }
        )
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (tab) {
                Tab.MAP -> MapScreen(s, nav, settings, cameraGranted, mapController, onOpenSearch = { searchFocus = true; tab = Tab.SEARCH })
                Tab.SEARCH -> SearchScreen(s, nav, autoFocus = searchFocus, onShowOnMap = { p -> tab = Tab.MAP; mapController.flyTo(p) }, onRoute = { p -> s.engine.routeTo(p); tab = Tab.MAP })
                Tab.DATABASES -> DatabasesScreen(s)
                Tab.ANALYTICS -> AnalyticsScreen(s, nav, settings, locationGranted, onRequestPermissions)
            }
        }
        BottomDock(nav, tab) { tab = it }
    }
}

@Composable
private fun TopStatusPanel(nav: NavState, muted: Boolean, onMute: () -> Unit, onManualBadge: () -> Unit, onMenu: () -> Unit) {
    val c = LocalNav.current
    val src = nav.sources
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.clip(RoundedCornerShape(10.dp)).clickable { onMenu() }.padding(6.dp)
        ) { NavIcon(NavIcons.Menu, c.sub, 28.dp) }
        HSpace(6.dp)
        Row(
            Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (src.manual) SourceBadge(stringResource(R.string.badge_manual), c.lime, true, NavIcons.Place, onManualBadge)
            val gpsText = when {
                src.gpsCompanion == "CAN" -> stringResource(R.string.badge_gps_can)
                src.gpsCompanion == "ГІРОСКОП" -> stringResource(R.string.badge_gps_gyro)
                src.inertial -> stringResource(R.string.badge_inertial)
                else -> stringResource(R.string.badge_gps)
            }
            SourceBadge(gpsText, c.green, src.gpsActive || src.inertial, NavIcons.Gps)
            SourceBadge(stringResource(R.string.badge_camera), c.cyan, src.camera, NavIcons.Videocam)
            if (src.ground) SourceBadge(stringResource(R.string.badge_ground), c.brown, true, NavIcons.Layers)
            SourceBadge(stringResource(R.string.badge_towers), c.gray, src.towers, NavIcons.Tower)
            if (src.jamming) SourceBadge(stringResource(R.string.badge_jamming), c.yellow, true, NavIcons.Shield)
            SourceBadge(stringResource(R.string.badge_reb), c.orange, src.rebBlocked, NavIcons.Shield)
        }
        HSpace(8.dp)
        // Звук: лише значок динаміка (перекреслений, коли вимкнено)
        Box(
            Modifier.size(42.dp).clip(RoundedCornerShape(50)).background(if (muted) c.orange.copy(alpha = 0.18f) else c.cardHigh)
                .border(1.5.dp, if (muted) c.orange else c.border, RoundedCornerShape(50))
                .clickable { onMute() },
            contentAlignment = Alignment.Center
        ) {
            NavIcon(if (muted) NavIcons.VolumeOff else NavIcons.VolumeOn, if (muted) c.orange else c.text, 24.dp)
        }
    }
}

@Composable
private fun BottomDock(nav: NavState, tab: Tab, onTab: (Tab) -> Unit) {
    val c = LocalNav.current
    BoxWithConstraints(Modifier.fillMaxWidth().background(c.card)) {
        val compact = maxWidth < 520.dp
        // Дуже вузькі екрани (320 dp) та магнітоли з низьким DPI: усе зменшуємо, текст не переноситься
        val tiny = maxWidth < 400.dp
        Row(
            Modifier.fillMaxWidth().height(IntrinsicSize.Min).heightIn(min = if (compact) 64.dp else 80.dp)
                .padding(horizontal = if (tiny) 4.dp else 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val limit = nav.limitRadar.radar?.limit ?: nav.limitRadar.limit
            LimitSign(limit, if (tiny) 38.dp else if (compact) 46.dp else 60.dp, alert = nav.limitRadar.overspeed)
            HSpace(if (compact) 6.dp else 14.dp)
            Text(
                "${nav.speedKmh.toInt()}", color = if (nav.limitRadar.overspeed) c.orange else c.text,
                fontSize = if (tiny) 26.sp else if (compact) 34.sp else 48.sp, fontWeight = FontWeight.Bold,
                maxLines = 1
            )
            HSpace(4.dp)
            Column {
                val srcLabel = when {
                    nav.sources.gpsActive -> "GPS"
                    nav.motion.speedSource != null -> nav.motion.speedSource!!
                    nav.sources.inertial -> "ІНЕРЦ."
                    else -> null
                }
                if (srcLabel != null && !tiny) Row(verticalAlignment = Alignment.CenterVertically) {
                    NavIcon(NavIcons.Place, c.green, 14.dp)
                    Text(srcLabel, color = c.green, fontSize = 12.sp, maxLines = 1)
                }
                Text(stringResource(R.string.kmh), color = c.sub, fontSize = if (tiny) 10.sp else 14.sp, maxLines = 1)
            }
            HSpace(if (tiny) 4.dp else 10.dp)
            val tabs = listOf(
                Triple(Tab.MAP, stringResource(R.string.tab_map), NavIcons.Place),
                Triple(Tab.SEARCH, stringResource(R.string.tab_search), NavIcons.Search),
                Triple(Tab.DATABASES, stringResource(R.string.tab_databases), NavIcons.Layers),
                Triple(Tab.ANALYTICS, stringResource(R.string.tab_analytics), NavIcons.Chart)
            )
            for ((t, label, icon) in tabs) {
                Box(Modifier.width(1.dp).fillMaxHeight().padding(vertical = 10.dp).background(c.border))
                val sel = t == tab
                Column(
                    Modifier.weight(1f).heightIn(min = 52.dp).padding(if (compact) 2.dp else 5.dp).clip(RoundedCornerShape(14.dp))
                        .background(if (sel) c.cyan.copy(alpha = 0.15f) else c.card)
                        .border(if (sel) 2.dp else 0.dp, if (sel) c.cyan else c.card, RoundedCornerShape(14.dp))
                        .clickable { onTab(t) }
                        .padding(vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    if (!tiny) NavIcon(icon, if (sel) c.cyan else c.sub, if (compact) 22.dp else 28.dp)
                    Text(
                        label, color = if (sel) c.cyan else c.sub,
                        fontSize = if (tiny) 10.sp else if (compact) 12.sp else 17.sp,
                        fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
                        maxLines = 1, softWrap = false, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}
