package com.mockloc.pro

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences

object ConfigStore {
    const val PREF_NAME = "mock_config"
    const val KEY_ACTIVE = "is_active"
    const val KEY_LAT = "wgs_lat"
    const val KEY_LNG = "wgs_lng"
    const val KEY_GCJ_LAT = "gcj_lat"
    const val KEY_GCJ_LNG = "gcj_lng"
    const val KEY_HIDE_MOCK = "hide_mock"
    const val KEY_BLOCK_WIFI_CELL = "block_wifi_cell"
    const val KEY_SDK_HOOK = "sdk_hook"
    const val KEY_GNSS_SIM = "gnss_sim"
    const val KEY_FORCE_OVERRIDE = "force_override"

    @SuppressLint("WorldReadableFiles")
    @Suppress("DEPRECATION")
    fun prefs(context: Context): SharedPreferences {
        return try {
            context.getSharedPreferences(PREF_NAME, Context.MODE_WORLD_READABLE)
        } catch (_: SecurityException) {
            context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        }
    }

    fun isLspActive(context: Context): Boolean {
        return try {
            @Suppress("DEPRECATION")
            context.getSharedPreferences(PREF_NAME, Context.MODE_WORLD_READABLE)
            true
        } catch (_: SecurityException) {
            false
        }
    }

    fun saveState(
        context: Context,
        active: Boolean,
        wgsLat: Double,
        wgsLng: Double,
        gcjLat: Double,
        gcjLng: Double,
        hideMock: Boolean,
        blockWifiCell: Boolean,
        sdkHook: Boolean,
        gnssSim: Boolean,
        forceOverride: Boolean
    ) {
        prefs(context).edit()
            .putBoolean(KEY_ACTIVE, active)
            .putString(KEY_LAT, wgsLat.toString())
            .putString(KEY_LNG, wgsLng.toString())
            .putString(KEY_GCJ_LAT, gcjLat.toString())
            .putString(KEY_GCJ_LNG, gcjLng.toString())
            .putBoolean(KEY_HIDE_MOCK, hideMock)
            .putBoolean(KEY_BLOCK_WIFI_CELL, blockWifiCell)
            .putBoolean(KEY_SDK_HOOK, sdkHook)
            .putBoolean(KEY_GNSS_SIM, gnssSim)
            .putBoolean(KEY_FORCE_OVERRIDE, forceOverride)
            .commit()
    }
}
