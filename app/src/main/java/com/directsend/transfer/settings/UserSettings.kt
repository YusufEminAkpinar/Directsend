package com.directsend.transfer.settings

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import com.directsend.transfer.BuildConfig

class UserSettings(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("simple_netcat_prefs", Context.MODE_PRIVATE)

    companion object {
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_DEFAULT_PORT = "default_port"
        private const val KEY_AUTO_EXTRACT_TAR = "auto_extract_tar"
        private const val KEY_IS_ADVANCED_MODE = "is_advanced_mode"
        private const val KEY_IS_PREMIUM = "is_premium"
    }

    var deviceName: String
        get() {
            val defaultName = if (Build.MODEL.isNullOrBlank()) "Android Device" else Build.MODEL
            return prefs.getString(KEY_DEVICE_NAME, defaultName) ?: defaultName
        }
        set(value) {
            prefs.edit().putString(KEY_DEVICE_NAME, value.trim()).apply()
        }

    val vpsRelayIp: String
        get() = BuildConfig.VPS_RELAY_IP

    val vpsRelayPort: String
        get() = BuildConfig.VPS_RELAY_PORT

    var defaultPort: String
        get() = prefs.getString(KEY_DEFAULT_PORT, "8080") ?: "8080"
        set(value) {
            prefs.edit().putString(KEY_DEFAULT_PORT, value.filter { it.isDigit() }).apply()
        }

    var autoExtractTar: Boolean
        get() = prefs.getBoolean(KEY_AUTO_EXTRACT_TAR, true)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO_EXTRACT_TAR, value).apply()
        }

    var isAdvancedMode: Boolean
        get() = prefs.getBoolean(KEY_IS_ADVANCED_MODE, false)
        set(value) {
            prefs.edit().putBoolean(KEY_IS_ADVANCED_MODE, value).apply()
        }

    var isPremium: Boolean
        get() = prefs.getBoolean(KEY_IS_PREMIUM, false)
        set(value) {
            prefs.edit().putBoolean(KEY_IS_PREMIUM, value).apply()
        }
}
