package ua.offlineautonav.diag

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Журнал із ротацією: log_current.txt (до 2 МБ) і log_prev.txt. */
object Log {
    private var dir: File? = null
    private var lowMode = false
    private var lastCheck = 0L
    private val df = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    private const val MAX = 2L * 1024 * 1024

    fun init(ctx: Context) {
        try {
            dir = File(ctx.applicationContext.filesDir, "diag").also { it.mkdirs() }
        } catch (_: Throwable) {
        }
    }

    fun dir(ctx: Context): File {
        if (dir == null) init(ctx)
        return dir ?: File(ctx.filesDir, "diag")
    }

    @Synchronized
    fun w(msg: String, important: Boolean = false) {
        try {
            val d = dir ?: return
            val now = System.currentTimeMillis()
            if (now - lastCheck > 60000) {
                lastCheck = now
                val low = d.usableSpace < 200L * 1024 * 1024
                if (low && !lowMode) {
                    lowMode = true
                    raw("УВАГА: мало вільного місця (<200 МБ), пишемо лише підсумковий режим")
                } else if (!low) lowMode = false
            }
            if (lowMode && !important) return
            raw(msg)
        } catch (_: Throwable) {
        }
    }

    fun e(msg: String, t: Throwable) =
        w("ПОМИЛКА $msg: ${t.javaClass.simpleName}: ${t.message}", true)

    private fun raw(msg: String) {
        val d = dir ?: return
        val f = File(d, "log_current.txt")
        if (f.length() > MAX) {
            val p = File(d, "log_prev.txt")
            p.delete()
            f.renameTo(p)
        }
        f.appendText(df.format(Date()) + " " + msg.take(4000) + "\n")
    }

    @Synchronized
    fun clear(ctx: Context) {
        try {
            dir(ctx).listFiles()?.forEach { it.delete() }
            File(ctx.cacheDir, "report").listFiles()?.forEach { it.delete() }
        } catch (_: Throwable) {
        }
    }

    fun totalSize(ctx: Context): Long =
        try { dir(ctx).listFiles()?.sumOf { it.length() } ?: 0L } catch (_: Throwable) { 0L }
}

/** Лічильники та останні значення в пам'яті, періодично зберігаються в SharedPreferences. */
object Stats {
    private val map = LinkedHashMap<String, String>()
    private var prefs: android.content.SharedPreferences? = null

    @Synchronized
    fun init(ctx: Context) {
        if (prefs != null) return
        try {
            val p = ctx.applicationContext.getSharedPreferences("stats", Context.MODE_PRIVATE)
            prefs = p
            for ((k, v) in p.all) if (v is String) map[k] = v
        } catch (_: Throwable) {
        }
    }

    @Synchronized fun get(k: String): String? = map[k]
    @Synchronized fun put(k: String, v: String) { map[k] = v.take(500) }
    @Synchronized fun num(k: String): Double = map[k]?.toDoubleOrNull() ?: 0.0
    @Synchronized fun inc(k: String, d: Double = 1.0) { map[k] = fmtNum(num(k) + d) }
    @Synchronized fun maxD(k: String, v: Double) { if (v > num(k) || map[k] == null) map[k] = fmtNum(v) }
    @Synchronized fun withPrefix(p: String): List<Pair<String, String>> =
        map.filterKeys { it.startsWith(p) }.map { it.key.removePrefix(p) to it.value }

    @Synchronized
    fun flush() {
        try {
            val e = prefs?.edit() ?: return
            e.clear()
            for ((k, v) in map) e.putString(k, v)
            e.apply()
        } catch (_: Throwable) {
        }
    }

    @Synchronized
    fun clear() {
        map.clear()
        try { prefs?.edit()?.clear()?.apply() } catch (_: Throwable) {}
    }

    private fun fmtNum(d: Double) = if (d == Math.floor(d) && Math.abs(d) < 1e15) d.toLong().toString() else d.toString()
}

fun fmt1(d: Double): String = String.format(Locale.US, "%.1f", d)

fun fmtDur(ms: Long): String {
    val m = ms / 60000
    val h = m / 60
    val d = h / 24
    return when {
        d > 0 -> "$d д ${h % 24} год ${m % 60} хв"
        h > 0 -> "$h год ${m % 60} хв"
        else -> "$m хв"
    }
}

fun fmtSize(b: Long): String = if (b >= 1024 * 1024) fmt1(b / 1048576.0) + " МБ" else (b / 1024).toString() + " КБ"

inline fun <T> safe(def: T, f: () -> T): T = try { f() } catch (_: Throwable) { def }
