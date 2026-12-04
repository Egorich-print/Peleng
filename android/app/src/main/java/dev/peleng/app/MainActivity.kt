// SPDX-License-Identifier: AGPL-3.0-only
package dev.peleng.app

import android.Manifest
import android.content.pm.PackageManager
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import android.view.Gravity
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import dev.peleng.app.core.RouteBridge
import dev.peleng.app.core.TrustBridge
import dev.peleng.app.data.PackageInstaller
import dev.peleng.app.data.PackageStore
import dev.peleng.app.data.LastFixStore
import dev.peleng.app.data.Place
import dev.peleng.app.data.SearchDb
import dev.peleng.app.data.SearchResult
import dev.peleng.app.log.PelengLog
import dev.peleng.app.log.SensorRecorder
import dev.peleng.app.map.PelengMap
import dev.peleng.app.nav.Geo
import dev.peleng.app.nav.MetroItinerary
import dev.peleng.app.nav.MetroRouter
import dev.peleng.app.nav.NavSnapshot
import dev.peleng.app.nav.NavState
import java.io.File
import dev.peleng.app.nav.NavigationService
import dev.peleng.app.ui.Mono
import dev.peleng.app.ui.MonoSmall
import dev.peleng.app.ui.Tokens
import dev.peleng.app.ui.TrustStateUi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style

data class RouteOption(
    val profile: Int,
    val label: String,
    val lengthM: Double,
    val timeS: Double,
    val stairsM: Double,
    val crossings: Int,
    val points: List<Pair<Double, Double>>,
)

private val ROUTE_LABELS = listOf("БЫСТРЕЙШИЙ", "КОРОТКИЙ", "УДОБНЫЙ")

class MainActivity : ComponentActivity() {
    private lateinit var mapView: MapView
    private var mapState by mutableStateOf<MapLibreMap?>(null)
    private var styleReady by mutableStateOf(false)
    private var follow by mutableStateOf(true)
    private var recenterTick by mutableStateOf(0)
    private var route by mutableStateOf<RouteOption?>(null)
    private var routes by mutableStateOf<List<RouteOption>>(emptyList())
    private var metro by mutableStateOf<MetroItinerary?>(null)
    private var avoidStairs by mutableStateOf(false)
    private var busy by mutableStateOf(false)
    private var message by mutableStateOf<String?>(null)
    private var selected by mutableStateOf<Place?>(null)
    private var routeOrigin: Pair<Double, Double>? = null
    private var graphHandle: Long = 0L
    private var hasLocation by mutableStateOf(false)
    private var packageLabel by mutableStateOf<String?>(null)
    private var installing by mutableStateOf(false)
    private var installProgress by mutableStateOf(0f)
    private var installStage by mutableStateOf("")
    private var installError by mutableStateOf<String?>(null)
    private var previewEngine: Long = 0L
    private var previewLm: LocationManager? = null
    private var previewCn0 = 32.0
    private var previewRegistered = false

    private val previewGnss = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
            val usedValues = ArrayList<Double>(status.satelliteCount)
            val allValues = ArrayList<Double>(status.satelliteCount)
            var used = 0
            for (i in 0 until status.satelliteCount) {
                val cn0 = status.getCn0DbHz(i).toDouble()
                allValues.add(cn0)
                if (status.usedInFix(i)) {
                    used++
                    usedValues.add(cn0)
                }
            }
            if (usedValues.isNotEmpty()) {
                usedValues.sort()
                previewCn0 = usedValues[usedValues.size / 2]
            }
            NavState.quality(used, status.satelliteCount)
            PelengLog.log(
                "GNSS",
                "sats=" + status.satelliteCount + " used=" + used +
                    " cn0_used=" + PelengLog.median(usedValues) +
                    " cn0_all=" + PelengLog.median(allValues),
            )
        }
    }

    private val previewListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            if (previewEngine == 0L) return
            val mock = if (android.os.Build.VERSION.SDK_INT >= 31) {
                location.isMock
            } else {
                @Suppress("DEPRECATION")
                location.isFromMockProvider
            }
            val t = location.elapsedRealtimeNanos / 1_000_000
            val packed = TrustBridge.update(
                previewEngine,
                t,
                location.latitude,
                location.longitude,
                if (location.hasAccuracy()) location.accuracy.toDouble() else 50.0,
                previewCn0,
                mock,
            )
            val state = packed and 0xFF
            val accepted = (packed shr 8) and 1
            val reason = (packed shr 16) and 0xFF
            val lat = TrustBridge.lat(previewEngine).takeUnless { it.isNaN() }
            val lon = TrustBridge.lon(previewEngine).takeUnless { it.isNaN() }
            NavState.engine(state, accepted == 1, reason, lat, lon, location.accuracy)
            if (accepted == 1 && lat != null && lon != null) {
                LastFixStore.save(this@MainActivity, lat, lon)
                fallbackLat = null
                fallbackLon = null
                fallbackAgeMin = null
                manualLat = null
                manualLon = null
            }
            PelengLog.log(
                "FIX",
                "t=" + t + " lat=" + location.latitude + " lon=" + location.longitude +
                    " acc=" + location.accuracy + " mock=" + mock +
                    " cn0=" + String.format(java.util.Locale.US, "%.1f", previewCn0) +
                    " gate=" + state + " accepted=" + accepted + " reason=" + reason,
            )
        }

        @Deprecated("Deprecated in API 29")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }
    private var initialQuery by mutableStateOf("")
    private var sensorsOn = false
    private var fallbackLat by mutableStateOf<Double?>(null)
    private var fallbackLon by mutableStateOf<Double?>(null)
    private var fallbackAgeMin by mutableStateOf<Int?>(null)
    private var manualLat by mutableStateOf<Double?>(null)
    private var manualLon by mutableStateOf<Double?>(null)

    private val fineLocationGranted: Boolean
        get() = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED

    private val coarseLocationGranted: Boolean
        get() = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PelengLog.init(this)
        PelengLog.log(
            "APP",
            "onCreate extras=" + (intent?.extras?.keySet()?.joinToString(",") ?: "-"),
        )
        hasLocation = fineLocationGranted
        packageLabel = PackageStore.packageName(this)
        val testZip = intent?.getStringExtra("importZip")
        if (testZip != null) intent?.removeExtra("importZip")
        initialQuery = intent?.getStringExtra("query").orEmpty()
        MapLibre.getInstance(this)
        mapView = MapView(this)
        mapView.onCreate(savedInstanceState)
        mapView.getMapAsync { m ->
            mapState = m
            m.uiSettings.isCompassEnabled = true
            m.uiSettings.isAttributionEnabled = true
            m.uiSettings.isLogoEnabled = false
            m.uiSettings.setCompassGravity(Gravity.BOTTOM or Gravity.END)
            val d = resources.displayMetrics.density
            m.uiSettings.setCompassMargins(0, 0, (16 * d).toInt(), (140 * d).toInt())
            m.addOnMapLongClickListener { latLng ->
                setManualLocation(latLng.latitude, latLng.longitude)
                true
            }
            m.addOnCameraMoveStartedListener { reason ->
                if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) {
                    follow = false
                }
            }
            m.cameraPosition = CameraPosition.Builder()
                .target(LatLng(55.7539, 37.6208))
                .zoom(15.0)
                .tilt(45.0)
                .build()
            val metroJson = PackageStore.metro(this@MainActivity)?.readText()
            m.setStyle(Style.Builder().fromJson(PelengMap.styleJson(this, PackageStore.pmtiles(this)?.path))) {
                PelengMap.install(m, metroJson)
                styleReady = true
            }
        }

        if (fineLocationGranted && intent?.getBooleanExtra("navigate", false) == true) {
            NavigationService.start(this)
        }

        setContent {
            val snap by NavState.flow.collectAsState()
            val ctx = LocalContext.current
            val searchDb = remember { PackageStore.placesDb(ctx)?.let { SearchDb(it) } }
            LaunchedEffect(searchDb) {
                withContext(Dispatchers.IO) { searchDb?.warm() }
            }
            DisposableEffect(Unit) { onDispose { searchDb?.close() } }
            val launcher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestMultiplePermissions()
            ) { result ->
                hasLocation = result[Manifest.permission.ACCESS_FINE_LOCATION] == true
                if (hasLocation) {
                    startPreview()
                    loadFallback()
                }
            }
            val zipPicker = rememberLauncherForActivityResult(
                ActivityResultContracts.OpenDocument()
            ) { uri -> if (uri != null) importZip(uri) }
            LaunchedEffect(Unit) {
                if (!hasLocation) launcher.launch(requiredPermissions())
            }

            PelengScreen(
                snap = snap,
                route = route,
                busy = busy,
                message = message,
                selected = selected,
                packageReady = PackageStore.isInstalled(ctx),
                hasLocation = hasLocation,
                needsPrecise = coarseLocationGranted && !fineLocationGranted,
                fallbackLat = fallbackLat,
                fallbackLon = fallbackLon,
                fallbackAgeMin = fallbackAgeMin,
                manualLat = manualLat,
                manualLon = manualLon,
                onManualPlace = { lat, lon -> setManualLocation(lat, lon) },
                follow = follow,
                recenterTick = recenterTick,
                map = mapState,
                styleReady = styleReady,
                mapView = mapView,
                initialQuery = initialQuery,
                packageLabel = packageLabel,
                installing = installing,
                installProgress = installProgress,
                installStage = installStage,
                installError = installError,
                onExportLogs = { exportLogs() },
                onImport = {
                    zipPicker.launch(
                        arrayOf(
                            "application/zip",
                            "application/x-zip-compressed",
                            "application/octet-stream",
                            "*/*",
                        )
                    )
                },
                search = { q, lat, lon -> searchDb?.search(q, lat, lon) ?: SearchResult() },
                onRequestPermissions = { launcher.launch(requiredPermissions()) },
                onSelect = { place -> select(place) },
                onRoute = { place -> buildRoutes(place) },
                routes = routes,
                metro = metro,
                avoidStairs = avoidStairs,
                onAvoidStairs = { value ->
                    avoidStairs = value
                    selected?.let { buildRoutes(it, keepSelection = true) }
                },
                onSelectRoute = { option ->
                    route = option
                    NavState.destination(selected?.name, selected?.lat, selected?.lon, option.lengthM)
                    mapState?.let { m -> PelengMap.updateRoute(m, option.points) }
                },
                onStart = {
                    if (!fineLocationGranted) {
                        launcher.launch(requiredPermissions())
                    } else {
                        PelengLog.log("NAV", "start requested")
                        follow = true
                        stopPreview()
                        SensorRecorder.start(this@MainActivity)
                        NavigationService.start(this@MainActivity)
                    }
                },
                onStop = {
                    PelengLog.log("NAV", "stop requested")
                    SensorRecorder.stop()
                    NavigationService.stop(this@MainActivity)
                    window.decorView.postDelayed({
                        if (!NavState.flow.value.active) startPreview()
                    }, 1500)
                },
                onRecenter = {
                    follow = true
                    recenterTick++
                },
                onClearRoute = {
                    route = null
                    routes = emptyList()
                    metro = null
                    selected = null
                    NavState.destination(null, null, null, null)
                    mapState?.let {
                        PelengMap.updateRoute(it, emptyList())
                        PelengMap.updateDestination(it, null, null)
                    }
                },
            )
        }

        val here = intent?.getStringExtra("here")
        if (here != null) {
            intent?.removeExtra("here")
            val parts = here.split(',')
            val hLat = parts.getOrNull(0)?.trim()?.toDoubleOrNull()
            val hLon = parts.getOrNull(1)?.trim()?.toDoubleOrNull()
            if (hLat != null && hLon != null) {
                window.decorView.postDelayed({ setManualLocation(hLat, hLon) }, 1000)
            }
        }

        val routeTo = intent?.getStringExtra("routeTo")
        if (routeTo != null) {
            intent?.removeExtra("routeTo")
            if (intent?.getBooleanExtra("avoidStairs", false) == true) avoidStairs = true
            window.decorView.postDelayed({
                lifecycleScope.launch {
                    val db = PackageStore.placesDb(this@MainActivity)?.let { SearchDb(it) }
                    val hit = withContext(Dispatchers.IO) { db?.search(routeTo)?.items?.firstOrNull() }
                    db?.close()
                    if (hit != null) {
                        select(hit)
                        buildRoutes(hit)
                    } else {
                        message = "DEBUG: НЕ НАЙДЕНО"
                    }
                }
            }, 6000)
        }

        if (intent?.getBooleanExtra("stopNav", false) == true) {
            intent?.removeExtra("stopNav")
            PelengLog.log("NAV", "stop requested by intent")
            window.decorView.postDelayed({ NavigationService.stop(this@MainActivity) }, 1500)
        }

        if (intent?.getBooleanExtra("exportLogs", false) == true) {
            intent?.removeExtra("exportLogs")
            PelengLog.log("APP", "export requested by intent")
            window.decorView.postDelayed({ exportLogs() }, 2500)
        }

        if (testZip != null) {
            window.decorView.postDelayed({
                val f = File(getExternalFilesDir(null), testZip)
                if (f.isFile) importZipFromFile(f) else message = "TEST ZIP NOT FOUND"
            }, 800)
        }
    }

    private fun requiredPermissions(): Array<String> = arrayOf(
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION,
        Manifest.permission.POST_NOTIFICATIONS,
    )

    override fun onStart() {
        super.onStart()
        mapView.onStart()
    }

    override fun onResume() {
        super.onResume()
        mapView.onResume()
        hasLocation = fineLocationGranted
        PelengLog.log("APP", "onResume fine=" + fineLocationGranted)
        loadFallback()
        if (!NavigationService.isRunning) {
            SensorRecorder.start(this)
            sensorsOn = true
        }
        if (fineLocationGranted && !NavState.flow.value.active) startPreview()
    }

    override fun onPause() {
        PelengLog.log("APP", "onPause")
        stopPreview()
        if (sensorsOn) {
            SensorRecorder.stop()
            sensorsOn = false
        }
        mapView.onPause()
        super.onPause()
    }

    override fun onStop() {
        mapView.onStop()
        super.onStop()
    }

    override fun onDestroy() {
        stopPreview()
        if (previewEngine != 0L) {
            TrustBridge.destroy(previewEngine)
            previewEngine = 0L
        }
        if (graphHandle != 0L) {
            RouteBridge.closeGraph(graphHandle)
            graphHandle = 0L
        }
        mapView.onDestroy()
        super.onDestroy()
    }

    override fun onLowMemory() {
        super.onLowMemory()
        mapView.onLowMemory()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        mapView.onSaveInstanceState(outState)
    }

    private fun importZip(uri: Uri) {
        if (installing) return
        val display = runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()
        PelengLog.log("PKG", "import file=" + (display ?: "?") + " uri=" + uri)
        installing = true
        installProgress = 0f
        installStage = "ПОДГОТОВКА"
        installError = null
        NavigationService.stop(this)
        if (graphHandle != 0L) {
            RouteBridge.closeGraph(graphHandle)
            graphHandle = 0L
        }
        lifecycleScope.launch {
            val result = PackageInstaller.install(this@MainActivity, uri) { p, stage ->
                runOnUiThread {
                    installProgress = p
                    installStage = stage
                }
            }
            installing = false
            result.onSuccess { info ->
                packageLabel = info.name
                PelengLog.log("PKG", "installed " + info.name + " bbox=" + info.bbox + " bytes=" + info.bytes)
                Toast.makeText(this@MainActivity, "Пакет установлен: " + info.name, Toast.LENGTH_LONG).show()
                recreate()
            }.onFailure { e ->
                PelengLog.log("PKG", "import failed: " + (e.message ?: e.toString()))
                installError = e.message ?: "неизвестная ошибка"
            }
        }
    }

    private fun importZipFromFile(file: File) {
        if (installing) return
        installing = true
        installProgress = 0f
        installStage = "ПОДГОТОВКА"
        installError = null
        NavigationService.stop(this)
        if (graphHandle != 0L) {
            RouteBridge.closeGraph(graphHandle)
            graphHandle = 0L
        }
        lifecycleScope.launch {
            val result = PackageInstaller.installFromFile(this@MainActivity, file) { p, stage ->
                runOnUiThread {
                    installProgress = p
                    installStage = stage
                }
            }
            installing = false
            result.onSuccess { info ->
                packageLabel = info.name
                PelengLog.log("PKG", "installed " + info.name + " bbox=" + info.bbox + " bytes=" + info.bytes)
                Toast.makeText(this@MainActivity, "Пакет установлен: " + info.name, Toast.LENGTH_LONG).show()
                recreate()
            }.onFailure { e ->
                PelengLog.log("PKG", "import failed: " + (e.message ?: e.toString()))
                installError = e.message ?: "неизвестная ошибка"
            }
        }
    }

    private fun select(place: Place) {
        PelengLog.log("SELECT", place.name + " " + place.kind + " " + place.lat + "," + place.lon)
        val s = NavState.flow.value
        routeOrigin = if (s.lat != null && s.lon != null) {
            s.lat to s.lon
        } else {
            mapState?.cameraPosition?.target?.let { it.latitude to it.longitude } ?: (55.7539 to 37.6208)
        }
        selected = place
        route = null
        routes = emptyList()
        metro = null
        follow = false
        NavState.destination(place.name, place.lat, place.lon, null)
        val m = mapState ?: return
        PelengMap.updateRoute(m, emptyList())
        PelengMap.updateDestination(m, place.lat, place.lon)
        m.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(place.lat, place.lon), 16.5), 400)
    }

    private fun setManualLocation(lat: Double, lon: Double) {
        manualLat = lat
        manualLon = lon
        route = null
        routes = emptyList()
        metro = null
        message = "МОЁ МЕСТО УКАЗАНО ВРУЧНУЮ"
        PelengLog.log("GPS", "manual place lat=" + lat + " lon=" + lon)
    }

    private fun loadFallback() {
        if (NavState.flow.value.lat != null || fallbackLat != null) return
        val saved = LastFixStore.load(this)
        if (saved != null) {
            fallbackLat = saved.lat
            fallbackLon = saved.lon
            fallbackAgeMin = saved.ageMin
            PelengLog.log(
                "GPS",
                "fallback saved age=" + saved.ageMin + "m lat=" + saved.lat + " lon=" + saved.lon,
            )
            return
        }
        try {
            val lm = getSystemService(LocationManager::class.java) ?: return
            val loc = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) ?: return
            val ageMin = ((SystemClock.elapsedRealtimeNanos() - loc.elapsedRealtimeNanos) / 60_000_000_000L).toInt()
            if (ageMin < 0 || ageMin > LastFixStore.MAX_AGE_MIN) {
                PelengLog.log("GPS", "fallback ignored, system age=" + ageMin + "m")
                return
            }
            fallbackLat = loc.latitude
            fallbackLon = loc.longitude
            fallbackAgeMin = ageMin
            PelengLog.log(
                "GPS",
                "fallback system age=" + ageMin + "m lat=" + loc.latitude + " lon=" + loc.longitude,
            )
        } catch (_: SecurityException) {
        }
    }

    private fun startPreview() {
        if (previewRegistered || NavState.flow.value.active || NavigationService.isRunning) return
        PelengLog.log("GPS", "preview start")
        if (!fineLocationGranted) return
        if (previewEngine == 0L) previewEngine = TrustBridge.create()
        val lm = getSystemService(LocationManager::class.java) ?: return
        previewLm = lm
        PelengLog.log("GPS", "provider enabled=" + lm.isProviderEnabled(LocationManager.GPS_PROVIDER))
        try {
            val last = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)
            if (last == null) {
                PelengLog.log("GPS", "last known: none")
            } else {
                val age = (SystemClock.elapsedRealtimeNanos() - last.elapsedRealtimeNanos) / 1_000_000_000L
                PelengLog.log(
                    "GPS",
                    "last known age=" + age + "s lat=" + last.latitude +
                        " lon=" + last.longitude + " acc=" + last.accuracy,
                )
            }
        } catch (_: SecurityException) {
        }
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1_000L, 0f, previewListener, Looper.getMainLooper())
            lm.registerGnssStatusCallback(previewGnss, Handler(Looper.getMainLooper()))
            previewRegistered = true
        } catch (_: SecurityException) {
        }
    }

    private fun stopPreview() {
        if (!previewRegistered) return
        PelengLog.log("GPS", "preview stop")
        previewRegistered = false
        try {
            previewLm?.removeUpdates(previewListener)
        } catch (_: SecurityException) {
        }
        try {
            previewLm?.unregisterGnssStatusCallback(previewGnss)
        } catch (_: Exception) {
        }
    }

    private fun graph(): Long {
        if (graphHandle == 0L) {
            val file = PackageStore.walkGraph(this) ?: run {
                PelengLog.log("ROUTE", "walk.bin missing")
                return 0L
            }
            graphHandle = RouteBridge.openGraph(file.path)
            PelengLog.log(
                "ROUTE",
                "graph open handle=" + graphHandle + " version=" +
                    (if (graphHandle != 0L) RouteBridge.graphVersion(graphHandle) else 0),
            )
        }
        return graphHandle
    }

    private fun exportLogs() {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { PelengLog.export(this@MainActivity) }
            result.onSuccess { file ->
                PelengLog.log("LOG", "exported " + file.path)
                message = "ЛОГИ: " + file.path
                Toast.makeText(this@MainActivity, "Логи: " + file.path, Toast.LENGTH_LONG).show()
            }.onFailure { e ->
                PelengLog.log("LOG", "export failed: " + (e.message ?: e.toString()))
                message = "ОШИБКА ЭКСПОРТА: " + (e.message ?: "?")
            }
        }
    }

    private fun buildRoutes(place: Place, keepSelection: Boolean = false) {
        if (busy) return
        busy = true
        PelengLog.log("ROUTE", "start " + place.name + " avoidStairs=" + avoidStairs)
        message = null
        val snap = NavState.flow.value
        val fromFix = snap.lat != null && snap.lon != null
        val fromManual = !fromFix && manualLat != null && manualLon != null
        val originKind = when {
            fromFix -> "fix"
            fromManual -> "manual"
            fallbackLat != null -> "last"
            else -> "map"
        }
        val fallback = if (fromManual) {
            manualLat!! to manualLon!!
        } else {
            routeOrigin
                ?: mapState?.cameraPosition?.target?.let { it.latitude to it.longitude }
                ?: (55.7539 to 37.6208)
        }
        val startLat = snap.lat ?: fallback.first
        val startLon = snap.lon ?: fallback.second
        PelengLog.log(
            "ROUTE",
            "origin=" + originKind + " from=" + startLat + "," + startLon,
        )
        val stairs = avoidStairs
        lifecycleScope.launch {
            var missing = false
            var outside = false
            var oldPackage = false
            val options = withContext(Dispatchers.Default) {
                try {
                val h = graph()
                if (h == 0L) {
                    missing = true
                    emptyList()
                } else {
                    if (RouteBridge.graphVersion(h) < 2) oldPackage = true
                    val sn = RouteBridge.nearest(h, startLat, startLon)
                    val dn = RouteBridge.nearest(h, place.lat, place.lon)
                    if (sn == null || dn == null ||
                        Geo.distanceM(startLat, startLon, sn[0], sn[1]) > 3_000 ||
                        Geo.distanceM(place.lat, place.lon, dn[0], dn[1]) > 3_000
                    ) {
                        outside = true
                        emptyList()
                    } else {
                        val out = ArrayList<RouteOption>(3)
                        for (profile in 0..2) {
                            val started = System.nanoTime()
                            var arr = RouteBridge.route2(
                                h, startLat, startLon, place.lat, place.lon, profile, stairs,
                            )
                            var fellBack = false
                            if (arr == null && stairs) {
                                arr = RouteBridge.route2(
                                    h, startLat, startLon, place.lat, place.lon, profile, false,
                                )
                                fellBack = arr != null
                            }
                            val ms = (System.nanoTime() - started) / 1_000_000
                            PelengLog.log(
                                "ROUTE",
                                "profile=" + profile + " ms=" + ms + " stairs=" + stairs +
                                    " fallback=" + fellBack + " len=" + (arr?.getOrNull(0) ?: -1.0),
                            )
                            if (arr == null || arr.size < 7) continue
                            val pts = ArrayList<Pair<Double, Double>>((arr.size - 5) / 2)
                            var i = 5
                            while (i + 1 < arr.size) {
                                pts.add(arr[i] to arr[i + 1])
                                i += 2
                            }
                            out.add(
                                RouteOption(
                                    profile = profile,
                                    label = ROUTE_LABELS[profile],
                                    lengthM = arr[0],
                                    timeS = arr[1],
                                    stairsM = arr[2],
                                    crossings = arr[3].toInt(),
                                    points = pts,
                                )
                            )
                        }
                        dedupe(out)
                    }
                }
                } catch (t: Throwable) {
                    PelengLog.log("ROUTE", "failed: " + t)
                    emptyList()
                }
            }
            busy = false
            if (missing) {
                message = "ПАКЕТ ДАННЫХ НЕ НАЙДЕН"
                return@launch
            }
            if (outside) {
                message = "ТОЧКА ВНЕ ЗОНЫ ПЕШЕХОДНОГО ГРАФА"
                return@launch
            }
            if (oldPackage) {
                message = "ПАКЕТ УСТАРЕЛ, УСТАНОВИТЕ V5"
            }
            if (options.isEmpty()) {
                message = "ПЕШЕХОДНЫЙ МАРШРУТ НЕ НАЙДЕН"
                return@launch
            }
            if (!fromFix) {
                message = when {
                    originKind == "manual" -> "МАРШРУТ ОТ МЕСТА, УКАЗАННОГО ВРУЧНУЮ"
                    originKind == "last" && fallbackAgeMin != null ->
                        "НЕТ GPS · МАРШРУТ ОТ ПОСЛЕДНЕЙ ПОЗИЦИИ: " + ageLabel(fallbackAgeMin!!)
                    else -> "НЕТ GPS · МАРШРУТ ОТ ЦЕНТРА КАРТЫ"
                }
            }
            if (stairs && options.none { it.stairsM == 0.0 }) {
                message = "ОБХОДА БЕЗ ЛЕСТНИЦ НЕТ · МАРШРУТ С ЛЕСТНИЦАМИ"
            }
            PelengLog.log(
                "ROUTE",
                "avoidStairs=" + stairs + " routes=" +
                    options.joinToString(";") {
                        it.label + " " + String.format("%.0f", it.lengthM) + "m " +
                            String.format("%.0f", it.timeS) + "s stairs=" +
                            String.format("%.0f", it.stairsM) + " cross=" + it.crossings
                    },
            )
            val walkMinutes = options.minOf { it.timeS } / 60.0
            val itinerary = withContext(Dispatchers.Default) {
                try {
                    MetroRouter.route(applicationContext, startLat, startLon, place.lat, place.lon)
                } catch (_: Throwable) {
                    null
                }
            }
            metro = itinerary?.takeIf { it.minutes > 0 && it.minutes + 2.0 < walkMinutes }
            PelengLog.log(
                "ROUTE",
                "metro=" + (metro?.minutes ?: -1) + " legs=" + (metro?.legs?.size ?: 0) +
                    " walkMin=" + walkMinutes.toInt(),
            )
            selected = place
            routes = options
            val chosen = if (keepSelection) {
                options.firstOrNull { it.profile == (route?.profile ?: -1) } ?: options.first()
            } else {
                options.first()
            }
            route = chosen
            NavState.destination(place.name, place.lat, place.lon, chosen.lengthM)
            mapState?.let { m ->
                PelengMap.updateRoute(m, chosen.points)
                PelengMap.updateDestination(m, place.lat, place.lon)
            }
        }
    }

    /** Collapses options that share geometry; three identical lines would be a lie. */
    private fun dedupe(options: List<RouteOption>): List<RouteOption> {
        val out = ArrayList<RouteOption>(options.size)
        for (o in options) {
            val duplicate = out.any { p ->
                p.points.size == o.points.size &&
                    kotlin.math.abs(p.lengthM - o.lengthM) < (o.lengthM * 0.01).coerceAtLeast(5.0)
            }
            if (!duplicate) out.add(o)
        }
        return out
    }
}

@Composable
private fun PelengScreen(
    snap: NavSnapshot,
    route: RouteOption?,
    busy: Boolean,
    message: String?,
    selected: Place?,
    packageReady: Boolean,
    hasLocation: Boolean,
    needsPrecise: Boolean,
    fallbackLat: Double?,
    fallbackLon: Double?,
    fallbackAgeMin: Int?,
    manualLat: Double?,
    manualLon: Double?,
    onManualPlace: (Double, Double) -> Unit,
    follow: Boolean,
    recenterTick: Int,
    map: MapLibreMap?,
    styleReady: Boolean,
    mapView: MapView,
    initialQuery: String,
    packageLabel: String?,
    installing: Boolean,
    installProgress: Float,
    installStage: String,
    installError: String?,
    onImport: () -> Unit,
    onExportLogs: () -> Unit,
    search: (String, Double?, Double?) -> SearchResult,
    onRequestPermissions: () -> Unit,
    onSelect: (Place) -> Unit,
    onRoute: (Place) -> Unit,
    routes: List<RouteOption>,
    metro: MetroItinerary?,
    avoidStairs: Boolean,
    onAvoidStairs: (Boolean) -> Unit,
    onSelectRoute: (RouteOption) -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRecenter: () -> Unit,
    onClearRoute: () -> Unit,
) {
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var query by remember { mutableStateOf(initialQuery) }
    var result by remember { mutableStateOf(SearchResult()) }
    var searching by remember { mutableStateOf(false) }
    val resultsScroll = rememberScrollState()
    LaunchedEffect(result) { resultsScroll.scrollTo(0) }
    val trust = TrustStateUi.of(snap.state)
    var noFixLong by remember { mutableStateOf(false) }
    LaunchedEffect(snap.lat) {
        if (snap.lat == null) {
            noFixLong = false
            delay(60_000)
            noFixLong = true
        } else {
            noFixLong = false
        }
    }

    LaunchedEffect(query) {
        val q = query.trim()
        if (q.length < 2) {
            result = SearchResult()
            searching = false
            return@LaunchedEffect
        }
        searching = true
        delay(180)
        val nearLat = snap.lat ?: manualLat ?: map?.cameraPosition?.target?.latitude
        val nearLon = snap.lon ?: manualLon ?: map?.cameraPosition?.target?.longitude
        result = withContext(Dispatchers.IO) { search(q, nearLat, nearLon) }
        searching = false
    }

    var centeredKey by remember { mutableStateOf<String?>(null) }
    var handledRecenter by remember { mutableStateOf(0) }
    LaunchedEffect(
        styleReady, map, snap.lat, snap.lon, snap.state, follow, snap.active, recenterTick,
        fallbackLat, fallbackLon, manualLat, manualLon,
    ) {
        val m = map ?: return@LaunchedEffect
        if (!styleReady) return@LaunchedEffect
        val live = snap.lat != null && snap.lon != null
        val manual = !live && manualLat != null && manualLon != null
        val lat = snap.lat ?: manualLat ?: fallbackLat ?: return@LaunchedEffect
        val lon = snap.lon ?: manualLon ?: fallbackLon ?: return@LaunchedEffect
        val key = when {
            live -> "live"
            manual -> "manual"
            else -> "fallback"
        }
        val color = when {
            live -> hex(trust.color)
            manual -> hex(Tokens.path)
            else -> hex(Tokens.idle)
        }
        PelengMap.updateSelf(m, lat, lon, color)
        if (!follow) return@LaunchedEffect
        val wantsRecenter = recenterTick != handledRecenter
        if (wantsRecenter) handledRecenter = recenterTick
        if (wantsRecenter || key != centeredKey) {
            m.animateCamera(
                CameraUpdateFactory.newCameraPosition(
                    CameraPosition.Builder()
                        .target(LatLng(lat, lon))
                        .zoom(if (key == "fallback") 16.0 else 17.0)
                        .tilt(45.0)
                        .build()
                ),
                500,
            )
            centeredKey = key
            PelengLog.log("GPS", "camera centered key=" + key + " lat=" + lat + " lon=" + lon)
        } else if (snap.active && live) {
            m.cameraPosition = CameraPosition.Builder(m.cameraPosition)
                .target(LatLng(lat, lon))
                .tilt(45.0)
                .zoom(17.0)
                .build()
        }
    }

    LaunchedEffect(styleReady, map, snap.destLat, snap.destLon) {
        val m = map ?: return@LaunchedEffect
        if (!styleReady) return@LaunchedEffect
        PelengMap.updateDestination(m, snap.destLat, snap.destLon)
    }

    LaunchedEffect(styleReady, map, route) {
        val m = map ?: return@LaunchedEffect
        if (!styleReady) return@LaunchedEffect
        PelengMap.updateRoute(m, route?.points ?: emptyList())
    }

    Box(Modifier.fillMaxSize().background(Tokens.void)) {
        AndroidView(factory = { mapView }, modifier = Modifier.fillMaxSize())

        Column(
            Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .padding(16.dp)
                .imePadding()
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                BasicText(
                    "PELENG",
                    style = TextStyle(
                        color = Tokens.paper,
                        fontSize = 18.sp,
                        letterSpacing = 4.sp,
                        fontWeight = FontWeight.Black,
                    )
                )
                Spacer(Modifier.width(12.dp))
                BasicText(trust.label, style = Mono.copy(color = trust.color, fontSize = 11.sp))
                Spacer(Modifier.weight(1f))
                val lat = snap.lat
                val lon = snap.lon
                if (lat != null && lon != null) {
                    val acc = if (snap.accuracyM > 0f) String.format(" · ±%.0f М", snap.accuracyM) else ""
                    val sats = if (snap.sats > 0) "GPS " + snap.sats + " · " else ""
                    BasicText(
                        sats + String.format("%.5f, %.5f", lat, lon) + acc,
                        style = MonoSmall.copy(fontSize = 9.sp),
                        modifier = Modifier
                            .background(Color.Black.copy(alpha = 0.6f))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }

            Spacer(Modifier.height(10.dp))

            Row(
                Modifier
                    .fillMaxWidth()
                    .background(Tokens.raise)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(Modifier.weight(1f)) {
                    if (query.isEmpty()) {
                        BasicText("ПОИСК: УЛИЦА, МЕСТО, АДРЕС", style = MonoSmall)
                    }
                    BasicTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        textStyle = Mono,
                        cursorBrush = SolidColor(Tokens.signal),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                if (query.isNotEmpty()) {
                    BasicText(
                        "×",
                        style = Mono.copy(fontSize = 18.sp, color = Tokens.idle),
                        modifier = Modifier
                            .clickable { query = ""; result = SearchResult() }
                            .padding(horizontal = 6.dp)
                    )
                }
            }

            if (result.corrected != null) {
                BasicText(
                    "ИСПРАВЛЕНО: " + result.corrected!!.uppercase(),
                    style = MonoSmall.copy(color = Tokens.warn),
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                )
            }

            if (result.items.isNotEmpty()) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 260.dp)
                        .background(Tokens.raise)
                        .verticalScroll(resultsScroll)
                ) {
                    result.items.forEach { p ->
                        val dist = if (snap.lat != null && snap.lon != null) {
                            Geo.distanceM(snap.lat!!, snap.lon!!, p.lat, p.lon)
                        } else {
                            null
                        }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    query = ""
                                    result = SearchResult()
                                    focus.clearFocus()
                                    keyboard?.hide()
                                    onSelect(p)
                                }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                BasicText(p.name, style = Mono.copy(color = Tokens.paper))
                                val suffix = if (dist != null) String.format(" · %.0f М", dist) else ""
                                BasicText(p.kind.uppercase() + suffix, style = MonoSmall)
                            }
                        }
                    }
                }
            }

            if (snap.lat == null) {
                val satsText = if (snap.satsAll > 0) {
                    "СПУТНИКИ: " + snap.satsAll + " ВИДНО · " + snap.sats + " В ФИКСЕ"
                } else {
                    "СПУТНИКИ: ПОИСК"
                }
                if (manualLat != null) {
                    BasicText(
                        "МОЁ МЕСТО · УКАЗАНО ВРУЧНУЮ",
                        style = MonoSmall.copy(fontSize = 9.sp, color = Tokens.path),
                        modifier = Modifier.padding(top = 6.dp)
                    )
                } else if (fallbackAgeMin != null) {
                    BasicText(
                        "ПОСЛЕДНЯЯ ПОЗИЦИЯ: " + ageLabel(fallbackAgeMin),
                        style = MonoSmall.copy(fontSize = 9.sp, color = Tokens.warn),
                        modifier = Modifier.padding(top = 6.dp)
                    )
                }
                BasicText(
                    satsText,
                    style = MonoSmall.copy(fontSize = 9.sp, color = Tokens.idle),
                    modifier = Modifier.padding(top = 6.dp)
                )
                BasicText(
                    if (noFixLong) {
                        "ФИКСА НЕТ · НУЖНО ОТКРЫТОЕ НЕБО"
                    } else {
                        "ЖДУ GPS · ПЕРВЫЙ ФИКС БЕЗ СЕТИ: ДО 2–4 МИН"
                    },
                    style = MonoSmall.copy(
                        fontSize = 9.sp,
                        color = if (noFixLong) Tokens.warn else Tokens.idle,
                    ),
                )
                BasicText(
                    "PELENG: ТОЛЬКО GPS",
                    style = MonoSmall.copy(fontSize = 9.sp, color = Tokens.idle)
                )
                if (manualLat == null) {
                    BasicText(
                        "ДОЛГОЕ НАЖАТИЕ НА КАРТУ — УКАЗАТЬ «Я ЗДЕСЬ»",
                        style = MonoSmall.copy(fontSize = 9.sp, color = Tokens.idle)
                    )
                }
            }

            if (query.trim().length >= 2 && result.items.isEmpty() && !searching) {
                BasicText(
                    "НИЧЕГО НЕ НАЙДЕНО",
                    style = MonoSmall.copy(color = Tokens.warn),
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                )
            }

            if (!packageReady) {
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    BasicText(
                        "ПАКЕТ ДАННЫХ НЕ НАЙДЕН",
                        style = MonoSmall.copy(color = Tokens.warn),
                        modifier = Modifier.weight(1f)
                    )
                    PButton("УСТАНОВИТЬ ZIP", Tokens.path, Tokens.void, onClick = onImport)
                }
                BasicText("ВЫБЕРИТЕ ZIP С КАРТОЙ, ПОИСКОМ И ГРАФОМ", style = MonoSmall.copy(color = Tokens.warn))
            }
            if (installError != null) {
                BasicText(
                    "ОШИБКА УСТАНОВКИ: " + installError,
                    style = MonoSmall.copy(color = Tokens.alarm)
                )
            }
            if (needsPrecise) {
                Spacer(Modifier.height(8.dp))
                BasicText(
                    "НУЖНА ТОЧНАЯ ГЕОПОЗИЦИЯ · БЕЗ НЕЁ ПЕЛЕНГ НЕ РАБОТАЕТ",
                    style = MonoSmall.copy(color = Tokens.warn),
                    modifier = Modifier.clickable { onRequestPermissions() }
                )
            }
            if (!hasLocation) {
                Spacer(Modifier.height(8.dp))
                BasicText(
                    "НЕТ РАЗРЕШЕНИЯ НА ГЕОПОЗИЦИЮ · НАЖМИТЕ, ЧТОБЫ ВЫДАТЬ",
                    style = MonoSmall.copy(color = Tokens.warn),
                    modifier = Modifier.clickable { onRequestPermissions() }
                )
            }

            Spacer(Modifier.weight(1f))

            if (!follow && snap.lat != null) {
                PButton("В ЦЕНТР", Tokens.raise, Tokens.paper, onClick = onRecenter)
                Spacer(Modifier.height(8.dp))
            }

            val msg = message
            if (msg != null) {
                BasicText(
                    msg,
                    style = MonoSmall.copy(color = Tokens.warn),
                    modifier = Modifier.padding(bottom = 8.dp)
                )
            }

            Column(
                Modifier
                    .fillMaxWidth()
                    .background(Tokens.raise)
                    .padding(14.dp)
            ) {
                val destName = selected?.name ?: snap.destinationName
                if (destName != null) {
                    BasicText(destName, style = TextStyle(color = Tokens.paper, fontSize = 15.sp))
                    Spacer(Modifier.height(6.dp))
                    val chosen = route
                    if (chosen != null) {
                        BasicText(
                            String.format(
                                "%.2f КМ · %s МИН · ПЕШКОМ",
                                chosen.lengthM / 1000.0,
                                minutesRange(chosen.timeS),
                            ),
                            style = Mono
                        )
                    } else {
                        BasicText("МАРШРУТ НЕ ПОСТРОЕН", style = MonoSmall)
                    }
                    if (routes.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        routes.forEach { option ->
                            RouteRow(
                                option = option,
                                selected = chosen?.profile == option.profile,
                                onClick = { onSelectRoute(option) },
                            )
                        }
                        metro?.let { plan ->
                            Spacer(Modifier.height(10.dp))
                            BasicText(
                                "МЕТРО · " + plan.minutes + " МИН · " + metroTransfers(plan.transfers),
                                style = Mono.copy(color = Tokens.path, fontSize = 12.sp),
                            )
                            plan.legs.forEach { leg ->
                                BasicText(
                                    leg.line.substringBefore(":") + ": " + leg.from + " → " +
                                        leg.to + " · " + leg.stops + " ОСТ.",
                                    style = MonoSmall.copy(fontSize = 9.sp),
                                )
                            }
                            BasicText(
                                "ПЕШКОМ " + plan.accessM + "/" + plan.egressM +
                                    " М · ПЛАН, ВЕДЕНИЕ ПОКА ПЕШКОМ",
                                style = MonoSmall.copy(fontSize = 9.sp, color = Tokens.idle),
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        BasicText(
                            "ИЗБЕГАТЬ ЛЕСТНИЦ: " + if (avoidStairs) "ДА" else "НЕТ",
                            style = MonoSmall.copy(
                                color = if (avoidStairs) Tokens.signal else Tokens.idle,
                            ),
                            modifier = Modifier.clickable { onAvoidStairs(!avoidStairs) },
                        )
                        if (chosen != null && chosen.stairsM > 0.0) {
                            BasicText(
                                String.format("ЛЕСТНИЦЫ: %.0f М", chosen.stairsM),
                                style = MonoSmall.copy(color = Tokens.warn),
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (snap.active) {
                            PButton("СТОП", Tokens.glitch, Tokens.void, onClick = onStop)
                        } else {
                            if (routes.isEmpty() && selected != null) {
                                PButton(
                                    if (busy) "СЧИТАЮ…" else "МАРШРУТ",
                                    Tokens.path,
                                    Tokens.void,
                                    enabled = !busy,
                                ) { onRoute(selected) }
                            }
                            if (routes.isNotEmpty()) {
                                PButton("СТАРТ", Tokens.signal, Tokens.void, onClick = onStart)
                            }
                            PButton("СБРОС", Tokens.line, Tokens.paper, onClick = onClearRoute)
                        }
                    }
                } else {
                    BasicText("ПОИСК → ТОЧКА → МАРШРУТ", style = MonoSmall)
                    Spacer(Modifier.height(4.dp))
                    BasicText(
                        if (snap.active) "НАВИГАЦИЯ ИДЁТ · ${trust.label}"
                        else "ОФФЛАЙН · БЕЗ СЕТИ · БЕЗ GMS",
                        style = Mono.copy(
                            color = if (snap.active) trust.color else Tokens.idle,
                            fontSize = 11.sp,
                        )
                    )
                    if (snap.active) {
                        Spacer(Modifier.height(10.dp))
                        PButton("СТОП", Tokens.glitch, Tokens.void, onClick = onStop)
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    PButton("ЭКСПОРТ ЛОГОВ", Tokens.line, Tokens.paper, onClick = onExportLogs)
                    Spacer(Modifier.weight(1f))
                    BasicText(
                        "ЛОГИ: КООРДИНАТЫ, БЕЗ СЕТИ",
                        style = MonoSmall.copy(fontSize = 9.sp, color = Tokens.idle),
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    BasicText("© OPENSTREETMAP · ODbL 1.0", style = MonoSmall.copy(fontSize = 9.sp))
                    Spacer(Modifier.weight(1f))
                    BasicText(
                        "ПАКЕТ: " + (packageLabel ?: "—") + " · ЗАМЕНИТЬ",
                        style = MonoSmall.copy(fontSize = 9.sp, color = Tokens.idle),
                        modifier = Modifier.clickable { onImport() }
                    )
                }
            }
        }
        if (installing) {
            Box(
                Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.88f)),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    Modifier
                        .fillMaxWidth(0.82f)
                        .background(Tokens.raise)
                        .padding(20.dp)
                ) {
                    BasicText("УСТАНОВКА ПАКЕТА", style = TextStyle(color = Tokens.paper, fontSize = 16.sp))
                    Spacer(Modifier.height(8.dp))
                    BasicText(installStage, style = MonoSmall)
                    Spacer(Modifier.height(12.dp))
                    Box(Modifier.fillMaxWidth().height(4.dp).background(Tokens.lineDim)) {
                        Box(
                            Modifier
                                .fillMaxWidth(installProgress.coerceIn(0f, 1f))
                                .height(4.dp)
                                .background(Tokens.signal)
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    BasicText("" + (installProgress * 100).toInt() + "%", style = Mono)
                }
            }
        }
    }
}

@Composable
private fun PButton(
    text: String,
    background: Color,
    foreground: Color,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .background(if (enabled) background else Tokens.lineDim)
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        BasicText(
            text,
            style = TextStyle(
                color = if (enabled) foreground else Tokens.idle,
                fontSize = 12.sp,
                letterSpacing = 1.sp,
                fontWeight = FontWeight.Bold,
            )
        )
    }
}

@Composable
private fun RouteRow(option: RouteOption, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(if (selected) Tokens.lineDim else Tokens.void)
            .clickable { onClick() }
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            option.label,
            style = MonoSmall.copy(
                color = if (selected) Tokens.signal else Tokens.idle,
                fontSize = 9.sp,
            ),
            modifier = Modifier.weight(1f),
        )
        BasicText(
            String.format("%.2f КМ · %s МИН", option.lengthM / 1000.0, minutesRange(option.timeS)),
            style = Mono.copy(
                color = if (selected) Tokens.paper else Tokens.idle,
                fontSize = 11.sp,
            ),
        )
    }
}

private fun metroTransfers(n: Int): String = when (n) {
    0 -> "БЕЗ ПЕРЕСАДОК"
    1 -> "1 ПЕРЕСАДКА"
    else -> n.toString() + " ПЕРЕСАДКИ"
}

private fun ageLabel(minutes: Int): String = when {
    minutes < 1 -> "ТОЛЬКО ЧТО"
    minutes < 60 -> minutes.toString() + " МИН НАЗАД"
    minutes < 48 * 60 -> (minutes / 60).toString() + " Ч НАЗАД"
    else -> (minutes / (24 * 60)).toString() + " ДН НАЗАД"
}

private fun minutesRange(timeS: Double): String {
    val minutes = timeS / 60.0
    val low = maxOf(1, Math.round(minutes * 0.9).toInt())
    val high = maxOf(low + 1, Math.round(minutes * 1.15).toInt())
    return low.toString() + "–" + high
}

private fun hex(color: Color): String =
    String.format(
        "#%06X",
        0xFFFFFF and android.graphics.Color.argb(
            (color.alpha * 255).toInt(),
            (color.red * 255).toInt(),
            (color.green * 255).toInt(),
            (color.blue * 255).toInt(),
        )
    )
