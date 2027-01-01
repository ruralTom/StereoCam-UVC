package com.example.meuapp3d

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.WindowManager
import androidx.core.content.ContextCompat
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Streams one of the phone's own cameras (front, or any rear lens the device exposes)
 * into the same Surface the USB camera uses, so the existing GL pipeline (crop, grade,
 * grid, photo/video) keeps working unchanged.
 *
 * A source is a (logical camera id, physical camera id) pair. Modern phones expose one
 * logical rear camera that bundles several physical sensors (wide, ultra-wide,
 * telephoto); choosing a physical camera constrains the preview stream to that lens.
 */
class PhoneCameraManager(private val context: Context, private val listener: Listener) {

    interface Listener {
        fun onPhoneCameraConnected(source: Source, width: Int, height: Int, rotationDeg: Int)
        fun onPhoneCameraDisconnected()
        fun onPhoneCameraError(error: String)
    }

    data class Source(
        val key: String,
        val logicalId: String,
        val physicalId: String?,
        val label: String,
        val front: Boolean = false
    )

    private data class PhysicalInfo(val id: String, val chars: CameraCharacteristics)

    private val TAG = "PhoneCamera"

    private val cameraManager =
        context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    @Volatile private var device: CameraDevice? = null
    @Volatile private var session: CameraCaptureSession? = null

    private fun ensureHandler(): Handler {
        handler?.let { return it }
        val t = HandlerThread("PhoneCameraThread").also { it.start() }
        thread = t
        val h = Handler(t.looper)
        handler = h
        return h
    }

    // ---- enumeration ---------------------------------------------------------

    fun listSources(): List<Source> {
        val result = mutableListOf<Source>()
        try {
            for (id in cameraManager.cameraIdList) {
                val chars = try {
                    cameraManager.getCameraCharacteristics(id)
                } catch (e: Exception) {
                    Log.w(TAG, "characteristics failed for camera $id: ${e.message}")
                    continue
                }
                val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: -1

                val physicals = mutableListOf<PhysicalInfo>()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    for (pid in chars.physicalCameraIds) {
                        if (pid == id) continue
                        val pc = try {
                            cameraManager.getCameraCharacteristics(pid)
                        } catch (e: Exception) {
                            Log.w(TAG, "characteristics failed for physical camera $pid: ${e.message}")
                            continue
                        }
                        physicals.add(PhysicalInfo(pid, pc))
                    }
                }

                if (physicals.isEmpty()) {
                    result.add(
                        Source(
                            "phone:$id", id, null, labelFor(facing, equivFocal(chars), id),
                            front = facing == CameraCharacteristics.LENS_FACING_FRONT
                        )
                    )
                } else {
                    // Some devices list "virtual" crop cameras next to the real lenses. They
                    // share a focal length with a real lens but read a smaller sensor area, so
                    // a duplicate-focal/smaller-sensor pair is the virtual one. Drop it.
                    val real = physicals.filter { p ->
                        physicals.none { o ->
                            o !== p &&
                                sameFocal(o.chars, p.chars) &&
                                sensorArea(o.chars) > sensorArea(p.chars)
                        }
                    }
                    for (p in real.ifEmpty { physicals }) {
                        val pFacing = p.chars.get(CameraCharacteristics.LENS_FACING) ?: facing
                        result.add(
                            Source(
                                "phone:$id:${p.id}", id, p.id,
                                labelFor(pFacing, equivFocal(p.chars), p.id),
                                front = pFacing == CameraCharacteristics.LENS_FACING_FRONT
                            )
                        )
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "listSources failed", e)
            listener.onPhoneCameraError("Could not enumerate the phone's cameras: ${e.message}")
        }
        return orderSources(result)
    }

    /** Main rear camera first, then the other rear lenses, then the front. */
    private fun orderSources(sources: List<Source>): List<Source> {
        fun facingRank(s: Source): Int = when {
            s.label.startsWith("Rear") -> 0
            s.label.startsWith("Front") -> 2
            else -> 1
        }
        fun kindRank(s: Source): Int = when {
            s.label.contains("wide") && !s.label.contains("ultra") -> 0
            s.label.contains("ultra") -> 1
            s.label.contains("tele") -> 2
            else -> 3
        }
        return sources.sortedWith(
            compareBy<Source>({ facingRank(it) }, { kindRank(it) }, { it.label })
        )
    }

    private fun labelFor(facing: Int, equiv: Float, fallbackId: String): String {
        val side = when (facing) {
            CameraCharacteristics.LENS_FACING_FRONT -> "Front"
            CameraCharacteristics.LENS_FACING_BACK -> "Rear"
            else -> "Camera $fallbackId"
        }
        if (equiv <= 0f) return side
        val kind = when {
            equiv < 20f -> "ultra-wide"
            equiv < 45f -> "wide"
            else -> "telephoto"
        }
        return "$side $kind \u00b7 ${equiv.roundToInt()} mm"
    }

    /** 35 mm-equivalent focal length from the physical sensor dimensions. */
    private fun equivFocal(chars: CameraCharacteristics): Float {
        val focals = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
        val size = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return 0f
        val f = focals?.minOrNull() ?: return 0f
        val diag = hypot(size.width.toDouble(), size.height.toDouble())
        if (diag <= 0.0) return 0f
        return (f * 43.2666 / diag).toFloat()
    }

    private fun sameFocal(a: CameraCharacteristics, b: CameraCharacteristics): Boolean {
        val fa = a.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: return false
        val fb = b.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: return false
        return kotlin.math.abs(fa - fb) < 0.05f
    }

    private fun sensorArea(chars: CameraCharacteristics): Float {
        val s = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return 0f
        return s.width * s.height
    }

    // ---- open / close --------------------------------------------------------

    fun open(source: Source, target: Surface, onBufferSize: (Int, Int) -> Unit) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            listener.onPhoneCameraError(
                "The app does not have the Camera permission yet. Allow Camera access for " +
                    "StereoCam, then pick the phone camera again."
            )
            return
        }
        val h = ensureHandler()
        h.post {
            closeInternal()
            openInternal(source, target, onBufferSize, h)
        }
    }

    fun close() {
        val h = handler ?: return
        h.post { closeInternal() }
    }

    fun destroy() {
        val h = handler
        if (h != null) {
            h.post { closeInternal() }
            thread?.quitSafely()
        }
        handler = null
        thread = null
    }

    private fun closeInternal() {
        try {
            session?.close()
        } catch (_: Exception) {
        }
        session = null
        try {
            device?.close()
        } catch (_: Exception) {
        }
        device = null
    }

    private fun openInternal(
        source: Source, target: Surface, onBufferSize: (Int, Int) -> Unit, h: Handler
    ) {
        try {
            val chars = cameraManager.getCameraCharacteristics(source.logicalId)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(SurfaceTexture::class.java)
            val size = pickSize(sizes)
            // The renderer owns the SurfaceTexture; ask it to size its buffers first
            onBufferSize(size.width, size.height)

            val sensorOrientation =
                chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            val front =
                chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
            val displayDeg = displayRotationDegrees()
            // Same compensation the Camera2 samples use: the buffer is in sensor
            // orientation, so rotate it upright for the current display rotation.
            val rotation = rotationFor(sensorOrientation, displayDeg, front)
            Diag.log("phone", "open ${source.key} '${source.label}' " +
                    "size=${size.width}x${size.height} sensor=$sensorOrientation " +
                    "display=$displayDeg front=$front rotation=$rotation")

            val stateCallback = object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    device = camera
                    createSession(camera, source, target, chars, size, rotation, displayDeg, h)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    if (device === camera) closeInternal()
                    listener.onPhoneCameraDisconnected()
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    val wasCurrent = device === camera
                    if (wasCurrent) closeInternal()
                    if (wasCurrent) {
                        val what = when (error) {
                            ERROR_CAMERA_IN_USE -> "already in use by another app"
                            ERROR_MAX_CAMERAS_IN_USE -> "too many cameras already open"
                            ERROR_CAMERA_DISABLED -> "disabled by the device policy"
                            ERROR_CAMERA_DEVICE -> "camera device error"
                            ERROR_CAMERA_SERVICE -> "camera service error"
                            else -> "error $error"
                        }
                        listener.onPhoneCameraError(
                            "Phone camera ${source.label} failed: $what (code $error)."
                        )
                    }
                }
            }

            cameraManager.openCamera(source.logicalId, stateCallback, h)
        } catch (e: Exception) {
            Log.e(TAG, "open failed for ${source.key}", e)
            listener.onPhoneCameraError(
                "Could not open ${source.label}: ${e.javaClass.simpleName}: ${e.message}"
            )
        }
    }

    /** Clockwise degrees to apply so this source's stream looks upright on the current display. */
    fun rotationFor(source: Source): Int {
        return try {
            val chars = cameraManager.getCameraCharacteristics(source.logicalId)
            val sensorOrientation =
                chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            val front =
                chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
            rotationFor(sensorOrientation, displayRotationDegrees(), front)
        } catch (e: Exception) {
            0
        }
    }

    // The camera's SurfaceTexture transform matrix is applied by the renderer (the buffer
    // arrives transposed: 90 degrees plus the GL row-order flip), so a fixed quarter turn
    // is added on top of the Camera2 orientation model.
    //
    // Rear lenses follow the Camera2 sample formula, sensor minus display rotation. The
    // front lens is mirrored, which reverses the apparent direction of rotation, so its
    // display term is added instead - exactly like the Camera2 samples do for the front
    // camera. Measured on the Pixel 7 Pro: front at display 90 -> 270, display 0 -> 180;
    // rear at display 90 -> 90, display 0 -> 180.
    private fun rotationFor(sensorOrientation: Int, displayDeg: Int, front: Boolean): Int {
        return if (front) {
            (sensorOrientation + displayDeg + PHONE_FRONT_OFFSET) % 360
        } else {
            (sensorOrientation - displayDeg + PHONE_REAR_OFFSET + 360) % 360
        }
    }

    private companion object {
        const val PHONE_REAR_OFFSET = 90
        const val PHONE_FRONT_OFFSET = 270
    }

    private fun createSession(
        camera: CameraDevice,
        source: Source,
        target: Surface,
        chars: CameraCharacteristics,
        size: Size,
        rotation: Int,
        displayDeg: Int,
        h: Handler
    ) {
        val sessionCallback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (device !== camera) {
                    s.close()
                    return
                }
                session = s
                try {
                    val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                    builder.addTarget(target)
                    builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                    builder.set(
                        CaptureRequest.CONTROL_AF_MODE,
                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                    )
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    pickFpsRange(chars)?.let {
                        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
                    }
                    s.setRepeatingRequest(builder.build(), null, h)

                    // Report the stream's shape in the display's own axes: the renderer
                    // fits that ratio against the viewport, which is in display coordinates.
                    // Landscape display -> the raw sensor raster (1920x1080) is already wide;
                    // portrait display -> it is shown turned, so the ratio inverts.
                    val landscape = displayDeg == 90 || displayDeg == 270
                    val w = if (landscape) size.width else size.height
                    val hgt = if (landscape) size.height else size.width
                    listener.onPhoneCameraConnected(source, w, hgt, rotation)
                } catch (e: Exception) {
                    Log.e(TAG, "starting preview failed", e)
                    listener.onPhoneCameraError(
                        "Could not start the phone camera preview: ${e.message}"
                    )
                }
            }

            override fun onConfigureFailed(s: CameraCaptureSession) {
                listener.onPhoneCameraError(
                    "The phone camera refused the preview configuration for ${source.label}."
                )
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val config = OutputConfiguration(target)
                if (source.physicalId != null) {
                    config.setPhysicalCameraId(source.physicalId)
                }
                val sessionConfig = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(config),
                    context.mainExecutor,
                    sessionCallback
                )
                camera.createCaptureSession(sessionConfig)
            } else {
                camera.createCaptureSession(listOf(target), sessionCallback, h)
            }
        } catch (e: Exception) {
            Log.e(TAG, "createCaptureSession failed for ${source.key}", e)
            listener.onPhoneCameraError(
                "Could not configure ${source.label}: ${e.javaClass.simpleName}: ${e.message}"
            )
        }
    }

    private fun pickSize(sizes: Array<Size>?): Size {
        if (sizes == null || sizes.isEmpty()) return Size(1920, 1080)
        sizes.firstOrNull { it.width == 1920 && it.height == 1080 }?.let { return it }
        val medium = sizes
            .filter { it.width in 960..1920 && it.height <= 1080 }
            .maxByOrNull { it.width.toLong() * it.height }
        if (medium != null) return medium
        return sizes.maxByOrNull { it.width.toLong() * it.height } ?: Size(1920, 1080)
    }

    private fun pickFpsRange(chars: CameraCharacteristics): Range<Int>? {
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?: return null
        return ranges.firstOrNull { it.upper == 30 && it.lower == 30 }
            ?: ranges.filter { it.upper == 30 }.maxByOrNull { it.lower }
            ?: ranges.maxByOrNull { it.upper }
    }

    private fun displayRotationDegrees(): Int {
        return try {
            val rotation = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                context.display?.rotation ?: Surface.ROTATION_0
            } else {
                val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                @Suppress("DEPRECATION")
                wm.defaultDisplay.rotation
            }
            when (rotation) {
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }
        } catch (e: Exception) {
            0
        }
    }
}
