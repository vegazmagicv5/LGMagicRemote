package com.lgmagic.pointer

import org.json.JSONObject

data class DaemonStatus(
    val daemonRunning: Boolean = false,
    val rootAvailable: Boolean = false,
    val connected: Boolean = false,
    val uinputOk: Boolean = false,
    val deviceName: String = "",
    val hidrawPath: String = "",
    val vendorId: String = "0x0000",
    val productId: String = "0x0000",
    val battery: Int = 0,
    val pointerMode: Boolean = false,
    val scdLoaded: Boolean = false,
    val packets: Long = 0L,
    val gyroX: Int = 0,
    val gyroY: Int = 0,
    val gyroZ: Int = 0,
    val accelX: Int = 0,
    val accelY: Int = 0,
    val accelZ: Int = 0,
    val omegaDps: Float = 0f,
    val lastButton: String = "0x0000",
    val lastButtonName: String = "NONE",
    val relayMode: Boolean = false,
    val webosEnabled: Boolean = false,
    val webosVolumeAlways: Boolean = false,
    val forcedHidraw: String = "auto",
    val error: String = ""
) {
    companion object {
        fun fromJson(json: JSONObject, rootAvailable: Boolean): DaemonStatus {
            val gyro = json.optJSONArray("gyro")
            val accel = json.optJSONArray("accel")
            return DaemonStatus(
                daemonRunning = true,
                rootAvailable = rootAvailable,
                connected = json.optBoolean("connected", false),
                uinputOk = json.optBoolean("uinputOk", false),
                deviceName = json.optString("deviceName", ""),
                hidrawPath = json.optString("hidraw", ""),
                vendorId = json.optString("vendorId", "0x0000"),
                productId = json.optString("productId", "0x0000"),
                battery = json.optInt("battery", 0),
                pointerMode = json.optBoolean("pointerMode", false),
                scdLoaded = json.optBoolean("scdLoaded", false),
                packets = json.optLong("packets", 0L),
                gyroX = gyro?.optInt(0, 0) ?: 0,
                gyroY = gyro?.optInt(1, 0) ?: 0,
                gyroZ = gyro?.optInt(2, 0) ?: 0,
                accelX = accel?.optInt(0, 0) ?: 0,
                accelY = accel?.optInt(1, 0) ?: 0,
                accelZ = accel?.optInt(2, 0) ?: 0,
                omegaDps = json.optDouble("omegaDps", 0.0).toFloat(),
                lastButton = json.optString("lastButton", "0x0000"),
                lastButtonName = json.optString("lastButtonName", "NONE"),
                relayMode = json.optBoolean("relayMode", false),
                webosEnabled = json.optBoolean("webosEnabled", false),
                webosVolumeAlways = json.optBoolean("webosVolumeAlways", false),
                forcedHidraw = json.optString("forcedHidraw", "auto"),
                error = json.optString("error", "")
            )
        }
    }
}

data class HidrawDeviceItem(
    val path: String,
    val name: String,
    val vid: String,
    val pid: String,
    val hasLgReports: Boolean,
    val score: Int
)

data class PointerSettings(
    val sensitivityX: Int = 1400,
    val sensitivityY: Int = 1400,
    val shakeThreshold: Int = 260,
    val deadzoneTenths: Int = 7, // 0.7 deg/s
    val autoHideSec: Int = 6,
    val alwaysPointer: Boolean = false,
    val invertX: Boolean = false,
    val invertY: Boolean = false,
    val invertWheel: Boolean = false,
    val swapAxes: Boolean = false,
    val autoStartOnBoot: Boolean = true,
    val forcedHidraw: String = "auto",
    val webOsEnabled: Boolean = false,
    val webOsTvIp: String = "",
    val webOsTvName: String = "",
    val webOsClientKey: String = "",
    val webOsUseTls: Boolean = true,
    val webOsReturnInputId: String = "auto",
    val webOsLastAutoInputId: String = "",
    val webOsTvMac: String = "",
    val webOsVolumeAlways: Boolean = false
)

enum class WebOsConnectionState {
    UNCONFIGURED,
    DISCONNECTED,
    CONNECTING,
    AWAITING_PROMPT,
    AWAITING_PIN,
    CONNECTED,
    ERROR
}

enum class WebOsPairingMode {
    PIN,
    PROMPT
}

data class WebOsStatus(
    val state: WebOsConnectionState = WebOsConnectionState.UNCONFIGURED,
    val tvIp: String = "",
    val tvName: String = "",
    val relayMode: Boolean = false,
    val returnInputId: String = "auto",
    val tvMac: String = "",
    val pointerReady: Boolean = false,
    val lastError: String = ""
)

data class DiscoveredWebOsTv(
    val ip: String,
    val name: String,
    val model: String = ""
)

data class WebOsExternalInput(
    val id: String,
    val label: String,
    val appId: String,
    val connected: Boolean
)
