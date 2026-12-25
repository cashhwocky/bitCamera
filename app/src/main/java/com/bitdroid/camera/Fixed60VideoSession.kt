package com.bitdroid.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Rect
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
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
import android.media.MediaMuxer
import android.net.Uri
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
import android.view.PixelCopy
import java.io.File
import java.util.concurrent.Executor
import kotlin.math.*

/**
 * One continuously running, full-resolution Camera2 stream at fixed 60fps.
 * FrameRelay60 feeds the display and the hardware encoder from that one stream.
 * No camera reconfiguration or second HAL output is added when recording starts.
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
    private var relay: FrameRelay60? = null
    private var relaySlowWindows = 0
    private var recorder: Direct60Recorder? = null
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
    private var sensorRate = 0
    private var relayRate = 0
    private var previewSlowWindows = 0
    private var manualAttempted = false
    private var manualActive = false
    private var manualSince = 0L
    private var manualExposureNs = 0L
    private var manualIso = 0
    private var lastAeExposure = 0L
    private var lastAeIso = 0
    private var lastFrameDuration = 0L
    private var luminanceTarget = .44
    private var firstMetering = true
    private var meteringInFlight = false
    private var lastMeteringAt = 0L
    private val framePeriodNs = 16_666_667L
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
    private val manualSupported = characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
        ?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true &&
        characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES)?.contains(CaptureRequest.CONTROL_AE_MODE_OFF) == true
    private val exposureTimes = characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
    private val isoRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
    private val inputSize = if (recordSize.width >= 1920 && recordSize.height >= 1080) recordSize else PREVIEW_SIZE
    private val minStreamNs = runCatching {
        characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputMinFrameDuration(SurfaceTexture::class.java, inputSize) ?: 0L
    }.getOrDefault(0L)
    private val fixedRateAdvertised = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.any {
        it.lower == 60 && it.upper == 60
    } == true

    private val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {}
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            if (closing || width != PREVIEW_SIZE.height || height != PREVIEW_SIZE.width) return
            val surface = holder.surface
            worker.post {
                if (!closing && !opening && device == null && surface.isValid) {
                    opening = true
                    val bridge = FrameRelay60(surface, width, height, inputSize, sensorOrientation, front,
                        onReady = { cameraInput ->
                            worker.post {
                                if (!closing) {
                                    previewSurface = cameraInput
                                    worker.postDelayed({ openCamera() }, 180)
                                }
                            }
                        },
                        onError = { message ->
                            worker.post {
                                if (!closing) {
                                    if (recorder != null) finishRecording(message)
                                    fail(message)
                                }
                            }
                        },
                        onEncodedRate = { fps ->
                            worker.post {
                                relayRate = fps
                                if (recording && !paused && !finishing && SystemClock.elapsedRealtime() - startedAt > 1000 &&
                                    SystemClock.elapsedRealtime() - manualSince > 2500) {
                                    relaySlowWindows = if (fps < 57) relaySlowWindows + 1 else 0
                                    // Give fixed sensor-duration recovery a chance first
                                    // when actual camera cadence is also low.
                                    if (relaySlowWindows >= 3 && (sensorRate >= 57 || manualAttempted || !manualSupported)) {
                                        finishRecording(cadenceMessage("60 fps encoder relay dropped"))
                                    }
                                }
                            }
                        })
                    relay = bridge
                    bridge.open()
                }
            }
        }
        override fun surfaceDestroyed(holder: SurfaceHolder) {
            if (!closing) close()
        }
    }

    fun open() {
        Log.i(TAG, "Fixed60 camera=$cameraId stream=$inputSize minFrameNs=$minStreamNs manualSensor=$manualSupported")
        if (!fixedRateAdvertised) {
            notifyError("This lens does not advertise fixed 60 fps. Select 30 fps explicitly.")
            close()
            return
        }
        // The actual camera output buffer is Full HD even when the display/view is smaller.
        view.holder.setFixedSize(PREVIEW_SIZE.height, PREVIEW_SIZE.width)
        view.holder.addCallback(surfaceCallback)
        worker.postDelayed({
            if (!everReady && !closing) fail("Fixed 60 fps session did not produce a 1080p preview.")
        }, 8000)
        val holder = view.holder
        val frame = holder.surfaceFrame
        if (holder.surface.isValid && frame.width() == PREVIEW_SIZE.height &&
            frame.height() == PREVIEW_SIZE.width) {
            surfaceCallback.surfaceChanged(holder, 0, frame.width(), frame.height())
        }
    }

    private fun prepareRealRecorder(sound: Boolean, size: Size, uri: Uri) {
        var muxer: MediaMuxer? = null
        try {
            // Prefer a seekable MediaStore FD. A cache file avoids vendor
            // descriptor/muxer quirks if the first constructor is rejected.
            try {
                val fd = context.contentResolver.openFileDescriptor(uri, "rwt") ?: error("Cannot open MP4 output")
                outputFd = fd
                muxer = MediaMuxer(fd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            } catch (e: Exception) {
                Log.w(TAG, "Direct MediaStore MP4 output failed; using cache", e)
                runCatching { outputFd?.close() }; outputFd = null
                val file = File.createTempFile("bitcam_direct60_", ".mp4", context.cacheDir)
                outputFile = file
                muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            }
            val output = muxer ?: error("MP4 muxer unavailable")
            val direct = Direct60Recorder.prepare(size, sound, 0, output) { warning ->
                worker.post { if (recorder != null) finishRecording(warning) }
            }
            recorder = direct
            // Ownership transferred to Direct60Recorder; it finalizes MP4.
            muxer = null
        } finally {
            runCatching { muxer?.release() }
        }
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

    private fun configureSession(cam: CameraDevice) {
        val live = previewSurface ?: return fail("Full HD camera input unavailable")
        val generation = ++sessionGeneration
        ready = false
        rateFirst = 0L; rateLast = 0L; rateFrames = 0
        runCatching { session?.stopRepeating() }
        runCatching { session?.close() }
        session = null
        fun rejected(message: String) {
            if (!closing && generation == sessionGeneration) fail(message)
        }
        try {
            val callback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(configured: CameraCaptureSession) {
                    if (closing || generation != sessionGeneration) { configured.close(); return }
                    session = configured
                    try {
                        submitRepeating()
                    } catch (e: Exception) { rejected("Fixed 60 fps preview start failed: ${e.message}") }
                }
                override fun onConfigureFailed(failed: CameraCaptureSession) {
                    failed.close()
                    rejected("Camera rejected the single-stream fixed 60 fps session")
                }
            }
            val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                listOf(OutputConfiguration(live)), executor, callback)
            val sessionParams = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, LOCKED_FPS)
                set(CaptureRequest.CONTROL_CAPTURE_INTENT, CaptureRequest.CONTROL_CAPTURE_INTENT_VIDEO_RECORD)
                if (hasVideoStabilizationOff()) set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                fastProcessing(this)
            }.build()
            config.setSessionParameters(sessionParams)
            cam.createCaptureSession(config)
            worker.postDelayed({
                if (!closing && generation == sessionGeneration && !ready) rejected("Fixed 60 fps preview session timed out")
            }, 6500)
        } catch (e: Exception) {
            Log.e(TAG, "Fixed60 session setup rejected", e)
            rejected("Could not configure fixed 60 fps session: ${e.message}")
        }
    }

    private fun hasVideoStabilizationOff(): Boolean =
        characteristics.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
            ?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF) == true

    private fun fastProcessing(builder: CaptureRequest.Builder) {
        // Avoid vendor high-quality processing paths that can constrain frame rate.
        fun mode(key: CaptureRequest.Key<Int>, choices: CameraCharacteristics.Key<IntArray>, fast: Int) {
            if (characteristics.get(choices)?.contains(fast) == true &&
                characteristics.availableCaptureRequestKeys.contains(key)) builder.set(key, fast)
        }
        mode(CaptureRequest.NOISE_REDUCTION_MODE, CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
        mode(CaptureRequest.EDGE_MODE, CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES, CaptureRequest.EDGE_MODE_FAST)
        mode(CaptureRequest.HOT_PIXEL_MODE, CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES, CaptureRequest.HOT_PIXEL_MODE_FAST)
        mode(CaptureRequest.SHADING_MODE, CameraCharacteristics.SHADING_AVAILABLE_MODES, CaptureRequest.SHADING_MODE_FAST)
        mode(CaptureRequest.TONEMAP_MODE, CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES, CaptureRequest.TONEMAP_MODE_FAST)
        mode(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES, CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_FAST)
    }

    private fun cadenceMessage(prefix: String): String {
        val frameMs = if (lastFrameDuration > 0) String.format(java.util.Locale.US,"%.1fms",lastFrameDuration / 1_000_000.0) else "unknown"
        val codec = recorder?.codecName ?: "not recording"
        val minMs = if (minStreamNs > 0) String.format(java.util.Locale.US,"%.1fms",minStreamNs / 1_000_000.0) else "unknown"
        val details = "Camera ${sensorRate}fps, relay ${relayRate}fps, sensor $frameMs, stream min $minMs, codec $codec, ${if (manualActive) "manual 60" else "AE 60"}."
        Log.w(TAG, "$prefix. $details")
        return "$prefix. $details Partial video saved."
    }

    private fun tryManualCadence(): Boolean {
        if (manualAttempted || !manualSupported) return false
        val exp = exposureTimes ?: return false
        val iso = isoRange ?: return false
        manualAttempted = true
        // When the result duration is already 16.7ms, missing output frames
        // are more likely to be pipeline backpressure than slow exposure.
        if (lastFrameDuration in 1L..18_000_000L) {
            Log.w(TAG, "Sensor reports a 60fps duration; manual exposure cannot fix downstream backpressure")
            return false
        }
        val upper = min(exp.upper, 15_500_000L)
        if (exp.lower > upper) return false
        val previousExposure = lastAeExposure.takeIf { it > 0 } ?: 10_000_000L
        val previousIso = lastAeIso.takeIf { it > 0 } ?: iso.lower
        manualExposureNs = previousExposure.coerceIn(exp.lower, upper)
        manualIso = (previousIso.toDouble() * previousExposure / manualExposureNs).roundToInt().coerceIn(iso.lower,iso.upper)
        manualActive = true
        manualSince = SystemClock.elapsedRealtime()
        firstMetering = true
        slowWindows = 0; relaySlowWindows = 0; previewSlowWindows = 0
        rateFirst = 0L; rateLast = 0L; rateFrames = 0
        return try {
            submitRepeating()
            Log.i(TAG,"AE ignored 60fps; explicitly requested SENSOR_FRAME_DURATION=$framePeriodNs, exposure=$manualExposureNs ISO=$manualIso")
            true
        } catch (e: Exception) {
            manualActive = false
            Log.w(TAG,"Fixed sensor duration rejected",e)
            runCatching { submitRepeating() }
            false
        }
    }

    // Meter a tiny copy of the already-rendered preview asynchronously, not a
    // second Camera2 stream, so manual 60fps exposure can follow scene changes.
    private fun meterManualExposure() {
        val now = SystemClock.elapsedRealtime()
        if (!manualActive || meteringInFlight || now - lastMeteringAt < 500L || closing || !view.holder.surface.isValid) return
        lastMeteringAt = now
        val bitmap = Bitmap.createBitmap(24,24,Bitmap.Config.ARGB_8888)
        meteringInFlight = true
        try {
            PixelCopy.request(view,bitmap,{ result ->
                meteringInFlight = false
                try {
                    if (result != PixelCopy.SUCCESS || !manualActive || closing) return@request
                    val pixels = IntArray(24*24)
                    bitmap.getPixels(pixels,0,24,0,0,24,24)
                    var sum = 0.0
                    for (pixel in pixels) {
                        sum += (((pixel shr 16) and 255) * .2126 + ((pixel shr 8) and 255) * .7152 + (pixel and 255) * .0722) / 255.0
                    }
                    val mean = (sum/pixels.size).coerceAtLeast(.035)
                    if (firstMetering) {
                        luminanceTarget = mean.coerceIn(.36,.55)
                        firstMetering = false
                    }
                    val target = (luminanceTarget * 2.0.pow(exposure * exposureStep / 2.0)).coerceIn(.20,.78)
                    if (abs(mean - target) < .035) return@request
                    val exp = exposureTimes ?: return@request
                    val iso = isoRange ?: return@request
                    val factor = (target/mean).pow(1.45).coerceIn(.68,1.48)
                    val previousProduct = manualExposureNs.toDouble() * manualIso
                    val product = previousProduct * factor
                    val upper = min(exp.upper,15_500_000L)
                    val shutter = (product / manualIso).roundToLong().coerceIn(exp.lower,upper)
                    val sensitivity = (product / shutter).roundToInt().coerceIn(iso.lower,iso.upper)
                    if (abs(shutter - manualExposureNs) > 100_000L || abs(sensitivity - manualIso) >= 5) {
                        manualExposureNs = shutter; manualIso = sensitivity
                        runCatching { submitRepeating() }.onFailure { Log.w(TAG,"Manual meter request rejected",it) }
                    }
                } finally { bitmap.recycle() }
            },worker)
        } catch (e: Exception) {
            bitmap.recycle(); meteringInFlight = false
            Log.w(TAG,"Manual exposure preview metering unavailable",e)
        }
    }

    private fun request(triggerFocus: Boolean = false): CaptureRequest {
        val cam = device ?: error("Camera closed")
        return cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            addTarget(previewSurface ?: error("Preview closed"))
            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            set(CaptureRequest.CONTROL_CAPTURE_INTENT, CaptureRequest.CONTROL_CAPTURE_INTENT_VIDEO_RECORD)
            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, LOCKED_FPS)
            if (manualActive) {
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                set(CaptureRequest.SENSOR_FRAME_DURATION, framePeriodNs)
                set(CaptureRequest.SENSOR_EXPOSURE_TIME, manualExposureNs)
                set(CaptureRequest.SENSOR_SENSITIVITY, manualIso)
            } else set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            fastProcessing(this)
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
            if (!manualActive && exposureRange.lower != exposureRange.upper) set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, exposure.coerceIn(exposureRange.lower, exposureRange.upper))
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

    private fun submitRepeating() {
        session?.setRepeatingRequest(request(), captureCallback, worker)
            ?: error("Session unavailable")
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            if (session !== this@Fixed60VideoSession.session || closing) return
            val time = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            lastFrameDuration = result.get(CaptureResult.SENSOR_FRAME_DURATION) ?: lastFrameDuration
            if (!manualActive) {
                lastAeExposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: lastAeExposure
                lastAeIso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: lastAeIso
            } else meterManualExposure()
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
            sensorRate = fps
            val actual = result.get(CaptureResult.CONTROL_AE_TARGET_FPS_RANGE)
            Log.i(TAG, "Fixed60 sensor=${fps}fps frameDuration=$lastFrameDuration exposure=$lastAeExposure ISO=$lastAeIso requested=${request.get(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE)} applied=$actual recording=$recording")
            main.post { if (!closing) listener.onSensorRate(fps) }
            if (!recording) {
                previewSlowWindows = if (fps < 57) previewSlowWindows + 1 else 0
                if (previewSlowWindows >= 2 && !manualAttempted && manualSupported) tryManualCadence()
            } else if (!paused && !finishing && SystemClock.elapsedRealtime() - startedAt > 1000 &&
                SystemClock.elapsedRealtime() - manualSince > 2500) {
                slowWindows = if (fps < 57) slowWindows + 1 else 0
                if (slowWindows >= 2) {
                    if (!tryManualCadence()) worker.post { if (recording && !finishing) finishRecording(cadenceMessage("Fixed 60 fps sensor limit")) }
                }
            }
        }
    }

    private fun changeRequest() {
        if (ready && !closing && !finishing) runCatching { submitRepeating() }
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
                    session?.capture(request(true), captureCallback, worker)
                    submitRepeating()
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
                if (device == null) error("Camera unavailable")
                val bridge = relay ?: error("Camera GL relay unavailable")
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, "bitCamera_60_${System.currentTimeMillis()}.mp4")
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/bitCamera")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    ?: error("Could not allocate output file")
                outputUri = uri
                // Keep camera session and its one output untouched. Attach only
                // the encoder's EGL destination to the already-running relay.
                val degrees = orientationHint(rotation)
                val outputSize = if (degrees % 180 == 90) Size(recordSize.height, recordSize.width) else recordSize
                prepareRealRecorder(sound, outputSize, uri)
                val direct = recorder ?: error("Hardware encoder unavailable")
                direct.start()
                captureStarted = true
                bridge.attachEncoder(direct.surface, outputSize, degrees) { error ->
                    worker.post attached@{
                        if (closing || recorder !== direct) return@attached
                        if (error != null) {
                            finishRecording(error)
                        } else {
                            recording = true
                            paused = false
                            slowWindows = 0; relaySlowWindows = 0; relayRate = 0
                            rateFirst = 0L; rateLast = 0L; rateFrames = 0
                            startedAt = SystemClock.elapsedRealtime()
                            lastFrameWallTime = startedAt
                            activeSince = startedAt
                            elapsedBeforePause = 0L
                            main.post { if (!closing) listener.onRecordingStarted() }
                            worker.post(timer)
                        }
                    }
                }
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
                    relay?.setEncoding(true)
                    relaySlowWindows = 0
                    activeSince = SystemClock.elapsedRealtime()
                    slowWindows = 0
                    rateFirst = 0L; rateLast = 0L; rateFrames = 0
                } else {
                    relay?.setEncoding(false)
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
        // Detach the encoder's EGL producer before signaling codec EOS.
        // The camera stream and preview remain active at the same cadence.
        relay?.detachEncoder()
        var valid = false
        val mr = recorder
        if (captureStarted && mr != null) {
            valid = runCatching { mr.stop() }.onFailure { Log.w(TAG, "Recorder stop failed", it) }.getOrDefault(false)
        }
        if (!captureStarted) runCatching { mr?.release() }
        recorder = null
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
        // The original full-HD preview is still running. Publish independently.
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
                relay?.close(); relay = null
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
