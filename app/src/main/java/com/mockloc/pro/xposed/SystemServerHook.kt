package com.mockloc.pro.xposed

import android.location.Location
import android.net.NetworkCapabilities
import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import android.os.Binder
import android.os.Build
import android.os.Parcel
import android.os.Process
import android.telephony.CellInfo
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

object SystemServerHook {

    private fun isThirdPartyCaller(): Boolean {
        return Binder.getCallingUid() >= Process.FIRST_APPLICATION_UID
    }

    fun hookSystemServer(lpparam: XC_LoadPackage.LoadPackageParam) {
        val cl = lpparam.classLoader
        hookSystemMockFlags()
        hookLocationDistribution(cl)
        hookSystemWifiAndConnectivity(cl)
    }

    fun hookPhoneProcess(lpparam: XC_LoadPackage.LoadPackageParam) {
        val cl = lpparam.classLoader
        // 在 com.android.phone 源头屏蔽第三方 App 的基站查询
        val phoneMgrClass = XposedHelpers.findClassIfExists(
            "com.android.phone.PhoneInterfaceManager", cl
        ) ?: return

        runCatching {
            XposedBridge.hookAllMethods(
                phoneMgrClass,
                "getAllCellInfo",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (HookConfig.shouldBlockWifiCell() && isThirdPartyCaller()) {
                            param.result = emptyList<CellInfo>()
                        }
                    }
                }
            )
        }

        runCatching {
            XposedBridge.hookAllMethods(
                phoneMgrClass,
                "getCellLocation",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (HookConfig.shouldBlockWifiCell() && isThirdPartyCaller()) {
                            param.result = null
                        }
                    }
                }
            )
        }
    }

    private fun hookSystemMockFlags() {
        // 源头阻止 system_server 给 Location 打上 mock 标志位
        runCatching {
            XposedBridge.hookAllMethods(
                Location::class.java,
                "setMock",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (HookConfig.shouldHideMock() && param.args?.isNotEmpty() == true) {
                            param.args[0] = false
                        }
                    }
                }
            )
        }
        runCatching {
            XposedBridge.hookAllMethods(
                Location::class.java,
                "setIsFromMockProvider",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (HookConfig.shouldHideMock() && param.args?.isNotEmpty() == true) {
                            param.args[0] = false
                        }
                    }
                }
            )
        }
    }

    private fun hookLocationDistribution(cl: ClassLoader) {
        // 1. Android 12–16 LocationProviderManager 分发总入口
        val lpmClass = XposedHelpers.findClassIfExists(
            "com.android.server.location.provider.LocationProviderManager", cl
        )
        if (lpmClass != null) {
            runCatching {
                XposedBridge.hookAllMethods(
                    lpmClass,
                    "onReportLocation",
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!HookConfig.isActive()) return
                            val locationResult = param.args?.firstOrNull() ?: return
                            val list = runCatching {
                                @Suppress("UNCHECKED_CAST")
                                XposedHelpers.callMethod(locationResult, "getLocations") as? List<Location>
                            }.getOrNull() ?: return
                            for (loc in list) {
                                runCatching { HookConfig.rewriteLocationInPlace(loc) }
                            }
                        }
                    }
                )
            }

            for (methodName in listOf("getLastLocation", "getLastLocationUnsafe")) {
                runCatching {
                    XposedBridge.hookAllMethods(
                        lpmClass,
                        methodName,
                        object : XC_MethodHook() {
                            override fun afterHookedMethod(param: MethodHookParam) {
                                if (!HookConfig.isActive()) return
                                val loc = param.result as? Location ?: return
                                runCatching { HookConfig.rewriteLocationInPlace(loc) }
                            }
                        }
                    )
                }
            }
        }

        // 2. LocationManagerService 缓存位置兜底改写
        val lmsClass = XposedHelpers.findClassIfExists(
            "com.android.server.location.LocationManagerService", cl
        )
        if (lmsClass != null) {
            runCatching {
                XposedBridge.hookAllMethods(
                    lmsClass,
                    "getLastLocation",
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (!HookConfig.isActive() || !isThirdPartyCaller()) return
                            val loc = param.result as? Location
                            if (loc != null) {
                                runCatching { HookConfig.rewriteLocationInPlace(loc) }
                            } else {
                                param.result = HookConfig.buildFakeLocation()
                            }
                        }
                    }
                )
            }
        }
    }

    private fun hookSystemWifiAndConnectivity(cl: ClassLoader) {
        // 1. WifiServiceImpl：仅对普通应用隐藏周围扫描列表与真实 BSSID
        val wifiServiceClass = XposedHelpers.findClassIfExists(
            "com.android.server.wifi.WifiServiceImpl", cl
        )
        if (wifiServiceClass != null) {
            runCatching {
                XposedBridge.hookAllMethods(
                    wifiServiceClass,
                    "getScanResults",
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (HookConfig.shouldBlockWifiCell() && isThirdPartyCaller()) {
                                param.result = emptyList<ScanResult>()
                            }
                        }
                    }
                )
            }
            runCatching {
                XposedBridge.hookAllMethods(
                    wifiServiceClass,
                    "getConnectionInfo",
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (!HookConfig.shouldBlockWifiCell() || !isThirdPartyCaller()) return
                            val wifi = param.result as? WifiInfo ?: return
                            cloneAndSanitizeWifiInfo(wifi)?.let { param.result = it }
                        }
                    }
                )
            }
        }

        // 2. ConnectivityService：堵死 Android 12+ 经 NetworkCapabilities 下发的真实 Wi-Fi BSSID
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val connClass = XposedHelpers.findClassIfExists(
                "com.android.server.ConnectivityService", cl
            ) ?: XposedHelpers.findClassIfExists(
                "com.android.server.connectivity.ConnectivityService", cl
            )
            if (connClass != null) {
                runCatching {
                    XposedBridge.hookAllMethods(
                        connClass,
                        "getNetworkCapabilities",
                        object : XC_MethodHook() {
                            override fun afterHookedMethod(param: MethodHookParam) {
                                if (!HookConfig.shouldBlockWifiCell() || !isThirdPartyCaller()) return
                                val nc = param.result as? NetworkCapabilities ?: return
                                val transport = nc.transportInfo as? WifiInfo ?: return
                                val safeNc = cloneNetworkCapabilitiesWithCleanWifi(nc, transport)
                                if (safeNc != null) param.result = safeNc
                            }
                        }
                    )
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun cloneAndSanitizeWifiInfo(src: WifiInfo): WifiInfo? {
        return runCatching {
            val p = Parcel.obtain()
            try {
                p.writeParcelable(src, 0)
                p.setDataPosition(0)
                val copy = p.readParcelable<WifiInfo>(WifiInfo::class.java.classLoader) ?: return null
                sanitizeWifiFields(copy)
                copy
            } finally {
                p.recycle()
            }
        }.getOrNull()
    }

    @Suppress("DEPRECATION")
    private fun cloneNetworkCapabilitiesWithCleanWifi(
        nc: NetworkCapabilities,
        wifi: WifiInfo
    ): NetworkCapabilities? {
        return runCatching {
            val safeWifi = cloneAndSanitizeWifiInfo(wifi) ?: return null
            val p = Parcel.obtain()
            try {
                p.writeParcelable(nc, 0)
                p.setDataPosition(0)
                val ncCopy = p.readParcelable<NetworkCapabilities>(
                    NetworkCapabilities::class.java.classLoader
                ) ?: return null
                XposedHelpers.setObjectField(ncCopy, "mTransportInfo", safeWifi)
                ncCopy
            } finally {
                p.recycle()
            }
        }.getOrNull()
    }

    private fun sanitizeWifiFields(wifi: WifiInfo) {
        runCatching { XposedHelpers.setObjectField(wifi, "mBSSID", "02:00:00:00:00:00") }
        runCatching { XposedHelpers.setObjectField(wifi, "mMacAddress", "02:00:00:00:00:00") }
        runCatching { XposedHelpers.setObjectField(wifi, "mWifiSsid", null) }
    }
}
