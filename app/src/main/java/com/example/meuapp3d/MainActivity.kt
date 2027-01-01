package com.example.meuapp3d

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.usb.UsbDevice
import android.os.Bundle
import android.os.Environment
import android.util.Log
import android.view.Surface
import android.view.TextureView
import android.widget.Button
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.serenegiant.usb.UVCCamera
import android.media.MediaScannerConnection
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity(), UsbCameraManager.CameraListener {

    private lateinit var mTextureView: TextureView
    private lateinit var btnPhoto: android.widget.ImageButton
    private lateinit var btnRecord: android.widget.ImageButton
    private lateinit var mCameraManager: UsbCameraManager

    // Camera source: the USB stereo camera, or one of the phone's own cameras
    private lateinit var mPhoneCamera: PhoneCameraManager
    private var inputSurface: Surface? = null
    private var cameraSourcePref = "usb" // "usb" or "phone:<logical>[:<physical>]"
    private var fallbackToPhone = true
    private var phoneCameraActive = false // the live stream comes from a phone camera
    private var phoneFallbackActive = false // ...and it was opened automatically
    private var activePhoneSource: PhoneCameraManager.Source? = null
    // The stream we want on screen right now, so it can be reopened when the app
    // comes back to the foreground (Android revokes camera access in the background).
    private var phoneWantedKey: String? = null
    private var phoneWantedFallback = false
    private var inForeground = false
    private var selfieMirror = true // mirror the front camera preview, like a selfie camera

    private val REQUIRED_PERMISSIONS = mutableListOf(
        Manifest.permission.CAMERA,
        Manifest.permission.RECORD_AUDIO
    ).apply {
        if (android.os.Build.VERSION.SDK_INT <= android.os.Build.VERSION_CODES.P) {
             add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.READ_MEDIA_IMAGES)
            add(Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            add(Manifest.permission.HIGH_SAMPLING_RATE_SENSORS)
        }
    }.toTypedArray()

    private lateinit var btnSelectDevice: android.widget.ImageButton
    private lateinit var mCameraRenderer: CameraRenderer
    private var currentParallaxH = 0f
    private var currentParallaxV = 0f
    private var photoSaveFormat = CameraRenderer.SAVE_FORMAT_SBS
    private var videoSaveFormat = CameraRenderer.SAVE_FORMAT_SBS
    private var currentWidth = 640
    private var currentHeight = 480
    private var currentFps = 30
    private var streamFormatIdx = 0 // 0 = MJPEG, 1 = YUV
    private var is3DActive = false

    // EIS Variables
    private var isEisActive = false
    private var sensorManager: android.hardware.SensorManager? = null
    private var gyroSensor: android.hardware.Sensor? = null
    private var currentGyroX = 0f
    private var currentGyroY = 0f
    private var gyroTimestamp: Long = 0
    
    // Gyro Ring Buffer for Delay sync
    private var gyroDelayFrames = 0
    private val MAX_GYRO_DELAY = 60
    private val gyroRingBufferX = FloatArray(MAX_GYRO_DELAY + 1)
    private val gyroRingBufferY = FloatArray(MAX_GYRO_DELAY + 1)
    private var gyroRingWriteIndex = 0

    private val gyroListener = object : android.hardware.SensorEventListener {
        override fun onSensorChanged(event: android.hardware.SensorEvent) {
            if (!isEisActive || !is3DActive) return

            if (gyroTimestamp != 0L) {
                // Time difference in seconds
                val dt = (event.timestamp - gyroTimestamp) * 1.0f / 1000000000.0f
                
                // Sensor axes might varying depending on device rotation
                // event.values[0] = pitch (x), event.values[1] = yaw (y)
                // We're negating them based on orientation, but empirical testing
                // might be needed. Let's start with direct rotation.
                val axisX = event.values[0]
                val axisY = event.values[1]
                
                // Integrate angular speed with time (inverted directions to counter-act shake)
                currentGyroX -= axisX * dt
                currentGyroY += axisY * dt
                
                // Damping factor (High-pass filter essentially) to return to center
                currentGyroX *= 0.95f
                currentGyroY *= 0.95f
                
                // Write to Ring Buffer
                gyroRingBufferX[gyroRingWriteIndex] = currentGyroX
                gyroRingBufferY[gyroRingWriteIndex] = currentGyroY
                
                // Calculate read index based on delay
                var readIndex = gyroRingWriteIndex - gyroDelayFrames
                if (readIndex < 0) readIndex += (MAX_GYRO_DELAY + 1)
                
                // Advance write index
                gyroRingWriteIndex = (gyroRingWriteIndex + 1) % (MAX_GYRO_DELAY + 1)
                
                // Pass delayed offsets to renderer
                // Empirical multiplier to match field of view (e.g. 0.4f)
                val delayedX = gyroRingBufferX[readIndex]
                val delayedY = gyroRingBufferY[readIndex]
                mCameraRenderer.setEisOffset(delayedX * 0.4f, delayedY * 0.4f)
            }
            gyroTimestamp = event.timestamp
        }
        override fun onAccuracyChanged(sensor: android.hardware.Sensor?, accuracy: Int) {}
    }

    private lateinit var layBatteryLevel: android.widget.LinearLayout
    private lateinit var txtBatteryLevel: android.widget.TextView
    private var isShowBattery = true
    private val batteryReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
            if (intent.action == android.content.Intent.ACTION_BATTERY_CHANGED) {
                val level = intent.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
                val scale = intent.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1)
                if (level != -1 && scale != -1) {
                    val batteryPct = level * 100 / scale
                    txtBatteryLevel.text = "$batteryPct%"
                    
                    // Alerta visual de bateria baixa
                    if (batteryPct <= 15) {
                        txtBatteryLevel.setTextColor(android.graphics.Color.RED)
                    } else {
                        txtBatteryLevel.setTextColor(android.graphics.Color.WHITE)
                    }
                }
            }
        }
    }
    private var isAnaglyph3D = false
    private var isSwapped = false
    private var isRecording = false
    private var mCurrentVideoFile: File? = null
    private var isAutoExposure = true // Auto by default
    private var recordingStartTime = 0L
    private var recordingTimer: android.os.Handler? = null
    private var recordingTimerRunnable: Runnable? = null

    private lateinit var txtRecordTimer: android.widget.TextView
    private lateinit var progressCapture: android.widget.ProgressBar
    private lateinit var progressRecord: android.widget.ProgressBar
    private var btnRecordPulsingAnimator: android.animation.ObjectAnimator? = null
    
    private var isUiHidden = false
    private lateinit var gestureDetector: android.view.GestureDetector

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Diag.init(this)
        Diag.log("activity", "onCreate instances=${savedInstanceState != null}")
        try {
            (getSystemService(android.hardware.display.DisplayManager::class.java))
                ?.registerDisplayListener(displayListener, android.os.Handler(android.os.Looper.getMainLooper()))
        } catch (_: Exception) {
        }
        
        gestureDetector = android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: android.view.MotionEvent): Boolean {
                toggleUIVisibility()
                return true
            }
            override fun onSingleTapConfirmed(e: android.view.MotionEvent): Boolean {
                return checkAndClosePanels(e.rawX, e.rawY)
            }
        })

        
        mCameraRenderer = CameraRenderer(object : CameraRenderer.RendererListener {
             override fun onSurfaceCreated(inputSurface: Surface) {
                 runOnUiThread { onInputSurfaceReady(inputSurface) }
             }
             override fun onRendererError(message: String) {
                 runOnUiThread { onCameraError(message) }
             }
             override fun onPreviewGeometry(rect: android.graphics.RectF, eyeSplit: Boolean) {
                 runOnUiThread {
                     findViewById<GridOverlayView?>(R.id.gridOverlay)?.setPreviewGeometry(rect, eyeSplit)
                 }
             }
        }, this)
        
        val prefs = getSharedPreferences("MeuApp3D_Prefs", MODE_PRIVATE)
        val savedVignette = prefs.getFloat("vignette_strength", 0.0f)
        mCameraRenderer.setVignetteStrength(savedVignette)
        mCameraRenderer.set2DEye(prefs.getInt("2d_eye", 1))
        colorGrade = ColorPresets.loadGrade(this)
        mCameraRenderer.setColorGrade(colorGrade)
        
        gyroDelayFrames = prefs.getInt("gyro_delay_frames", 15) // Default is 15 frames of delay

        cameraSourcePref = prefs.getString("camera_source", "usb") ?: "usb"
        fallbackToPhone = prefs.getBoolean("fallback_phone", true)
        selfieMirror = prefs.getBoolean("selfie_mirror", true)

        mPhoneCamera = PhoneCameraManager(this, object : PhoneCameraManager.Listener {
            override fun onPhoneCameraConnected(
                source: PhoneCameraManager.Source, width: Int, height: Int, rotationDeg: Int
            ) {
                runOnUiThread { handlePhoneCameraConnected(source, width, height, rotationDeg) }
            }

            override fun onPhoneCameraDisconnected() {
                runOnUiThread {
                    phoneCameraActive = false
                    activePhoneSource = null
                    refreshSettingsRows()
                }
            }

            override fun onPhoneCameraError(error: String) {
                // The system disconnects the camera when the app is backgrounded; that is
                // not something to shout about, it just gets reopened on the way back in.
                Diag.log("phone", "error while inForeground=$inForeground: $error")
                if (!inForeground) return
                runOnUiThread { onCameraError("Phone camera: $error") }
            }
        })
        
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable -> 
             Log.e(TAG, "CRASH: ${throwable.message}", throwable)
             runOnUiThread {
                try {
                    val stackTrace = java.io.StringWriter().also { throwable.printStackTrace(java.io.PrintWriter(it)) }.toString()
                    val message = "Error: ${throwable.message}\n\n$stackTrace"
                    
                    android.app.AlertDialog.Builder(this, R.style.MonochromaticDialogTheme)
                        .setTitle("Oops! An error occurred")
                        .setMessage(message.take(3000))
                        .setPositiveButton("Copy Error") { _, _ ->
                            val clipboard = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                            val clip = android.content.ClipData.newPlainText("Crash Logs", message)
                            clipboard.setPrimaryClip(clip)
                            showCustomToast("Error copied")
                            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                                android.os.Process.killProcess(android.os.Process.myPid())
                                System.exit(10)
                            }, 1000)
                        }
                        .setNegativeButton("Close App") { _, _ ->
                            android.os.Process.killProcess(android.os.Process.myPid())
                            System.exit(10)
                        }
                        .setCancelable(false)
                        .show()
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to show crash dialog", e)
                    android.os.Process.killProcess(android.os.Process.myPid())
                    System.exit(10)
                }
             }
        }

        setContentView(R.layout.activity_main)

        mTextureView = findViewById(R.id.cameraTextureView)
        btnPhoto = findViewById(R.id.btnCapturePhoto)
        btnRecord = findViewById(R.id.btnRecordVideo)
        txtBatteryLevel = findViewById(R.id.txtBatteryLevel)
        layBatteryLevel = findViewById(R.id.layBatteryLevel)
        
        isShowBattery = getSharedPreferences("MeuApp3D_Prefs", MODE_PRIVATE).getBoolean("show_battery", true)
        layBatteryLevel.visibility = if (isShowBattery) android.view.View.VISIBLE else android.view.View.GONE
        
        btnSelectDevice = findViewById(R.id.btnSelectDevice)
        
        // Initialize SensorManager for EIS
        sensorManager = getSystemService(android.content.Context.SENSOR_SERVICE) as android.hardware.SensorManager
        gyroSensor = sensorManager?.getDefaultSensor(android.hardware.Sensor.TYPE_GYROSCOPE)

        try {
            mCameraManager = UsbCameraManager(this, this)
            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
                    mCameraManager.register()
            }
            
            setupUI()
            setupParallaxAdjustment()
            setupCameraControls()
            setupMediaActions()
        } catch (e: Throwable) {
            Log.e(TAG, "Error initializing CameraManager", e)
            val stackTrace = java.io.StringWriter().also { e.printStackTrace(java.io.PrintWriter(it)) }.toString()
            
            val scrollView = android.widget.ScrollView(this)
            val textView = android.widget.TextView(this).apply {
                text = "Error: ${e.message}\n\n$stackTrace"
                setPadding(50, 50, 50, 50)
                setTextIsSelectable(true)
            }
            scrollView.addView(textView)

            android.app.AlertDialog.Builder(this, R.style.MonochromaticDialogTheme)
                .setTitle("Fatal Error on Startup")
                .setView(scrollView)
                .setPositiveButton("Copy") { _, _ ->
                        val clipboard = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        val clip = android.content.ClipData.newPlainText("Crash Logs", stackTrace)
                        clipboard.setPrimaryClip(clip)
                }
                .setNegativeButton("Close") { _, _ -> finish() }
                .setCancelable(false)
                .show()
        }

        mTextureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                mCameraRenderer.start(surface, width, height)
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                inputSurface = null
                if (::mPhoneCamera.isInitialized) mPhoneCamera.close()
                phoneCameraActive = false
                phoneFallbackActive = false
                activePhoneSource = null
                mCameraRenderer.stop()
                if (::mCameraManager.isInitialized) {
                    mCameraManager.setPreviewSurface(null)
                }
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
        }
        
        mTextureView.setOnTouchListener { _, event ->
            gestureDetector.onTouchEvent(event)
            // Return true here allows the GestureDetector to receive subsequent 
            // ACTION_UP events required for a double tap recognition.
            true
        }

        if (mTextureView.isAvailable) {
            mCameraRenderer.start(mTextureView.surfaceTexture!!, mTextureView.width, mTextureView.height)
        }
    }

    private fun setupUI() {
        if (!::mCameraManager.isInitialized) return
        
        txtRecordTimer = findViewById(R.id.txtRecordTimer)
        progressCapture = findViewById(R.id.progressCapture)
        progressRecord = findViewById(R.id.progressRecord)
        btnSelectDevice.setOnClickListener { showSourcePicker() }


        findViewById<android.widget.ImageButton>(R.id.btnAdvancedSettings).setOnClickListener {
            showAdvancedSettingsDialog()
        }

        findViewById<android.view.View>(R.id.btnSelfieMirror)?.setOnClickListener {
            toggleSelfieMirror()
        }

        findViewById<android.view.View>(R.id.btnOpenGallery).setOnClickListener {
            openGalleryFolder()
        }


        val btn3DAdjust = findViewById<android.widget.ImageButton>(R.id.btn3DAdjust)
        val parallaxPanel = findViewById<android.widget.LinearLayout>(R.id.parallaxControlPanel)
        
        findViewById<android.view.View>(R.id.btn3DAdjust).setOnClickListener {
            // Toggle Parallax Panel
            val panel = findViewById<android.view.View>(R.id.parallaxControlPanel)
            val fineSlider = findViewById<android.view.View>(R.id.layoutParallaxFine)
            
            if (panel.visibility == android.view.View.VISIBLE) {
                panel.visibility = android.view.View.GONE
                // Show fine slider if 3D is active
                if (is3DActive) {
                    fineSlider.visibility = android.view.View.VISIBLE
                }
            } else {
                panel.visibility = android.view.View.VISIBLE
                // Hide fine slider to avoid clutter
                fineSlider.visibility = android.view.View.GONE
            }
        }
        

        findViewById<android.widget.SeekBar>(R.id.seekBarParallaxH).setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                // 50 is center (0 shift). Range -0.2 to 0.2 approx?
                // Let's make it -0.4 to 0.4 (increased range)
                val shift = (progress - 50) / 125f 
                currentParallaxH = shift
                mCameraRenderer.setParallax(currentParallaxH, currentParallaxV)
                saveCameraSetting("parallax_h", currentParallaxH)
            }
            override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) {}
        })

        findViewById<android.widget.SeekBar>(R.id.seekBarParallaxV).setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                // Increased range: +/- 0.8 instead of +/- 0.2
                val shift = (progress - 50) / 60f
                currentParallaxV = shift
                mCameraRenderer.setParallax(currentParallaxH, currentParallaxV)
                saveCameraSetting("parallax_v", currentParallaxV)
            }
            override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) {}
        })

        findViewById<android.view.View>(R.id.btnResetParallax).setOnClickListener {
            // Reset parallax to 0
            currentParallaxH = 0f
            currentParallaxV = 0f
            mCameraRenderer.setParallax(0f, 0f)
            saveCameraSetting("parallax_h", 0f)
            saveCameraSetting("parallax_v", 0f)
            
            // Reset SeekBars to center
            findViewById<android.widget.SeekBar>(R.id.seekBarParallaxH).progress = 50
            findViewById<android.widget.SeekBar>(R.id.seekBarParallaxV).progress = 50
            
            // showCustomToast("Parallax Reset")
        }


        // Dismiss panels on outside touch
        findViewById<android.view.ViewGroup>(android.R.id.content).setOnTouchListener { _, event ->
            if (event.action == android.view.MotionEvent.ACTION_DOWN) {
                checkAndClosePanels(event.rawX, event.rawY)
            }
            false 
        }

        // Restore the last used mode (2D is the default)
        applyPersistedMode()

        // Aspect stretch lives in Advanced Settings too
        val prefs = getSharedPreferences("MeuApp3D_Prefs", MODE_PRIVATE)
        mCameraRenderer.setStretchToRatio(prefs.getBoolean("aspect_stretch", false))
        gridMode = prefs.getInt("grid_mode", 0)
        findViewById<GridOverlayView>(R.id.gridOverlay).mode = gridMode
    }

    // The "+" button lists everything that can feed the preview: a plugged-in USB
    // camera comes first, then the phone's own lenses.
    private fun showSourcePicker() {
        val usbDevices = try {
            if (::mCameraManager.isInitialized) mCameraManager.getUsbDeviceList() else emptyList()
        } catch (e: Exception) {
            emptyList()
        }
        val phoneList = phoneSources()
        if (usbDevices.isEmpty() && phoneList.isEmpty()) {
            showCustomToast("No cameras found")
            return
        }

        val labels = ArrayList<String>(usbDevices.size + phoneList.size)
        usbDevices.forEach { labels.add("USB camera \u00b7 ${it.deviceName} (${it.vendorId}:${it.productId})") }
        phoneList.forEach { labels.add("Phone \u00b7 ${it.label}") }

        var current = android.widget.ListView.INVALID_POSITION
        if (phoneCameraActive) {
            val key = activePhoneSource?.key
            val idx = phoneList.indexOfFirst { it.key == key }
            if (idx >= 0) current = usbDevices.size + idx
        } else if (cameraSourcePref.startsWith("phone:")) {
            val idx = phoneList.indexOfFirst { it.key == cameraSourcePref }
            if (idx >= 0) current = usbDevices.size + idx
        } else if (::mCameraManager.isInitialized && mCameraManager.isCameraConnected()) {
            val id = mCameraManager.getCameraIdentifier()
            val idx = usbDevices.indexOfFirst { "${it.vendorId}_${it.productId}" == id }
            if (idx >= 0) current = idx
        }

        val builder = android.app.AlertDialog.Builder(this, R.style.MonochromaticDialogTheme)
            .setTitle("Select Camera")
            .setNegativeButton("Cancel", null)
        if (current >= 0) {
            builder.setSingleChoiceItems(labels.toTypedArray(), current) { dlg, which ->
                dlg.dismiss()
                pickSource(which, usbDevices, phoneList)
            }
        } else {
            builder.setItems(labels.toTypedArray()) { dlg, which ->
                dlg.dismiss()
                pickSource(which, usbDevices, phoneList)
            }
        }
        builder.show()
    }

    private fun pickSource(
        which: Int,
        usbDevices: List<UsbDevice>,
        phoneList: List<PhoneCameraManager.Source>
    ) {
        if (which < usbDevices.size) {
            val device = usbDevices[which]
            // Picking a USB device makes the USB camera the active source
            switchToUsbSourceFromPicker()
            mCameraManager.connectDevice(device)
            showCustomToast("Connecting to ${device.deviceName}...")
        } else {
            val idx = which - usbDevices.size
            if (idx in phoneList.indices) selectCameraSource(phoneList[idx].key)
        }
    }

    // ---- 2D / 3D mode split -------------------------------------------------

    private fun enter3DMode(isAnaglyph: Boolean, persist: Boolean = true, force: Boolean = false) {
        if (!force && (phoneCameraActive || !stereoCapable())) {
            showCustomToast("3D needs the USB stereo camera")
            return
        }
        isAnaglyph3D = isAnaglyph
        is3DActive = true

        if (isAnaglyph) {
            photoSaveFormat = CameraRenderer.SAVE_FORMAT_ANAGLYPH
            videoSaveFormat = CameraRenderer.SAVE_FORMAT_ANAGLYPH
            // Anaglyph always outputs one 16:9 frame, so the aspect is forced
            mCameraRenderer.setAspectRatio(1.777f)
            currentAspectRatioIndex = aspectIndexForLabel("16:9")
            updateAspectLabel("16:9")
        } else {
            photoSaveFormat = CameraRenderer.SAVE_FORMAT_SBS
            videoSaveFormat = CameraRenderer.SAVE_FORMAT_SBS
            applySavedAspect()
        }
        mCameraRenderer.setMode(if (isAnaglyph) 2 else 1)

        applyModeVisibility()
        if (persist) saveMode()
    }

    private fun enter2DMode(persist: Boolean = true) {
        is3DActive = false
        isAnaglyph3D = false
        mCameraRenderer.setMode(0)
        photoSaveFormat = CameraRenderer.SAVE_FORMAT_2D
        videoSaveFormat = CameraRenderer.SAVE_FORMAT_2D
        applySavedAspect()

        applyModeVisibility()
        if (persist) saveMode()
    }

    // Shows/hides the controls that only make sense in one of the two modes.

    // 3D needs two lenses side by side in the stream: the USB stereo camera delivers a
    // pair wider than 1.8:1. The phone's own cameras are single lenses, one at a time.
    private fun stereoCapable(): Boolean {
        if (phoneCameraActive) return false
        if (!::mCameraManager.isInitialized || !mCameraManager.isCameraConnected()) return false
        return currentHeight > 0 && currentWidth.toFloat() / currentHeight.toFloat() > 1.8f
    }

    private fun modeLabel(): String = when {
        isAnaglyph3D -> "3D Anaglyph"
        is3DActive -> "3D SBS"
        mCameraRenderer.get2DEye() == 2 -> "2D Right lens"
        else -> "2D Left lens"
    }

    private fun set2DEyePref(eye: Int) {
        mCameraRenderer.set2DEye(eye)
        getSharedPreferences("MeuApp3D_Prefs", MODE_PRIVATE).edit()
            .putInt("2d_eye", eye)
            .apply()
    }

    // ---- Camera source: USB stereo camera or the phone's own cameras --------

    private fun onInputSurfaceReady(surface: Surface) {
        inputSurface = surface
        routePreviewSurface()
    }

    // Hands the renderer's input surface to the selected source. With USB selected but
    // nothing connected, an enabled fallback puts the phone's main rear camera on screen.
    private fun routePreviewSurface() {
        val surface = inputSurface ?: return
        if (cameraSourcePref.startsWith("phone:")) {
            mCameraManager.setPreviewSurface(null)
            openPhoneSource(cameraSourcePref, fallback = false)
        } else {
            mCameraManager.setPreviewSurface(surface)
            if (fallbackToPhone && !mCameraManager.isCameraConnected() && !phoneCameraActive) {
                val key = defaultPhoneSourceKey()
                if (key != null) {
                    phoneFallbackActive = true
                    openPhoneSource(key, fallback = true)
                }
            }
        }
    }

    private fun openPhoneSource(key: String, fallback: Boolean) {
        val surface = inputSurface ?: return
        if (!::mPhoneCamera.isInitialized) return
        val sources = phoneSources()
        val chosen = sources.firstOrNull { it.key == key } ?: sources.firstOrNull()
        if (chosen == null) {
            showCustomToast("No phone camera reported by this device")
            return
        }
        phoneFallbackActive = fallback
        // Remembered so the stream can be reopened when the app returns to the front
        phoneWantedKey = chosen.key
        phoneWantedFallback = fallback
        mCameraManager.setPreviewSurface(null)
        mCameraRenderer.setColorGrade(colorGrade)
        mPhoneCamera.open(chosen, surface) { w, h -> mCameraRenderer.setInputBufferSize(w, h) }
        refreshSettingsRows()
    }

    private fun handlePhoneCameraConnected(
        source: PhoneCameraManager.Source, width: Int, height: Int, rotationDeg: Int
    ) {
        val was3D = is3DActive
        phoneCameraActive = true
        activePhoneSource = source
        mCurrentCameraId = "phone_" + source.key.replace(':', '_')
        currentWidth = width
        currentHeight = height
        mCameraRenderer.setInputRotation(rotationDeg)
        // Front preview mirrors like the stock camera app; the rear lenses stay as shot.
        mCameraRenderer.setInputMirror(source.front && selfieMirror)
        mCameraRenderer.setCameraSize(width, height)
        mCameraRenderer.setColorGrade(colorGrade)
        if (was3D) {
            // One lens cannot produce a stereo pair
            enter2DMode(persist = false)
        }
        val prefix = if (phoneFallbackActive) "No USB camera \u2014 using" else "Phone camera:"
        val suffix = if (was3D) " (single lens \u2014 2D mode)" else ""
        showCustomToast("$prefix ${source.label}$suffix")
        refreshSettingsRows()
    }

    // On-screen selfie mirror button: only while the front phone camera is on screen.
    private fun updateMirrorButton() {
        val btn = findViewById<android.view.View>(R.id.btnSelfieMirror) ?: return
        val show = phoneCameraActive && activePhoneSource?.front == true
        btn.visibility = if (show) android.view.View.VISIBLE else android.view.View.GONE
        btn.alpha = if (selfieMirror) 1f else 0.42f
        btn.isSelected = selfieMirror
    }

    private fun toggleSelfieMirror() {
        selfieMirror = !selfieMirror
        getSharedPreferences("MeuApp3D_Prefs", MODE_PRIVATE).edit()
            .putBoolean("selfie_mirror", selfieMirror)
            .apply()
        if (phoneCameraActive && activePhoneSource?.front == true) {
            mCameraRenderer.setInputMirror(selfieMirror)
            showCustomToast(if (selfieMirror) "Selfie mirror: on" else "Selfie mirror: off")
        }
        updateMirrorButton()
    }

    // The activity is not recreated on rotation (configChanges in the manifest), and
    // flipping the phone end-for-end in landscape doesn't even change its configuration,
    // so watch the display itself and recompute the phone camera's orientation.
    private val displayListener = object : android.hardware.display.DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            refreshPhoneRotation("display changed")
        }
    }

    private fun refreshPhoneRotation(why: String) {
        if (!phoneCameraActive) return
        val source = activePhoneSource ?: return
        if (!::mPhoneCamera.isInitialized) return
        val deg = mPhoneCamera.rotationFor(source)
        mCameraRenderer.setInputRotation(deg)
        Diag.log("phone", "$why -> input rotation $deg")
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshPhoneRotation("configuration changed")
    }

    private fun phoneSources(): List<PhoneCameraManager.Source> {
        if (!::mPhoneCamera.isInitialized) return emptyList()
        return try {
            mPhoneCamera.listSources()
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun defaultPhoneSourceKey(): String? = phoneSources().firstOrNull()?.key

    private fun phoneSourceLabel(key: String): String =
        phoneSources().firstOrNull { it.key == key }?.label ?: "Phone camera"

    private fun cameraSourceSummary(): String = when {
        cameraSourcePref.startsWith("phone:") ->
            phoneSourceLabel(cameraSourcePref)
        phoneCameraActive && activePhoneSource != null ->
            "${activePhoneSource!!.label} (fallback)"
        else -> "USB stereo camera"
    }

    // Called from the USB device picker: the user just chose a USB device, so that is
    // the source now. Stops any phone stream first.
    private fun switchToUsbSourceFromPicker() {
        if (cameraSourcePref != "usb") {
            cameraSourcePref = "usb"
            getSharedPreferences("MeuApp3D_Prefs", MODE_PRIVATE).edit()
                .putString("camera_source", "usb")
                .apply()
        }
        phoneFallbackActive = false
        phoneCameraActive = false
        activePhoneSource = null
        phoneWantedKey = null
        if (::mPhoneCamera.isInitialized) mPhoneCamera.close()
        mCameraRenderer.setInputRotation(0)
        refreshSettingsRows()
    }

    private fun selectCameraSource(source: String) {
        cameraSourcePref = source
        getSharedPreferences("MeuApp3D_Prefs", MODE_PRIVATE).edit()
            .putString("camera_source", source)
            .apply()
        if (source == "usb") {
            phoneFallbackActive = false
            phoneCameraActive = false
            activePhoneSource = null
            phoneWantedKey = null
            if (::mPhoneCamera.isInitialized) mPhoneCamera.close()
            mCameraRenderer.setInputRotation(0)
            inputSurface?.let { mCameraManager.setPreviewSurface(it) }
            showCustomToast("Camera source: USB")
        } else {
            mCameraManager.setPreviewSurface(null)
            openPhoneSource(source, fallback = false)
        }
        refreshSettingsRows()
    }

    private fun showCameraSourceDialog() {
        val sources = phoneSources()
        val labels = ArrayList<String>(sources.size + 1)
        labels.add("USB stereo camera (UVC)")
        sources.forEach { labels.add(it.label) }
        val current = if (cameraSourcePref.startsWith("phone:")) {
            val idx = sources.indexOfFirst { it.key == cameraSourcePref }
            if (idx >= 0) idx + 1 else 0
        } else 0
        android.app.AlertDialog.Builder(this, R.style.MonochromaticDialogTheme)
            .setTitle("Camera Source")
            .setSingleChoiceItems(labels.toTypedArray(), current) { dlg, which ->
                dlg.dismiss()
                if (which == 0) selectCameraSource("usb")
                else selectCameraSource(sources[which - 1].key)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun togglePhoneFallback() {
        fallbackToPhone = !fallbackToPhone
        getSharedPreferences("MeuApp3D_Prefs", MODE_PRIVATE).edit()
            .putBoolean("fallback_phone", fallbackToPhone)
            .apply()
        showCustomToast(if (fallbackToPhone) "Phone fallback: on" else "Phone fallback: off")
        // Switching it on while USB is selected with nothing attached shows the phone now
        if (fallbackToPhone && cameraSourcePref == "usb" && inputSurface != null &&
            !mCameraManager.isCameraConnected() && !phoneCameraActive
        ) {
            defaultPhoneSourceKey()?.let {
                phoneFallbackActive = true
                openPhoneSource(it, fallback = true)
            }
        }
        // Switching it off while the fallback stream is live drops the phone camera;
        // the preview goes back to waiting for the USB device.
        if (!fallbackToPhone && phoneFallbackActive && cameraSourcePref == "usb") {
            phoneFallbackActive = false
            phoneCameraActive = false
            activePhoneSource = null
            phoneWantedKey = null
            if (::mPhoneCamera.isInitialized) mPhoneCamera.close()
            mCameraRenderer.setInputRotation(0)
            mCameraRenderer.setInputMirror(false)
        }
        refreshSettingsRows()
    }

    // Mode picker lives in the settings menu now (the HUD toggle is gone)
    // ---- Advanced Settings -------------------------------------------------
    // The list lives in a custom adapter so each row shows what it does:
    // a chevron for rows that open another dialog, a Switch for toggles, and
    // the current value as a summary line instead of being baked into the label.

    private var settingsAdapter: SettingsListAdapter? = null

    private fun showAdvancedSettingsDialog() {
        val adapter = SettingsListAdapter(this) { actionId ->
            handleSettingAction(actionId)
            refreshSettingsRows()
        }
        settingsAdapter = adapter
        adapter.submit(buildSettingRows())
        android.app.AlertDialog.Builder(this, R.style.MonochromaticDialogTheme)
            .setTitle("Advanced Settings")
            .setAdapter(adapter, null)
            .setNegativeButton("Close", null)
            .setOnDismissListener { settingsAdapter = null }
            .show()
    }

    private fun refreshSettingsRows() {
        settingsAdapter?.submit(buildSettingRows())
        updateMirrorButton()
    }

    private fun settingHeader(label: String) =
        SettingsListAdapter.Row(SettingsListAdapter.KIND_HEADER, label)

    private fun settingDialog(
        title: String, summary: String?, actionId: Int, enabled: Boolean = true
    ) = SettingsListAdapter.Row(
        SettingsListAdapter.KIND_DIALOG, title, summary, actionId, enabled = enabled
    )

    private fun settingAction(title: String, summary: String?, actionId: Int) =
        SettingsListAdapter.Row(SettingsListAdapter.KIND_ACTION, title, summary, actionId)

    private fun settingToggle(title: String, summary: String?, actionId: Int, checked: Boolean) =
        SettingsListAdapter.Row(SettingsListAdapter.KIND_SWITCH, title, summary, actionId, checked)

    private fun buildSettingRows(): List<SettingsListAdapter.Row> {
        val photoFormatStr = when (photoSaveFormat) {
            CameraRenderer.SAVE_FORMAT_SBS -> "Side by side"
            CameraRenderer.SAVE_FORMAT_ANAGLYPH -> "Anaglyph"
            CameraRenderer.SAVE_FORMAT_DUAL -> "Dual L/R (2 files)"
            CameraRenderer.SAVE_FORMAT_2D -> "2D single lens"
            else -> if (isAnaglyph3D) "Anaglyph" else "Side by side"
        }
        val videoFormatStr = when (videoSaveFormat) {
            CameraRenderer.SAVE_FORMAT_SBS -> "Side by side"
            CameraRenderer.SAVE_FORMAT_ANAGLYPH -> "Anaglyph"
            CameraRenderer.SAVE_FORMAT_2D -> "2D single lens"
            else -> if (isAnaglyph3D) "Anaglyph" else "Side by side"
        }

        val rows = mutableListOf<SettingsListAdapter.Row>()

        rows.add(settingHeader("CAPTURE"))
        rows.add(settingDialog("Camera source", cameraSourceSummary(), 18))
        if (!cameraSourcePref.startsWith("phone:")) {
            rows.add(
                settingToggle(
                    "Phone fallback",
                    "Use the phone camera when no USB camera is connected",
                    19, fallbackToPhone
                )
            )
        }
        // 3D needs two lenses on one stream (the USB stereo camera). With anything else
        // on screen the row is dimmed, and it comes back on the last 3D choice used.
        if (stereoCapable()) {
            rows.add(settingDialog("Mode", modeLabel(), 16))
        } else {
            rows.add(
                settingDialog(
                    "Mode", "Needs the USB stereo camera", 16, enabled = false
                )
            )
        }
        if (!phoneCameraActive) {
            rows.add(settingDialog("Resolution", "${currentWidth} \u00d7 ${currentHeight}", 0))
            rows.add(settingDialog("Frame rate", "$currentFps fps", 1))
            rows.add(settingDialog("Stream format", if (streamFormatIdx == 0) "MJPEG" else "YUV", 4))
        }
        if (is3DActive) {
            rows.add(settingDialog("3D photo format", photoFormatStr, 2))
            rows.add(settingDialog("3D video format", videoFormatStr, 3))
        }

        rows.add(settingHeader("VIEW"))
        rows.add(settingDialog("Aspect ratio", aspectRatios[currentAspectRatioIndex].second, 14))
        rows.add(settingToggle("Aspect stretch", "Stretch instead of cropping", 15, mCameraRenderer.isStretchToRatio()))
        rows.add(settingDialog("Composition grid", gridLabel(gridMode), 17))
        rows.add(settingToggle("Rotate camera 180\u00b0", null, 9, mCameraRenderer.isRotate180()))

        rows.add(settingHeader("STABILIZATION"))
        rows.add(settingToggle("Digital EIS", "Electronic image stabilization", 6, isEisActive))
        rows.add(settingDialog("EIS gyro sync", "$gyroDelayFrames frames", 7))

        rows.add(settingHeader("TOOLS"))
        rows.add(settingAction("Focus assistant", "3x zoom for 20 seconds", 5))
        rows.add(settingToggle("Battery indicator", null, 8, isShowBattery))
        rows.add(settingAction("Reset camera memory", "Forget this camera's saved settings", 10))
        rows.add(settingDialog("Camera capabilities", "Diagnostic report", 11))
        rows.add(settingDialog("USB probe", "All USB devices", 12))

        return rows
    }

    private fun handleSettingAction(actionId: Int) {
        when (actionId) {
            16 -> if (stereoCapable()) showModeDialog() else showCustomToast("3D needs the USB stereo camera")
            17 -> showGridDialog()
            18 -> showCameraSourceDialog()
            19 -> togglePhoneFallback()
            0 -> showResolutionDialog()
            1 -> showFpsDialog()
            14 -> showAspectRatioDialog()
            15 -> toggleStretchToRatio()
            2 -> showPhotoFormatDialog()
            3 -> showVideoFormatDialog()
            4 -> showStreamFormatDialog()
            5 -> {
                // Focus Assistant
                mCameraRenderer.setDigitalZoom(3.0f)
                showCustomToast("Focus zoom (3x) enabled. Resets in 20s.")
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    mCameraRenderer.setDigitalZoom(1.0f)
                    showCustomToast("Focus: zoom reset")
                }, 20000)
            }
            6 -> {
                isEisActive = !isEisActive
                mCameraRenderer.setEisActive(isEisActive)
                // Reset gyro integrators
                currentGyroX = 0f
                currentGyroY = 0f
                gyroTimestamp = 0L
                showCustomToast(if (isEisActive) "EIS: stabilization on" else "EIS: off")
            }
            7 -> showGyroDelayDialog()
            8 -> {
                isShowBattery = !isShowBattery
                layBatteryLevel.visibility = if (isShowBattery) android.view.View.VISIBLE else android.view.View.GONE
                getSharedPreferences("MeuApp3D_Prefs", MODE_PRIVATE).edit()
                    .putBoolean("show_battery", isShowBattery)
                    .apply()
                showCustomToast(if (isShowBattery) "Battery indicator: visible" else "Battery indicator: hidden")
            }
            9 -> {
                val isRotated = mCameraRenderer.isRotate180()
                mCameraRenderer.setRotate180(!isRotated)
                saveCameraSetting("rotate180", !isRotated)
                showCustomToast(if (!isRotated) "Camera rotated 180\u00b0" else "Camera normal")
            }
            10 -> resetCameraSettingsMem()
            11 -> showReportDialog("Camera Capabilities Report", mCameraManager.getCapabilitiesReport())
            12 -> {
                showCustomToast("Probing USB devices...")
                Thread {
                    val report = try {
                        mCameraManager.getUsbProbeReport()
                    } catch (e: Exception) {
                        "Probe failed: ${e.message}"
                    }
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            showReportDialog("USB Probe", report)
                        }
                    }
                }.start()
            }
        }
    }

    private fun showModeDialog() {
        val options = arrayOf(
            "2D - Left lens",
            "2D - Right lens",
            "3D - Side by Side (SBS)",
            "3D - Anaglyph (Red/Cyan)"
        )
        val current = when {
            isAnaglyph3D -> 3
            is3DActive -> 2
            mCameraRenderer.get2DEye() == 2 -> 1
            else -> 0
        }
        android.app.AlertDialog.Builder(this, R.style.MonochromaticDialogTheme)
            .setTitle("Capture Mode")
            .setSingleChoiceItems(options, current) { dlg, which ->
                when (which) {
                    0 -> { set2DEyePref(1); enter2DMode() }
                    1 -> { set2DEyePref(2); enter2DMode() }
                    2 -> enter3DMode(false)
                    3 -> enter3DMode(true)
                }
                refreshSettingsRows()
                dlg.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun gridLabel(mode: Int): String = when (mode) {
        1 -> "Thirds"
        2 -> "Golden"
        else -> "Off"
    }

    private fun showGridDialog() {
        val options = arrayOf("Off", "Rule of thirds", "Golden ratio")
        android.app.AlertDialog.Builder(this, R.style.MonochromaticDialogTheme)
            .setTitle("Composition Grid")
            .setSingleChoiceItems(options, gridMode) { dlg, which ->
                gridMode = which
                findViewById<GridOverlayView>(R.id.gridOverlay).mode = which
                getSharedPreferences("MeuApp3D_Prefs", MODE_PRIVATE).edit()
                    .putInt("grid_mode", which)
                    .apply()
                showCustomToast("Grid: ${gridLabel(which)}")
                refreshSettingsRows()
                dlg.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun applyModeVisibility() {
        val v = if (is3DActive) android.view.View.VISIBLE else android.view.View.GONE
        val stereoOnly = listOf(
            R.id.btn3DAdjust,
            R.id.btnResetParallax,
            R.id.btnSwapLeftRight,
            R.id.panel_menu_vignette
        )
        stereoOnly.forEach { id ->
            findViewById<android.view.View>(id)?.visibility = v
        }
        // Parallax panel starts collapsed; its fine slider lives under it in 3D only
        findViewById<android.view.View>(R.id.parallaxControlPanel)?.visibility = android.view.View.GONE
        findViewById<android.view.View>(R.id.layoutParallaxFine)?.visibility =
            if (is3DActive && !isUiHidden) android.view.View.VISIBLE else android.view.View.GONE
    }

    private fun saveMode() {
        val edit = getSharedPreferences("MeuApp3D_Prefs", MODE_PRIVATE).edit()
            .putBoolean("mode_3d", is3DActive)
            .putBoolean("mode_anaglyph", is3DActive && isAnaglyph3D)
        // Remember which 3D option was picked even after dropping back to 2D, so a
        // stereo camera coming back feels like it did last time (SBS if never chosen).
        if (is3DActive) edit.putBoolean("last_3d_anaglyph", isAnaglyph3D)
        edit.apply()
    }

    private fun applyPersistedMode() {
        val prefs = getSharedPreferences("MeuApp3D_Prefs", MODE_PRIVATE)
        if (prefs.getBoolean("mode_3d", false)) {
            enter3DMode(
                prefs.getBoolean("last_3d_anaglyph", prefs.getBoolean("mode_anaglyph", false)),
                persist = false, force = true
            )
        } else {
            enter2DMode(persist = false)
        }
    }

    // A camera just came online: turn 3D back on only if this source can do it and the
    // last time a 3D mode was in use; a single-lens stream gets 2D.
    private fun restoreModeForCamera() {
        val prefs = getSharedPreferences("MeuApp3D_Prefs", MODE_PRIVATE)
        if (stereoCapable()) {
            if (prefs.getBoolean("mode_3d", false)) {
                val anaglyph = prefs.getBoolean("last_3d_anaglyph", prefs.getBoolean("mode_anaglyph", false))
                if (!is3DActive || isAnaglyph3D != anaglyph) {
                    enter3DMode(anaglyph, persist = false, force = true)
                }
            }
        } else if (is3DActive) {
            // One lens cannot produce a stereo pair
            enter2DMode(persist = false)
        }
        refreshSettingsRows()
    }

    private fun checkAndClosePanels(rawX: Float, rawY: Float): Boolean {
        val panels = listOf(
            findViewById<android.view.View>(R.id.parallaxControlPanel),
            findViewById<android.view.View>(R.id.layoutCameraSettingsMenu),
            findViewById<android.view.View>(R.id.layoutCameraAdjustment)
        )
        
        var panelHandled = false
        panels.forEach { panel ->
            if (panel.visibility == android.view.View.VISIBLE) {
                val rect = android.graphics.Rect()
                panel.getGlobalVisibleRect(rect)
                if (!rect.contains(rawX.toInt(), rawY.toInt())) {
                     // Check opening buttons to avoid toggle flicker
                     val buttons = listOf(
                         findViewById<android.view.View>(R.id.btn3DAdjust),
                         findViewById<android.view.View>(R.id.btnCameraControls)
                     )
                     var clickedOnButton = false
                     buttons.forEach { btn ->
                         val btnRect = android.graphics.Rect()
                         btn.getGlobalVisibleRect(btnRect)
                         if (btnRect.contains(rawX.toInt(), rawY.toInt())) {
                             clickedOnButton = true
                         }
                     }
                     
                     if (!clickedOnButton) {
                        panel.visibility = android.view.View.GONE
                        panelHandled = true
                        
                        // Restore elements if all panels are gone
                        val p1 = findViewById<android.view.View>(R.id.parallaxControlPanel)
                        val p2 = findViewById<android.view.View>(R.id.layoutCameraSettingsMenu)
                        val p3 = findViewById<android.view.View>(R.id.layoutCameraAdjustment)
                        
                        if (p1.visibility == android.view.View.GONE &&
                            p2.visibility == android.view.View.GONE &&
                            p3.visibility == android.view.View.GONE) {
                            
                            if (is3DActive) {
                                findViewById<android.view.View>(R.id.layoutParallaxFine).visibility = android.view.View.VISIBLE
                            }
                            if (!isUiHidden) {
                                findViewById<android.view.View>(R.id.btnOpenGallery).visibility = android.view.View.VISIBLE
                            }
                        }
                     }
                }
            }
        }
        return panelHandled
    }

    private fun toggleUIVisibility() {
        val uiElements = listOf(
            R.id.btnSelectDevice,
            R.id.btnAdvancedSettings,
            R.id.txtBatteryLevel,
            R.id.btnCameraControls,
            R.id.btnOpenGallery,
            R.id.btn3DAdjust,
            R.id.btnResetParallax,
            R.id.btnSwapLeftRight
        ).mapNotNull { findViewById<android.view.View>(it) }

        val panelsToHide = listOf(
            R.id.layoutCameraSettingsMenu,
            R.id.layoutCameraAdjustment,
            R.id.parallaxControlPanel,
            R.id.layoutParallaxFine
        ).mapNotNull { findViewById<android.view.View>(it) }

        isUiHidden = !isUiHidden

        if (isUiHidden) {
            // Hide main buttons
            uiElements.forEach { it.visibility = android.view.View.GONE }
            // Force the extra panels closed
            panelsToHide.forEach { it.visibility = android.view.View.GONE }
            showCustomToast("Interface hidden. Double-tap to restore.")
        } else {
            // Show main buttons
            uiElements.forEach { it.visibility = android.view.View.VISIBLE }
            
            // Re-apply the conditional visibility logic based on 3D mode
            if (!is3DActive) {
                findViewById<android.view.View>(R.id.btn3DAdjust).visibility = android.view.View.GONE // Hide the adjustment button when not in 3D
                findViewById<android.view.View>(R.id.btnResetParallax).visibility = android.view.View.GONE
                findViewById<android.view.View>(R.id.btnSwapLeftRight).visibility = android.view.View.GONE
                findViewById<android.view.View>(R.id.layoutParallaxFine).visibility = android.view.View.GONE // Parallax fine slider shouldn't appear in 2D
            } else {
                findViewById<android.view.View>(R.id.layoutParallaxFine).visibility = android.view.View.VISIBLE
            }
        }
    }

    
    private var currentAspectRatioIndex = 0
    private var gridMode = 0
    private val aspectRatios = arrayOf(
        Pair(0f, "AUTO"),
        Pair(1.0f, "1:1"),
        Pair(1.333f, "4:3"),
        Pair(1.5f, "3:2"),
        Pair(1.777f, "16:9"),
        Pair(2.35f, "21:9"),
        Pair(3.555f, "32:9")
    )

    // The aspect pill is gone from the HUD; the label is only shown in the settings menu.
    private fun updateAspectLabel(label: String) { /* no HUD label anymore */ }

    private fun aspectIndexForLabel(label: String): Int =
        aspectRatios.indexOfFirst { it.second == label }.let { if (it < 0) 0 else it }

    private fun applySavedAspect() {
        val idx = getSharedPreferences("MeuApp3D_Prefs", MODE_PRIVATE).getInt("aspect_idx", 0)
        applyAspectIndex(idx, persist = false)
    }

    private fun applyAspectIndex(index: Int, persist: Boolean = true) {
        currentAspectRatioIndex = index.coerceIn(0, aspectRatios.size - 1)
        val (ratio, label) = aspectRatios[currentAspectRatioIndex]
        mCameraRenderer.setAspectRatio(ratio)
        updateAspectLabel(label)
        refreshSettingsRows()
        if (persist) {
            getSharedPreferences("MeuApp3D_Prefs", MODE_PRIVATE).edit()
                .putInt("aspect_idx", currentAspectRatioIndex)
                .apply()
        }
    }

    private fun showAspectRatioDialog() {
        val labels = aspectRatios.map { it.second }.toTypedArray()
        android.app.AlertDialog.Builder(this, R.style.MonochromaticDialogTheme)
            .setTitle("Aspect Ratio (crop)")
            .setSingleChoiceItems(labels, currentAspectRatioIndex) { dialog, which ->
                applyAspectIndex(which)
                dialog.dismiss()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun toggleStretchToRatio() {
        val stretch = !mCameraRenderer.isStretchToRatio()
        mCameraRenderer.setStretchToRatio(stretch)
        getSharedPreferences("MeuApp3D_Prefs", MODE_PRIVATE).edit()
            .putBoolean("aspect_stretch", stretch)
            .apply()
        showCustomToast(if (stretch) "Aspect: stretch frame" else "Aspect: crop frame")
        refreshSettingsRows()
    }
    

    // Is anything actually feeding the preview right now: the USB camera or a phone lens.
    private fun anyCameraLive(): Boolean =
        (::mCameraManager.isInitialized && mCameraManager.isCameraConnected()) || phoneCameraActive

    private fun setupMediaActions() {
        btnPhoto.setOnClickListener {
            if (allPermissionsGranted()) {
                if (!anyCameraLive()) {
                    showCustomToast("Connect a camera first")
                    return@setOnClickListener
                }
                
                val file = getOutputMediaFile(MEDIA_TYPE_IMAGE)
                if (file != null) {
                    try {
                        // White flash and processing circle
                        showFlashEffect()
                        showPhotoProcessingEffect()
                        
                        mCameraRenderer.capturePhoto(file, photoSaveFormat)
                        // showCustomToast("Capturing photo...")
                    } catch (e: Exception) {
                        showCustomToast("Error capturing: ${e.message}")
                        e.printStackTrace()
                    }
                } else {
                    showCustomToast("Error: Could not create file")
                }
            } else {
                ActivityCompat.requestPermissions(this, REQUIRED_PERMISSIONS, PERMISSION_REQUEST_CODE)
            }
        }

        btnRecord.setOnClickListener {
            if (allPermissionsGranted()) {
                if (isRecording) {
                    // STOP
                    mCameraRenderer.stopRecording()
                    isRecording = false
                    btnRecord.setImageResource(R.drawable.ic_videocam) // Back to cam icon
                    stopRecordingTimer()
                    
                    mCurrentVideoFile?.let { file ->
                        // showCustomToast("Saved: ${file.absolutePath}")
                        MediaScannerConnection.scanFile(this, arrayOf(file.absolutePath), arrayOf("video/mp4"), null)
                    }
                    mCurrentVideoFile = null
                } else {
                    // START
                    if (!anyCameraLive()) {
                        showCustomToast("Connect a camera first")
                        return@setOnClickListener
                    }
                    
                    val file = getOutputMediaFile(MEDIA_TYPE_VIDEO)
                    if (file != null) {
                        try {
                            val h = currentHeight
                            val (ratioVal, _) = aspectRatios[currentAspectRatioIndex]
                            val rawAspect = currentWidth.toFloat() / currentHeight.toFloat()
                            val aspect = if (ratioVal > 0) ratioVal
                                else if (videoSaveFormat == CameraRenderer.SAVE_FORMAT_2D && rawAspect > 1.8f) rawAspect / 2f
                                else rawAspect
                            var w = (h * aspect).toInt()
                            if (w % 2 != 0) w++
                            mCurrentVideoFile = file

                            mCameraRenderer.startRecording(file, w, h, videoSaveFormat)
                            isRecording = true
                            btnRecord.setImageResource(R.drawable.ic_stop) // Change to red stop square
                            startRecordingTimer()
                        } catch (e: Exception) {
                            showCustomToast("Error starting: ${e.message}")
                            e.printStackTrace()
                        }
                    } else {
                        showCustomToast("Error: Could not create file. Check permissions.")
                    }
                }
            } else {
                showCustomToast("Permissions required! Check settings.")
                ActivityCompat.requestPermissions(this, REQUIRED_PERMISSIONS, PERMISSION_REQUEST_CODE)
            }
        }

        if (!allPermissionsGranted()) {
            ActivityCompat.requestPermissions(this, REQUIRED_PERMISSIONS, PERMISSION_REQUEST_CODE)
        }
    }
    
    private var mCurrentCameraId: String? = null
    
    private fun getCameraPrefs() = getSharedPreferences("CameraPrefs", MODE_PRIVATE)
    
    private fun saveCameraSetting(key: String, value: Any) {
        val cameraId = mCurrentCameraId ?: return
        val prefs = getCameraPrefs()
        val editor = prefs.edit()
        val prefKey = "${cameraId}_$key"
        
        when (value) {
            is Int -> editor.putInt(prefKey, value)
            is Float -> editor.putFloat(prefKey, value)
            is Boolean -> editor.putBoolean(prefKey, value)
            is String -> editor.putString(prefKey, value)
        }
        editor.apply()
    }
    
    // Add missing import for OnSeekBarChangeListener if we refactor it later
    // but we can just use the existing logic
    
    private fun loadCameraSettings() {
        val cameraId = mCurrentCameraId ?: return
        val prefs = getCameraPrefs()
        
        // Settings with their default values. The default should match what the camera or app usually initializes with.
        
        // 1. Resolution & FPS
        val savedWidth = prefs.getInt("${cameraId}_width", -1)
        val savedHeight = prefs.getInt("${cameraId}_height", -1)
        val savedFps = prefs.getInt("${cameraId}_fps", 30)
        
        if (savedWidth != -1 && savedHeight != -1) {
             currentWidth = savedWidth
             currentHeight = savedHeight
             currentFps = savedFps
             mCameraManager.setResolution(currentWidth, currentHeight, currentFps)
             mCameraRenderer.setCameraSize(currentWidth, currentHeight)
        }
        
        // 2. Parallax
        currentBaseH = prefs.getFloat("${cameraId}_parallax_h", 0f)
        currentV = prefs.getFloat("${cameraId}_parallax_v", 0f)
        
        // Reset fine adjustments
        targetFineH = 0f
        currentSmoothFineH = 0f
        parallaxHandler.removeCallbacks(parallaxRunnable)
        findViewById<android.widget.SeekBar>(R.id.seekBarParallaxFine).progress = 50
        
        mCameraRenderer.setParallax(currentBaseH, currentV)
        findViewById<android.widget.SeekBar>(R.id.seekBarParallaxH).progress = ((currentBaseH / 0.002f) + 50f).toInt()
        findViewById<android.widget.SeekBar>(R.id.seekBarParallaxV).progress = ((currentV / 0.004f) + 50f).toInt()

        // 3. Rotation 180 (Flip Vertical/Horizontal)
        val rotate180 = prefs.getBoolean("${cameraId}_rotate180", false)
        mCameraRenderer.setRotate180(rotate180)
        
        // 4. Photo Format (Dual)
        if (is3DActive) {
            photoSaveFormat = prefs.getInt("${cameraId}_photo_format", CameraRenderer.SAVE_FORMAT_SBS)
            videoSaveFormat = prefs.getInt("${cameraId}_video_format", CameraRenderer.SAVE_FORMAT_SBS)
        } else {
            // Plain 2D view always saves a single-eye frame
            photoSaveFormat = CameraRenderer.SAVE_FORMAT_2D
            videoSaveFormat = CameraRenderer.SAVE_FORMAT_2D
        }
        
        // 5. Stream Format
        val streamFormat = prefs.getInt("${cameraId}_stream_format", UVCCamera.FRAME_FORMAT_MJPEG)
        streamFormatIdx = if (streamFormat == UVCCamera.FRAME_FORMAT_MJPEG) 0 else 1
        if (streamFormat != UVCCamera.FRAME_FORMAT_MJPEG) {
             mCameraManager.setPreviewFormat(streamFormat, currentWidth, currentHeight, currentFps)
        }
        
        // 6. Camera Parameters
        
        // Brightness
        if (prefs.contains("${cameraId}_brightness")) {
            mCameraManager.setBrightness(prefs.getInt("${cameraId}_brightness", 50))
        }
        // Contrast
        if (prefs.contains("${cameraId}_contrast")) {
            mCameraManager.setContrast(prefs.getInt("${cameraId}_contrast", 50))
        }
        // Saturation
        if (prefs.contains("${cameraId}_saturation")) {
            mCameraManager.setSaturation(prefs.getInt("${cameraId}_saturation", 50))
        }
        // Sharpness
        if (prefs.contains("${cameraId}_sharpness")) {
            mCameraManager.setSharpness(prefs.getInt("${cameraId}_sharpness", 50))
        }
        // Gamma
        if (prefs.contains("${cameraId}_gamma")) {
            mCameraManager.setGamma(prefs.getInt("${cameraId}_gamma", 50))
        }
        // Gain
        if (prefs.contains("${cameraId}_gain")) {
            mCameraManager.setGain(prefs.getInt("${cameraId}_gain", 50))
        }
        
        // Auto Hue
        if (prefs.contains("${cameraId}_auto_hue")) {
            mCameraManager.setAutoHue(prefs.getBoolean("${cameraId}_auto_hue", true))
            if (!prefs.getBoolean("${cameraId}_auto_hue", true) && prefs.contains("${cameraId}_hue")) {
                mCameraManager.setHue(prefs.getInt("${cameraId}_hue", 50))
            }
        }
        
        // Auto White Balance
        if (prefs.contains("${cameraId}_auto_wb")) {
            mCameraManager.setAutoWhiteBalanceTemp(prefs.getBoolean("${cameraId}_auto_wb", true))
            if (!prefs.getBoolean("${cameraId}_auto_wb", true) && prefs.contains("${cameraId}_wb")) {
                mCameraManager.setWhiteBalanceTemp(prefs.getInt("${cameraId}_wb", 50))
            }
        }
        
        // Auto Exposure
        if (prefs.contains("${cameraId}_auto_exposure")) {
            mCameraManager.setAutoExposureMode(prefs.getBoolean("${cameraId}_auto_exposure", true))
            if (!prefs.getBoolean("${cameraId}_auto_exposure", true) && prefs.contains("${cameraId}_exposure")) {
                mCameraManager.setExposureAbsolute(prefs.getInt("${cameraId}_exposure", 50))
            }
        }
        
        // Powerline Frequency
        if (prefs.contains("${cameraId}_powerline")) {
             mCameraManager.setPowerlineFrequency(prefs.getInt("${cameraId}_powerline", 0))
        }
        
        // WDR / Backlight Comp
        if (prefs.contains("${cameraId}_backlight")) {
             mCameraManager.setBacklightComp(prefs.getInt("${cameraId}_backlight", 0))
        }
        
        showCustomToast("Camera settings loaded.")
    }
    
    private fun resetCameraSettingsMem() {
        val cameraId = mCurrentCameraId ?: return
        val prefs = getCameraPrefs()
        val editor = prefs.edit()
        
        // Remove all keys for this camera
        prefs.all.keys.filter { it.startsWith("${cameraId}_") }.forEach {
            editor.remove(it)
        }
        editor.apply()
        
        mCameraManager.resetCameraParams() // Reset hardware
        
        // Reset local variables and UI
        currentBaseH = 0f
        currentV = 0f
        targetFineH = 0f
        currentSmoothFineH = 0f
        parallaxHandler.removeCallbacks(parallaxRunnable)
        
        mCameraRenderer.setParallax(0f, 0f)
        findViewById<android.widget.SeekBar>(R.id.seekBarParallaxH).progress = 50
        findViewById<android.widget.SeekBar>(R.id.seekBarParallaxV).progress = 50
        findViewById<android.widget.SeekBar>(R.id.seekBarParallaxFine).progress = 50
        
        mCameraRenderer.setRotate180(false)
        photoSaveFormat = if (is3DActive) CameraRenderer.SAVE_FORMAT_SBS else CameraRenderer.SAVE_FORMAT_2D
        videoSaveFormat = if (is3DActive) CameraRenderer.SAVE_FORMAT_SBS else CameraRenderer.SAVE_FORMAT_2D
        
        showCustomToast("Memory reset to defaults.")
    }

    override fun onResume() {
        super.onResume()
        inForeground = true
        hideSystemUI()
        registerReceiver(batteryReceiver, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        gyroSensor?.let { sensorManager?.registerListener(gyroListener, it, android.hardware.SensorManager.SENSOR_DELAY_GAME) }
        // The phone stream is closed in onStop (the OS takes camera access away from
        // background apps anyway), so bring back what was on screen.
        val key = phoneWantedKey
        if (!phoneCameraActive && key != null && inputSurface != null) {
            openPhoneSource(key, fallback = phoneWantedFallback)
        }
    }
    
    override fun onPause() {
        super.onPause()
        inForeground = false
        unregisterReceiver(batteryReceiver)
        sensorManager?.unregisterListener(gyroListener)
    }
    
    private fun hideSystemUI() {
        // Enables regular Immersive Mode.
        // For "lean back" mode, remove SYSTEM_UI_FLAG_IMMERSIVE.
        // Or for "sticky immersive," keep it.
        window.decorView.systemUiVisibility = (android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                // Set the content to appear under the system bars so that the
                // content doesn't resize when the system bars hide and show.
                or android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                // Hide the nav bar and status bar
                or android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or android.view.View.SYSTEM_UI_FLAG_FULLSCREEN)
    }

    private fun showResolutionDialog() {
        val sizes = mCameraManager.getSupportedResolutions().sortedWith(compareByDescending<com.serenegiant.usb.Size> { it.width }.thenByDescending { it.height })
        if (sizes.isEmpty()) {
            showCustomToast("No resolution available")
            return
        }
        val sizeStrings = sizes.map {
            val ratio = it.width.toFloat() / it.height.toFloat()
            val formatStr = if (ratio > 2.0f) "(Dual/3D)" else "(Mono/2D)"
            "${it.width}x${it.height} $formatStr"
        }.toTypedArray()
        android.app.AlertDialog.Builder(this, R.style.MonochromaticDialogTheme)
            .setTitle("Choose Resolution")
            .setItems(sizeStrings) { _, w ->
                val size = sizes[w]
                currentWidth = size.width
                currentHeight = size.height
                mCameraManager.setResolution(currentWidth, currentHeight, currentFps)
                mCameraRenderer.setCameraSize(currentWidth, currentHeight)
                refreshSettingsRows()
                // showCustomToast("Resolution: ${currentWidth}x${currentHeight}")
            }
            .show()
    }

    private fun showFpsDialog() {
        val fpsOptions = arrayOf("15", "30", "60", "120")
        android.app.AlertDialog.Builder(this, R.style.MonochromaticDialogTheme)
            .setTitle("Choose FPS")
            .setItems(fpsOptions) { _, w ->
                currentFps = fpsOptions[w].toInt()
                mCameraManager.setResolution(currentWidth, currentHeight, currentFps)
                refreshSettingsRows()
                // showCustomToast("FPS set to $currentFps")
            }
            .show()
    }

    private fun showPhotoFormatDialog() {
        if (!is3DActive) {
            showCustomToast("3D photo option is only available in 3D mode")
            return
        }
        val options = if (isAnaglyph3D) {
            arrayOf("Anaglyph (Default)", "SBS Side-by-Side (off-screen)", "DUAL L/R (2 files)")
        } else {
            arrayOf("SBS Side-by-Side (Default)", "DUAL L/R (2 files)")
        }
        
        android.app.AlertDialog.Builder(this, R.style.MonochromaticDialogTheme)
            .setTitle("3D Photo Format")
            .setItems(options) { _, which ->
                photoSaveFormat = if (isAnaglyph3D) {
                    when(which) {
                        0 -> CameraRenderer.SAVE_FORMAT_ANAGLYPH
                        1 -> CameraRenderer.SAVE_FORMAT_SBS
                        2 -> CameraRenderer.SAVE_FORMAT_DUAL
                        else -> CameraRenderer.SAVE_FORMAT_ANAGLYPH
                    }
                } else {
                    when(which) {
                        0 -> CameraRenderer.SAVE_FORMAT_SBS
                        1 -> CameraRenderer.SAVE_FORMAT_DUAL
                        else -> CameraRenderer.SAVE_FORMAT_SBS
                    }
                }
                saveCameraSetting("photo_format", photoSaveFormat)
                showCustomToast("Photo Format updated")
                refreshSettingsRows()
            }
            .show()
    }

    private fun showVideoFormatDialog() {
        if (!is3DActive) {
            showCustomToast("3D video option is only available in 3D mode")
            return
        }
        val options = if (isAnaglyph3D) {
            arrayOf("Anaglyph (Default)", "SBS Side-by-Side (off-screen)")
        } else {
            arrayOf("SBS Side-by-Side (Default)")
        }
        
        android.app.AlertDialog.Builder(this, R.style.MonochromaticDialogTheme)
            .setTitle("3D Video Format")
            .setItems(options) { _, which ->
                videoSaveFormat = if (isAnaglyph3D) {
                    when(which) {
                        0 -> CameraRenderer.SAVE_FORMAT_ANAGLYPH
                        1 -> CameraRenderer.SAVE_FORMAT_SBS
                        else -> CameraRenderer.SAVE_FORMAT_ANAGLYPH
                    }
                } else {
                    CameraRenderer.SAVE_FORMAT_SBS 
                }
                saveCameraSetting("video_format", videoSaveFormat)
                showCustomToast("Video Format updated")
                refreshSettingsRows()
            }
            .show()
    }

    private fun showStreamFormatDialog() {
        val formats = arrayOf("MJPEG", "YUV")
        android.app.AlertDialog.Builder(this, R.style.MonochromaticDialogTheme)
            .setTitle("Stream Format")
            .setItems(formats) { _, w ->
                val format = if (w == 0) UVCCamera.FRAME_FORMAT_MJPEG else UVCCamera.FRAME_FORMAT_YUYV
                if (::mCameraManager.isInitialized) {
                     mCameraManager.setPreviewFormat(format, currentWidth, currentHeight, currentFps)
                     // showCustomToast("Stream changed to ${formats[w]}")
                }
                streamFormatIdx = w
                refreshSettingsRows()
            }
            .show()
    }
    
    private fun showPowerlineFrequencyDialog() {
        val options = arrayOf("Off", "50Hz", "60Hz")
        android.app.AlertDialog.Builder(this, R.style.MonochromaticDialogTheme)
            .setTitle("Power Line Frequency (Anti-Banding)")
            .setItems(options) { _, which ->
                if (::mCameraManager.isInitialized) {
                    val actual = mCameraManager.setPowerlineFrequency(which)
                    val status = when(actual) {
                        -1 -> "Camera Off"
                        -2 -> "Not supported (read)"
                        -3 -> "Error"
                        else -> "Set: ${options.getOrElse(actual) { "Value $actual" }}"
                    }
                    showCustomToast(status)
                }
            }
            .show()
    }

    private fun setupCameraControls() {
        val btnCameraControls = findViewById<android.view.View>(R.id.btnCameraControls)
        val layoutMenu = findViewById<android.view.View>(R.id.layoutCameraSettingsMenu)
        val layoutAdjust = findViewById<android.view.View>(R.id.layoutCameraAdjustment)
        
        btnCameraControls.setOnClickListener {
            if (layoutMenu.visibility == android.view.View.VISIBLE || layoutAdjust.visibility == android.view.View.VISIBLE) {
                layoutMenu.visibility = android.view.View.GONE
                layoutAdjust.visibility = android.view.View.GONE
                // Restore elements
                if (is3DActive) {
                    findViewById<android.view.View>(R.id.layoutParallaxFine).visibility = android.view.View.VISIBLE
                }
                if (!isUiHidden) {
                    findViewById<android.view.View>(R.id.btnOpenGallery).visibility = android.view.View.VISIBLE
                }
            } else {
                showCameraSettingsPanel()
            }
        }
    }

    private fun showCameraSettingsPanel() {
        if (!::mCameraManager.isInitialized) return
        
        val layoutMenu = findViewById<android.view.View>(R.id.layoutCameraSettingsMenu)
        val layoutAdjust = findViewById<android.view.View>(R.id.layoutCameraAdjustment)
        
        layoutAdjust.visibility = android.view.View.GONE
        layoutMenu.visibility = android.view.View.VISIBLE
        
        // Hide other elements while menu is open
        findViewById<android.view.View>(R.id.layoutParallaxFine).visibility = android.view.View.GONE
        findViewById<android.view.View>(R.id.btnOpenGallery).visibility = android.view.View.GONE

        findViewById<android.view.View>(R.id.panel_menu_color).setOnClickListener {
            layoutMenu.visibility = android.view.View.GONE
            showColorPanel()
        }
        findViewById<android.view.View>(R.id.panel_menu_vignette).setOnClickListener {
            showCameraAdjustmentPanel("Vignette Compensation")
        }

        findViewById<android.view.View>(R.id.panel_btnResetAll).setOnClickListener {
            mCameraManager.resetCameraParams()
            colorGrade = ColorGrade()
            ColorPresets.setActivePreset(this, null)
            ColorPresets.saveGrade(this, colorGrade)
            mCameraRenderer.setColorGrade(colorGrade)
            showCustomToast("All parameters reset")
            layoutMenu.visibility = android.view.View.GONE // Optional: close on reset
        }
    }

    private fun showCameraAdjustmentPanel(parameterName: String) {
        if (!::mCameraManager.isInitialized) return

        val layoutMenu = findViewById<android.view.View>(R.id.layoutCameraSettingsMenu)
        val layoutAdjust = findViewById<android.view.View>(R.id.layoutCameraAdjustment)
        
        layoutMenu.visibility = android.view.View.GONE
        layoutAdjust.visibility = android.view.View.VISIBLE

        val tvTitle = findViewById<android.widget.TextView>(R.id.panel_adjustment_title)
        val seekBar = findViewById<android.widget.SeekBar>(R.id.panel_adjustment_seekbar)
        val tvValue = findViewById<android.widget.TextView>(R.id.panel_adjustment_value)
        val cbAuto = findViewById<android.widget.CheckBox>(R.id.panel_adjustment_auto)
        val rgPower = findViewById<android.widget.RadioGroup>(R.id.panel_rgPowerFreq)

        tvTitle.text = parameterName
        
        // Reset visibility and defaults
        seekBar.visibility = android.view.View.VISIBLE
        seekBar.isEnabled = true
        seekBar.max = 100 // Default max for most parameters
        tvValue.visibility = android.view.View.VISIBLE
        cbAuto.setOnCheckedChangeListener(null) // Clear previous listener to avoid state leaks
        cbAuto.visibility = android.view.View.GONE
        rgPower.visibility = android.view.View.GONE

        // Helper to bind logic based on parameter
        when (parameterName) {
            "Brightness" -> {
                val initial = mCameraManager.getBrightness()
                seekBar.progress = initial
                tvValue.text = "$initial%"
                seekBar.setOnSeekBarChangeListener(createSeekBarListener(tvValue) { 
                    mCameraManager.setBrightness(it)
                    saveCameraSetting("brightness", it)
                })
            }
            "Contrast" -> {
                val initial = mCameraManager.getContrast()
                seekBar.progress = initial
                tvValue.text = "$initial%"
                seekBar.setOnSeekBarChangeListener(createSeekBarListener(tvValue) { 
                    mCameraManager.setContrast(it)
                    saveCameraSetting("contrast", it)
                })
            }
            "Hue" -> {
                val initial = mCameraManager.getHue()
                seekBar.progress = initial
                tvValue.text = "$initial%"
                seekBar.setOnSeekBarChangeListener(createSeekBarListener(tvValue) { 
                    mCameraManager.setHue(it)
                    saveCameraSetting("hue", it)
                })
            }
            "WDR (Backlight)" -> {
                val initial = mCameraManager.getBacklightComp()
                seekBar.max = 1
                seekBar.progress = initial
                tvValue.text = if (initial == 1) "ON (1)" else "OFF (0)"
                seekBar.setOnSeekBarChangeListener(createSeekBarListener(tvValue) { 
                    tvValue.text = if (it == 1) "ON (1)" else "OFF (0)"
                    mCameraManager.setBacklightComp(it) 
                    saveCameraSetting("backlight", it)
                })
            }
            "Saturation" -> {
                val initial = mCameraManager.getSaturation()
                seekBar.progress = initial
                tvValue.text = "$initial%"
                seekBar.setOnSeekBarChangeListener(createSeekBarListener(tvValue) { 
                    mCameraManager.setSaturation(it)
                    saveCameraSetting("saturation", it)
                })
            }
            "Sharpness" -> {
                val initial = mCameraManager.getSharpness()
                seekBar.progress = initial
                tvValue.text = "$initial%"
                seekBar.setOnSeekBarChangeListener(createSeekBarListener(tvValue) { 
                    mCameraManager.setSharpness(it)
                    saveCameraSetting("sharpness", it)
                })
            }
            "Gamma" -> {
                val initial = mCameraManager.getGamma()
                seekBar.progress = initial
                tvValue.text = "$initial%"
                seekBar.setOnSeekBarChangeListener(createSeekBarListener(tvValue) { 
                    mCameraManager.setGamma(it)
                    saveCameraSetting("gamma", it)
                })
            }
            "White Balance" -> {
                val initial = mCameraManager.getWhiteBalanceTemp()
                seekBar.progress = initial
                tvValue.text = "$initial%"
                seekBar.setOnSeekBarChangeListener(createSeekBarListener(tvValue) { 
                    mCameraManager.setWhiteBalanceTemp(it)
                    saveCameraSetting("wb", it)
                })
            }
            "Backlight Comp" -> {
                val initial = mCameraManager.getBacklightComp()
                seekBar.progress = initial
                tvValue.text = "$initial%"
                seekBar.setOnSeekBarChangeListener(createSeekBarListener(tvValue) { 
                    mCameraManager.setBacklightComp(it)
                    saveCameraSetting("backlight", it)
                })
            }
            "Gain" -> {
                val initial = mCameraManager.getGain()
                seekBar.progress = initial
                tvValue.text = "$initial%"
                seekBar.setOnSeekBarChangeListener(createSeekBarListener(tvValue) { 
                    mCameraManager.setGain(it)
                    saveCameraSetting("gain", it)
                })
            }
            "Exposure" -> {
                val initial = mCameraManager.getExposureAbsolute()
                seekBar.progress = initial
                tvValue.text = "$initial%"
                cbAuto.visibility = android.view.View.VISIBLE
                cbAuto.isChecked = mCameraManager.getAutoExposureMode()
                seekBar.isEnabled = !cbAuto.isChecked
                seekBar.setOnSeekBarChangeListener(createSeekBarListener(tvValue) { 
                    mCameraManager.setExposureAbsolute(it)
                    saveCameraSetting("exposure", it)
                })
                cbAuto.setOnCheckedChangeListener { _, isChecked -> 
                    mCameraManager.setAutoExposureMode(isChecked)
                    saveCameraSetting("auto_exposure", isChecked)
                    seekBar.isEnabled = !isChecked
                }
            }
            "Power Frequency" -> {
                seekBar.visibility = android.view.View.GONE
                tvValue.visibility = android.view.View.GONE
                rgPower.visibility = android.view.View.VISIBLE
                val initial = mCameraManager.getPowerlineFrequency()
                when (initial) {
                    0 -> rgPower.check(R.id.panel_rbDisable)
                    1 -> rgPower.check(R.id.panel_rb50Hz)
                    2 -> rgPower.check(R.id.panel_rb60Hz)
                }
                rgPower.setOnCheckedChangeListener { _, checkedId ->
                    val checkVal = when (checkedId) {
                        R.id.panel_rbDisable -> 0
                        R.id.panel_rb50Hz -> 1
                        R.id.panel_rb60Hz -> 2
                        else -> 0
                    }
                    mCameraManager.setPowerlineFrequency(checkVal)
                    saveCameraSetting("powerline", checkVal)
                }
            }
            "Vignette Compensation" -> {
                val prefs = getSharedPreferences("MeuApp3D_Prefs", MODE_PRIVATE)
                // Range scale is 25x finer: 100 on slider = 0.04 strength
                // To restore: strength * 2500
                val currentStrength = prefs.getFloat("vignette_strength", 0.0f)
                val sliderProgress = (currentStrength * 2500).toInt().coerceIn(0, 100)
                
                seekBar.progress = sliderProgress
                tvValue.text = "$sliderProgress%" // Keeping 0-100 UI but it represents a finer underlying value
                
                seekBar.setOnSeekBarChangeListener(createSeekBarListener(tvValue) { 
                    val strength = it / 2500f // 100 / 2500 = 0.04 (4%)
                    mCameraRenderer.setVignetteStrength(strength)
                    prefs.edit().putFloat("vignette_strength", strength).apply()
                })
            }
        }

        findViewById<android.view.View>(R.id.panel_btnOkAdjustment).setOnClickListener {
            layoutAdjust.visibility = android.view.View.GONE
            showCameraSettingsPanel() // Go back to menu
        }

        findViewById<android.view.View>(R.id.panel_btnBackToMenu).setOnClickListener {
            layoutAdjust.visibility = android.view.View.GONE
            showCameraSettingsPanel() // Go back to menu
        }
    }

    // ---------------------------------------------------------------------
    // App-side color panel. The camera exposes no UVC processing unit, so the old
    // "Camera Adjustments" sliders were dead (setters no-op, getters always 0).
    // Everything here is applied in the fragment shader instead.
    // ---------------------------------------------------------------------
    private var colorPanelView: android.view.View? = null
    private var colorGrade = ColorGrade()
    private var refreshColorUi: (() -> Unit)? = null

    private fun applyColorGrade() {
        mCameraRenderer.setColorGrade(colorGrade)
        ColorPresets.saveGrade(this, colorGrade)
    }

    private fun dismissColorPanel() {
        colorPanelView?.let { v ->
            (v.parent as? android.view.ViewGroup)?.removeView(v)
        }
        colorPanelView = null
        refreshColorUi = null
    }

    private fun showColorPanel() {
        if (colorPanelView != null) {
            dismissColorPanel()
            return
        }
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val panel = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundColor(0xE8000000.toInt())
            setPadding(dp(14), dp(10), dp(14), dp(14))
            layoutParams = android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.BOTTOM
            )
        }

        // Header: title + reset + close
        val header = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        header.addView(android.widget.TextView(this).apply {
            text = "COLOR"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 13f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            layoutParams = android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(android.widget.Button(this).apply {
            text = "RESET"
            textSize = 11f
            setTextColor(0xFFAAAAAA.toInt())
            setBackgroundColor(0x00000000)
            setOnClickListener {
                colorGrade = ColorGrade()
                ColorPresets.setActivePreset(this@MainActivity, null)
                applyColorGrade()
                refreshColorUi?.invoke()
            }
        })
        header.addView(android.widget.Button(this).apply {
            text = "CLOSE"
            textSize = 11f
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundColor(0x00000000)
            setOnClickListener { dismissColorPanel() }
        })
        panel.addView(header)

        // Scrollable body: looks + sliders + presets
        val scroll = android.widget.ScrollView(this)
        scroll.layoutParams = android.widget.LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT, dp(380)
        )
        val body = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }
        scroll.addView(body)
        panel.addView(scroll)

        val refreshers = mutableListOf<() -> Unit>()
        refreshColorUi = { refreshers.forEach { it() } }

        // ---- Looks (procedural, no external data) ----
        body.addView(android.widget.TextView(this).apply {
            text = "LOOK"
            setTextColor(0xFF888888.toInt())
            textSize = 10f
            setPadding(0, dp(6), 0, dp(4))
        })
        val lookScroll = android.widget.HorizontalScrollView(this)
        val lookRow = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
        }
        lookScroll.addView(lookRow)
        body.addView(lookScroll)
        val lookChips = mutableListOf<android.widget.TextView>()
        fun refreshLooks() {
            lookChips.forEachIndexed { i, tv ->
                val sel = i == colorGrade.look
                tv.setTextColor(if (sel) 0xFFFFFFFF.toInt() else 0xFF888888.toInt())
                tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, if (sel) 12.5f else 11.5f)
                tv.background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(if (sel) 0x44FFFFFF else 0x14FFFFFF)
                }
            }
        }
        ColorGrade.LOOK_NAMES.forEachIndexed { idx, name ->
            val tv = android.widget.TextView(this).apply {
                text = name
                setPadding(dp(10), dp(5), dp(10), dp(5))
                setOnClickListener {
                    colorGrade.look = idx
                    applyColorGrade()
                    refreshLooks()
                }
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6) }
            }
            lookChips.add(tv)
            lookRow.addView(tv)
        }
        refreshLooks()
        refreshers.add { refreshLooks() }

        // ---- Sliders ----
        fun addSlider(
            label: String,
            min: Int,
            max: Int,
            get: () -> Int,
            set: (Int) -> Unit,
            fmt: (Int) -> String
        ) {
            val row = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, dp(2), 0, dp(2))
            }
            val tvLabel = android.widget.TextView(this).apply {
                text = label
                setTextColor(0xFFFFFFFF.toInt())
                textSize = 11f
                layoutParams = android.widget.LinearLayout.LayoutParams(dp(88), android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val tvVal = android.widget.TextView(this).apply {
                setTextColor(0xFFCCCCCC.toInt())
                textSize = 11f
                gravity = android.view.Gravity.END
                layoutParams = android.widget.LinearLayout.LayoutParams(dp(56), android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val bar = android.widget.SeekBar(this).apply {
                minimumHeight = dp(24)
                this.max = max - min
                layoutParams = android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            fun sync() {
                val v = get()
                bar.progress = (v - min).coerceIn(0, max - min)
                tvVal.text = fmt(v)
            }
            bar.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val v = progress + min
                    tvVal.text = fmt(v)
                    set(v)
                    applyColorGrade()
                }
                override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {}
            })
            sync()
            refreshers.add { sync() }
            row.addView(tvLabel)
            row.addView(bar)
            row.addView(tvVal)
            body.addView(row)
        }

        fun evFmt(v: Int) = String.format(Locale.US, "%+.2f", v / 100f)
        fun pctFmt(v: Int) = String.format(Locale.US, "%+d%%", v)

        addSlider("Exposure", -200, 200, { (colorGrade.exposure * 100).toInt() },
            { colorGrade.exposure = it / 100f }, ::evFmt)
        addSlider("Contrast", 0, 200, { (colorGrade.contrast * 100).toInt() },
            { colorGrade.contrast = it / 100f }) { "${it}%" }
        addSlider("Saturation", 0, 200, { (colorGrade.saturation * 100).toInt() },
            { colorGrade.saturation = it / 100f }) { "${it}%" }
        addSlider("Vibrance", -100, 100, { (colorGrade.vibrance * 100).toInt() },
            { colorGrade.vibrance = it / 100f }, ::pctFmt)
        addSlider("Temperature", -100, 100, { (colorGrade.temperature * 100).toInt() },
            { colorGrade.temperature = it / 100f }, ::pctFmt)
        addSlider("Tint", -100, 100, { (colorGrade.tint * 100).toInt() },
            { colorGrade.tint = it / 100f }, ::pctFmt)
        addSlider("Gamma", 50, 200, { (colorGrade.gamma * 100).toInt() },
            { colorGrade.gamma = it / 100f }) { "%.2f".format(Locale.US, it / 100f) }
        addSlider("Highlights", -100, 100, { (colorGrade.highlights * 100).toInt() },
            { colorGrade.highlights = it / 100f }, ::pctFmt)
        addSlider("Shadows", -100, 100, { (colorGrade.shadows * 100).toInt() },
            { colorGrade.shadows = it / 100f }, ::pctFmt)
        addSlider("Grain", 0, 100, { (colorGrade.grain * 100).toInt() },
            { colorGrade.grain = it / 100f }) { "${it}%" }

        // ---- Presets ----
        body.addView(android.widget.TextView(this).apply {
            text = "PRESETS"
            setTextColor(0xFF888888.toInt())
            textSize = 10f
            setPadding(0, dp(10), 0, dp(4))
        })
        val presetRow = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val presetSpinner = android.widget.Spinner(this).apply {
            layoutParams = android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        fun buildPresetAdapter(): List<Pair<String, ColorGrade>> {
            val list = ColorPresets.loadPresets(this@MainActivity)
            val names = mutableListOf("Custom / unsaved")
            names.addAll(list.map { it.first })
            val adapter = android.widget.ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_item, names)
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            presetSpinner.adapter = adapter
            val active = ColorPresets.activePreset(this@MainActivity)
            val idx = if (active != null) names.indexOf(active) else 0
            if (idx > 0) presetSpinner.setSelection(idx)
            presetSpinner.setOnItemSelectedListener(object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                    if (position <= 0) return
                    val entry = list.getOrNull(position - 1) ?: return
                    colorGrade = entry.second.copyValues()
                    ColorPresets.setActivePreset(this@MainActivity, entry.first)
                    applyColorGrade()
                    refreshColorUi?.invoke()
                    refreshLooks()
                }
                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            })
            return list
        }
        buildPresetAdapter()

        presetRow.addView(presetSpinner)
        presetRow.addView(android.widget.Button(this@MainActivity).apply {
            text = "SAVE"
            textSize = 11f
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundColor(0x33FFFFFF)
            setOnClickListener {
                val edit = android.widget.EditText(this@MainActivity).apply {
                    hint = "Preset name"
                    setSingleLine()
                }
                android.app.AlertDialog.Builder(this@MainActivity)
                    .setTitle("Save preset")
                    .setView(edit)
                    .setPositiveButton("Save") { _, _ ->
                        val name = edit.text.toString().trim().ifEmpty { "Preset " + System.currentTimeMillis() % 10000 }
                        ColorPresets.savePreset(this@MainActivity, name, colorGrade)
                        buildPresetAdapter()
                        showCustomToast("Saved: $name")
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        })
        presetRow.addView(android.widget.Button(this@MainActivity).apply {
            text = "DELETE"
            textSize = 11f
            setTextColor(0xFFFFAAAA.toInt())
            setBackgroundColor(0x00000000)
            setOnClickListener {
                val active = ColorPresets.activePreset(this@MainActivity)
                if (active == null) {
                    showCustomToast("No preset selected")
                } else {
                    ColorPresets.deletePreset(this@MainActivity, active)
                    buildPresetAdapter()
                    showCustomToast("Deleted: $active")
                }
            }
        })
        body.addView(presetRow)

        val root = findViewById<android.view.ViewGroup>(android.R.id.content)
        root.addView(panel)
        colorPanelView = panel
    }

    private fun createSeekBarListener(tvValue: android.widget.TextView, action: (Int) -> Unit): android.widget.SeekBar.OnSeekBarChangeListener {
        return object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    tvValue.text = "$progress%"
                    action(progress)
                }
            }
            override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) {}
        }
    }
    

    private fun showFlashEffect() {
        // Create a white view covering the whole screen
        val flashView = android.view.View(this)
        flashView.setBackgroundColor(android.graphics.Color.WHITE)
        flashView.layoutParams = android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT
        )
        
        // Add to the screen
        val rootView = findViewById<android.view.ViewGroup>(android.R.id.content)
        rootView.addView(flashView)
        
        // Animar fade out e remover
        flashView.alpha = 1f
        flashView.animate()
            .alpha(0f)
            .setDuration(150)
            .withEndAction {
                rootView.removeView(flashView)
            }
            .start()
    }

    private fun showPhotoProcessingEffect() {
        progressCapture.visibility = android.view.View.VISIBLE
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            progressCapture.visibility = android.view.View.GONE
            showCustomToast("Saved to Gallery")
        }, 1500) // Simular 1.5s de processamento
    }

    private fun showRecordProcessingEffect() {
        progressRecord.visibility = android.view.View.VISIBLE
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            progressRecord.visibility = android.view.View.GONE
            showCustomToast("Saved to Gallery")
        }, 1500) // Simular 1.5s de processamento
    }

    private fun startRecordingTimer() {
        recordingStartTime = System.currentTimeMillis()
        txtRecordTimer.visibility = android.view.View.VISIBLE
        txtRecordTimer.text = "00:00:00"
        
        recordingTimer = android.os.Handler(android.os.Looper.getMainLooper())
        recordingTimerRunnable = object : Runnable {
            override fun run() {
                val elapsed = System.currentTimeMillis() - recordingStartTime
                val seconds = (elapsed / 1000) % 60
                val minutes = (elapsed / (1000 * 60)) % 60
                val hours = (elapsed / (1000 * 60 * 60)) % 24
                txtRecordTimer.text = String.format("%02d:%02d:%02d", hours, minutes, seconds)
                recordingTimer?.postDelayed(this, 1000)
            }
        }
        recordingTimer?.post(recordingTimerRunnable!!)
        
        // Start the red pulse on the button
        btnRecord.setImageResource(R.drawable.ic_stop)
        btnRecord.setColorFilter(android.graphics.Color.RED)
        
        btnRecordPulsingAnimator = android.animation.ObjectAnimator.ofFloat(btnRecord, "alpha", 1f, 0.4f).apply {
            duration = 500
            repeatMode = android.animation.ValueAnimator.REVERSE
            repeatCount = android.animation.ValueAnimator.INFINITE
            start()
        }
    }

    private fun stopRecordingTimer() {
        recordingTimerRunnable?.let { recordingTimer?.removeCallbacks(it) }
        recordingTimer = null
        txtRecordTimer.visibility = android.view.View.GONE
        
        btnRecordPulsingAnimator?.cancel()
        btnRecord.alpha = 1f
        btnRecord.clearColorFilter()
        btnRecord.setImageResource(R.drawable.ic_videocam)
        
        // Show the loading circle after stopping
        showRecordProcessingEffect()
    }







    override fun onStart() {
        super.onStart()
        inForeground = true
        if (::mCameraManager.isInitialized) {
            mCameraManager.register()
        }
    }

    override fun onStop() {
        if (::mCameraManager.isInitialized) {
            mCameraManager.unregister()
        }
        // Release the phone camera rather than letting the system rip it away in the
        // background: that is what surfaced "disabled by the device policy (code 3)".
        // phoneWantedKey stays set so onResume can hand it back to the same lens.
        if (phoneCameraActive || activePhoneSource != null) {
            if (::mPhoneCamera.isInitialized) mPhoneCamera.close()
            phoneCameraActive = false
            activePhoneSource = null
            refreshSettingsRows()
        }
        super.onStop()
    }

    override fun onDestroy() {
        try {
            (getSystemService(android.hardware.display.DisplayManager::class.java))
                ?.unregisterDisplayListener(displayListener)
        } catch (_: Exception) {
        }
        if (::mPhoneCamera.isInitialized) {
            mPhoneCamera.destroy()
        }
        if (::mCameraManager.isInitialized) {
            mCameraManager.destroy()
        }
        super.onDestroy()
    }

    private fun allPermissionsGranted() = REQUIRED_PERMISSIONS.all {
        ContextCompat.checkSelfPermission(baseContext, it) == PackageManager.PERMISSION_GRANTED
    }

    // Frame watchdog: a camera can open fine and still deliver no frames
    // (e.g. 3840x1080@60 is more than the phone's USB link can carry).
    private val frameWatchdogHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var frameWatchdogTask: Runnable? = null

    private fun armFrameWatchdog(attempt: Int) {
        frameWatchdogTask?.let { frameWatchdogHandler.removeCallbacks(it) }
        val baseFrames = mCameraRenderer.getFrameCount()
        val task = Runnable {
            if (!::mCameraManager.isInitialized || !mCameraManager.isCameraConnected()) return@Runnable
            if (mCameraRenderer.getFrameCount() > baseFrames) return@Runnable
            onNoVideoFrames(attempt)
        }
        frameWatchdogTask = task
        frameWatchdogHandler.postDelayed(task, 4000)
    }

    private fun onNoVideoFrames(attempt: Int) {
        val sizes = mCameraManager.getSupportedResolutions()
            .sortedByDescending { it.width.toLong() * it.height }
        val next = sizes.firstOrNull { it.width < currentWidth || (it.width == currentWidth && it.height < currentHeight) }
        if (attempt < 3 && next != null) {
            showCustomToast("No video at ${currentWidth}x${currentHeight} - trying ${next.width}x${next.height}")
            currentWidth = next.width
            currentHeight = next.height
            mCameraManager.setResolution(currentWidth, currentHeight, currentFps)
            mCameraRenderer.setCameraSize(currentWidth, currentHeight)
            armFrameWatchdog(attempt + 1)
        } else {
            val report = buildString {
                append("The camera opened at ${currentWidth}x${currentHeight} but no video frames arrived in 4 seconds.\n\n")
                append("Supported sizes: ")
                append(if (sizes.isEmpty()) "(none reported)" else sizes.joinToString(", ") { "${it.width}x${it.height}" })
                append("\n\n")
                append(mCameraManager.getOpenDiagnostics())
                append("\nTry: Change Resolution -> pick a smaller mode, or Stream Format -> YUV.")
            }
            showReportDialog("Camera opened, no video", report)
        }
    }

    // UsbCameraManager.CameraListener implementation
    override fun onCameraConnected(width: Int, height: Int) {
        // showCustomToast("Camera connected: ${width}x${height}")
        phoneCameraActive = false
        phoneFallbackActive = false
        activePhoneSource = null
        phoneWantedKey = null
        if (::mPhoneCamera.isInitialized) mPhoneCamera.close()
        mCameraRenderer.setInputRotation(0)
        mCurrentCameraId = mCameraManager.getCameraIdentifier()
        currentWidth = width
        currentHeight = height
        mCameraRenderer.setCameraSize(width, height)
        
        // If in anaglyph mode, recalculate the aspect ratio if needed
        if (isAnaglyph3D) {
             mCameraRenderer.setAspectRatio(1.777f) 
        }
        
        // Load persistent settings for this camera
        loadCameraSettings()
        mCameraRenderer.setColorGrade(colorGrade)
        // A stereo pair lights 3D back up; a single-lens stream drops to 2D
        restoreModeForCamera()
        armFrameWatchdog(0)
    }

    override fun onCameraDisconnected() {
        frameWatchdogTask?.let { frameWatchdogHandler.removeCallbacks(it) }
        showCustomToast("Camera Disconnected")
    }

    private var activeErrorDialog: android.app.AlertDialog? = null

    // Scrollable, selectable text dialog used for diagnostic reports.
    private fun showReportDialog(title: String, body: String) {
        val scrollView = android.widget.ScrollView(this)
        val textView = android.widget.TextView(this).apply {
            text = body
            setPadding(50, 50, 50, 50)
            textSize = 14f
            setTextIsSelectable(true)
            typeface = android.graphics.Typeface.MONOSPACE
        }
        scrollView.addView(textView)

        android.app.AlertDialog.Builder(this, R.style.MonochromaticDialogTheme)
            .setTitle(title)
            .setView(scrollView)
            .setPositiveButton("Copy") { _, _ ->
                val clipboard = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                val clip = android.content.ClipData.newPlainText(title, body)
                clipboard.setPrimaryClip(clip)
                showCustomToast("Report copied")
            }
            .setNegativeButton("Close", null)
            .show()
    }

    override fun onCameraError(error: String) {
        runOnUiThread {
            // Log error
            Log.e(TAG, "onCameraError: $error")
            
            // If a dialog is already showing, we might want to just log this one 
            // instead of stacking them, OR update the existing one.
            // For now, let's close the old one and show the new one to ensure user sees the latest state.
            if (activeErrorDialog?.isShowing == true) {
                activeErrorDialog?.dismiss()
            }

            val scrollView = android.widget.ScrollView(this)
            val textView = android.widget.TextView(this).apply {
                text = error
                setPadding(50, 50, 50, 50)
                textSize = 16f
                setTextIsSelectable(true)
            }
            scrollView.addView(textView)

            activeErrorDialog = android.app.AlertDialog.Builder(this, R.style.MonochromaticDialogTheme)
                .setTitle("Camera Error")
                .setView(scrollView)
                .setPositiveButton("Copy") { _, _ ->
                     val clipboard = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                     val clip = android.content.ClipData.newPlainText("Error Log", error)
                     clipboard.setPrimaryClip(clip)
                     showCustomToast("Error copied")
                }
                .setNegativeButton("Close", null)
                .setOnDismissListener { activeErrorDialog = null }
                .show()
        }
    }

    override fun onDeviceAttached(device: UsbDevice) {
        showCustomToast("USB Connected: ${device.deviceName}")
    }

    override fun onDeviceDetached(device: UsbDevice) {
        showCustomToast("USB Disconnected: ${device.deviceName}")
        phoneCameraActive = false
        activePhoneSource = null
        if (cameraSourcePref == "usb" && fallbackToPhone && inputSurface != null) {
            val key = defaultPhoneSourceKey()
            if (key != null) {
                phoneFallbackActive = true
                openPhoneSource(key, fallback = true)
            }
        }
        refreshSettingsRows()
    }

    private fun getOutputMediaFile(type: Int): File? {
        val dirType = Environment.DIRECTORY_DCIM
        
        // 1. Try Public Directory
        var mediaStorageDir = File(Environment.getExternalStoragePublicDirectory(dirType), "StereoCam UVC")
        
        if (!mediaStorageDir.exists()) {
            if (!mediaStorageDir.mkdirs()) {
                Log.d("StereoCam UVC", "failed to create public directory")
                
                // 2. Fallback to App-Specific Directory
                val appSpecificDir = getExternalFilesDir(dirType)
                if (appSpecificDir != null) {
                    mediaStorageDir = appSpecificDir
                    if (!mediaStorageDir.exists() && !mediaStorageDir.mkdirs()) {
                        return null
                    }
                } else {
                    return null
                }
            }
        }

        val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        return if (type == MEDIA_TYPE_IMAGE) {
            File(mediaStorageDir.path + File.separator + "IMG_" + timeStamp + ".jpg")
        } else if (type == MEDIA_TYPE_VIDEO) {
            File(mediaStorageDir.path + File.separator + "VID_" + timeStamp + ".mp4")
        } else {
            null
        }
    }

    companion object {
        private const val TAG = "MainActivity"
        private const val PERMISSION_REQUEST_CODE = 10
        private const val MEDIA_TYPE_IMAGE = 1
        private const val MEDIA_TYPE_VIDEO = 2
    }


    // Variables for the smooth control (Buttery Smooth)
    private var targetFineH = 0f
    private var currentSmoothFineH = 0f
    private val parallaxHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val parallaxRunnable = object : Runnable {
        override fun run() {
            // Lerp (Linear Interpolation) to smooth the motion
            // Factor 0.1 = 10% of the way per frame (buttered-in motion)
            val diff = targetFineH - currentSmoothFineH
            if (kotlin.math.abs(diff) > 0.00001f) {
                currentSmoothFineH += diff * 0.1f // Adjust smoothness here (0.05 = slower, 0.2 = faster)
                val newParallaxH = currentBaseH + currentSmoothFineH
                mCameraRenderer.setParallax(newParallaxH, currentV)
                // Save periodically or at the end of the movement. For simplicity we can save on progress change instead of inside the loop,
                // but if we want the exact saved value we should do it at the slider listener.
                parallaxHandler.postDelayed(this, 16) // ~60 FPS
            }
        }
    }

    // Globals for setupParallaxAdjustment (they must live outside if the Runnable is to reach them when local, so I will move them to class scope if needed or keep the setup here)
    // For simplicity, I will keep currentBaseH and currentV as class members for now so they stay reachable.
    // Better: move currentBaseH and currentV to class scope so the Runnable can reach them.
    // For simplicity, I will keep currentBaseH and currentV as class members so the Runnable can reach them.
    
    private var currentBaseH = 0f
    private var currentV = 0f

    private fun setupParallaxAdjustment() {
        val seekBarH = findViewById<android.widget.SeekBar>(R.id.seekBarParallaxH)
        val seekBarV = findViewById<android.widget.SeekBar>(R.id.seekBarParallaxV)
        val btnReset = findViewById<android.view.View>(R.id.btnResetParallax)
        val seekBarFine = findViewById<android.widget.SeekBar>(R.id.seekBarParallaxFine)
        val btnSwap = findViewById<android.widget.ImageButton>(R.id.btnSwapLeftRight)
        
        val listener = object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    when (seekBar?.id) {
                        R.id.seekBarParallaxH -> {
                            // Base Adjustment: +/- 0.10 (Immediate Response)
                            currentBaseH = (progress - 50) * 0.002f
                            val newH = currentBaseH + currentSmoothFineH
                            mCameraRenderer.setParallax(newH, currentV)
                            saveCameraSetting("parallax_h", newH)
                        }
                        R.id.seekBarParallaxFine -> {
                            // Fine Adjustment: sets the target, the Runnable animates the motion
                            // Range +/- 0.025
                            targetFineH = (progress - 50) * 0.0005f
                            // Start the animation loop if it is not running
                            parallaxHandler.removeCallbacks(parallaxRunnable)
                            parallaxHandler.post(parallaxRunnable)
                            
                            val predictedNewH = currentBaseH + targetFineH
                            saveCameraSetting("parallax_h", predictedNewH) // Save target directly to avoid spamming I/O in loop
                        }
                        R.id.seekBarParallaxV -> {
                            // Increased range: +/- 0.2 instead of +/- 0.05
                            currentV = (progress - 50) * 0.004f
                            val newH = currentBaseH + currentSmoothFineH
                            mCameraRenderer.setParallax(newH, currentV)
                            saveCameraSetting("parallax_v", currentV)
                        }
                    }
                }
            }
            override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) {}
        }
        
        seekBarH.setOnSeekBarChangeListener(listener)
        seekBarV.setOnSeekBarChangeListener(listener)
        seekBarFine.setOnSeekBarChangeListener(listener)

        btnReset.setOnClickListener {
            seekBarH.progress = 50
            seekBarV.progress = 50
            seekBarFine.progress = 50
            
            currentBaseH = 0f
            currentV = 0f
            
            // Smooth the Fine reset as well
            targetFineH = 0f
            parallaxHandler.removeCallbacks(parallaxRunnable)
            parallaxHandler.post(parallaxRunnable)
            
            saveCameraSetting("parallax_h", 0f)
            saveCameraSetting("parallax_v", 0f)
            
            // Apply base and V immediately, Fine animates down to 0
            mCameraRenderer.setParallax(0f + currentSmoothFineH, 0f)
        }
        
        btnSwap.setOnClickListener {
            isSwapped = !isSwapped
            mCameraRenderer.setSwapLeftRight(isSwapped)
            showCustomToast("Swap L/R: ${if(isSwapped) "ON" else "OFF"}")
        }
    }


    private fun getLatestMediaUri(): android.net.Uri? {
        val uri = android.provider.MediaStore.Files.getContentUri("external")
        val projection = arrayOf(
            android.provider.MediaStore.Files.FileColumns._ID,
            android.provider.MediaStore.Files.FileColumns.MEDIA_TYPE
        )
        // Look in our StereoCam UVC folder
        val selection = "${android.provider.MediaStore.Files.FileColumns.DATA} like ?"
        val selectionArgs = arrayOf("%DCIM/StereoCam UVC/%")
        val sortOrder = "${android.provider.MediaStore.Files.FileColumns.DATE_MODIFIED} DESC"

        try {
            contentResolver.query(uri, projection, selection, selectionArgs, sortOrder)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idColumn = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Files.FileColumns._ID)
                    val id = cursor.getLong(idColumn)
                    
                    val mediaTypeColumn = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Files.FileColumns.MEDIA_TYPE)
                    val mediaType = cursor.getInt(mediaTypeColumn)
                    
                    return if (mediaType == android.provider.MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO) {
                        android.content.ContentUris.withAppendedId(android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                    } else {
                        android.content.ContentUris.withAppendedId(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("MainActivity", "Error finding latest media", e)
        }
        return null
    }

    private fun openGalleryFolder() {
        try {
            val dirType = Environment.DIRECTORY_DCIM
            val mediaStorageDir = File(Environment.getExternalStoragePublicDirectory(dirType), "StereoCam UVC")
            
            if (!mediaStorageDir.exists()) {
                showCustomToast("StereoCam UVC folder does not exist yet. Take a photo first!")
                return
            }

            val latestUri = getLatestMediaUri()
            if (latestUri != null) {
                val intent = android.content.Intent(android.content.Intent.ACTION_VIEW)
                intent.data = latestUri
                intent.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                // If it is a package-specific gallery, Android resolves it from the uri automatically
                if (intent.resolveActivity(packageManager) != null) {
                    startActivity(intent)
                    return
                }
            }

            // Fallback 1: open the general gallery filtered to the folder
            val intent = android.content.Intent(android.content.Intent.ACTION_VIEW)
            intent.type = "image/*"
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            if (intent.resolveActivity(packageManager) != null) {
                startActivity(intent)
            } else {
                showCustomToast("No gallery app found.")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error opening gallery folder", e)
        }
    }

    private var mCurrentToast: android.widget.Toast? = null
    fun showCustomToast(message: String) {
        runOnUiThread {
            mCurrentToast?.cancel()
            
            val toast = android.widget.Toast(this)
            val view = android.widget.TextView(this).apply {
                text = message
                setTextColor(android.graphics.Color.WHITE)
                textSize = 14f
                setPadding(40, 20, 40, 20)
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(android.graphics.Color.parseColor("#99000000")) // Semi-transparent black
                    cornerRadius = 50f
                }
            }
            toast.view = view
            toast.duration = android.widget.Toast.LENGTH_SHORT
            
            mCurrentToast = toast
            mCurrentToast?.show()
            
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                mCurrentToast?.cancel()
            }, 1500)
        }
    }

    private fun showGyroDelayDialog() {
        val dialogView = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(50, 50, 50, 50)
        }

        val tvInfo = android.widget.TextView(this).apply {
            text = "Calibrate the sensor frame delay to sync with USB video latency.\n\nCurrent value: $gyroDelayFrames frames (${gyroDelayFrames * 10} ms)"
            setTextColor(android.graphics.Color.WHITE)
            textSize = 14f
            setPadding(0, 0, 0, 40)
        }

        val seekBar = android.widget.SeekBar(this).apply {
            max = MAX_GYRO_DELAY
            progress = gyroDelayFrames
        }

        val tvPreview = android.widget.TextView(this).apply {
            text = "Recommended: 10 to 20 frames."
            setTextColor(android.graphics.Color.LTGRAY)
            textSize = 12f
            setPadding(0, 20, 0, 0)
        }

        seekBar.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                gyroDelayFrames = progress
                tvInfo.text = "Calibrate the sensor frame delay to sync with USB video latency.\n\nCurrent value: $gyroDelayFrames frames (${gyroDelayFrames * 10} ms)"
                // Save automatically when moved
                getSharedPreferences("MeuApp3D_Prefs", MODE_PRIVATE).edit()
                    .putInt("gyro_delay_frames", gyroDelayFrames)
                    .apply()
                refreshSettingsRows()
            }
            override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {}
        })

        dialogView.addView(tvInfo)
        dialogView.addView(seekBar)
        dialogView.addView(tvPreview)

        val dialog = android.app.AlertDialog.Builder(this)
            .setView(dialogView)
            .setPositiveButton("Close", null)
            .create()
            
        dialog.window?.let { window ->
            // Remove background dim to see the camera
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            // Make the dialog background slightly transparent
            window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.parseColor("#99000000"))) 
            // Position it at the bottom to avoid blocking center vision
            window.setGravity(android.view.Gravity.BOTTOM)
        }
        
        dialog.show()
    }
}
