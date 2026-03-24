package com.example.meuapp3d

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Log
import android.view.Surface
import androidx.core.content.ContextCompat
import com.serenegiant.usb.USBMonitor
import com.serenegiant.usb.UVCCamera
import java.io.File

class UsbCameraManager(private val context: Context, private val listener: CameraListener) {

    interface CameraListener {
        fun onCameraConnected(width: Int, height: Int) // Defines when a camera is PREVIEWING/READY
        fun onCameraDisconnected()
        fun onCameraError(error: String)
        fun onDeviceAttached(device: UsbDevice) // New: when USB is plugged in
        fun onDeviceDetached(device: UsbDevice)
    }

    private var mUSBMonitor: USBMonitor? = null
    private var mUVCCamera: UVCCamera? = null
    private var mPreviewSurface: Surface? = null
    
    // ...

    private fun connectToDevice(device: UsbDevice) {
        // ...
        
        try {
            // Use USBMonitor to open device and get ControlBlock
            val ctrlBlock = mUSBMonitor?.openDevice(device)
            if (ctrlBlock != null) {
                mCtrlBlock = ctrlBlock
                openCamera(ctrlBlock)
                // Listener called inside openCamera now, or we can call here if we knew the size.
                // Better to call in openCamera after size is set.
            } else {
                 listener.onCameraError("Falha ao abrir controle USB")
            }
        } catch (e: Exception) {
            // ...
        }
    }

    private fun openCamera(ctrlBlock: USBMonitor.UsbControlBlock) {
        try {
            val camera = UVCCamera()
            camera.open(ctrlBlock)

            try {
                // ... (Resolution setting logic)
                
                // Try 3840x1080 explicitly first
                try {
                    camera.setPreviewSize(3840, 1080, mCurrentFrameFormat)
                    currentWidth = 3840
                    currentHeight = 1080
                } catch (e: IllegalArgumentException) {
                    // Fallback: try 1920x1080
                    try {
                        camera.setPreviewSize(1920, 1080, mCurrentFrameFormat)
                        currentWidth = 1920
                        currentHeight = 1080
                    } catch (e2: IllegalArgumentException) {
                        camera.setPreviewSize(UVCCamera.DEFAULT_PREVIEW_WIDTH, UVCCamera.DEFAULT_PREVIEW_HEIGHT, mCurrentFrameFormat)
                        currentWidth = UVCCamera.DEFAULT_PREVIEW_WIDTH
                        currentHeight = UVCCamera.DEFAULT_PREVIEW_HEIGHT
                    }
                }
            } catch (e: Exception) {
                 Log.e(TAG, "Error setting preview size", e)
                 camera.setPreviewSize(UVCCamera.DEFAULT_PREVIEW_WIDTH, UVCCamera.DEFAULT_PREVIEW_HEIGHT, mCurrentFrameFormat)
                 currentWidth = UVCCamera.DEFAULT_PREVIEW_WIDTH
                 currentHeight = UVCCamera.DEFAULT_PREVIEW_HEIGHT
            }
            
            // ...
            
            if (mPreviewSurface != null) {
                Log.d(TAG, "Starting preview on surface: $mPreviewSurface")
                camera.setPreviewDisplay(mPreviewSurface)
                Thread.sleep(200) 
                camera.startPreview()
            } else {
                Log.w(TAG, "Preview Surface is NULL, delaying preview start until surface is set.")
            }
            mUVCCamera = camera
            Log.d(TAG, "Camera opened successfully. Resolutions: ${camera.supportedSize}")
            
            // Força reset aos parâmetros de fábrica da câmera nativa,
            // que ativará Auto Exposição, Auto White Balance e Auto Foco.
            resetCameraParams()
            
            // Notify listener with actual resolution
            listener.onCameraConnected(currentWidth, currentHeight)
            
        } catch (e: Exception) {
            // ...
        }
    }

    // Custom USB Permission handling to bypass library crash
    private val ACTION_USB_PERMISSION = "com.example.meuapp3d.USB_PERMISSION"
    private var mPermissionIntent: PendingIntent? = null
    private var isReceiverRegistered = false

    private val mUsbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action
            if (ACTION_USB_PERMISSION == action) {
                synchronized(this) {
                    val device: UsbDevice? = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                        if (device != null) {
                            connectToDevice(device)
                        }
                    } else {
                        Log.d(TAG, "permission denied for device $device")
                        listener.onCameraError("Permissão USB negada")
                    }
                }
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED == action) {
                val device: UsbDevice? = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                device?.let {
                    Log.d(TAG, "USB device detached: ${device.deviceName}")
                    if (mUVCCamera != null) {
                         // Check if it's the current device? 
                         // Simplification: close camera if any USB device detached (or refine logic)
                         closeCamera()
                    }
                    listener.onDeviceDetached(it)
                }
            } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED == action) {
                 val device: UsbDevice? = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                 device?.let {
                     Log.d(TAG, "USB device attached: ${device.deviceName}")
                     listener.onDeviceAttached(it)
                 }
            }
        }
    }

    private val mDummyListener = object : USBMonitor.OnDeviceConnectListener {
        override fun onAttach(device: UsbDevice?) {}
        override fun onDettach(device: UsbDevice?) {}
        override fun onConnect(device: UsbDevice?, ctrlBlock: USBMonitor.UsbControlBlock?, createNew: Boolean) {}
        override fun onDisconnect(device: UsbDevice?, ctrlBlock: USBMonitor.UsbControlBlock?) {}
        override fun onCancel(device: UsbDevice?) {}
    }

    init {
        // Initialize USBMonitor with dummy listener to satisfy constructor requirement
        mUSBMonitor = USBMonitor(context, mDummyListener) 
    }

    fun register() {
        if (isReceiverRegistered) return
        
        try {
            val filter = IntentFilter(ACTION_USB_PERMISSION)
            filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(mUsbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(mUsbReceiver, filter)
            }
            isReceiverRegistered = true
            
            // Re-create PendingIntent with correct flags
            val intent = Intent(ACTION_USB_PERMISSION)
            intent.setPackage(context.packageName)
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            mPermissionIntent = PendingIntent.getBroadcast(context, 0, intent, flags)
            
        } catch (e: Exception) {
            Log.e(TAG, "Error registering receiver", e)
        }
    }

    fun unregister() {
        if (isReceiverRegistered) {
            try {
                context.unregisterReceiver(mUsbReceiver)
            } catch (e: Exception) {
                Log.e(TAG, "Error unregistering receiver", e)
            }
            isReceiverRegistered = false
        }
    }

    fun setPreviewSurface(surface: Surface?) {
        mPreviewSurface = surface
        if (mUVCCamera != null) {
            if (surface != null) {
                try {
                    mUVCCamera?.setPreviewDisplay(mPreviewSurface)
                    mUVCCamera?.startPreview()
                } catch (e: Exception) {
                    Log.e(TAG, "Error starting preview in setPreviewSurface", e)
                    listener.onCameraError("Erro ao iniciar preview: ${e.message}")
                }
            } else {
                // Surface destroyed, stop preview to avoid crash/battery drain
                mUVCCamera?.stopPreview()
            }
        }
    }

    fun requestPermission(device: UsbDevice) {
        val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        if (usbManager.hasPermission(device)) {
            connectToDevice(device)
        } else {
            usbManager.requestPermission(device, mPermissionIntent)
        }
    }
    
    // Kept for compatibility with MainActivity calls
    fun connectDevice(device: UsbDevice) {
        requestPermission(device)
    }

    private var mCtrlBlock: USBMonitor.UsbControlBlock? = null

    private fun closeCamera() {
        mUVCCamera?.stopPreview()
        mUVCCamera?.destroy()
        mUVCCamera = null
    }

    fun destroy() {
        unregister()
        closeCamera()
        mCtrlBlock?.close()
        mCtrlBlock = null
        mUSBMonitor?.destroy()
        mUSBMonitor = null
    }

    fun isCameraConnected(): Boolean {
        return mUVCCamera != null
    }

    fun capturePicture(file: File) {
        Log.w(TAG, "Capture not fully implemented.")
    }

    fun startRecording(file: File) {
        Log.w(TAG, "Recording not fully implemented.")
    }

    fun stopRecording() {
    }

    fun getUsbDeviceList(): List<UsbDevice> {
        val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        return usbManager.deviceList.values.toList()
    }

    fun getSupportedResolutions(): List<com.serenegiant.usb.Size> {
        return mUVCCamera?.supportedSizeList ?: emptyList()
    }


    fun setResolution(width: Int, height: Int, fps: Int) {
        if (mCtrlBlock == null) {
            listener.onCameraError("Câmera não conectada (CtrlBlock null)")
            return
        }

        Log.d(TAG, "Changing resolution HARD RESET to $width x $height")
        
        // 1. Close current camera (but keep CtrlBlock/USB connection open)
        closeCamera()
        
        // 2. Re-open camera from scratch with same CtrlBlock
        try {
            val camera = UVCCamera()
            camera.open(mCtrlBlock)
            
            // 3. Set new resolution
            try {
                 camera.setPreviewSize(width, height, 1, 120, mCurrentFrameFormat, UVCCamera.DEFAULT_BANDWIDTH)
            } catch (e: Exception) {
                 Log.w(TAG, "SetPreviewSize failed with range, trying simple: ${e.message}")
                 camera.setPreviewSize(width, height, mCurrentFrameFormat)
            }
            
             // Update current trackers
            currentWidth = width
            currentHeight = height

            // 4. Start Preview
            if (mPreviewSurface != null) {
                camera.setPreviewDisplay(mPreviewSurface)
                Thread.sleep(200)
                camera.startPreview()
            }
            
            mUVCCamera = camera
            Log.d(TAG, "Resolution changed successfully to $width x $height")

        } catch (e: Exception) {
            Log.e(TAG, "Failed to change resolution (Hard Reset)", e)
            listener.onCameraError("Falha ao mudar resolução: ${e.message}")
            // Attempt to recover default?
        }
    }

    var currentWidth = UVCCamera.DEFAULT_PREVIEW_WIDTH
        private set
    var currentHeight = UVCCamera.DEFAULT_PREVIEW_HEIGHT
        private set

    private fun restoreResolution(width: Int, height: Int) {
         try {
             Log.d(TAG, "Restoring previous resolution: ${width}x${height}")
             mUVCCamera?.setPreviewSize(width, height, mCurrentFrameFormat)
             if (mPreviewSurface != null) {
                mUVCCamera?.startPreview()
             }
         } catch (e: Exception) {
             Log.e(TAG, "Failed to restore resolution", e)
         }
    }

    private var mCurrentFrameFormat = UVCCamera.FRAME_FORMAT_MJPEG

    fun setPreviewFormat(format: Int, width: Int, height: Int, fps: Int) {
        if (mUVCCamera == null) return
        mCurrentFrameFormat = format
        setResolution(width, height, fps)
    }

    fun setBandwidthFactor(factor: Float) {
        try {
             val method = mUVCCamera?.javaClass?.getMethod("setBandwidthFactor", Float::class.javaPrimitiveType)
             method?.invoke(mUVCCamera, factor)
             Log.d(TAG, "Bandwidth factor set to: $factor")
        } catch (e: Exception) {
             Log.e(TAG, "setBandwidthFactor not supported or failed", e)
        }
    }

    fun setPowerlineFrequency(frequency: Int): Int {
        if (mUVCCamera == null) return -1
        try {
            // frequency: 0 = Off, 1 = 50Hz, 2 = 60Hz, 3 = Auto
            mUVCCamera?.setPowerlineFrequency(frequency)
            val actual = try {
                 mUVCCamera?.powerlineFrequency ?: -1
            } catch (e: Exception) { -2 }
            
            Log.d(TAG, "Powerline frequency set to: $frequency, Read back: $actual")
            return actual
        } catch (e: Exception) {
            Log.e(TAG, "Failed to set powerline frequency", e)
            return -3
        }
    }


    fun getCapabilitiesReport(): String {
        val sb = StringBuilder()
        sb.append("=== Relatório de Capacidades da Câmera ===\n")
        sb.append("Data: ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())}\n")
        
        if (mUVCCamera == null) {
            sb.append("Status: Câmera NÃO conectada.\n")
            return sb.toString()
        }
        sb.append("Status: Conectada\n\n")

        sb.append("--- Resoluções Suportadas ---\n")
        try {
            val sizes = mUVCCamera?.supportedSizeList
            if (sizes.isNullOrEmpty()) {
                sb.append("Nenhuma reportada (ou erro ao ler).\n")
            } else {
                sizes.forEach { size ->
                    sb.append(" - ${size.width}x${size.height}\n")
                }
            }
        } catch (e: Exception) {
            sb.append("Erro ao ler resoluções: ${e.message}\n")
        }
        sb.append("\n")

        sb.append("--- Controles de Imagem ---\n")
        
        fun checkControl(name: String, getter: () -> Int?) {
            try {
                val value = getter()
                sb.append("$name: Suportado (Valor atual: $value)\n")
            } catch (e: Exception) {
                sb.append("$name: Não Suportado / Erro (${e.message})\n")
            }
        }

        // Tentar ler valores atuais para confirmar suporte
        // Nota: UVCCamera nativo pode não ter getters para MIN/MAX expostos facilmente sem reflection ou métodos específicos.
        // Vamos tentar ler o valor atual.
        
        checkControl("Brilho (Brightness)") { mUVCCamera?.brightness }
        checkControl("Contraste (Contrast)") { mUVCCamera?.contrast }
        checkControl("Matiz (Hue)") { mUVCCamera?.hue }
        checkControl("Saturação (Saturation)") { mUVCCamera?.saturation }
        checkControl("Nitidez (Sharpness)") { mUVCCamera?.sharpness }
        checkControl("Gama (Gamma)") { mUVCCamera?.gamma }
        checkControl("Ganho (Gain)") { mUVCCamera?.gain }

        // Expanded checks
        checkControl("Foco (Focus)") { mUVCCamera?.focus }
        checkControl("Zoom") { mUVCCamera?.zoom }
        
        // Manual reflection checks for features that might not have direct properties properties in this wrapper version
        fun checkFeature(name: String, methodNames: List<String>) {
             var found = false
             for (methodName in methodNames) {
                 try {
                     mUVCCamera?.javaClass?.getMethod(methodName)
                     sb.append("$name: Provavelmente Suportado (Método $methodName existe)\n")
                     found = true
                     break
                 } catch (e: Exception) {}
             }
             if (!found) {
                 sb.append("$name: Não detectado na biblioteca\n")
             }
        }

        // --- DEV ONLY: Dump all UVCCamera methods to Screen to find WDR/HDR ---
        sb.append("\n--- Funções Escondidas no Hardware ---\n")
        val cam = mUVCCamera
        if (cam != null) {
            try {
                val methods = cam.javaClass.declaredMethods
                var foundAny = false
                methods.forEach { method ->
                    if (method.name.contains("wdr", ignoreCase = true) || 
                        method.name.contains("hdr", ignoreCase = true) ||
                        method.name.contains("dynamic", ignoreCase = true) ||
                        method.name.contains("wide", ignoreCase = true) ||
                        method.name.contains("backlight", ignoreCase = true)) {
                        sb.append("-> ${method.name}()\n")
                        foundAny = true
                    }
                }
                if (!foundAny) {
                    sb.append("Nenhuma função WDR/HDR/Dinâmica encontrada na DLL da câmera.\n")
                }
            } catch(e:Exception){
                sb.append("Erro lendo funções: ${e.message}\n")
            }
        }

        sb.append("\n--- Modos Automáticos (Detecção por API) ---\n")
        checkFeature("Auto Foco", listOf("getAutoFocus", "setAutoFocus"))
        checkFeature("Auto Exposição", listOf("getAutoExposure", "setAutoExposure"))
        checkFeature("Auto WhiteBalance", listOf("getAutoWhiteBlance", "setAutoWhiteBlance", "getAutoWhiteBalance", "setAutoWhiteBalance"))
        
        sb.append("\n--- Outros ---\n")
        checkFeature("Compensação Luz Fundo", listOf("getBacklightComp", "setBacklightComp"))
        checkFeature("Frequência Powerline (50/60Hz)", listOf("getPowerlineFrequency", "setPowerlineFrequency"))

        sb.append("\n--- Detalhes Técnicos ---\n")
        sb.append("Vendor ID: ${mUVCCamera?.device?.vendorId}\n")
        sb.append("Product ID: ${mUVCCamera?.device?.productId}\n")
        sb.append("Device Name: ${mUVCCamera?.device?.deviceName}\n")
        
        return sb.toString()
    }
    
    fun getCameraIdentifier(): String? {
        val device = mUVCCamera?.device ?: return null
        return "${device.vendorId}_${device.productId}"
    }

    // --- Procedimentos de Processamento de Imagem (Processing Units - PU) ---

    private fun updateCameraParams() {
        try {
            val method = mUVCCamera?.javaClass?.getMethod("updateCameraParams")
            method?.invoke(mUVCCamera)
        } catch (e: Exception) { }
    }

    private fun setPropertyIfAvailable(propertyName: String, value: Int, scale100: Boolean = false) {
        if (mUVCCamera == null) return
        try {
            if (scale100) {
                 // Try to get max/min to scale it properly (complex without direct UVCCamera fork info)
                 // Or just pass the 0-100 value and hope the native layer scales it or it accepts 0-100
                 // Often setBrightness(0-100) in Jiangdongguo wraps it itself, 
                 // but we'll try setting the property directly.
            }
            // Trying field/property set via reflection since some forks don't have all setters public
            val method = mUVCCamera?.javaClass?.getMethod("set" + propertyName.replaceFirstChar { it.uppercase() }, Int::class.javaPrimitiveType)
            method?.invoke(mUVCCamera, value)
            updateCameraParams()
        } catch (e: Exception) {
            Log.e(TAG, "Property $propertyName not supported: ${e.message}")
        }
    }

    private fun setBooleanIfAvailable(methodName: String, value: Boolean) {
         if (mUVCCamera == null) return
         try {
             val method = mUVCCamera?.javaClass?.getMethod(methodName, Boolean::class.javaPrimitiveType)
             method?.invoke(mUVCCamera, value)
             updateCameraParams()
         } catch(e: Exception) {
             Log.e(TAG, "Method $methodName not supported: ${e.message}")
         }
    }

    private fun getPropertyIfAvailable(propertyName: String, default: Int): Int {
        if (mUVCCamera == null) return default
        try {
            val methodName = "get" + propertyName.replaceFirstChar { it.uppercase() }
            val method = mUVCCamera?.javaClass?.getMethod(methodName)
            val result = method?.invoke(mUVCCamera)
            return result as? Int ?: default
        } catch (e: Exception) {
            return default
        }
    }

    private fun getBooleanIfAvailable(methodName: String, default: Boolean): Boolean {
        if (mUVCCamera == null) return default
        try {
            val method = mUVCCamera?.javaClass?.getMethod(methodName)
            val result = method?.invoke(mUVCCamera)
            return result as? Boolean ?: default
        } catch (e: Exception) {
            return default
        }
    }

    fun setBrightness(value: Int) = setPropertyIfAvailable("brightness", value)
    fun getBrightness() = getPropertyIfAvailable("brightness", 50)
    
    fun setContrast(value: Int) = setPropertyIfAvailable("contrast", value)
    fun getContrast() = getPropertyIfAvailable("contrast", 50)
    
    fun setHue(value: Int) = setPropertyIfAvailable("hue", value)
    fun getHue() = getPropertyIfAvailable("hue", 50)
    
    fun setSaturation(value: Int) = setPropertyIfAvailable("saturation", value)
    fun getSaturation() = getPropertyIfAvailable("saturation", 50)
    
    fun setSharpness(value: Int) = setPropertyIfAvailable("sharpness", value)
    fun getSharpness() = getPropertyIfAvailable("sharpness", 50)
    
    fun setGamma(value: Int) = setPropertyIfAvailable("gamma", value)
    fun getGamma() = getPropertyIfAvailable("gamma", 50)
    
    fun setWhiteBalanceTemp(value: Int) = setPropertyIfAvailable("whiteBalance", 2000 + (value * 60)) // mapping 0-100 to kelvin
    fun getWhiteBalanceTemp(): Int {
        val raw = getPropertyIfAvailable("whiteBalance", 5000)
        return ((raw - 2000) / 60).coerceIn(0, 100)
    }
    
    fun setWhiteBalanceCompo(value: Int) = setPropertyIfAvailable("whiteBalanceCompo", value)
    
    fun setBacklightComp(value: Int) {
        callNativeMethod("nativeSetBacklightComp", value)
        updateCameraParams()
    }
    
    fun getBacklightComp(): Int {
        return callNativeMethod("nativeGetBacklightComp") as? Int ?: 0
    }
    
    fun setGain(value: Int) = setPropertyIfAvailable("gain", value)
    fun getGain() = getPropertyIfAvailable("gain", 50)

    fun setAutoHue(auto: Boolean) = setBooleanIfAvailable("setAutoHue", auto)
    fun getAutoHue() = getBooleanIfAvailable("getAutoHue", false)
    
    fun setAutoWhiteBalanceTemp(auto: Boolean) = setBooleanIfAvailable("setAutoWhiteBalance", auto)
    fun getAutoWhiteBalanceTemp() = getBooleanIfAvailable("getAutoWhiteBalance", false)
    
    fun setAutoWhiteBalanceCompo(auto: Boolean) = setBooleanIfAvailable("setAutoWhiteBalanceCompo", auto)

    // --- Controles de Foco e Exposição (Camera Terminal - CTRL) ---

    fun setScanningMode(mode: Int) = setPropertyIfAvailable("scanningMode", mode)
    
    private fun callNativeMethod(methodName: String, vararg args: Any?): Any? {
        if (mUVCCamera == null) return null
        try {
            val nativePtrField = mUVCCamera?.javaClass?.getDeclaredField("mNativePtr")
            nativePtrField?.isAccessible = true
            val ptr = nativePtrField?.get(mUVCCamera) as? Long ?: return null

            val argClasses = arrayOf(Long::class.javaPrimitiveType, *args.map { 
                when(it) {
                    is Int -> Int::class.javaPrimitiveType
                    is Boolean -> Boolean::class.javaPrimitiveType
                    else -> it?.javaClass
                }
            }.filterNotNull().toTypedArray())

            val method = mUVCCamera?.javaClass?.getDeclaredMethod(methodName, *argClasses)
            method?.isAccessible = true
            return method?.invoke(null, ptr, *args)
        } catch (e: Exception) {
            Log.e(TAG, "Native Method $methodName not supported: ${e.message}")
            return null
        }
    }

    fun setAutoExposureMode(auto: Boolean) {
         if (mUVCCamera == null) return
         try {
             callNativeMethod("nativeSetExposureMode", if (auto) 8 else 1)
             updateCameraParams()
         } catch (e: Exception) {
             Log.e(TAG, "Erro fatal ativando Auto Exposição nativa", e)
         }
    }
    
    fun getAutoExposureMode(): Boolean {
        if (mUVCCamera == null) return true // assume auto by default
        val mode = callNativeMethod("nativeGetExposureMode") as? Int ?: 8
        return mode != 1
    }
    
    fun getPowerlineFrequency(): Int {
        if (mUVCCamera == null) return 0
        try {
            val method = mUVCCamera?.javaClass?.getMethod("getPowerlineFrequency")
            return method?.invoke(mUVCCamera) as? Int ?: 0
        } catch (e: Exception) {
            return 0
        }
    }
    
    fun setAutoExposurePriority(priority: Int) {
         if (mUVCCamera == null) return
         try {
             val method = mUVCCamera?.javaClass?.getMethod("setExposurePriority", Int::class.javaPrimitiveType)
             method?.invoke(mUVCCamera, priority)
             updateCameraParams()
         } catch(e: Exception) {
             Log.e(TAG, "Method setExposurePriority not supported: ${e.message}")
         }
    }

    fun setExposureAbsolute(value: Int) {
        callNativeMethod("nativeSetExposure", value)
        updateCameraParams()
    }
    
    fun getExposureAbsolute() = callNativeMethod("nativeGetExposure") as? Int ?: 50
    
    fun setExposureRelative(value: Int) {
        callNativeMethod("nativeSetExposureRel", value)
        updateCameraParams()
    }
    
    fun resetCameraParams() {
        if (mUVCCamera == null) return
        try {
            // A biblioteca original 2.3.4 não possui resetCameraParams; invocar defaults manuais:
            mUVCCamera?.javaClass?.getMethod("resetBrightness")?.invoke(mUVCCamera)
            mUVCCamera?.javaClass?.getMethod("resetContrast")?.invoke(mUVCCamera)
            mUVCCamera?.javaClass?.getMethod("resetHue")?.invoke(mUVCCamera)
            mUVCCamera?.javaClass?.getMethod("resetSaturation")?.invoke(mUVCCamera)
            mUVCCamera?.javaClass?.getMethod("resetSharpness")?.invoke(mUVCCamera)
            mUVCCamera?.javaClass?.getMethod("resetGamma")?.invoke(mUVCCamera)
            mUVCCamera?.javaClass?.getMethod("resetGain")?.invoke(mUVCCamera)
            mUVCCamera?.javaClass?.getMethod("resetWhiteBlance")?.invoke(mUVCCamera)
            
            setAutoExposureMode(true)
            setAutoWhiteBalanceTemp(true)
            setAutoHue(true)
            
            updateCameraParams()
        } catch (e: Exception) {
            Log.e(TAG, "Method reset params manual fallback error: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "UsbCameraManager"
    }
}
