package com.mockloc.pro.xposed

import android.content.ContentResolver
import android.location.Location
import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import android.telephony.CellInfo
import android.telephony.TelephonyManager
import com.mockloc.pro.ConfigStore
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.util.concurrent.Executor

class LocationHookEntry : IXposedHookLoadPackage {

    companion object {
        private const val MODULE_PKG = "com.mockloc.pro"
        private val prefs by lazy { XSharedPreferences(MODULE_PKG, ConfigStore.PREF_NAME) }

        @Volatile
        private var lastReloadMs = 0L

        private fun refreshIfNeeded() {
            val now = System.currentTimeMillis()
            if (now - lastReloadMs > 800L) {
                lastReloadMs = now
                prefs.reload()
            }
        }

        private fun isActive(): Boolean {
            refreshIfNeeded()
            return prefs.getBoolean(ConfigStore.KEY_ACTIVE, false)
        }

        private fun shouldHideMock(): Boolean = isActive() && prefs.getBoolean(ConfigStore.KEY_HIDE_MOCK, true)
        private fun shouldBlockWifiCell(): Boolean = isActive() && prefs.getBoolean(ConfigStore.KEY_BLOCK_WIFI_CELL, true)
        private fun shouldForceOverride(): Boolean = isActive() && prefs.getBoolean(ConfigStore.KEY_FORCE_OVERRIDE, false)
        private fun targetLat(): Double = prefs.getString(ConfigStore.KEY_LAT, "0")?.toDoubleOrNull() ?: 0.0
        private fun targetLng(): Double = prefs.getString(ConfigStore.KEY_LNG, "0")?.toDoubleOrNull() ?: 0.0
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName == MODULE_PKG) return

        hookMockFlags()
        hookSettingsMockCheck()
        hookWifiAndCell()
        hookLocationForceOverride()
    }

    private fun hookMockFlags() {
        runCatching {
            XposedHelpers.findAndHookMethod(
                Location::class.java, "isFromMockProvider",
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
                    Location::class.java, "isMock",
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
                Settings.Secure::class.java, "getString",
                ContentResolver::class.java, String::class.java,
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

    private fun hookWifiAndCell() {
        runCatching {
            XposedHelpers.findAndHookMethod(
                WifiManager::class.java, "getScanResults",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (shouldBlockWifiCell()) param.result = emptyList<ScanResult>()
                    }
                }
            )
        }
        runCatching {
            XposedHelpers.findAndHookMethod(
                WifiInfo::class.java, "getBSSID",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (shouldBlockWifiCell()) param.result = "02:00:00:00:00:00"
                    }
                }
            )
        }
        runCatching {
            XposedHelpers.findAndHookMethod(
                TelephonyManager::class.java, "getAllCellInfo",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (shouldBlockWifiCell()) param.result = emptyList<CellInfo>()
                    }
                }
            )
        }
        runCatching {
            XposedHelpers.findAndHookMethod(
                TelephonyManager::class.java, "getCellLocation",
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
                    TelephonyManager::class.java, "requestCellInfoUpdate",
                    Executor::class.java, TelephonyManager.CellInfoCallback::class.java,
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
    }

    private fun hookLocationForceOverride() {
        runCatching {
            XposedHelpers.findAndHookMethod(
                Location::class.java, "getLatitude",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (shouldForceOverride()) param.result = targetLat()
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                Location::class.java, "getLongitude",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (shouldForceOverride()) param.result = targetLng()
                    }
                }
            )
        }.onFailure { XposedBridge.log(it) }
    }
}
