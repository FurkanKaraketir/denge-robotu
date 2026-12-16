package com.dengerobotu.app

import com.dengerobotu.app.net.Telemetry
import com.dengerobotu.app.test.Evaluator
import com.dengerobotu.app.test.TaskType
import com.dengerobotu.app.test.TelPoint
import com.dengerobotu.app.test.TestLog
import com.dengerobotu.app.vision.CamSample
import com.dengerobotu.app.vision.CamState
import com.dengerobotu.app.vision.CameraMotion
import com.dengerobotu.app.vision.Frame
import com.dengerobotu.app.vision.Marker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/**
 * Synthetic camera: a phone looking down at the floor at 45 deg, the lid marker 1.5 m away.
 * Checks the sign conventions (forward, left, heading) and the pass/fail rules end to end.
 */
class MotionAndEvaluatorTest {
    // marker -> camera rotation at the start: Rx(135 deg); marker +Y runs away from the phone
    private val r0 = rx(135.0)
    private val t0 = doubleArrayOf(0.0, 0.3, 1.5)

    private fun rx(deg: Double): DoubleArray {
        val a = Math.toRadians(deg); val c = cos(a); val s = sin(a)
        return doubleArrayOf(1.0, 0.0, 0.0, 0.0, c, -s, 0.0, s, c)
    }

    private fun rz(deg: Double): DoubleArray {
        val a = Math.toRadians(deg); val c = cos(a); val s = sin(a)
        return doubleArrayOf(c, -s, 0.0, s, c, 0.0, 0.0, 0.0, 1.0)
    }

    private fun mul(a: DoubleArray, b: DoubleArray) = DoubleArray(9) { k ->
        val i = k / 3; val j = k % 3
        a[i * 3] * b[j] + a[i * 3 + 1] * b[3 + j] + a[i * 3 + 2] * b[6 + j]
    }

    /** Frame with the robot at (x, y) in the start marker frame (m), turned by yaw deg (+ = left). */
    private fun frame(tMs: Long, x: Double, y: Double, yaw: Double, visible: Boolean = true): Frame {
        val t = DoubleArray(3) { i -> t0[i] + r0[i * 3] * x + r0[i * 3 + 1] * y }
        val m = Marker(0, FloatArray(8), t, mul(r0, rz(yaw)))
        return Frame(tMs, 1280, 720, 90, if (visible) listOf(m) else emptyList(), 30f, true)
    }

    private class Run(val motion: CameraMotion, val samples: MutableList<CamSample>, val states: MutableList<CamState>)

    /** Feeds 30 fps frames from [path] (t in s -> x, y, yaw) from t = 0 to [endS]. */
    private fun run(endS: Double, s: Settings = Settings(), path: (Double) -> Triple<Double, Double, Double>): Run {
        val motion = CameraMotion()
        val samples = ArrayList<CamSample>()
        val states = ArrayList<CamState>()
        motion.resetReference()
        motion.sampleSink = { samples += it }
        var tMs = 1000L
        while (tMs - 1000 <= endS * 1000) {
            val (x, y, yaw) = path((tMs - 1000) / 1000.0)
            motion.onFrame(frame(tMs, x, y, yaw), s)
            states += motion.snapshot.value.state
            tMs += 33
        }
        return Run(motion, samples.map { it.copy(tMs = it.tMs - 1000) }.toMutableList(), states)
    }

    private fun drive(dist: Double) = { t: Double ->
        val d = if (t < 4) dist * t / 4 else dist
        Triple(0.0, d, 0.0)
    }

    @Test fun forwardIsPositiveAndEndsStatic() {
        val r = run(8.0, path = drive(1.0))
        val s = r.motion.snapshot.value
        assertEquals(1.0, s.fwd, 0.02)
        assertEquals(0.0, s.lat, 0.02)
        assertEquals(0.0, s.yaw, 0.5)
        assertEquals(1.0, s.path, 0.05)
        assertTrue(CamState.FORWARD in r.states)
        assertFalse(CamState.BACKWARD in r.states)
        assertEquals(CamState.STATIC, s.state)
    }

    @Test fun backwardIsNegative() {
        val r = run(8.0, path = drive(-1.0))
        assertEquals(-1.0, r.motion.snapshot.value.fwd, 0.02)
        assertTrue(CamState.BACKWARD in r.states)
        assertFalse(CamState.FORWARD in r.states)
    }

    @Test fun turningLeftIsPositiveYaw() {
        val r = run(4.0) { t -> Triple(0.0, 0.0, if (t < 1.5) 60.0 * t else 90.0) }
        assertEquals(90.0, r.motion.snapshot.value.yaw, 1.0)
        assertTrue(CamState.TURN_LEFT in r.states)
        assertFalse(CamState.TURN_RIGHT in r.states)
    }

    @Test fun sidewaysMarkerAxis() {
        // marker mounted with its right edge (+X) to the robot's front
        val s = Settings(forwardAxis = ForwardAxis.PLUS_X)
        val r = run(6.0, s) { t -> Triple(if (t < 4) 0.5 * t / 4 else 0.5, 0.0, 0.0) }
        assertEquals(0.5, r.motion.snapshot.value.fwd, 0.02)
        assertTrue(CamState.FORWARD in r.states)
    }

    @Test fun forwardDriveAfterTurnStillForward() {
        // turn left 90 deg, then drive forward along the new heading (= marker start -X)
        val r = run(10.0) { t ->
            when {
                t < 1.5 -> Triple(0.0, 0.0, 60.0 * t)
                t < 3.0 -> Triple(0.0, 0.0, 90.0)
                t < 7.0 -> Triple(-0.5 * (t - 3) / 4, 0.0, 90.0)
                else -> Triple(-0.5, 0.0, 90.0)
            }
        }
        val after = r.states.drop((3.5 * 30).toInt()).take(90)
        assertTrue(CamState.FORWARD in after)
        assertFalse(CamState.BACKWARD in after)
        assertEquals(0.5, r.motion.snapshot.value.lat, 0.02)   // ended up 0.5 m to the start's left
    }

    // ---------------------------------------------------------------- evaluator

    private fun tel(
        state: String = "balance", charging: Boolean = false, cmdN: Long = 0, cmd: String = "none",
        src: String = "serial", tilt: Double = 0.5,
    ) = Telemetry(0, 0, state, "static", tilt, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 11.5, 70, charging, false, 0.0,
        0, 0, "none", cmd, src, cmdN, -1, "ok", "{}")

    private fun telEverySecond(durS: Int, f: (Int) -> Telemetry) = (0..durS).map { TelPoint(it * 1000L + 300, f(it)) }

    @Test fun oneMetreForwardPasses() {
        val r = run(9.0, path = drive(1.0))
        val log = TestLog(TaskType.MOVE_FORWARD_1M, 9000, telEverySecond(8) { tel() }, r.samples, 0, Settings())
        val e = Evaluator.evaluate(log)
        assertTrue(e.criteria.joinToString { "${it.key}=${it.pass} ${it.measured}" }, e.pass)
        assertNotNull(Evaluator.autoEnd(log))
    }

    @Test fun shortMoveAndWrongDirectionFail() {
        val short = run(8.0, path = drive(0.6))
        assertFalse(Evaluator.evaluate(TestLog(TaskType.MOVE_FORWARD_1M, 8000, telEverySecond(7) { tel() }, short.samples, 0, Settings())).pass)
        val back = run(8.0, path = drive(-1.0))
        val e = Evaluator.evaluate(TestLog(TaskType.MOVE_FORWARD_1M, 8000, telEverySecond(7) { tel() }, back.samples, 0, Settings()))
        assertFalse(e.pass)
        assertFalse(e.criteria.first { it.key == "direction" }.pass)
    }

    @Test fun fallFailsAndEndsTest() {
        val r = run(8.0, path = drive(1.0))
        val log = TestLog(TaskType.MOVE_FORWARD_1M, 8000, telEverySecond(7) { tel(if (it == 5) "fallen" else "balance") },
            r.samples, 0, Settings())
        assertFalse(Evaluator.evaluate(log).pass)
        assertEquals("Robot düştü (telemetri)", Evaluator.autoEnd(log))
    }

    @Test fun gloveForwardNeedsGloveSource() {
        val r = run(6.0, path = drive(0.5))
        val fromGlove = telEverySecond(5) { if (it >= 1) tel(cmdN = 1, cmd = "FORWARD", src = "glove") else tel() }
        assertTrue(Evaluator.evaluate(TestLog(TaskType.GLOVE_FORWARD, 6000, fromGlove, r.samples, 0, Settings())).pass)
        val fromApp = telEverySecond(5) { if (it >= 1) tel(cmdN = 1, cmd = "FORWARD", src = "app") else tel() }
        assertFalse(Evaluator.evaluate(TestLog(TaskType.GLOVE_FORWARD, 6000, fromApp, r.samples, 0, Settings())).pass)
    }

    @Test fun dockingChargesWithinFiveSeconds() {
        val states = listOf("balance", "dock_search", "dock_approach", "dock_approach", "dock_backoff", "dock_tip",
            "dock_settle", "docked", "docked", "docked", "docked", "docked", "docked")
        val okTel = states.mapIndexed { i, st -> TelPoint(i * 1000L + 200, tel(st, charging = i >= 8, tilt = if (i >= 6) 10.0 else 1.0)) }
        // Telemetry-only log (no camera samples), so no station marker is expected.
        val ok = TestLog(TaskType.DOCKING, 12500, okTel, emptyList(), 0, Settings(stationMarkerId = -1))
        assertTrue(Evaluator.evaluate(ok).criteria.joinToString { "${it.key}=${it.pass} ${it.measured}" }, Evaluator.evaluate(ok).pass)
        assertEquals("Şarj başladı", Evaluator.autoEnd(ok))

        val lateTel = states.mapIndexed { i, st -> TelPoint(i * 1000L + 200, tel(st, charging = i >= 12, tilt = 10.0)) }
        val late = Evaluator.evaluate(TestLog(TaskType.DOCKING, 12500, lateTel, emptyList(), 0, Settings()))
        assertFalse(late.criteria.first { it.key == "charge" }.pass)
    }

    @Test fun pushRecoveryBothWays() {
        // 10 Hz: held at +10 deg, released, settles; then the same at -10 deg
        val tilts = ArrayList<Double>()
        repeat(10) { tilts += 10.0 }; repeat(15) { tilts += 10.0 * (1 - it / 15.0) }; repeat(20) { tilts += 0.5 }
        repeat(10) { tilts += -10.0 }; repeat(15) { tilts += -10.0 * (1 - it / 15.0) }; repeat(20) { tilts += -0.5 }
        val log = tilts.mapIndexed { i, a -> TelPoint(i * 100L, tel(tilt = a)) }
        val (fw, bw) = Evaluator.recoveries(log)
        assertNotNull(fw); assertNotNull(bw)
        assertTrue(fw!! in 500..2000 && bw!! in 500..2000)
        assertNull(Evaluator.recoveries(log.take(40)).second)
    }
}
