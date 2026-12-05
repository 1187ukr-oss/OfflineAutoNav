package ua.offlineautonav.diag

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var toggle: Button
    private lateinit var camBtn: Button
    private val ui = Handler(Looper.getMainLooper())
    private var camRunning = false

    private val refresh = object : Runnable {
        override fun run() {
            updateStatus()
            ui.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            Log.init(this)
            Stats.init(this)
            buildUi()
            askPermissions()
        } catch (t: Throwable) {
            Log.e("MainActivity.onCreate", t)
        }
    }

    override fun onResume() {
        super.onResume()
        ui.post(refresh)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(refresh)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun btn(text: String, color: Int, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = text
        b.textSize = 20f
        b.setTextColor(Color.WHITE)
        b.isAllCaps = false
        b.setPadding(dp(12), dp(18), dp(12), dp(18))
        val bg = GradientDrawable()
        bg.setColor(color)
        bg.cornerRadius = dp(12).toFloat()
        b.background = bg
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.setMargins(0, dp(8), 0, dp(8))
        b.layoutParams = lp
        b.setOnClickListener { try { onClick() } catch (t: Throwable) { Log.e("кнопка", t) } }
        return b
    }

    private fun label(text: String, size: Float, bold: Boolean = false): TextView {
        val t = TextView(this)
        t.text = text
        t.textSize = size
        t.setTextColor(Color.parseColor("#E6EAF0"))
        if (bold) t.setTypeface(null, Typeface.BOLD)
        t.setPadding(0, dp(8), 0, dp(4))
        return t
    }

    private fun buildUi() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(20), dp(20), dp(20), dp(30))

        val title = label("Діагностика авто", 28f, true)
        title.gravity = Gravity.CENTER_HORIZONTAL
        root.addView(title)

        status = label("", 18f)
        root.addView(status)

        toggle = btn("", Color.parseColor("#2E7D32")) { toggleCollect() }
        root.addView(toggle)

        camBtn = btn("Перевірити камери зараз", Color.parseColor("#1565C0")) { runCameraTest() }
        root.addView(camBtn)
        root.addView(btn("Інструкція", Color.parseColor("#455A64")) { showText("Інструкція", Texts.INSTRUCTION) })

        root.addView(label("Надіслати звіт", 22f, true))
        root.addView(btn("WhatsApp", Color.parseColor("#128C7E")) { sendReport(listOf("com.whatsapp", "com.whatsapp.w4b")) })
        root.addView(btn("Signal", Color.parseColor("#3A76F0")) { sendReport(listOf("org.thoughtcrime.securesms")) })
        root.addView(btn("Viber", Color.parseColor("#7360F2")) { sendReport(listOf("com.viber.voip")) })
        root.addView(btn("Telegram", Color.parseColor("#229ED9")) { sendReport(listOf("org.telegram.messenger", "org.telegram.messenger.web")) })
        root.addView(btn("Інше (поділитися)", Color.parseColor("#455A64")) { sendReport(emptyList()) })

        root.addView(btn("Очистити зібрані дані", Color.parseColor("#B71C1C")) { confirmClear() })

        val sv = ScrollView(this)
        sv.setBackgroundColor(Color.parseColor("#101418"))
        sv.addView(root)
        setContentView(sv)
    }

    private fun updateStatus() {
        try {
            val on = DiagService.running || getSharedPreferences("diag", MODE_PRIVATE).getBoolean("enabled", false)
            val dur = Stats.num("dur_ms").toLong()
            status.text = "Збір даних: " + (if (on) "увімкнено" else "вимкнено") +
                "\nЗібрано часу: ${fmtDur(dur)}\nРозмір журналу: ${fmtSize(Log.totalSize(this))}"
            toggle.text = if (on) "■ ЗУПИНИТИ ЗБІР" else "▶ ПОЧАТИ ЗБІР"
            (toggle.background as? GradientDrawable)?.setColor(Color.parseColor(if (on) "#C62828" else "#2E7D32"))
        } catch (_: Throwable) {
        }
    }

    private fun toggleCollect() {
        val on = DiagService.running || getSharedPreferences("diag", MODE_PRIVATE).getBoolean("enabled", false)
        if (on) {
            DiagService.stop(this)
            DiagService.running = false
        } else {
            DiagService.start(this)
        }
        ui.postDelayed({ updateStatus() }, 500)
    }

    private fun askPermissions() {
        val l = ArrayList<String>()
        l.add(android.Manifest.permission.ACCESS_FINE_LOCATION)
        l.add(android.Manifest.permission.ACCESS_COARSE_LOCATION)
        l.add(android.Manifest.permission.READ_PHONE_STATE)
        l.add(android.Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= 31) l.add("android.permission.BLUETOOTH_CONNECT")
        if (Build.VERSION.SDK_INT >= 33) {
            l.add("android.permission.POST_NOTIFICATIONS")
            l.add("android.permission.NEARBY_WIFI_DEVICES")
        }
        val need = l.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        try {
            // Якщо збір уже йде — перепідписуємося на GPS з новими дозволами
            if (DiagService.running) DiagService.start(this)
        } catch (_: Throwable) {
        }
    }

    private fun showText(title: String, text: String) {
        val tv = TextView(this)
        tv.text = text
        tv.textSize = 18f
        tv.setTextColor(Color.WHITE)
        tv.setPadding(dp(20), dp(10), dp(20), dp(10))
        val sv = ScrollView(this)
        sv.addView(tv)
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(title).setView(sv).setPositiveButton("Закрити", null).show()
    }

    private fun runCameraTest() {
        if (camRunning) return
        if (checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            askPermissions()
            Toast.makeText(this, "Спершу дозвольте доступ до камери", Toast.LENGTH_LONG).show()
            return
        }
        camRunning = true
        camBtn.isEnabled = false
        camBtn.text = "Перевіряємо камери..."
        CameraTester.run(this, { p -> runOnUiThread { camBtn.text = p } }) { res ->
            runOnUiThread {
                camRunning = false
                camBtn.isEnabled = true
                camBtn.text = "Перевірити камери зараз"
                showText("Результат перевірки камер", res.ifBlank { "Немає результатів" })
            }
        }
    }

    private fun confirmClear() {
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setMessage("Видалити всі зібрані дані?")
            .setPositiveButton("Так, очистити") { _, _ ->
                Log.clear(this)
                Stats.clear()
                updateStatus()
                Toast.makeText(this, "Дані очищено", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Скасувати", null).show()
    }

    private fun installed(pkg: String) = safe(false) { packageManager.getPackageInfo(pkg, 0); true }

    private fun sendReport(pkgs: List<String>) {
        Toast.makeText(this, "Готуємо звіт...", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val f = ReportBuilder.build(this)
                val text = ReportBuilder.shortText(this)
                runOnUiThread { share(f, text, pkgs) }
            } catch (t: Throwable) {
                Log.e("побудова звіту", t)
                runOnUiThread { Toast.makeText(this, "Не вдалося створити звіт: ${t.message}", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    private fun share(f: java.io.File, text: String, pkgs: List<String>) {
        try {
            val uri = ReportProvider.uriFor(f)
            val i = Intent(Intent.ACTION_SEND)
            i.type = "text/plain"
            i.putExtra(Intent.EXTRA_STREAM, uri)
            i.putExtra(Intent.EXTRA_TEXT, text)
            i.putExtra(Intent.EXTRA_SUBJECT, f.name)
            i.clipData = ClipData.newRawUri("", uri)
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (pkgs.isNotEmpty()) {
                val p = pkgs.firstOrNull { installed(it) }
                if (p != null) {
                    i.setPackage(p)
                    try { grantUriPermission(p, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Throwable) {}
                    startActivity(i)
                    return
                }
                Toast.makeText(this, "Месенджер не встановлено", Toast.LENGTH_LONG).show()
            }
            i.setPackage(null)
            val c = Intent.createChooser(i, "Надіслати звіт")
            c.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(c)
        } catch (t: Throwable) {
            Log.e("поділитися", t)
            Toast.makeText(this, "Не вдалося відкрити месенджер: ${t.message}", Toast.LENGTH_LONG).show()
        }
    }
}
