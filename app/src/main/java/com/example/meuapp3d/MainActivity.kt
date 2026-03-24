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
    private var isAutoExposure = true // Auto por padrão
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
                 runOnUiThread {
                     if (::mCameraManager.isInitialized) {
                         mCameraManager.setPreviewSurface(inputSurface)
                     }
                 }
             }
        }, this)
        
        val prefs = getSharedPreferences("MeuApp3D_Prefs", MODE_PRIVATE)
        val savedVignette = prefs.getFloat("vignette_strength", 0.0f)
        mCameraRenderer.setVignetteStrength(savedVignette)
        
        gyroDelayFrames = prefs.getInt("gyro_delay_frames", 15) // Padrão de 15 frames de delay
        
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable -> 
             Log.e(TAG, "CRASH: ${throwable.message}", throwable)
             runOnUiThread {
                try {
                    val stackTrace = java.io.StringWriter().also { throwable.printStackTrace(java.io.PrintWriter(it)) }.toString()
                    val message = "Erro: ${throwable.message}\n\n$stackTrace"
                    
                    android.app.AlertDialog.Builder(this, R.style.MonochromaticDialogTheme)
                        .setTitle("Ops! Ocorreu um erro")
                        .setMessage(message.take(3000))
                        .setPositiveButton("Copiar Erro") { _, _ ->
                            val clipboard = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                            val clip = android.content.ClipData.newPlainText("Crash Logs", message)
                            clipboard.setPrimaryClip(clip)
                            showCustomToast("Erro copiado")
                            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                                android.os.Process.killProcess(android.os.Process.myPid())
                                System.exit(10)
                            }, 1000)
                        }
                        .setNegativeButton("Fechar App") { _, _ ->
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
                text = "Erro: ${e.message}\n\n$stackTrace"
                setPadding(50, 50, 50, 50)
                setTextIsSelectable(true)
            }
            scrollView.addView(textView)

            android.app.AlertDialog.Builder(this, R.style.MonochromaticDialogTheme)
                .setTitle("Erro Fatal ao Iniciar")
                .setView(scrollView)
                .setPositiveButton("Copiar") { _, _ ->
                        val clipboard = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        val clip = android.content.ClipData.newPlainText("Crash Logs", stackTrace)
                        clipboard.setPrimaryClip(clip)
                }
                .setNegativeButton("Fechar") { _, _ -> finish() }
                .setCancelable(false)
                .show()
        }

        mTextureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                mCameraRenderer.start(surface, width, height)
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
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
        btnSelectDevice.setOnClickListener {
            val devices = mCameraManager.getUsbDeviceList()
            if (devices.isEmpty()) {
                showCustomToast("Nenhum dispositivo USB encontrado")
                return@setOnClickListener
            }
            
            val deviceNames = devices.map { "${it.deviceName} (${it.vendorId}:${it.productId})" }.toTypedArray()
            android.app.AlertDialog.Builder(this, R.style.MonochromaticDialogTheme)
                .setTitle("Selecione a Câmera")
                .setItems(deviceNames) { _, which ->
                    val device = devices[which]
                    mCameraManager.connectDevice(device)
                    showCustomToast("Conectando a ${device.deviceName}...")
                }
                .show()
        }


        findViewById<android.widget.ImageButton>(R.id.btnAdvancedSettings).setOnClickListener {
            val photoFormatStr = when(photoSaveFormat) {
                CameraRenderer.SAVE_FORMAT_SBS -> "SBS"
                CameraRenderer.SAVE_FORMAT_ANAGLYPH -> "Anaglifo"
                CameraRenderer.SAVE_FORMAT_DUAL -> "DUAL L/R"
                else -> if (isAnaglyph3D) "Anaglifo" else "SBS"
            }
            val videoFormatStr = when(videoSaveFormat) {
                CameraRenderer.SAVE_FORMAT_SBS -> "SBS"
                CameraRenderer.SAVE_FORMAT_ANAGLYPH -> "Anaglifo"
                else -> if (isAnaglyph3D) "Anaglifo" else "SBS"
            }
            
            val options = arrayOf(
                "Mudar Resolução (${currentWidth}x${currentHeight})",
                "Mudar FPS ($currentFps)",
                "Formato de Foto 3D ($photoFormatStr)",
                "Formato de Vídeo 3D ($videoFormatStr)",
                "Formato de Stream",
                "Assistente de Foco (Zoom 3x por 20s)",
                "Estabilização Digital EIS " + (if (isEisActive) "[LIGADO]" else "[DESLIGADO]"),
                "Sincronia do EIS ($gyroDelayFrames frames)",
                "Duração da Bateria " + (if(isShowBattery) "[LIGADO]" else "[DESLIGADO]"),
                "Girar Câmera 180°",
                "Resetar Memória da Câmera"
            )

            android.app.AlertDialog.Builder(this, R.style.MonochromaticDialogTheme)
                .setTitle("Configurações Avançadas")
                .setItems(options) { _, which ->
                    when (which) {
                        0 -> showResolutionDialog()
                        1 -> showFpsDialog()
                        2 -> showPhotoFormatDialog()
                        3 -> showVideoFormatDialog()
                        4 -> showStreamFormatDialog()
                        5 -> {
                            // Assistente de Foco
                            mCameraRenderer.setDigitalZoom(3.0f)
                            showCustomToast("Zoom de Foco (3x) Ativado. Reseta em 20s.")
                            
                            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                                mCameraRenderer.setDigitalZoom(1.0f)
                                showCustomToast("Foco: Zoom Resetado")
                            }, 20000)
                        }
                        6 -> {
                            isEisActive = !isEisActive
                            mCameraRenderer.setEisActive(isEisActive)
                            // Reset gyro integrators
                            currentGyroX = 0f
                            currentGyroY = 0f
                            gyroTimestamp = 0L
                            
                            showCustomToast(if (isEisActive) "EIS: Estabilização Ativada" else "EIS: Desativado")
                        }
                        7 -> {
                            showGyroDelayDialog()
                        }
                        8 -> {
                            isShowBattery = !isShowBattery
                            layBatteryLevel.visibility = if (isShowBattery) android.view.View.VISIBLE else android.view.View.GONE
                            getSharedPreferences("MeuApp3D_Prefs", MODE_PRIVATE).edit()
                                .putBoolean("show_battery", isShowBattery)
                                .apply()
                            showCustomToast(if (isShowBattery) "Bateria: Visível" else "Bateria: Oculta")
                        }
                        9 -> {
                            val isRotated = mCameraRenderer.isRotate180()
                            mCameraRenderer.setRotate180(!isRotated)
                            saveCameraSetting("rotate180", !isRotated)
                            showCustomToast(if (!isRotated) "Câmera Girada em 180°" else "Câmera Normal")
                        }
                        10 -> {
                            resetCameraSettingsMem()
                        }
                    }
                }
                .show()
        }

        findViewById<android.view.View>(R.id.btnOpenGallery).setOnClickListener {
            openGalleryFolder()
        }


        val btn3D = findViewById<android.widget.ToggleButton>(R.id.btn3DToggle)
        btn3D.setOnClickListener {
            val apply3DMode = { isAnaglyph: Boolean ->
                isAnaglyph3D = isAnaglyph
                is3DActive = true
                
                // Define formatos padrões com base no modo
                if (isAnaglyph3D) {
                    photoSaveFormat = CameraRenderer.SAVE_FORMAT_ANAGLYPH
                    videoSaveFormat = CameraRenderer.SAVE_FORMAT_ANAGLYPH
                } else {
                    photoSaveFormat = CameraRenderer.SAVE_FORMAT_SBS
                    videoSaveFormat = CameraRenderer.SAVE_FORMAT_SBS
                }
                
                val btnAdjust = findViewById<android.view.View>(R.id.btn3DAdjust)
                val btnReset = findViewById<android.view.View>(R.id.btnResetParallax)
                val btnSwap = findViewById<android.view.View>(R.id.btnSwapLeftRight)
                btnAdjust.visibility = android.view.View.VISIBLE
                btnReset.visibility = android.view.View.VISIBLE
                btnSwap.visibility = android.view.View.VISIBLE
                findViewById<android.view.View>(R.id.layoutParallaxFine).visibility = android.view.View.VISIBLE
                
                mCameraRenderer.setMode(if (isAnaglyph3D) 2 else 1)
                
                // Auto-set aspect ratio based on mode
                if (isAnaglyph3D) {
                    mCameraRenderer.setAspectRatio(1.777f)
                    currentAspectRatioIndex = 3 
                    findViewById<Button>(R.id.btnAspectRatio).text = "16:9"
                } else {
                    mCameraRenderer.setAspectRatio(0f)
                    currentAspectRatioIndex = 0
                    findViewById<Button>(R.id.btnAspectRatio).text = "AUTO"
                }
            }

            val exit3DMode = {
                is3DActive = false
                val btnAdjust = findViewById<android.view.View>(R.id.btn3DAdjust)
                val btnReset = findViewById<android.view.View>(R.id.btnResetParallax)
                val btnSwap = findViewById<android.view.View>(R.id.btnSwapLeftRight)
                btnAdjust.visibility = android.view.View.GONE
                btnReset.visibility = android.view.View.GONE
                btnSwap.visibility = android.view.View.GONE
                findViewById<android.view.View>(R.id.parallaxControlPanel).visibility = android.view.View.GONE
                findViewById<android.view.View>(R.id.layoutParallaxFine).visibility = android.view.View.GONE
                mCameraRenderer.setMode(0) // 0 = 2D
                
                // Reset aspect ratio to AUTO when exiting 3D
                mCameraRenderer.setAspectRatio(0f)
                currentAspectRatioIndex = 0
                findViewById<Button>(R.id.btnAspectRatio).text = "AUTO"
            }

            if (!is3DActive) {
                val modes = arrayOf("SBS (Lado a Lado)", "Anaglifo (Red/Cyan)")
                android.app.AlertDialog.Builder(this, R.style.MonochromaticDialogTheme)
                    .setTitle("Escolha o Modo 3D")
                    .setItems(modes) { _, which ->
                        apply3DMode(which == 1)
                    }
                    .setCancelable(true)
                    .setOnCancelListener { 
                        btn3D.isChecked = false 
                    }
                    .show()
            } else {
                btn3D.isChecked = true
                
                val options = arrayOf("Sair", "SBS (Lado a Lado)", "Anaglifo (Red/Cyan)")
                android.app.AlertDialog.Builder(this, R.style.MonochromaticDialogTheme)
                    .setTitle("Opções 3D")
                    .setItems(options) { _, which ->
                        when (which) {
                            0 -> {
                                btn3D.isChecked = false
                                exit3DMode()
                            }
                            1 -> apply3DMode(false)
                            2 -> apply3DMode(true)
                        }
                    }
                    .show()
            }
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
            
            // showCustomToast("Parallax Resetado")
        }


        // Dismiss panels on outside touch
        findViewById<android.view.ViewGroup>(android.R.id.content).setOnTouchListener { _, event ->
            if (event.action == android.view.MotionEvent.ACTION_DOWN) {
                checkAndClosePanels(event.rawX, event.rawY)
            }
            false 
        }

        findViewById<Button>(R.id.btnAspectRatio).setOnClickListener {
            cycleAspectRatio()
        }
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
            R.id.btnAspectRatio,
            R.id.txtBatteryLevel,
            R.id.btn3DToggle,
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
            // Esconder botões principais
            uiElements.forEach { it.visibility = android.view.View.GONE }
            // Forçar os painéis extras a fecharem
            panelsToHide.forEach { it.visibility = android.view.View.GONE }
            showCustomToast("Interface oculta. Toque duas vezes para restaurar.")
        } else {
            // Mostrar botões principais
            uiElements.forEach { it.visibility = android.view.View.VISIBLE }
            
            // Re-aplicar a lógica de visibilidade condicional baseada no modo 3D
            if (!is3DActive) {
                findViewById<android.view.View>(R.id.btn3DAdjust).visibility = android.view.View.GONE // Esconder botão de ajuste se não estiver em 3D
                findViewById<android.view.View>(R.id.btnResetParallax).visibility = android.view.View.GONE
                findViewById<android.view.View>(R.id.btnSwapLeftRight).visibility = android.view.View.GONE
                findViewById<android.view.View>(R.id.layoutParallaxFine).visibility = android.view.View.GONE // Barrinha de paralaxe não deve aparecer em 2D
            } else {
                findViewById<android.view.View>(R.id.layoutParallaxFine).visibility = android.view.View.VISIBLE
            }
        }
    }

    
    private var currentAspectRatioIndex = 0
    private val aspectRatios = arrayOf(
        Pair(0f, "AUTO"),
        Pair(1.0f, "1:1"),
        Pair(1.333f, "4:3"),
        Pair(1.777f, "16:9"),
        Pair(2.35f, "21:9"),
        Pair(3.555f, "32:9")
    )
    
    private fun cycleAspectRatio() {
        // Encontrar o próximo índice válido
        var nextIndex = (currentAspectRatioIndex + 1) % aspectRatios.size
        
        // Se estiver em modo Anaglifo, pular a opção 32:9 (que seria esticada)
        if (isAnaglyph3D) {
             while (aspectRatios[nextIndex].second == "32:9") {
                 nextIndex = (nextIndex + 1) % aspectRatios.size
             }
        }
        
        currentAspectRatioIndex = nextIndex
        val (ratio, label) = aspectRatios[currentAspectRatioIndex]
        
        mCameraRenderer.setAspectRatio(ratio)
        // Ratio isn't strictly tied to a specific camera as it's a view thing, but we could save it if requested. 
        // We will stick to camera-specific things for now.
        findViewById<Button>(R.id.btnAspectRatio).text = label
        
        // showCustomToast("Proporção: $label")
    }
    

    private fun setupMediaActions() {
        btnPhoto.setOnClickListener {
            if (allPermissionsGranted()) {
                if (!::mCameraManager.isInitialized || !mCameraManager.isCameraConnected()) {
                    showCustomToast("Conecte uma câmera primeiro")
                    return@setOnClickListener
                }
                
                val file = getOutputMediaFile(MEDIA_TYPE_IMAGE)
                if (file != null) {
                    try {
                        // Flash branco e círculo de processamento
                        showFlashEffect()
                        showPhotoProcessingEffect()
                        
                        mCameraRenderer.capturePhoto(file, photoSaveFormat)
                        // showCustomToast("Capturando foto...")
                    } catch (e: Exception) {
                        showCustomToast("Erro ao capturar: ${e.message}")
                        e.printStackTrace()
                    }
                } else {
                    showCustomToast("Erro: Não foi possível criar arquivo")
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
                        // showCustomToast("Salvo: ${file.absolutePath}")
                        MediaScannerConnection.scanFile(this, arrayOf(file.absolutePath), arrayOf("video/mp4"), null)
                    }
                    mCurrentVideoFile = null
                } else {
                    // START
                    if (!::mCameraManager.isInitialized || !mCameraManager.isCameraConnected()) {
                         showCustomToast("Conecte uma câmera primeiro")
                         return@setOnClickListener
                    }
                    
                    val file = getOutputMediaFile(MEDIA_TYPE_VIDEO)
                    if (file != null) {
                        try {
                            val h = currentHeight
                            val (ratioVal, _) = aspectRatios[currentAspectRatioIndex]
                            val aspect = if (ratioVal > 0) ratioVal else (currentWidth.toFloat() / currentHeight.toFloat())
                            var w = (h * aspect).toInt()
                            if (w % 2 != 0) w++
                            mCurrentVideoFile = file

                            mCameraRenderer.startRecording(file, w, h, videoSaveFormat)
                            isRecording = true
                            btnRecord.setImageResource(R.drawable.ic_stop) // Change to red stop square
                            startRecordingTimer()
                        } catch (e: Exception) {
                            showCustomToast("Erro ao iniciar: ${e.message}")
                            e.printStackTrace()
                        }
                    } else {
                        showCustomToast("Erro: Não foi possível criar arquivo. Verifique permissões.")
                    }
                }
            } else {
                showCustomToast("Permissões necessárias! Verifique configurações.")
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
        photoSaveFormat = prefs.getInt("${cameraId}_photo_format", CameraRenderer.SAVE_FORMAT_SBS)
        videoSaveFormat = prefs.getInt("${cameraId}_video_format", CameraRenderer.SAVE_FORMAT_SBS)
        
        // 5. Stream Format
        val streamFormat = prefs.getInt("${cameraId}_stream_format", UVCCamera.FRAME_FORMAT_MJPEG)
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
        
        showCustomToast("Configurações da câmera carregadas.")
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
        photoSaveFormat = CameraRenderer.SAVE_FORMAT_SBS
        videoSaveFormat = CameraRenderer.SAVE_FORMAT_SBS
        
        showCustomToast("Memória resetada para os padrões.")
    }

    override fun onResume() {
        super.onResume()
        hideSystemUI()
        registerReceiver(batteryReceiver, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        gyroSensor?.let { sensorManager?.registerListener(gyroListener, it, android.hardware.SensorManager.SENSOR_DELAY_GAME) }
    }
    
    override fun onPause() {
        super.onPause()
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
            showCustomToast("Nenhuma resolução disponível")
            return
        }
        val sizeStrings = sizes.map {
            val ratio = it.width.toFloat() / it.height.toFloat()
            val formatStr = if (ratio > 2.0f) "(Dual/3D)" else "(Mono/2D)"
            "${it.width}x${it.height} $formatStr"
        }.toTypedArray()
        android.app.AlertDialog.Builder(this, R.style.MonochromaticDialogTheme)
            .setTitle("Escolha a Resolução")
            .setItems(sizeStrings) { _, w ->
                val size = sizes[w]
                currentWidth = size.width
                currentHeight = size.height
                mCameraManager.setResolution(currentWidth, currentHeight, currentFps)
                mCameraRenderer.setCameraSize(currentWidth, currentHeight)
                // showCustomToast("Resolução: ${currentWidth}x${currentHeight}")
            }
            .show()
    }

    private fun showFpsDialog() {
        val fpsOptions = arrayOf("15", "30", "60", "120")
        android.app.AlertDialog.Builder(this, R.style.MonochromaticDialogTheme)
            .setTitle("Escolha o FPS")
            .setItems(fpsOptions) { _, w ->
                currentFps = fpsOptions[w].toInt()
                mCameraManager.setResolution(currentWidth, currentHeight, currentFps)
                // showCustomToast("FPS definido para $currentFps")
            }
            .show()
    }

    private fun showPhotoFormatDialog() {
        if (!is3DActive) {
            showCustomToast("Opção de foto 3D disponível apenas no modo 3D")
            return
        }
        val options = if (isAnaglyph3D) {
            arrayOf("Anaglifo (Padrão)", "SBS Lado-a-Lado (off-screen)", "DUAL L/R (2 arquivos)")
        } else {
            arrayOf("SBS Lado-a-Lado (Padrão)", "DUAL L/R (2 arquivos)")
        }
        
        android.app.AlertDialog.Builder(this, R.style.MonochromaticDialogTheme)
            .setTitle("Formato de Foto 3D")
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
                showCustomToast("Formato de Foto atualizado")
            }
            .show()
    }

    private fun showVideoFormatDialog() {
        if (!is3DActive) {
            showCustomToast("Opção de vídeo 3D disponível apenas no modo 3D")
            return
        }
        val options = if (isAnaglyph3D) {
            arrayOf("Anaglifo (Padrão)", "SBS Lado-a-Lado (off-screen)")
        } else {
            arrayOf("SBS Lado-a-Lado (Padrão)")
        }
        
        android.app.AlertDialog.Builder(this, R.style.MonochromaticDialogTheme)
            .setTitle("Formato de Vídeo 3D")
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
                showCustomToast("Formato de Vídeo atualizado")
            }
            .show()
    }

    private fun showStreamFormatDialog() {
        val formats = arrayOf("MJPEG", "YUV")
        android.app.AlertDialog.Builder(this, R.style.MonochromaticDialogTheme)
            .setTitle("Formato de Stream")
            .setItems(formats) { _, w ->
                val format = if (w == 0) UVCCamera.FRAME_FORMAT_MJPEG else UVCCamera.FRAME_FORMAT_YUYV
                if (::mCameraManager.isInitialized) {
                     mCameraManager.setPreviewFormat(format, currentWidth, currentHeight, currentFps)
                     // showCustomToast("Stream alterado para ${formats[w]}")
                }
            }
            .show()
    }
    
    private fun showPowerlineFrequencyDialog() {
        val options = arrayOf("Desligado", "50Hz", "60Hz")
        android.app.AlertDialog.Builder(this, R.style.MonochromaticDialogTheme)
            .setTitle("Frequência de Rede (Anti-Banding)")
            .setItems(options) { _, which ->
                if (::mCameraManager.isInitialized) {
                    val actual = mCameraManager.setPowerlineFrequency(which)
                    val status = when(actual) {
                        -1 -> "Câmera Desligada"
                        -2 -> "Não suportado (Leitura)"
                        -3 -> "Erro"
                        else -> "Definido: ${options.getOrElse(actual) { "Valor $actual" }}"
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

        val itemMap = mapOf(
            R.id.panel_menu_exposure to "Exposição",
            R.id.panel_menu_brightness to "Brilho",
            R.id.panel_menu_contrast to "Contraste",
            R.id.panel_menu_gamma to "Gama",
            R.id.panel_menu_white_balance to "Balanço de Branco",
            R.id.panel_menu_saturation to "Saturação",
            R.id.panel_menu_sharpness to "Nitidez",
            R.id.panel_menu_backlight_comp to "WDR (Luz de Fundo)",
            R.id.panel_menu_vignette to "Compensação de Vinheta",
            R.id.panel_menu_power_freq to "Freqüência de Energia"
        )

        itemMap.forEach { (viewId, title) ->
            findViewById<android.view.View>(viewId).setOnClickListener {
                showCameraAdjustmentPanel(title)
            }
        }

        findViewById<android.view.View>(R.id.panel_btnResetAll).setOnClickListener {
            mCameraManager.resetCameraParams()
            showCustomToast("Todos os parâmetros resetados")
            layoutMenu.visibility = android.view.View.GONE // Opcional: fechar ao resetar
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
            "Brilho" -> {
                val initial = mCameraManager.getBrightness()
                seekBar.progress = initial
                tvValue.text = "$initial%"
                seekBar.setOnSeekBarChangeListener(createSeekBarListener(tvValue) { 
                    mCameraManager.setBrightness(it)
                    saveCameraSetting("brightness", it)
                })
            }
            "Contraste" -> {
                val initial = mCameraManager.getContrast()
                seekBar.progress = initial
                tvValue.text = "$initial%"
                seekBar.setOnSeekBarChangeListener(createSeekBarListener(tvValue) { 
                    mCameraManager.setContrast(it)
                    saveCameraSetting("contrast", it)
                })
            }
            "Matiz (Hue)" -> {
                val initial = mCameraManager.getHue()
                seekBar.progress = initial
                tvValue.text = "$initial%"
                seekBar.setOnSeekBarChangeListener(createSeekBarListener(tvValue) { 
                    mCameraManager.setHue(it)
                    saveCameraSetting("hue", it)
                })
            }
            "WDR (Luz de Fundo)" -> {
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
            "Saturação" -> {
                val initial = mCameraManager.getSaturation()
                seekBar.progress = initial
                tvValue.text = "$initial%"
                seekBar.setOnSeekBarChangeListener(createSeekBarListener(tvValue) { 
                    mCameraManager.setSaturation(it)
                    saveCameraSetting("saturation", it)
                })
            }
            "Nitidez" -> {
                val initial = mCameraManager.getSharpness()
                seekBar.progress = initial
                tvValue.text = "$initial%"
                seekBar.setOnSeekBarChangeListener(createSeekBarListener(tvValue) { 
                    mCameraManager.setSharpness(it)
                    saveCameraSetting("sharpness", it)
                })
            }
            "Gama" -> {
                val initial = mCameraManager.getGamma()
                seekBar.progress = initial
                tvValue.text = "$initial%"
                seekBar.setOnSeekBarChangeListener(createSeekBarListener(tvValue) { 
                    mCameraManager.setGamma(it)
                    saveCameraSetting("gamma", it)
                })
            }
            "Balanço de Branco" -> {
                val initial = mCameraManager.getWhiteBalanceTemp()
                seekBar.progress = initial
                tvValue.text = "$initial%"
                seekBar.setOnSeekBarChangeListener(createSeekBarListener(tvValue) { 
                    mCameraManager.setWhiteBalanceTemp(it)
                    saveCameraSetting("wb", it)
                })
            }
            "Comp. Luz de Fundo" -> {
                val initial = mCameraManager.getBacklightComp()
                seekBar.progress = initial
                tvValue.text = "$initial%"
                seekBar.setOnSeekBarChangeListener(createSeekBarListener(tvValue) { 
                    mCameraManager.setBacklightComp(it)
                    saveCameraSetting("backlight", it)
                })
            }
            "Ganho" -> {
                val initial = mCameraManager.getGain()
                seekBar.progress = initial
                tvValue.text = "$initial%"
                seekBar.setOnSeekBarChangeListener(createSeekBarListener(tvValue) { 
                    mCameraManager.setGain(it)
                    saveCameraSetting("gain", it)
                })
            }
            "Exposição" -> {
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
            "Freqüência de Energia" -> {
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
            "Compensação de Vinheta" -> {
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
        // Criar view branca que cobre toda a tela
        val flashView = android.view.View(this)
        flashView.setBackgroundColor(android.graphics.Color.WHITE)
        flashView.layoutParams = android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT
        )
        
        // Adicionar à tela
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
            showCustomToast("Salvo na Galeria")
        }, 1500) // Simular 1.5s de processamento
    }

    private fun showRecordProcessingEffect() {
        progressRecord.visibility = android.view.View.VISIBLE
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            progressRecord.visibility = android.view.View.GONE
            showCustomToast("Salvo na Galeria")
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
        
        // Iniciar pulsação vermelha no botão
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
        
        // Mostrar círculo de carregamento após parar
        showRecordProcessingEffect()
    }







    override fun onStart() {
        super.onStart()
        if (::mCameraManager.isInitialized) {
            mCameraManager.register()
        }
    }

    override fun onStop() {
        if (::mCameraManager.isInitialized) {
            mCameraManager.unregister()
        }
        super.onStop()
    }

    override fun onDestroy() {
        if (::mCameraManager.isInitialized) {
            mCameraManager.destroy()
        }
        super.onDestroy()
    }

    private fun allPermissionsGranted() = REQUIRED_PERMISSIONS.all {
        ContextCompat.checkSelfPermission(baseContext, it) == PackageManager.PERMISSION_GRANTED
    }

    // UsbCameraManager.CameraListener implementation
    override fun onCameraConnected(width: Int, height: Int) {
        // showCustomToast("Câmera conectada: ${width}x${height}")
        mCurrentCameraId = mCameraManager.getCameraIdentifier()
        currentWidth = width
        currentHeight = height
        mCameraRenderer.setCameraSize(width, height)
        
        // Se estiver em modo anaglifo, recalcular aspect ratio se necessário
        if (isAnaglyph3D) {
             mCameraRenderer.setAspectRatio(1.777f) 
        }
        
        // Load persistent settings for this camera
        loadCameraSettings()
    }

    override fun onCameraDisconnected() {
        showCustomToast("Câmera Desconectada")
    }

    private var activeErrorDialog: android.app.AlertDialog? = null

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
                .setTitle("Erro da Câmera")
                .setView(scrollView)
                .setPositiveButton("Copiar") { _, _ ->
                     val clipboard = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                     val clip = android.content.ClipData.newPlainText("Error Log", error)
                     clipboard.setPrimaryClip(clip)
                     showCustomToast("Erro copiado")
                }
                .setNegativeButton("Fechar", null)
                .setOnDismissListener { activeErrorDialog = null }
                .show()
        }
    }

    override fun onDeviceAttached(device: UsbDevice) {
        showCustomToast("USB Conectado: ${device.deviceName}")
    }

    override fun onDeviceDetached(device: UsbDevice) {
        showCustomToast("USB Desconectado: ${device.deviceName}")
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


    // Variáveis para o controle suave (Buttery Smooth)
    private var targetFineH = 0f
    private var currentSmoothFineH = 0f
    private val parallaxHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val parallaxRunnable = object : Runnable {
        override fun run() {
            // Lerp (Linear Interpolation) para suavizar o movimento
            // Fator 0.1 = 10% do caminho por frame (movimento "amantegado")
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

    // Variáveis globais para o setupParallaxAdjustment (precisam estar fora para o Runnable acessar se fossem locais, mas vou mover para escopo de classe se necessário ou manter setup aqui)
    // Para simplificar, vou manter currentBaseH e currentV como membros da classe temporariamente ou acessíveis.
    // Melhor: Mover currentBaseH e currentV para o escopo da classe para o Runnable acessar.
    // Para simplificar, vou manter currentBaseH e currentV como membros da classe para o Runnable acessar.
    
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
                            // Ajuste Base: +/- 0.10 (Resposta Imediata)
                            currentBaseH = (progress - 50) * 0.002f
                            val newH = currentBaseH + currentSmoothFineH
                            mCameraRenderer.setParallax(newH, currentV)
                            saveCameraSetting("parallax_h", newH)
                        }
                        R.id.seekBarParallaxFine -> {
                            // Ajuste Fino: Define o Target, o Runnable faz o movimento suave
                            // Range +/- 0.025
                            targetFineH = (progress - 50) * 0.0005f
                            // Inicia o loop de animação se não estiver rodando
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
            
            // Suaviza o reset do Fine também
            targetFineH = 0f
            parallaxHandler.removeCallbacks(parallaxRunnable)
            parallaxHandler.post(parallaxRunnable)
            
            saveCameraSetting("parallax_h", 0f)
            saveCameraSetting("parallax_v", 0f)
            
            // Aplica base e V imediatamente, o Fine vai animar até 0
            mCameraRenderer.setParallax(0f + currentSmoothFineH, 0f)
        }
        
        btnSwap.setOnClickListener {
            isSwapped = !isSwapped
            mCameraRenderer.setSwapLeftRight(isSwapped)
            showCustomToast("Inverter L/R: ${if(isSwapped) "ON" else "OFF"}")
        }
    }


    private fun toggle3DMode(enable: Boolean, isAnaglyph: Boolean) {
        val btnAdjust = findViewById<android.view.View>(R.id.btn3DAdjust)
        val btnReset = findViewById<android.view.View>(R.id.btnResetParallax)
        // btn3DToggle state is handled by selector
        
        if (enable) {
            btnAdjust.visibility = android.view.View.VISIBLE
            btnReset.visibility = android.view.View.VISIBLE
            findViewById<android.view.View>(R.id.layoutParallaxFine).visibility = android.view.View.VISIBLE
            // showCustomToast("DEBUG: Slider VISIBLE")

            val modeName = if (isAnaglyph) "Anaglifo" else "SBS"
            // showCustomToast("Modo 3D: $modeName Ativado")
            
            // 1 = SBS, 2 = Anaglyph
            mCameraRenderer.setMode(if (isAnaglyph) 2 else 1)
            
            if (isAnaglyph) {
                // Forçar 16:9 no modo Anaglifo, pois ele combina os dois olhos em um único frame 16:9
                currentAspectRatioIndex = aspectRatios.indexOfFirst { it.second == "16:9" }
                if (currentAspectRatioIndex != -1) {
                    val (ratio, label) = aspectRatios[currentAspectRatioIndex]
                    mCameraRenderer.setAspectRatio(ratio)
                    findViewById<android.widget.Button>(R.id.btnAspectRatio).text = label
                }
            } else {
                // No modo SBS ou Normal, geralmente o AUTO ou o que estiver selecionado funciona melhor.
                // Mas se for SBS e a câmera for 32:9, o AUTO vai mostrar as duas imagens.
            }
        } else {
            btnAdjust.visibility = android.view.View.GONE
            btnReset.visibility = android.view.View.GONE
            findViewById<android.view.View>(R.id.parallaxControlPanel).visibility = android.view.View.GONE
            findViewById<android.view.View>(R.id.layoutParallaxFine).visibility = android.view.View.GONE
            // showCustomToast("Modo 2D")
            mCameraRenderer.setMode(0)
            
            // Voltar para AUTO ao sair do 3D
            currentAspectRatioIndex = 0 // AUTO
            val (ratio, label) = aspectRatios[currentAspectRatioIndex]
            mCameraRenderer.setAspectRatio(ratio)
            findViewById<android.widget.Button>(R.id.btnAspectRatio).text = label
        }
    }

    private fun getLatestMediaUri(): android.net.Uri? {
        val uri = android.provider.MediaStore.Files.getContentUri("external")
        val projection = arrayOf(
            android.provider.MediaStore.Files.FileColumns._ID,
            android.provider.MediaStore.Files.FileColumns.MEDIA_TYPE
        )
        // Buscamos na nossa pasta StereoCam UVC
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
                showCustomToast("Pasta StereoCam UVC ainda não existe. Tire uma foto primeiro!")
                return
            }

            val latestUri = getLatestMediaUri()
            if (latestUri != null) {
                val intent = android.content.Intent(android.content.Intent.ACTION_VIEW)
                intent.data = latestUri
                intent.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                // Se for pacote de galeria específico, o Android descobre automaticamente pela uri
                if (intent.resolveActivity(packageManager) != null) {
                    startActivity(intent)
                    return
                }
            }

            // Fallback 1: Abre a galeria geral filtrando a pasta
            val intent = android.content.Intent(android.content.Intent.ACTION_VIEW)
            intent.type = "image/*"
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            if (intent.resolveActivity(packageManager) != null) {
                startActivity(intent)
            } else {
                showCustomToast("Nenhum app de galeria encontrado.")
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
            text = "Calibre o atraso em frames do sensor para sincronizar com a latência do vídeo USB.\n\nValor Atual: $gyroDelayFrames frames (${gyroDelayFrames * 10} ms)"
            setTextColor(android.graphics.Color.WHITE)
            textSize = 14f
            setPadding(0, 0, 0, 40)
        }

        val seekBar = android.widget.SeekBar(this).apply {
            max = MAX_GYRO_DELAY
            progress = gyroDelayFrames
        }

        val tvPreview = android.widget.TextView(this).apply {
            text = "Recomendado: 10 a 20 frames."
            setTextColor(android.graphics.Color.LTGRAY)
            textSize = 12f
            setPadding(0, 20, 0, 0)
        }

        seekBar.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                gyroDelayFrames = progress
                tvInfo.text = "Calibre o atraso em frames do sensor para sincronizar com a latência do vídeo USB.\n\nValor Atual: $gyroDelayFrames frames (${gyroDelayFrames * 10} ms)"
                // Salvar automaticamente ao mexer
                getSharedPreferences("MeuApp3D_Prefs", MODE_PRIVATE).edit()
                    .putInt("gyro_delay_frames", gyroDelayFrames)
                    .apply()
            }
            override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {}
        })

        dialogView.addView(tvInfo)
        dialogView.addView(seekBar)
        dialogView.addView(tvPreview)

        val dialog = android.app.AlertDialog.Builder(this)
            .setView(dialogView)
            .setPositiveButton("Fechar", null)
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
