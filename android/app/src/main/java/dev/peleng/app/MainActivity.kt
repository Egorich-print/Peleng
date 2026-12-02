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
import android.os.Handler
import android.os.Looper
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
import dev.peleng.app.data.Place
import dev.peleng.app.data.SearchDb
import dev.peleng.app.map.PelengMap
import dev.peleng.app.nav.Geo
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

data class RouteResult(val lengthM: Double, val points: List<Pair<Double, Double>>)

class MainActivity : ComponentActivity() {
    private lateinit var mapView: MapView
    private var mapState by mutableStateOf<MapLibreMap?>(null)
    private var styleReady by mutableStateOf(false)
    private var follow by mutableStateOf(true)
    private var route by mutableStateOf<RouteResult?>(null)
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
    private var centeredOnFix = false

    private val previewGnss = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
            val values = ArrayList<Double>(status.satelliteCount)
            for (i in 0 until status.satelliteCount) {
                if (status.usedInFix(i)) values.add(status.getCn0DbHz(i).toDouble())
            }
            if (values.isNotEmpty()) {
                values.sort()
                previewCn0 = values[values.size / 2]
            }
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
            val packed = TrustBridge.update(
                previewEngine,
                location.elapsedRealtimeNanos / 1_000_000,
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
        }

        @Deprecated("Deprecated in API 29")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }
    private var initialQuery by mutableStateOf("")

    private val fineLocationGranted: Boolean
        get() = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
            DisposableEffect(Unit) { onDispose { searchDb?.close() } }
            val launcher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestMultiplePermissions()
            ) { result ->
                hasLocation = result[Manifest.permission.ACCESS_FINE_LOCATION] == true
                if (hasLocation) startPreview()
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
                follow = follow,
                map = mapState,
                styleReady = styleReady,
                mapView = mapView,
                initialQuery = initialQuery,
                packageLabel = packageLabel,
                installing = installing,
                installProgress = installProgress,
                installStage = installStage,
                installError = installError,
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
                search = { q, lat, lon -> searchDb?.search(q, lat, lon) ?: emptyList() },
                onRequestPermissions = { launcher.launch(requiredPermissions()) },
                onSelect = { place -> select(place) },
                onRoute = { place -> buildRoute(place) },
                onStart = {
                    if (!fineLocationGranted) {
                        launcher.launch(requiredPermissions())
                    } else {
                        follow = true
                        stopPreview()
                        NavigationService.start(this@MainActivity)
                    }
                },
                onStop = {
                    NavigationService.stop(this@MainActivity)
                    window.decorView.postDelayed({
                        if (!NavState.flow.value.active) startPreview()
                    }, 1500)
                },
                onRecenter = { follow = true },
                onClearRoute = {
                    route = null
                    selected = null
                    NavState.destination(null, null, null, null)
                    mapState?.let {
                        PelengMap.updateRoute(it, emptyList())
                        PelengMap.updateDestination(it, null, null)
                    }
                },
            )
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
        if (fineLocationGranted && !NavState.flow.value.active) startPreview()
    }

    override fun onPause() {
        stopPreview()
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
                Toast.makeText(this@MainActivity, "Пакет установлен: " + info.name, Toast.LENGTH_LONG).show()
                recreate()
            }.onFailure { e ->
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
                Toast.makeText(this@MainActivity, "Пакет установлен: " + info.name, Toast.LENGTH_LONG).show()
                recreate()
            }.onFailure { e ->
                installError = e.message ?: "неизвестная ошибка"
            }
        }
    }

    private fun select(place: Place) {
        centeredOnFix = true
        val s = NavState.flow.value
        routeOrigin = if (s.lat != null && s.lon != null) {
            s.lat to s.lon
        } else {
            mapState?.cameraPosition?.target?.let { it.latitude to it.longitude } ?: (55.7539 to 37.6208)
        }
        selected = place
        route = null
        follow = false
        NavState.destination(place.name, place.lat, place.lon, null)
        val m = mapState ?: return
        PelengMap.updateRoute(m, emptyList())
        PelengMap.updateDestination(m, place.lat, place.lon)
        m.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(place.lat, place.lon), 16.5), 400)
    }

    private fun startPreview() {
        if (previewRegistered || NavState.flow.value.active) return
        if (!fineLocationGranted) return
        if (previewEngine == 0L) previewEngine = TrustBridge.create()
        val lm = getSystemService(LocationManager::class.java) ?: return
        previewLm = lm
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1_000L, 0f, previewListener, Looper.getMainLooper())
            lm.registerGnssStatusCallback(previewGnss, Handler(Looper.getMainLooper()))
            previewRegistered = true
        } catch (_: SecurityException) {
        }
    }

    private fun stopPreview() {
        if (!previewRegistered) return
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
            val file = PackageStore.walkGraph(this) ?: return 0L
            graphHandle = RouteBridge.openGraph(file.path)
        }
        return graphHandle
    }

    private fun buildRoute(place: Place) {
        if (busy) return
        busy = true
        message = null
        val snap = NavState.flow.value
        val startLat = snap.lat ?: routeOrigin?.first ?: 55.7539
        val startLon = snap.lon ?: routeOrigin?.second ?: 37.6208
        lifecycleScope.launch {
            var missing = false
            var outside = false
            val array = withContext(Dispatchers.Default) {
                val h = graph()
                if (h == 0L) {
                    missing = true
                    null
                } else {
                    val sn = RouteBridge.nearest(h, startLat, startLon)
                    val dn = RouteBridge.nearest(h, place.lat, place.lon)
                    if (sn == null || dn == null ||
                        Geo.distanceM(startLat, startLon, sn[0], sn[1]) > 3_000 ||
                        Geo.distanceM(place.lat, place.lon, dn[0], dn[1]) > 3_000
                    ) {
                        outside = true
                        null
                    } else {
                        RouteBridge.route(h, startLat, startLon, place.lat, place.lon)
                    }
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
            if (array == null || array.isEmpty()) {
                message = "ПЕШЕХОДНЫЙ МАРШРУТ НЕ НАЙДЕН"
                return@launch
            }
            val length = array[0]
            val pts = ArrayList<Pair<Double, Double>>((array.size - 1) / 2)
            var i = 1
            while (i + 1 < array.size) {
                pts.add(array[i] to array[i + 1])
                i += 2
            }
            route = RouteResult(length, pts)
            selected = place
            NavState.destination(place.name, place.lat, place.lon, length)
            mapState?.let { m ->
                PelengMap.updateRoute(m, pts)
                PelengMap.updateDestination(m, place.lat, place.lon)
            }
        }
    }
}

@Composable
private fun PelengScreen(
    snap: NavSnapshot,
    route: RouteResult?,
    busy: Boolean,
    message: String?,
    selected: Place?,
    packageReady: Boolean,
    hasLocation: Boolean,
    follow: Boolean,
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
    search: (String, Double?, Double?) -> List<Place>,
    onRequestPermissions: () -> Unit,
    onSelect: (Place) -> Unit,
    onRoute: (Place) -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRecenter: () -> Unit,
    onClearRoute: () -> Unit,
) {
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var query by remember { mutableStateOf(initialQuery) }
    var results by remember { mutableStateOf<List<Place>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    val resultsScroll = rememberScrollState()
    LaunchedEffect(results) { resultsScroll.scrollTo(0) }
    val trust = TrustStateUi.of(snap.state)

    LaunchedEffect(query) {
        val q = query.trim()
        if (q.length < 2) {
            results = emptyList()
            searching = false
            return@LaunchedEffect
        }
        searching = true
        delay(180)
        val nearLat = snap.lat ?: map?.cameraPosition?.target?.latitude
        val nearLon = snap.lon ?: map?.cameraPosition?.target?.longitude
        results = withContext(Dispatchers.IO) { search(q, nearLat, nearLon) }
        searching = false
    }

    LaunchedEffect(styleReady, map, snap.lat, snap.lon, snap.state, follow, snap.active) {
        val m = map ?: return@LaunchedEffect
        if (!styleReady) return@LaunchedEffect
        val lat = snap.lat ?: return@LaunchedEffect
        val lon = snap.lon ?: return@LaunchedEffect
        PelengMap.updateSelf(m, lat, lon, hex(trust.color))
        if (follow && snap.active) {
            m.cameraPosition = CameraPosition.Builder(m.cameraPosition)
                .target(LatLng(lat, lon))
                .tilt(45.0)
                .zoom(16.5)
                .build()
            android.util.Log.i("Peleng", "camera tilt=${m.cameraPosition.tilt} zoom=${m.cameraPosition.zoom}")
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
                    BasicText(
                        String.format("%.5f, %.5f", lat, lon) + acc,
                        style = MonoSmall.copy(fontSize = 9.sp)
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
                            .clickable { query = ""; results = emptyList() }
                            .padding(horizontal = 6.dp)
                    )
                }
            }

            if (results.isNotEmpty()) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 260.dp)
                        .background(Tokens.raise)
                        .verticalScroll(resultsScroll)
                ) {
                    results.forEach { p ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    query = ""
                                    results = emptyList()
                                    focus.clearFocus()
                                    keyboard?.hide()
                                    onSelect(p)
                                }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                BasicText(p.name, style = Mono.copy(color = Tokens.paper))
                                BasicText(p.kind.uppercase(), style = MonoSmall)
                            }
                        }
                    }
                }
            }

            if (snap.lat == null) {
                BasicText(
                    "ЖДУ GPS · WI-FI И СОТЫ НЕ ИСПОЛЬЗУЮТСЯ",
                    style = MonoSmall.copy(fontSize = 9.sp, color = Tokens.idle),
                    modifier = Modifier.padding(top = 6.dp)
                )
            }

            if (query.trim().length >= 2 && results.isEmpty() && !searching) {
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
                    val len = route?.lengthM ?: snap.routeLengthM
                    if (len != null) {
                        val meters = if (snap.lat != null && snap.lon != null && snap.destLat != null && snap.destLon != null) {
                            Geo.distanceM(snap.lat, snap.lon, snap.destLat, snap.destLon)
                        } else {
                            len
                        }
                        val eta = meters / 1.35 / 60.0
                        BasicText(
                            String.format("%.2f КМ · %.0f МИН · ПЕШКОМ", meters / 1000.0, eta),
                            style = Mono
                        )
                    } else {
                        BasicText("МАРШРУТ НЕ ПОСТРОЕН", style = MonoSmall)
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (snap.active) {
                            PButton("СТОП", Tokens.glitch, Tokens.void, onClick = onStop)
                        } else {
                            if (route == null && selected != null) {
                                PButton(
                                    if (busy) "СЧИТАЮ…" else "МАРШРУТ",
                                    Tokens.path,
                                    Tokens.void,
                                    enabled = !busy,
                                ) { onRoute(selected) }
                            }
                            if (route != null) {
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
