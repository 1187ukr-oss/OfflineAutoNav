package ua.offlineautonav.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ua.offlineautonav.App
import ua.offlineautonav.core.LogCat
import ua.offlineautonav.service.NavigationService
import ua.offlineautonav.ui.theme.OfflineNavTheme

class MainActivity : ComponentActivity() {
    private var cameraGranted by mutableStateOf(false)
    private var locationGranted by mutableStateOf(false)

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        refreshPermissions()
        val s = (application as App).services
        s.log.i(LogCat.SYSTEM, "Дозволи: " + res.entries.joinToString { "${it.key.substringAfterLast('.')}=${if (it.value) "так" else "ні"}" })
        if (locationGranted) NavigationService.start(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        ensureMapLibre(this)
        val s = (application as App).services
        refreshPermissions()
        requestMissingPermissions()
        if (locationGranted) NavigationService.start(this)
        setContent {
            val settings by s.settings.state.collectAsStateWithLifecycle()
            OfflineNavTheme(settings.theme) {
                AppRoot(s, cameraGranted = cameraGranted, locationGranted = locationGranted, onRequestPermissions = { requestMissingPermissions() })
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        (application as App).services.usbHub.rescan()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissions()
    }

    private fun refreshPermissions() {
        cameraGranted = granted(Manifest.permission.CAMERA)
        locationGranted = granted(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    private fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun requestMissingPermissions() {
        val wanted = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.CAMERA
        )
        if (Build.VERSION.SDK_INT >= 33) wanted.add(Manifest.permission.POST_NOTIFICATIONS)
        if (Build.VERSION.SDK_INT >= 31) wanted.add(Manifest.permission.BLUETOOTH_CONNECT)
        val missing = wanted.filter { !granted(it) }
        if (missing.isNotEmpty()) permissionLauncher.launch(missing.toTypedArray())
    }
}
