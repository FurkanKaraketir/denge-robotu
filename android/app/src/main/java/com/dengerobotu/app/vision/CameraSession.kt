package com.dengerobotu.app.vision

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.os.Build
import android.util.Log
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.Executors

/**
 * The back camera: preview, ArUco analysis and video recording, all 16:9 so the three see the same
 * field of view. Owned by the view model; bound to the Test screen's lifecycle.
 */
class CameraSession(private val context: Context, private val tracker: MarkerTracker) {
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private var provider: ProcessCameraProvider? = null
    private var preview: Preview? = null
    private var analysis: ImageAnalysis? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null

    private val _bound = MutableStateFlow(false)
    val bound: StateFlow<Boolean> = _bound.asStateFlow()
    private val _videoAvailable = MutableStateFlow(false)
    val videoAvailable: StateFlow<Boolean> = _videoAvailable.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    val isRecording: Boolean get() = recording != null

    fun bind(owner: LifecycleOwner, previewView: PreviewView, rotation: Int) {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                val p = future.get()
                provider = p
                bindUseCases(p, owner, previewView, rotation)
            } catch (e: Exception) {
                _error.value = "Kamera açılamadı: ${e.message}"
            }
        }, ContextCompat.getMainExecutor(context))
    }

    private fun bindUseCases(p: ProcessCameraProvider, owner: LifecycleOwner, previewView: PreviewView, rotation: Int) {
        val wide = AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
        val pv = Preview.Builder()
            .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(wide).build())
            .setTargetRotation(rotation)
            .build()
        pv.setSurfaceProvider(previewView.surfaceProvider)
        val an = ImageAnalysis.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(wide)
                    .setResolutionStrategy(
                        ResolutionStrategy(Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
                    )
                    .build()
            )
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setTargetRotation(rotation)
            .build()
        an.setAnalyzer(analysisExecutor, tracker)
        val recorder = Recorder.Builder()
            .setQualitySelector(QualitySelector.from(Quality.HD, FallbackStrategy.lowerQualityOrHigherThan(Quality.HD)))
            .setAspectRatio(AspectRatio.RATIO_16_9)
            .build()
        val vc = VideoCapture.Builder(recorder).setTargetRotation(rotation).build()

        p.unbindAll()
        val camera: Camera = try {
            p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, pv, an, vc).also {
                videoCapture = vc
                _videoAvailable.value = true
            }
        } catch (e: Exception) {
            // some phones cannot run preview + analysis + video at once: keep tracking, record no video
            Log.w(TAG, "no video: ${e.message}")
            p.unbindAll()
            videoCapture = null
            _videoAvailable.value = false
            try {
                p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, pv, an)
            } catch (e2: Exception) {
                _error.value = "Kamera açılamadı: ${e2.message}"
                return
            }
        }
        preview = pv
        analysis = an
        tracker.cameraChars = readChars(camera)
        _bound.value = true
        _error.value = null
    }

    /** Follow the display rotation, but never while recording (the video keeps its orientation). */
    fun setRotation(rotation: Int) {
        preview?.targetRotation = rotation
        analysis?.targetRotation = rotation
        if (recording == null) videoCapture?.targetRotation = rotation
    }

    fun unbind() {
        recording?.stop()
        recording = null
        provider?.unbindAll()
        _bound.value = false
    }

    /** Start recording to [file]; [onDone] runs on the main thread with the file (or null) and any error. */
    fun startRecording(file: File, onDone: (File?, String?) -> Unit): Boolean {
        val vc = videoCapture ?: return false
        if (recording != null) return false
        return try {
            file.parentFile?.mkdirs()
            recording = vc.output
                .prepareRecording(context, FileOutputOptions.Builder(file).build())
                .start(ContextCompat.getMainExecutor(context)) { ev ->
                    if (ev is VideoRecordEvent.Finalize) {
                        recording = null
                        val ok = file.exists() && file.length() > 0
                        val err = if (ev.hasError()) "video hata kodu ${ev.error}: ${ev.cause?.message ?: ""}" else null
                        onDone(if (ok) file else null, err)
                    }
                }
            true
        } catch (e: Exception) {
            Log.w(TAG, "recording: ${e.message}")
            recording = null
            false
        }
    }

    fun stopRecording() {
        recording?.stop()
    }

    fun shutdown() {
        unbind()
        analysisExecutor.shutdown()
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun readChars(camera: Camera): CameraChars? = try {
        val info = Camera2CameraInfo.from(camera.cameraInfo)
        val active = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val calib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
            info.getCameraCharacteristic(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION) else null
        val focal = info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val phys = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val pix = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        if (active == null) null else CameraChars(
            activeW = active.width(), activeH = active.height(),
            activeLeft = active.left, activeTop = active.top,
            calib = calib, focalMm = focal, sensorWmm = phys?.width, pixelArrayW = pix?.width,
        )
    } catch (e: Exception) {
        null
    }

    companion object { private const val TAG = "CameraSession" }
}
