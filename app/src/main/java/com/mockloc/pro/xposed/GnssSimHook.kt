package com.mockloc.pro.xposed

import android.location.GnssStatus
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import kotlin.math.sin
import kotlin.random.Random

object GnssSimHook {
    private val hookedCallbacks = ConcurrentHashMap.newKeySet<String>()
    private val activeTickers = ConcurrentHashMap<Int, Runnable>()
    private val tickerHandler by lazy { Handler(Looper.getMainLooper()) }
    private val dispatchingFake = ThreadLocal<Boolean>()

    private data class SatSpec(
        val constellation: Int,
        val svid: Int,
        val baseCn0: Float,
        val elevation: Float,
        val azimuth: Float,
        val carrierHz: Float,
        val usedInFix: Boolean
    )

    // 14 颗多星座物理分布（GPS + 北斗 + GLONASS + Galileo）
    private val satSpecs = listOf(
        SatSpec(GnssStatus.CONSTELLATION_GPS, 3, 38.5f, 68f, 35f, 1575.42e6f, true),
        SatSpec(GnssStatus.CONSTELLATION_GPS, 8, 35.2f, 52f, 115f, 1575.42e6f, true),
        SatSpec(GnssStatus.CONSTELLATION_GPS, 14, 33.8f, 44f, 205f, 1575.42e6f, true),
        SatSpec(GnssStatus.CONSTELLATION_GPS, 22, 31.4f, 31f, 290f, 1575.42e6f, true),
        SatSpec(GnssStatus.CONSTELLATION_GPS, 27, 26.5f, 18f, 340f, 1575.42e6f, false),
        SatSpec(GnssStatus.CONSTELLATION_BEIDOU, 6, 40.2f, 74f, 155f, 1561.098e6f, true),
        SatSpec(GnssStatus.CONSTELLATION_BEIDOU, 11, 37.6f, 61f, 78f, 1561.098e6f, true),
        SatSpec(GnssStatus.CONSTELLATION_BEIDOU, 19, 34.1f, 47f, 245f, 1561.098e6f, true),
        SatSpec(GnssStatus.CONSTELLATION_BEIDOU, 28, 32.0f, 36f, 312f, 1561.098e6f, true),
        SatSpec(GnssStatus.CONSTELLATION_GLONASS, 4, 34.8f, 55f, 18f, 1602.0e6f, true),
        SatSpec(GnssStatus.CONSTELLATION_GLONASS, 15, 30.9f, 39f, 142f, 1602.0e6f, true),
        SatSpec(GnssStatus.CONSTELLATION_GLONASS, 21, 27.3f, 22f, 268f, 1602.0e6f, false),
        SatSpec(GnssStatus.CONSTELLATION_GALILEO, 5, 36.0f, 58f, 92f, 1575.42e6f, true),
        SatSpec(GnssStatus.CONSTELLATION_GALILEO, 12, 32.6f, 41f, 222f, 1575.42e6f, true)
    )

    fun install() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return

        runCatching {
            XposedBridge.hookAllMethods(
                LocationManager::class.java,
                "registerGnssStatusCallback",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val args = param.args ?: return
                        val cb = args.firstOrNull { it is GnssStatus.Callback } as? GnssStatus.Callback ?: return
                        val executor = args.firstOrNull { it is Executor } as? Executor
                        val handler = args.firstOrNull { it is Handler } as? Handler
                        hookCallbackClass(cb.javaClass)
                        startSimTicker(cb, executor, handler)
                    }
                }
            )
        }

        runCatching {
            XposedBridge.hookAllMethods(
                LocationManager::class.java,
                "unregisterGnssStatusCallback",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val cb = param.args?.firstOrNull { it is GnssStatus.Callback } as? GnssStatus.Callback ?: return
                        stopSimTicker(cb)
                    }
                }
            )
        }
    }

    private fun hookCallbackClass(clazz: Class<*>) {
        if (!hookedCallbacks.add(clazz.name)) return
        runCatching {
            XposedBridge.hookAllMethods(
                clazz,
                "onSatelliteStatusChanged",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (dispatchingFake.get() == true) return
                        if (!HookConfig.shouldSimulateGnss()) return
                        val args = param.args ?: return
                        if (args.isNotEmpty()) {
                            args[0] = buildSimulatedGnssStatus()
                        }
                    }
                }
            )
        }
    }

    private fun startSimTicker(
        callback: GnssStatus.Callback,
        executor: Executor?,
        handler: Handler?
    ) {
        val key = System.identityHashCode(callback)
        stopSimTicker(callback)

        val cbRef = WeakReference(callback)
        var startedSent = false

        fun dispatch(block: (GnssStatus.Callback) -> Unit) {
            val cb = cbRef.get() ?: return
            val run = Runnable {
                dispatchingFake.set(true)
                try {
                    runCatching { block(cb) }
                } finally {
                    dispatchingFake.set(false)
                }
            }
            when {
                executor != null -> executor.execute(run)
                handler != null -> handler.post(run)
                else -> tickerHandler.post(run)
            }
        }

        val task = object : Runnable {
            override fun run() {
                if (cbRef.get() == null) {
                    activeTickers.remove(key)
                    return
                }
                if (HookConfig.shouldSimulateGnss()) {
                    if (!startedSent) {
                        startedSent = true
                        dispatch {
                            it.onStarted()
                            it.onFirstFix(950)
                        }
                    }
                    val fakeStatus = buildSimulatedGnssStatus()
                    dispatch { it.onSatelliteStatusChanged(fakeStatus) }
                }
                tickerHandler.postDelayed(this, 1000L)
            }
        }

        activeTickers[key] = task
        tickerHandler.postDelayed(task, 250L)
    }

    private fun stopSimTicker(callback: GnssStatus.Callback) {
        val key = System.identityHashCode(callback)
        activeTickers.remove(key)?.let { tickerHandler.removeCallbacks(it) }
    }

    private fun buildSimulatedGnssStatus(): GnssStatus {
        val builder = GnssStatus.Builder()
        val phase = (System.currentTimeMillis() % 60_000L) / 60_000.0 * Math.PI * 2.0
        for (sat in satSpecs) {
            // 叠加缓变正弦波动 + 微弱噪声，模拟真实大气信噪比呼吸起伏
            val wave = (sin(phase + sat.svid) * 1.4).toFloat()
            val noise = (Random.nextFloat() - 0.5f) * 1.2f
            val cn0 = (sat.baseCn0 + wave + noise).coerceIn(18.0f, 46.0f)
            val basebandCn0 = (cn0 - 2.8f + (Random.nextFloat() - 0.5f) * 0.6f).coerceIn(15.0f, 43.0f)
            val az = (sat.azimuth + (sin(phase * 0.2) * 0.8).toFloat() + 360f) % 360f
            builder.addSatellite(
                sat.constellation,
                sat.svid,
                cn0,
                sat.elevation,
                az,
                true,
                true,
                sat.usedInFix,
                true,
                sat.carrierHz,
                true,
                basebandCn0
            )
        }
        return builder.build()
    }
}
