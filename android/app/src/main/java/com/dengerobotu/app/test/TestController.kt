package com.dengerobotu.app.test

import android.os.Build
import android.os.SystemClock
import com.dengerobotu.app.BuildConfig
import com.dengerobotu.app.Settings
import com.dengerobotu.app.net.RobotLink
import com.dengerobotu.app.report.ReportStore
import com.dengerobotu.app.vision.CamSample
import com.dengerobotu.app.vision.CameraMotion
import com.dengerobotu.app.vision.CameraSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * One test run (spec 5.2): "Start Test" fixes the start time, the camera reference and starts the
 * video; telemetry and camera samples are logged; the run ends on "End Test" or on the task's own
 * completion condition; then it is evaluated and sealed in the [ReportStore].
 */
class TestController(
    private val scope: CoroutineScope,
    private val link: RobotLink,
    private val motion: CameraMotion,
    private val camera: CameraSession,
    private val reports: ReportStore,
    private val settings: StateFlow<Settings>,
) {
    enum class Phase { IDLE, RUNNING, SAVING, DONE }

    data class Result(val id: String, val evaluation: Evaluation, val endReason: String, val hash: String, val videoNote: String?)

    data class Ui(
        val phase: Phase = Phase.IDLE,
        val task: TaskType? = null,
        val elapsedMs: Long = 0,
        val recording: Boolean = false,
        val result: Result? = null,
        val error: String? = null,
    )

    private val _ui = MutableStateFlow(Ui())
    val ui: StateFlow<Ui> = _ui.asStateFlow()
    val running: Boolean get() = _ui.value.phase == Phase.RUNNING || _ui.value.phase == Phase.SAVING

    private val tel = ArrayList<TelPoint>()                       // main thread
    private val cam = ArrayList<CamSample>()                      // analysis thread -> guarded
    private val events = JSONArray()
    private var startMs = 0L
    private var startWall = 0L
    private var id = ""
    private var task: TaskType? = null
    private var baselineCmdN: Long? = null
    private var settingsAtStart = Settings()
    private var loop: Job? = null
    private var video: CompletableDeferred<Pair<File?, String?>>? = null

    init {
        scope.launch {
            link.telemetry.collect { p ->
                if (_ui.value.phase == Phase.RUNNING) tel += TelPoint(p.rxMs - startMs, p.tel)
            }
        }
    }

    fun start(t: TaskType) {
        if (running) return
        tel.clear()
        synchronized(cam) { cam.clear() }
        while (events.length() > 0) events.remove(0)
        startMs = SystemClock.elapsedRealtime()
        startWall = System.currentTimeMillis()
        task = t
        settingsAtStart = settings.value
        id = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(startWall)) + "_" + t.name
        baselineCmdN = link.state.value.telemetry?.cmdN
        event("start ${t.code} ${t.name}")

        motion.resetReference()
        motion.sampleSink = { s -> synchronized(cam) { cam += s.copy(tMs = s.tMs - startMs) } }

        val v = CompletableDeferred<Pair<File?, String?>>()
        val recording = camera.startRecording(reports.videoFile(id)) { f, err -> v.complete(f to err) }
        video = if (recording) v else null
        event(if (recording) "video started" else "no video: timestamped record only")

        if (t == TaskType.PUSH_RECOVERY) { link.setRateOverride(10f); event("telemetry rate 10 Hz") }
        if (t == TaskType.DOCKING && settingsAtStart.dockOnStart) { link.send("DOCK"); event("app sent DOCK") }

        _ui.value = Ui(phase = Phase.RUNNING, task = t, recording = recording)
        loop = scope.launch {
            while (true) {
                delay(200)
                val elapsed = SystemClock.elapsedRealtime() - startMs
                _ui.update { it.copy(elapsedMs = elapsed) }
                Evaluator.autoEnd(log(elapsed))?.let { finish(it, auto = true); return@launch }
            }
        }
    }

    /** "End Test" button. */
    fun stop() = finish("Kullanıcı testi bitirdi", auto = false)

    fun dismiss() {
        if (_ui.value.phase == Phase.DONE) _ui.value = Ui()
    }

    private fun log(elapsed: Long): TestLog {
        val camCopy = synchronized(cam) { ArrayList(cam) }
        return TestLog(task!!, elapsed, ArrayList(tel), camCopy, baselineCmdN, settingsAtStart)
    }

    private fun event(e: String) {
        val t = if (startMs == 0L) 0 else SystemClock.elapsedRealtime() - startMs
        events.put(JSONObject().put("t_ms", t).put("e", e))
    }

    private fun finish(reason: String, auto: Boolean) {
        if (_ui.value.phase != Phase.RUNNING) return
        val t = task ?: return
        val endMs = SystemClock.elapsedRealtime()
        val duration = endMs - startMs
        loop?.cancel()
        motion.sampleSink = null
        event((if (auto) "auto end: " else "end: ") + reason)
        if (t == TaskType.PUSH_RECOVERY) link.setRateOverride(null)
        val log = log(duration)
        _ui.update { it.copy(phase = Phase.SAVING, elapsedMs = duration) }

        scope.launch {
            var videoFile: File? = null
            var videoNote: String? = null
            val v = video
            if (v != null) {
                camera.stopRecording()
                val r = withTimeoutOrNull(10_000) { v.await() }
                videoFile = r?.first
                videoNote = if (r == null) "video kapanmadı" else r.second
            } else videoNote = "video yok"
            try {
                val eval = Evaluator.evaluate(log)
                val body = withContext(Dispatchers.Default) { body(log, eval, reason, videoFile, videoNote) }
                val hash = withContext(Dispatchers.IO) {
                    reports.save(id, body, ReportStore.Summary(id, t.code, t.title, iso(startWall), eval.pass, duration / 1000.0))
                }
                _ui.update { it.copy(phase = Phase.DONE, recording = false, result = Result(id, eval, reason, hash, videoNote)) }
            } catch (e: Exception) {
                _ui.update { it.copy(phase = Phase.DONE, recording = false, error = "Kayıt yazılamadı: ${e.message}") }
            }
        }
    }

    private fun body(log: TestLog, eval: Evaluation, reason: String, videoFile: File?, videoNote: String?): JSONObject {
        val t = log.task
        val s = log.settings
        val o = JSONObject()
        o.put("format", "denge-robotu-test/1")
        o.put("id", id)
        o.put("task", JSONObject().put("type", t.name).put("code", t.code).put("title", t.title).put("module", t.module))
        o.put("started_at", iso(startWall))
        o.put("ended_at", iso(startWall + log.durationMs))
        o.put("duration_ms", log.durationMs)
        o.put("end_reason", reason)
        o.put("verdict", if (eval.pass) "PASS" else "FAIL")
        o.put("app", JSONObject().put("version", BuildConfig.VERSION_NAME).put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("android", Build.VERSION.RELEASE))
        o.put("settings", JSONObject()
            .put("robot", "${s.robotHost}:${s.robotPort}").put("telemetry_hz", s.telemetryHz.toDouble())
            .put("aruco_dict", s.dict.label).put("robot_marker", s.robotMarkerId).put("station_marker", s.stationMarkerId)
            .put("marker_mm", s.markerSizeMm.toDouble()).put("forward_axis", s.forwardAxis.name).put("scale", s.scale.toDouble()))
        val crit = JSONArray()
        eval.criteria.forEach {
            crit.put(JSONObject().put("key", it.key).put("title", it.title).put("measured", it.measured)
                .put("limit", it.limit).put("pass", it.pass).put("required", it.required))
        }
        o.put("criteria", crit)
        val m = JSONObject()
        eval.measurements.forEach { (k, v) ->
            m.put(k, when (v) {
                null -> JSONObject.NULL
                is Double -> if (v.isNaN() || v.isInfinite()) JSONObject.NULL else Math.round(v * 1000) / 1000.0
                else -> v
            })
        }
        o.put("measurements", m)
        o.put("video", videoFile?.let {
            JSONObject().put("file", it.name).put("bytes", it.length()).put("sha256", ReportStore.sha256Hex(it))
        } ?: JSONObject.NULL)
        if (videoNote != null) o.put("video_note", videoNote)
        val telA = JSONArray()
        log.tel.forEach { p -> telA.put(JSONObject().put("t_ms", p.tMs).put("data", JSONObject(p.tel.json))) }
        o.put("telemetry", telA)
        val camA = JSONArray()
        log.cam.forEach { c ->
            camA.put(JSONObject().put("t", c.tMs).put("v", if (c.visible) 1 else 0)
                .put("fwd", r3(c.fwd)).put("lat", r3(c.lat)).put("h", r3(c.h)).put("yaw", r3(c.yaw))
                .put("s", c.state.name).apply { c.stationDist?.let { put("st", r3(it)) } })
        }
        o.put("camera", camA)
        o.put("events", events)
        return o
    }

    private fun r3(v: Double) = if (v.isNaN()) 0.0 else Math.round(v * 1000) / 1000.0

    private fun iso(ms: Long): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).format(Date(ms))
}
