package ua.offlineautonav.ui

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ua.offlineautonav.R
import ua.offlineautonav.Services
import ua.offlineautonav.data.AutoSyncWorker
import ua.offlineautonav.ui.theme.LocalNav

/** Екран «Бази»: встановлені регіони, каталог (будь-які області / країни), імпорт з флешки, синхронізація. */
@Composable
fun DatabasesScreen(s: Services) {
    val c = LocalNav.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val installed by s.regions.installed.collectAsStateWithLifecycle()
    val catalog by s.regions.catalog.collectAsStateWithLifecycle()
    val downloads by s.regions.downloads.collectAsStateWithLifecycle()
    val settings by s.settings.state.collectAsStateWithLifecycle()
    var url by remember { mutableStateOf(settings.catalogUrl) }
    var counts by remember { mutableStateOf(intArrayOf(0, 0, 0, 0)) }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(installed) { counts = withContext(Dispatchers.IO) { s.userDb.counts() } }
    LaunchedEffect(Unit) { if (catalog.isEmpty()) s.regions.refreshCatalog() }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { s.importer.import(uri) } }
            busy = false
            counts = withContext(Dispatchers.IO) { s.userDb.counts() }
            r.onSuccess { Toast.makeText(context, context.getString(R.string.db_import_ok, it), Toast.LENGTH_LONG).show() }
                .onFailure { Toast.makeText(context, context.getString(R.string.db_import_failed, it.message ?: ""), Toast.LENGTH_LONG).show() }
        }
    }

    LazyColumn(Modifier.fillMaxSize().padding(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            NavCard(stringResource(R.string.db_installed), Modifier.fillMaxWidth()) {
                if (installed.isEmpty()) Text(stringResource(R.string.no_regions_installed), color = c.sub)
                for (r in installed) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(r.name, color = c.text, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                            Text(
                                stringResource(R.string.db_version, r.version) + " · " +
                                    stringResource(R.string.db_size_mb, r.sizeBytes / 1048576.0) +
                                    (if (!r.hasTiles) " · без тайлів" else ""),
                                color = c.sub, fontSize = 12.sp
                            )
                        }
                        val newer = catalog.firstOrNull { it.id == r.id && it.version > r.version }
                        if (newer != null) {
                            BigButton(stringResource(R.string.db_update), Modifier.widthIn(max = 120.dp), height = 42.dp, fontSize = 13.sp, color = c.green.copy(alpha = 0.2f)) {
                                s.regions.download(newer)
                            }
                            HSpace(6.dp)
                        }
                        BigButton(stringResource(R.string.db_delete), Modifier.widthIn(max = 120.dp), height = 42.dp, fontSize = 13.sp) { s.regions.delete(r.id) }
                    }
                }
                Text(stringResource(R.string.db_learned_stats, counts[0], counts[1], counts[2], counts[3]), color = c.cyan, fontSize = 13.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    BigButton(stringResource(R.string.db_import_file), Modifier.weight(1f), enabled = !busy) {
                        importLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
                    }
                    BigButton(stringResource(R.string.db_sync_now), Modifier.weight(1f)) {
                        AutoSyncWorker.runNow(context)
                        Toast.makeText(context, R.string.db_sync_now, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        item {
            NavCard(stringResource(R.string.db_catalog), Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = url, onValueChange = { url = it }, singleLine = true,
                    label = { Text(stringResource(R.string.db_catalog_url)) },
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = androidx.compose.ui.text.TextStyle(fontSize = 13.sp, color = c.text),
                    colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = c.cyan, unfocusedBorderColor = c.border)
                )
                BigButton(stringResource(R.string.db_refresh_catalog), Modifier.fillMaxWidth(), height = 46.dp) {
                    s.settings.update { it.copy(catalogUrl = url.trim()) }
                    scope.launch {
                        s.regions.refreshCatalog().onFailure {
                            Toast.makeText(context, it.message ?: "", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                if (catalog.isEmpty()) Text(stringResource(R.string.db_empty_catalog), color = c.sub)
            }
        }
        items(catalog, key = { it.id }) { e ->
            val dl = downloads[e.id]
            val inst = installed.firstOrNull { it.id == e.id }
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.card)
                    .border(1.dp, c.border, RoundedCornerShape(14.dp)).padding(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(e.name, color = c.text, fontWeight = FontWeight.Bold)
                    Text(
                        listOf(e.country, stringResource(R.string.db_version, e.version), stringResource(R.string.db_size_mb, e.sizeBytes / 1048576.0))
                            .filter { it.isNotBlank() }.joinToString(" · "),
                        color = c.sub, fontSize = 12.sp
                    )
                }
                when {
                    dl != null -> Text(
                        if (dl.status == "installing") stringResource(R.string.db_installing) else stringResource(R.string.db_downloading, dl.progress),
                        color = c.cyan
                    )
                    inst == null -> BigButton(stringResource(R.string.db_download), Modifier.widthIn(max = 150.dp), height = 44.dp, color = c.green.copy(alpha = 0.2f)) {
                        s.regions.download(e)
                    }
                    inst.version < e.version -> BigButton(stringResource(R.string.db_update), Modifier.widthIn(max = 150.dp), height = 44.dp) { s.regions.download(e) }
                    else -> Text("✓", color = c.green, fontSize = 22.sp)
                }
            }
        }
    }
}
