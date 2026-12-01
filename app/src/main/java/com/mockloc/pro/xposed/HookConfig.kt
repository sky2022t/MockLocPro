package com.mockloc.pro.xposed

import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import com.mockloc.pro.ConfigStore
import com.mockloc.pro.CoordTransform
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedHelpers
import kotlin.random.Random

object HookConfig {
    const val MODULE_PKG = "com.mockloc.pro"
    private val prefs by lazy { XSharedPreferences(MODULE_PKG, ConfigStore.PREF_NAME) }

    @Volatile private var lastReloadMs = 0L
    @Volatile private var walkLat = 0.0
    @Volatile private var walkLng = 0.0
    @Volatile private var lastWalkMs = 0L

    private fun refreshIfNeeded() {
        val now = System.currentTimeMillis()
        if (now - lastReloadMs > 500L) {
            lastReloadMs = now
            runCatching { prefs.reload() }
        }
    }

    private fun currentDrift(): Pair<Double, Double> {
        val now = System.currentTimeMillis()
        if (now - lastWalkMs > 700L) {
            lastWalkMs = now
            walkLat = (walkLat + (Random.nextDouble() - 0.5) * 0.000004).coerceIn(-0.000014, 0.000014)
            walkLng = (walkLng + (Random.nextDouble() - 0.5) * 0.000004).coerceIn(-0.000014, 0.000014)
        }
        return walkLat to walkLng
    }

    fun targetWgsLat(): Double {
        refreshIfNeeded()
        return prefs.getString(ConfigStore.KEY_LAT, "0")?.toDoubleOrNull() ?: 0.0
    }

    fun targetWgsLng(): Double {
        refreshIfNeeded()
        return prefs.getString(ConfigStore.KEY_LNG, "0")?.toDoubleOrNull() ?: 0.0
    }

    fun targetGcjLat(): Double {
        refreshIfNeeded()
        val stored = prefs.getString(ConfigStore.KEY_GCJ_LAT, null)?.toDoubleOrNull()
        if (stored != null && stored != 0.0) return stored
        return CoordTransform.wgs84ToGcj02(targetWgsLat(), targetWgsLng()).first
    }

    fun targetGcjLng(): Double {
        refreshIfNeeded()
        val stored = prefs.getString(ConfigStore.KEY_GCJ_LNG, null)?.toDoubleOrNull()
        if (stored != null && stored != 0.0) return stored
        return CoordTransform.wgs84ToGcj02(targetWgsLat(), targetWgsLng()).second
    }

    fun targetWgsWithDrift(): Pair<Double, Double> {
        val (dLat, dLng) = currentDrift()
        return (targetWgsLat() + dLat) to (targetWgsLng() + dLng)
    }

    fun targetGcjWithDrift(): Pair<Double, Double> {
        val (dLat, dLng) = currentDrift()
        return (targetGcjLat() + dLat) to (targetGcjLng() + dLng)
    }

    fun targetBd09WithDrift(): Pair<Double, Double> {
        val (gLat, gLng) = targetGcjWithDrift()
        return CoordTransform.gcj02ToBd09(gLat, gLng)
    }

    fun isActive(): Boolean {
        refreshIfNeeded()
        if (!prefs.getBoolean(ConfigStore.KEY_ACTIVE, false)) return false
        return targetWgsLat() != 0.0 || targetWgsLng() != 0.0
    }

    fun shouldHideMock(): Boolean =
        isActive() && prefs.getBoolean(ConfigStore.KEY_HIDE_MOCK, true)

    fun shouldBlockWifiCell(): Boolean =
        isActive() && prefs.getBoolean(ConfigStore.KEY_BLOCK_WIFI_CELL, true)

    fun shouldHookCommercialSdk(): Boolean =
        isActive() && prefs.getBoolean(ConfigStore.KEY_SDK_HOOK, true)

    fun shouldSimulateGnss(): Boolean =
        isActive() && prefs.getBoolean(ConfigStore.KEY_GNSS_SIM, true)

    fun shouldForceOverride(): Boolean =
        isActive() && prefs.getBoolean(ConfigStore.KEY_FORCE_OVERRIDE, false)

    fun stripMockFlag(loc: Location) {
        if (!shouldHideMock()) return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                XposedHelpers.callMethod(loc, "setMock", false)
            } else {
                XposedHelpers.callMethod(loc, "setIsFromMockProvider", false)
            }
        }
    }

    fun buildFakeLocation(provider: String = LocationManager.GPS_PROVIDER): Location {
        val (lat, lng) = targetWgsWithDrift()
        return Location(provider).apply {
            latitude = lat
            longitude = lng
            altitude = 34.0 + Random.nextDouble() * 1.2
            accuracy = if (provider == LocationManager.GPS_PROVIDER) 3.6f else 9.0f
            speed = 0.08f
            bearing = 90.0f
            verticalAccuracyMeters = 2.8f
            speedAccuracyMetersPerSecond = 0.4f
            bearingAccuracyDegrees = 6.0f
            time = System.currentTimeMillis()
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
            extras = Bundle().apply {
                putInt("satellites", 14)
            }
            stripMockFlag(this)
        }
    }

    fun rewriteLocationInPlace(loc: Location) {
        val (lat, lng) = targetWgsWithDrift()
        loc.latitude = lat
        loc.longitude = lng
        if (!loc.hasAltitude()) loc.altitude = 34.2
        loc.accuracy = if (loc.provider == LocationManager.GPS_PROVIDER) 3.6f else 9.0f
        loc.time = System.currentTimeMillis()
        loc.elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        val b = loc.extras?.let { Bundle(it) } ?: Bundle()
        b.putInt("satellites", 14)
        loc.extras = b
        stripMockFlag(loc)
    }
}
