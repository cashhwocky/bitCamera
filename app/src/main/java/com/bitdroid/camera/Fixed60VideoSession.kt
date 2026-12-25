package com.bitdroid.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Rect
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import java.io.File
import java.util.concurrent.Executor
import kotlin.math.*

/**
 * Dedicated Camera2 recording path for a fixed 60 FPS request. The preview and
 * real recorder-owned surface are configured together BEFORE recording starts.
 * Preparing the same persistent surface twice failed on some vendor HALs.
 * Both preview and recording use TEMPLATE_RECORD and the same fixed AE range.
 */
internal class Fixed60VideoSession(
    private val context: Context,
    private val cameraId: String,
    private val recordSize: Size,
    private val view: SurfaceView,
    private val listener: Listener
) {
    interface Listener {
        fun onReady()
        fun onError(message: String)
        fun onSensorRate(fps: Int)
        fun onRecordingStarted()
        fun onPauseChanged(paused: Boolean)
        fun onElapsed(milliseconds: Long)
        fun onFinished(uri: Uri?, warning: String?)
    }

    companion object {
        val LOCKED_FPS = Range(60, 60)
        val PREVIEW_SIZE = Size(1920, 1080)
        private const val TAG = "BitCameraVideo"
    }

    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val characteristics = manager.getCameraCharacteristics(cameraId)
    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("bitCameraFixed60").apply { start() }
    private val worker = Handler(thread.looper)
    private val executor = Executor { runnable -> worker.post(runnable) }
    private val closeCallbacks = mutableListOf<() -> Unit>()
    @Volatile private var closing = false
    @Volatile private var closed = false
    @Volatile private var ready = false
    @Volatile private var recording = false
    private var opening = false
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var encoderSurface: Surface? = null
    private var recorder: MediaRecorder? = null
    private var outputUri: Uri? = null
    private var outputFd: ParcelFileDescriptor? = null
    private var outputFile: File? = null
    private var sessionGeneration = 0
    private var everReady = false
    private var captureStarted = false
    private var paused = false
    private var finishing = false
    private var openAttempts = 0
    private var zoom = 1f
    private var torch = false
    private var exposure = 0
    private var meteringRegion: MeteringRectangle? = null
    private var rateFirst = 0L
    private var rateLast = 0L
    private var rateFrames = 0
    private var lastFrameWallTime = 0L
    val isReady: Boolean get() = ready && !closing
    private var slowWindows = 0
    private var startedAt = 0L
    private var activeSince = 0L
    private var elapsedBeforePause = 0L

    private val nativeZoomRange = characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
    val zoomRange: Range<Float> get() = nativeZoomRange ?: Range(1f, (characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f).coerceAtLeast(1f))
    val hasFlash: Boolean get() = characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
    val exposureRange: Range<Int> get() = characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
    val exposureStep: Float get() = characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f
    private val sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
    private val front = characteristics.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
    private val fixedRateAdvertised = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.any {
        it.lower == 60 && it.upper == 60
    } == true

    private val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {}
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            if (closing || min(width, height) < 1080 || max(width, height) < 1920) return
            val surface = holder.surface
            worker.post {
                if (!closing && !opening && device == null && surface.isValid) {
                    opening = true
                    previewSurface = surface
                    worker.postDelayed({ openCamera() }, 180)
                }
            }
        }
        override fun surfaceDestroyed(holder: SurfaceHolder) {
            if (!closing) close()
        }
    }

    fun open() {
        if (!fixedRateAdvertised) {
            notifyError("This lens does not advertise fixed 60 fps. Select 30 fps explicitly.")
            close()
            return
        }
        // The actual camera output buffer is Full HD even when the display/view is smaller.
        view.holder.setFixedSize(PREVIEW_SIZE.width, PREVIEW_SIZE.height)
        view.holder.addCallback(surfaceCallback)
        worker.postDelayed({
            if (!everReady && !closing) fail("Fixed 60 fps session did not produce a 1080p preview.")
        }, 8000)
        val holder = view.holder
        val frame = holder.surfaceFrame
        if (holder.surface.isValid && min(frame.width(), frame.height()) >= 1080 &&
            max(frame.width(), frame.height()) >= 1920) {
            surfaceCallback.surfaceChanged(holder, 0, frame.width(), frame.height())
        }
    }

    @Suppress("DEPRECATION")
    private fun newRecorder(): MediaRecorder =
        if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else MediaRecorder()

    private data class EncoderAttempt(val encoder: Int, val bitrate: Int, val cacheFile: Boolean, val explicitAudio: Boolean)

    private fun prepareRealRecorder(sound: Boolean, rotation: Int, uri: Uri) {
        val bitrate = if (recordSize.width >= 3840) 55_000_000 else if (recordSize.width >= 1920) 20_000_000 else 12_000_000
        val safeBitrate = if (recordSize.width >= 3840) 36_000_000 else if (recordSize.width >= 1920) 14_000_000 else 8_000_000
        val attempts = listOf(
            EncoderAttempt(MediaRecorder.VideoEncoder.H264, bitrate, false, false),
            EncoderAttempt(MediaRecorder.VideoEncoder.H264, safeBitrate, true, false),
            EncoderAttempt(MediaRecorder.VideoEncoder.H264, safeBitrate, true, true),
            EncoderAttempt(MediaRecorder.VideoEncoder.HEVC, safeBitrate, true, false)
        )
        var lastFailure: Exception? = null
        for (attempt in attempts) {
            if (closing) error("Camera closing")
            var candidate: MediaRecorder? = null
            var fd: ParcelFileDescriptor? = null
            var file: File? = null
            try {
                val mr = newRecorder()
                candidate = mr
                if (sound) mr.setAudioSource(MediaRecorder.AudioSource.MIC)
                mr.setVideoSource(MediaRecorder.VideoSource.SURFACE)
                mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                mr.setVideoEncoder(attempt.encoder)
                mr.setVideoSize(recordSize.width, recordSize.height)
                mr.setVideoFrameRate(60)
                mr.setVideoEncodingBitRate(attempt.bitrate)
                if (sound) {
                    mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                    // Let the ROM choose its normal audio profile first.
                    // Try a conservative explicit profile only if needed.
                    if (attempt.explicitAudio) {
                        mr.setAudioChannels(1)
                        mr.setAudioSamplingRate(44_100)
                        mr.setAudioEncodingBitRate(96_000)
                    }
                }
                mr.setOrientationHint(orientationHint(rotation))
                if (attempt.cacheFile) {
                    file = File.createTempFile("bitcam_fixed60_", ".mp4", context.cacheDir)
                    mr.setOutputFile(file.absolutePath)
                } else {
                    fd = context.contentResolver.openFileDescriptor(uri, "rwt") ?: error("Could not open recording file")
                    mr.setOutputFile(fd.fileDescriptor)
                }
                // One real recorder, one prepare, one recorder-owned surface.
                // No dummy recorder or persistent input producer to reattach.
                mr.prepare()
                val input = mr.surface
                check(input.isValid) { "Prepared recorder surface is invalid" }
                mr.setOnErrorListener { _, what, extra ->
                    worker.post { if (recorder === mr) finishRecording("60 fps encoder error $what/$extra") }
                }
                recorder = mr
                encoderSurface = input
                outputFd = fd
                outputFile = file
                Log.i(TAG, "Prepared real 60 fps recorder camera=$cameraId size=$recordSize encoder=${attempt.encoder} bitrate=${attempt.bitrate} cache=${attempt.cacheFile} audio=$sound")
                return
            } catch (e: Exception) {
                lastFailure = e
                Log.w(TAG, "60 fps prepare attempt failed: $attempt", e)
                runCatching { candidate?.release() }
                runCatching { fd?.close() }
                file?.delete()
            }
        }
        throw IllegalStateException("All native 60 fps encoder profiles rejected: ${lastFailure?.message ?: "prepare failed"}", lastFailure)
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        if (closing) return
        openAttempts++
        try {
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(cam: CameraDevice) {
                    if (closing) { cam.close(); return }
                    device = cam
                    configureSession(cam)
                }
                override fun onDisconnected(cam: CameraDevice) {
                    cam.close()
                    if (!closing) fail("Fixed 60 fps camera disconnected")
                }
                override fun onError(cam: CameraDevice, error: Int) {
                    cam.close()
                    if (closing) return
                    device = null
                    if (openAttempts < 5 && (error == CameraDevice.StateCallback.ERROR_CAMERA_IN_USE || error == CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE)) {
                        worker.postDelayed({ openCamera() }, 300)
                    } else fail("Fixed 60 fps camera could not open (error $error)")
                }
            }, worker)
        } catch (e: CameraAccessException) {
            if (openAttempts < 5 && (e.reason == CameraAccessException.CAMERA_IN_USE || e.reason == CameraAccessException.MAX_CAMERAS_IN_USE)) {
                worker.postDelayed({ openCamera() }, 300)
            } else fail("Fixed 60 fps camera unavailable: ${e.message}")
        } catch (e: Exception) { fail("Fixed 60 fps camera unavailable: ${e.message}") }
    }

    private fun configureSession(cam: CameraDevice, forRecording: Boolean = false) {
        val live = previewSurface ?: return fail("Full HD preview surface unavailable")
        val encoder = if (forRecording) encoderSurface ?: return finishRecording("60 fps encoder surface unavailable") else null
        val generation = ++sessionGeneration
        ready = false
        rateFirst = 0L; rateLast = 0L; rateFrames = 0
        runCatching { session?.stopRepeating() }
        // A fresh Camera2 session owns the real prepared recorder's surface.
        runCatching { session?.close() }
        session = null
        fun rejected(message: String) {
            if (closing || generation != sessionGeneration) return
            if (forRecording) finishRecording(message) else fail(message)
        }
        try {
            val outputs = mutableListOf(OutputConfiguration(live))
            if (encoder != null) outputs.add(OutputConfiguration(encoder))
            val callback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(configured: CameraCaptureSession) {
                    if (closing || generation != sessionGeneration) { configured.close(); return }
                    session = configured
                    try {
                        if (forRecording) {
                            val mr = recorder ?: error("Recorder no longer available")
                            mr.start()
                            captureStarted = true
                            recording = true
                            paused = false
                            slowWindows = 0
                            startedAt = SystemClock.elapsedRealtime()
                            lastFrameWallTime = startedAt
                            activeSince = startedAt
                            elapsedBeforePause = 0L
                            submitRepeating(true)
                            ready = true
                            main.post { if (!closing) listener.onRecordingStarted() }
                            worker.post(timer)
                        } else {
                            submitRepeating(false)
                            // Readiness is announced only once a real frame arrives.
                        }
                    } catch (e: Exception) { rejected("Fixed 60 fps session start failed: ${e.message}") }
                }
                override fun onConfigureFailed(failed: CameraCaptureSession) {
                    failed.close()
                    rejected("Camera rejected the ${if (forRecording) "1080p preview + 60 fps recorder" else "1080p preview"} session")
                }
            }
            val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, executor, callback)
            val sessionParams = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, LOCKED_FPS)
                set(CaptureRequest.CONTROL_CAPTURE_INTENT, CaptureRequest.CONTROL_CAPTURE_INTENT_VIDEO_RECORD)
                if (hasVideoStabilizationOff()) set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            }.build()
            config.setSessionParameters(sessionParams)
            cam.createCaptureSession(config)
            worker.postDelayed({
                if (!closing && generation == sessionGeneration && !ready && !recording) {
                    rejected("Fixed 60 fps ${if (forRecording) "recording" else "preview"} session timed out")
                }
            }, 6500)
        } catch (e: Exception) {
            Log.e(TAG, "Fixed60 session setup rejected", e)
            rejected("Could not configure fixed 60 fps session: ${e.message}")
        }
    }

    private fun hasVideoStabilizationOff(): Boolean =
        characteristics.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
            ?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF) == true

    private fun request(includeEncoder: Boolean, triggerFocus: Boolean = false): CaptureRequest {
        val cam = device ?: error("Camera closed")
        return cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            addTarget(previewSurface ?: error("Preview closed"))
            if (includeEncoder) addTarget(encoderSurface ?: error("Encoder closed"))
            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            set(CaptureRequest.CONTROL_CAPTURE_INTENT, CaptureRequest.CONTROL_CAPTURE_INTENT_VIDEO_RECORD)
            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, LOCKED_FPS)
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            // Disable electronic video stabilization in strict 60 mode because
            // vendor EIS modes can impose a 30fps stream limit. Do not disable OIS.
            if (hasVideoStabilizationOff()) set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            val afModes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
            if (afModes?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) == true) {
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            } else if (afModes?.contains(CaptureRequest.CONTROL_AF_MODE_AUTO) == true) {
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            }
            if (hasFlash) set(CaptureRequest.FLASH_MODE, if (torch) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
            if (exposureRange.lower != exposureRange.upper) set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, exposure.coerceIn(exposureRange.lower, exposureRange.upper))
            if (nativeZoomRange != null) {
                set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom.coerceIn(nativeZoomRange.lower, nativeZoomRange.upper))
            } else {
                val rect = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                if (rect != null) {
                    val factor = zoom.coerceAtLeast(1f)
                    val w = (rect.width() / factor).roundToInt()
                    val h = (rect.height() / factor).roundToInt()
                    set(CaptureRequest.SCALER_CROP_REGION, Rect(rect.centerX()-w/2, rect.centerY()-h/2, rect.centerX()+w/2, rect.centerY()+h/2))
                }
            }
            meteringRegion?.let { region ->
                if ((characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0) {
                    set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region))
                    if (triggerFocus) set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                }
                if ((characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0) > 0)
                    set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(region))
            }
        }.build()
    }

    private fun submitRepeating(includeEncoder: Boolean) {
        session?.setRepeatingRequest(request(includeEncoder), captureCallback, worker)
            ?: error("Session unavailable")
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            if (session !== this@Fixed60VideoSession.session || closing) return
            val time = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            if (time <= rateLast) return
            lastFrameWallTime = SystemClock.elapsedRealtime()
            if (!ready && !closing) {
                ready = true
                everReady = true
                main.post { if (!closing) listener.onReady() }
            }
            if (rateFirst == 0L) rateFirst = time
            rateLast = time
            rateFrames++
            val elapsed = time - rateFirst
            if (elapsed < 1_050_000_000L || rateFrames < 2) return
            val fps = ((rateFrames - 1) * 1_000_000_000.0 / elapsed).roundToInt()
            rateFirst = time
            rateFrames = 1
            val actual = result.get(CaptureResult.CONTROL_AE_TARGET_FPS_RANGE)
            Log.i(TAG, "Fixed60 sensor=${fps}fps requested=${request.get(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE)} applied=$actual recording=$recording")
            main.post { if (!closing) listener.onSensorRate(fps) }
            if (recording && !paused && !finishing && SystemClock.elapsedRealtime() - startedAt > 1000) {
                slowWindows = if (fps < 57) slowWindows + 1 else 0
                if (slowWindows >= 2) {
                    // Never silently continue a sustained 30 fps capture as locked
                    // 60. Keep the valid partial clip and explicitly report it.
                    worker.post { finishRecording("Fixed 60 fps lost; sensor dropped to ${fps} fps. Partial video saved.") }
                }
            }
        }
    }

    private fun changeRequest() {
        if (ready && !closing && !finishing) runCatching { submitRepeating(recording) }
            .onFailure { Log.w(TAG, "Camera control update failed", it) }
    }

    fun setZoom(value: Float) { worker.post { zoom = value.coerceIn(zoomRange.lower, zoomRange.upper); changeRequest() } }
    fun setExposure(index: Int) { worker.post { exposure = index.coerceIn(exposureRange.lower, exposureRange.upper); changeRequest() } }
    fun setTorch(enabled: Boolean) { worker.post { torch = enabled && hasFlash; changeRequest() } }

    fun focusAt(nx: Float, ny: Float) {
        worker.post {
            val active = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return@post
            val x = if (front) 1f - nx else nx
            val y = ny
            val coords = when (sensorOrientation) {
                90 -> y to (1f-x)
                180 -> (1f-x) to (1f-y)
                270 -> (1f-y) to x
                else -> x to y
            }
            val cx = active.left + (active.width() * coords.first.coerceIn(0f, 1f)).roundToInt()
            val cy = active.top + (active.height() * coords.second.coerceIn(0f, 1f)).roundToInt()
            val half = max(24, min(active.width(), active.height()) / 18)
            val left = (cx-half).coerceIn(active.left, active.right-2)
            val top = (cy-half).coerceIn(active.top, active.bottom-2)
            val rect = Rect(left, top, (cx+half).coerceIn(left+1, active.right), (cy+half).coerceIn(top+1, active.bottom))
            meteringRegion = MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX)
            runCatching {
                if (ready && !closing && !finishing) {
                    session?.capture(request(recording, true), captureCallback, worker)
                    submitRepeating(recording)
                }
            }.onFailure { Log.w(TAG, "Focus unavailable", it) }
        }
    }

    private fun orientationHint(rotation: Int): Int {
        val degrees = when(rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return (sensorOrientation + if (front) degrees else 360 - degrees) % 360
    }

    fun startRecording(sound: Boolean, rotation: Int) {
        worker.post {
            if (closing || !ready || recording || finishing || recorder != null) {
                main.post { listener.onFinished(null, "Fixed 60 fps session is not ready") }
                return@post
            }
            try {
                val cam = device ?: error("Camera unavailable")
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, "bitCamera_60_${System.currentTimeMillis()}.mp4")
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/bitCamera")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    ?: error("Could not allocate output file")
                outputUri = uri
                // Prepare BEFORE adding the recorder surface to a Camera2 session.
                // The existing 1080p preview remains live during preparation.
                prepareRealRecorder(sound, rotation, uri)
                configureSession(cam, forRecording = true)
            } catch (e: Exception) {
                Log.e(TAG, "Fixed60 record start failed", e)
                val message = "Fixed 60 fps recording failed: ${e.message ?: "encoder unavailable"}"
                if (recorder == null && outputUri == null && !recording) main.post { listener.onFinished(null, message) }
                else finishRecording(message)
            }
        }
    }

    private val timer = object : Runnable {
        override fun run() {
            if (!recording || finishing || closing) return
            if (!paused && SystemClock.elapsedRealtime() - startedAt > 2500 &&
                SystemClock.elapsedRealtime() - lastFrameWallTime > 2000) {
                finishRecording("Fixed 60 fps lost: camera stopped delivering frames. Partial video saved.")
                return
            }
            val time = elapsedBeforePause + if (paused) 0L else SystemClock.elapsedRealtime() - activeSince
            main.post { if (!closing) listener.onElapsed(time) }
            worker.postDelayed(this, 250)
        }
    }

    fun togglePause() {
        worker.post {
            if (!recording || finishing || closing) return@post
            try {
                if (paused) {
                    recorder?.resume()
                    paused = false
                    activeSince = SystemClock.elapsedRealtime()
                    slowWindows = 0
                    rateFirst = 0L; rateLast = 0L; rateFrames = 0
                } else {
                    recorder?.pause()
                    elapsedBeforePause += SystemClock.elapsedRealtime() - activeSince
                    paused = true
                }
                val value = paused
                main.post { if (!closing) listener.onPauseChanged(value) }
            } catch (e: Exception) { notifyError("Pause/resume unavailable: ${e.message}") }
        }
    }

    fun stopRecording() { worker.post { finishRecording(null) } }

    private fun finishRecording(warning: String?) {
        if (finishing) return
        if (recorder == null && outputUri == null && !recording) return
        finishing = true
        worker.removeCallbacks(timer)
        val hadRecorder = recorder != null
        if (captureStarted && session != null) runCatching { submitRepeating(false) }
        // Invalidate pending recording-session callbacks before releasing its surface.
        if (hadRecorder) {
            sessionGeneration++
            ready = false
            runCatching { session?.stopRepeating() }
            runCatching { session?.close() }; session = null
        }
        var valid = false
        val mr = recorder
        if (captureStarted && mr != null) {
            valid = runCatching { mr.stop(); true }.onFailure { Log.w(TAG, "Recorder stop failed", it) }.getOrDefault(false)
        }
        runCatching { mr?.release() }
        recorder = null
        runCatching { encoderSurface?.release() }; encoderSurface = null
        captureStarted = false
        recording = false
        paused = false
        runCatching { outputFd?.close() }; outputFd = null
        val uri = outputUri
        outputUri = null
        val file = outputFile
        outputFile = null
        finishing = false
        slowWindows = 0
        // Restore a fresh full-HD locked preview immediately. File publication
        // is independent of the Camera2 capture callbacks.
        if (hadRecorder && !closing) device?.let { configureSession(it) }
        Thread({
            val published = if (valid && uri != null) {
                runCatching {
                    if (file != null) {
                        val destination = context.contentResolver.openOutputStream(uri, "w") ?: error("Cannot save video")
                        destination.use { out -> file.inputStream().use { it.copyTo(out) } }
                    }
                    context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
                    file?.delete()
                    uri
                }.onFailure { Log.e(TAG, "Failed to publish video; cache file=${file?.absolutePath}", it) }.getOrNull()
            } else {
                if (uri != null) runCatching { context.contentResolver.delete(uri, null, null) }
                file?.delete()
                null
            }
            val message = when {
                published != null -> warning
                warning != null -> warning.replace("Partial video saved.", "No valid video was saved.")
                else -> "Recording did not contain a valid video"
            }
            main.post { listener.onFinished(published, message) }
        }, "bitCameraPublishVideo").start()
    }

    private fun notifyError(message: String) { main.post { listener.onError(message) } }
    private fun fail(message: String) { if (!closing) { notifyError(message); close() } }

    fun close(onClosed: (() -> Unit)? = null) {
        synchronized(closeCallbacks) {
            if (closed) { onClosed?.let { callback -> main.post { callback() } }; return }
            if (onClosed != null) closeCallbacks.add(onClosed)
            if (closing) return
            closing = true
        }
        main.post { view.holder.removeCallback(surfaceCallback) }
        worker.post {
            if (recording || recorder != null || outputUri != null) finishRecording(null)
            ready = false
            runCatching { session?.close() }; session = null
            runCatching { device?.close() }; device = null
            runCatching { encoderSurface?.release() }; encoderSurface = null
            previewSurface = null
            val callbacks = synchronized(closeCallbacks) {
                closed = true
                closeCallbacks.toList().also { closeCallbacks.clear() }
            }
            callbacks.forEach { callback -> main.post { callback() } }
            thread.quitSafely()
        }
    }
}
