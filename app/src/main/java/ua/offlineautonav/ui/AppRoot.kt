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
import kotlinx.coroutines.delay
import ua.offlineautonav.R
import ua.offlineautonav.Services
import ua.offlineautonav.loc.NavState
import ua.offlineautonav.ui.theme.LocalNav
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class Tab { MAP, SEARCH, DATABASES, ANALYTICS }

@Composable
fun AppRoot(s: Services, cameraGranted: Boolean, locationGranted: Boolean, onRequestPermissions: () -> Unit) {
    val c = LocalNav.current
    val nav by s.engine.state.collectAsStateWithLifecycle()
    val settings by s.settings.state.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableStateOf(Tab.MAP) }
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
            onManualBadge = { tab = Tab.MAP }
        )
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (tab) {
                Tab.MAP -> MapScreen(s, nav, settings, cameraGranted, mapController)
                Tab.SEARCH -> SearchScreen(s, nav, onShowOnMap = { p -> tab = Tab.MAP; mapController.flyTo(p) }, onRoute = { p -> s.engine.routeTo(p); tab = Tab.MAP })
                Tab.DATABASES -> DatabasesScreen(s)
                Tab.ANALYTICS -> AnalyticsScreen(s, nav, settings, locationGranted, onRequestPermissions)
            }
        }
        BottomDock(nav, tab) { tab = it }
    }
}

@Composable
private fun TopStatusPanel(nav: NavState, muted: Boolean, onMute: () -> Unit, onManualBadge: () -> Unit) {
    val c = LocalNav.current
    var clock by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        while (true) {
            clock = fmt.format(Date()); delay(10_000)
        }
    }
    val src = nav.sources
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SourceBadge(stringResource(R.string.badge_manual), c.lime, src.manual, onManualBadge)
            val gpsText = when {
                src.gpsCompanion == "CAN" -> stringResource(R.string.badge_gps_can)
                src.gpsCompanion == "ГІРОСКОП" -> stringResource(R.string.badge_gps_gyro)
                src.inertial -> stringResource(R.string.badge_inertial)
                else -> stringResource(R.string.badge_gps)
            }
            SourceBadge(gpsText, c.green, src.gpsActive || src.inertial)
            SourceBadge(stringResource(R.string.badge_camera), c.cyan, src.camera)
            if (src.ground) SourceBadge(stringResource(R.string.badge_ground), c.brown, true)
            SourceBadge(stringResource(R.string.badge_towers), c.gray, src.towers)
            if (src.jamming) SourceBadge(stringResource(R.string.badge_jamming), c.yellow, true)
            SourceBadge(stringResource(R.string.badge_reb), c.orange, src.rebBlocked)
        }
        HSpace(8.dp)
        Box(
            Modifier.clip(RoundedCornerShape(50)).background(if (muted) c.orange.copy(alpha = 0.18f) else c.cardHigh)
                .border(1.5.dp, if (muted) c.orange else c.border, RoundedCornerShape(50))
                .clickable { onMute() }.padding(horizontal = 14.dp, vertical = 8.dp)
        ) {
            Text(
                if (muted) stringResource(R.string.sound_off) else stringResource(R.string.sound_on),
                color = if (muted) c.orange else c.text, fontWeight = FontWeight.Bold, fontSize = 14.sp,
                maxLines = 1
            )
        }
        HSpace(10.dp)
        Text(clock, color = c.text, fontSize = 18.sp, fontWeight = FontWeight.Bold)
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
            Modifier.fillMaxWidth().heightIn(min = if (compact) 64.dp else 72.dp).padding(horizontal = if (tiny) 4.dp else 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val limit = nav.limitRadar.radar?.limit ?: nav.limitRadar.limit
            LimitSign(limit, if (tiny) 38.dp else if (compact) 44.dp else 52.dp, alert = nav.limitRadar.overspeed)
            HSpace(if (tiny) 4.dp else 10.dp)
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    "${nav.speedKmh.toInt()}", color = if (nav.limitRadar.overspeed) c.orange else c.text,
                    fontSize = if (tiny) 24.sp else if (compact) 30.sp else 40.sp, fontWeight = FontWeight.Bold,
                    maxLines = 1
                )
                HSpace(4.dp)
                Text(stringResource(R.string.kmh), color = c.sub, fontSize = if (tiny) 10.sp else 14.sp, maxLines = 1, modifier = Modifier.padding(bottom = 6.dp))
            }
            HSpace(if (tiny) 4.dp else 10.dp)
            val tabs = listOf(
                Tab.MAP to stringResource(R.string.tab_map),
                Tab.SEARCH to stringResource(R.string.tab_search),
                Tab.DATABASES to stringResource(R.string.tab_databases),
                Tab.ANALYTICS to stringResource(R.string.tab_analytics)
            )
            for ((t, label) in tabs) {
                val sel = t == tab
                Box(
                    Modifier.weight(1f).heightIn(min = 48.dp).padding(if (tiny) 2.dp else 4.dp).clip(RoundedCornerShape(14.dp))
                        .background(if (sel) c.cyan.copy(alpha = 0.15f) else c.card)
                        .border(if (sel) 2.dp else 0.dp, if (sel) c.cyan else c.card, RoundedCornerShape(14.dp))
                        .clickable { onTab(t) },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        label, color = if (sel) c.cyan else c.sub,
                        fontSize = if (tiny) 11.sp else if (compact) 13.sp else 17.sp,
                        fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
                        maxLines = 1, softWrap = false, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}
