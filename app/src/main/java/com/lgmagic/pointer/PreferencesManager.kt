package com.lgmagic.pointer

import android.content.Context

class PreferencesManager(context: Context) {
    private val prefs = context.getSharedPreferences("lg_magic_pointer_prefs", Context.MODE_PRIVATE)

    fun load(): PointerSettings = PointerSettings(
        sensitivityX = prefs.getInt(KEY_SENS_X, 1500),
        sensitivityY = prefs.getInt(KEY_SENS_Y, 1500),
        shakeThreshold = prefs.getInt(KEY_SHAKE, 220),
        deadzoneTenths = prefs.getInt(KEY_DEADZONE, 4),
        autoHideSec = prefs.getInt(KEY_AUTO_HIDE, 6),
        alwaysPointer = prefs.getBoolean(KEY_ALWAYS_POINTER, false),
        invertX = prefs.getBoolean(KEY_INVERT_X, false),
        invertY = prefs.getBoolean(KEY_INVERT_Y, false),
        invertWheel = prefs.getBoolean(KEY_INVERT_WHEEL, false),
        swapAxes = prefs.getBoolean(KEY_SWAP_AXES, false),
        autoStartOnBoot = prefs.getBoolean(KEY_AUTO_START, true),
        forcedHidraw = prefs.getString(KEY_FORCED_HIDRAW, "auto") ?: "auto",
        webOsEnabled = prefs.getBoolean(KEY_WEBOS_ENABLED, false),
        webOsTvIp = prefs.getString(KEY_WEBOS_TV_IP, "") ?: "",
        webOsTvName = prefs.getString(KEY_WEBOS_TV_NAME, "") ?: "",
        webOsClientKey = prefs.getString(KEY_WEBOS_CLIENT_KEY, "") ?: "",
        webOsUseTls = prefs.getBoolean(KEY_WEBOS_USE_TLS, true),
        webOsReturnInputId = prefs.getString(KEY_WEBOS_RETURN_INPUT, "auto") ?: "auto",
        webOsLastAutoInputId = prefs.getString(KEY_WEBOS_LAST_AUTO_INPUT, "") ?: "",
        webOsTvMac = prefs.getString(KEY_WEBOS_TV_MAC, "") ?: "",
        webOsVolumeAlways = prefs.getBoolean(KEY_WEBOS_VOLUME_ALWAYS, false)
    )

    fun save(s: PointerSettings) {
        prefs.edit()
            .putInt(KEY_SENS_X, s.sensitivityX)
            .putInt(KEY_SENS_Y, s.sensitivityY)
            .putInt(KEY_SHAKE, s.shakeThreshold)
            .putInt(KEY_DEADZONE, s.deadzoneTenths)
            .putInt(KEY_AUTO_HIDE, s.autoHideSec)
            .putBoolean(KEY_ALWAYS_POINTER, s.alwaysPointer)
            .putBoolean(KEY_INVERT_X, s.invertX)
            .putBoolean(KEY_INVERT_Y, s.invertY)
            .putBoolean(KEY_INVERT_WHEEL, s.invertWheel)
            .putBoolean(KEY_SWAP_AXES, s.swapAxes)
            .putBoolean(KEY_AUTO_START, s.autoStartOnBoot)
            .putString(KEY_FORCED_HIDRAW, s.forcedHidraw)
            .putBoolean(KEY_WEBOS_ENABLED, s.webOsEnabled)
            .putString(KEY_WEBOS_TV_IP, s.webOsTvIp)
            .putString(KEY_WEBOS_TV_NAME, s.webOsTvName)
            .putString(KEY_WEBOS_CLIENT_KEY, s.webOsClientKey)
            .putBoolean(KEY_WEBOS_USE_TLS, s.webOsUseTls)
            .putString(KEY_WEBOS_RETURN_INPUT, s.webOsReturnInputId)
            .putString(KEY_WEBOS_LAST_AUTO_INPUT, s.webOsLastAutoInputId)
            .putString(KEY_WEBOS_TV_MAC, s.webOsTvMac)
            .putBoolean(KEY_WEBOS_VOLUME_ALWAYS, s.webOsVolumeAlways)
            .apply()
    }

    companion object {
        private const val KEY_SENS_X = "sens_x"
        private const val KEY_SENS_Y = "sens_y"
        private const val KEY_SHAKE = "shake"
        private const val KEY_DEADZONE = "deadzone_tenths"
        private const val KEY_AUTO_HIDE = "auto_hide_sec"
        private const val KEY_ALWAYS_POINTER = "always_pointer"
        private const val KEY_INVERT_X = "invert_x"
        private const val KEY_INVERT_Y = "invert_y"
        private const val KEY_INVERT_WHEEL = "invert_wheel"
        private const val KEY_SWAP_AXES = "swap_axes"
        private const val KEY_AUTO_START = "auto_start_boot"
        private const val KEY_FORCED_HIDRAW = "forced_hidraw"
        private const val KEY_WEBOS_ENABLED = "webos_enabled"
        private const val KEY_WEBOS_TV_IP = "webos_tv_ip"
        private const val KEY_WEBOS_TV_NAME = "webos_tv_name"
        private const val KEY_WEBOS_CLIENT_KEY = "webos_client_key"
        private const val KEY_WEBOS_USE_TLS = "webos_use_tls"
        private const val KEY_WEBOS_RETURN_INPUT = "webos_return_input"
        private const val KEY_WEBOS_LAST_AUTO_INPUT = "webos_last_auto_input"
        private const val KEY_WEBOS_TV_MAC = "webos_tv_mac"
        private const val KEY_WEBOS_VOLUME_ALWAYS = "webos_volume_always"
    }
}
