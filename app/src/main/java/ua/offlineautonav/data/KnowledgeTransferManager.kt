package ua.offlineautonav.data

import android.content.Context
import android.net.Uri
import android.os.Build
import io.requery.android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import ua.offlineautonav.core.BlackBoxLogger
import ua.offlineautonav.core.Geo
import ua.offlineautonav.core.LatLon
import ua.offlineautonav.core.LogCat
import ua.offlineautonav.core.SettingsStore
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Міграція знань між пристроями (Xiaomi 17 → Teyes CC2):
 * .zip з manifest.json, knowledge.db (поправки, треки, закладки, семпли) та папкою learning_samples/.
 */
class KnowledgeTransferManager(
    private val context: Context,
    private val db: UserDatabase,
    private val settings: SettingsStore,
    private val log: BlackBoxLogger
) {
    val samplesDir: File get() = File(context.filesDir, "learning_samples").apply { mkdirs() }

    fun suggestedFileName(): String =
        "knowledge_${Build.MODEL.replace(Regex("[^A-Za-z0-9]"), "")}_" +
            SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date()) + ".zip"

    /** Експорт пакета знань у потік (SAF). Повертає короткий опис. */
    fun export(out: OutputStream): String {
        val tmpDb = File(context.cacheDir, "knowledge_export.db")
        tmpDb.delete()
        val k = SQLiteDatabase.openOrCreateDatabase(tmpDb.absolutePath, null)
        var nCorr = 0
        var nTracks = 0
        var nBook = 0
        var nSamples = 0
        try {
            k.execSQL("CREATE TABLE learned_corrections(type TEXT, lat REAL, lon REAL, bearing REAL, value INTEGER, created INTEGER, source_device TEXT, verified INTEGER, note TEXT)")
            k.execSQL("CREATE TABLE learned_offroad_tracks(name TEXT, created INTEGER, length_m REAL, points TEXT)")
            k.execSQL("CREATE TABLE bookmarks(name TEXT, lat REAL, lon REAL, created INTEGER)")
            k.execSQL("CREATE TABLE learning_samples(ts INTEGER, file TEXT, label TEXT, lat REAL, lon REAL, meta TEXT)")
            k.beginTransaction()
            for (c in db.allCorrections()) {
                k.execSQL(
                    "INSERT INTO learned_corrections VALUES(?,?,?,?,?,?,?,?,?)",
                    arrayOf<Any?>(c.type.name, c.lat, c.lon, c.bearing, c.value, c.created,
                        c.sourceDevice.ifEmpty { settings.value.deviceId }, if (c.verified) 1 else 0, c.note)
                )
                nCorr++
            }
            db.query("SELECT name,created,length_m,points FROM learned_offroad_tracks") {
                arrayOf<Any?>(it.getString(0), it.getLong(1), it.getDouble(2), it.getString(3))
            }.forEach { k.execSQL("INSERT INTO learned_offroad_tracks VALUES(?,?,?,?)", it); nTracks++ }
            db.bookmarks().forEach {
                k.execSQL("INSERT INTO bookmarks VALUES(?,?,?,?)", arrayOf<Any?>(it.name, it.lat, it.lon, it.created)); nBook++
            }
            db.query("SELECT ts,file,label,lat,lon,meta FROM learning_samples") {
                arrayOf<Any?>(it.getLong(0), it.getString(1), it.getString(2),
                    if (it.isNull(3)) null else it.getDouble(3), if (it.isNull(4)) null else it.getDouble(4), it.getString(5))
            }.forEach { k.execSQL("INSERT INTO learning_samples VALUES(?,?,?,?,?,?)", it); nSamples++ }
            k.setTransactionSuccessful()
        } finally {
            if (k.inTransaction()) k.endTransaction()
            k.close()
        }

        val manifest = JSONObject()
            .put("kind", "offlineautonav-knowledge")
            .put("format", 1)
            .put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("deviceId", settings.value.deviceId)
            .put("created", System.currentTimeMillis())
            .put("corrections", nCorr).put("tracks", nTracks).put("bookmarks", nBook).put("samples", nSamples)

        ZipOutputStream(out.buffered()).use { zos ->
            zos.putNextEntry(ZipEntry("manifest.json"))
            zos.write(manifest.toString(2).toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("knowledge.db"))
            tmpDb.inputStream().use { it.copyTo(zos) }
            zos.closeEntry()
            samplesDir.listFiles()?.filter { it.isFile }?.forEach { f ->
                zos.putNextEntry(ZipEntry("learning_samples/${f.name}"))
                f.inputStream().use { it.copyTo(zos) }
                zos.closeEntry()
            }
        }
        tmpDb.delete()
        val summary = "поправок $nCorr, треків $nTracks, закладок $nBook, семплів $nSamples"
        log.i(LogCat.LEARN, "Експорт пакету знань: $summary")
        return summary
    }

    /** Імпорт розпакованого пакета знань з дедуплікацією. */
    fun importFromDir(dir: File): String {
        val kFile = File(dir, "knowledge.db")
        require(kFile.exists()) { "У пакеті немає knowledge.db" }
        val k = SQLiteDatabase.openDatabase(kFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
        var addCorr = 0
        var addTracks = 0
        var addBook = 0
        var addSamples = 0
        try {
            k.rawQuery("SELECT type,lat,lon,bearing,value,created,source_device,verified,note FROM learned_corrections", null).use { c ->
                while (c.moveToNext()) {
                    val type = CorrectionType.values().firstOrNull { it.name == c.getString(0) } ?: continue
                    val lat = c.getDouble(1)
                    val lon = c.getDouble(2)
                    val value = if (c.isNull(4)) null else c.getInt(4)
                    val dup = db.correctionsNear(LatLon(lat, lon), 15.0, type).any { it.value == value }
                    if (dup) continue
                    db.addCorrection(
                        LearnedCorrection(
                            type = type, lat = lat, lon = lon,
                            bearing = if (c.isNull(3)) null else c.getDouble(3), value = value,
                            created = c.getLong(5), sourceDevice = c.getString(6) ?: "",
                            verified = c.getInt(7) == 1, note = c.getString(8) ?: ""
                        )
                    )
                    addCorr++
                }
            }
            k.rawQuery("SELECT name,created,length_m,points FROM learned_offroad_tracks", null).use { c ->
                while (c.moveToNext()) {
                    val created = c.getLong(1)
                    val len = c.getDouble(2)
                    if (db.trackExists(created, len)) continue
                    db.saveOffroadTrack(c.getString(0) ?: "Імпорт", Geo.decodePolyline(c.getString(3)), created)
                    addTracks++
                }
            }
            val existing = db.bookmarks()
            k.rawQuery("SELECT name,lat,lon,created FROM bookmarks", null).use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(0) ?: continue
                    val lat = c.getDouble(1)
                    val lon = c.getDouble(2)
                    if (existing.any { it.name == name && Geo.distance(it.lat, it.lon, lat, lon) < 10 }) continue
                    db.addBookmark(name, lat, lon)
                    addBook++
                }
            }
            k.rawQuery("SELECT ts,file,label,lat,lon,meta FROM learning_samples", null).use { c ->
                while (c.moveToNext()) {
                    val file = c.getString(1) ?: continue
                    if (db.sampleExists(file)) continue
                    db.addSample(
                        file, c.getString(2) ?: "", if (c.isNull(3)) null else c.getDouble(3),
                        if (c.isNull(4)) null else c.getDouble(4), c.getString(5) ?: ""
                    )
                    addSamples++
                }
            }
        } finally {
            k.close()
        }
        File(dir, "learning_samples").listFiles()?.forEach { f ->
            val dest = File(samplesDir, f.name)
            if (!dest.exists()) f.copyTo(dest)
        }
        val summary = "поправок +$addCorr, треків +$addTracks, закладок +$addBook, семплів +$addSamples"
        log.i(LogCat.LEARN, "Імпорт пакету знань: $summary")
        return summary
    }
}

/**
 * Універсальний імпорт .zip: пакет регіону, пакет знань, голосовий пакет або модель детектора.
 */
class PackageImporter(
    private val context: Context,
    private val regions: RegionRepository,
    private val knowledge: KnowledgeTransferManager,
    private val log: BlackBoxLogger
) {
    val voiceDir: File get() = File(context.filesDir, "voice").apply { mkdirs() }
    val modelsDir: File get() = File(context.filesDir, "models").apply { mkdirs() }

    fun import(uri: Uri): String {
        val tmpZip = File(context.cacheDir, "import_${System.currentTimeMillis()}.zip")
        context.contentResolver.openInputStream(uri)?.use { input ->
            tmpZip.outputStream().use { input.copyTo(it, 256 * 1024) }
        } ?: throw IllegalStateException("Не вдалося відкрити файл")
        try {
            val names = ZipFile(tmpZip).use { zf -> zf.entries().toList().map { it.name } }
            return when {
                names.any { it.endsWith("region.db") } -> {
                    val id = tmpZip.inputStream().use { regions.installZip(it) }
                    "регіон $id"
                }
                names.any { it == "knowledge.db" } -> {
                    val dir = File(context.cacheDir, "import_knowledge").apply { deleteRecursively(); mkdirs() }
                    tmpZip.inputStream().use { RegionRepository.unzipTo(it, dir) }
                    val s = knowledge.importFromDir(dir)
                    dir.deleteRecursively()
                    "пакет знань ($s)"
                }
                names.any { it.endsWith(".tflite") } -> {
                    val dir = File(context.cacheDir, "import_model").apply { deleteRecursively(); mkdirs() }
                    tmpZip.inputStream().use { RegionRepository.unzipTo(it, dir) }
                    dir.walkTopDown().filter { it.isFile && (it.extension == "tflite" || it.name == "labels.txt") }
                        .forEach { it.copyTo(File(modelsDir, it.name), overwrite = true) }
                    dir.deleteRecursively()
                    log.i(LogCat.CAMERA, "Модель детектора оновлено")
                    "модель детектора"
                }
                names.any { it.startsWith("voice/") || it.endsWith(".mp3") || it.endsWith(".ogg") || it.endsWith(".wav") } -> {
                    val dir = File(context.cacheDir, "import_voice").apply { deleteRecursively(); mkdirs() }
                    tmpZip.inputStream().use { RegionRepository.unzipTo(it, dir) }
                    var n = 0
                    dir.walkTopDown().filter { it.isFile && it.extension in setOf("mp3", "ogg", "wav") }
                        .forEach { it.copyTo(File(voiceDir, it.name), overwrite = true); n++ }
                    dir.deleteRecursively()
                    "голосовий пакет ($n файлів)"
                }
                else -> throw IllegalArgumentException("Невідомий тип пакета")
            }
        } finally {
            tmpZip.delete()
        }
    }
}
