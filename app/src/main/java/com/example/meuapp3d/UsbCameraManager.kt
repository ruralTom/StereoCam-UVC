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

    // Human-readable log of the most recent open attempt, shown on screen if it fails
    private var lastOpenInfo = "No camera open attempted yet."

    fun getOpenDiagnostics(): String = lastOpenInfo
    
    // ...

    private fun connectToDevice(device: UsbDevice) {
        Diag.log("connectToDevice", "device=${device.deviceName} usbMonitor=${mUSBMonitor != null}")
        val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        // The USB_PERMISSION broadcast (and UsbManager.grantPermission from the system
        // dialog) can land a beat before UsbManager.hasPermission() starts reporting
        // true on newer Android builds. Without this wait, openDevice() throws
        // SecurityException and the app never gets as far as opening the camera.
        var permitted = usbManager.hasPermission(device)
        var waited = 0
        while (!permitted && waited < 1500) {
            Thread.sleep(100)
            waited += 100
            permitted = usbManager.hasPermission(device)
        }
        Diag.log("connectToDevice", "hasPermission=$permitted (waited ${waited}ms)")
        if (!permitted) {
            lastOpenInfo = "USB permission report says granted, but UsbManager.hasPermission() is still false after ${waited}ms."
            Diag.log("connectToDevice", "permission still false -> asking user to retry")
            listener.onCameraError(
                "USB permission isn't active yet.\n\n" +
                    "If you just tapped OK, try picking the camera again in a moment.\n\n" +
                    "If it keeps failing: this phone blocks USB video devices while the system CAMERA or MICROPHONE privacy toggle is on. " +
                    "Turn the camera/microphone access tiles back on (Quick Settings, or Settings > Security & privacy), then pick the camera again.\n\n" +
                    lastOpenInfo
            )
            return
        }
        try {
            // Use USBMonitor to open device and get ControlBlock
            var ctrlBlock: USBMonitor.UsbControlBlock? = null
            try {
                ctrlBlock = mUSBMonitor?.openDevice(device)
            } catch (se: SecurityException) {
                Diag.log("connectToDevice", "openDevice SecurityException, retrying once after 500ms")
                Thread.sleep(500)
                ctrlBlock = mUSBMonitor?.openDevice(device)
            }
            Diag.log("connectToDevice", "openDevice returned ${if (ctrlBlock != null) "control block" else "NULL"}")
            if (ctrlBlock != null) {
                mCtrlBlock = ctrlBlock
                openCamera(ctrlBlock)
                // Listener called inside openCamera now, or we can call here if we knew the size.
                // Better to call in openCamera after size is set.
            } else {
                val msg = "Failed to open USB control block\n\n$lastOpenInfo"
                lastOpenInfo = msg
                Diag.log("connectToDevice", "openDevice null -> reporting error")
                listener.onCameraError(msg)
            }
        } catch (e: Exception) {
            val detail = Diag.describeThrowable(e)
            Diag.log("connectToDevice", "EXCEPTION $detail")
            lastOpenInfo = "connectToDevice exception: $detail"
            listener.onCameraError("Could not open USB device: ${e.javaClass.simpleName}: ${e.message}\n\n$detail")
        }
    }

    private fun openCamera(ctrlBlock: USBMonitor.UsbControlBlock) {
        Diag.log("openCamera", "camera.open() starting")
        val camera = UVCCamera()
        val sb = StringBuilder()
        try {
            camera.open(ctrlBlock)
            Diag.log("openCamera", "camera.open() OK")
            dumpControlSupport(camera)

            val supported: List<com.serenegiant.usb.Size> = try {
                camera.supportedSizeList ?: emptyList()
            } catch (e: Exception) {
                sb.append("supportedSizeList failed: ${e.message}\n")
                emptyList()
            }
            Diag.log("openCamera", "supported sizes: " + supported.joinToString(",") { "${it.width}x${it.height}" })
            sb.append("Supported sizes: ")
            sb.append(
                if (supported.isEmpty()) "(none reported)"
                else supported.joinToString(", ") { "${it.width}x${it.height}" }
            ).append("\n")

            // Candidate order: the stereo modes this app was built around first, then every
            // mode the camera actually advertises (largest first). This is what lets cameras
            // that do not offer 3840x1080 or 1920x1080 still open.
            val candidates = LinkedHashSet<Pair<Int, Int>>()
            candidates.add(3840 to 1080)
            candidates.add(2560 to 720)
            candidates.add(1920 to 1080)
            candidates.add(1600 to 600)
            candidates.add(1280 to 480)
            candidates.add(640 to 240)
            supported.sortedByDescending { it.width.toLong() * it.height }.forEach {
                candidates.add(it.width to it.height)
            }
            if (supported.isEmpty()) candidates.add(640 to 480)

            // Try the selected stream format first, then the other one
            val formats = LinkedHashSet<Int>()
            formats.add(mCurrentFrameFormat)
            formats.add(
                if (mCurrentFrameFormat == UVCCamera.FRAME_FORMAT_MJPEG) UVCCamera.FRAME_FORMAT_YUYV
                else UVCCamera.FRAME_FORMAT_MJPEG
            )

            var chosen: Pair<Int, Int>? = null
            var chosenFormat = mCurrentFrameFormat
            outer@ for (fmt in formats) {
                val fmtName = if (fmt == UVCCamera.FRAME_FORMAT_MJPEG) "MJPEG" else "YUYV"
                for (c in candidates) {
                    try {
                        camera.setPreviewSize(c.first, c.second, fmt)
                        chosen = c
                        chosenFormat = fmt
                        break@outer
                    } catch (e: Exception) {
                        sb.append("  ${c.first}x${c.second} $fmtName rejected: ${e.message}\n")
                    }
                }
            }

            if (chosen == null) {
                lastOpenInfo = sb.toString() + "No advertised mode could be started.\n"
                Diag.log("openCamera", "no mode could be started")
                try { camera.destroy() } catch (_: Exception) {}
                listener.onCameraError("Camera opened, but none of its video modes could be started.\n\n$lastOpenInfo")
                return
            }

            currentWidth = chosen.first
            currentHeight = chosen.second
            mCurrentFrameFormat = chosenFormat
            sb.append("Chosen: ${currentWidth}x${currentHeight} ${if (chosenFormat == UVCCamera.FRAME_FORMAT_MJPEG) "MJPEG" else "YUYV"}\n")
            Diag.log("openCamera", "chosen ${currentWidth}x${currentHeight} fmt=$chosenFormat")

            if (mPreviewSurface != null) {
                Log.d(TAG, "Starting preview on surface: $mPreviewSurface")
                camera.setPreviewDisplay(mPreviewSurface)
                Thread.sleep(200) 
                camera.startPreview()
            } else {
                Log.w(TAG, "Preview Surface is NULL, delaying preview start until surface is set.")
            }
            mUVCCamera = camera
            lastOpenInfo = sb.toString()
            Log.d(TAG, "Camera opened successfully. Resolutions: ${camera.supportedSize}")
            
            // Force a factory reset of the native camera parameters,
            // which enables Auto Exposure, Auto White Balance and Auto Focus.
            resetCameraParams()
            
            // Notify listener with actual resolution
            listener.onCameraConnected(currentWidth, currentHeight)
            
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open camera", e)
            Diag.log("openCamera", "FAILED ${Diag.describeThrowable(e)}")
            lastOpenInfo = sb.toString() + "Open failed: ${e.message}\n"
            try { camera.destroy() } catch (_: Exception) {}
            listener.onCameraError("Could not open camera: ${e.message}\n\n$lastOpenInfo")
        }
    }

    // Custom USB Permission handling to bypass library crash
    private val ACTION_USB_PERMISSION = "com.example.meuapp3d.USB_PERMISSION"
    private var mPermissionIntent: PendingIntent? = null
    private var isReceiverRegistered = false

    private val mUsbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action
            Diag.log("receiver", "onReceive action=$action")
            if (ACTION_USB_PERMISSION == action) {
                synchronized(this) {
                    val device: UsbDevice? = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    Diag.log("receiver", "permission granted=$granted device=${device?.deviceName}")
                    if (granted) {
                        if (device != null) {
                            connectToDevice(device)
                        }
                    } else {
                        Log.d(TAG, "permission denied for device $device")
                        listener.onCameraError("USB permission denied")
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
        Diag.init(context)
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
            Diag.log("register", "receiver registered, sdk=${Build.VERSION.SDK_INT}")
            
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
            Diag.log("unregister", "unregistering receiver")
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
                    listener.onCameraError("Error starting preview: ${e.message}")
                }
            } else {
                // Surface destroyed, stop preview to avoid crash/battery drain
                mUVCCamera?.stopPreview()
            }
        }
    }

    fun requestPermission(device: UsbDevice) {
        val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        Diag.log("requestPermission", "device=${device.deviceName} hasPermission=${usbManager.hasPermission(device)} intent=${mPermissionIntent != null}")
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
            listener.onCameraError("Camera not connected (CtrlBlock null)")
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
            listener.onCameraError("Failed to change resolution: ${e.message}")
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


    private fun isSbsLike(width: Int, height: Int): Boolean {
        if (height <= 0) return false
        val ratio = width.toDouble() / height
        // 2 x 16:9 = 32:9 (e.g. 3840x1080, 2560x720) or 2 x 4:3 = 8:3 (e.g. 2560x960)
        return Math.abs(ratio - 32.0 / 9.0) < 0.08 || Math.abs(ratio - 8.0 / 3.0) < 0.08
    }

    private fun appendSizeList(sb: StringBuilder, indent: String, sizes: List<com.serenegiant.usb.Size>?) {
        if (sizes.isNullOrEmpty()) {
            sb.append("${indent}No sizes reported.\n")
            return
        }
        // The native list can repeat the same resolution for each frame interval.
        val unique = LinkedHashMap<String, com.serenegiant.usb.Size>()
        sizes.forEach { s -> if (!unique.containsKey("${s.width}x${s.height}")) unique["${s.width}x${s.height}"] = s }
        unique.values
            .sortedWith(compareByDescending<com.serenegiant.usb.Size> { it.width * it.height }.thenByDescending { it.width })
            .forEach { s ->
                val fps = try { s.fps } catch (e: Exception) { null }
                val fpsText = if (fps != null && fps.isNotEmpty()) {
                    "  fps " + fps.joinToString("/") { f ->
                        if (f % 1f == 0f) f.toInt().toString() else String.format("%.1f", f)
                    }
                } else ""
                val tag = when {
                    isSbsLike(s.width, s.height) -> "   <-- SBS (2 x 16:9 or 2 x 4:3)"
                    s.height > 0 && Math.abs(s.width.toDouble() / s.height - 16.0 / 9.0) < 0.05 -> "   (16:9 single view)"
                    else -> ""
                }
                sb.append("${indent}- ${s.width}x${s.height}$fpsText$tag\n")
            }
    }

    // Probes every attached USB device: descriptors for everything, and for UVC
    // devices (class 14) an attempt to open them and list the supported sizes.
    // Devices without USB permission must be picked once in Select Camera first.
    fun getUsbProbeReport(): String {
        val sb = StringBuilder()
        sb.append("=== USB Probe ===\n")
        val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        val devices = usbManager.deviceList.values.sortedBy { it.deviceName }
        if (devices.isEmpty()) {
            sb.append("No USB devices attached.\n")
            return sb.toString()
        }
        val activeName = mUVCCamera?.device?.deviceName
        for (dev in devices) {
            sb.append("\nDevice ${dev.deviceName}\n")
            sb.append("  VID:PID %04X:%04X  class %d/%d  interfaces %d\n".format(
                dev.vendorId, dev.productId, dev.deviceClass, dev.deviceSubclass, dev.interfaceCount))
            var isUvc = false
            for (i in 0 until dev.interfaceCount) {
                val intf = dev.getInterface(i)
                if (intf.interfaceClass == 14) isUvc = true
                sb.append("  iface %d: class %d subclass %d protocol %d endpoints %d\n".format(
                    intf.id, intf.interfaceClass, intf.interfaceSubclass, intf.interfaceProtocol, intf.endpointCount))
            }
            if (!isUvc) {
                sb.append("  Not a UVC (video class) device.\n")
                continue
            }
            val hasPerm = usbManager.hasPermission(dev)
            sb.append("  UVC: yes   USB permission: ${if (hasPerm) "granted" else "not granted"}\n")
            if (dev.deviceName == activeName) {
                sb.append("  Currently used by the preview stream, sizes from the live camera:\n")
                appendSizeList(sb, "  ", mUVCCamera?.supportedSizeList)
                continue
            }
            if (!hasPerm) {
                sb.append("  Pick it once in Select Camera to grant permission, then probe again.\n")
                continue
            }
            // Temporarily claim the device just long enough to read its size list.
            var probeMonitor: USBMonitor? = null
            var camera: UVCCamera? = null
            var ctrlBlock: USBMonitor.UsbControlBlock? = null
            try {
                probeMonitor = USBMonitor(context, mDummyListener)
                ctrlBlock = probeMonitor.openDevice(dev)
                if (ctrlBlock == null) {
                    sb.append("  Could not open the device (openDevice returned null).\n")
                } else {
                    camera = UVCCamera()
                    camera.open(ctrlBlock)
                    val sizes = try { camera.supportedSizeList } catch (e: Exception) {
                        sb.append("  Reading sizes failed: ${e.message}\n")
                        null
                    }
                    if (sizes != null) appendSizeList(sb, "  ", sizes)
                }
            } catch (e: Exception) {
                sb.append("  Probe failed: ${e.message}\n")
            } finally {
                try { camera?.stopPreview() } catch (_: Exception) {}
                try { camera?.destroy() } catch (_: Exception) {}
                try { ctrlBlock?.close() } catch (_: Exception) {}
                try { probeMonitor?.destroy() } catch (_: Exception) {}
            }
        }
        return sb.toString()
    }

    fun getCapabilitiesReport(): String {
        val sb = StringBuilder()
        sb.append("=== Camera Capabilities Report ===\n")
        sb.append("Date: ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())}\n")
        
        if (mUVCCamera == null) {
            sb.append("Status: Camera NOT connected.\n")
            return sb.toString()
        }
        sb.append("Status: Connected\n\n")

        sb.append("--- Supported Resolutions ---\n")
        try {
            val sizes = mUVCCamera?.supportedSizeList
            if (sizes.isNullOrEmpty()) {
                sb.append("None reported (or error reading).\n")
            } else {
                sizes.forEach { size ->
                    sb.append(" - ${size.width}x${size.height}\n")
                }
            }
        } catch (e: Exception) {
            sb.append("Error reading resolutions: ${e.message}\n")
        }
        sb.append("\n")

        sb.append("--- Image Controls ---\n")
        
        fun checkControl(name: String, getter: () -> Int?) {
            try {
                val value = getter()
                sb.append("$name: Supported (Current value: $value)\n")
            } catch (e: Exception) {
                sb.append("$name: Not Supported / Error (${e.message})\n")
            }
        }

        // Try to read the current values to confirm support
        // Note: native UVCCamera may not expose MIN/MAX getters easily without reflection or specific methods.
        // Let's try to read the current value.
        
        checkControl("Brightness") { mUVCCamera?.brightness }
        checkControl("Contrast") { mUVCCamera?.contrast }
        checkControl("Hue") { mUVCCamera?.hue }
        checkControl("Saturation") { mUVCCamera?.saturation }
        checkControl("Sharpness") { mUVCCamera?.sharpness }
        checkControl("Gamma") { mUVCCamera?.gamma }
        checkControl("Gain") { mUVCCamera?.gain }

        // Expanded checks
        checkControl("Focus") { mUVCCamera?.focus }
        checkControl("Zoom") { mUVCCamera?.zoom }
        
        // Manual reflection checks for features that might not have direct properties properties in this wrapper version
        fun checkFeature(name: String, methodNames: List<String>) {
             var found = false
             for (methodName in methodNames) {
                 try {
                     mUVCCamera?.javaClass?.getMethod(methodName)
                     sb.append("$name: Probably Supported (method $methodName exists)\n")
                     found = true
                     break
                 } catch (e: Exception) {}
             }
             if (!found) {
                 sb.append("$name: Not detected in the library\n")
             }
        }

        // --- DEV ONLY: Dump all UVCCamera methods to Screen to find WDR/HDR ---
        sb.append("\n--- Hidden Hardware Features ---\n")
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
                    sb.append("No WDR/HDR/Dynamic feature found in the camera DLL.\n")
                }
            } catch(e:Exception){
                sb.append("Error reading features: ${e.message}\n")
            }
        }

        sb.append("\n--- Automatic Modes (API Detection) ---\n")
        checkFeature("Auto Focus", listOf("getAutoFocus", "setAutoFocus"))
        checkFeature("Auto Exposure", listOf("getAutoExposure", "setAutoExposure"))
        checkFeature("Auto WhiteBalance", listOf("getAutoWhiteBlance", "setAutoWhiteBlance", "getAutoWhiteBalance", "setAutoWhiteBalance"))
        
        sb.append("\n--- Other ---\n")
        checkFeature("Backlight Compensation", listOf("getBacklightComp", "setBacklightComp"))
        checkFeature("Powerline Frequency (50/60Hz)", listOf("getPowerlineFrequency", "setPowerlineFrequency"))

        sb.append("\n--- Technical Details ---\n")
        sb.append("Vendor ID: ${mUVCCamera?.device?.vendorId}\n")
        sb.append("Product ID: ${mUVCCamera?.device?.productId}\n")
        sb.append("Device Name: ${mUVCCamera?.device?.deviceName}\n")
        
        return sb.toString()
    }
    
    fun getCameraIdentifier(): String? {
        val device = mUVCCamera?.device ?: return null
        return "${device.vendorId}_${device.productId}"
    }

    // --- Image Processing Procedures (Processing Units - PU) ---

    private fun updateCameraParams() {
        try {
            val method = mUVCCamera?.javaClass?.getMethod("updateCameraParams")
            method?.invoke(mUVCCamera)
        } catch (e: Exception) { }
    }

    /** One-shot dump of the camera's UVC processing-unit support flags and ranges. */
    private fun dumpControlSupport(camera: UVCCamera) {
        try {
            // support flags are filled lazily, so force a refresh before reading them
            try { camera.updateCameraParams() } catch (e: Exception) { Diag.log("controls", "updateCameraParams failed: ${e.message}") }
            fun field(name: String): Int? = try {
                val f = camera.javaClass.getDeclaredField(name)
                f.isAccessible = true
                f.get(camera) as? Int
            } catch (e: Exception) { null }

            fun fieldLong(name: String): Long? = try {
                val f = camera.javaClass.getDeclaredField(name)
                f.isAccessible = true
                f.get(camera) as? Long
            } catch (e: Exception) { null }

            val proc = fieldLong("mProcSupports") ?: 0L
            val ctrl = fieldLong("mControlSupports") ?: 0L
            Diag.log("controls", "mProcSupports=0x${proc.toString(16)} mControlSupports=0x${ctrl.toString(16)}")
            val names = listOf(
                "Brightness" to UVCCamera.PU_BRIGHTNESS,
                "Contrast" to UVCCamera.PU_CONTRAST,
                "Saturation" to UVCCamera.PU_SATURATION,
                "Sharpness" to UVCCamera.PU_SHARPNESS,
                "Gamma" to UVCCamera.PU_GAMMA,
                "Hue" to UVCCamera.PU_HUE,
                "Gain" to UVCCamera.PU_GAIN,
                "BacklightComp" to UVCCamera.PU_BACKLIGHT,
                "WhiteBlance" to UVCCamera.PU_WB_TEMP,
                "AutoWhiteBlance" to UVCCamera.PU_WB_TEMP_AUTO
            )
            for ((label, flag) in names) {
                val supported = try { camera.checkSupportFlag(flag.toLong()) } catch (e: Exception) { false }
                Diag.log("controls", "$label supported=$supported")
            }
            for (n in listOf("Brightness", "Contrast", "Saturation", "Sharpness", "Gamma", "Hue", "Gain", "WhiteBlance")) {
                Diag.log("controls", "range $n: min=${field("m${n}Min")} max=${field("m${n}Max")} def=${field("m${n}Def")}")
            }
        } catch (e: Exception) {
            Diag.log("controls", "dump failed: ${Diag.describeThrowable(e)}")
        }
    }

    private fun setPropertyIfAvailable(propertyName: String, value: Int, scale100: Boolean = false) {
        if (mUVCCamera == null) {
            Diag.log("prop", "set$propertyName=$value skipped (camera null)")
            return
        }
        val argType = value
        try {
            if (scale100) {
                 // Try to get max/min to scale it properly (complex without direct UVCCamera fork info)
                 // Or just pass the 0-100 value and hope the native layer scales it or it accepts 0-100
                 // Often setBrightness(0-100) in Jiangdongguo wraps it itself, 
                 // but we'll try setting the property directly.
            }
            // Trying field/property set via reflection since some forks don't have all setters public
            val method = mUVCCamera?.javaClass?.getMethod("set" + propertyName.replaceFirstChar { it.uppercase() }, Int::class.javaPrimitiveType)
            method?.invoke(mUVCCamera, argType)
            updateCameraParams()
            Diag.log("prop", "set$propertyName($argType) OK")
        } catch (e: Exception) {
            Log.e(TAG, "Property $propertyName not supported: ${e.message}")
            Diag.log("prop", "set$propertyName($argType) FAILED: ${e.javaClass.simpleName}: ${e.message}")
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
            Diag.log("prop", "$methodName() -> $result")
            return result as? Int ?: default
        } catch (e: Exception) {
            Diag.log("prop", "get$propertyName FAILED: ${e.javaClass.simpleName}: ${e.message}")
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

    // --- Focus and Exposure Controls (Camera Terminal - CTRL) ---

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
             Log.e(TAG, "Fatal error enabling native Auto Exposure", e)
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
            // The original 2.3.4 library has no resetCameraParams; call manual defaults:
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
