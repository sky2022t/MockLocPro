package com.mockloc.pro.xposed

import android.location.LocationManager
import android.net.NetworkCapabilities
import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.telephony.CellInfo
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

object LeakGuardHook {
    private val hookedCellCallbacks = ConcurrentHashMap.newKeySet<String>()

    fun install() {
        hookWifiLeaks()
        hookNetworkCapabilitiesLeak()
        hookTelephonyAndServiceStateLeaks()
        hookRawGnssLeaks()
    }

    private fun hookWifiLeaks() {
        runCatching {
            XposedHelpers.findAndHookMethod(
                WifiManager::class.java,
                "getScanResults",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (HookConfig.shouldBlockWifiCell()) param.result = emptyList<ScanResult>()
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
                        if (HookConfig.shouldBlockWifiCell()) param.result = "02:00:00:00:00:00"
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
                        if (HookConfig.shouldBlockWifiCell()) param.result = "<unknown ssid>"
                    }
                }
            )
        }
        runCatching {
            XposedHelpers.findAndHookMethod(
                WifiInfo::class.java,
                "getMacAddress",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (HookConfig.shouldBlockWifiCell()) param.result = "02:00:00:00:00:00"
                    }
                }
            )
        }
    }

    private fun hookNetworkCapabilitiesLeak() {
        // 堵死 Android 12+ 通过 NetworkCapabilities.getTransportInfo() 读取已连接 Wi-Fi 真实 BSSID
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    NetworkCapabilities::class.java,
                    "getTransportInfo",
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (!HookConfig.shouldBlockWifiCell()) return
                            val wifi = param.result as? WifiInfo ?: return
                            runCatching { XposedHelpers.setObjectField(wifi, "mBSSID", "02:00:00:00:00:00") }
                            runCatching { XposedHelpers.setObjectField(wifi, "mMacAddress", "02:00:00:00:00:00") }
                        }
                    }
                )
            }
        }
    }

    private fun hookTelephonyAndServiceStateLeaks() {
        // 1. 堵死 Android 11+ 通过 ServiceState -> NetworkRegistrationInfo.getCellIdentity() 泄露真实基站
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val nriClass = XposedHelpers.findClassIfExists(
                "android.telephony.NetworkRegistrationInfo", null
            )
            if (nriClass != null) {
                runCatching {
                    XposedHelpers.findAndHookMethod(
                        nriClass,
                        "getCellIdentity",
                        object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                if (HookConfig.shouldBlockWifiCell()) param.result = null
                            }
                        }
                    )
                }
            }
        }

        // 2. 同步与异步基站扫描
        runCatching {
            XposedHelpers.findAndHookMethod(
                TelephonyManager::class.java,
                "getAllCellInfo",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (HookConfig.shouldBlockWifiCell()) param.result = emptyList<CellInfo>()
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
                        if (HookConfig.shouldBlockWifiCell()) param.result = null
                    }
                }
            )
        }
        runCatching {
            XposedHelpers.findAndHookMethod(
                TelephonyManager::class.java,
                "getNeighboringCellInfo",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (HookConfig.shouldBlockWifiCell()) param.result = emptyList<Any>()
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
                            if (!HookConfig.shouldBlockWifiCell()) return
                            val executor = param.args[0] as? Executor
                            val cb = param.args[1] as? TelephonyManager.CellInfoCallback
                            executor?.execute { cb?.onCellInfo(emptyList()) }
                            param.result = null
                        }
                    }
                )
            }
        }

        // 3. 被动基站监听（PhoneStateListener / TelephonyCallback）
        runCatching {
            XposedBridge.hookAllMethods(
                TelephonyManager::class.java,
                "listen",
                object : XC_MethodHook() {
                    @Suppress("DEPRECATION")
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!HookConfig.shouldBlockWifiCell()) return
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
                            if (!HookConfig.shouldBlockWifiCell()) return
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
    }

    private fun hookCellCallbackClass(clazz: Class<*>) {
        if (!hookedCellCallbacks.add(clazz.name)) return
        runCatching {
            XposedBridge.hookAllMethods(
                clazz,
                "onCellInfoChanged",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!HookConfig.shouldBlockWifiCell()) return
                        val args = param.args ?: return
                        if (args.isNotEmpty()) args[0] = emptyList<CellInfo>()
                    }
                }
            )
        }
    }

    private fun hookRawGnssLeaks() {
        // 屏蔽 NMEA 原始报文、GNSS 原始测量值与导航电文，避免硬件真实数据与虚拟坐标冲突
        for (method in listOf(
            "addNmeaListener",
            "registerGnssMeasurementsCallback",
            "registerGnssNavigationMessageCallback"
        )) {
            runCatching {
                XposedBridge.hookAllMethods(
                    LocationManager::class.java,
                    method,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (HookConfig.shouldBlockWifiCell()) param.result = false
                        }
                    }
                )
            }
        }
    }
}
