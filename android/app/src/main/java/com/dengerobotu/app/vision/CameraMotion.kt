package com.dengerobotu.app.vision

import com.dengerobotu.app.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** Robot motion as the camera sees it (spec 5.2: moving, turning, static balance, recovery + direction). */
enum class CamState(val label: String) {
    LOST("İşaret görünmüyor"),
    STATIC("Statik denge"),
    FORWARD("İleri gidiyor"),
    BACKWARD("Geri gidiyor"),
    TURN_LEFT("Sola dönüyor"),
    TURN_RIGHT("Sağa dönüyor"),
    RECOVERING("Toparlanıyor"),
}

/**
 * One logged camera sample. Positions are in the reference frame fixed at the test start: the lid
 * marker's plane, with fwd along the robot's forward direction at the start, lat to its left, h up.
 */
data class CamSample(
    val tMs: Long,              // elapsedRealtime
    val visible: Boolean,
    val fwd: Double, val lat: Double, val h: Double,
    val yaw: Double,            // deg since the start, + = left
    val state: CamState,
    val stationDist: Double?,   // m, robot marker to station marker, when both are seen
)

data class CamSnapshot(
    val visible: Boolean = false,
    val hasRef: Boolean = false,
    val state: CamState = CamState.LOST,
    val fwd: Double = 0.0, val lat: Double = 0.0, val h: Double = 0.0,
    val yaw: Double = 0.0,
    val speed: Double = 0.0,         // m/s, horizontal
    val yawRate: Double = 0.0,       // deg/s
    val path: Double = 0.0,          // m travelled since the reference
    val stationDist: Double? = null,
    val updatedMs: Long = 0,
)

/**
 * Turns marker poses into the robot's position, heading and motion state relative to a reference
 * pose (taken at [resetReference]). Runs on the camera analysis thread.
 */
class CameraMotion {
    private val _snapshot = MutableStateFlow(CamSnapshot())
    val snapshot: StateFlow<CamSnapshot> = _snapshot.asStateFlow()

    /** Gets a [CamSample] about 10 times a second while set (the test log). */
    @Volatile var sampleSink: ((CamSample) -> Unit)? = null

    private class Hist(val tMs: Long, val x: Double, val y: Double, val yaw: Double)

    private var r0: DoubleArray? = null
    private var t0: DoubleArray? = null
    @Volatile private var resetPending = true
    private var sx = 0.0; private var sy = 0.0; private var sz = 0.0
    private var yawUnwrapped = 0.0; private var lastYawRaw = 0.0; private var syaw = 0.0
    private var lastSeenMs = 0L
    private var pathX = 0.0; private var pathY = 0.0; private var path = 0.0
    private val hist = ArrayDeque<Hist>()
    private var state = CamState.LOST
    private var candidate = CamState.LOST
    private var candidateCount = 0
    private var lastSampleMs = 0L
    private var lastAccepted: DoubleArray? = null
    private var lastAcceptedMs = 0L

    /** The next robot-marker sighting becomes the origin (position 0, heading 0, path 0). */
    fun resetReference() { resetPending = true }

    fun onFrame(frame: Frame, s: Settings) {
        val now = frame.elapsedMs
        val robot = frame.markers.firstOrNull { it.id == s.robotMarkerId }
        val station = if (s.stationMarkerId >= 0) frame.markers.firstOrNull { it.id == s.stationMarkerId } else null
        val scale = s.scale.toDouble()
        var stationDist: Double? = null

        if (robot != null && (resetPending || r0 == null)) setReference(robot, now)
        val R0 = r0
        val T0 = t0
        if (robot != null && R0 != null && T0 != null && accept(robot, R0, now, scale)) {
            val p = toRef(robot.t, R0, T0, scale)
            val rel = mulT(R0, robot.r)                   // R0^T R: rotation since the reference
            val yawRaw = atan2(rel[3], rel[0]) * 180 / PI  // about the marker normal, + = left
            var dy = yawRaw - lastYawRaw
            while (dy > 180) dy -= 360
            while (dy < -180) dy += 360
            yawUnwrapped += dy
            lastYawRaw = yawRaw

            val gap = now - lastSeenMs > 500
            val a = if (gap) 1.0 else 0.35
            sx += a * (p[0] - sx); sy += a * (p[1] - sy); sz += a * (p[2] - sz)
            syaw += a * (yawUnwrapped - syaw)
            lastSeenMs = now
            val step = hypot(sx - pathX, sy - pathY)
            if (step > 0.01) { path += step; pathX = sx; pathY = sy }   // 1 cm deadband against jitter
            hist.addLast(Hist(now, sx, sy, syaw))
            while (hist.isNotEmpty() && now - hist.first().tMs > 2000) hist.removeFirst()

            if (station != null) {
                val ps = toRef(station.t, R0, T0, scale)
                stationDist = hypot(ps[0] - sx, ps[1] - sy)
            }
        }

        val visible = !resetPending && R0 != null && now - lastSeenMs <= 700
        val raw = if (!visible) CamState.LOST else classify(now, s)
        if (raw == candidate) candidateCount++ else { candidate = raw; candidateCount = 1 }
        if (raw == CamState.LOST || candidateCount >= 3) state = candidate

        val (speed, yawRate) = rates(now, 600)
        val f = s.forwardAxis
        val fwd = sx * f.x + sy * f.y                 // along the start forward axis
        val lat = -sx * f.y + sy * f.x                // z x f: to the robot's left
        _snapshot.value = CamSnapshot(
            visible = visible, hasRef = R0 != null, state = state,
            fwd = fwd, lat = lat, h = sz, yaw = syaw, speed = speed, yawRate = yawRate,
            path = path, stationDist = stationDist, updatedMs = now,
        )
        val sink = sampleSink
        if (sink != null && now - lastSampleMs >= 100) {
            lastSampleMs = now
            sink(CamSample(now, visible, fwd, lat, sz, syaw, state, stationDist))
        }
    }

    private fun setReference(m: Marker, now: Long) {
        r0 = m.r.copyOf()
        t0 = m.t.copyOf()
        resetPending = false
        sx = 0.0; sy = 0.0; sz = 0.0
        yawUnwrapped = 0.0; lastYawRaw = 0.0; syaw = 0.0
        pathX = 0.0; pathY = 0.0; path = 0.0
        hist.clear()
        lastSeenMs = now
        lastAccepted = null
        state = CamState.STATIC; candidate = CamState.STATIC; candidateCount = 0
    }

    /** Rejects flipped poses (normal far from the reference normal) and impossible jumps. */
    private fun accept(m: Marker, R0: DoubleArray, now: Long, scale: Double): Boolean {
        val dot = R0[2] * m.r[2] + R0[5] * m.r[5] + R0[8] * m.r[8]
        if (dot < cos(35 * PI / 180)) return false
        val last = lastAccepted
        if (last != null && now - lastAcceptedMs < 300) {
            val d = hypot(hypot(m.t[0] - last[0], m.t[1] - last[1]), m.t[2] - last[2]) * scale
            if (d > 0.5) return false
        }
        lastAccepted = m.t.copyOf()
        lastAcceptedMs = now
        return true
    }

    private fun classify(now: Long, s: Settings): CamState {
        val (v, yawRate) = rates(now, 600)
        if (abs(yawRate) > 25 && v < 0.10) return if (yawRate > 0) CamState.TURN_LEFT else CamState.TURN_RIGHT
        if (v > 0.04) {
            // back and forth on the spot = rebalancing
            val (pathW, netW) = pathAndNet(now, 1500)
            if (pathW > 0.05 && netW < 0.4 * pathW) return CamState.RECOVERING
            val old = histAt(now - 600) ?: return CamState.STATIC
            val dx = sx - old.x; val dy = sy - old.y
            val yr = syaw * PI / 180
            val f = s.forwardAxis
            val fx = f.x * cos(yr) - f.y * sin(yr)     // forward axis turned by the heading so far
            val fy = f.x * sin(yr) + f.y * cos(yr)
            return if (dx * fx + dy * fy >= 0) CamState.FORWARD else CamState.BACKWARD
        }
        return CamState.STATIC
    }

    private fun histAt(tMs: Long): Hist? = hist.firstOrNull { it.tMs >= tMs }

    private fun rates(now: Long, windowMs: Long): Pair<Double, Double> {
        val old = histAt(now - windowMs) ?: return 0.0 to 0.0
        val last = hist.lastOrNull() ?: return 0.0 to 0.0
        val dt = (last.tMs - old.tMs) / 1000.0
        if (dt < 0.2) return 0.0 to 0.0
        return hypot(last.x - old.x, last.y - old.y) / dt to (last.yaw - old.yaw) / dt
    }

    private fun pathAndNet(now: Long, windowMs: Long): Pair<Double, Double> {
        var p = 0.0
        var prev: Hist? = null
        var first: Hist? = null
        for (h in hist) {
            if (h.tMs < now - windowMs) continue
            if (first == null) first = h
            prev?.let { p += hypot(h.x - it.x, h.y - it.y) }
            prev = h
        }
        val net = if (first != null && prev != null) hypot(prev.x - first.x, prev.y - first.y) else 0.0
        return p to net
    }

    private companion object {
        /** R0^T (t - t0) * scale: a camera-frame point in the reference marker frame. */
        fun toRef(t: DoubleArray, r0: DoubleArray, t0: DoubleArray, scale: Double): DoubleArray {
            val d0 = (t[0] - t0[0]) * scale; val d1 = (t[1] - t0[1]) * scale; val d2 = (t[2] - t0[2]) * scale
            return doubleArrayOf(
                r0[0] * d0 + r0[3] * d1 + r0[6] * d2,
                r0[1] * d0 + r0[4] * d1 + r0[7] * d2,
                r0[2] * d0 + r0[5] * d1 + r0[8] * d2,
            )
        }

        /** A^T B for row-major 3x3 matrices. */
        fun mulT(a: DoubleArray, b: DoubleArray): DoubleArray {
            val out = DoubleArray(9)
            for (i in 0..2) for (j in 0..2) {
                out[i * 3 + j] = a[i] * b[j] + a[3 + i] * b[3 + j] + a[6 + i] * b[6 + j]
            }
            return out
        }
    }
}
