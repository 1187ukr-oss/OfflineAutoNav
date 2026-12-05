package ua.offlineautonav.diag

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Після завантаження пристрою відновлює збір, якщо він був увімкнений. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        try {
            val on = context.getSharedPreferences("diag", Context.MODE_PRIVATE).getBoolean("enabled", false)
            if (on) DiagService.start(context)
        } catch (t: Throwable) {
            Log.e("запуск після завантаження", t)
        }
    }
}
