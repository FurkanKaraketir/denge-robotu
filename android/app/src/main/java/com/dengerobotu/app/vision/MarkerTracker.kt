package com.dengerobotu.app.vision

import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.dengerobotu.app.ArucoDict
import com.dengerobotu.app.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.opencv.calib3d.Calib3d
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.core.MatOfPoint2f
import org.opencv.core.MatOfPoint3f
import org.opencv.core.Point
import org.opencv.core.Point3
import org.opencv.objdetect.ArucoDetector
import org.opencv.objdetect.DetectorParameters
import org.opencv.objdetect.Objdetect
import kotlin.math.max
import kotlin.math.tan

/** What the camera reports about its lens, read once the camera is bound. */
data class CameraChars(
    val activeW: Int, val activeH: Int,
    val activeLeft: Int, val activeTop: Int,
    val calib: FloatArray?,          // LENS_INTRINSIC_CALIBRATION: fx, fy, cx, cy, s (active-array pixels)
    val focalMm: Float?, val sensorWmm: Float?, val pixelArrayW: Int?,
)

/** One detected marker: corners in buffer pixels, pose of the marker in the camera frame (m). */
class Marker(
    val id: Int,
    val corners: FloatArray,         // x0,y0 .. x3,y3: top-left, top-right, bottom-right, bottom-left
    val t: DoubleArray,              // marker centre in the camera frame, metres (not scaled)
    val r: DoubleArray,              // rotation marker -> camera, row-major 3x3
)

class Frame(
    val elapsedMs: Long,
    val width: Int, val height: Int,  // analysis buffer (sensor orientation)
    val rotation: Int,                // degrees to rotate the buffer to display upright
    val markers: List<Marker>,
    val fps: Float,
    val intrinsicsFromLens: Boolean,
)

/**
 * CameraX analyzer: finds ArUco markers in each frame's Y plane and solves their pose with the
 * known marker size (IPPE_SQUARE), using the lens intrinsics reported by Camera2.
 */
class MarkerTracker(private val settings: StateFlow<Settings>) : ImageAnalysis.Analyzer {
    private val _frames = MutableStateFlow<Frame?>(null)
    val frames: StateFlow<Frame?> = _frames.asStateFlow()

    /** Called on the analysis thread for every frame. */
    @Volatile var onFrame: ((Frame, Settings) -> Unit)? = null
    @Volatile var cameraChars: CameraChars? = null

    private var detector: ArucoDetector? = null
    private var detectorDict: ArucoDict? = null
    private var k: Mat? = null
    private var kKey: String = ""
    private var kFromLens = false
    private val dist = MatOfDouble(0.0, 0.0, 0.0, 0.0, 0.0)
    private var lastMs = 0L
    private var fps = 0f

    override fun analyze(image: ImageProxy) {
        val now = SystemClock.elapsedRealtime()
        try {
            val s = settings.value
            val det = detectorFor(s.dict)
            val w = image.width
            val h = image.height
            val plane = image.planes[0]
            val gray = Mat(h, w, CvType.CV_8UC1, plane.buffer, plane.rowStride.toLong())
            val corners = ArrayList<Mat>()
            val ids = Mat()
            det.detectMarkers(gray, corners, ids)
            val cam = cameraMatrix(w, h)
            val markers = ArrayList<Marker>()
            val half = s.markerSizeMm / 2000.0
            for (i in 0 until ids.rows()) {
                val id = ids.get(i, 0)[0].toInt()
                val c = FloatArray(8)
                corners[i].get(0, 0, c)
                pose(c, half, cam)?.let { (t, r) -> markers += Marker(id, c, t, r) }
            }
            corners.forEach { it.release() }
            ids.release()
            gray.release()

            if (lastMs > 0) {
                val inst = 1000f / (now - lastMs).coerceAtLeast(1)
                fps = if (fps == 0f) inst else fps * 0.9f + inst * 0.1f
            }
            lastMs = now
            val frame = Frame(now, w, h, image.imageInfo.rotationDegrees, markers, fps, kFromLens)
            onFrame?.invoke(frame, s)
            _frames.value = frame
        } catch (t: Throwable) {
            Log.w("MarkerTracker", "frame failed", t)
        } finally {
            image.close()
        }
    }

    private fun detectorFor(dict: ArucoDict): ArucoDetector {
        val d = detector
        if (d != null && detectorDict == dict) return d
        val params = DetectorParameters()
        params.set_cornerRefinementMethod(Objdetect.CORNER_REFINE_SUBPIX)
        val nd = ArucoDetector(Objdetect.getPredefinedDictionary(dict.cvId), params)
        detector = nd
        detectorDict = dict
        return nd
    }

    /** Camera matrix for a w x h analysis buffer, a centred crop of the active array. */
    private fun cameraMatrix(w: Int, h: Int): Mat {
        val ch = cameraChars
        val key = "$w x $h ${ch?.activeW}"
        k?.let { if (key == kKey) return it }
        var fx: Double
        var fy: Double
        var cx = w / 2.0
        var cy = h / 2.0
        kFromLens = false
        if (ch != null && ch.activeW > 0) {
            val scale = max(w.toDouble() / ch.activeW, h.toDouble() / ch.activeH)
            val offX = (ch.activeW * scale - w) / 2
            val offY = (ch.activeH * scale - h) / 2
            val cal = ch.calib
            if (cal != null && cal.size >= 4 && cal[0] > 0f) {
                fx = cal[0] * scale
                fy = cal[1] * scale
                cx = cal[2] * scale - offX
                cy = cal[3] * scale - offY
                kFromLens = true
            } else if (ch.focalMm != null && ch.sensorWmm != null && ch.pixelArrayW != null && ch.sensorWmm > 0f) {
                val fArray = ch.focalMm / ch.sensorWmm * ch.pixelArrayW   // focal length in pixel-array pixels
                fx = fArray * scale
                fy = fx
                kFromLens = true
            } else {
                fx = w / 2.0 / tan(Math.toRadians(32.5)); fy = fx    // ~65 deg horizontal field of view
            }
        } else {
            fx = w / 2.0 / tan(Math.toRadians(32.5)); fy = fx
        }
        val m = Mat(3, 3, CvType.CV_64F)
        m.put(0, 0, fx, 0.0, cx, 0.0, fy, cy, 0.0, 0.0, 1.0)
        k?.release()
        k = m
        kKey = key
        return m
    }

    private fun pose(c: FloatArray, half: Double, cam: Mat): Pair<DoubleArray, DoubleArray>? {
        val obj = MatOfPoint3f(
            Point3(-half, half, 0.0), Point3(half, half, 0.0),
            Point3(half, -half, 0.0), Point3(-half, -half, 0.0),
        )
        val img = MatOfPoint2f(
            Point(c[0].toDouble(), c[1].toDouble()), Point(c[2].toDouble(), c[3].toDouble()),
            Point(c[4].toDouble(), c[5].toDouble()), Point(c[6].toDouble(), c[7].toDouble()),
        )
        val rvec = Mat()
        val tvec = Mat()
        val rm = Mat()
        try {
            if (!Calib3d.solvePnP(obj, img, cam, dist, rvec, tvec, false, Calib3d.SOLVEPNP_IPPE_SQUARE)) return null
            Calib3d.Rodrigues(rvec, rm)
            val r = DoubleArray(9)
            rm.get(0, 0, r)
            val t = DoubleArray(3)
            tvec.get(0, 0, t)
            return t to r
        } finally {
            obj.release(); img.release(); rvec.release(); tvec.release(); rm.release()
        }
    }
}
