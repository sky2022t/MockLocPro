package com.mockloc.pro.xposed

import android.location.Location
import android.os.Handler
import android.os.HandlerThread
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.util.concurrent.ConcurrentHashMap

object CommercialSdkHook {
    private val hookedClasses = ConcurrentHashMap.newKeySet<String>()
    private val retryHandler by lazy {
        val t = HandlerThread("MockLocSdkHookRetry").apply {
            isDaemon = true
            start()
        }
        Handler(t.looper)
    }

    fun install(cl: ClassLoader) {
        // 针对微信/企微动态加载与加固壳，按 0s / 1.5s / 5s / 15s 尝试挂载
        val delays = longArrayOf(0L, 1500L, 5000L, 15000L)
        for (delay in delays) {
            if (delay == 0L) {
                tryHookAll(cl)
            } else {
                retryHandler.postDelayed({ tryHookAll(cl) }, delay)
            }
        }
    }

    private fun tryHookAll(cl: ClassLoader) {
        runCatching { hookTencentSdk(cl) }
        runCatching { hookAmapSdk(cl) }
        runCatching { hookBaiduSdk(cl) }
        runCatching { hookGmsFused(cl) }
    }

    // 1. 腾讯定位 SDK（微信 / 企业微信）
    private fun hookTencentSdk(cl: ClassLoader) {
        val managerNames = listOf(
            "com.tencent.map.geolocation.TencentLocationManager",
            "com.tencent.map.geolocation.sapp.TencentLocationManager"
        )
        for (mgrName in managerNames) {
            val mgrClass = XposedHelpers.findClassIfExists(mgrName, cl) ?: continue
            if (!hookedClasses.add("mgr:$mgrName")) continue

            val captureListenerHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val args = param.args ?: return
                    for (arg in args) {
                        if (arg == null) continue
                        val cls = arg.javaClass
                        val isTencentListener = cls.interfaces.any {
                            it.name.endsWith("TencentLocationListener")
                        } || cls.methods.any { it.name == "onLocationChanged" && it.parameterTypes.size == 3 }
                        if (isTencentListener) {
                            hookTencentListenerClass(cls)
                        }
                    }
                }
            }

            runCatching { XposedBridge.hookAllMethods(mgrClass, "requestLocationUpdates", captureListenerHook) }
            runCatching { XposedBridge.hookAllMethods(mgrClass, "requestSingleFreshLocation", captureListenerHook) }
            runCatching {
                XposedBridge.hookAllMethods(
                    mgrClass,
                    "getLastKnownLocation",
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val loc = param.result ?: return
                            hookTencentLocationImpl(loc.javaClass)
                        }
                    }
                )
            }
        }
    }

    private fun hookTencentListenerClass(listenerClass: Class<*>) {
        if (!hookedClasses.add("t_listener:${listenerClass.name}")) return
        runCatching {
            XposedBridge.hookAllMethods(
                listenerClass,
                "onLocationChanged",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val args = param.args ?: return
                        if (args.isEmpty()) return
                        val locObj = args[0] ?: return
                        hookTencentLocationImpl(locObj.javaClass)
                        // 若 SDK 返回了有效位置对象且启用了接管，强制将错误码归零
                        if (HookConfig.shouldHookCommercialSdk() && args.size >= 2 && args[1] is Int) {
                            args[1] = 0
                        }
                    }
                }
            )
        }
    }

    private fun hookTencentLocationImpl(locClass: Class<*>) {
        if (!hookedClasses.add("t_loc:${locClass.name}")) return

        fun resolveCoord(obj: Any?): Pair<Double, Double> {
            val coordType = runCatching {
                XposedHelpers.callMethod(obj, "getCoordinateType") as? Int
            }.getOrDefault(1)
            // TencentLocation: 0 = WGS-84, 1 = GCJ-02
            return if (coordType == 0) HookConfig.targetWgsWithDrift() else HookConfig.targetGcjWithDrift()
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                locClass,
                "getLatitude",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (HookConfig.shouldHookCommercialSdk()) {
                            param.result = resolveCoord(param.thisObject).first
                        }
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                locClass,
                "getLongitude",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (HookConfig.shouldHookCommercialSdk()) {
                            param.result = resolveCoord(param.thisObject).second
                        }
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                locClass,
                "getAccuracy",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (HookConfig.shouldHookCommercialSdk()) param.result = 4.5f
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                locClass,
                "getProvider",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (HookConfig.shouldHookCommercialSdk()) param.result = "gps"
                    }
                }
            )
        }
    }

    // 2. 高德定位 SDK
    private fun hookAmapSdk(cl: ClassLoader) {
        val amapClass = XposedHelpers.findClassIfExists("com.amap.api.location.AMapLocation", cl) ?: return
        if (!hookedClasses.add("amap:${amapClass.name}")) return

        runCatching {
            XposedHelpers.findAndHookMethod(
                amapClass,
                "getLatitude",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (HookConfig.shouldHookCommercialSdk()) {
                            param.result = HookConfig.targetGcjWithDrift().first
                        }
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                amapClass,
                "getLongitude",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (HookConfig.shouldHookCommercialSdk()) {
                            param.result = HookConfig.targetGcjWithDrift().second
                        }
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                amapClass,
                "getLocationType",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (HookConfig.shouldHookCommercialSdk()) param.result = 1 // GPS 定位结果
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                amapClass,
                "getSatellites",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (HookConfig.shouldHookCommercialSdk()) param.result = 14
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                amapClass,
                "isMock",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (HookConfig.shouldHideMock()) param.result = false
                    }
                }
            )
        }
    }

    // 3. 百度定位 SDK（自动识别 bd09ll / gcj02 / wgs84）
    private fun hookBaiduSdk(cl: ClassLoader) {
        val bdClass = XposedHelpers.findClassIfExists("com.baidu.location.BDLocation", cl) ?: return
        if (!hookedClasses.add("bd:${bdClass.name}")) return

        fun resolveBdCoord(obj: Any?): Pair<Double, Double> {
            val coorType = runCatching {
                (XposedHelpers.callMethod(obj, "getCoorType") as? String)?.lowercase()
            }.getOrNull() ?: "gcj02"
            return when {
                coorType.contains("bd09") -> HookConfig.targetBd09WithDrift()
                coorType.contains("wgs") -> HookConfig.targetWgsWithDrift()
                else -> HookConfig.targetGcjWithDrift()
            }
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                bdClass,
                "getLatitude",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (HookConfig.shouldHookCommercialSdk()) {
                            param.result = resolveBdCoord(param.thisObject).first
                        }
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                bdClass,
                "getLongitude",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (HookConfig.shouldHookCommercialSdk()) {
                            param.result = resolveBdCoord(param.thisObject).second
                        }
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                bdClass,
                "getLocType",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (HookConfig.shouldHookCommercialSdk()) param.result = 61 // GPS 定位成功
                    }
                }
            )
        }
    }

    // 4. Google Play Services FusedLocation LocationResult
    private fun hookGmsFused(cl: ClassLoader) {
        val gmsClass = XposedHelpers.findClassIfExists("com.google.android.gms.location.LocationResult", cl) ?: return
        if (!hookedClasses.add("gms:${gmsClass.name}")) return

        runCatching {
            XposedHelpers.findAndHookMethod(
                gmsClass,
                "getLastLocation",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!HookConfig.shouldHookCommercialSdk()) return
                        val loc = param.result as? Location
                        if (loc != null) HookConfig.rewriteLocationInPlace(loc)
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                gmsClass,
                "getLocations",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!HookConfig.shouldHookCommercialSdk()) return
                        @Suppress("UNCHECKED_CAST")
                        val list = param.result as? List<Location> ?: return
                        for (loc in list) HookConfig.rewriteLocationInPlace(loc)
                    }
                }
            )
        }
    }
}
