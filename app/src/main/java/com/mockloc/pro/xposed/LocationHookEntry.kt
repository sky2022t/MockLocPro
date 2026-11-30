package com.mockloc.pro.xposed

import android.content.ContentResolver
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.telephony.CellInfo
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import com.mockloc.pro.ConfigStore
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.function.Consumer
import kotlin.random.Random

class LocationHookEntry : IXposedHookLoadPackage {

    companion object {
        private const val MODULE_PKG = "com.mockloc.pro"
        private val prefs by lazy { XSharedPreferences(MODULE_PKG, ConfigStore.PREF_NAME) }
        private val hookedListeners = ConcurrentHashMap.newKeySet<String>()
        private val hookedCellCallbacks = ConcurrentHashMap.newKeySet<String>()
        @Volatile private var lastReloadMs = 0L

        private fun refreshIfNeeded() {
            val now = System.currentTimeMillis()
            if (now - lastReloadMs > 500L) {
                lastReloadMs = now
                prefs.reload()
            }
        }

        private fun targetLat(): Double =
            prefs.getString(ConfigStore.KEY_LAT, "0")?.toDoubleOrNull() ?: 0.0

        private fun targetLng(): Double =
            prefs.getString(ConfigStore.KEY_LNG, "0")?.toDoubleOrNull() ?: 0.0

        private fun isActive(): Boolean {
            refreshIfNeeded()
            if (!prefs.getBoolean(ConfigStore.KEY_ACTIVE, false)) return false
            return targetLat() != 0.0 || targetLng() != 0.0
        }

        private fun shouldHideMock(): Boolean =
            isActive() && prefs.getBoolean(ConfigStore.KEY_HIDE_MOCK, true)

        private fun shouldBlockWifiCell(): Boolean =
            isActive() && prefs.getBoolean(ConfigStore.KEY_BLOCK_WIFI_CELL, true)

        private fun shouldForceOverride(): Boolean =
            isActive() && prefs.getBoolean(ConfigStore.KEY_FORCE_OVERRIDE, false)

        private fun buildFakeLocation(provider: String): Location {
            val jitterLat = (Random.nextDouble() - 0.5) * 0.000012
            val jitterLng = (Random.nextDouble() - 0.5) * 0.000012
            return Location(provider).apply {
                latitude = targetLat() + jitterLat
                longitude = targetLng() + jitterLng
                altitude = 32.5 + Random.nextDouble() * 1.5
                accuracy = if (provider == LocationManager.GPS_PROVIDER) 3.5f else 10.0f
                speed = 0.0f
                bearing = 0.0f
                verticalAccuracyMeters = 3.0f
                speedAccuracyMetersPerSecond = 0.5f
                bearingAccuracyDegrees = 5.0f
                time = System.currentTimeMillis()
                elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
                extras = Bundle().apply {
                    putInt("satellites", 12)
                }
            }
        }
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName == MODULE_PKG) return

        hookMockFlags()
        hookSettingsMockCheck()
        hookLocationManager()
        hookWifiAndCell()
        hookLocationForceOverride()
    }

    private fun hookMockFlags() {
        runCatching {
            XposedHelpers.findAndHookMethod(
                Location::class.java,
                "isFromMockProvider",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (shouldHideMock()) param.result = false
                    }
                }
            )
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    Location::class.java,
                    "isMock",
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (shouldHideMock()) param.result = false
                        }
                    }
                )
            }
        }
    }

    private fun hookSettingsMockCheck() {
        runCatching {
            XposedHelpers.findAndHookMethod(
                Settings.Secure::class.java,
                "getString",
                ContentResolver::class.java,
                String::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (shouldHideMock() && param.args[1] == "mock_location") {
                            param.result = "0"
                        }
                    }
                }
            )
        }
    }

    private fun hookLocationManager() {
        // 1. 拦截缓存定位（防止微信优先读取模拟前的真实坐标）
        runCatching {
            XposedBridge.hookAllMethods(
                LocationManager::class.java,
                "getLastKnownLocation",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!isActive()) return
                        val provider = (param.args?.firstOrNull() as? String)
                            ?: LocationManager.GPS_PROVIDER
                        param.result = buildFakeLocation(provider)
                    }
                }
            )
        }

        // 2. 拦截 Android 11+ 单次实时定位请求，直接回调虚拟坐标
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                XposedBridge.hookAllMethods(
                    LocationManager::class.java,
                    "getCurrentLocation",
                    object : XC_MethodHook() {
                        @Suppress("UNCHECKED_CAST")
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!isActive()) return
                            val args = param.args ?: return
                            val provider = (args.firstOrNull() as? String)
                                ?: LocationManager.GPS_PROVIDER
                            val executor = args.firstOrNull { it is Executor } as? Executor
                            val consumer = args.firstOrNull { it is Consumer<*> } as? Consumer<Location>
                            if (executor != null && consumer != null) {
                                val fakeLoc = buildFakeLocation(provider)
                                executor.execute { consumer.accept(fakeLoc) }
                                param.result = null
                            }
                        }
                    }
                )
            }
        }

        // 3. 拦截实时监听注册，动态接管目标 App 的 LocationListener.onLocationChanged
        val listenerCaptureHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val args = param.args ?: return
                for (arg in args) {
                    if (arg is LocationListener) {
                        hookListenerClass(arg.javaClass)
                    }
                }
            }
        }
        runCatching {
            XposedBridge.hookAllMethods(LocationManager::class.java, "requestLocationUpdates", listenerCaptureHook)
        }
        runCatching {
            XposedBridge.hookAllMethods(LocationManager::class.java, "requestSingleUpdate", listenerCaptureHook)
        }
    }

    private fun hookListenerClass(clazz: Class<*>) {
        if (!hookedListeners.add(clazz.name)) return
        runCatching {
            XposedBridge.hookAllMethods(
                clazz,
                "onLocationChanged",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!isActive()) return
                        val args = param.args ?: return
                        if (args.isEmpty()) return
                        when (val first = args[0]) {
                            is Location -> {
                                val provider = first.provider ?: LocationManager.GPS_PROVIDER
                                args[0] = buildFakeLocation(provider)
                            }
                            is List<*> -> {
                                val firstProvider = (first.firstOrNull() as? Location)?.provider
                                    ?: LocationManager.GPS_PROVIDER
                                args[0] = listOf(buildFakeLocation(firstProvider))
                            }
                        }
                    }
                }
            )
        }
    }

    private fun hookWifiAndCell() {
        // 1. 屏蔽周围 Wi-Fi 扫描与当前连接热点指纹
        runCatching {
            XposedHelpers.findAndHookMethod(
                WifiManager::class.java,
                "getScanResults",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (shouldBlockWifiCell()) param.result = emptyList<ScanResult>()
                    }
                }
            )
        }
        runCatching {
            XposedHelpers.findAndHookMethod(
                WifiInfo::class.java,
                "getBSSID",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (shouldBlockWifiCell()) param.result = "02:00:00:00:00:00"
                    }
                }
            )
        }
        runCatching {
            XposedHelpers.findAndHookMethod(
                WifiInfo::class.java,
                "getSSID",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (shouldBlockWifiCell()) param.result = "<unknown ssid>"
                    }
                }
            )
        }

        // 2. 屏蔽同步与异步基站查询
        runCatching {
            XposedHelpers.findAndHookMethod(
                TelephonyManager::class.java,
                "getAllCellInfo",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (shouldBlockWifiCell()) param.result = emptyList<CellInfo>()
                    }
                }
            )
        }
        runCatching {
            XposedHelpers.findAndHookMethod(
                TelephonyManager::class.java,
                "getCellLocation",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (shouldBlockWifiCell()) param.result = null
                    }
                }
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    TelephonyManager::class.java,
                    "requestCellInfoUpdate",
                    Executor::class.java,
                    TelephonyManager.CellInfoCallback::class.java,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!shouldBlockWifiCell()) return
                            val executor = param.args[0] as? Executor
                            val cb = param.args[1] as? TelephonyManager.CellInfoCallback
                            executor?.execute { cb?.onCellInfo(emptyList()) }
                            param.result = null
                        }
                    }
                )
            }
        }

        // 3. 屏蔽被动基站监听（PhoneStateListener / Android 12+ TelephonyCallback）
        runCatching {
            XposedBridge.hookAllMethods(
                TelephonyManager::class.java,
                "listen",
                object : XC_MethodHook() {
                    @Suppress("DEPRECATION")
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!shouldBlockWifiCell()) return
                        val args = param.args ?: return
                        if (args.size >= 2 && args[1] is Int) {
                            val events = args[1] as Int
                            val mask = PhoneStateListener.LISTEN_CELL_LOCATION or
                                PhoneStateListener.LISTEN_CELL_INFO
                            args[1] = events and mask.inv()
                        }
                    }
                }
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                XposedBridge.hookAllMethods(
                    TelephonyManager::class.java,
                    "registerTelephonyCallback",
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!shouldBlockWifiCell()) return
                            val args = param.args ?: return
                            for (arg in args) {
                                if (arg is TelephonyCallback.CellInfoListener) {
                                    hookCellCallbackClass(arg.javaClass)
                                }
                            }
                        }
                    }
                )
            }
        }

        // 4. 屏蔽硬件原始 NMEA 卫星报文，防止与虚拟坐标交叉校验冲突
        runCatching {
            XposedBridge.hookAllMethods(
                LocationManager::class.java,
                "addNmeaListener",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (shouldBlockWifiCell()) param.result = false
                    }
                }
            )
        }
    }

    private fun hookCellCallbackClass(clazz: Class<*>) {
        if (!hookedCellCallbacks.add(clazz.name)) return
        runCatching {
            XposedBridge.hookAllMethods(
                clazz,
                "onCellInfoChanged",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!shouldBlockWifiCell()) return
                        val args = param.args ?: return
                        if (args.isNotEmpty()) {
                            args[0] = emptyList<CellInfo>()
                        }
                    }
                }
            )
        }
    }

    private fun hookLocationForceOverride() {
        runCatching {
            XposedHelpers.findAndHookMethod(
                Location::class.java,
                "getLatitude",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (shouldForceOverride()) param.result = targetLat()
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                Location::class.java,
                "getLongitude",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (shouldForceOverride()) param.result = targetLng()
                    }
                }
            )
        }.onFailure { XposedBridge.log(it) }
    }
}
