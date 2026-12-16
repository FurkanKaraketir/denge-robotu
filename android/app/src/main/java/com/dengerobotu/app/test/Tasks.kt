package com.dengerobotu.app.test

import com.dengerobotu.app.Settings
import com.dengerobotu.app.net.Telemetry
import com.dengerobotu.app.vision.CamSample
import com.dengerobotu.app.vision.CamState
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/** The tests of spec section 8 that the app can measure. limitS = the app ends the test after this. */
enum class TaskType(val code: String, val title: String, val module: String, val limitS: Int, val hint: String) {
    STATIC_BALANCE("C1-1", "Statik denge 30 s", "A", 40,
        "Robot dengede ve yerinde dururken başlatın. 30 s sonra test kendiliğinden biter."),
    MOVE_FORWARD_1M("C1-2", "1 m ileri + 3 s dur", "A", 60,
        "Başlatın, robotu ~1 m ileri sürün. Robot durup 3 s beklediğinde test biter."),
    MOVE_BACKWARD_1M("C1-3", "1 m geri + 3 s dur", "A", 60,
        "Başlatın, robotu ~1 m geri sürün. Robot durup 3 s beklediğinde test biter."),
    PUSH_RECOVERY("C1-4", "±10° eğimden toparlanma", "A", 90,
        "Telemetri 10 Hz'e çıkar. Robotu önce ~+10°, sonra ~−10° eğip bırakın; her biri 10 s içinde toparlanmalı."),
    GLOVE_FORWARD("C2", "Eldiven: ileri 0,5 m", "B", 30,
        "Başlatın, eldivenle İLERİ komutu verin. Robot durunca test biter."),
    GLOVE_BACKWARD("C2", "Eldiven: geri 0,5 m", "B", 30,
        "Başlatın, eldivenle GERİ komutu verin. Robot durunca test biter."),
    GLOVE_LEFT("C2", "Eldiven: sola 90°", "B", 30,
        "Başlatın, eldivenle SOL komutu verin. Robot durunca test biter."),
    GLOVE_RIGHT("C2", "Eldiven: sağa 90°", "B", 30,
        "Başlatın, eldivenle SAĞ komutu verin. Robot durunca test biter."),
    DOCKING("C3", "Otomatik yanaşma ve şarj", "C", 180,
        "Robot istasyonun 30 cm / 90° yaklaşma bölgesindeyken başlatın; yanaşmayı robottaki autoDock ya da Ayarlar'daki seçenek başlatır (eldivende DOCK yok). Şarj 3 s sürünce test biter."),
    INTEGRATED("C5", "Entegre görev", "E", 600,
        "İlaç kutusuyla başlatın: eldivenle ~1 m sürün, 5 s bekleyin, istasyona yanaştırın. Şarj 3 s sürünce test biter."),
}

data class Criterion(
    val key: String,
    val title: String,
    val measured: String,
    val limit: String,
    val pass: Boolean,
    val required: Boolean = true,
)

data class Evaluation(
    val criteria: List<Criterion>,
    val measurements: Map<String, Any?>,
) {
    val pass: Boolean get() = criteria.isNotEmpty() && criteria.filter { it.required }.all { it.pass }
}

/** A telemetry packet with its receive time relative to the test start. */
data class TelPoint(val tMs: Long, val tel: Telemetry)

/** Everything a test recorded, times relative to the test start. */
class TestLog(
    val task: TaskType,
    val durationMs: Long,
    val tel: List<TelPoint>,
    val cam: List<CamSample>,           // tMs relative
    val baselineCmdN: Long?,            // cmd_n of the last packet before the start
    val settings: Settings,
)

object Evaluator {
    // states in which the robot is up on its wheels (firmware stateName)
    private val UPRIGHT = setOf(
        "balance", "dock_search", "dock_approach", "dock_backoff", "dock_tip", "dock_settle", "docked", "undock",
    )
    private val DOCKED = setOf("dock_settle", "docked")
    private val MOVING = setOf(CamState.FORWARD, CamState.BACKWARD, CamState.TURN_LEFT, CamState.TURN_RIGHT)

    const val MOVE_MIN = 0.8; const val MOVE_MAX = 1.2           // spec: 0.8-1.2 m
    const val STEP = 0.5; const val TURN = 90.0; const val TOL = 0.2  // spec C2: ~0.5 m, ~90 deg; +-20 %
    const val STATIC_S = 30.0; const val DURATION_TOL_S = 2.0     // spec: +-2 s
    const val STOP_S = 3.0                                        // C1-2/3: stop 3 s
    const val WAIT_S = 5.0                                        // C5: wait 5 s
    const val CHARGE_S = 5.0                                      // C3: charging within 5 s
    const val MAX_GAP_S = 2.0                                     // 5.2: link gap at most 2 s
    const val DOCK_LEAN_MIN = 5.0; const val DOCK_LEAN_MAX = 16.0 // firmware DOCK_LEAN_*_DEG
    const val STATION_DIST = 0.35                                 // m, lid marker to station marker when docked
    const val BOX_DROP = 0.08                                     // m, lid marker lower than this = load lost
    const val RECOVER_S = 10.0; const val PUSH_DEG = 8.0; const val CALM_DEG = 3.0

    fun f1(v: Double) = String.format(Locale.US, "%.1f", v)
    fun f2(v: Double) = String.format(Locale.US, "%.2f", v)

    // ---------------------------------------------------------------- statistics

    class Cam(cam: List<CamSample>, private val durationMs: Long) {
        val all = cam
        val vis = cam.filter { it.visible }
        val visibleFrac = if (cam.isEmpty()) 0.0 else vis.size.toDouble() / cam.size
        val first = vis.firstOrNull()
        val last = vis.lastOrNull()
        val dFwd = if (first != null && last != null) last.fwd - first.fwd else 0.0
        val dLat = if (first != null && last != null) last.lat - first.lat else 0.0
        val net = hypot(dFwd, dLat)
        val dYaw = if (first != null && last != null) last.yaw - first.yaw else 0.0
        val heightDrop = if (first != null && last != null) first.h - last.h else 0.0
        val maxDisp = if (first == null) 0.0 else vis.maxOf { hypot(it.fwd - first.fwd, it.lat - first.lat) }
        val path: Double
        val pathTimes = ArrayList<Pair<Long, Double>>()   // (t, cumulative path)

        init {
            var p = 0.0
            var ax = first?.fwd ?: 0.0
            var ay = first?.lat ?: 0.0
            for (s in vis) {
                val d = hypot(s.fwd - ax, s.lat - ay)
                if (d > 0.01) { p += d; ax = s.fwd; ay = s.lat }
                pathTimes += s.tMs to p
            }
            path = p
        }

        fun timePathReached(m: Double): Long? = pathTimes.firstOrNull { it.second >= m }?.first

        /** How long the robot has been seen standing still at the end of the log. */
        fun trailingStaticMs(): Long {
            if (all.isEmpty() || all.last().state != CamState.STATIC) return 0
            var since = all.last().tMs
            for (s in all.asReversed()) { if (s.state == CamState.STATIC) since = s.tMs else break }
            return max(0L, durationMs - since)
        }

        /** Longest run of STATIC samples starting at or after [fromMs]. */
        fun longestStaticMs(fromMs: Long): Long {
            var best = 0L
            var runStart = -1L
            var prevT = 0L
            for (s in all) {
                if (s.tMs < fromMs) continue
                if (s.state == CamState.STATIC) {
                    if (runStart < 0) runStart = s.tMs
                    prevT = s.tMs
                    best = max(best, prevT - runStart + 100)
                } else runStart = -1
            }
            return best
        }

        val motionStartMs: Long? = all.firstOrNull { it.visible && it.state in MOVING }?.tMs
        val finalStationDist: Double? = vis.lastOrNull { it.stationDist != null }?.stationDist
    }

    class Tel(tel: List<TelPoint>, durationMs: Long, baselineCmdN: Long?) {
        val count = tel.size
        val maxGapMs: Long
        val fellAt: Long? = tel.firstOrNull { it.tel.state == "fallen" }?.tMs
        val notUpright = tel.filter { it.tel.state !in UPRIGHT }.map { it.tel.state }.distinct()
        val commands = ArrayList<Triple<Long, String, String>>()   // (t, cmd, source) for each new command
        val dockedAt: Long? = tel.firstOrNull { it.tel.state in DOCKED }?.tMs
        val chargeAt: Long? = tel.firstOrNull { it.tel.charging }?.tMs
        val dockingStartedAt: Long? = tel.firstOrNull { it.tel.state.startsWith("dock") }?.tMs
        val last = tel.lastOrNull()?.tel
        val chargingRunMs: Long          // how long charging has been on at the end of the log

        init {
            var gap = if (tel.isEmpty()) durationMs else tel.first().tMs
            for (i in 1 until tel.size) gap = max(gap, tel[i].tMs - tel[i - 1].tMs)
            if (tel.isNotEmpty()) gap = max(gap, durationMs - tel.last().tMs)
            maxGapMs = gap
            var n = baselineCmdN ?: tel.firstOrNull()?.tel?.cmdN
            for (p in tel) {
                if (n != null && p.tel.cmdN != n) commands += Triple(p.tMs, p.tel.cmd, p.tel.cmdSrc)
                n = p.tel.cmdN
            }
            var runStart = -1L
            for (p in tel) { if (p.tel.charging) { if (runStart < 0) runStart = p.tMs } else runStart = -1 }
            chargingRunMs = if (runStart < 0) 0 else durationMs - runStart
        }
    }

    /** Push test: recovery time (ms) after a forward (+) and a backward (-) tilt beyond PUSH_DEG. */
    fun recoveries(tel: List<TelPoint>): Pair<Long?, Long?> {
        val best = arrayOf<Long?>(null, null)
        for ((idx, sign) in listOf(1.0, -1.0).withIndex()) {
            var beyondAt = -1L
            var calmFrom = -1L
            for (p in tel) {
                val a = p.tel.tilt
                if (a.isNaN()) continue
                if (a * sign >= PUSH_DEG) { beyondAt = p.tMs; calmFrom = -1; continue }
                if (beyondAt < 0) continue
                if (abs(a) <= CALM_DEG) {
                    if (calmFrom < 0) calmFrom = p.tMs
                    if (p.tMs - calmFrom >= 1000) {
                        val rec = calmFrom - beyondAt
                        if (best[idx] == null || rec < best[idx]!!) best[idx] = rec
                        beyondAt = -1; calmFrom = -1
                    }
                } else calmFrom = -1
            }
        }
        return best[0] to best[1]
    }

    // ---------------------------------------------------------------- automatic end

    /** Why the running test should end now, or null to keep going. */
    fun autoEnd(log: TestLog): String? {
        val t = Tel(log.tel, log.durationMs, log.baselineCmdN)
        val elapsed = log.durationMs
        if (t.fellAt != null) return "Robot düştü (telemetri)"
        if (elapsed >= log.task.limitS * 1000L) return "Süre doldu (${log.task.limitS} s)"
        val c by lazy { Cam(log.cam, log.durationMs) }
        return when (log.task) {
            TaskType.STATIC_BALANCE -> if (elapsed >= STATIC_S * 1000) "30 s tamamlandı" else null
            TaskType.MOVE_FORWARD_1M, TaskType.MOVE_BACKWARD_1M ->
                if (c.path >= 0.3 && c.trailingStaticMs() >= (STOP_S * 1000 + 500)) "Robot durdu ve 3 s bekledi" else null
            TaskType.GLOVE_FORWARD, TaskType.GLOVE_BACKWARD ->
                if (c.path >= 0.15 && c.trailingStaticMs() >= 2500) "Hareket bitti" else null
            TaskType.GLOVE_LEFT, TaskType.GLOVE_RIGHT ->
                if (abs(c.dYaw) >= 30 && c.trailingStaticMs() >= 2500) "Dönüş bitti" else null
            TaskType.PUSH_RECOVERY -> {
                val (a, b) = recoveries(log.tel)
                if (a != null && b != null) "İki yönde de toparlandı" else null
            }
            TaskType.DOCKING, TaskType.INTEGRATED -> if (t.chargingRunMs >= 3000) "Şarj başladı" else null
        }
    }

    // ---------------------------------------------------------------- evaluation

    fun evaluate(log: TestLog): Evaluation {
        val c = Cam(log.cam, log.durationMs)
        val t = Tel(log.tel, log.durationMs, log.baselineCmdN)
        val crit = ArrayList<Criterion>()
        val dur = log.durationMs / 1000.0

        fun balance() = crit.add(Criterion("balance", "Denge korundu (düşmedi)",
            if (t.count == 0) "telemetri yok" else if (t.notUpright.isEmpty()) "hep ayakta" else "durumlar: ${t.notUpright.joinToString()}",
            "düşme yok", t.count > 0 && t.notUpright.isEmpty()))
        fun link() = crit.add(Criterion("link", "Robot bağlantısı (en uzun kesinti)",
            "${f1(t.maxGapMs / 1000.0)} s", "≤ ${f1(MAX_GAP_S)} s", t.maxGapMs <= MAX_GAP_S * 1000))
        fun visible(min: Double = 0.7) = crit.add(Criterion("visible", "Robot kamerada görüldü",
            "%${(c.visibleFrac * 100).toInt()}", "≥ %${(min * 100).toInt()}", c.visibleFrac >= min))
        fun onlyGlove() {
            val other = t.commands.filter { it.third != "glove" }
            crit.add(Criterion("glove_only", "Komutlar yalnız eldivenden",
                if (other.isEmpty()) "${t.commands.size} eldiven komutu" else other.joinToString { "${it.second} (${it.third})" },
                "başka kaynak yok", other.isEmpty()))
        }
        fun charging() {
            val dt = if (t.chargeAt != null && t.dockedAt != null) (t.chargeAt - t.dockedAt) / 1000.0 else null
            crit.add(Criterion("docked", "İstasyona yanaştı (telemetri)",
                t.dockedAt?.let { "${f1(it / 1000.0)}. s" } ?: "yanaşmadı", "dock_settle / docked", t.dockedAt != null))
            crit.add(Criterion("charge", "Şarj yanaştıktan sonra başladı",
                when {
                    t.chargeAt == null -> "şarj yok"
                    dt == null -> "şarj var, yanaşma görülmedi"
                    else -> "${f1(max(0.0, dt))} s"
                }, "≤ ${f1(CHARGE_S)} s", t.chargeAt != null && dt != null && dt <= CHARGE_S))
            val tilt = t.last?.tilt ?: Double.NaN
            crit.add(Criterion("lean", "İstasyonda eğim (yaslanma)",
                if (tilt.isNaN()) "—" else "${f1(tilt)}°", "|eğim| ${f1(DOCK_LEAN_MIN)}–${f1(DOCK_LEAN_MAX)}°",
                !tilt.isNaN() && abs(tilt) in DOCK_LEAN_MIN..DOCK_LEAN_MAX))
            if (log.settings.stationMarkerId >= 0) {
                val d = c.finalStationDist
                crit.add(Criterion("station", "Kamerada istasyona uzaklık",
                    d?.let { "${f2(it)} m" } ?: "istasyon işareti görülmedi", "≤ ${f2(STATION_DIST)} m",
                    d != null && d <= STATION_DIST))
            }
        }
        fun load() = crit.add(Criterion("load", "Kapak/ilaç kutusu yerinde",
            if (c.last == null) "işaret görülmedi" else "işaret ${f1(c.heightDrop * 100)} cm alçaldı",
            "< ${f1(BOX_DROP * 100)} cm alçalma", c.last != null && c.heightDrop < BOX_DROP))

        when (log.task) {
            TaskType.STATIC_BALANCE -> {
                crit += Criterion("duration", "Süre", "${f1(dur)} s", "${f1(STATIC_S)} ± ${f1(DURATION_TOL_S)} s",
                    abs(dur - STATIC_S) <= DURATION_TOL_S)
                balance()
                crit += Criterion("in_place", "Yerinde kaldı (en büyük kayma)", "${f2(c.maxDisp)} m", "≤ 0.25 m",
                    c.vis.isNotEmpty() && c.maxDisp <= 0.25)
                visible()
                link()
            }
            TaskType.MOVE_FORWARD_1M, TaskType.MOVE_BACKWARD_1M -> {
                val wantFwd = log.task == TaskType.MOVE_FORWARD_1M
                val dirOk = c.net > 0.1 && (if (wantFwd) c.dFwd > 0 else c.dFwd < 0) && abs(c.dFwd) >= 0.7 * c.net
                crit += Criterion("direction", "Hareket yönü",
                    if (c.net <= 0.1) "hareket yok" else if (c.dFwd >= 0) "ileri" else "geri",
                    if (wantFwd) "ileri" else "geri", dirOk)
                crit += Criterion("distance", "Gidilen mesafe (net)", "${f2(c.net)} m", "${f1(MOVE_MIN)}–${f1(MOVE_MAX)} m",
                    c.net in MOVE_MIN..MOVE_MAX)
                val stop = c.trailingStaticMs() / 1000.0
                crit += Criterion("stop", "Sonunda durdu", "${f1(stop)} s", "≥ ${f1(STOP_S)} s", stop >= STOP_S)
                balance()
                visible()
                link()
            }
            TaskType.PUSH_RECOVERY -> {
                val (fw, bw) = recoveries(log.tel)
                crit += Criterion("rec_fwd", "+10° (öne) eğimden toparlanma",
                    fw?.let { "${f1(it / 1000.0)} s" } ?: "görülmedi", "≤ ${f1(RECOVER_S)} s", fw != null && fw <= RECOVER_S * 1000)
                crit += Criterion("rec_back", "−10° (arkaya) eğimden toparlanma",
                    bw?.let { "${f1(it / 1000.0)} s" } ?: "görülmedi", "≤ ${f1(RECOVER_S)} s", bw != null && bw <= RECOVER_S * 1000)
                balance()
                link()
            }
            TaskType.GLOVE_FORWARD, TaskType.GLOVE_BACKWARD, TaskType.GLOVE_LEFT, TaskType.GLOVE_RIGHT -> {
                val want = when (log.task) {
                    TaskType.GLOVE_FORWARD -> "FORWARD"; TaskType.GLOVE_BACKWARD -> "BACKWARD"
                    TaskType.GLOVE_LEFT -> "LEFT"; else -> "RIGHT"
                }
                val gloveCmd = t.commands.firstOrNull { it.second == want && it.third == "glove" }
                crit += Criterion("command", "Eldiven komutu robota ulaştı",
                    gloveCmd?.let { "$want, ${f1(it.first / 1000.0)}. s" }
                        ?: t.commands.joinToString { "${it.second} (${it.third})" }.ifEmpty { "komut yok" },
                    "$want (glove)", gloveCmd != null)
                onlyGlove()
                if (want == "FORWARD" || want == "BACKWARD") {
                    val dirOk = c.net > 0.1 && (if (want == "FORWARD") c.dFwd > 0 else c.dFwd < 0)
                    crit += Criterion("direction", "Hareket yönü",
                        if (c.net <= 0.1) "hareket yok" else if (c.dFwd >= 0) "ileri" else "geri",
                        if (want == "FORWARD") "ileri" else "geri", dirOk)
                    val lo = STEP * (1 - TOL); val hi = STEP * (1 + TOL)
                    crit += Criterion("distance", "Gidilen mesafe", "${f2(c.net)} m", "${f2(lo)}–${f2(hi)} m", c.net in lo..hi)
                } else {
                    val wantLeft = want == "LEFT"
                    val lo = TURN * (1 - TOL); val hi = TURN * (1 + TOL)
                    val dirOk = if (wantLeft) c.dYaw > 0 else c.dYaw < 0
                    crit += Criterion("direction", "Dönüş yönü",
                        if (abs(c.dYaw) < 10) "dönmedi" else if (c.dYaw > 0) "sola" else "sağa",
                        if (wantLeft) "sola" else "sağa", dirOk && abs(c.dYaw) >= 10)
                    crit += Criterion("angle", "Dönüş açısı", "${f1(abs(c.dYaw))}°", "${f1(lo)}–${f1(hi)}°",
                        abs(c.dYaw) in lo..hi)
                    crit += Criterion("on_spot", "Yerinde döndü", "${f2(c.net)} m kayma", "≤ 0.15 m", c.net <= 0.15)
                }
                val resp = if (gloveCmd != null && c.motionStartMs != null) (c.motionStartMs - gloveCmd.first) / 1000.0 else null
                crit += Criterion("response", "Tepki süresi (bilgi; telemetri 1 Hz)",
                    resp?.let { "${f1(it)} s" } ?: "—", "≤ 2 s", resp != null && resp <= 2.0, required = false)
                balance()
                visible()
                link()
            }
            TaskType.DOCKING -> {
                crit += Criterion("approach", "İstasyona kendisi yöneldi",
                    t.dockingStartedAt?.let { "yanaşma ${f1(it / 1000.0)}. s'de başladı" } ?: "yanaşma başlamadı",
                    "dock_search / dock_approach", t.dockingStartedAt != null)
                charging()
                balance()
                link()
            }
            TaskType.INTEGRATED -> {
                val glove = t.commands.count { it.third == "glove" }
                crit += Criterion("glove_cmds", "Eldivenle yönlendirildi", "$glove komut", "≥ 1", glove >= 1)
                onlyGlove()
                crit += Criterion("travel", "Gidilen yol (kamera)", "${f2(c.path)} m", "≥ ${f1(MOVE_MIN)} m", c.path >= MOVE_MIN)
                val movedAt = c.timePathReached(0.3)
                val wait = if (movedAt != null) c.longestStaticMs(movedAt) / 1000.0 else 0.0
                crit += Criterion("wait", "Hedefte bekledi", "${f1(wait)} s", "≥ ${f1(WAIT_S)} s", wait >= WAIT_S)
                charging()
                load()
                balance()
                link()
            }
        }

        val m = linkedMapOf<String, Any?>(
            "duration_s" to dur,
            "camera_samples" to c.all.size,
            "camera_visible_pct" to (c.visibleFrac * 100).toInt(),
            "camera_net_m" to c.net,
            "camera_forward_m" to c.dFwd,
            "camera_lateral_m" to c.dLat,
            "camera_path_m" to c.path,
            "camera_yaw_deg" to c.dYaw,
            "camera_height_drop_m" to c.heightDrop,
            "camera_station_dist_m" to c.finalStationDist,
            "telemetry_packets" to t.count,
            "telemetry_max_gap_s" to t.maxGapMs / 1000.0,
            "robot_odometer_m" to (log.tel.lastOrNull()?.let { l -> log.tel.firstOrNull()?.let { l.tel.dist - it.tel.dist } }),
            "robot_yaw_deg" to (log.tel.lastOrNull()?.let { l -> log.tel.firstOrNull()?.let { l.tel.yaw - it.tel.yaw } }),
            "final_tilt_deg" to t.last?.tilt,
            "final_battery_pct" to t.last?.batt,
            "final_vbat" to t.last?.vbat,
            "final_charging" to t.last?.charging,
            "commands" to t.commands.joinToString { "${f1(it.first / 1000.0)}s ${it.second}/${it.third}" },
        )
        return Evaluation(crit, m)
    }
}
