package com.dengerobotu.app

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.opencv.objdetect.Objdetect

/** ArUco dictionaries offered in the settings. */
enum class ArucoDict(val label: String, val cvId: Int) {
    D4X4_50("4x4_50", Objdetect.DICT_4X4_50),
    D5X5_50("5x5_50", Objdetect.DICT_5X5_50),
    D6X6_50("6x6_50", Objdetect.DICT_6X6_50),
    ORIGINAL("ARUCO_ORIGINAL", Objdetect.DICT_ARUCO_ORIGINAL),
}

/**
 * Which edge of the lid marker points to the robot's front. (x, y) is that direction in the marker's
 * own frame (OpenCV: +X to the marker's right, +Y to its top edge, +Z out of the marker, i.e. up).
 */
enum class ForwardAxis(val label: String, val x: Double, val y: Double) {
    PLUS_Y("Üst kenar (+Y)", 0.0, 1.0),
    PLUS_X("Sağ kenar (+X)", 1.0, 0.0),
    MINUS_Y("Alt kenar (−Y)", 0.0, -1.0),
    MINUS_X("Sol kenar (−X)", -1.0, 0.0),
}

data class Settings(
    val robotHost: String = "192.168.4.1",       // firmware: soft-AP address
    val robotPort: Int = 4210,                   // firmware: UDP_PORT
    val ssidPrefix: String = "DengeRobotu",      // firmware: WIFI_SSID_PREFIX
    val wifiPassword: String = BuildConfig.ROBOT_WIFI_PASSWORD,   // firmware: WIFI_PASS; set in local.properties
    val telemetryHz: Float = 1f,                 // spec 5.2: 1 Hz
    val dict: ArucoDict = ArucoDict.D4X4_50,
    val robotMarkerId: Int = 0,
    val stationMarkerId: Int = 1,                // -1 = no marker on the charging station
    val markerSizeMm: Float = 60f,               // black square edge: 60 mm, fills the lid (11) recess; white lid = margin
    val forwardAxis: ForwardAxis = ForwardAxis.PLUS_Y,
    val scale: Float = 1f,                       // camera distance correction, from the A/B calibration
    val dockOnStart: Boolean = false,            // send "DOCK" when a docking test starts
)

class SettingsRepo(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(load())
    val state: StateFlow<Settings> = _state.asStateFlow()

    fun update(change: (Settings) -> Settings) {
        val s = change(_state.value)
        _state.value = s
        prefs.edit()
            .putString("robotHost", s.robotHost)
            .putInt("robotPort", s.robotPort)
            .putString("ssidPrefix", s.ssidPrefix)
            .putString("wifiPassword", s.wifiPassword)
            .putFloat("telemetryHz", s.telemetryHz)
            .putString("dict", s.dict.name)
            .putInt("robotMarkerId", s.robotMarkerId)
            .putInt("stationMarkerId", s.stationMarkerId)
            .putFloat("markerSizeMm", s.markerSizeMm)
            .putString("forwardAxis", s.forwardAxis.name)
            .putFloat("scale", s.scale)
            .putBoolean("dockOnStart", s.dockOnStart)
            .apply()
    }

    private fun load(): Settings {
        val d = Settings()
        return Settings(
            robotHost = prefs.getString("robotHost", d.robotHost) ?: d.robotHost,
            robotPort = prefs.getInt("robotPort", d.robotPort),
            ssidPrefix = prefs.getString("ssidPrefix", d.ssidPrefix) ?: d.ssidPrefix,
            wifiPassword = prefs.getString("wifiPassword", d.wifiPassword) ?: d.wifiPassword,
            telemetryHz = prefs.getFloat("telemetryHz", d.telemetryHz),
            dict = runCatching { ArucoDict.valueOf(prefs.getString("dict", null)!!) }.getOrDefault(d.dict),
            robotMarkerId = prefs.getInt("robotMarkerId", d.robotMarkerId),
            stationMarkerId = prefs.getInt("stationMarkerId", d.stationMarkerId),
            markerSizeMm = prefs.getFloat("markerSizeMm", d.markerSizeMm),
            forwardAxis = runCatching { ForwardAxis.valueOf(prefs.getString("forwardAxis", null)!!) }
                .getOrDefault(d.forwardAxis),
            scale = prefs.getFloat("scale", d.scale),
            dockOnStart = prefs.getBoolean("dockOnStart", d.dockOnStart),
        )
    }
}
