package com.dengerobotu.app.net

import org.json.JSONException
import org.json.JSONObject

/** One telemetry packet from firmware/robot_esp32/comms.cpp telemetryJson(). */
data class Telemetry(
    val t: Long,            // robot ms since boot
    val seq: Long,
    val state: String,      // idle, balance, dock_search, ..., docked, fallen, fault, ...
    val motion: String,     // static, recovering, forward, backward, left, right, docking, ...
    val tilt: Double,       // deg, + = leaning forward
    val tiltRef: Double,
    val tiltRate: Double,
    val yaw: Double,        // deg, + = left
    val speed: Double,      // m/s
    val x: Double,          // m
    val dist: Double,       // m since "reset"
    val vbat: Double,
    val batt: Int,          // %, -1 = not measured
    val charging: Boolean,
    val docked: Boolean,
    val vdock: Double,
    val irL: Int,
    val irR: Int,
    val dock: String,       // none, running, docked, no_beacon, timeout, missed, no_charge
    val cmd: String,
    val cmdSrc: String,     // glove, app, web, serial
    val cmdN: Long,
    val gloveAgeMs: Long,   // -1 = never
    val cal: String,
    val json: String,       // the packet as received (NaN made JSON-safe), for the report
    val boot: String = "",  // why the robot last restarted: power_on, brownout, panic, task_wdt, ...
) {
    companion object {
        // the firmware prints NaN / inf with %f, which is not JSON
        private val NON_FINITE = Regex("""(?<=[:\[,])\s*-?(nan|inf)""", RegexOption.IGNORE_CASE)

        fun parse(text: String): Telemetry? {
            val s = text.trim()
            if (!s.startsWith("{")) return null
            return try {
                val clean = NON_FINITE.replace(s, "null")
                val o = JSONObject(clean)
                if (!o.has("state")) return null
                val ir = o.optJSONArray("ir")
                Telemetry(
                    t = o.optLong("t"),
                    seq = o.optLong("seq"),
                    state = o.optString("state"),
                    motion = o.optString("motion"),
                    tilt = o.optDouble("tilt"),
                    tiltRef = o.optDouble("tilt_ref"),
                    tiltRate = o.optDouble("tilt_rate"),
                    yaw = o.optDouble("yaw"),
                    speed = o.optDouble("speed"),
                    x = o.optDouble("x"),
                    dist = o.optDouble("dist"),
                    vbat = o.optDouble("vbat"),
                    batt = o.optInt("batt", -1),
                    charging = o.optBoolean("charging"),
                    docked = o.optBoolean("docked"),
                    vdock = o.optDouble("vdock"),
                    irL = ir?.optInt(0) ?: 0,
                    irR = ir?.optInt(1) ?: 0,
                    dock = o.optString("dock"),
                    cmd = o.optString("cmd"),
                    cmdSrc = o.optString("cmd_src"),
                    cmdN = o.optLong("cmd_n"),
                    gloveAgeMs = o.optLong("glove_age", -1),
                    cal = o.optString("cal"),
                    json = clean,
                    boot = o.optString("boot"),
                )
            } catch (e: JSONException) {
                null
            }
        }
    }
}

/** A packet with the phone's receive time (SystemClock.elapsedRealtime). */
data class TimedTelemetry(val rxMs: Long, val tel: Telemetry)

/** Turkish labels for the firmware's state names. */
object Labels {
    fun state(s: String?): String = when (s) {
        null, "" -> "—"
        "init" -> "Başlatılıyor"
        "idle" -> "Beklemede (motorlar kapalı)"
        "balance" -> "Dengede"
        "dock_search" -> "İstasyon aranıyor"
        "dock_approach" -> "İstasyona yaklaşıyor"
        "dock_backoff" -> "Geri çekiliyor"
        "dock_tip" -> "Pinlere yaslanıyor"
        "dock_settle" -> "Yerleşiyor"
        "docked" -> "İstasyonda"
        "undock" -> "İstasyondan ayrılıyor"
        "fallen" -> "DÜŞTÜ"
        "fault" -> "IMU hatası"
        "test" -> "Motor testi"
        "cal" -> "Kalibrasyon"
        "dirtest" -> "Yön testi"
        else -> s
    }

    fun motion(m: String?): String = when (m) {
        null, "" -> "—"
        "idle" -> "Motorlar kapalı"
        "fallen" -> "Düştü"
        "static" -> "Statik denge"
        "recovering" -> "Toparlanıyor"
        "forward" -> "İleri"
        "backward" -> "Geri"
        "left" -> "Sola dönüyor"
        "right" -> "Sağa dönüyor"
        "docking" -> "Yanaşıyor"
        "docked" -> "İstasyonda"
        "undocking" -> "Ayrılıyor"
        else -> m
    }

    fun dock(d: String?): String = when (d) {
        null, "", "none" -> "—"
        "running" -> "Sürüyor"
        "docked" -> "Yanaştı"
        "no_beacon" -> "İşaret bulunamadı"
        "timeout" -> "Zaman aşımı"
        "missed" -> "Iskaladı"
        "no_charge" -> "Şarj gerilimi yok"
        else -> d
    }

    fun source(s: String?): String = when (s) {
        "glove" -> "Eldiven"
        "app" -> "Uygulama"
        "web" -> "Web sayfası"
        "serial" -> "Seri port"
        null, "" -> "—"
        else -> s
    }

    fun cal(c: String?): String = when (c) {
        null, "", "none" -> "—"
        "running" -> "Sürüyor"
        "ok" -> "Tamam"
        "trim_only" -> "Yalnız trim (jiroskop eski)"
        "moved" -> "Başarısız: kıpırdadı"
        "timeout" -> "Başarısız: zaman aşımı"
        else -> c
    }
}
