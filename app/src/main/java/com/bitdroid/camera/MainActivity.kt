package com.bitdroid.camera

import android.Manifest
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.app.Dialog
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaRecorder
import android.util.Range
import android.util.Log
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Size
import android.view.*
import android.view.animation.DecelerateInterpolator
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.camera.core.*
import androidx.camera.core.Camera
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.*
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.*

class MainActivity : ComponentActivity() {
    private val accent = 0xffc4d9ff.toInt()
    private val coral = 0xffff766b.toInt()
    private val ink = Color.BLACK
    private val surface = 0xff202124.toInt()
    private val muted = 0xffc0c4cc.toInt()
    private val prefs by lazy { getSharedPreferences("camera", 0) }
    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var root: LinearLayout
    private lateinit var stage: FrameLayout
    private lateinit var finderSlot: FrameLayout
    private lateinit var topBar: LinearLayout
    private lateinit var bottomDeck: LinearLayout
    private lateinit var fpsControl: TextView
    private lateinit var finderHost: FinderHost
    private lateinit var finder: FrameLayout
    private lateinit var preview: PreviewView
    private lateinit var notice: TextView
    private lateinit var recordingHud: TextView
    private lateinit var recordingDot: View
    private lateinit var hud: LinearLayout
    private lateinit var zoomStrip: ZoomStrip
    private lateinit var ruler: LinearLayout
    private lateinit var zoomReadout: TextView
    private lateinit var zoomSlider: SeekBar
    private lateinit var shutter: CaptureButton
    private lateinit var sideControl: IconControl
    private lateinit var gallery: FrameLayout
    private lateinit var galleryImage: ImageView
    private lateinit var modeRow: LinearLayout
    private lateinit var flashControl: TextView
    private lateinit var optionControl: TextView
    private lateinit var secondaryControl: TextView
    private lateinit var settingsControl: IconControl
    private lateinit var exposureControl: IconControl
    private var quickPopup: PopupWindow? = null
    private lateinit var focus: FocusIndicator
    private lateinit var shade: View
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var capture: ImageCapture? = null
    private var video: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var strictSession: Fixed60VideoSession? = null
    private var strictSurface: SurfaceView? = null
    private var strictRecording = false
    private val hasCameraSession get() = camera != null || (strictSession?.isReady == true && !binding)
    private var recordingStarting = false
    private var recordingStopping = false
    private var paused = false
    private var busy = false
    private var binding = false
    private var front = false
    private var mode = "Photo"
    private var last: Uri? = null
    private var exposure = 0f
    private var minZoom = 1f
    private var maxZoom = 1f
    private var requestedZoom = 1f
    private var actualZoom = 1f
    private var torch = false
    private var activeQuality = Quality.FHD
    private var activeFps = Range(30, 30)
    private var videoAspect = 16f / 9f
    private data class VideoPlan(
        val quality: Quality,
        val fps: Range<Int>,
        val autoFps: Boolean,
        val implementation: PreviewView.ImplementationMode,
        val syncPreviewCadence: Boolean = false,
        val lockHardwareCadence: Boolean = false
    )
    private var videoPlans = emptyList<VideoPlan>()
    private var nextVideoPlan = 0
    private var activeVideoPlan: VideoPlan? = null
    private var previousPreviewLit = false
    private var sensorFps: Int? = null
    private var slowSensorWindows = 0
    private var cadenceRetried = false
    private var recordStartGeneration = 0
    private var targetRotation = Surface.ROTATION_0
    private var orientationListener: OrientationEventListener? = null
    private var dotAnimation: ValueAnimator? = null
    private var bindGeneration = 0
    private var zoomGeneration = 0
    private var captureGeneration = 0
    private val closeRuler = Runnable {
        if (::ruler.isInitialized) ruler.animate().alpha(0f).translationY(dp(8).toFloat()).setDuration(180)
            .withEndAction { ruler.visibility = View.GONE }.start()
    }
    private val activeRecording get() = recording != null || strictRecording || recordingStarting || recordingStopping
    private val locked get() = busy || binding || activeRecording
    private fun dp(n: Int) = (n * resources.displayMetrics.density + .5f).toInt()
    private fun bg(color: Int, radius: Int = 20, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat()
        stroke?.let { setStroke(dp(1), it) }
    }
    private fun ripple(color: Int, radius: Int = 20, stroke: Int? = null) =
        RippleDrawable(ColorStateList.valueOf(0x28ffffff), bg(color, radius, stroke), bg(Color.WHITE, radius))
    private fun label(value: String, size: Float = 14f, color: Int = Color.WHITE) = TextView(this).apply {
        text = value; textSize = size; setTextColor(color); gravity = Gravity.CENTER
        includeFontPadding = false
        setForceDarkAllowed(false)
    }
    private fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    private fun haptic() { if (prefs.getBoolean("haptics", true)) root.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
    private fun chip(value: String, action: () -> Unit) = label(value, 13f).apply {
        setPadding(dp(12), 0, dp(12), 0); minHeight = dp(40); background = ripple(surface, 14)
        setOnClickListener { action() }
    }
    private fun qualityName(q: Quality) = when(q) {
        Quality.UHD -> "4K"; Quality.FHD -> "1080p"; Quality.HD -> "720p"; Quality.SD -> "480p"; else -> "Auto"
    }
    private fun wantedFps() = if (prefs.getInt("fps", 30) == 60) 60 else 30
    private fun fpsLabel(range: Range<Int>) =
        if (range.lower == range.upper) "${range.upper} fps" else "${range.lower}–${range.upper}"
    private fun wantedQuality() = when(prefs.getInt("quality", 0)) {
        1 -> Quality.HD; 2 -> Quality.SD; 3 -> Quality.UHD; else -> Quality.FHD
    }
    private fun lastUri(uri: Uri?) {
        if (uri == null || uri == Uri.EMPTY) return
        last = uri
        prefs.edit().putString("last", uri.toString()).apply()
        updateThumbnail()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.setForceDarkAllowed(false)
        window.statusBarColor = ink
        window.navigationBarColor = ink
        window.isNavigationBarContrastEnforced = false
        window.isStatusBarContrastEnforced = false
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_FULLSCREEN)
        applyBrightness()
        last = prefs.getString("last", null)?.let(Uri::parse)
        mode = if (intent.action == MediaStore.INTENT_ACTION_VIDEO_CAMERA) "Video" else "Photo"
        activeQuality = wantedQuality()
        screen()
        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == OrientationEventListener.ORIENTATION_UNKNOWN) return
                val rotation = when (orientation) {
                    in 45..134 -> Surface.ROTATION_270
                    in 135..224 -> Surface.ROTATION_180
                    in 225..314 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
                if (targetRotation != rotation && !activeRecording) {
                    targetRotation = rotation
                    capture?.targetRotation = rotation
                    video?.targetRotation = rotation
                }
            }
        }.also { if (it.canDetectOrientation()) it.enable() }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        else start()
    }

    private fun applyBrightness() {
        window.attributes = window.attributes.apply { screenBrightness = if (prefs.getBoolean("bright", true)) 1f else -1f }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        when (requestCode) {
            1 -> if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) start() else showNotice("Camera permission is required")
            2 -> if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) record()
                else { toast("Microphone denied. Recording without sound."); record(silent = true) }
        }
    }

    // Keep the actual camera surface at the capture aspect ratio. The surrounding
    // space is the same pure-black background as the controls, rather than a card.
    private fun finderAspect() = if (mode == "Video") videoAspect else if (prefs.getInt("ratio", 0) == 1) 16f / 9f else 4f / 3f

    private inner class FinderHost : FrameLayout(this@MainActivity) {
        override fun onMeasure(widthSpec: Int, heightSpec: Int) {
            super.onMeasure(widthSpec, heightSpec)
            val child = getChildAt(0) ?: return
            val ratio = finderAspect()
            val w = min(measuredWidth, (measuredHeight / ratio).roundToInt()).coerceAtLeast(0)
            val h = min(measuredHeight, (w * ratio).roundToInt()).coerceAtLeast(0)
            child.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
        }
    }

    private fun screen() {
        quickPopup?.dismiss()
        root = column().apply {
            setBackgroundColor(ink); setForceDarkAllowed(false)
            setPadding(0, 0, 0, dp(2))
        }
        stage = FrameLayout(this).apply { setBackgroundColor(ink); setForceDarkAllowed(false) }
        stage.addView(root, FrameLayout.LayoutParams(-1, -1))
        setContentView(stage)
        val top = row().apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(10), 0, dp(10), 0) }
        topBar = top
        root.addView(top, LinearLayout.LayoutParams(-1, dp(44)))
        // Flash and timer/sound are now in a compact popover rather than large permanent buttons.
        flashControl = chip("Flash off") { if (!binding && !busy) changeFlash() }
        secondaryControl = chip("Timer off") {
            if (!locked) {
                quickPopup?.dismiss()
                if (mode == "Video") {
                    prefs.edit().putBoolean("audio", !prefs.getBoolean("audio", true)).apply()
                    updateTop()
                } else choose("Timer", "timer", arrayOf("Off", "2 seconds", "5 seconds", "10 seconds"))
                haptic()
            }
        }
        val quick = IconControl("quick", "Quick camera controls") { showQuickControls(top.getChildAt(0)) }.apply {
            background = ripple(Color.TRANSPARENT, 22)
        }
        top.addView(quick, LinearLayout.LayoutParams(dp(48), dp(44)))
        optionControl = label("4:3", 12f, muted).apply {
            background = ripple(Color.TRANSPARENT, 18)
            setOnClickListener { if (!busy && !activeRecording) { if (mode == "Video") selectVideoQuality() else if (!binding) choose("Aspect ratio", "ratio", arrayOf("4:3", "16:9")) } }
        }
        top.addView(optionControl, LinearLayout.LayoutParams(dp(66), dp(40)))
        fpsControl = label("30 fps", 12f, muted).apply {
            background = ripple(Color.TRANSPARENT, 18)
            setOnClickListener { if (!busy && !activeRecording && mode == "Video") selectVideoFps() }
        }
        top.addView(fpsControl, LinearLayout.LayoutParams(dp(63), dp(40)))
        top.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        exposureControl = IconControl("exposure", "Exposure compensation") { if (!binding) showExposure() }.apply {
            background = ripple(Color.TRANSPARENT, 22)
        }
        top.addView(exposureControl, LinearLayout.LayoutParams(dp(42), dp(44)))
        settingsControl = IconControl("settings", "Camera settings") { if (!locked) settings() }.apply {
            background = ripple(Color.TRANSPARENT, 22)
        }
        top.addView(settingsControl, LinearLayout.LayoutParams(dp(42), dp(44)))

        finderHost = FinderHost().apply { setBackgroundColor(ink); setForceDarkAllowed(false) }
        finderSlot = FrameLayout(this).apply { setForceDarkAllowed(false) }
        root.addView(finderSlot, LinearLayout.LayoutParams(-1, 0, 1f))
        finderSlot.addView(finderHost, FrameLayout.LayoutParams(-1, -1))
        finder = FrameLayout(this).apply { setBackgroundColor(ink); setForceDarkAllowed(false) }
        finderHost.addView(finder, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        preview = PreviewView(this).apply {
            implementationMode = if (prefs.getBoolean("compat", true)) PreviewView.ImplementationMode.COMPATIBLE else PreviewView.ImplementationMode.PERFORMANCE
            scaleType = PreviewView.ScaleType.FILL_CENTER
            setForceDarkAllowed(false)
        }
        finder.addView(preview, FrameLayout.LayoutParams(-1, -1))
        if (prefs.getBoolean("grid", false)) finder.addView(object : View(this) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x55ffffff; strokeWidth = dp(1).toFloat() }
            override fun onDraw(c: Canvas) {
                val ratio = finderAspect()
                val w = min(width.toFloat(), height / ratio)
                val h = min(height.toFloat(), width * ratio)
                val l = (width - w) / 2; val t = (height - h) / 2
                for(i in 1..2) {
                    c.drawLine(l+w*i/3, t, l+w*i/3, t+h, paint)
                    c.drawLine(l, t+h*i/3, l+w, t+h*i/3, paint)
                }
            }
        }, FrameLayout.LayoutParams(-1, -1))

        focus = FocusIndicator().apply { visibility = View.GONE }
        finder.addView(focus, FrameLayout.LayoutParams(dp(76), dp(76)))
        shade = View(this).apply { setBackgroundColor(Color.BLACK); alpha = 0f; isClickable = false }
        finder.addView(shade, FrameLayout.LayoutParams(-1, -1))

        notice = label("Starting camera", 13f).apply {
            background = bg(0xd91a2023.toInt(), 12); setPadding(dp(12), dp(9), dp(12), dp(9))
        }
        finder.addView(notice, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(14) })
        recordingDot = View(this).apply { background = bg(coral, 9) }
        recordingHud = label("00:00", 16f).apply { typeface = Typeface.MONOSPACE }
        hud = row().apply {
            background = bg(0xe61a2023.toInt(), 18); setPadding(dp(12), dp(9), dp(12), dp(9)); visibility = View.GONE
            addView(recordingDot, LinearLayout.LayoutParams(dp(8), dp(8)).apply { rightMargin = dp(8) })
            addView(recordingHud)
        }
        finder.addView(hud, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(14) })

        zoomStrip = ZoomStrip()
        // A dedicated compact lens row, separate from the image.
        bottomDeck = column().apply { setForceDarkAllowed(false) }
        root.addView(bottomDeck, LinearLayout.LayoutParams(-1, -2))
        val zoomRow = row().apply { gravity = Gravity.CENTER }
        bottomDeck.addView(zoomRow, LinearLayout.LayoutParams(-1, dp(44)))
        zoomRow.addView(zoomStrip, LinearLayout.LayoutParams(dp(164), dp(40)))
        ruler = column().apply {
            background = bg(0xed17191d.toInt(), 16); setPadding(dp(14), dp(8), dp(14), dp(2)); gravity = Gravity.CENTER
            setForceDarkAllowed(false)
            visibility = View.GONE; alpha = 0f
        }
        zoomReadout = label("1×", 18f, accent).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
        ruler.addView(zoomReadout, LinearLayout.LayoutParams(-1, dp(27)))
        zoomSlider = SeekBar(this).apply {
            max = 1000; progressTintList = ColorStateList.valueOf(accent); thumbTintList = ColorStateList.valueOf(accent)
            progressBackgroundTintList = ColorStateList.valueOf(0xff596366.toInt()); contentDescription = "Continuous zoom"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(s: SeekBar) { handler.removeCallbacks(closeRuler); ruler.animate().cancel() }
                override fun onStopTrackingTouch(s: SeekBar) { scheduleRulerClose() }
                override fun onProgressChanged(s: SeekBar, n: Int, fromUser: Boolean) { if (fromUser) setZoom(zoomAt(n / 1000f)) }
            })
        }
        ruler.addView(zoomSlider, LinearLayout.LayoutParams(-1, dp(40)))
        finder.addView(ruler, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
            leftMargin = dp(32); rightMargin = dp(32); bottomMargin = dp(10)
        })
        configurePreviewGestures()

        val controls = row().apply { gravity = Gravity.CENTER; setPadding(dp(30), 0, dp(30), 0) }
        bottomDeck.addView(controls, LinearLayout.LayoutParams(-1, dp(84)))
        // The camera switch and gallery share the same optical weight and sit on either side of capture.
        sideControl = IconControl("switch", "Switch camera") { if (activeRecording) togglePause() else switchCamera() }.apply {
            background = ripple(0xff17191c.toInt(), 28, 0xff555960.toInt())
        }
        controls.addView(FrameLayout(this).apply { addView(sideControl, FrameLayout.LayoutParams(dp(46), dp(46), Gravity.CENTER)) }, LinearLayout.LayoutParams(0, -1, 1f))
        shutter = CaptureButton().apply { setOnClickListener { if (mode == "Video") record() else take() } }
        controls.addView(shutter, LinearLayout.LayoutParams(dp(78), dp(78)))
        gallery = FrameLayout(this).apply {
            background = ripple(0xff17191c.toInt(), 28, 0xff555960.toInt()); clipToOutline = true
            setForceDarkAllowed(false); contentDescription = "Open last capture"; setOnClickListener { if (!activeRecording) openLast() }
        }
        val galleryIcon = IconControl("gallery", "Open last capture") { if (!activeRecording) openLast() }.apply { background = null }
        gallery.addView(galleryIcon, FrameLayout.LayoutParams(-1, -1))
        galleryImage = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; visibility = View.GONE; setForceDarkAllowed(false) }
        gallery.addView(galleryImage, FrameLayout.LayoutParams(-1, -1))
        controls.addView(FrameLayout(this).apply { addView(gallery, FrameLayout.LayoutParams(dp(46), dp(46), Gravity.CENTER)) }, LinearLayout.LayoutParams(0, -1, 1f))

        modeRow = row().apply { gravity = Gravity.CENTER; setPadding(dp(16), 0, dp(16), 0) }
        bottomDeck.addView(modeRow, LinearLayout.LayoutParams(-1, dp(44)))
        for (name in listOf("Photo", "Video", "Detail")) {
            val item = label(name, 13f).apply {
                setPadding(0, dp(3), 0, dp(3))
                setOnClickListener { changeMode(name) }
            }
            modeRow.addView(item, LinearLayout.LayoutParams(dp(86), -1))
        }
        applyFinderLayout()
        updateTop()
        updateModes(false)
        updateZoomUi()
        updateCaptureUi()
        updateThumbnail()
    }

    // Video gets the entire screen as its measuring area. Controls remain in the
    // same positions but overlay the matching 16:9 image rather than shrinking it.
    private fun applyFinderLayout() {
        val movie = mode == "Video"
        val target: FrameLayout = if (movie) stage else finderSlot
        if (finderHost.parent !== target) {
            (finderHost.parent as? ViewGroup)?.removeView(finderHost)
            target.addView(finderHost, 0, FrameLayout.LayoutParams(-1, -1))
        }
        val params = finder.layoutParams as FrameLayout.LayoutParams
        params.gravity = if (movie) Gravity.TOP or Gravity.CENTER_HORIZONTAL else Gravity.CENTER
        finder.layoutParams = params
        preview.scaleType = if (movie) PreviewView.ScaleType.FIT_CENTER else PreviewView.ScaleType.FILL_CENTER
        root.setBackgroundColor(if (movie) Color.TRANSPARENT else ink)
        topBar.background = if (movie) GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xb5000000.toInt(), 0x22000000)) else null
        bottomDeck.background = if (movie) GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x00000000, 0x82000000.toInt(), 0xff000000.toInt())) else null
        fpsControl.visibility = if (movie) View.VISIBLE else View.GONE
        val rulerParams = ruler.layoutParams as FrameLayout.LayoutParams
        rulerParams.bottomMargin = dp(if (movie) 136 else 10)
        ruler.layoutParams = rulerParams
        // Keep the recording indicator under the transparent top bar.
        val hudParams = hud.layoutParams as FrameLayout.LayoutParams
        hudParams.topMargin = dp(if (movie) 53 else 14)
        hud.layoutParams = hudParams
        val noticeParams = notice.layoutParams as FrameLayout.LayoutParams
        noticeParams.topMargin = dp(if (movie) 53 else 14)
        notice.layoutParams = noticeParams
        finderHost.requestLayout()
    }

    private fun showQuickControls(anchor: View) {
        quickPopup?.dismiss()
        val menu = column().apply {
            setPadding(dp(6), dp(6), dp(6), dp(6))
            setBackgroundColor(surface); setForceDarkAllowed(false)
        }
        listOf(flashControl, secondaryControl).forEach { control ->
            (control.parent as? android.view.ViewGroup)?.removeView(control)
            control.background = ripple(Color.TRANSPARENT, 12)
            control.gravity = Gravity.CENTER_VERTICAL or Gravity.START
            control.setPadding(dp(15), 0, dp(15), 0)
            menu.addView(control, LinearLayout.LayoutParams(-1, dp(46)))
        }
        val popup = PopupWindow(menu, dp(178), -2, true).apply {
            setBackgroundDrawable(bg(surface, 16)); elevation = dp(8).toFloat()
            isOutsideTouchable = true
        }
        quickPopup = popup
        updateTop()
        popup.showAsDropDown(anchor, 0, 0)
    }

    private fun updateTop() {
        val videoMode = mode == "Video"
        flashControl.text = if (videoMode) if (torch) "Torch on" else "Torch off" else arrayOf("Flash off", "Flash auto", "Flash on")[prefs.getInt("flash", 0).coerceIn(0, 2)]
        optionControl.text = if (videoMode) qualityName(activeQuality) else if (prefs.getInt("ratio", 0) == 0) "4:3" else "16:9"
        updateFpsIndicator()
        secondaryControl.text = if (videoMode) if (prefs.getBoolean("audio", true)) "Sound on" else "Muted"
            else arrayOf("Timer off", "2 sec", "5 sec", "10 sec")[prefs.getInt("timer", 0).coerceIn(0, 3)]
        optionControl.contentDescription = if (videoMode) "Video quality, ${optionControl.text}" else "Photo aspect ratio, ${optionControl.text}"
        flashControl.alpha = if ((strictSession?.hasFlash ?: camera?.cameraInfo?.hasFlashUnit()) == false) .4f else 1f
        listOf(optionControl, secondaryControl, settingsControl).forEach { it.alpha = if (activeRecording) .35f else 1f }
        fpsControl.alpha = 1f
    }

    private fun updateFpsIndicator() {
        val measured = sensorFps.takeIf { ((strictSession != null && !binding) || recording != null || strictRecording) && !paused && !recordingStarting }
        fpsControl.text = measured?.let { "~${it} fps" } ?: fpsLabel(activeFps)
        fpsControl.contentDescription = measured?.let {
            "Measured camera sensor cadence, approximately ${it} frames per second; selected target is ${activeFps.upper} fps; saved video is checked separately"
        } ?: "Video frame rate target, ${fpsLabel(activeFps)}"
        fpsControl.setTextColor(if (measured != null && activeFps.upper == 60 && measured < 57) coral else muted)
    }

    private fun updateModes(animate: Boolean) {
        for (i in 0 until modeRow.childCount) {
            val item = modeRow.getChildAt(i) as TextView
            val selected = item.text.toString() == mode
            item.background = ripple(Color.TRANSPARENT, 14)
            item.setTextColor(if (selected) accent else muted)
            val needle = bg(if (selected) accent else Color.TRANSPARENT, 2).apply { setBounds(0, 0, dp(18), dp(3)) }
            item.setCompoundDrawables(null, null, null, needle)
            item.compoundDrawablePadding = dp(5)
            item.typeface = Typeface.create(if (selected) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
            item.isSelected = selected
            item.alpha = if (activeRecording && !selected) .32f else 1f
            if (animate && selected) {
                item.animate().cancel(); item.scaleX = .91f; item.scaleY = .91f
                item.animate().scaleX(1f).scaleY(1f).setDuration(200).setInterpolator(DecelerateInterpolator()).start()
            }
        }
        shutter.contentDescription = if (mode == "Video") if (activeRecording) "Stop recording" else "Start recording" else "Take photo"
    }

    private fun changeMode(next: String) {
        if (busy || activeRecording || next == mode) return
        mode = next; haptic()
        activeQuality = wantedQuality()
        activeFps = Range(wantedFps(), wantedFps())
        applyFinderLayout()
        updateModes(true); updateTop(); updateCaptureUi()
        bind()
    }

    private fun start() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            runCatching { provider = future.get(); bind() }.onFailure { showNotice("Camera unavailable") }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun selector() = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA

    private fun selectedCameraInfo(): CameraInfo? = runCatching {
        provider?.availableCameraInfos?.let { selector().filter(it).firstOrNull() }
    }.getOrNull()

    private fun availableQualities(): List<Quality> =
        selectedCameraInfo()?.let { info -> runCatching { QualitySelector.getSupportedQualities(info) }.getOrDefault(emptyList()) } ?: emptyList()

    private fun qualitySize(info: CameraInfo, quality: Quality): Size? =
        runCatching { QualitySelector.getResolution(info, quality) }.getOrNull()

    // Query both AE frame-rate ranges and the stream duration for the selected
    // recording resolution. A 60 fps camera does not necessarily support 4K60.
    @androidx.annotation.OptIn(markerClass = [ExperimentalCamera2Interop::class])
    private fun frameRateRange(info: CameraInfo, quality: Quality, fps: Int): Range<Int>? {
        val ranges = runCatching { info.supportedFrameRateRanges }.getOrDefault(emptySet())
        val exact = ranges.firstOrNull { it.lower == fps && it.upper == fps }
        val candidate = exact ?: ranges.filter { it.upper == fps && it.lower <= fps }.maxByOrNull { it.lower }
        if (fps == 60) {
            if (candidate == null) return null
            val dimensions = qualitySize(info, quality)
            val duration = if (dimensions == null) 0L else runCatching {
                val map = Camera2CameraInfo.from(info).getCameraCharacteristic(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                if (map == null) 0L else runCatching { map.getOutputMinFrameDuration(ImageFormat.PRIVATE, dimensions) }
                    .getOrElse { runCatching { map.getOutputMinFrameDuration(MediaRecorder::class.java, dimensions) }.getOrDefault(0L) }
            }.getOrDefault(0L)
            // Allow small timing-rounding differences in camera characteristics.
            if (duration > 18_000_000L) return null
        }
        return candidate ?: if (fps == 30) Range(30, 30) else null
    }

    private fun previewModeFromPrefs() =
        if (prefs.getBoolean("compat", true)) PreviewView.ImplementationMode.COMPATIBLE else PreviewView.ImplementationMode.PERFORMANCE

    // Do not reuse an old SurfaceTexture/SurfaceView across incompatible video
    // sessions. Some ported camera HALs leave the original surface black.
    private fun replacePreviewSurface(implementation: PreviewView.ImplementationMode) {
        preview.previewStreamState.removeObservers(this)
        finder.removeView(preview)
        preview = PreviewView(this).apply {
            implementationMode = implementation
            scaleType = if (mode == "Video") PreviewView.ScaleType.FIT_CENTER else PreviewView.ScaleType.FILL_CENTER
            setForceDarkAllowed(false)
        }
        finder.addView(preview, 0, FrameLayout.LayoutParams(-1, -1))
        configurePreviewGestures()
    }

    private fun buildVideoPlans(): List<VideoPlan> {
        val info = selectedCameraInfo() ?: return emptyList()
        val wanted = wantedQuality()
        val wantedRate = wantedFps()
        val supported = availableQualities()
        val qualities = listOf(Quality.UHD, Quality.FHD, Quality.HD, Quality.SD)
        val position = qualities.indexOf(wanted).coerceAtLeast(0)
        val ordered = (qualities.drop(position) + qualities.take(position).reversed()).filter { supported.isEmpty() || it in supported }
        val result = mutableListOf<VideoPlan>()
        val fast = PreviewView.ImplementationMode.PERFORMANCE
        val compatible = PreviewView.ImplementationMode.COMPATIBLE
        val ranges = runCatching { info.supportedFrameRateRanges }.getOrDefault(emptySet())
        for (quality in ordered) {
            for (fps in listOf(wantedRate, 30).distinct()) {
                val range = frameRateRange(info, quality, fps) ?: continue
                if (fps == 60) {
                    // Align the stream spec used by the encoder with the preview.
                    // In particular, a 1080p60 preview that saves 30 fps can be
                    // caused by the session re-negotiating FPS when recording starts.
                    if (quality == Quality.FHD) {
                        result.add(VideoPlan(quality, range, false, fast, true, true))
                        result.add(VideoPlan(quality, range, false, compatible, true, true))
                    }
                    result.add(VideoPlan(quality, range, false, fast, false, true))
                    result.add(VideoPlan(quality, range, false, compatible, false, true))
                    if (quality != Quality.FHD) result.add(VideoPlan(quality, range, false, fast, true, true))
                    // Retain a non-interop compatibility path for devices whose
                    // Camera2 implementation rejects a fixed request override.
                    result.add(VideoPlan(quality, range, false, fast, true, false))
                    result.add(VideoPlan(quality, range, false, compatible, false, false))
                    val variable = ranges.filter { it.upper == 60 && it.lower < 60 }.maxByOrNull { it.lower }
                    if (variable != null && variable != range) result.add(VideoPlan(quality, variable, false, fast, true, true))
                } else if (quality == Quality.UHD) {
                    // A 4K encoder plus preview can fail if both use cases request a
                    // fixed AE FPS range. First let the native 4K profile negotiate.
                    result.add(VideoPlan(quality, range, true, compatible))
                    result.add(VideoPlan(quality, range, true, fast))
                    result.add(VideoPlan(quality, range, false, compatible))
                    result.add(VideoPlan(quality, range, false, fast))
                } else {
                    result.add(VideoPlan(quality, range, false, previewModeFromPrefs()))
                    result.add(VideoPlan(quality, range, true, fast))
                }
            }
        }
        return result.distinct()
    }

    private fun isFullHdPreview(size: Size) = min(size.width, size.height) >= 1080 && max(size.width, size.height) >= 1920

    private fun videoPreviewBuilder(aspect: Float): Preview.Builder {
        val strategy = if (aspect > 1.55f) AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
            else AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
        val selector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(strategy)
            .setResolutionStrategy(ResolutionStrategy(Size(1920, 1080), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER))
            .setResolutionFilter { sizes, _ ->
                // Keep a real 1080p-or-higher camera stream; no 720p fallback.
                sizes.filter { isFullHdPreview(it) }
            }.build()
        return Preview.Builder().setResolutionSelector(selector)
    }

    // Capture-result timestamps measure sensor cadence independently of preview
    // rendering and of whatever nominal frame rate the MP4 encoder reports.
    private fun cadenceCallback(plan: VideoPlan, generation: Int) =
        object : CameraCaptureSession.CaptureCallback() {
            private var first = 0L
            private var last = 0L
            private var frames = 0
            @Synchronized
            override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                val timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                if (timestamp <= last) return
                if (first == 0L) first = timestamp
                last = timestamp
                frames++
                val elapsed = timestamp - first
                if (elapsed < 1_250_000_000L || frames < 2) return
                val measured = ((frames - 1) * 1_000_000_000.0 / elapsed).roundToInt()
                val applied = result.get(CaptureResult.CONTROL_AE_TARGET_FPS_RANGE)
                val requested = request.get(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE)
                val frameDuration = result.get(CaptureResult.SENSOR_FRAME_DURATION)
                first = timestamp
                frames = 1
                handler.post {
                    if (isDestroyed || generation != bindGeneration || activeVideoPlan !== plan) return@post
                    Log.i("BitCameraVideo", "Sensor ${measured}fps, requested=$requested, applied=$applied, frameDuration=$frameDuration, recording=${recording != null}")
                    sensorFps = measured
                    if (recording != null && !paused && activeFps.upper == 60) {
                        slowSensorWindows = if (measured < 57) slowSensorWindows + 1 else 0
                        updateFpsIndicator()
                        if (slowSensorWindows >= 2 && !cadenceRetried && plan.lockHardwareCadence) {
                            cadenceRetried = true
                            applyRecordingCadence(camera, plan, "slow recording sensor cadence")
                        }
                    }
                }
            }
        }

    @androidx.annotation.OptIn(markerClass = [ExperimentalCamera2Interop::class])
    private fun applyRecordingCadence(
        connected: Camera?,
        plan: VideoPlan?,
        reason: String,
        onApplied: (() -> Unit)? = null
    ) {
        if (connected == null || plan == null || plan.fps.upper != 60 || !plan.lockHardwareCadence) {
            onApplied?.invoke()
            return
        }
        // This range has already been validated against the lens's advertised AE
        // ranges. Reapply only this key rather than replacing other camera options.
        try {
            val options = CaptureRequestOptions.Builder()
                .setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, plan.fps).build()
            val future = Camera2CameraControl.from(connected.cameraControl).addCaptureRequestOptions(options)
            Log.i("BitCameraVideo", "Requesting ${plan.fps} for $reason")
            future.addListener({
                runCatching { future.get() }.onSuccess {
                    Log.i("BitCameraVideo", "AE cadence applied for $reason")
                }.onFailure { Log.w("BitCameraVideo", "AE cadence request failed for $reason", it) }
                onApplied?.invoke()
            }, ContextCompat.getMainExecutor(this))
        } catch (e: Exception) {
            Log.w("BitCameraVideo", "Could not apply camera cadence for $reason", e)
            onApplied?.invoke()
        }
    }

    @androidx.annotation.OptIn(markerClass = [ExperimentalCamera2Interop::class])
    private fun bindVideo(p: ProcessCameraProvider, selection: CameraSelector): Camera {
        val info = selectedCameraInfo() ?: error("No camera available")
        var failure: Exception? = null
        while (nextVideoPlan < videoPlans.size) {
            val plan = videoPlans[nextVideoPlan++]
            val resolution = qualitySize(info, plan.quality)
            val aspect = resolution?.let { max(it.width, it.height).toFloat() / min(it.width, it.height) } ?: 16f/9f
            try {
                showNotice("Opening ${qualityName(plan.quality)}…")
                replacePreviewSurface(plan.implementation)
                val recorder = Recorder.Builder()
                    .setQualitySelector(QualitySelector.from(plan.quality)).build()
                val videoBuilder = VideoCapture.Builder(recorder).setTargetRotation(targetRotation)
                if (!plan.autoFps) videoBuilder.setTargetFrameRate(plan.fps)
                val prBuilder = videoPreviewBuilder(aspect)
                if (plan.syncPreviewCadence) prBuilder.setTargetFrameRate(plan.fps)
                val previewInterop = Camera2Interop.Extender(prBuilder)
                previewInterop.setSessionCaptureCallback(cadenceCallback(plan, bindGeneration))
                if (plan.lockHardwareCadence) {
                    // Same requested cadence for both surfaces and for the Camera2
                    // repeating request, without altering resolution or exposure mode.
                    previewInterop.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, plan.fps)
                    Camera2Interop.Extender(videoBuilder)
                        .setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, plan.fps)
                }
                val useCase = videoBuilder.build()
                val pr = prBuilder.build()
                val surfaceProvider = preview.surfaceProvider
                pr.setSurfaceProvider { request ->
                    if (isFullHdPreview(request.resolution)) {
                        Log.i("BitCameraVideo", "Preview surface ${request.resolution} · ${qualityName(plan.quality)} · ${plan.fps}")
                        surfaceProvider.onSurfaceRequested(request)
                    } else {
                        Log.w("BitCameraVideo", "Rejected sub-1080p preview ${request.resolution}")
                        request.willNotProvideSurface()
                    }
                }
                Log.i("BitCameraVideo", "Trying ${qualityName(plan.quality)} ${plan.fps}, autoFps=${plan.autoFps}, syncPreview=${plan.syncPreviewCadence}, lockAE=${plan.lockHardwareCadence}, surface=${plan.implementation}")
                val bound = p.bindToLifecycle(this, selection, pr, useCase)
                val actualPreview = pr.resolutionInfo?.resolution
                if (actualPreview != null && !isFullHdPreview(actualPreview)) error("Preview is below 1080p")
                video = useCase
                activeVideoPlan = plan
                activeQuality = plan.quality
                activeFps = plan.fps
                videoAspect = aspect
                finderHost.requestLayout()
                return bound
            } catch (e: Exception) {
                failure = e
                Log.w("BitCameraVideo", "Video session rejected", e)
                p.unbindAll()
            }
        }
        throw failure ?: IllegalStateException("No working video session with a 1080p preview")
    }

    // Return null if the view has not produced a bitmap yet. Only treat an
    // almost completely black frame as suspicious after a known-lit view.
    private fun previewHasLight(): Boolean? {
        val bmp = runCatching { preview.bitmap }.getOrNull() ?: return null
        return try {
            if (bmp.width < 2 || bmp.height < 2) null else {
                var bright = 0
                for (x in 1..5) for (y in 1..5) {
                    val pixel = bmp.getPixel(x * (bmp.width - 1) / 6, y * (bmp.height - 1) / 6)
                    if (max(Color.red(pixel), max(Color.green(pixel), Color.blue(pixel))) > 12) bright++
                }
                bright >= 2
            }
        } catch (_: Exception) { null } finally { bmp.recycle() }
    }

    @androidx.annotation.OptIn(markerClass = [ExperimentalCamera2Interop::class])
    private fun fixedRateSupported(info: CameraInfo, quality: Quality): Boolean {
        val size = qualitySize(info, quality) ?: return false
        val ranges = Camera2CameraInfo.from(info)
            .getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        return ranges?.any { it.lower == 60 && it.upper == 60 } == true &&
            abs(max(size.width, size.height).toFloat() / min(size.width, size.height) - 16f / 9f) < .06f
    }

    @androidx.annotation.OptIn(markerClass = [ExperimentalCamera2Interop::class])
    private fun openFixed60(generation: Int) {
        val quality = wantedQuality()
        val info = selectedCameraInfo() ?: error("No camera available")
        activeQuality = quality
        activeFps = Range(60, 60)
        videoAspect = 16f / 9f
        finderHost.requestLayout()
        updateTop()
        if (!fixedRateSupported(info, quality)) {
            binding = false; shade.alpha = 0f
            showNotice("Fixed 60 fps is unavailable for this lens and resolution. Select 30 fps or another lens.")
            return
        }
        val dimensions = qualitySize(info, quality) ?: error("Recording resolution unavailable")
        val size = Size(max(dimensions.width, dimensions.height), min(dimensions.width, dimensions.height))
        val surface = SurfaceView(this).apply { setForceDarkAllowed(false) }
        val session = Fixed60VideoSession(this, Camera2CameraInfo.from(info).cameraId, size, surface,
            object : Fixed60VideoSession.Listener {
                private fun current() = generation == bindGeneration && !isDestroyed && !isFinishing
                override fun onReady() {
                    if (!current()) return
                    val native = strictSession ?: return
                    binding = false
                    minZoom = native.zoomRange.lower; maxZoom = native.zoomRange.upper
                    requestedZoom = requestedZoom.coerceIn(minZoom, maxZoom)
                    actualZoom = requestedZoom
                    zoomStrip.rebuild(); setZoom(requestedZoom); applyExposure()
                    shade.animate().alpha(0f).setDuration(200).start()
                    showNotice(""); updateCaptureUi()
                }
                override fun onError(message: String) {
                    if (!current()) return
                    binding = false; shade.alpha = 0f
                    if (!strictRecording) {
                        recordingStarting = false; recordingStopping = false
                        showNotice(message)
                    }
                    updateCaptureUi()
                    toast(message)
                }
                override fun onSensorRate(fps: Int) {
                    if (current()) { sensorFps = fps; updateFpsIndicator() }
                }
                override fun onRecordingStarted() {
                    if (!current()) return
                    strictRecording = true; recordingStarting = false; paused = false
                    updateCaptureUi(); startDot()
                }
                override fun onPauseChanged(paused: Boolean) {
                    if (!current()) return
                    this@MainActivity.paused = paused
                    if (paused) stopDot() else startDot()
                    updateCaptureUi()
                }
                override fun onElapsed(milliseconds: Long) {
                    if (!current()) return
                    val sec = milliseconds / 1000L
                    recordingHud.text = if (sec >= 3600) String.format(Locale.US, "%d:%02d:%02d", sec/3600, sec/60%60, sec%60)
                        else String.format(Locale.US, "%02d:%02d", sec/60, sec%60)
                }
                override fun onFinished(uri: Uri?, warning: String?) {
                    if (!isDestroyed && uri != null) {
                        lastUri(uri)
                        verifySavedVideo(uri, quality, 60)
                    }
                    if (!current()) return
                    strictRecording = false; recordingStarting = false; recordingStopping = false
                    paused = false; sensorFps = null
                    stopDot(); updateCaptureUi()
                    if (warning != null) {
                        showNotice(warning)
                        toast(warning)
                    }
                }
            })
        strictSession = session
        strictSurface = surface
        preview.visibility = View.GONE
        finder.addView(surface, 0, FrameLayout.LayoutParams(-1, -1))
        configurePreviewGestures(surface)
        session.open()
    }

    private fun removeFixedSurface() {
        strictSurface?.let { (it.parent as? ViewGroup)?.removeView(it) }
        strictSurface = null
        if (::preview.isInitialized) preview.visibility = View.VISIBLE
    }

    private fun bind(recovery: Boolean = false) {
        val p = provider ?: return
        strictSession?.let { previous ->
            val closingGeneration = ++bindGeneration
            binding = true
            strictSession = null
            strictRecording = false
            previous.close {
                if (closingGeneration == bindGeneration && !isDestroyed && !isFinishing &&
                    lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
                    binding = false
                    bind()
                }
            }
            removeFixedSurface()
            return
        }
        val generation = ++bindGeneration
        if (!recovery && mode == "Video") {
            previousPreviewLit = if (!binding && preview.previewStreamState.value == PreviewView.StreamState.STREAMING)
                previewHasLight() == true else false
            videoPlans = buildVideoPlans()
            nextVideoPlan = 0
        }
        sensorFps = null
        slowSensorWindows = 0
        cadenceRetried = false
        finderHost.requestLayout()
        binding = true
        shade.animate().cancel(); shade.alpha = .85f
        showNotice(if (recovery) "Reopening video camera…" else "Opening camera")
        camera?.cameraInfo?.zoomState?.removeObservers(this)
        preview.previewStreamState.removeObservers(this)
        try {
            camera?.cameraControl?.enableTorch(false)
            p.unbindAll()
            camera = null; capture = null; video = null; torch = false
            activeVideoPlan = null
            if (mode == "Video" && wantedFps() == 60) {
                openFixed60(generation)
                return
            }
            val selected = selector()
            val connected = if (mode == "Video") {
                bindVideo(p, selected)
            } else {
                replacePreviewSurface(previewModeFromPrefs())
                val ratio = if (prefs.getInt("ratio", 0) != 0) AspectRatio.RATIO_16_9 else AspectRatio.RATIO_4_3
                val pr = Preview.Builder().setTargetAspectRatio(ratio).build()
                pr.setSurfaceProvider(preview.surfaceProvider)
                val useCase = ImageCapture.Builder().setTargetAspectRatio(ratio).setTargetRotation(targetRotation)
                    .setCaptureMode(if (prefs.getBoolean("speed", false) && mode != "Detail") ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY else ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .setJpegQuality(if (mode == "Detail") 100 else 95).build()
                capture = useCase
                p.bindToLifecycle(this, selected, pr, useCase)
            }
            camera = connected
            val zs = connected.cameraInfo.zoomState.value
            minZoom = zs?.minZoomRatio ?: 1f
            maxZoom = zs?.maxZoomRatio ?: 1f
            requestedZoom = requestedZoom.coerceIn(minZoom, maxZoom)
            actualZoom = zs?.zoomRatio ?: requestedZoom
            zoomStrip.rebuild()
            connected.cameraInfo.zoomState.observe(this) { state ->
                if (camera !== connected) return@observe
                val changed = minZoom != state.minZoomRatio || maxZoom != state.maxZoomRatio
                minZoom = state.minZoomRatio; maxZoom = state.maxZoomRatio
                actualZoom = state.zoomRatio
                if (changed) zoomStrip.rebuild()
                updateZoomUi()
            }
            setZoom(requestedZoom)
            flash()
            applyExposure()
            updateTop()

            fun ready() {
                if (generation != bindGeneration || !binding) return
                shade.animate().alpha(0f).setDuration(200).start()
                binding = false
                showNotice("")
                if (mode == "Video" && activeFps.upper == 60) applyRecordingCadence(camera, activeVideoPlan, "video preview ready")
                if (mode == "Video" && (activeQuality != wantedQuality() || activeFps.upper != wantedFps())) {
                    toast("Camera limited to ${qualityName(activeQuality)} · ${fpsLabel(activeFps)}")
                }
            }
            fun retryOrFail() {
                if (generation != bindGeneration || !binding || activeRecording || isDestroyed || isFinishing) return
                if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
                    binding = false
                    return
                }
                if (mode == "Video" && nextVideoPlan < videoPlans.size) {
                    Log.w("BitCameraVideo", "Preview did not become visible; trying next session")
                    bind(recovery = true)
                } else {
                    p.unbindAll(); camera = null; video = null; capture = null
                    binding = false; shade.alpha = 0f
                    showNotice(if (mode == "Video") "Video session unavailable. Choose another resolution." else "Camera unavailable")
                    toast("The camera did not produce a preview")
                }
            }
            var checking = false
            preview.previewStreamState.observe(this) { stream ->
                if (generation == bindGeneration && binding && stream == PreviewView.StreamState.STREAMING && !checking) {
                    checking = true
                    if (mode != "Video") ready()
                    else {
                        // A SurfaceView can report STREAMING before a visible frame.
                        handler.postDelayed({
                            if (generation != bindGeneration || !binding) return@postDelayed
                            if (preview.previewStreamState.value != PreviewView.StreamState.STREAMING) {
                                checking = false
                                return@postDelayed
                            }
                            if (activeQuality == Quality.UHD && previousPreviewLit && previewHasLight() == false) {
                                handler.postDelayed({
                                    if (generation != bindGeneration || !binding) return@postDelayed
                                    if (previewHasLight() == false) retryOrFail() else ready()
                                }, 600)
                            } else ready()
                        }, if (activeVideoPlan?.implementation == PreviewView.ImplementationMode.PERFORMANCE) 700 else 350)
                    }
                }
            }
            handler.postDelayed({
                if (generation == bindGeneration && binding) {
                    if (mode == "Video") retryOrFail()
                    else if (preview.previewStreamState.value == PreviewView.StreamState.STREAMING) ready()
                    else {
                        // Unlike video, preserve photo capture if the ROM is slow
                        // to report the preview stream state.
                        shade.animate().alpha(0f).setDuration(200).start(); binding = false; showNotice("")
                    }
                }
            }, if (mode == "Video") 3800 else 1500)
        } catch(e: Exception) {
            camera = null; video = null; capture = null; binding = false
            shade.alpha = 0f; showNotice(if (mode == "Video") "Video unavailable. Choose another resolution." else "Camera unavailable")
            toast(e.message?.take(110) ?: "Camera error")
        }
    }

    private fun showNotice(value: String) {
        notice.text = value; notice.visibility = if (value.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun switchCamera() {
        if (locked) return
        val next = !front
        val target = if (next) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        if (provider?.hasCamera(target) != true) { toast("This camera is unavailable"); return }
        front = next; requestedZoom = 1f; haptic()
        sideControl.animate().rotationBy(180f).setDuration(240).withEndAction { sideControl.rotation = 0f }.start()
        bind()
    }

    private fun changeFlash() {
        strictSession?.let { native ->
            if (!native.hasFlash) { toast("Flash unavailable on this lens"); return }
            torch = !torch; native.setTorch(torch); updateTop(); haptic(); return
        }
        val c = camera ?: return
        if (!c.cameraInfo.hasFlashUnit()) { toast("Flash unavailable on this lens"); return }
        if (mode == "Video") {
            torch = !torch
            c.cameraControl.enableTorch(torch)
        } else if (!activeRecording) {
            prefs.edit().putInt("flash", (prefs.getInt("flash", 0) + 1) % 3).apply(); flash()
        }
        updateTop(); haptic()
    }

    private fun flash() {
        capture?.flashMode = when (prefs.getInt("flash", 0)) {
            1 -> ImageCapture.FLASH_MODE_AUTO
            2 -> ImageCapture.FLASH_MODE_ON
            else -> ImageCapture.FLASH_MODE_OFF
        }
    }

    private fun selectVideoQuality(rebind: Boolean = true, onChanged: () -> Unit = {}) {
        val supported = availableQualities()
        val mapping = listOf(3 to Quality.UHD, 0 to Quality.FHD, 1 to Quality.HD, 2 to Quality.SD)
        val info = selectedCameraInfo()
        val descriptions = mapping.map { (_, quality) ->
            val dimensions = info?.let { qualitySize(it, quality) }
            val detail = dimensions?.let { " · ${max(it.width, it.height)}×${min(it.width, it.height)}" } ?: ""
            qualityName(quality) + detail + if (quality !in supported) " (unavailable)" else ""
        }
        AlertDialog.Builder(this).setTitle("Video resolution")
            .setSingleChoiceItems(descriptions.toTypedArray(), mapping.indexOfFirst { it.second == wantedQuality() }) { dialog, index ->
                val (key, quality) = mapping[index]
                if (quality !in supported) { toast("This camera does not expose ${qualityName(quality)}"); return@setSingleChoiceItems }
                if (wantedFps() == 60 && info?.let { fixedRateSupported(it, quality) } != true) {
                    toast("Fixed 60 fps unavailable at this resolution. Select 30 fps first.")
                    return@setSingleChoiceItems
                }
                prefs.edit().putInt("quality", key).apply()
                dialog.dismiss(); onChanged(); if (rebind) bind()
            }.setNegativeButton("Cancel", null).show()
    }

    private fun selectVideoFps(rebind: Boolean = true, onChanged: () -> Unit = {}) {
        val info = selectedCameraInfo()
        val quality = wantedQuality()
        val supported60 = info?.let { fixedRateSupported(it, quality) } == true
        val options = arrayOf("30 fps", if (supported60) "60 fps (locked)" else "60 fps (unavailable at ${qualityName(quality)})")
        AlertDialog.Builder(this).setTitle("Frame rate")
            .setSingleChoiceItems(options, if (wantedFps() == 60) 1 else 0) { dialog, index ->
                if (index == 1 && !supported60) { toast("This camera cannot record ${qualityName(quality)} at 60 fps"); return@setSingleChoiceItems }
                prefs.edit().putInt("fps", if (index == 1) 60 else 30).apply()
                dialog.dismiss(); onChanged(); if (rebind) bind()
            }.setNegativeButton("Cancel", null).show()
    }

    private fun applyExposure() {
        strictSession?.let { native ->
            val step = native.exposureStep
            if (step > 0f) native.setExposure((exposure / step).roundToInt())
            return
        }
        val c = camera ?: return
        val e = c.cameraInfo.exposureState
        val step = e.exposureCompensationStep.toFloat()
        if (e.isExposureCompensationSupported && step > 0f)
            c.cameraControl.setExposureCompensationIndex((exposure / step).roundToInt().coerceIn(e.exposureCompensationRange.lower, e.exposureCompensationRange.upper))
    }

    private fun showExposure() {
        val native = strictSession
        val info = camera?.cameraInfo?.exposureState
        val lower = native?.exposureRange?.lower ?: info?.exposureCompensationRange?.lower ?: return
        val upper = native?.exposureRange?.upper ?: info?.exposureCompensationRange?.upper ?: return
        val step = native?.exposureStep ?: info?.exposureCompensationStep?.toFloat() ?: 0f
        if (step <= 0 || upper <= lower) { toast("Exposure compensation unavailable"); return }
        val pane = column().apply { setPadding(dp(18), dp(10), dp(18), dp(12)) }
        val value = label(String.format(Locale.US, "%+.1f EV", exposure), 20f, accent)
        pane.addView(value)
        pane.addView(SeekBar(this).apply {
            max = upper - lower; progress = (exposure / step).roundToInt().coerceIn(lower, upper) - lower
            progressTintList = ColorStateList.valueOf(accent); thumbTintList = ColorStateList.valueOf(accent)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
                override fun onProgressChanged(s: SeekBar, n: Int, fromUser: Boolean) {
                    if (fromUser) { exposure = (n + lower) * step; value.text = String.format(Locale.US, "%+.1f EV", exposure); applyExposure() }
                }
            })
        })
        AlertDialog.Builder(this).setTitle("Exposure").setView(pane).setPositiveButton("Done", null).show()
    }

    private fun zoomText(z: Float): String = if (abs(z - z.roundToInt()) < .035f) "${z.roundToInt()}×" else String.format(Locale.US, "%.1f×", z)
    private fun zoomFraction(z: Float): Float =
        if (maxZoom <= minZoom) 0f else (ln(z.coerceIn(minZoom, maxZoom) / minZoom) / ln(maxZoom / minZoom)).coerceIn(0f, 1f)
    private fun zoomAt(f: Float): Float = minZoom * (maxZoom / minZoom).pow(f.coerceIn(0f, 1f))
    private fun setZoom(z: Float) {
        strictSession?.let { native ->
            requestedZoom = z.coerceIn(minZoom, maxZoom); actualZoom = requestedZoom
            native.setZoom(requestedZoom); updateZoomUi(); return
        }
        val c = camera ?: return
        requestedZoom = z.coerceIn(minZoom, maxZoom)
        val generation = ++zoomGeneration
        val result = c.cameraControl.setZoomRatio(requestedZoom)
        result.addListener({
            if (generation == zoomGeneration && camera === c && runCatching { result.get() }.isFailure) {
                requestedZoom = c.cameraInfo.zoomState.value?.zoomRatio ?: actualZoom
                updateZoomUi()
            }
        }, ContextCompat.getMainExecutor(this))
        updateZoomUi()
    }
    private fun updateZoomUi() {
        if (!::zoomStrip.isInitialized) return
        zoomStrip.refresh()
        if (::zoomReadout.isInitialized) {
            zoomReadout.text = zoomText(requestedZoom)
            zoomSlider.progress = (zoomFraction(requestedZoom) * 1000f).roundToInt()
            zoomSlider.isEnabled = maxZoom > minZoom
        }
    }
    private fun showRuler() {
        handler.removeCallbacks(closeRuler)
        ruler.animate().cancel()
        if (ruler.visibility != View.VISIBLE) {
            ruler.visibility = View.VISIBLE; ruler.alpha = 0f; ruler.translationY = dp(8).toFloat()
        }
        ruler.animate().alpha(1f).translationY(0f).setDuration(140).start()
    }
    private fun scheduleRulerClose() { handler.removeCallbacks(closeRuler); handler.postDelayed(closeRuler, 2200) }

    private inner class ZoomStrip : LinearLayout(this@MainActivity) {
        private var values = listOf(1f, 2f, 5f)
        private var downX = 0f
        private var downY = 0f
        private var downZoom = 1f
        private var dragging = false
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        init {
            orientation = HORIZONTAL; gravity = Gravity.CENTER; setPadding(0, 0, 0, 0)
            setForceDarkAllowed(false); rebuild()
        }
        fun rebuild() {
            values = if (minZoom < .98f) {
                listOf(if (minZoom <= .5f) .5f else minZoom, 1f.coerceIn(minZoom, maxZoom), 2f.coerceIn(minZoom,maxZoom))
            } else listOf(minZoom, 2f.coerceIn(minZoom, maxZoom), 5f.coerceIn(minZoom, maxZoom))
            values = values.distinctBy { (it*100).roundToInt() }
            removeAllViews()
            values.forEach { z ->
                val item = label(zoomText(z), 12f).apply {
                    contentDescription = "Zoom ${zoomText(z)}"
                    setOnClickListener {
                        if (hasCameraSession) {
                            if (abs(requestedZoom - z) > .03f) { setZoom(z); haptic() }
                            showRuler(); scheduleRulerClose()
                        }
                    }
                }
                addView(item, LinearLayout.LayoutParams(dp(42), dp(36)).apply { leftMargin = dp(5); rightMargin = dp(5) })
            }
            refresh()
        }
        fun refresh() {
            val current = requestedZoom
            val nearest = values.indices.minByOrNull { abs(ln(current / values[it])) } ?: 0
            for (i in 0 until childCount) {
                val v = getChildAt(i) as TextView
                val selected = i == nearest
                v.text = zoomText(if (selected) current else values[i])
                v.setTextColor(if (selected) accent else muted)
                if (v.isSelected != selected || v.background == null) {
                    v.background = if (selected) ripple(0xff22252c.toInt(), 19, accent) else ripple(Color.TRANSPARENT, 19)
                    v.isSelected = selected
                }
            }
        }
        override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
            when(e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y; downZoom = requestedZoom; dragging = false }
                MotionEvent.ACTION_MOVE -> if (hasCameraSession && maxZoom > minZoom && abs(e.x - downX) > slop && abs(e.x - downX) >= abs(e.y - downY)) {
                    dragging = true; parent.requestDisallowInterceptTouchEvent(true); showRuler()
                    setZoom(zoomAt(zoomFraction(downZoom) + (e.x - downX) / max(width, dp(160)).toFloat() * .65f)); return true
                }
            }
            return super.onInterceptTouchEvent(e)
        }
        override fun onTouchEvent(e: MotionEvent): Boolean {
            when(e.actionMasked) {
                MotionEvent.ACTION_MOVE -> if (dragging) {
                    val ratio = zoomFraction(downZoom) + (e.x - downX) / max(width, dp(160)).toFloat() * .65f
                    setZoom(zoomAt(ratio)); return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (dragging) {
                    dragging = false; parent.requestDisallowInterceptTouchEvent(false); scheduleRulerClose(); return true
                }
            }
            return super.onTouchEvent(e)
        }
    }

    private fun configurePreviewGestures(touchView: View = preview) {
        var pinch = false
        var touchX = 0f
        var touchY = 0f
        val detector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(d: ScaleGestureDetector): Boolean { pinch = true; showRuler(); return true }
            override fun onScale(d: ScaleGestureDetector): Boolean { setZoom(requestedZoom * d.scaleFactor); return true }
            override fun onScaleEnd(d: ScaleGestureDetector) { scheduleRulerClose() }
        })
        touchView.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) { pinch = false; touchX = event.x; touchY = event.y }
            if (event.pointerCount > 1) pinch = true
            detector.onTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_UP && !pinch && !locked && abs(event.x - touchX) > dp(90) && abs(event.y - touchY) < dp(60)) {
                val modes = listOf("Photo", "Video", "Detail")
                val next = (modes.indexOf(mode) + if (event.x < touchX) 1 else -1).coerceIn(modes.indices)
                changeMode(modes[next])
            } else if (event.actionMasked == MotionEvent.ACTION_UP && !pinch && abs(event.x - touchX) < dp(12) && abs(event.y - touchY) < dp(12)) {
                val c = camera
                val native = strictSession
                if (native != null && !binding && touchView.width > 0 && touchView.height > 0) {
                    native.focusAt(event.x / touchView.width, event.y / touchView.height)
                    focus.show(event.x, event.y)
                    touchView.performClick()
                } else if (c != null && !binding) {
                    val point = preview.meteringPointFactory.createPoint(event.x, event.y)
                    c.cameraControl.startFocusAndMetering(FocusMeteringAction.Builder(point).build())
                    focus.show(event.x, event.y)
                    preview.performClick()
                }
            }
            true
        }
    }

    private inner class FocusIndicator : View(this@MainActivity) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(2).toFloat(); color = accent; strokeCap = Paint.Cap.ROUND }
        fun show(x: Float, y: Float) {
            animate().cancel(); animate().setStartDelay(0)
            translationX = (x - dp(38)).coerceIn(0f, max(0f, finder.width - dp(76).toFloat()))
            translationY = (y - dp(38)).coerceIn(0f, max(0f, finder.height - dp(76).toFloat()))
            visibility = View.VISIBLE; alpha = 1f; scaleX = 1.25f; scaleY = 1.25f
            animate().scaleX(1f).scaleY(1f).setDuration(180).withEndAction {
                animate().alpha(0f).setStartDelay(650).setDuration(250).withEndAction { visibility = View.GONE; animate().setStartDelay(0) }.start()
            }.start()
        }
        override fun onDraw(c: Canvas) {
            val l = dp(12).toFloat(); val r = width - l; val t = l; val b = height - l; val s = dp(12).toFloat()
            c.drawLines(floatArrayOf(l,t+s,l,t,l,t,l+s,t,r-s,t,r,t,r,t,r,t+s,l,b-s,l,b,l,b,l+s,b,r-s,b,r,b,r,b,r,b-s), p)
            c.drawCircle(width / 2f, height / 2f, dp(3).toFloat(), p)
        }
    }

    private fun record(silent: Boolean = false) {
        if (recordingStopping || recordingStarting || binding || busy) return
        strictSession?.let { native ->
            if (strictRecording) {
                recordingStopping = true
                native.stopRecording()
                updateCaptureUi()
                return
            }
            if (!native.isReady) { toast("Fixed 60 fps session unavailable. Change lens or frame rate."); return }
            val withAudio = !silent && prefs.getBoolean("audio", true)
            if (withAudio && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2); return
            }
            recordingStarting = true; paused = false; sensorFps = null
            recordingHud.text = "00:00"; showNotice(""); haptic(); updateCaptureUi()
            native.startRecording(withAudio, targetRotation)
            return
        }
        recording?.let {
            recordingStopping = true; it.stop(); updateCaptureUi(); return
        }
        val v = video ?: return
        val connected = camera ?: return
        val plan = activeVideoPlan
        val recordingQuality = activeQuality
        val recordingFps = activeFps.upper
        val withAudio = !silent && prefs.getBoolean("audio", true)
        if (withAudio && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2); return
        }
        val startGeneration = ++recordStartGeneration
        recordingStarting = true
        paused = false
        sensorFps = null
        slowSensorWindows = 0
        cadenceRetried = false
        recordingHud.text = "00:00"
        haptic()
        updateCaptureUi()

        var launched = false
        fun begin() {
            if (launched || startGeneration != recordStartGeneration || !recordingStarting || isDestroyed || isFinishing ||
                camera !== connected || video !== v || mode != "Video" ||
                !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) return
            launched = true
            try {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, "bitCamera_${System.currentTimeMillis()}.mp4")
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/bitCamera")
                }
                val out = MediaStoreOutputOptions.Builder(contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
                    .setContentValues(values).build()
                val pending = v.output.prepareRecording(this, out)
                recording = (if (withAudio) pending.withAudioEnabled() else pending).start(ContextCompat.getMainExecutor(this)) { event ->
                    when(event) {
                        is VideoRecordEvent.Start -> {
                            recordingStarting = false
                            sensorFps = null
                            slowSensorWindows = 0
                            updateCaptureUi(); startDot()
                            // The recording template may be applied after preview.
                            // Retain the advertised cadence after the encoder starts.
                            applyRecordingCadence(connected, plan, "encoder started")
                        }
                        is VideoRecordEvent.Pause -> { paused = true; stopDot(); updateCaptureUi() }
                        is VideoRecordEvent.Resume -> {
                            paused = false; sensorFps = null; slowSensorWindows = 0
                            startDot(); updateCaptureUi()
                            applyRecordingCadence(connected, plan, "recording resumed")
                        }
                        is VideoRecordEvent.Status -> {
                            val sec = event.recordingStats.recordedDurationNanos / 1_000_000_000L
                            recordingHud.text = if (sec >= 3600) String.format(Locale.US, "%d:%02d:%02d", sec/3600, sec/60%60, sec%60)
                                else String.format(Locale.US, "%02d:%02d", sec / 60, sec % 60)
                        }
                        is VideoRecordEvent.Finalize -> {
                            recording = null; recordingStarting = false; recordingStopping = false; paused = false
                            sensorFps = null; slowSensorWindows = 0; stopDot(); updateCaptureUi()
                            if (!event.hasError()) {
                                val uri = event.outputResults.outputUri
                                lastUri(uri)
                                verifySavedVideo(uri, recordingQuality, recordingFps)
                            } else toast("Recording ended with error ${event.error}")
                        }
                        else -> {}
                    }
                }
            } catch(e: Exception) {
                recording = null; recordingStarting = false; recordingStopping = false; paused = false
                sensorFps = null; stopDot(); updateCaptureUi()
                toast(e.message ?: "Recording unavailable")
            }
        }

        // Usually completes after a couple of camera frames. Do not hang the
        // record button if the HAL doesn't acknowledge the repeating request.
        applyRecordingCadence(connected, plan, "before recording", ::begin)
        handler.postDelayed({ begin() }, 800)
    }

    private fun verifySavedVideo(uri: Uri, quality: Quality, targetFps: Int) {
        if (isDestroyed || worker.isShutdown || uri == Uri.EMPTY) return
        worker.execute {
            val description = runCatching {
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(this, uri, null)
                    val track = (0 until extractor.trackCount).firstOrNull { index ->
                        extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
                    } ?: error("Missing video track")
                    val format = extractor.getTrackFormat(track)
                    val width = format.getInteger(MediaFormat.KEY_WIDTH)
                    val height = format.getInteger(MediaFormat.KEY_HEIGHT)
                    val longSide = max(width, height)
                    val shortSide = min(width, height)
                    extractor.selectTrack(track)
                    var count = 0
                    var first = Long.MAX_VALUE
                    var last = Long.MIN_VALUE
                    val times = mutableListOf<Long>()
                    // Measure the entire encoded stream, not just its nominal metadata or opening seconds.
                    while (extractor.sampleTime >= 0) {
                        val time = extractor.sampleTime
                        first = min(first, time); last = max(last, time)
                        times.add(time)
                        count++
                        if (!extractor.advance()) break
                    }
                    val measured = if (count >= 5 && last > first) (count-1) * 1_000_000.0 / (last-first) else null
                    val actual = "${longSide}×${shortSide}" + (measured?.let { " · ~${it.roundToInt()} fps" } ?: "")
                    val nominal = runCatching { format.getInteger(MediaFormat.KEY_FRAME_RATE) }.getOrNull()
                    Log.i("BitCameraVideo", "Saved $actual; requested=${targetFps}fps, track metadata=${nominal ?: "unknown"}fps")
                    val resolutionMismatch = when (quality) {
                        Quality.UHD -> longSide < 3840 || shortSide < 2160
                        Quality.FHD -> longSide < 1920 || shortSide < 1080
                        Quality.HD -> longSide < 1280 || shortSide < 720
                        else -> false
                    }
                    val fpsMismatch = measured != null && measured < targetFps * (if (targetFps == 60) .95 else .90)
                    val gaps = times.distinct().sorted().zipWithNext { a, b -> b - a }
                    val cadenceIssues = targetFps == 60 && gaps.size >= 20 && gaps.count { it > 25_000L } > gaps.size * .08
                    when {
                        targetFps == 60 && measured == null -> "Saved $actual · too short to verify 60 fps"
                        targetFps == 60 && (fpsMismatch || cadenceIssues) -> "Saved $actual · 60 fps lock not achieved"
                        resolutionMismatch || fpsMismatch -> "Saved $actual (camera limited output)"
                        cadenceIssues -> "Saved $actual (variable frame timing)"
                        else -> "Saved $actual"
                    }
                } finally { extractor.release() }
            }.getOrDefault("Video saved · stream details unavailable")
            handler.post { if (!isDestroyed) toast(description) }
        }
    }

    private fun togglePause() {
        if (recordingStarting || recordingStopping) return
        strictSession?.let { if (strictRecording) { it.togglePause(); haptic() }; return }
        val r = recording ?: return
        runCatching { if (paused) r.resume() else r.pause(); haptic() }.onFailure { toast("Recording control unavailable") }
    }

    private fun startDot() {
        stopDot()
        dotAnimation = ValueAnimator.ofFloat(1f, .35f).apply {
            duration = 800; repeatCount = ValueAnimator.INFINITE; repeatMode = ValueAnimator.REVERSE
            addUpdateListener { recordingDot.alpha = it.animatedValue as Float }; start()
        }
    }
    private fun stopDot() { dotAnimation?.cancel(); dotAnimation = null; recordingDot.alpha = 1f }

    private fun updateCaptureUi() {
        if (!::shutter.isInitialized) return
        shutter.setRecording(activeRecording)
        shutter.contentDescription = if (mode != "Video") "Take photo" else if (activeRecording) "Stop recording" else "Start recording"
        sideControl.kind = if (!activeRecording) "switch" else if (paused) "play" else "pause"
        sideControl.contentDescription = if (!activeRecording) "Switch camera" else if (paused) "Resume recording" else "Pause recording"
        sideControl.alpha = if (recordingStarting || recordingStopping) .4f else 1f
        sideControl.invalidate()
        gallery.animate().alpha(if (activeRecording) .3f else 1f).setDuration(160).start()
        hud.visibility = if (activeRecording) View.VISIBLE else View.GONE
        recordingDot.background = bg(if (paused) muted else coral, 9)
        updateModes(false); updateTop()
        shutter.invalidate()
    }

    private fun take() {
        if (locked) return
        val c = capture ?: return
        busy = true
        val generation = ++captureGeneration
        val delay = listOf(0, 2, 5, 10)[prefs.getInt("timer", 0).coerceIn(0, 3)]
        fun captureNow() {
            if (isFinishing || isDestroyed || generation != captureGeneration) { busy = false; return }
            showNotice("")
            shade.animate().cancel(); shade.alpha = .8f; shade.animate().alpha(0f).setDuration(180).start()
            haptic()
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "bitCamera_${System.currentTimeMillis()}.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/bitCamera")
            }
            val out = ImageCapture.OutputFileOptions.Builder(contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values).build()
            c.takePicture(out, ContextCompat.getMainExecutor(this), object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                    busy = false; lastUri(result.savedUri); showNotice(""); toast("Photo saved")
                }
                override fun onError(exception: ImageCaptureException) { busy = false; showNotice(""); toast("Capture failed: ${exception.message}") }
            })
        }
        if (delay == 0) captureNow()
        else {
            fun tick(remaining: Int) {
                if (generation != captureGeneration) return
                if (remaining == 0) captureNow() else {
                    showNotice("Capturing in ${remaining}s")
                    handler.postDelayed({ tick(remaining-1) }, 1000)
                }
            }
            tick(delay)
        }
    }

    private fun updateThumbnail() {
        if (!::galleryImage.isInitialized || isDestroyed || worker.isShutdown) return
        val uri = last ?: return
        val image = galleryImage
        worker.execute {
            val thumb = runCatching { contentResolver.loadThumbnail(uri, Size(dp(108), dp(108)), null) }.getOrNull()
            handler.post {
                if (isDestroyed || galleryImage !== image || last != uri) return@post
                if (thumb != null) { image.setImageBitmap(thumb); image.visibility = View.VISIBLE; image.alpha = 0f; image.animate().alpha(1f).setDuration(220).start() }
                else image.visibility = View.GONE
            }
        }
    }

    private fun openLast() {
        val uri = last ?: run { toast("Capture a photo or video first"); return }
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, contentResolver.getType(uri)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }.onFailure { toast("No compatible gallery available") }
    }

    private inner class CaptureButton : View(this@MainActivity) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var morph = 0f
        private var morphTarget = 0f
        private var animator: ValueAnimator? = null
        init { isClickable = true; isFocusable = true; setForceDarkAllowed(false); setLayerType(View.LAYER_TYPE_SOFTWARE, null) }
        fun setRecording(active: Boolean) {
            val target = if (active) 1f else 0f
            if (morphTarget == target) return
            morphTarget = target
            animator?.cancel()
            animator = ValueAnimator.ofFloat(morph, target).apply {
                duration = 240; interpolator = DecelerateInterpolator()
                addUpdateListener { morph = it.animatedValue as Float; invalidate() }; start()
            }
        }
        override fun onDraw(c: Canvas) {
            val x = width/2f; val y = height/2f; val r = min(x, y) - dp(4)
            paint.style = Paint.Style.STROKE; paint.strokeWidth = dp(2).toFloat()
            paint.color = Color.WHITE
            c.drawCircle(x, y, r, paint)
            paint.style = Paint.Style.FILL
            paint.color = if (mode == "Video") coral else Color.WHITE
            val half = (r-dp(5)) * (1f-morph) + dp(15)*morph
            val corner = half*(1f-morph) + dp(5)*morph
            c.drawRoundRect(RectF(x-half, y-half, x+half, y+half), corner, corner, paint)
        }
        override fun onTouchEvent(e: MotionEvent): Boolean {
            when(e.actionMasked) {
                MotionEvent.ACTION_DOWN -> animate().scaleX(.9f).scaleY(.9f).setDuration(85).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> animate().scaleX(1f).scaleY(1f).setDuration(180).start()
            }
            return super.onTouchEvent(e)
        }
    }

    private inner class IconControl(var kind: String, description: String, action: () -> Unit) : View(this@MainActivity) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 1.9f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        init { background = ripple(Color.TRANSPARENT, 23); setForceDarkAllowed(false); setLayerType(View.LAYER_TYPE_SOFTWARE, null); contentDescription = description; isFocusable = true; setOnClickListener { action() } }
        override fun onDraw(c: Canvas) {
            c.save(); c.translate(width/2f, height/2f); c.scale(dp(24)/24f, dp(24)/24f)
            p.style = Paint.Style.STROKE
            when(kind) {
                "quick" -> {
                    c.drawRoundRect(RectF(-9f,-6f,6f,6f),2f,2f,p)
                    c.drawCircle(-1.5f,0f,3f,p)
                    c.drawLines(floatArrayOf(9f,-1f,12f,2f,12f,2f,15f,-1f),p)
                }
                "settings" -> for(i in -1..1) {
                    val v = i*7f; val knob = if(i == 0) 4f else -4f
                    c.drawLine(-10f,v,knob-3,v,p); c.drawLine(knob+3,v,10f,v,p); c.drawCircle(knob,v,2.5f,p)
                }
                "switch" -> {
                    c.drawArc(RectF(-9f,-9f,9f,9f),205f,145f,false,p); c.drawArc(RectF(-9f,-9f,9f,9f),25f,145f,false,p)
                    c.drawLines(floatArrayOf(9f,-3f,9f,-9f,9f,-3f,3f,-3f,-9f,3f,-9f,9f,-9f,3f,-3f,3f),p)
                }
                "pause" -> { p.strokeWidth = 3.5f; c.drawLine(-4f,-7f,-4f,7f,p); c.drawLine(4f,-7f,4f,7f,p); p.strokeWidth=1.9f }
                "play" -> { p.style=Paint.Style.FILL; val path=Path().apply { moveTo(-5f,-9f); lineTo(9f,0f);lineTo(-5f,9f);close() };c.drawPath(path,p) }
                "exposure" -> {
                    c.drawCircle(0f,0f,4.6f,p)
                    for (i in 0..7) { val a=i*PI/4; c.drawLine((cos(a)*8).toFloat(),(sin(a)*8).toFloat(),(cos(a)*11).toFloat(),(sin(a)*11).toFloat(),p) }
                }
                else -> {
                    c.drawRoundRect(RectF(-10f,-9f,10f,9f),3f,3f,p); c.drawCircle(-4f,-3f,2f,p)
                    c.drawLines(floatArrayOf(-8f,7f,-1f,0f,-1f,0f,3f,4f,3f,4f,6f,1f,6f,1f,9f,4f),p)
                }
            }
            c.restore()
        }
    }

    private fun choose(title: String, key: String, items: Array<String>) {
        AlertDialog.Builder(this).setTitle(title).setSingleChoiceItems(items, prefs.getInt(key, 0)) { d, i ->
            prefs.edit().putInt(key, i).apply(); d.dismiss(); updateTop(); if (key == "ratio") bind()
        }.setNegativeButton("Cancel", null).show()
    }

    private fun settings() {
        val dialog = Dialog(this, R.style.BitCameraTheme)
        val page = column().apply { setBackgroundColor(ink); setForceDarkAllowed(false); setPadding(dp(16), dp(12), dp(16), dp(12)) }
        val bar = row()
        val back = chip("‹") { dialog.dismiss() }.apply { contentDescription = "Back"; textSize = 25f }
        bar.addView(back, LinearLayout.LayoutParams(dp(44), dp(44)))
        bar.addView(label("Camera settings", 23f).apply { gravity=Gravity.CENTER_VERTICAL; setPadding(dp(14),0,0,0) })
        page.addView(bar)
        val scroll = ScrollView(this).apply { isFillViewport = true; clipToPadding = false }
        val list = column().apply { setPadding(0, dp(4), 0, dp(24)) }
        scroll.addView(list); page.addView(scroll, LinearLayout.LayoutParams(-1,0,1f))
        var group = column()
        fun section(name: String) {
            list.addView(label(name, 14f, accent).apply { gravity = Gravity.START; setPadding(dp(12), dp(22), 0, dp(10)) })
            group = column().apply { background = bg(surface, 22); clipToOutline = true }
            list.addView(group)
        }
        fun item(name: String, description: String): LinearLayout {
            if (group.childCount > 0) group.addView(View(this).apply { setBackgroundColor(0xff343b3d.toInt()) }, LinearLayout.LayoutParams(-1, dp(1)).apply { leftMargin=dp(16);rightMargin=dp(16) })
            val r = row().apply { setPadding(dp(16),dp(14),dp(16),dp(14)); minimumHeight=dp(64) }
            val words = column(); words.addView(label(name,16f).apply {gravity=Gravity.START})
            words.addView(label(description,13f,muted).apply { gravity=Gravity.START;setPadding(0,dp(5),0,0) })
            r.addView(words, LinearLayout.LayoutParams(0,-2,1f));group.addView(r);return r
        }
        fun choice(name: String,key: String, options: Array<String>) {
            val r=item(name,options[prefs.getInt(key,0).coerceIn(options.indices)])
            val summary=(r.getChildAt(0) as LinearLayout).getChildAt(1) as TextView
            r.addView(label("›",24f,muted))
            r.setOnClickListener {
                AlertDialog.Builder(this).setTitle(name).setSingleChoiceItems(options,prefs.getInt(key,0)) { d,i ->
                    prefs.edit().putInt(key,i).apply();summary.text=options[i];d.dismiss()
                }.setNegativeButton("Cancel",null).show()
            }
        }
        fun toggle(name:String,description:String,key:String,def:Boolean) {
            val r=item(name,description)
            val sw=Switch(this).apply {
                isChecked=prefs.getBoolean(key,def);contentDescription=name
                thumbTintList=ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked),intArrayOf()),intArrayOf(ink,muted))
                trackTintList=ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked),intArrayOf()),intArrayOf(accent,0xff576064.toInt()))
                setOnCheckedChangeListener { _,v -> prefs.edit().putBoolean(key,v).apply() }
            }
            r.addView(sw); r.setOnClickListener{sw.isChecked=!sw.isChecked}
        }
        section("Photos")
        choice("Aspect ratio","ratio",arrayOf("4:3","16:9"))
        choice("Timer","timer",arrayOf("Off","2 seconds","5 seconds","10 seconds"))
        toggle("Prioritize capture speed","Reduce the delay between photos","speed",false)
        section("Video")
        val resolutionRow = item("Video resolution", qualityName(wantedQuality()))
        val resolutionSummary = (resolutionRow.getChildAt(0) as LinearLayout).getChildAt(1) as TextView
        resolutionRow.addView(label("›",24f,muted))
        val fpsRow = item("Frame rate", "${wantedFps()} fps")
        val fpsSummary = (fpsRow.getChildAt(0) as LinearLayout).getChildAt(1) as TextView
        fpsRow.addView(label("›",24f,muted))
        val refreshVideoSettings = {
            resolutionSummary.text = qualityName(wantedQuality())
            fpsSummary.text = "${wantedFps()} fps"
        }
        resolutionRow.setOnClickListener { selectVideoQuality(false, refreshVideoSettings) }
        fpsRow.setOnClickListener { selectVideoFps(false, refreshVideoSettings) }
        toggle("Record sound","Use the microphone when recording","audio",true)
        section("Viewfinder")
        toggle("Grid lines","Show a rule of thirds grid","grid",false)
        toggle("Compatibility preview","Use an alternative preview surface","compat",true)
        toggle("Keep display bright","Keep the camera screen at full brightness","bright",true)
        section("Controls")
        toggle("Shutter haptics","Use tactile feedback for camera controls","haptics",true)
        toggle("Volume keys","Use volume buttons to capture","volume",true)
        dialog.setContentView(page)
        dialog.setOnDismissListener { applyBrightness(); screen(); bind() }
        dialog.show()
        dialog.window?.decorView?.setForceDarkAllowed(false)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (prefs.getBoolean("volume",true) && (keyCode==KeyEvent.KEYCODE_VOLUME_UP || keyCode==KeyEvent.KEYCODE_VOLUME_DOWN)) {
            if(event.repeatCount==0) { if(mode=="Video") record() else take() }; return true
        }
        return super.onKeyDown(keyCode,event)
    }

    override fun onResume() {
        super.onResume()
        if (::shade.isInitialized && provider != null && !activeRecording && (camera == null || shade.alpha > .7f || mode == "Video")) {
            handler.post { if (!isFinishing && !isDestroyed && !binding && !activeRecording) bind() }
        }
    }

    override fun onStop() {
        val wasBinding = binding
        bindGeneration++
        recordStartGeneration++
        strictSession?.let { native ->
            strictSession = null; strictRecording = false
            native.close(); removeFixedSurface()
            recordingStarting = false; recordingStopping = false; paused = false
            sensorFps = null; stopDot(); updateCaptureUi()
        }
        if (recordingStarting && recording == null) {
            recordingStarting = false
            sensorFps = null
            updateCaptureUi()
        }
        if (wasBinding) binding = false
        captureGeneration++; busy = false
        if (::notice.isInitialized) showNotice("")
        recording?.let { if (!recordingStopping) { recordingStopping=true; it.stop() } }
        super.onStop()
    }
    override fun onDestroy() {
        quickPopup?.dismiss(); orientationListener?.disable(); dotAnimation?.cancel()
        strictSession?.close(); strictSession = null
        recording?.stop(); handler.removeCallbacksAndMessages(null); provider?.unbindAll(); worker.shutdown()
        super.onDestroy()
    }
}
