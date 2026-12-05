package ua.offlineautonav.data

import io.requery.android.database.sqlite.SQLiteDatabase
import ua.offlineautonav.core.BlackBoxLogger
import ua.offlineautonav.core.LogCat
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors

/**
 * Мінімальний локальний HTTP-сервер тайлів (127.0.0.1) для MapLibre:
 *   /tiles/{regionId}/{z}/{x}/{y}.pbf  — векторні тайли з tiles.mbtiles (схема OpenMapTiles, TMS)
 *   /fonts/{fontstack}/{range}.pbf     — гліфи шрифтів з пакета регіону
 * Працює повністю офлайн і однаково на Android 8.1 та 16.
 */
class LocalTileServer(
    private val regions: RegionRepository,
    private val fontsFallbackDir: File,
    private val log: BlackBoxLogger,
    private val assets: android.content.res.AssetManager? = null
) {
    private var server: ServerSocket? = null
    private val pool = Executors.newFixedThreadPool(4)
    private val mbtiles = HashMap<String, SQLiteDatabase>()
    private companion object { const val MIN_GLYPH_BYTES = 4000 }
    @Volatile var port: Int = 0
        private set

    val baseUrl: String get() = "http://127.0.0.1:$port"

    fun start() {
        if (server != null) return
        val s = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        server = s
        port = s.localPort
        log.i(LogCat.SYSTEM, "Локальний сервер тайлів: порт $port")
        Thread({
            while (!s.isClosed) {
                try {
                    val client = s.accept()
                    pool.execute { handle(client) }
                } catch (_: Throwable) {
                }
            }
        }, "tile-server").apply { isDaemon = true }.start()
    }

    /** Закрити відкриті mbtiles (після зміни набору регіонів). */
    fun invalidate() {
        synchronized(mbtiles) {
            mbtiles.values.forEach { runCatching { it.close() } }
            mbtiles.clear()
        }
    }

    private fun handle(socket: Socket) {
        socket.use { sock ->
            try {
                sock.soTimeout = 10_000
                val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                val requestLine = reader.readLine() ?: return
                while (true) {
                    val l = reader.readLine() ?: break
                    if (l.isEmpty()) break
                }
                val path = URLDecoder.decode(requestLine.split(" ").getOrNull(1) ?: "/", "UTF-8")
                val out = sock.getOutputStream()
                when {
                    path.startsWith("/tiles/") -> serveTile(path, out)
                    path.startsWith("/fonts/") -> serveFont(path, out)
                    else -> respond(out, 404, "text/plain", "not found".toByteArray(), false)
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun serveTile(path: String, out: OutputStream) {
        // /tiles/{id}/{z}/{x}/{y}.pbf
        val parts = path.removePrefix("/tiles/").removeSuffix(".pbf").split('/')
        if (parts.size != 4) return respond(out, 400, "text/plain", ByteArray(0), false)
        val id = parts[0]
        val z = parts[1].toIntOrNull() ?: return respond(out, 400, "text/plain", ByteArray(0), false)
        val x = parts[2].toIntOrNull() ?: return respond(out, 400, "text/plain", ByteArray(0), false)
        val y = parts[3].toIntOrNull() ?: return respond(out, 400, "text/plain", ByteArray(0), false)
        val db = openMbtiles(id) ?: return respond(out, 404, "text/plain", ByteArray(0), false)
        val tmsY = (1 shl z) - 1 - y
        var data: ByteArray? = null
        synchronized(db) {
            db.rawQuery(
                "SELECT tile_data FROM tiles WHERE zoom_level=? AND tile_column=? AND tile_row=?",
                arrayOf(z.toString(), x.toString(), tmsY.toString())
            ).use { c -> if (c.moveToFirst()) data = c.getBlob(0) }
        }
        val bytes = data
        if (bytes == null) {
            respond(out, 204, "application/x-protobuf", ByteArray(0), false)
        } else {
            val gz = bytes.size > 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()
            respond(out, 200, "application/x-protobuf", bytes, gz)
        }
    }

    private fun serveFont(path: String, out: OutputStream) {
        val rel = path.removePrefix("/fonts/")
        val stack = rel.substringBefore('/')
        val range = rel.substringAfter('/')
        // Захист від виходу за межі теки шрифтів: лише безпечні назви та діапазон виду 0-255.pbf
        if (!Regex("^[A-Za-z0-9 ,_-]{1,200}$").matches(stack) || !Regex("^[0-9]{1,5}-[0-9]{1,5}[.]pbf$").matches(range)) {
            return respond(out, 400, "text/plain", ByteArray(0), false)
        }
        // 1) Шрифти, вшиті в APK (завжди справні). 2) Шрифти з пакета регіону (лише справжні, не заглушки).
        for (font in stack.split(',')) {
            val bytes = runCatching { assets?.open("fonts/${font.trim()}/$range")?.use { it.readBytes() } }.getOrNull()
            if (bytes != null && bytes.size > MIN_GLYPH_BYTES) {
                return respond(out, 200, "application/x-protobuf", bytes, false)
            }
        }
        val candidates = ArrayList<File>()
        for (font in stack.split(',')) {
            for (r in regions.installed.value) candidates.add(File(r.dir, "fonts/${font.trim()}/$range"))
            candidates.add(File(fontsFallbackDir, "${font.trim()}/$range"))
        }
        val f = candidates.firstOrNull { it.exists() && it.length() > MIN_GLYPH_BYTES }
        if (f == null) {
            respond(out, 404, "text/plain", ByteArray(0), false)
        } else {
            respond(out, 200, "application/x-protobuf", f.readBytes(), false)
        }
    }

    private fun openMbtiles(id: String): SQLiteDatabase? {
        synchronized(mbtiles) {
            mbtiles[id]?.let { return it }
            val info = regions.installed.value.firstOrNull { it.id == id } ?: return null
            if (!info.tilesFile.exists()) return null
            return try {
                SQLiteDatabase.openDatabase(info.tilesFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).also { mbtiles[id] = it }
            } catch (t: Throwable) {
                log.e(LogCat.DB, "Не вдалося відкрити тайли $id", t)
                null
            }
        }
    }

    private fun respond(out: OutputStream, code: Int, type: String, body: ByteArray, gzip: Boolean) {
        val status = when (code) {
            200 -> "OK"; 204 -> "No Content"; 400 -> "Bad Request"; else -> "Not Found"
        }
        val header = StringBuilder()
            .append("HTTP/1.1 $code $status\r\n")
            .append("Content-Type: $type\r\n")
            .append("Content-Length: ${body.size}\r\n")
            .append("Access-Control-Allow-Origin: *\r\n")
            .append("Cache-Control: max-age=86400\r\n")
            .apply { if (gzip) append("Content-Encoding: gzip\r\n") }
            .append("Connection: close\r\n\r\n")
        out.write(header.toString().toByteArray())
        out.write(body)
        out.flush()
    }
}
