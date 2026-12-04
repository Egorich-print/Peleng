// SPDX-License-Identifier: AGPL-3.0-only
package dev.peleng.app.nav

import android.Manifest
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import dev.peleng.app.core.TrustBridge
import dev.peleng.app.data.LastFixStore
import dev.peleng.app.log.PelengLog
import dev.peleng.app.log.SensorRecorder

/**
 * Foreground service of type `location`.
 *
 * It owns the trust gate and the location subscription. The activity only
 * renders [NavState]; the notification is driven from the same snapshot, so
 * the compass keeps updating when the screen is off and the activity is gone.
 */
class NavigationService : Service(), LocationListener {
    companion object {
        const val ACTION_START = "dev.peleng.app.nav.START"
        const val ACTION_STOP = "dev.peleng.app.nav.STOP"

        /** Set synchronously so the activity does not subscribe twice to GNSS. */
        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(ctx: Context) {
            isRunning = true
            val i = Intent(ctx, NavigationService::class.java).setAction(ACTION_START)
            try {
                ContextCompat.startForegroundService(ctx, i)
            } catch (e: Exception) {
                isRunning = false
                throw e
            }
        }

        fun stop(ctx: Context) {
            val i = Intent(ctx, NavigationService::class.java).setAction(ACTION_STOP)
            ctx.startService(i)
        }
    }

    private var engine: Long = 0
    private lateinit var lm: LocationManager
    private val handler = Handler(Looper.getMainLooper())
    private var cn0 = 32.0
    private var cn0Text = "NA"
    private var allSats = 0
    private var usedSats = 0
    private var lastLocation: Location? = null
    private var running = false
    private var lastState = -1
    private var lastBeat = 0L

    private val gnss = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
            val usedValues = ArrayList<Double>(status.satelliteCount)
            val allValues = ArrayList<Double>(status.satelliteCount)
            var used = 0
            for (i in 0 until status.satelliteCount) {
                val value = status.getCn0DbHz(i).toDouble()
                allValues.add(value)
                if (status.usedInFix(i)) {
                    used++
                    usedValues.add(value)
                }
            }
            if (usedValues.isNotEmpty()) {
                usedValues.sort()
                cn0 = usedValues[usedValues.size / 2]
            }
            cn0Text = PelengLog.median(usedValues)
            allSats = status.satelliteCount
            usedSats = used
            NavState.quality(used, status.satelliteCount)
            PelengLog.log(
                "GNSS",
                "sats=" + status.satelliteCount + " used=" + used +
                    " cn0_used=" + cn0Text +
                    " cn0_all=" + PelengLog.median(allValues),
            )
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (!running) return
            tick()
            handler.postDelayed(this, 1_000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        PelengLog.init(this)
        PelengLog.log("NAV", "service created")
        lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        CompassNotification.channel(this)
        engine = TrustBridge.create()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopNavigation()
                return START_NOT_STICKY
            }
            else -> startNavigation()
        }
        return START_NOT_STICKY
    }

    private fun startNavigation() {
        if (running) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            stopSelf()
            return
        }
        running = true
        isRunning = true
        PelengLog.log("NAV", "foreground start")
        SensorRecorder.start(this)
        NavState.active(true)
        try {
            startForeground(
                CompassNotification.NOTIFICATION_ID,
                CompassNotification.build(this, NavState.flow.value, 0.0, null),
            )
        } catch (e: Exception) {
            android.util.Log.e("Peleng", "startForeground failed", e)
            running = false
            NavState.active(false)
            stopSelf()
            return
        }
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1_000L, 0f, this, Looper.getMainLooper())
        } catch (_: SecurityException) {
            stopNavigation()
            return
        }
        try {
            @Suppress("DEPRECATION")
            lm.registerGnssStatusCallback(gnss, handler)
        } catch (_: SecurityException) {
            // GNSS status is optional: without it the gate uses the default C/N0.
        }
        handler.post(ticker)
    }

    private fun stopNavigation() {
        if (running) PelengLog.log("NAV", "foreground stop")
        SensorRecorder.stop()
        running = false
        isRunning = false
        handler.removeCallbacks(ticker)
        try {
            lm.removeUpdates(this)
        } catch (_: SecurityException) {
        }
        try {
            lm.unregisterGnssStatusCallback(gnss)
        } catch (_: Exception) {
        }
        NavState.active(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun tick() {
        val now = SystemClock.elapsedRealtime()
        val packed = TrustBridge.tick(engine, now)
        val state = packed and 0xFF
        val accepted = (packed shr 8) and 1
        val reason = (packed shr 16) and 0xFF
        val lat = TrustBridge.lat(engine).takeUnless { it.isNaN() }
        val lon = TrustBridge.lon(engine).takeUnless { it.isNaN() }
        NavState.engine(state, accepted == 1, reason, lat, lon, lastLocation?.accuracy ?: 0f)
        if (state != lastState) {
            PelengLog.log("TICK", "state=" + state + " accepted=" + accepted + " reason=" + reason + " lat=" + lat + " lon=" + lon)
            lastState = state
        }
        if (now - lastBeat >= 10_000) {
            lastBeat = now
            PelengLog.log(
                "TICK",
                "beat state=" + state + " sats=" + allSats + " used=" + usedSats +
                    " cn0_used=" + cn0Text + " lat=" + lat + " lon=" + lon,
            )
        }
        publish(packed)
    }

    private fun publish(packed: Int) {
        val state = packed and 0xFF
        val snap = NavState.flow.value
        val lat = snap.lat
        val lon = snap.lon
        val destLat = snap.destLat
        val destLon = snap.destLon
        var bearing = (lastLocation?.bearing ?: 0f).toDouble()
        var distance: Double? = null
        if (lat != null && lon != null && destLat != null && destLon != null) {
            bearing = Geo.bearingDeg(lat, lon, destLat, destLon)
            distance = Geo.distanceM(lat, lon, destLat, destLon)
        }
        val effectiveState = if (snap.lat == null && state == TrustBridge.LOST) TrustBridge.LOST else state
        val forNotif = snap.copy(state = effectiveState)
        val mgr = getSystemService(android.app.NotificationManager::class.java)
        mgr.notify(
            CompassNotification.NOTIFICATION_ID,
            CompassNotification.build(this, forNotif, bearing, distance),
        )
    }

    override fun onLocationChanged(location: Location) {
        lastLocation = location
        val t = location.elapsedRealtimeNanos / 1_000_000
        val mock = if (android.os.Build.VERSION.SDK_INT >= 31) {
            location.isMock
        } else {
            @Suppress("DEPRECATION")
            location.isFromMockProvider
        }
        val packed = TrustBridge.update(
            engine,
            t,
            location.latitude,
            location.longitude,
            if (location.hasAccuracy()) location.accuracy.toDouble() else 50.0,
            cn0,
            mock,
        )
        val state = packed and 0xFF
        val accepted = (packed shr 8) and 1
        val reason = (packed shr 16) and 0xFF
        val lat = TrustBridge.lat(engine).takeUnless { it.isNaN() }
        val lon = TrustBridge.lon(engine).takeUnless { it.isNaN() }
        NavState.engine(state, accepted == 1, reason, lat, lon, location.accuracy)
        if (accepted == 1 && lat != null && lon != null) {
            LastFixStore.save(this, lat, lon)
        }
        PelengLog.log(
            "FIX",
            "t=" + t + " lat=" + location.latitude + " lon=" + location.longitude +
                " acc=" + location.accuracy + " mock=" + mock + " cn0_used=" + cn0Text +
                " speed=" + location.speed + " bearing=" + location.bearing +
                " gate=" + state + " accepted=" + accepted + " reason=" + reason,
        )
        publish(packed)
    }

    @Deprecated("Deprecated in API 29")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

    override fun onProviderEnabled(provider: String) {}

    override fun onProviderDisabled(provider: String) {}

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        if (running) stopNavigation()
        if (engine != 0L) {
            TrustBridge.destroy(engine)
            engine = 0
        }
        super.onDestroy()
    }
}
