package com.mockloc.pro.xposed

import android.content.ContentResolver
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.provider.Settings
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.function.Consumer

class LocationHookEntry : IXposedHookLoadPackage {

    companion object {
        private val hookedListeners = ConcurrentHashMap.newKeySet<String>()
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        when (lpparam.packageName) {
            HookConfig.MODULE_PKG -> return
            "android" -> {
                runCatching { SystemServerHook.hookSystemServer(lpparam) }
                    .onFailure { XposedBridge.log(it) }
                return
            }
            "com.android.phone" -> {
                runCatching { SystemServerHook.hookPhoneProcess(lpparam) }
                    .onFailure { XposedBridge.log(it) }
                return
            }
        }

        // 目标 App 进程：基础抹标 + 定位回调劫持 + 防侧漏 + GNSS 仿真 + 商业 SDK 接管
        hookMockFlags()
        hookSettingsMockCheck()
        hookLocationManager()
        hookLocationForceOverride()
        LeakGuardHook.install()
        GnssSimHook.install()
        CommercialSdkHook.install(lpparam.classLoader)
    }

    private fun hookMockFlags() {
        runCatching {
            XposedHelpers.findAndHookMethod(
                Location::class.java,
                "isFromMockProvider",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (HookConfig.shouldHideMock()) param.result = false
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
                            if (HookConfig.shouldHideMock()) param.result = false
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
                        if (HookConfig.shouldHideMock() && param.args[1] == "mock_location") {
                            param.result = "0"
                        }
                    }
                }
            )
        }
    }

    private fun hookLocationManager() {
        runCatching {
            XposedBridge.hookAllMethods(
                LocationManager::class.java,
                "getLastKnownLocation",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!HookConfig.isActive()) return
                        val provider = (param.args?.firstOrNull() as? String)
                            ?: LocationManager.GPS_PROVIDER
                        param.result = HookConfig.buildFakeLocation(provider)
                    }
                }
            )
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                XposedBridge.hookAllMethods(
                    LocationManager::class.java,
                    "getCurrentLocation",
                    object : XC_MethodHook() {
                        @Suppress("UNCHECKED_CAST")
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!HookConfig.isActive()) return
                            val args = param.args ?: return
                            val provider = (args.firstOrNull() as? String)
                                ?: LocationManager.GPS_PROVIDER
                            val executor = args.firstOrNull { it is Executor } as? Executor
                            val consumer = args.firstOrNull { it is Consumer<*> } as? Consumer<Location>
                            if (executor != null && consumer != null) {
                                val fakeLoc = HookConfig.buildFakeLocation(provider)
                                executor.execute { consumer.accept(fakeLoc) }
                                param.result = null
                            }
                        }
                    }
                )
            }
        }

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
                        if (!HookConfig.isActive()) return
                        val args = param.args ?: return
                        if (args.isEmpty()) return
                        when (val first = args[0]) {
                            is Location -> {
                                val provider = first.provider ?: LocationManager.GPS_PROVIDER
                                args[0] = HookConfig.buildFakeLocation(provider)
                            }
                            is List<*> -> {
                                val firstProvider = (first.firstOrNull() as? Location)?.provider
                                    ?: LocationManager.GPS_PROVIDER
                                args[0] = listOf(HookConfig.buildFakeLocation(firstProvider))
                            }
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
                        if (HookConfig.shouldForceOverride()) {
                            param.result = HookConfig.targetWgsWithDrift().first
                        }
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                Location::class.java,
                "getLongitude",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (HookConfig.shouldForceOverride()) {
                            param.result = HookConfig.targetWgsWithDrift().second
                        }
                    }
                }
            )
        }.onFailure { XposedBridge.log(it) }
    }
}
