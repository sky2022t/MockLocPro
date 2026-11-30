package com.mockloc.pro

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.mockloc.pro.databinding.ActivityMainBinding
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var mapLat = 39.9087
    private var mapLng = 116.3975
    private var tileMode = "amap"

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupWebView()
        setupControls()
        updateCoordDisplay()
        refreshStatusUi()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        binding.mapWebView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        binding.mapWebView.addJavascriptInterface(MapJsBridge(), "AndroidBridge")
        binding.mapWebView.loadUrl("file:///android_asset/map.html")
    }

    private fun setupControls() {
        binding.btnTileSwitch.setOnClickListener {
            tileMode = if (tileMode == "amap") "osm" else "amap"
            binding.btnTileSwitch.text = if (tileMode == "amap") "图源: 高德" else "图源: OSM"
            binding.switchGcj02.isChecked = (tileMode == "amap")
            binding.mapWebView.evaluateJavascript("window.setTileMode('$tileMode')", null)
            updateCoordDisplay()
        }

        binding.btnJump.setOnClickListener {
            val lat = binding.etLat.text.toString().toDoubleOrNull()
            val lng = binding.etLng.text.toString().toDoubleOrNull()
            if (lat == null || lng == null || lat !in -85.0..85.0 || lng !in -180.0..180.0) {
                Toast.makeText(this, "请输入有效经纬度", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            mapLat = lat
            mapLng = lng
            binding.mapWebView.evaluateJavascript("window.setCenter($lat, $lng)", null)
            updateCoordDisplay()
            syncIfRunning()
        }

        val onOptionChanged = { _: Any, _: Boolean ->
            updateCoordDisplay()
            syncIfRunning()
        }
        binding.switchGcj02.setOnCheckedChangeListener(onOptionChanged)
        binding.switchHideMock.setOnCheckedChangeListener(onOptionChanged)
        binding.switchBlockWifiCell.setOnCheckedChangeListener(onOptionChanged)
        binding.switchForceOverride.setOnCheckedChangeListener(onOptionChanged)

        binding.btnToggleMock.setOnClickListener {
            if (MockLocationService.isRunning) {
                stopMockFlow()
            } else {
                startMockFlow()
            }
        }
    }

    private fun currentWgs84(): Pair<Double, Double> {
        return if (binding.switchGcj02.isChecked) {
            CoordTransform.gcj02ToWgs84(mapLat, mapLng)
        } else {
            mapLat to mapLng
        }
    }

    private fun startMockFlow() {
        binding.btnToggleMock.isEnabled = false
        thread {
            val ok = RootHelper.grantAllPermissions(packageName)
            runOnUiThread {
                binding.btnToggleMock.isEnabled = true
                if (!ok) {
                    Toast.makeText(this, "Root 授权失败，请先在 Root 管理器中放行本应用", Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                val (wgsLat, wgsLng) = currentWgs84()
                saveCurrentConfig(active = true, wgsLat = wgsLat, wgsLng = wgsLng)

                val intent = Intent(this, MockLocationService::class.java).apply {
                    action = MockLocationService.ACTION_START
                    putExtra(MockLocationService.EXTRA_LAT, wgsLat)
                    putExtra(MockLocationService.EXTRA_LNG, wgsLng)
                }
                ContextCompat.startForegroundService(this, intent)
                refreshStatusUi(forceRunning = true)
            }
        }
    }

    private fun stopMockFlow() {
        val (wgsLat, wgsLng) = currentWgs84()
        saveCurrentConfig(active = false, wgsLat = wgsLat, wgsLng = wgsLng)

        val intent = Intent(this, MockLocationService::class.java).apply {
            action = MockLocationService.ACTION_STOP
        }
        startService(intent)
        thread { RootHelper.revokeMockLocation(packageName) }
        refreshStatusUi(forceRunning = false)
    }

    private fun syncIfRunning() {
        if (!MockLocationService.isRunning) return
        val (wgsLat, wgsLng) = currentWgs84()
        saveCurrentConfig(active = true, wgsLat = wgsLat, wgsLng = wgsLng)

        val intent = Intent(this, MockLocationService::class.java).apply {
            action = MockLocationService.ACTION_UPDATE
            putExtra(MockLocationService.EXTRA_LAT, wgsLat)
            putExtra(MockLocationService.EXTRA_LNG, wgsLng)
        }
        startService(intent)
    }

    private fun saveCurrentConfig(active: Boolean, wgsLat: Double, wgsLng: Double) {
        ConfigStore.saveState(
            context = this,
            active = active,
            wgsLat = wgsLat,
            wgsLng = wgsLng,
            hideMock = binding.switchHideMock.isChecked,
            blockWifiCell = binding.switchBlockWifiCell.isChecked,
            forceOverride = binding.switchForceOverride.isChecked
        )
    }

    private fun updateCoordDisplay() {
        val (wgsLat, wgsLng) = currentWgs84()
        binding.tvCoordDisplay.text = String.format(
            Locale.US,
            "选点: %.6f, %.6f | 写入 WGS-84: %.6f, %.6f",
            mapLat, mapLng, wgsLat, wgsLng
        )
    }

    private fun refreshStatusUi(forceRunning: Boolean = MockLocationService.isRunning) {
        val lspState = if (ConfigStore.isLspActive(this)) "LSPosed已激活" else "LSPosed未激活"
        binding.tvStatus.text = if (forceRunning) "定位生效中 · $lspState" else "未运行 · $lspState"
        binding.btnToggleMock.text = if (forceRunning) "停止虚拟定位" else "启动虚拟定位"
    }

    inner class MapJsBridge {
        @JavascriptInterface
        fun onMapMove(lat: Double, lng: Double, mode: String) {
            runOnUiThread {
                mapLat = lat
                mapLng = lng
                updateCoordDisplay()
                if (MockLocationService.isRunning) {
                    syncIfRunning()
                }
            }
        }
    }
}
