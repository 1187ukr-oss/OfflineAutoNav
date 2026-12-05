package ua.offlineautonav.data

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import io.requery.android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import ua.offlineautonav.core.BlackBoxLogger
import ua.offlineautonav.core.Geo
import ua.offlineautonav.core.LatLon
import ua.offlineautonav.core.LogCat
import ua.offlineautonav.core.SettingsStore
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

enum class CameraKind { SPEED, CCTV, REDLIGHT, AVERAGE }

data class CameraPoi(
    val key: String,
    val lat: Double,
    val lon: Double,
    val kind: CameraKind,
    val maxspeed: Int?,
    val direction: Double?,
    val source: String
)

data class RoadEdge(
    val region: Int,
    val id: Long,
    val a: Long,
    val b: Long,
    val length: Double,
    val highway: String,
    val oneway: Int,
    val maxspeed: Int?,
    val surface: String?,
    val unpaved: Boolean,
    val bridge: Boolean,
    val tunnel: Boolean,
    val name: String?,
    val geom: List<LatLon>
) {
    val key: String get() = "$region:$id"
}

data class Place(
    val id: Long,
    val name: String,
    val nameLatin: String?,
    val kind: String,
    val lat: Double,
    val lon: Double,
    val addr: String?,
    val settlement: String?
)

data class RegionInfo(
    val id: String,
    val name: String,
    val version: String,
    val dir: File,
    val sizeBytes: Long,
    val bbox: DoubleArray, // minLon, minLat, maxLon, maxLat
    val hasTiles: Boolean
) {
    val dbFile: File get() = File(dir, "region.db")
    val tilesFile: File get() = File(dir, "tiles.mbtiles")
    fun contains(p: LatLon) = p.lon >= bbox[0] && p.lat >= bbox[1] && p.lon <= bbox[2] && p.lat <= bbox[3]
}

data class CatalogEntry(
    val id: String,
    val name: String,
    val version: String,
    val url: String,
    val sizeBytes: Long,
    val bbox: DoubleArray,
    val country: String
)

data class DownloadState(val regionId: String, val progress: Int, val status: String)

/**
 * Репозиторій офлайн-регіонів: встановлення пакетів (.zip з region.db + tiles.mbtiles + fonts),
 * каталог на GitHub Releases, просторові запити (R-Tree), пошук FTS5, граф доріг.
 */
class RegionRepository(
    private val context: Context,
    private val settings: SettingsStore,
    private val log: BlackBoxLogger
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val regionsDir = File(context.filesDir, "regions").apply { mkdirs() }

    private val _installed = MutableStateFlow<List<RegionInfo>>(emptyList())
    val installed: StateFlow<List<RegionInfo>> = _installed.asStateFlow()
    private val _catalog = MutableStateFlow<List<CatalogEntry>>(emptyList())
    val catalog: StateFlow<List<CatalogEntry>> = _catalog.asStateFlow()
    private val _downloads = MutableStateFlow<Map<String, DownloadState>>(emptyMap())
    val downloads: StateFlow<Map<String, DownloadState>> = _downloads.asStateFlow()
    private val _version = MutableStateFlow(0)
    /** Збільшується після кожної зміни набору регіонів (для перезавантаження стилю карти). */
    val version: StateFlow<Int> = _version.asStateFlow()

    private val lock = Any()
    private var openDbs: List<Pair<RegionInfo, SQLiteDatabase>> = emptyList()

    init {
        reload()
    }

    fun reload() {
        synchronized(lock) {
            openDbs.forEach { runCatching { it.second.close() } }
            val list = ArrayList<RegionInfo>()
            val dbs = ArrayList<Pair<RegionInfo, SQLiteDatabase>>()
            regionsDir.listFiles()?.filter { it.isDirectory && File(it, "region.db").exists() }?.forEach { dir ->
                try {
                    val db = SQLiteDatabase.openDatabase(File(dir, "region.db").absolutePath, null, SQLiteDatabase.OPEN_READONLY)
                    val meta = HashMap<String, String>()
                    db.rawQuery("SELECT key, value FROM meta", null).use { c ->
                        while (c.moveToNext()) meta[c.getString(0)] = c.getString(1)
                    }
                    val bbox = meta["bbox"]?.split(',')?.mapNotNull { it.trim().toDoubleOrNull() }
                        ?.takeIf { it.size == 4 }?.toDoubleArray() ?: doubleArrayOf(-180.0, -90.0, 180.0, 90.0)
                    val size = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                    val info = RegionInfo(
                        id = meta["id"] ?: dir.name,
                        name = meta["name"] ?: dir.name,
                        version = meta["version"] ?: "?",
                        dir = dir,
                        sizeBytes = size,
                        bbox = bbox,
                        hasTiles = File(dir, "tiles.mbtiles").exists()
                    )
                    list.add(info)
                    dbs.add(info to db)
                } catch (t: Throwable) {
                    log.e(LogCat.DB, "Не вдалося відкрити регіон ${dir.name}", t)
                }
            }
            openDbs = dbs
            _installed.value = list.sortedBy { it.name }
            _version.value = _version.value + 1
        }
        log.i(LogCat.DB, "Регіонів встановлено: ${_installed.value.size}")
    }

    private fun dbs(): List<Pair<RegionInfo, SQLiteDatabase>> = synchronized(lock) { openDbs }

    // ======================= Каталог та завантаження =======================

    suspend fun refreshCatalog(): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val text = httpGet(settings.value.catalogUrl)
            val root = JSONObject(text)
            val arr = root.getJSONArray("regions")
            val out = ArrayList<CatalogEntry>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val bb = o.optJSONArray("bbox")
                val bbox = if (bb != null && bb.length() == 4) DoubleArray(4) { bb.getDouble(it) } else doubleArrayOf(0.0, 0.0, 0.0, 0.0)
                out.add(
                    CatalogEntry(
                        id = o.getString("id"), name = o.optString("name", o.getString("id")),
                        version = o.optString("version", "?"), url = o.getString("url"),
                        sizeBytes = o.optLong("size", 0), bbox = bbox, country = o.optString("country", "")
                    )
                )
            }
            _catalog.value = out
            log.i(LogCat.DB, "Каталог регіонів: ${out.size} пакетів")
            out.size
        }.onFailure { log.e(LogCat.DB, "Каталог недоступний", it) }
    }

    /** Завантаження пакета регіону через системний DownloadManager (стійко до великих файлів). */
    fun download(entry: CatalogEntry, wifiOnly: Boolean = false) {
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "downloads").apply { mkdirs() }
        val target = File(dir, "${entry.id}.zip")
        if (target.exists()) target.delete()
        val req = DownloadManager.Request(Uri.parse(entry.url))
            .setTitle("OfflineAutoNav: ${entry.name}")
            .setDescription("Пакет офлайн-регіону")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
            .setDestinationUri(Uri.fromFile(target))
            .setAllowedOverMetered(!wifiOnly)
            .setAllowedOverRoaming(false)
        val id = dm.enqueue(req)
        setDownload(entry.id, 0, "queued")
        log.i(LogCat.DB, "Завантаження регіону ${entry.name} (${entry.url})")
        scope.launch {
            while (true) {
                delay(1000)
                var status = -1
                var pct = 0
                dm.query(DownloadManager.Query().setFilterById(id))?.use { c ->
                    if (c.moveToFirst()) {
                        status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                        val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                        val done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                        pct = if (total > 0) ((done * 100) / total).toInt() else 0
                    }
                }
                when (status) {
                    DownloadManager.STATUS_SUCCESSFUL -> {
                        setDownload(entry.id, 100, "installing")
                        val r = runCatching { target.inputStream().use { installZip(it) } }
                        target.delete()
                        r.onSuccess { log.i(LogCat.DB, "Регіон ${entry.name} встановлено") }
                            .onFailure { log.e(LogCat.DB, "Помилка встановлення ${entry.name}", it) }
                        clearDownload(entry.id)
                        return@launch
                    }
                    DownloadManager.STATUS_FAILED, -1 -> {
                        log.w(LogCat.DB, "Завантаження ${entry.name} не вдалося")
                        clearDownload(entry.id)
                        return@launch
                    }
                    else -> setDownload(entry.id, pct, "downloading")
                }
            }
        }
    }

    private fun setDownload(id: String, p: Int, s: String) {
        _downloads.value = _downloads.value + (id to DownloadState(id, p, s))
    }

    private fun clearDownload(id: String) {
        _downloads.value = _downloads.value - id
    }

    /**
     * Встановлення пакета регіону з потоку .zip. Захист від zip-slip.
     * Повертає id регіону.
     */
    fun installZip(input: InputStream): String {
        val tmp = File(regionsDir, ".tmp_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            unzipTo(input, tmp)
            // Пакет може містити вкладену папку
            val root = findRegionRoot(tmp) ?: throw IllegalStateException("У пакеті немає region.db")
            val metaFile = File(root, "meta.json")
            val id = if (metaFile.exists()) JSONObject(metaFile.readText()).optString("id", root.name) else root.name
            val safeId = id.replace(Regex("[^A-Za-z0-9_-]"), "_").take(64)
            require(safeId.isNotEmpty() && !safeId.startsWith("_")) { "Некоректний id пакета" }
            synchronized(lock) {
                openDbs.forEach { runCatching { it.second.close() } }
                openDbs = emptyList()
                val dest = File(regionsDir, safeId)
                require(dest.canonicalFile.parentFile == regionsDir.canonicalFile) { "Некоректний шлях пакета" }
                if (dest.exists()) dest.deleteRecursively()
                if (!root.renameTo(dest)) {
                    root.copyRecursively(dest, overwrite = true)
                }
            }
            reload()
            return safeId
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun findRegionRoot(dir: File): File? {
        if (File(dir, "region.db").exists()) return dir
        return dir.listFiles()?.filter { it.isDirectory }?.firstNotNullOfOrNull { findRegionRoot(it) }
    }

    fun delete(id: String) {
        synchronized(lock) {
            openDbs.forEach { runCatching { it.second.close() } }
            openDbs = emptyList()
            _installed.value.firstOrNull { it.id == id }?.dir?.deleteRecursively()
        }
        log.i(LogCat.DB, "Регіон $id видалено")
        reload()
    }

    // ======================= Просторові запити =======================

    fun camerasNear(center: LatLon, radiusM: Double): List<CameraPoi> {
        val b = Geo.bbox(center, radiusM)
        val out = ArrayList<CameraPoi>()
        for ((info, db) in dbs()) {
            if (!intersects(info, b)) continue
            try {
                db.rawQuery(
                    "SELECT c.id,c.lat,c.lon,c.kind,c.maxspeed,c.direction FROM cameras c JOIN cameras_rtree r ON r.id=c.id " +
                        "WHERE r.min_lat<=? AND r.max_lat>=? AND r.min_lon<=? AND r.max_lon>=?",
                    arrayOf(b[1].toString(), b[0].toString(), b[3].toString(), b[2].toString())
                ).use { c ->
                    while (c.moveToNext()) {
                        out.add(
                            CameraPoi(
                                key = "osm:${c.getLong(0)}", lat = c.getDouble(1), lon = c.getDouble(2),
                                kind = parseKind(c.getString(3)),
                                maxspeed = if (c.isNull(4)) null else c.getInt(4),
                                direction = if (c.isNull(5)) null else c.getDouble(5), source = info.id
                            )
                        )
                    }
                }
            } catch (t: Throwable) {
                log.throttled("cam_q", 60_000, "E", LogCat.DB, "Запит камер: ${t.message}")
            }
        }
        return out.filter { Geo.distance(center.lat, center.lon, it.lat, it.lon) <= radiusM }.distinctBy { it.key }
    }

    fun edgesNear(center: LatLon, radiusM: Double): List<RoadEdge> {
        val b = Geo.bbox(center, radiusM)
        val out = ArrayList<RoadEdge>()
        dbs().forEachIndexed { idx, (info, db) ->
            if (!intersects(info, b)) return@forEachIndexed
            try {
                db.rawQuery(
                    "SELECT e.id,e.a,e.b,e.length,e.highway,e.oneway,e.maxspeed,e.surface,e.unpaved,e.bridge,e.tunnel,e.name,e.geom " +
                        "FROM graph_edges e JOIN edges_rtree r ON r.id=e.id " +
                        "WHERE r.min_lat<=? AND r.max_lat>=? AND r.min_lon<=? AND r.max_lon>=?",
                    arrayOf(b[1].toString(), b[0].toString(), b[3].toString(), b[2].toString())
                ).use { c -> while (c.moveToNext()) out.add(readEdge(idx, c)) }
            } catch (t: Throwable) {
                log.throttled("edge_q", 60_000, "E", LogCat.DB, "Запит доріг: ${t.message}")
            }
        }
        return out
    }

    /** Ребра графа, що виходять з вузла (усі регіони; id вузлів — OSM id, спільні між регіонами). */
    fun edgesFrom(node: Long): List<RoadEdge> {
        val out = ArrayList<RoadEdge>()
        dbs().forEachIndexed { idx, (_, db) ->
            db.rawQuery(
                "SELECT id,a,b,length,highway,oneway,maxspeed,surface,unpaved,bridge,tunnel,name,geom FROM graph_edges WHERE a=? OR b=?",
                arrayOf(node.toString(), node.toString())
            ).use { c -> while (c.moveToNext()) out.add(readEdge(idx, c)) }
        }
        return out
    }

    fun node(id: Long): LatLon? {
        for ((_, db) in dbs()) {
            db.rawQuery("SELECT lat,lon FROM graph_nodes WHERE id=?", arrayOf(id.toString())).use { c ->
                if (c.moveToFirst()) return LatLon(c.getDouble(0), c.getDouble(1))
            }
        }
        return null
    }

    private fun readEdge(idx: Int, c: android.database.Cursor) = RoadEdge(
        region = idx, id = c.getLong(0), a = c.getLong(1), b = c.getLong(2), length = c.getDouble(3),
        highway = c.getString(4) ?: "unclassified", oneway = c.getInt(5),
        maxspeed = if (c.isNull(6)) null else c.getInt(6), surface = c.getString(7),
        unpaved = c.getInt(8) == 1, bridge = c.getInt(9) == 1, tunnel = c.getInt(10) == 1,
        name = c.getString(11), geom = Geo.decodePolyline(c.getString(12))
    )

    /** Повнотекстовий офлайн-пошук адрес (FTS5, префіксний). */
    fun search(query: String, near: LatLon?, limit: Int = 60): List<Place> {
        val terms = query.trim().split(Regex("[\\s,]+")).filter { it.isNotBlank() }
            .map { it.replace("\"", "") }
        if (terms.isEmpty()) return emptyList()
        val match = terms.joinToString(" ") { "\"$it\"*" }
        val out = ArrayList<Place>()
        for ((_, db) in dbs()) {
            try {
                db.rawQuery(
                    "SELECT p.id,p.name,p.name_latin,p.kind,p.lat,p.lon,p.addr,p.settlement FROM places_fts f " +
                        "JOIN places p ON p.id=f.rowid WHERE places_fts MATCH ? LIMIT ?",
                    arrayOf(match, (limit * 2).toString())
                ).use { c -> while (c.moveToNext()) out.add(readPlace(c)) }
            } catch (t: Throwable) {
                log.throttled("search_q", 10_000, "E", LogCat.DB, "Пошук: ${t.message}")
            }
        }
        val kindRank = mapOf("city" to 0, "town" to 1, "village" to 2, "street" to 3, "address" to 4)
        return out.sortedWith(
            compareBy<Place>({ kindRank[it.kind] ?: 5 }, { p -> near?.let { Geo.distance(it.lat, it.lon, p.lat, p.lon) } ?: 0.0 })
        ).take(limit)
    }

    fun settlementsNear(center: LatLon, radiusM: Double): List<Place> {
        val b = Geo.bbox(center, radiusM)
        val out = ArrayList<Place>()
        for ((info, db) in dbs()) {
            if (!intersects(info, b)) continue
            try {
                db.rawQuery(
                    "SELECT id,name,name_latin,kind,lat,lon,addr,settlement FROM places WHERE kind IN ('city','town','village','hamlet') " +
                        "AND lat BETWEEN ? AND ? AND lon BETWEEN ? AND ?",
                    arrayOf(b[0].toString(), b[1].toString(), b[2].toString(), b[3].toString())
                ).use { c -> while (c.moveToNext()) out.add(readPlace(c)) }
            } catch (_: Throwable) {
            }
        }
        return out
    }

    private fun readPlace(c: android.database.Cursor) = Place(
        c.getLong(0), c.getString(1) ?: "", c.getString(2), c.getString(3) ?: "",
        c.getDouble(4), c.getDouble(5), c.getString(6), c.getString(7)
    )

    /** Координати базової станції з таблиці cells (імпорт OpenCellID). */
    fun cellLocation(mcc: Int, mnc: Int, area: Int, cid: Long): Pair<LatLon, Double>? {
        for ((_, db) in dbs()) {
            try {
                db.rawQuery(
                    "SELECT lat,lon,range FROM cells WHERE mcc=? AND mnc=? AND area=? AND cid=? LIMIT 1",
                    arrayOf(mcc.toString(), mnc.toString(), area.toString(), cid.toString())
                ).use { c ->
                    if (c.moveToFirst()) return LatLon(c.getDouble(0), c.getDouble(1)) to c.getDouble(2).coerceAtLeast(300.0)
                }
            } catch (_: Throwable) {
            }
        }
        return null
    }

    /** Чи лежить точка в межах хоч одного встановленого регіону (геофенс проти «телепортацій»). */
    fun isInsideAnyRegion(p: LatLon, marginDeg: Double = 0.5): Boolean {
        val list = _installed.value
        if (list.isEmpty()) return true
        return list.any {
            p.lon >= it.bbox[0] - marginDeg && p.lat >= it.bbox[1] - marginDeg &&
                p.lon <= it.bbox[2] + marginDeg && p.lat <= it.bbox[3] + marginDeg
        }
    }

    private fun intersects(info: RegionInfo, b: DoubleArray): Boolean =
        !(b[1] < info.bbox[1] || b[0] > info.bbox[3] || b[3] < info.bbox[0] || b[2] > info.bbox[2])

    private fun parseKind(s: String?) = when (s) {
        "speed" -> CameraKind.SPEED
        "redlight" -> CameraKind.REDLIGHT
        "average" -> CameraKind.AVERAGE
        else -> CameraKind.CCTV
    }

    companion object {
        fun httpGet(url: String, timeoutMs: Int = 30_000): String {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "OfflineAutoNav/1.0 (Android offline navigator)")
            try {
                val code = conn.responseCode
                if (code !in 200..299) throw IllegalStateException("HTTP $code")
                return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } finally {
                conn.disconnect()
            }
        }

        /** Розпакування з захистом від zip-slip. */
        fun unzipTo(input: InputStream, dest: File) {
            val canonicalDest = dest.canonicalPath + File.separator
            ZipInputStream(input.buffered()).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val out = File(dest, entry.name)
                    if (!out.canonicalPath.startsWith(canonicalDest)) {
                        throw SecurityException("Небезпечний шлях у архіві: ${entry.name}")
                    }
                    if (entry.isDirectory) {
                        out.mkdirs()
                    } else {
                        out.parentFile?.mkdirs()
                        out.outputStream().use { zis.copyTo(it, 64 * 1024) }
                    }
                    zis.closeEntry()
                }
            }
        }
    }
}
