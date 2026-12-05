package ua.offlineautonav.ui

import android.content.Context
import android.os.Bundle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import org.json.JSONArray
import org.json.JSONObject
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.sources.GeoJsonSource
import ua.offlineautonav.core.LatLon
import ua.offlineautonav.data.CameraKind
import ua.offlineautonav.data.CameraPoi
import ua.offlineautonav.data.OffroadTrack
import ua.offlineautonav.data.RegionInfo
import ua.offlineautonav.loc.NavPosition

/** Керування картою ззовні (центр для «Я ТУТ», переліт до точки). */
class MapController {
    internal var map: MapLibreMap? = null
    fun center(): LatLon? = map?.cameraPosition?.target?.let { LatLon(it.latitude, it.longitude) }
    fun flyTo(p: LatLon, zoom: Double = 16.0) {
        map?.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(p.lat, p.lon), zoom), 600)
    }
    fun visibleBox(): DoubleArray? {
        val b = map?.projection?.visibleRegion?.latLngBounds ?: return null
        return doubleArrayOf(b.latitudeSouth, b.latitudeNorth, b.longitudeWest, b.longitudeEast)
    }
}

fun ensureMapLibre(context: Context) {
    MapLibre.getInstance(context.applicationContext)
}

@Composable
fun OfflineMap(
    modifier: Modifier,
    regions: List<RegionInfo>,
    regionsVersion: Int,
    baseUrl: String,
    darkTheme: Boolean,
    position: NavPosition?,
    follow: Boolean,
    routePoints: List<LatLon>,
    trail: List<LatLon>,
    cameras: List<CameraPoi>,
    showCctv: Boolean,
    learnedTracks: List<OffroadTrack>,
    controller: MapController,
    onUserGesture: () -> Unit,
    onLongPress: (LatLon) -> Unit
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val mapView = remember {
        ensureMapLibre(context)
        MapView(context).apply { onCreate(Bundle()) }
    }
    var style by remember { mutableStateOf<Style?>(null) }
    val gestureCb by rememberUpdatedState(onUserGesture)
    val longPressCb by rememberUpdatedState(onLongPress)

    DisposableEffect(lifecycle, mapView) {
        val obs = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_START -> mapView.onStart()
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                Lifecycle.Event.ON_STOP -> mapView.onStop()
                else -> {}
            }
        }
        lifecycle.addObserver(obs)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) mapView.onStart()
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) mapView.onResume()
        onDispose {
            lifecycle.removeObserver(obs)
            controller.map = null
            mapView.onPause()
            mapView.onStop()
            mapView.onDestroy()
        }
    }

    // Стиль перезавантажується при зміні регіонів або теми
    LaunchedEffect(regionsVersion, darkTheme, baseUrl) {
        mapView.getMapAsync { map ->
            if (controller.map !== map) {
                controller.map = map
                map.uiSettings.isRotateGesturesEnabled = true
                map.uiSettings.isCompassEnabled = true
                map.uiSettings.isLogoEnabled = false
                // Компас і значок «i» (OpenStreetMap) — під кнопками «ПІШКИ» / «Куди їдемо?», щоб не перекривали їх
                val dp = mapView.resources.displayMetrics.density
                map.uiSettings.compassGravity = android.view.Gravity.TOP or android.view.Gravity.END
                map.uiSettings.setCompassMargins(0, (110 * dp).toInt(), (14 * dp).toInt(), 0)
                map.uiSettings.attributionGravity = android.view.Gravity.TOP or android.view.Gravity.START
                map.uiSettings.setAttributionMargins((14 * dp).toInt(), (70 * dp).toInt(), 0, 0)
                map.addOnCameraMoveStartedListener { reason ->
                    if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) gestureCb()
                }
                map.addOnMapLongClickListener { ll ->
                    longPressCb(LatLon(ll.latitude, ll.longitude)); true
                }
            }
            val json = MapStyle.build(regions, baseUrl, darkTheme)
            map.setStyle(Style.Builder().fromJson(json)) { s -> style = s }
            if (map.cameraPosition.zoom < 3) {
                val first = regions.firstOrNull()
                val target = position?.pos ?: first?.let { LatLon((it.bbox[1] + it.bbox[3]) / 2, (it.bbox[0] + it.bbox[2]) / 2) }
                    ?: LatLon(50.45, 30.52)
                map.cameraPosition = CameraPosition.Builder().target(LatLng(target.lat, target.lon)).zoom(if (position != null) 16.0 else 9.0).build()
            }
        }
    }

    // Позиція авто + режим стеження
    LaunchedEffect(position, follow, style) {
        val s = style ?: return@LaunchedEffect
        val p = position ?: return@LaunchedEffect
        s.getSourceAs<GeoJsonSource>("position")?.setGeoJson(pointFeature(p.pos, JSONObject().put("bearing", p.headingDeg)))
        if (follow) {
            controller.map?.let { m ->
                val cp = CameraPosition.Builder()
                    .target(LatLng(p.pos.lat, p.pos.lon))
                    .zoom(if (m.cameraPosition.zoom < 12) 16.5 else m.cameraPosition.zoom)
                    .bearing(p.headingDeg)
                    .tilt(45.0)
                    .build()
                m.easeCamera(CameraUpdateFactory.newCameraPosition(cp), 400)
            }
        }
    }

    LaunchedEffect(routePoints, style) {
        style?.getSourceAs<GeoJsonSource>("route")?.setGeoJson(lineCollection(listOf(routePoints)))
    }
    LaunchedEffect(trail, style) {
        style?.getSourceAs<GeoJsonSource>("trail")?.setGeoJson(lineCollection(listOf(trail)))
    }
    LaunchedEffect(learnedTracks, style) {
        style?.getSourceAs<GeoJsonSource>("learned_tracks")?.setGeoJson(lineCollection(learnedTracks.map { it.points }))
    }
    LaunchedEffect(cameras, showCctv, style) {
        val s = style ?: return@LaunchedEffect
        val features = JSONArray()
        for (c in cameras) {
            if (c.kind == CameraKind.CCTV && !showCctv) continue
            val label = when (c.kind) {
                CameraKind.CCTV -> "CCTV"
                else -> c.maxspeed?.toString() ?: "Р"
            }
            features.put(
                JSONObject().put("type", "Feature")
                    .put("geometry", JSONObject().put("type", "Point").put("coordinates", JSONArray().put(c.lon).put(c.lat)))
                    .put("properties", JSONObject().put("kind", c.kind.name).put("label", label))
            )
        }
        s.getSourceAs<GeoJsonSource>("cameras")?.setGeoJson(JSONObject().put("type", "FeatureCollection").put("features", features).toString())
    }

    AndroidView(factory = { mapView }, modifier = modifier)
}

private fun pointFeature(p: LatLon, props: JSONObject): String =
    JSONObject().put("type", "FeatureCollection").put(
        "features", JSONArray().put(
            JSONObject().put("type", "Feature")
                .put("geometry", JSONObject().put("type", "Point").put("coordinates", JSONArray().put(p.lon).put(p.lat)))
                .put("properties", props)
        )
    ).toString()

private fun lineCollection(lines: List<List<LatLon>>): String {
    val features = JSONArray()
    for (l in lines) {
        if (l.size < 2) continue
        val coords = JSONArray()
        for (p in l) coords.put(JSONArray().put(p.lon).put(p.lat))
        features.put(
            JSONObject().put("type", "Feature")
                .put("geometry", JSONObject().put("type", "LineString").put("coordinates", coords))
                .put("properties", JSONObject())
        )
    }
    return JSONObject().put("type", "FeatureCollection").put("features", features).toString()
}
