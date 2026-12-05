package ua.offlineautonav.core

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import ua.offlineautonav.data.LogEntry
import ua.offlineautonav.data.UserDatabase
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue

/** Категорії журналу «Чорна скринька». */
object LogCat {
    const val GNSS = "GNSS"
    const val REB = "РЕБ"
    const val CAN = "CAN"
    const val IMU = "ГІРОСКОП"
    const val CAMERA = "КАМЕРА"
    const val NAV = "НАВІГАЦІЯ"
    const val RADAR = "РАДАРИ"
    const val DB = "БАЗИ"
    const val LEARN = "НАВЧАННЯ"
    const val SYSTEM = "СИСТЕМА"
    const val MOCK = "MOCK"
    val all = listOf(GNSS, REB, CAN, IMU, CAMERA, NAV, RADAR, DB, LEARN, SYSTEM, MOCK)
}

/**
 * Журнал подій: кільцевий буфер у пам'яті для UI + пакетний запис у telemetry_logs.
 */
class BlackBoxLogger(private val context: Context, private val db: UserDatabase) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pending = ConcurrentLinkedQueue<LogEntry>()
    private val ring = ArrayDeque<LogEntry>()
    private val _recent = MutableStateFlow<List<LogEntry>>(emptyList())
    val recent: StateFlow<List<LogEntry>> = _recent.asStateFlow()
    private val lastByKey = HashMap<String, Long>()

    init {
        scope.launch {
            while (true) {
                delay(3000)
                flush()
            }
        }
    }

    fun i(cat: String, msg: String) = log("I", cat, msg)
    fun w(cat: String, msg: String) = log("W", cat, msg)
    fun e(cat: String, msg: String, t: Throwable? = null) =
        log("E", cat, if (t != null) "$msg: ${t.javaClass.simpleName}: ${t.message}" else msg)

    /** Запис не частіше ніж раз на [intervalMs] для однакового ключа (щоб не засмічувати журнал). */
    fun throttled(key: String, intervalMs: Long, level: String, cat: String, msg: String) {
        val now = System.currentTimeMillis()
        synchronized(lastByKey) {
            val last = lastByKey[key] ?: 0L
            if (now - last < intervalMs) return
            lastByKey[key] = now
        }
        log(level, cat, msg)
    }

    fun log(level: String, cat: String, msg: String) {
        val e = LogEntry(System.currentTimeMillis(), level, cat, msg)
        pending.add(e)
        synchronized(ring) {
            ring.addFirst(e)
            while (ring.size > 1500) ring.removeLast()
            _recent.value = ring.toList()
        }
        when (level) {
            "E" -> Log.e("OAN/$cat", msg)
            "W" -> Log.w("OAN/$cat", msg)
            else -> Log.i("OAN/$cat", msg)
        }
    }

    fun flush() {
        val batch = ArrayList<LogEntry>()
        while (true) {
            val e = pending.poll() ?: break
            batch.add(e)
        }
        if (batch.isNotEmpty()) {
            try {
                db.insertLogs(batch)
            } catch (t: Throwable) {
                Log.e("OAN", "Не вдалося записати журнал", t)
            }
        }
    }

    fun clear() {
        synchronized(ring) {
            ring.clear(); _recent.value = emptyList()
        }
        scope.launch { db.clearLogs() }
    }

    /** Експорт журналу у файл CSV або TXT (повертає файл у каталозі експорту). */
    fun export(csv: Boolean, limit: Int = 100_000): File {
        flush()
        val entries = db.logs(limit).reversed()
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "export").apply { mkdirs() }
        val file = File(dir, "blackbox_$stamp.${if (csv) "csv" else "txt"}")
        file.bufferedWriter(Charsets.UTF_8).use { w ->
            if (csv) {
                w.write("﻿час;рівень;категорія;подія\n")
                for (e in entries) {
                    w.write("${fmt.format(Date(e.ts))};${e.level};${e.category};\"${e.message.replace("\"", "\"\"")}\"\n")
                }
            } else {
                for (e in entries) {
                    w.write("${fmt.format(Date(e.ts))} [${e.level}] ${e.category}: ${e.message}\n")
                }
            }
        }
        return file
    }
}
