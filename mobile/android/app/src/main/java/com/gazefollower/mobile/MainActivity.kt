package com.gazefollower.mobile

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.BitmapFactory
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicBoolean
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Button
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.gazefollower.mobile.face.FaceFrameResult
import com.gazefollower.mobile.face.FaceLandmarkerProcessor
import com.gazefollower.mobile.face.FaceOverlayView
import com.gazefollower.mobile.inference.GazeInferenceResult
import com.gazefollower.mobile.inference.MnnGazeEstimator
import com.gazefollower.mobile.calibration.GazeCalibrationView
import com.gazefollower.mobile.experiment.Experiment
import com.gazefollower.mobile.experiment.ExperimentStore
import com.gazefollower.mobile.experiment.VideoExperimentView
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Live preview analyzes the latest camera image. During video tests, selected
 * 100 ms observations are persisted losslessly and processed in acquisition order.
 */
class MainActivity : ComponentActivity() {
    private lateinit var previewView: PreviewView
    private lateinit var overlayView: FaceOverlayView
    private lateinit var statusView: TextView
    private lateinit var calibrationView: GazeCalibrationView
    private lateinit var startCalibrationButton: Button
    private lateinit var videoExperimentView: VideoExperimentView
    private lateinit var analysisExecutor: ExecutorService
    private val inferenceExecutor = Executors.newSingleThreadExecutor()
    private val previewPending = AtomicBoolean(false)
    private val uiHandler = Handler(Looper.getMainLooper())
    @Volatile private var closing = false
    private var sensorRealtime = false
    private var faceProcessor: FaceLandmarkerProcessor? = null
    private var gazeEstimator: MnnGazeEstimator? = null
    private var firstFrameTimestampNs = 0L
    private var analyzedFrames = 0L
    private var latestFaceStatus = ""

    private val requestCameraPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            startCamera()
        } else {
            statusView.text = getString(R.string.camera_permission_required)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        analysisExecutor = Executors.newSingleThreadExecutor()

        previewView = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
        overlayView = FaceOverlayView(this)
        calibrationView = GazeCalibrationView(this)
        calibrationView.onStageChanged = ::onExperimentStageChanged
        val experiment = ExperimentStore(this).load(intent.getStringExtra(EXTRA_VERSION_ID))
        val presentationMode = intent.getStringExtra(EXTRA_PRESENTATION_MODE) ?: MODE_READY
        val participantCode = intent.getStringExtra(EXTRA_PARTICIPANT_CODE).orEmpty()
        videoExperimentView = VideoExperimentView(this).apply {
            onExit = { finish() }
        }
        if (experiment.status == Experiment.STATUS_PUBLISHED && experiment.videos.isNotEmpty() && PARTICIPANT_CODE.matches(participantCode)) {
            calibrationView.onStartVideoExperiment = { validation ->
                videoExperimentView.start(experiment, presentationMode, participantCode, validation)
            }

        }
        statusView = TextView(this).apply {
            text = getString(R.string.camera_starting)
            textSize = 14f
            setTextColor(getColor(R.color.secondary))
            setBackgroundColor(0xB3101216.toInt())
            setPadding(24, 16, 24, 16)
            gravity = Gravity.CENTER
        }
        val density = resources.displayMetrics.density
        startCalibrationButton = Button(this).apply {
            text = "Start 9-point calibration"
            textSize = 20f
            isAllCaps = false
            minHeight = (60 * density).toInt()
            setTextColor(getColor(R.color.button_text))
            backgroundTintList = ColorStateList.valueOf(getColor(R.color.button_background))
            setOnClickListener { calibrationView.beginFromPreview() }
        }

        val root = FrameLayout(this).apply {
            setBackgroundColor(getColor(R.color.background))
            addView(previewView, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ))
            addView(overlayView, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ))
            addView(calibrationView, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ))
            addView(statusView, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ))
            addView(startCalibrationButton, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP,
            ).apply {
                topMargin = (18 * density).toInt()
                marginStart = (20 * density).toInt()
                marginEnd = (20 * density).toInt()
            })
            addView(videoExperimentView, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ))
        }
        setContentView(root)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            requestCameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun onExperimentStageChanged(stage: GazeCalibrationView.Stage) {
        val targetAlpha = if (stage == GazeCalibrationView.Stage.PREVIEW) 1f else 0f
        startCalibrationButton.visibility = if (stage == GazeCalibrationView.Stage.PREVIEW) View.VISIBLE else View.GONE
        listOf<View>(previewView, overlayView, statusView).forEach { view ->
            view.animate()
                .alpha(targetAlpha)
                .setDuration(300L)
                .start()
        }
    }

    private fun startCamera() {
        statusView.text = getString(R.string.camera_starting)
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            try {
                val cameraProvider = providerFuture.get()
                if (!cameraProvider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)) {
                    statusView.text = getString(R.string.camera_unavailable)
                    return@addListener
                }

                val manager = getSystemService(CameraManager::class.java)
                sensorRealtime = manager.cameraIdList.map(manager::getCameraCharacteristics).any {
                    it.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT &&
                        it.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
                }
                val preview = Preview.Builder().build().also {
                    it.surfaceProvider = previewView.surfaceProvider
                }
                val imageAnalysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()
                    .also { analysis ->
                        analysis.setAnalyzer(analysisExecutor) { image ->
                            try {
                                val arrived = SystemClock.elapsedRealtimeNanos()
                                val captureNs = if (sensorRealtime) image.imageInfo.timestamp else arrived
                                val claim = FutureTask {
                                    videoExperimentView.claimCameraFrame(captureNs,
                                        if (sensorRealtime) "SENSOR_REALTIME" else "ANALYZER_ARRIVAL")
                                }
                                uiHandler.post(claim)
                                val ticket = claim.get()
                                if (ticket != null) {
                                    var bitmap: Bitmap? = null
                                    var file: File? = null
                                    try {
                                        val capturedBitmap = image.toUprightBitmap()
                                        bitmap = capturedBitmap
                                        file = File.createTempFile("gaze-frame-", ".png", cacheDir)
                                        file.outputStream().use { output ->
                                            check(capturedBitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                                        }
                                        val queuedFile = file
                                        inferenceExecutor.execute {
                                            if (closing) { queuedFile.delete(); return@execute }
                                            var decoded: Bitmap? = null
                                            try {
                                                decoded = BitmapFactory.decodeFile(queuedFile.absolutePath)
                                                    ?: error("Cannot decode saved camera frame")
                                                val detector = faceProcessor ?: FaceLandmarkerProcessor(applicationContext)
                                                    .also { faceProcessor = it }
                                                val (frame, inference) = detector.useDetection(decoded, captureNs / 1_000_000L) { result ->
                                                    result to result.geometry?.let { geometry ->
                                                        val estimator = gazeEstimator ?: MnnGazeEstimator(applicationContext)
                                                            .also { gazeEstimator = it }
                                                        estimator.infer(decoded, geometry)
                                                    }
                                                }
                                                val prediction = inference?.let { calibrationView.predictVideoFeatures(it.features) }
                                                val status = when {
                                                    frame.geometry == null -> "NO_FACE"
                                                    prediction == null -> "INFERENCE_FAILED"
                                                    else -> "SUCCESS"
                                                }
                                                videoExperimentView.completeCameraFrame(ticket, status, prediction)
                                            } catch (error: Exception) {
                                                videoExperimentView.completeCameraFrame(ticket, "INFERENCE_FAILED", null)
                                            } finally {
                                                decoded?.recycle()
                                                queuedFile.delete()
                                            }
                                        }
                                    } catch (error: Exception) {
                                        file?.delete()
                                        videoExperimentView.completeCameraFrame(ticket, "FRAME_STORAGE_FAILED", null)
                                    } finally {
                                        bitmap?.recycle()
                                    }
                                } else if (videoExperimentView.visibility != View.VISIBLE && previewPending.compareAndSet(false, true)) {
                                    val bitmap = image.toUprightBitmap()
                                    val frameTimestamp = captureNs
                                    inferenceExecutor.execute {
                                        try {
                                            if (!closing) {
                                                val detector = faceProcessor ?: FaceLandmarkerProcessor(applicationContext)
                                                    .also { faceProcessor = it }
                                                val (frameResult, gazeResult) = detector.useDetection(bitmap, frameTimestamp / 1_000_000L) { result ->
                                                    result to result.geometry?.let { geometry ->
                                                        val estimator = gazeEstimator ?: MnnGazeEstimator(applicationContext)
                                                            .also { gazeEstimator = it }
                                                        estimator.infer(bitmap, geometry)
                                                    }
                                                }
                                                gazeResult?.let(calibrationView::onGaze)
                                                updateFrameStats(frameTimestamp, frameResult, gazeResult)
                                            }
                                        } catch (error: Exception) {
                                            statusView.post { statusView.text = error.message ?: "Camera analysis failed" }
                                        } finally {
                                            bitmap.recycle()
                                            previewPending.set(false)
                                        }
                                    }
                                }
                            } catch (error: Exception) {
                                statusView.post { statusView.text = error.message ?: "Camera analysis failed" }
                            } finally {
                                image.close()
                            }
                        }
                    }

                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_FRONT_CAMERA,
                    preview,
                    imageAnalysis,
                )
            } catch (error: Exception) {
                statusView.text = getString(
                    R.string.camera_failed,
                    error.message ?: error.javaClass.simpleName,
                )
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun updateFrameStats(
        timestampNs: Long,
        faceResult: FaceFrameResult,
        gazeResult: GazeInferenceResult?,
    ) {
        if (firstFrameTimestampNs == 0L) {
            firstFrameTimestampNs = timestampNs
        }
        analyzedFrames += 1
        latestFaceStatus = if (faceResult.geometry == null) {
            getString(R.string.face_missing, faceResult.inferenceMilliseconds)
        } else if (gazeResult != null) {
            "Face ${faceResult.inferenceMilliseconds} ms | MNN ${gazeResult.inferenceMilliseconds} ms | " +
                "raw (${"%.3f".format(gazeResult.rawX)}, ${"%.3f".format(gazeResult.rawY)})"
        } else {
            getString(R.string.face_detected, faceResult.inferenceMilliseconds)
        }
        overlayView.post { overlayView.update(faceResult) }
        if (analyzedFrames % 30L != 0L) return

        val elapsedSeconds = (timestampNs - firstFrameTimestampNs).coerceAtLeast(1L) / 1_000_000_000.0
        val fps = analyzedFrames / elapsedSeconds
        statusView.post {
            statusView.text = getString(
                R.string.camera_running,
                analyzedFrames,
                fps,
                latestFaceStatus,
            )
        }
    }

    private fun androidx.camera.core.ImageProxy.toUprightBitmap(): Bitmap {
        val buffer = planes[0].buffer
        buffer.rewind()
        val source = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        source.copyPixelsFromBuffer(buffer)
        val rotation = imageInfo.rotationDegrees
        if (rotation == 0) return source
        val rotated = Bitmap.createBitmap(
            source,
            0,
            0,
            source.width,
            source.height,
            Matrix().apply { postRotate(rotation.toFloat()) },
            true,
        )
        if (rotated !== source) source.recycle()
        return rotated
    }

    override fun onDestroy() {
        closing = true
        analysisExecutor.shutdown()
        // Never wait on the UI thread while capture is waiting for its timestamp snapshot.
        Thread {
            analysisExecutor.awaitTermination(5, TimeUnit.SECONDS)
            inferenceExecutor.execute {
                faceProcessor?.close()
                gazeEstimator?.close()
            }
            inferenceExecutor.shutdown()
            inferenceExecutor.awaitTermination(30, TimeUnit.SECONDS)
        }.start()
        super.onDestroy()
    }
}
