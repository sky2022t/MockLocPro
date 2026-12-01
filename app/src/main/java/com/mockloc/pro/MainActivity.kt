package com.mockloc.pro

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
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
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySystemBarInsets()
        setupWebView()
        setupControls()
        updateCoordDisplay()
        refreshStatusUi()
    }

    override fun onResume() {
        super.onResume()
        refreshStatusUi()
    }

    private fun applySystemBarInsets() {
        val baseBottomPad = binding.bottomPanel.paddingBottom
        val topCardBaseMargin = (binding.topStatusCard.layoutParams as ViewGroup.MarginLayoutParams).topMargin
        val tileBtnBaseMargin = (binding.btnTileSwitch.layoutParams as ViewGroup.MarginLayoutParams).topMargin

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())

            binding.bottomPanel.setPadding(
                binding.bottomPanel.paddingLeft,
                binding.bottomPanel.paddingTop,
                binding.bottomPanel.paddingRight,
                baseBottomPad + bars.bottom
            )

            (binding.topStatusCard.layoutParams as ViewGroup.MarginLayoutParams).apply {
                topMargin = topCardBaseMargin + bars.top
                binding.topStatusCard.layoutParams = this
            }

            (binding.btnTileSwitch.layoutParams as ViewGroup.MarginLayoutParams).apply {
                topMargin = tileBtnBaseMargin + bars.top
                binding.btnTileSwitch.layoutParams = this
            }

            insets
        }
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
        binding.switchSdkHook.setOnCheckedChangeListener(onOptionChanged)
        binding.switchGnssSim.setOnCheckedChangeListener(onOptionChanged)
        binding.switchForceOverride.setOnCheckedChangeListener(onOptionChanged)

        binding.btnToggleMock.setOnClickListener {
            if (MockLocationService.isRunning) {
                stopMockFlow()
            } else {
                startMockFlow()
            }
        }
    }

    private fun currentCoords(): Pair<Pair<Double, Double>, Pair<Double, Double>> {
        return if (binding.switchGcj02.isChecked) {
            val wgs = CoordTransform.gcj02ToWgs84(mapLat, mapLng)
            val gcj = mapLat to mapLng
            wgs to gcj
        } else {
            val wgs = mapLat to mapLng
            val gcj = CoordTransform.wgs84ToGcj02(mapLat, mapLng)
            wgs to gcj
        }
    }

    private fun startMockFlow() {
        binding.btnToggleMock.isEnabled = false
        thread {
            val ok = RootHelper.grantAllPermissions(packageName)
            runOnUiThread {
                binding.btnToggleMock.isEnabled = true
                if (!ok) {
                    Toast.makeText(this, "Root 授权失败，请在 KernelSU 中放行本应用", Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                val (wgs, gcj) = currentCoords()
                saveCurrentConfig(active = true, wgs = wgs, gcj = gcj)

                val intent = Intent(this, MockLocationService::class.java).apply {
                    action = MockLocationService.ACTION_START
                    putExtra(MockLocationService.EXTRA_LAT, wgs.first)
                    putExtra(MockLocationService.EXTRA_LNG, wgs.second)
                }
                ContextCompat.startForegroundService(this, intent)
                refreshStatusUi(forceRunning = true)
            }
        }
    }

    private fun stopMockFlow() {
        val (wgs, gcj) = currentCoords()
        saveCurrentConfig(active = false, wgs = wgs, gcj = gcj)

        val intent = Intent(this, MockLocationService::class.java).apply {
            action = MockLocationService.ACTION_STOP
        }
        startService(intent)
        thread { RootHelper.revokeMockLocation(packageName) }
        refreshStatusUi(forceRunning = false)
    }

    private fun syncIfRunning() {
        if (!MockLocationService.isRunning) return
        val (wgs, gcj) = currentCoords()
        saveCurrentConfig(active = true, wgs = wgs, gcj = gcj)
        val intent = Intent(this, MockLocationService::class.java).apply {
            action = MockLocationService.ACTION_UPDATE
            putExtra(MockLocationService.EXTRA_LAT, wgs.first)
            putExtra(MockLocationService.EXTRA_LNG, wgs.second)
        }
        startService(intent)
    }

    private fun saveCurrentConfig(
        active: Boolean,
        wgs: Pair<Double, Double>,
        gcj: Pair<Double, Double>
    ) {
        ConfigStore.saveState(
            context = this,
            active = active,
            wgsLat = wgs.first,
            wgsLng = wgs.second,
            gcjLat = gcj.first,
            gcjLng = gcj.second,
            hideMock = binding.switchHideMock.isChecked,
            blockWifiCell = binding.switchBlockWifiCell.isChecked,
            sdkHook = binding.switchSdkHook.isChecked,
            gnssSim = binding.switchGnssSim.isChecked,
            forceOverride = binding.switchForceOverride.isChecked
        )
    }

    private fun updateCoordDisplay() {
        val (wgs, gcj) = currentCoords()
        binding.tvCoordDisplay.text = String.format(
            Locale.US,
            "WGS-84: %.6f, %.6f  |  GCJ-02: %.6f, %.6f",
            wgs.first, wgs.second, gcj.first, gcj.second
        )
    }

    private fun refreshStatusUi(forceRunning: Boolean = MockLocationService.isRunning) {
        val lspState = if (ConfigStore.isLspActive(this)) "LSPosed已激活" else "LSPosed未激活"
        binding.tvStatus.text = if (forceRunning) "终极版生效中 · $lspState" else "未运行 · $lspState"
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
