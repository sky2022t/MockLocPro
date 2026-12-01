package com.mockloc.pro

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationManager
import android.location.provider.ProviderProperties
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.random.Random

class MockLocationService : Service() {

    companion object {
        const val ACTION_START = "com.mockloc.pro.ACTION_START"
        const val ACTION_UPDATE = "com.mockloc.pro.ACTION_UPDATE"
        const val ACTION_STOP = "com.mockloc.pro.ACTION_STOP"
        const val EXTRA_LAT = "extra_lat"
        const val EXTRA_LNG = "extra_lng"

        private const val CHANNEL_ID = "mock_loc_channel"
        private const val NOTIF_ID = 1001

        @Volatile
        var isRunning: Boolean = false
    }

    private lateinit var locationManager: LocationManager
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null

    @Volatile private var targetLat = 39.9073
    @Volatile private var targetLng = 116.3912
    private var driftLat = 0.0
    private var driftLng = 0.0
    private var lastBearing = 90.0f

    private val providers: List<String> by lazy {
        buildList {
            add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(LocationManager.FUSED_PROVIDER)
            }
        }
    }

    private val pushTask = object : Runnable {
        override fun run() {
            if (!isRunning) return
            pushLocationToAll()
            workerHandler?.postDelayed(this, 800L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopMocking()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_UPDATE -> {
                targetLat = intent.getDoubleExtra(EXTRA_LAT, targetLat)
                targetLng = intent.getDoubleExtra(EXTRA_LNG, targetLng)
                driftLat = 0.0
                driftLng = 0.0
                if (isRunning) pushLocationToAll()
            }
            ACTION_START -> {
                targetLat = intent.getDoubleExtra(EXTRA_LAT, targetLat)
                targetLng = intent.getDoubleExtra(EXTRA_LNG, targetLng)
                driftLat = 0.0
                driftLng = 0.0
                startForegroundCompat()
                if (!isRunning) {
                    isRunning = true
                    setupProviders()
                    startWorker()
                }
            }
        }
        return START_STICKY
    }

    private fun startForegroundCompat() {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("MockLocPro 终极版运行中")
            .setContentText("系统层 + 融合定位 + 卫星仿真已就绪")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun setupProviders() {
        for (provider in providers) {
            try {
                locationManager.removeTestProvider(provider)
            } catch (_: Exception) {}

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val props = ProviderProperties.Builder()
                        .setHasAltitudeSupport(true)
                        .setHasSpeedSupport(true)
                        .setHasBearingSupport(true)
                        .setPowerUsage(ProviderProperties.POWER_USAGE_LOW)
                        .setAccuracy(ProviderProperties.ACCURACY_FINE)
                        .build()
                    locationManager.addTestProvider(provider, props)
                } else {
                    @Suppress("DEPRECATION")
                    locationManager.addTestProvider(
                        provider, false, false, false, false,
                        true, true, true, 1, 1
                    )
                }
                locationManager.setTestProviderEnabled(provider, true)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private fun startWorker() {
        workerThread = HandlerThread("MockLocationPusher").apply { start() }
        workerHandler = Handler(workerThread!!.looper)
        workerHandler?.post(pushTask)
    }

    private fun pushLocationToAll() {
        // 物理连续的随机游走漂移（限制在约 ±1.8m 范围内）
        val stepLat = (Random.nextDouble() - 0.5) * 0.000004
        val stepLng = (Random.nextDouble() - 0.5) * 0.000004
        driftLat = (driftLat + stepLat).coerceIn(-0.000016, 0.000016)
        driftLng = (driftLng + stepLng).coerceIn(-0.000016, 0.000016)

        val distMeters = hypot(stepLat * 111_000.0, stepLng * 90_000.0)
        val simSpeed = (distMeters / 0.8).toFloat().coerceIn(0.02f, 0.45f)
        if (distMeters > 0.02) {
            val deg = Math.toDegrees(atan2(stepLng, stepLat)).toFloat()
            lastBearing = (deg + 360f) % 360f
        }

        val now = System.currentTimeMillis()
        val nanos = SystemClock.elapsedRealtimeNanos()
        val alt = 34.0 + Random.nextDouble() * 1.2

        for (provider in providers) {
            try {
                val loc = Location(provider).apply {
                    latitude = targetLat + driftLat
                    longitude = targetLng + driftLng
                    altitude = alt
                    accuracy = if (provider == LocationManager.GPS_PROVIDER) {
                        3.2f + Random.nextFloat() * 1.4f
                    } else {
                        8.5f + Random.nextFloat() * 3.0f
                    }
                    speed = simSpeed
                    bearing = lastBearing
                    verticalAccuracyMeters = 2.8f
                    speedAccuracyMetersPerSecond = 0.4f
                    bearingAccuracyDegrees = 6.0f
                    time = now
                    elapsedRealtimeNanos = nanos
                    extras = Bundle().apply {
                        putInt("satellites", 14)
                    }
                }
                locationManager.setTestProviderLocation(provider, loc)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private fun stopMocking() {
        isRunning = false
        workerHandler?.removeCallbacksAndMessages(null)
        workerThread?.quitSafely()
        workerThread = null
        workerHandler = null

        for (provider in providers) {
            try {
                locationManager.setTestProviderEnabled(provider, false)
                locationManager.removeTestProvider(provider)
            } catch (_: Exception) {}
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        stopMocking()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(CHANNEL_ID, "虚拟定位服务", NotificationManager.IMPORTANCE_LOW)
        nm.createNotificationChannel(ch)
    }
}
