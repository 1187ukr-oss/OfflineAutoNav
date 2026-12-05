package ua.offlineautonav.diag

import android.content.Context
import android.hardware.Sensor
import android.os.Build
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object ReportBuilder {

    private fun yn(b: Boolean) = if (b) "є" else "немає"

    /** Короткий людський підсумок із висновками. */
    fun verdict(ctx: Context): String {
        val sb = StringBuilder()
        sb.appendLine("ПІДСУМОК")
        sb.appendLine("Пристрій: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}); " +
            "плата ${Build.BOARD}, апаратна платформа ${Build.HARDWARE}")
        val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "?"
        val arch = when {
            abi.startsWith("x86") -> "x86"
            abi.startsWith("arm") -> "ARM"
            else -> abi
        }
        sb.appendLine("Процесор: $arch ($abi; усі: ${Build.SUPPORTED_ABIS.joinToString(", ")})")

        val fixes = Stats.num("gps_fix")
        val satMax = Stats.num("gps_sat_max").toInt()
        val usedMax = Stats.num("gps_used_max").toInt()
        val gps = when {
            fixes > 0 -> "працює (позицій ${fixes.toLong()}, супутників до $satMax, у розв'язку до $usedMax" +
                (Stats.get("constel")?.let { ", системи: $it" } ?: "") + (Stats.get("cn0_last")?.let { ", CN0 $it" } ?: "") +
                ", швидкість від GPS: ${if (Stats.get("gps_has_speed") != null) "є" else "немає"})"
            satMax > 0 -> "супутники видно (до $satMax), але позицій не було"
            Stats.get("gps_err").orEmpty().isNotEmpty() -> "не працює (${Stats.get("gps_err")})"
            else -> "не працює / даних не отримано"
        }
        sb.appendLine("GPS: $gps")
        sb.appendLine("NMEA: ${if (Stats.num("nmea_total") > 0) "є, рядків ${Stats.num("nmea_total").toLong()}, типи: ${Stats.get("nmea_types")}" else "не отримано"}")
        sb.appendLine("Гіроскоп: ${yn(Collectors.hasSensor(ctx, Sensor.TYPE_GYROSCOPE))}; " +
            "Компас: ${yn(Collectors.hasSensor(ctx, Sensor.TYPE_MAGNETIC_FIELD))}; " +
            "Акселерометр: ${yn(Collectors.hasSensor(ctx, Sensor.TYPE_ACCELEROMETER))}; " +
            "Барометр: ${yn(Collectors.hasSensor(ctx, Sensor.TYPE_PRESSURE))}")
        sb.appendLine("Камери: ${Collectors.cameraSummary(ctx)}")
        sb.appendLine("USB-пристрої: ${Collectors.usbSummary(ctx)}")
        sb.appendLine("Послідовні порти /dev: ${Collectors.portsSummary()}")
        sb.appendLine("Bluetooth OBD: ${Collectors.btObdSummary(ctx)}")

        val can = Stats.withPrefix("can.")
        val total = can.sumOf { it.second.toDoubleOrNull() ?: 0.0 }.toLong()
        sb.appendLine(
            if (can.isEmpty()) "CAN-повідомлення (broadcast): не отримано"
            else "CAN-повідомлення (broadcast): отримано $total від дій [" + can.joinToString("; ") { "${it.first}=${it.second}" } + "]"
        )
        for ((a, ex) in Stats.withPrefix("canlast.").take(10)) sb.appendLine("   приклад $a: $ex")
        val pk = Collectors.carPackages(ctx)
        sb.appendLine("Пакети CAN/автомобіля: ${if (pk.isEmpty()) "не знайдено" else pk.joinToString(", ")}")

        val op = Stats.get("op").orEmpty()
        val dbm = Stats.get("cell_dbm").orEmpty()
        sb.appendLine("Зв'язок: ${if (op.isBlank()) "немає даних" else op}${if (dbm.isNotEmpty()) ", сигнал $dbm дБм" else ""}")
        val ok = Stats.num("google_ok").toLong()
        val bad = Stats.num("google_fail").toLong()
        sb.appendLine("Інтернет: ${Stats.get("net_last") ?: "немає даних"}; перевірка google: ${Stats.get("google_last") ?: "не виконувалась"} (успішних $ok, невдалих $bad)")
        val acc = can.filter { it.first.contains("ACC", true) }.sumOf { it.second.toDoubleOrNull() ?: 0.0 }.toLong()
        sb.appendLine("Запалювання (ACC) подій: ${acc + Stats.num("pwr_conn").toLong() + Stats.num("pwr_disc").toLong()} " +
            "(ACC-розсилки $acc, живлення підкл./відкл. ${Stats.num("pwr_conn").toLong()}/${Stats.num("pwr_disc").toLong()}, " +
            "екран увімк./вимк. ${Stats.num("scr_on").toLong()}/${Stats.num("scr_off").toLong()}, вимкнень ${Stats.num("shutdown").toLong()})")
        sb.appendLine("Пробіг під час збору: ${fmt1(Stats.num("dist_m") / 1000)} км, макс. швидкість ${fmt1(Stats.num("max_kmh"))} км/год")
        sb.appendLine("Повороти за гіроскопом: ${Stats.num("gyro_turns").toLong()} (макс. |z| ${fmt1(Stats.num("gyro_maxz"))} рад/с)")
        val first = Stats.get("t_first")?.toLongOrNull()
        sb.appendLine("Тривалість збору: ${fmtDur(Stats.num("dur_ms").toLong())}" +
            (if (first != null) " (перший запуск ${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(first))})" else ""))
        val cams = Stats.withPrefix("cam.")
        if (cams.isNotEmpty()) {
            sb.appendLine("Результати перевірки камер:")
            for ((id, r) in cams) sb.appendLine("   камера $id: $r")
        }
        return sb.toString()
    }

    private fun tail(f: File, max: Int): String {
        if (!f.exists()) return ""
        return try {
            RandomAccessFile(f, "r").use { r ->
                val len = r.length()
                val n = minOf(len, max.toLong()).toInt()
                val b = ByteArray(n)
                r.seek(len - n)
                r.readFully(b)
                String(b, Charsets.UTF_8)
            }
        } catch (t: Throwable) { "(не вдалося прочитати ${f.name}: ${t.message})" }
    }

    /** Збирає єдиний файл звіту в cacheDir/report. */
    fun build(ctx: Context): File {
        val dir = File(ctx.cacheDir, "report").also { it.mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val d = Log.dir(ctx)
        val model = Build.MODEL.replace(Regex("[^A-Za-z0-9]+"), "_").trim('_').ifEmpty { "device" }
        val date = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
        val out = File(dir, "zvit_avto_${model}_$date.txt")

        val verdict = verdict(ctx)
        var snap = safe("") { File(d, "snapshot.txt").takeIf { it.exists() }?.readText() ?: "" }
        if (snap.isEmpty()) snap = safe("") { Collectors.snapshot(ctx) }
        snap = snap.take(250_000)
        val summary = safe("") { File(d, "summary.txt").takeIf { it.exists() }?.readText() ?: "" }

        val max = 400_000
        var logs = tail(File(d, "log_current.txt"), max)
        if (logs.length < max) logs = tail(File(d, "log_prev.txt"), max - logs.length) + logs

        val sb = StringBuilder()
        sb.appendLine("ЗВІТ ДІАГНОСТИКИ АВТО — ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
        sb.appendLine()
        sb.appendLine(verdict)
        sb.appendLine()
        sb.appendLine("##### ОСТАННІЙ ЗБЕРЕЖЕНИЙ ПІДСУМОК (summary.txt) #####")
        sb.appendLine(summary)
        sb.appendLine("##### ЗНІМОК ПРИСТРОЮ ПРИ СТАРТІ #####")
        sb.appendLine(snap)
        sb.appendLine("##### ЖУРНАЛ (останнє) #####")
        sb.appendLine(logs)
        out.writeText(sb.toString(), Charsets.UTF_8)
        return out
    }

    fun shortText(ctx: Context): String {
        val v = verdict(ctx).lines()
        return "Звіт діагностики авто (${Build.MANUFACTURER} ${Build.MODEL}). " + v.drop(1).take(4).joinToString(" | ")
    }
}
