package ua.offlineautonav.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ua.offlineautonav.R
import ua.offlineautonav.Services
import ua.offlineautonav.core.Geo
import ua.offlineautonav.core.LatLon
import ua.offlineautonav.data.Bookmark
import ua.offlineautonav.data.NominatimClient
import ua.offlineautonav.data.Place
import ua.offlineautonav.loc.NavState
import ua.offlineautonav.ui.theme.LocalNav

/** Екран «Пошук»: офлайн FTS5 (міста, вулиці, адреси, АЗС), онлайн Nominatim, закладки. */
@Composable
fun SearchScreen(s: Services, nav: NavState, autoFocus: Boolean = false, onShowOnMap: (LatLon) -> Unit, onRoute: (LatLon) -> Unit) {
    val c = LocalNav.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<Place>>(emptyList()) }
    var bookmarks by remember { mutableStateOf<List<Bookmark>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    val here = nav.position?.pos
    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(autoFocus) { if (autoFocus) { kotlinx.coroutines.delay(150); runCatching { focus.requestFocus() } } }

    fun reloadBookmarks() {
        scope.launch { bookmarks = withContext(Dispatchers.IO) { s.userDb.bookmarks() } }
    }
    LaunchedEffect(Unit) { reloadBookmarks() }
    LaunchedEffect(query) {
        if (query.length < 2) {
            results = emptyList(); return@LaunchedEffect
        }
        delay(250)
        results = withContext(Dispatchers.IO) { s.regions.search(query, here) }
    }

    Column(Modifier.fillMaxSize().padding(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(
            value = query, onValueChange = { query = it },
            modifier = Modifier.fillMaxWidth().focusRequester(focus), singleLine = true,
            placeholder = { Text(stringResource(R.string.search_hint)) },
            leadingIcon = { NavIcon(NavIcons.Search, c.cyan, 22.dp) },
            textStyle = androidx.compose.ui.text.TextStyle(fontSize = 18.sp, color = c.text),
            colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = c.cyan, unfocusedBorderColor = c.border, cursorColor = c.cyan)
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BigButton(stringResource(R.string.search_online), Modifier.weight(1f), height = 46.dp, enabled = query.length >= 2 && !searching) {
                searching = true
                scope.launch {
                    val r = withContext(Dispatchers.IO) { runCatching { NominatimClient.search(query) } }
                    searching = false
                    r.onSuccess { results = it }.onFailure {
                        Toast.makeText(context, it.message ?: "помилка мережі", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            BigButton(stringResource(R.string.bookmark_current), Modifier.weight(1f), height = 46.dp, enabled = here != null) {
                here?.let {
                    s.userDb.addBookmark("Моє місце ${java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale("uk")).format(java.util.Date())}", it.lat, it.lon)
                    reloadBookmarks()
                    Toast.makeText(context, R.string.bookmark_saved, Toast.LENGTH_SHORT).show()
                }
            }
        }
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (query.length >= 2 && results.isEmpty()) {
                item { Text(stringResource(R.string.search_nothing), color = c.sub, modifier = Modifier.padding(8.dp)) }
            }
            items(results, key = { "p${it.id}_${it.lat}" }) { p ->
                ResultRow(
                    title = p.name, subtitle = listOfNotNull(kindLabel(p.kind), p.addr, p.settlement).joinToString(" · "),
                    distance = here?.let { Geo.distance(it.lat, it.lon, p.lat, p.lon) },
                    onMap = { onShowOnMap(LatLon(p.lat, p.lon)) },
                    onRoute = { onRoute(LatLon(p.lat, p.lon)) },
                    onBookmark = {
                        s.userDb.addBookmark(p.name, p.lat, p.lon); reloadBookmarks()
                        Toast.makeText(context, R.string.bookmark_saved, Toast.LENGTH_SHORT).show()
                    },
                    bookmarkLabel = stringResource(R.string.bookmark_add)
                )
            }
            item {
                Text(stringResource(R.string.bookmarks), color = c.text, fontWeight = FontWeight.Bold, fontSize = 16.sp, modifier = Modifier.padding(top = 10.dp))
            }
            items(bookmarks, key = { "b${it.id}" }) { b ->
                ResultRow(
                    title = "⭐ ${b.name}", subtitle = "%.5f, %.5f".format(b.lat, b.lon),
                    distance = here?.let { Geo.distance(it.lat, it.lon, b.lat, b.lon) },
                    onMap = { onShowOnMap(LatLon(b.lat, b.lon)) },
                    onRoute = { onRoute(LatLon(b.lat, b.lon)) },
                    onBookmark = { s.userDb.deleteBookmark(b.id); reloadBookmarks() },
                    bookmarkLabel = stringResource(R.string.bookmark_delete)
                )
            }
        }
    }
}

@Composable
private fun ResultRow(
    title: String, subtitle: String, distance: Double?,
    onMap: () -> Unit, onRoute: () -> Unit, onBookmark: () -> Unit, bookmarkLabel: String
) {
    val c = LocalNav.current
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.card)
            .border(1.dp, c.border, RoundedCornerShape(14.dp)).clickable { onMap() }.padding(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Повна назва (до 2 рядків), кнопки — компактні значки, щоб не обрізали назву
        Column(Modifier.weight(1f)) {
            Text(title, color = c.text, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            if (subtitle.isNotBlank()) Text(subtitle, color = c.sub, fontSize = 12.sp, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            distance?.let { Text(formatDistance(it), color = c.cyan, fontSize = 12.sp) }
        }
        HSpace(6.dp)
        Box(
            Modifier.size(52.dp).clip(RoundedCornerShape(14.dp)).background(c.blue.copy(alpha = 0.22f))
                .border(1.5.dp, c.blue.copy(alpha = 0.6f), RoundedCornerShape(14.dp)).clickable { onRoute() },
            contentAlignment = Alignment.Center
        ) { NavIcon(NavIcons.Navigation, c.text, 26.dp) }
        HSpace(6.dp)
        Box(
            Modifier.size(52.dp).clip(RoundedCornerShape(14.dp)).background(c.cardHigh)
                .border(1.5.dp, c.border, RoundedCornerShape(14.dp)).clickable { onBookmark() },
            contentAlignment = Alignment.Center
        ) { Text(if (bookmarkLabel.contains("Видал", true)) "✕" else "★", color = c.yellow, fontSize = 22.sp) }
    }
}

private fun kindLabel(k: String): String? = when (k) {
    "city" -> "місто"; "town" -> "місто"; "village" -> "село"; "hamlet" -> "селище"
    "street" -> "вулиця"; "address" -> "адреса"; "fuel" -> "АЗС"; "poi" -> "об'єкт"
    else -> null
}
