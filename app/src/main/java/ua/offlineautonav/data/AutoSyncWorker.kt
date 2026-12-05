package ua.offlineautonav.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import ua.offlineautonav.App
import ua.offlineautonav.core.Geo
import ua.offlineautonav.core.LatLon
import ua.offlineautonav.core.LogCat
import java.util.concurrent.TimeUnit

/**
 * Фонова автосинхронізація при появі інтернету:
 *  1) дельта-оновлення камер з OSM (Overpass) у synced_cameras;
 *  2) верифікація вивчених радарів (NEW_RADAR) по OSM;
 *  3) перевірка нових версій пакетів регіонів у каталозі (автозавантаження по Wi-Fi).
 * Закладки, ручні правки та ґрунтові треки зберігаються в окремій БД і не зачіпаються.
 */
class AutoSyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as App
        val sl = app.services
        val log = sl.log
        log.i(LogCat.DB, "Автосинхронізація: старт")
        var ok = 0
        var failed = 0
        for (region in sl.regions.installed.value) {
            try {
                val cams = OverpassClient.fetchCameras(region.bbox)
                sl.userDb.upsertSyncedCameras(cams)
                ok++
                log.i(LogCat.DB, "OSM-камери ${region.name}: ${cams.size} (швидкість: ${cams.count { it.kind == "speed" }})")
                // Верифікація вивчених радарів
                val learned = sl.userDb.allCorrections().filter { it.type == CorrectionType.NEW_RADAR && !it.verified }
                for (c in learned) {
                    val match = cams.any { it.kind == "speed" && Geo.distance(it.lat, it.lon, c.lat, c.lon) < 40 }
                    if (match) {
                        sl.userDb.markCorrectionVerified(c.id)
                        log.i(LogCat.LEARN, "Вивчений радар підтверджено OSM: ${"%.5f".format(c.lat)}, ${"%.5f".format(c.lon)}")
                    }
                }
            } catch (t: Throwable) {
                failed++
                log.e(LogCat.DB, "Синхронізація ${region.name}", t)
            }
        }
        // Перевірка оновлень пакетів регіонів
        sl.regions.refreshCatalog().onSuccess {
            val installed = sl.regions.installed.value
            for (entry in sl.regions.catalog.value) {
                val local = installed.firstOrNull { it.id == entry.id } ?: continue
                if (entry.version > local.version) {
                    log.i(LogCat.DB, "Доступне оновлення ${entry.name}: ${local.version} → ${entry.version}")
                    if (sl.settings.value.autoSyncWifi) sl.regions.download(entry, wifiOnly = true)
                }
            }
        }
        log.i(LogCat.DB, "Автосинхронізація завершена: успішно $ok, помилок $failed")
        return if (failed > 0 && ok == 0) Result.retry() else Result.success()
    }

    companion object {
        private const val PERIODIC = "auto_sync_periodic"
        private const val ONCE = "auto_sync_once"

        fun schedule(context: Context, wifiOnly: Boolean) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .setRequiresBatteryNotLow(true)
                .build()
            val req = PeriodicWorkRequestBuilder<AutoSyncWorker>(12, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, req)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(PERIODIC)
        }

        fun runNow(context: Context) {
            val req = OneTimeWorkRequestBuilder<AutoSyncWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(ONCE, ExistingWorkPolicy.REPLACE, req)
        }

        @Suppress("unused")
        private fun unused(p: LatLon) = p
    }
}
