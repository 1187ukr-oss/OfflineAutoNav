package ua.offlineautonav.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import io.requery.android.database.sqlite.SQLiteDatabase
import io.requery.android.database.sqlite.SQLiteOpenHelper
import ua.offlineautonav.core.Geo
import ua.offlineautonav.core.LatLon

/** Типи поправок самонавчання. */
enum class CorrectionType { FALSE_RADAR, SPEED_LIMIT, NEW_RADAR, NEW_SIGN }

data class Bookmark(val id: Long, val name: String, val lat: Double, val lon: Double, val created: Long)

data class LearnedCorrection(
    val id: Long = 0,
    val type: CorrectionType,
    val lat: Double,
    val lon: Double,
    val bearing: Double?,
    val value: Int?,
    val created: Long = System.currentTimeMillis(),
    val sourceDevice: String = "",
    val verified: Boolean = false,
    val note: String = ""
)

data class OffroadTrack(
    val id: Long,
    val name: String,
    val created: Long,
    val lengthM: Double,
    val points: List<LatLon>
)

data class LogEntry(val ts: Long, val level: String, val category: String, val message: String)

data class SyncedCamera(val osmId: Long, val lat: Double, val lon: Double, val kind: String, val maxspeed: Int?, val direction: Double?)

/**
 * Локальна БД користувача (не перезаписується при оновленні регіонів):
 * закладки, самонавчання, ґрунтові треки, журнал, семпли, синхронізовані камери.
 */
class UserDatabase(context: Context) : SQLiteOpenHelper(context, DB_NAME, null as SQLiteDatabase.CursorFactory?, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        createSchema(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        createSchema(db)
    }

    private fun createSchema(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS bookmarks(
                id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL,
                lat REAL NOT NULL, lon REAL NOT NULL, created INTEGER NOT NULL)"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS learned_corrections(
                id INTEGER PRIMARY KEY AUTOINCREMENT, type TEXT NOT NULL,
                lat REAL NOT NULL, lon REAL NOT NULL, bearing REAL, value INTEGER,
                created INTEGER NOT NULL, source_device TEXT, verified INTEGER DEFAULT 0, note TEXT)"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_corr_latlon ON learned_corrections(lat, lon)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS learned_offroad_tracks(
                id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT, created INTEGER NOT NULL,
                length_m REAL NOT NULL, points TEXT NOT NULL,
                min_lat REAL, max_lat REAL, min_lon REAL, max_lon REAL)"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS telemetry_logs(
                id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL,
                level TEXT, category TEXT, message TEXT)"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_logs_ts ON telemetry_logs(ts)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS learning_samples(
                id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, file TEXT NOT NULL,
                label TEXT, lat REAL, lon REAL, meta TEXT)"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS synced_cameras(
                osm_id INTEGER PRIMARY KEY, lat REAL NOT NULL, lon REAL NOT NULL,
                kind TEXT NOT NULL, maxspeed INTEGER, direction REAL, updated INTEGER)"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_synced_latlon ON synced_cameras(lat, lon)")
    }

    // ---------- Закладки ----------
    fun addBookmark(name: String, lat: Double, lon: Double): Long {
        val cv = ContentValues().apply {
            put("name", name); put("lat", lat); put("lon", lon); put("created", System.currentTimeMillis())
        }
        return writableDatabase.insert("bookmarks", null, cv)
    }

    fun bookmarks(): List<Bookmark> = query("SELECT id,name,lat,lon,created FROM bookmarks ORDER BY created DESC") {
        Bookmark(it.getLong(0), it.getString(1), it.getDouble(2), it.getDouble(3), it.getLong(4))
    }

    fun deleteBookmark(id: Long) {
        writableDatabase.delete("bookmarks", "id=?", arrayOf(id.toString()))
    }

    // ---------- Самонавчання ----------
    fun addCorrection(c: LearnedCorrection): Long {
        val cv = ContentValues().apply {
            put("type", c.type.name); put("lat", c.lat); put("lon", c.lon)
            if (c.bearing != null) put("bearing", c.bearing) else putNull("bearing")
            if (c.value != null) put("value", c.value) else putNull("value")
            put("created", c.created); put("source_device", c.sourceDevice)
            put("verified", if (c.verified) 1 else 0); put("note", c.note)
        }
        return writableDatabase.insert("learned_corrections", null, cv)
    }

    fun correctionsNear(center: LatLon, radiusM: Double, type: CorrectionType? = null): List<LearnedCorrection> {
        val b = Geo.bbox(center, radiusM)
        val args = mutableListOf(b[0].toString(), b[1].toString(), b[2].toString(), b[3].toString())
        var sql = "SELECT id,type,lat,lon,bearing,value,created,source_device,verified,note FROM learned_corrections " +
            "WHERE lat BETWEEN ? AND ? AND lon BETWEEN ? AND ?"
        if (type != null) {
            sql += " AND type=?"; args.add(type.name)
        }
        return query(sql, args.toTypedArray()) { readCorrection(it) }
            .filter { Geo.distance(center.lat, center.lon, it.lat, it.lon) <= radiusM }
    }

    fun allCorrections(): List<LearnedCorrection> =
        query("SELECT id,type,lat,lon,bearing,value,created,source_device,verified,note FROM learned_corrections") { readCorrection(it) }

    fun markCorrectionVerified(id: Long) {
        writableDatabase.execSQL("UPDATE learned_corrections SET verified=1 WHERE id=?", arrayOf<Any?>(id))
    }

    private fun readCorrection(c: Cursor) = LearnedCorrection(
        id = c.getLong(0),
        type = CorrectionType.values().firstOrNull { it.name == c.getString(1) } ?: CorrectionType.NEW_SIGN,
        lat = c.getDouble(2), lon = c.getDouble(3),
        bearing = if (c.isNull(4)) null else c.getDouble(4),
        value = if (c.isNull(5)) null else c.getInt(5),
        created = c.getLong(6), sourceDevice = c.getString(7) ?: "",
        verified = c.getInt(8) == 1, note = c.getString(9) ?: ""
    )

    // ---------- Ґрунтові треки ----------
    fun saveOffroadTrack(name: String, points: List<LatLon>, created: Long = System.currentTimeMillis()): Long {
        if (points.size < 2) return -1
        val cv = ContentValues().apply {
            put("name", name); put("created", created)
            put("length_m", Geo.polylineLength(points)); put("points", Geo.encodePolyline(points))
            put("min_lat", points.minOf { it.lat }); put("max_lat", points.maxOf { it.lat })
            put("min_lon", points.minOf { it.lon }); put("max_lon", points.maxOf { it.lon })
        }
        return writableDatabase.insert("learned_offroad_tracks", null, cv)
    }

    fun tracksInBox(minLat: Double, maxLat: Double, minLon: Double, maxLon: Double): List<OffroadTrack> =
        query(
            "SELECT id,name,created,length_m,points FROM learned_offroad_tracks " +
                "WHERE max_lat>=? AND min_lat<=? AND max_lon>=? AND min_lon<=?",
            arrayOf(minLat.toString(), maxLat.toString(), minLon.toString(), maxLon.toString())
        ) { readTrack(it) }

    fun lastTrack(): OffroadTrack? =
        query("SELECT id,name,created,length_m,points FROM learned_offroad_tracks ORDER BY created DESC LIMIT 1") { readTrack(it) }
            .firstOrNull()

    fun trackExists(created: Long, lengthM: Double): Boolean =
        query(
            "SELECT COUNT(*) FROM learned_offroad_tracks WHERE created=? AND ABS(length_m-?)<1",
            arrayOf(created.toString(), lengthM.toString())
        ) { it.getInt(0) }.firstOrNull()?.let { it > 0 } ?: false

    private fun readTrack(c: Cursor) = OffroadTrack(
        c.getLong(0), c.getString(1) ?: "", c.getLong(2), c.getDouble(3), Geo.decodePolyline(c.getString(4))
    )

    // ---------- Журнал ----------
    fun insertLogs(entries: List<LogEntry>) {
        if (entries.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (e in entries) {
                db.execSQL(
                    "INSERT INTO telemetry_logs(ts,level,category,message) VALUES(?,?,?,?)",
                    arrayOf<Any?>(e.ts, e.level, e.category, e.message)
                )
            }
            // Обмеження розміру чорної скриньки (магнітоли мають мало пам'яті): останні 40 000 записів ≈ 4–5 МБ
            db.execSQL("DELETE FROM telemetry_logs WHERE id < (SELECT MAX(id) - 40000 FROM telemetry_logs)")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun logs(limit: Int, category: String? = null): List<LogEntry> {
        val sql = if (category == null)
            "SELECT ts,level,category,message FROM telemetry_logs ORDER BY id DESC LIMIT $limit"
        else "SELECT ts,level,category,message FROM telemetry_logs WHERE category=? ORDER BY id DESC LIMIT $limit"
        return query(sql, if (category == null) null else arrayOf(category)) {
            LogEntry(it.getLong(0), it.getString(1) ?: "", it.getString(2) ?: "", it.getString(3) ?: "")
        }
    }

    fun clearLogs() {
        writableDatabase.execSQL("DELETE FROM telemetry_logs")
    }

    // ---------- Семпли навчання ----------
    fun addSample(file: String, label: String, lat: Double?, lon: Double?, meta: String): Long {
        val cv = ContentValues().apply {
            put("ts", System.currentTimeMillis()); put("file", file); put("label", label)
            if (lat != null) put("lat", lat) else putNull("lat")
            if (lon != null) put("lon", lon) else putNull("lon")
            put("meta", meta)
        }
        return writableDatabase.insert("learning_samples", null, cv)
    }

    fun sampleExists(file: String): Boolean =
        query("SELECT COUNT(*) FROM learning_samples WHERE file=?", arrayOf(file)) { it.getInt(0) }.firstOrNull()?.let { it > 0 } ?: false

    // ---------- Синхронізовані з OSM камери ----------
    fun upsertSyncedCameras(list: List<SyncedCamera>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val now = System.currentTimeMillis()
            for (c in list) {
                db.execSQL(
                    "INSERT OR REPLACE INTO synced_cameras(osm_id,lat,lon,kind,maxspeed,direction,updated) VALUES(?,?,?,?,?,?,?)",
                    arrayOf<Any?>(c.osmId, c.lat, c.lon, c.kind, c.maxspeed, c.direction, now)
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun syncedCamerasNear(center: LatLon, radiusM: Double): List<SyncedCamera> {
        val b = Geo.bbox(center, radiusM)
        return query(
            "SELECT osm_id,lat,lon,kind,maxspeed,direction FROM synced_cameras WHERE lat BETWEEN ? AND ? AND lon BETWEEN ? AND ?",
            arrayOf(b[0].toString(), b[1].toString(), b[2].toString(), b[3].toString())
        ) {
            SyncedCamera(
                it.getLong(0), it.getDouble(1), it.getDouble(2), it.getString(3),
                if (it.isNull(4)) null else it.getInt(4), if (it.isNull(5)) null else it.getDouble(5)
            )
        }
    }

    fun counts(): IntArray {
        fun cnt(t: String) = query("SELECT COUNT(*) FROM $t") { it.getInt(0) }.firstOrNull() ?: 0
        return intArrayOf(cnt("learned_corrections"), cnt("learned_offroad_tracks"), cnt("bookmarks"), cnt("learning_samples"))
    }

    fun <T> query(sql: String, args: Array<String>? = null, map: (Cursor) -> T): List<T> {
        val out = ArrayList<T>()
        readableDatabase.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) out.add(map(c))
        }
        return out
    }

    companion object {
        const val DB_NAME = "user_knowledge.db"
        const val DB_VERSION = 1
    }
}
