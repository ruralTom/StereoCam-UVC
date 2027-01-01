package com.example.meuapp3d

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

class CameraRenderer(private val listener: RendererListener, private val context: android.content.Context) : Runnable, SurfaceTexture.OnFrameAvailableListener {

    interface RendererListener {
        fun onSurfaceCreated(inputSurface: Surface)
        fun onRendererError(message: String) {}

        /**
         * Where the rendered frame actually sits inside the view, in view-normalized
         * coordinates (0..1). Fit-center letterboxing and aspect crop mean this is often
         * smaller than the view; overlays draw inside it so guides line up with the image.
         * [eyeSplit] is true in SBS, where the rect holds two eyes side by side.
         */
        fun onPreviewGeometry(rect: android.graphics.RectF, eyeSplit: Boolean) {}
    }

    companion object {
        const val SAVE_FORMAT_SBS = 0
        const val SAVE_FORMAT_ANAGLYPH = 1
        const val SAVE_FORMAT_DUAL = 2
        const val SAVE_FORMAT_2D = 3
    }

    private val TAG = "CameraRenderer"
    private var mRenderThread: Thread? = null
    private var mIsRunning = false
    private val mSync = Object()
    
    // Display Surface (Output)
    private var mDisplaySurfaceTexture: SurfaceTexture? = null
    
    // Camera Surface (Input)
    private var mCameraTextureId = -1
    @Volatile private var mCameraSurfaceTexture: SurfaceTexture? = null
    private var mCameraSurface: Surface? = null
    
    // EGL
    private var mEGLDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var mEGLContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var mEGLSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var mEGLConfig: EGLConfig? = null
    
    // GL Logic
    private var mProgramId = 0
    private var mShaderError: String? = null
    private var mPositionHandle = 0
    private var mTextureCoordHandle = 0
    private var mMVPMatrixHandle = 0
    private var mTextureHandle = 0
    private var mModeHandle = 0
    private var mParallaxHHandle = 0
    private var mParallaxVHandle = 0
    private var mVignetteStrengthHandle = 0
    private var mSTMatrixHandle = 0
    private var mRotate180Handle = 0
    private var mInputRotationHandle = 0
    private var mInputMirrorHandle = 0
    
    private val mSTMatrix = FloatArray(16)
    private var mLastSTMatrix: String = ""
    private val mMVPMatrix = FloatArray(16)
    
    // State
    private var requestRender = false
    private var mMode = 0 // 0=2D, 1=SBS, 2=Anaglyph
    // 2D single-lens crop: 1 = left half of the frame, 2 = right half.
    // Only applied when the incoming stream is actually a stereo pair (aspect > 1.8).
    private var m2DEye = 1
    private var mCrop2DHandle = 0
    private var mCropOffsetHandle = 0
    private var mCropScaleHandle = 0
    @Volatile private var mFrameCount = 0L
    private var mParallaxH = 0f
    private var mParallaxV = 0f
    private var mVignetteStrength = 0.0f
    private var mAspectRatio = 0f // 0=Auto, 1.0=1:1, 1.777=16:9, 2.35=21:9, etc
    // false = crop the frame to the chosen aspect (central cut, no distortion)
    // true  = squeeze the whole frame into the chosen aspect (anamorphic stretch)
    private var mStretchToRatio = false
    private var mRotate180 = false
    // Quarter-turns applied to the incoming texture before anything else.
    // Used by the phone camera: Camera2 hands over sensor-oriented buffers.
    private var mInputRotation = 0
    // Front-facing phone camera preview is mirrored, like the stock camera app.
    private var mInputMirror = false
    
    // EIS
    private var mEisActive = false
    private var mEisOffsetX = 0f
    private var mEisOffsetY = 0f
    private var mEisActiveHandle = 0
    private var mEisOffsetHandle = 0

    // Color grade state + uniform handles
    private var mGrade = ColorGrade()
    private var mExposureHandle = 0
    private var mContrastHandle = 0
    private var mSaturationHandle = 0
    private var mVibranceHandle = 0
    private var mTemperatureHandle = 0
    private var mTintHandle = 0
    private var mGammaHandle = 0
    private var mHighlightsHandle = 0
    private var mShadowsHandle = 0
    private var mGrainHandle = 0
    private var mSeedHandle = 0
    private var mLookHandle = 0

    // Recording
    private var mRecorder: VideoRecorder? = null
    private var mIsRecording = false
    private var mRecordingStartRequest = false
    private var mRecordingStopRequest = false
    private var mRecFile: java.io.File? = null
    private var mRecWidth = 0
    private var mRecHeight = 0
    private var mRecFormat = SAVE_FORMAT_SBS
    
    // Photo Capture
    private var mCapturePhotoRequest = false
    private var mCaptureFile: java.io.File? = null
    private var mCaptureFormat = SAVE_FORMAT_SBS
    private var mIsCaptureMode = false
    // Recording draws off-screen through the same drawFrame; geometry must not be published from it
    private var mDrawingOffscreen = false
    private var mLastGeom: android.graphics.RectF? = null
    private var mLastGeomSplit = false
    
    // Dimensions
    private var mViewWidth = 0
    private var mViewHeight = 0
    private var mCameraWidth = 1920
    private var mCameraHeight = 1080
    
    // Buffers
    private val vertexBuffer: FloatBuffer
    private val textureBuffer: FloatBuffer
    
    // Full Screen Quad
    private val vertexCoords = floatArrayOf(
        -1.0f, -1.0f, 0.0f,
         1.0f, -1.0f, 0.0f,
        -1.0f,  1.0f, 0.0f,
         1.0f,  1.0f, 0.0f
    )
    
    private val textureCoords = floatArrayOf(
        0.0f, 0.0f,
        1.0f, 0.0f,
        0.0f, 1.0f,
        1.0f, 1.0f
    )

    init {
        vertexBuffer = ByteBuffer.allocateDirect(vertexCoords.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
        vertexBuffer.put(vertexCoords).position(0)
        
        textureBuffer = ByteBuffer.allocateDirect(textureCoords.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
        textureBuffer.put(textureCoords).position(0)
        
        Matrix.setIdentityM(mMVPMatrix, 0)
    }

    fun start(displayST: SurfaceTexture, width: Int, height: Int) {
        if (mIsRunning) {
            // Update dimensions even if already running
            mViewWidth = width
            mViewHeight = height
            return
        }
        mDisplaySurfaceTexture = displayST
        mViewWidth = width
        mViewHeight = height
        mIsRunning = true
        mRenderThread = Thread(this, "GLRenderThread")
        mRenderThread?.start()
    }
    
    fun stop() {
        mIsRunning = false
        synchronized(mSync) {
            requestRender = true
            mSync.notifyAll()
        }
        try {
            mRenderThread?.join()
        } catch (e: InterruptedException) {
            e.printStackTrace()
        }
        mRenderThread = null
    }
    
    fun setMode(mode: Int) {
        synchronized(mSync) {
            mMode = mode
            requestRender = true
            mSync.notifyAll()
        }
    }

    fun set2DEye(eye: Int) {
        synchronized(mSync) {
            m2DEye = if (eye == 2) 2 else 1
            requestRender = true
            mSync.notifyAll()
        }
    }

    fun get2DEye(): Int = m2DEye

    fun getFrameCount(): Long = mFrameCount
    
    fun setParallax(h: Float, v: Float) {
        mParallaxH = h
        mParallaxV = v
    }

    fun setEisActive(active: Boolean) {
        synchronized(mSync) {
            mEisActive = active
            requestRender = true
            mSync.notifyAll()
        }
    }

    fun setEisOffset(x: Float, y: Float) {
        synchronized(mSync) {
            mEisOffsetX = x
            mEisOffsetY = y
            requestRender = true
            mSync.notifyAll()
        }
    }

    fun startRecording(file: java.io.File, width: Int, height: Int, format: Int) {
        synchronized(mSync) {
            mRecFile = file
            mRecWidth = width
            mRecHeight = height
            mRecFormat = format
            mRecordingStartRequest = true
            requestRender = true
            mSync.notifyAll()
        }
    }

    fun stopRecording() {
        synchronized(mSync) {
            mRecordingStopRequest = true
            requestRender = true
            mSync.notifyAll()
        }
    }
    
    fun capturePhoto(file: java.io.File, format: Int) {
        synchronized(mSync) {
            mCaptureFile = file
            mCaptureFormat = format
            mCapturePhotoRequest = true
            requestRender = true
            mSync.notifyAll()
        }
    }

    override fun run() {
        initGL()
        
        // Notify listener that input surface is ready
        mCameraSurfaceTexture?.let {
            mCameraSurface = Surface(it)
            listener.onSurfaceCreated(mCameraSurface!!)
        }
        
        while (mIsRunning) {
            synchronized(mSync) {
                while (mIsRunning && !requestRender) {
                    try {
                        mSync.wait()
                    } catch (e: InterruptedException) {
                        e.printStackTrace()
                    }
                }
                requestRender = false
            }
            
            if (mIsRunning) {
            if (mIsRunning) {
                mCameraSurfaceTexture?.updateTexImage()
                mCameraSurfaceTexture?.getTransformMatrix(mSTMatrix)
                logSTMatrixIfChanged()
                
                // Draw to Display
                GLES20.glViewport(0, 0, mViewWidth, mViewHeight)
                drawFrame(mViewWidth, mViewHeight)
                EGL14.eglSwapBuffers(mEGLDisplay, mEGLSurface)
                
                // Handle Recording
                handleRecording()
                
                // Handle Photo Capture
                handlePhotoCapture()
            }
            }
        }
        
        releaseGL()
    }
    
    private fun logSTMatrixIfChanged() {
        val txt = mSTMatrix.joinToString(",") { String.format(java.util.Locale.US, "%.3f", it) }
        if (txt != mLastSTMatrix) {
            mLastSTMatrix = txt
            Diag.log("phone", "stmatrix $txt")
        }
    }

    private fun handleRecording() {
        if (mRecordingStartRequest) {
            mRecordingStartRequest = false
            try {
                mRecorder = VideoRecorder(mRecWidth, mRecHeight, mRecFile!!, mEGLContext)
                mRecorder?.start()
                mIsRecording = true
                Log.d(TAG, "Recording started: ${mRecWidth}x${mRecHeight}")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start recording", e)
                mIsRecording = false
            }
        }
        
        if (mRecordingStopRequest) {
            mRecordingStopRequest = false
            mIsRecording = false
            mRecorder?.drainEncoder(true)
            mRecorder?.release()
            mRecorder = null
            Log.d(TAG, "Recording stopped")
        }
        
        if (mIsRecording && mRecorder != null) {
            mRecorder?.makeCurrent()
            GLES20.glViewport(0, 0, mRecWidth, mRecHeight)
            
            // Record in the chosen mode off-screen
            val prevMode = mMode
            if (mRecFormat == SAVE_FORMAT_SBS) {
                 mMode = 1 
            } else if (mRecFormat == SAVE_FORMAT_ANAGLYPH) {
                 mMode = 2
            } else if (mRecFormat == SAVE_FORMAT_2D) {
                mMode = 0
            }
            
            mDrawingOffscreen = true
            drawFrame(mRecWidth, mRecHeight)
            mDrawingOffscreen = false
            
            mMode = prevMode // Restore mode
            
            mCameraSurfaceTexture?.timestamp?.let { 
                 mRecorder?.setPresentationTime(it) 
            }
            mRecorder?.swapBuffers()
            mRecorder?.drainEncoder(false)
            
            // Restore Display Context
            EGL14.eglMakeCurrent(mEGLDisplay, mEGLSurface, mEGLSurface, mEGLContext)
        }
    }
    
    private fun handlePhotoCapture() {
        if (mCapturePhotoRequest && mCaptureFile != null) {
            mCapturePhotoRequest = false
            val file = mCaptureFile!!
            val format = mCaptureFormat
            mCaptureFile = null
            
            try {
                // Calculate the resolution the same way as for video:
                // Fixed height = camera height
                // Width = height * aspect ratio
                val height = mCameraHeight
                val camRatio = if (mCameraHeight > 0) mCameraWidth.toFloat() / mCameraHeight.toFloat() else 1.777f
                val dualInputCapture = camRatio > 1.8f
                // If Dual mode + fixed Aspect Ratio, we must render at DOUBLE width (32:9 instead of 16:9)
                // so each eye gets the full requested aspect ratio.
                val effectiveAspectRatio = if (format == SAVE_FORMAT_DUAL && mAspectRatio > 0) {
                    mAspectRatio * 2f
                } else if (format == SAVE_FORMAT_2D) {
                    // Single-eye still: half the frame when the source is a stereo pair
                    if (mAspectRatio > 0) mAspectRatio else if (dualInputCapture) camRatio / 2f else camRatio
                } else if (mAspectRatio > 0) {
                    mAspectRatio 
                } else {
                    camRatio
                }
                
                var width = (height * effectiveAspectRatio).toInt()
                
                // Ensure even dimensions
                if (width % 2 != 0) width++
                
                // --- FBO Implementation for Off-screen High-Res Rendering ---
                // Create Framebuffer
                val framebuffers = IntArray(1)
                GLES20.glGenFramebuffers(1, framebuffers, 0)
                val framebufferId = framebuffers[0]
                
                // Create Texture for FBO
                val fboTextures = IntArray(1)
                GLES20.glGenTextures(1, fboTextures, 0)
                val fboTextureId = fboTextures[0]
                
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTextureId)
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
                GLES20.glTexParameterf(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR.toFloat())
                GLES20.glTexParameterf(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR.toFloat())
                
                // Bind Framebuffer and attach texture
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebufferId)
                GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, fboTextureId, 0)
                
                // Check status
                val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
                if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                    throw RuntimeException("FBO Error: $status")
                }
                
                // FBO resolution and drawing setup
                GLES20.glViewport(0, 0, width, height)
                
                val prevMode = mMode
                if (format == SAVE_FORMAT_DUAL) {
                    mMode = 1 // Dual needs SBS to split logic
                } else if (format == SAVE_FORMAT_SBS) {
                    mMode = 1
                } else if (format == SAVE_FORMAT_ANAGLYPH) {
                    mMode = 2
                } else if (format == SAVE_FORMAT_2D) {
                    mMode = 0
                }
                
                mIsCaptureMode = true
                drawFrame(width, height)
                mIsCaptureMode = false
                
                mMode = prevMode // Restore mode
                
                // Set alignment (keeping the user's suggestion)
                GLES20.glPixelStorei(GLES20.GL_PACK_ALIGNMENT, 1)
                
                // Read Pixels from FBO
                val buffer = ByteBuffer.allocateDirect(width * height * 4)
                buffer.order(ByteOrder.nativeOrder())
                GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buffer)
                
                // Cleanup FBO
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                GLES20.glPixelStorei(GLES20.GL_PACK_ALIGNMENT, 4) // Restore default
                GLES20.glDeleteFramebuffers(1, framebuffers, 0)
                GLES20.glDeleteTextures(1, fboTextures, 0)
                
                // Restore Viewport
                GLES20.glViewport(0, 0, mViewWidth, mViewHeight)
                
                // Save on a separate thread
                Thread {
                    try {
                        val bitmap = android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888)
                        buffer.rewind()
                        bitmap.copyPixelsFromBuffer(buffer)
                        
                        // Flip vertically (OpenGL's origin is at the bottom)
                        val matrix = android.graphics.Matrix()
                        matrix.postScale(1f, -1f)
                        
                        if (format == SAVE_FORMAT_DUAL) {
                            // Split SBS (3840x1080) into L and R (1920x1080)
                            val halfW = width / 2
                            
                            // Left Eye
                            val bmpL = android.graphics.Bitmap.createBitmap(bitmap, 0, 0, halfW, height, matrix, true)
                            // Right Eye
                            val bmpR = android.graphics.Bitmap.createBitmap(bitmap, halfW, 0, halfW, height, matrix, true)
                            
                            // Prepare filenames (e.g., IMG_..._L.jpg)
                            val basePath = file.absolutePath.removeSuffix(".jpg")
                            val fileL = java.io.File("${basePath}_L.jpg")
                            val fileR = java.io.File("${basePath}_R.jpg")
                            
                            java.io.FileOutputStream(fileL).use { out -> bmpL.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, out) }
                            java.io.FileOutputStream(fileR).use { out -> bmpR.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, out) }
                            
                            // Scan both
                            android.media.MediaScannerConnection.scanFile(context, arrayOf(fileL.absolutePath, fileR.absolutePath), arrayOf("image/jpeg", "image/jpeg"), null)
                            Log.d(TAG, "Separate photos saved: ${fileL.name}, ${fileR.name}")
                            
                        } else {
                            // Save normal (SBS or single)
                            val flipped = android.graphics.Bitmap.createBitmap(bitmap, 0, 0, width, height, matrix, true)
                            java.io.FileOutputStream(file).use { out ->
                                flipped.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, out)
                            }
                            android.media.MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf("image/jpeg"), null)
                        }
                        
                        Log.d(TAG, "Photo saved: ${file.absolutePath} (${width}x${height})")
                    } catch (e: Exception) {
                        Log.e(TAG, "Error saving photo", e)
                    }
                }.start()
                
            } catch (e: Exception) {
                Log.e(TAG, "Error capturing pixels", e)
            }
        }
    }
    
    override fun onFrameAvailable(surfaceTexture: SurfaceTexture?) {
        mFrameCount++
        synchronized(mSync) {
            requestRender = true
            mSync.notifyAll()
        }
    }
    
    private fun initGL() {
        mEGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        EGL14.eglInitialize(mEGLDisplay, version, 0, version, 1)
        
        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_NONE
        )
        
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(mEGLDisplay, attribList, 0, configs, 0, 1, numConfigs, 0)
        mEGLConfig = configs[0]
        
        val ctxAttribs = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
            EGL14.EGL_NONE
        )
        mEGLContext = EGL14.eglCreateContext(mEGLDisplay, mEGLConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        
        // Create EGL Surface from Display SurfaceTexture
        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        mEGLSurface = EGL14.eglCreateWindowSurface(mEGLDisplay, mEGLConfig, mDisplaySurfaceTexture, surfaceAttribs, 0)
        
        EGL14.eglMakeCurrent(mEGLDisplay, mEGLSurface, mEGLSurface, mEGLContext)
        
        // Create OES Texture for Camera
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        mCameraTextureId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, mCameraTextureId)
        
        // CRITICAL CHANGE: GL_LINEAR instead of GL_NEAREST to avoid pixelation (aliasing) when zooming
        GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR.toFloat())
        GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR.toFloat())
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        
        mCameraSurfaceTexture = SurfaceTexture(mCameraTextureId)
        mCameraSurfaceTexture?.setOnFrameAvailableListener(this)
        
        initShaders()
    }
    
    // Swap L/R
    private var mSwapLeftRight = false
    private var mDigitalZoom = 1.0f
    private var mSwapHandle = 0

    // ... (rest of class until initShaders)

    private fun initShaders() {
        val vertexShaderCode = """
            attribute vec4 vPosition;
            attribute vec4 vTexCoord;
            uniform mat4 uMVPMatrix;
            uniform mat4 uSTMatrix;
            varying vec2 vTextureCoord;
            void main() {
                gl_Position = uMVPMatrix * vPosition;
                vTextureCoord = (uSTMatrix * vTexCoord).xy;
            }
        """
        
        val fragmentShaderCode = """
            #extension GL_OES_EGL_image_external : require
            // High precision to avoid losses in the color calculation
            precision highp float;
            varying vec2 vTextureCoord;
            uniform samplerExternalOES uTexture;
            uniform int uMode; // 0=2D/Pass, 1=SBS, 2=Anaglyph
            uniform float uParallaxH;
            uniform float uParallaxV;
            uniform int uSwap; // 0=Normal, 1=Swapped
            uniform int uCrop2D; // 0=full frame, 1=left half, 2=right half (2D single-lens mode)
            uniform vec2 uCropOffset; // top-left of the cropped view window inside the eye frame
            uniform vec2 uCropScale;  // size of that window (1,1 = no crop)
            uniform float uVignetteStrength;
            uniform int uRotate180;
            uniform int uInputRotation; // 0..3 quarter-turns clockwise
            uniform int uInputMirror;   // 1 = mirror left/right (front camera)
            uniform int uEisActive;
            uniform vec2 uEisOffset;

            // Color grade (app-side: the camera exposes no UVC processing unit)
            uniform float uExposure;
            uniform float uContrast;
            uniform float uSaturation;
            uniform float uVibrance;
            uniform float uTemperature;
            uniform float uTint;
            uniform float uGamma;
            uniform float uHighlights;
            uniform float uShadows;
            uniform float uGrain;
            uniform float uSeed;
            uniform int uLook;

            vec3 applyLookGrade(int look, vec3 c) {
                float l = dot(c, vec3(0.2126, 0.7152, 0.0722));
                if (look == 1) { // Bleach Bypass
                    c = mix(c, vec3(l), 0.45);
                    c = (c - 0.5) * 1.25 + 0.5;
                } else if (look == 2) { // Teal & Orange
                    float s = 1.0 - smoothstep(0.0, 0.55, l);
                    float h = smoothstep(0.45, 1.0, l);
                    c += vec3(-0.02, 0.05, 0.09) * s;
                    c += vec3(0.11, 0.03, -0.06) * h;
                } else if (look == 3) { // Noir
                    float n = pow(clamp(l, 0.0, 1.0), 1.25);
                    c = vec3(n);
                    c = (c - 0.5) * 1.2 + 0.5;
                } else if (look == 4) { // Sepia
                    c = vec3(
                        dot(c, vec3(0.393, 0.769, 0.189)),
                        dot(c, vec3(0.349, 0.686, 0.168)),
                        dot(c, vec3(0.272, 0.534, 0.131))
                    );
                } else if (look == 5) { // Faded
                    c = mix(vec3(l), c, 0.82);
                    c = c * 0.86 + 0.09;
                } else if (look == 6) { // Cold
                    c *= vec3(0.90, 1.00, 1.14);
                } else if (look == 7) { // Cyanotype
                    float n = clamp(l, 0.0, 1.0);
                    c = vec3(n * 0.55, n * 0.80, n * 1.15) + vec3(0.02, 0.05, 0.12);
                }
                return c;
            }

            vec3 gradeColor(vec3 c) {
                c = max(c, 0.0);

                // Exposure in stops
                c *= exp2(uExposure);

                // White balance: simple channel gains
                c.r *= 1.0 + uTemperature * 0.25;
                c.b *= 1.0 - uTemperature * 0.25;
                c.g *= 1.0 + uTint * 0.18;
                c.r *= 1.0 - uTint * 0.09;
                c.b *= 1.0 - uTint * 0.09;

                // Shadows / highlights
                float l0 = dot(clamp(c, 0.0, 1.0), vec3(0.2126, 0.7152, 0.0722));
                c += uHighlights * smoothstep(0.45, 1.0, l0) * 0.5;
                c += uShadows * (1.0 - smoothstep(0.0, 0.55, l0)) * 0.5;

                // Contrast around mid grey
                c = (c - 0.5) * uContrast + 0.5;

                // Saturation
                float l1 = dot(c, vec3(0.2126, 0.7152, 0.0722));
                c = mix(vec3(l1), c, uSaturation);

                // Vibrance: boost the least saturated pixels more
                float mx = max(c.r, max(c.g, c.b));
                float mn = min(c.r, min(c.g, c.b));
                float sat = clamp(mx - mn, 0.0, 1.0);
                c = mix(vec3(l1), c, 1.0 + uVibrance * (1.0 - sat));

                // Gamma
                c = pow(max(c, 0.0), vec3(1.0 / max(uGamma, 0.01)));

                // Procedural look
                c = applyLookGrade(uLook, c);

                // Film grain (animated per frame via uSeed)
                float n = fract(sin(dot(vTextureCoord + vec2(uSeed * 0.137, uSeed * 0.311), vec2(12.9898, 78.233))) * 43758.5453);
                c += (n - 0.5) * uGrain * 0.20;

                return clamp(c, 0.0, 1.0);
            }

            void main() {
                vec2 uv = vTextureCoord;
                
                if (uInputRotation == 1) {
                    uv = vec2(1.0 - uv.y, uv.x);
                } else if (uInputRotation == 2) {
                    uv = vec2(1.0 - uv.x, 1.0 - uv.y);
                } else if (uInputRotation == 3) {
                    uv = vec2(uv.y, 1.0 - uv.x);
                }
                if (uInputMirror == 1) {
                    uv.x = 1.0 - uv.x;
                }
                
                if (uRotate180 == 1) {
                    uv.x = 1.0 - uv.x;
                    uv.y = 1.0 - uv.y;
                }
                
                if (uEisActive == 1) {
                    uv.x += uEisOffset.x;
                    uv.y += uEisOffset.y;
                }
                
                // Base Gain calculation logic: 
                // gain = 1.0 + (strength * distance_from_center^2 * factor)
                
                // Swap Logic (Horizontal Flip of Texture Source)
                // If Swapped, we want left half of input to go to right eye, and right half to left eye.
                // Or simply swap the UVs before sampling?
                // Better approach: When sampling, we decide which part of the texture to read.
                
                // Auto-crop calculations (same as before)
                float zoomFactor = 1.0;
                if (uEisActive == 1) {
                    zoomFactor *= 1.25; // Extra crop to hide EIS translation black borders
                }

                if (uMode == 1) {
                    float hFactor = clamp(1.0 - 2.0 * abs(uParallaxH), 0.01, 1.0);
                    float vFactor = clamp(1.0 - 2.0 * abs(uParallaxV), 0.01, 1.0);
                    zoomFactor *= max(1.0 / hFactor, 1.0 / vFactor);
                } else if (uMode == 2) {
                    float hFactor = clamp(1.0 - 4.0 * abs(uParallaxH), 0.01, 1.0);
                    float vFactor = clamp(1.0 - 2.0 * abs(uParallaxV), 0.01, 1.0);
                    zoomFactor *= max(1.0 / hFactor, 1.0 / vFactor);
                }
                
                vec2 center = vec2(0.5, 0.5);
                uv = (uv - center) / zoomFactor + center;
                
                if (uMode == 2) {
                    // Anaglyph
                    
                    // Crop window, applied per eye so both eyes stay aligned
                    vec2 cuv = uCropOffset + uv * uCropScale;

                    // Left Eye Source
                    vec2 uvL_Src;
                    if (uSwap == 1) {
                        // Use Right Half of Input
                        uvL_Src = vec2((cuv.x * 0.5) + 0.5, cuv.y);
                    } else {
                        // Use Left Half of Input
                        uvL_Src = vec2(cuv.x * 0.5, cuv.y);
                    }
                    
                    // Right Eye Source
                    vec2 uvR_Src; 
                    // Apply Parallax to the View location, not source? 
                    // Wait, Parallax in Anaglyph shifts the Right Eye Image relative to Left.
                    // So we modify the texture coordinate lookup for the Right Eye channel.
                    
                    // Base UV for Right Eye View is same as Left Eye View (full screen)
                    // But we sample from the other half of texture.
                    
                    float effectiveP_H = (uSwap == 1) ? -uParallaxH : uParallaxH;
                    float effectiveP_V = (uSwap == 1) ? -uParallaxV : uParallaxV;

                    float rX = cuv.x + effectiveP_H; // Shift the look-up
                    float rY = cuv.y + effectiveP_V;
                    
                    if (uSwap == 1) {
                        // Use Left Half of Input
                        uvR_Src = vec2(rX * 0.5, rY);
                    } else {
                        // Use Right Half of Input
                        uvR_Src = vec2((rX * 0.5) + 0.5, rY);
                    }

                    vec4 colL = texture2D(uTexture, uvL_Src);
                    vec4 colR = texture2D(uTexture, uvR_Src);
                    
                    // Dubois Anaglyph Matrix (Optimized)
                    vec3 L_r = vec3(0.437, 0.449, 0.164);
                    vec3 L_g = vec3(-0.062, -0.062, -0.024);
                    vec3 L_b = vec3(-0.048, -0.050, -0.017);
                    
                    vec3 R_r = vec3(-0.011, -0.032, -0.007);
                    vec3 R_g = vec3(0.377, 0.761, 0.009);
                    vec3 R_b = vec3(-0.026, -0.093, 1.234);
                    
                    
                    // Apply Elliptical Vignette per eye source
                    if (uVignetteStrength > 0.0) {
                        // For Anaglyph, uv represents the full-screen coordinate which maps to each eye's frame center
                        float dx = (uv.x - 0.5);
                        float dy = (uv.y - 0.5);
                        float d2 = (dx * dx * 2.0) + (dy * dy * 0.5); // Elliptical focus on sides
                        float d4 = d2 * d2;
                        float gain = 1.0 + (uVignetteStrength * d4 * 140.0);
                        colL.rgb *= gain;
                        colR.rgb *= gain;
                    }

                    float final_r = dot(colL.rgb, L_r) + dot(colR.rgb, R_r);
                    float final_g = dot(colL.rgb, L_g) + dot(colR.rgb, R_g);
                    float final_b = dot(colL.rgb, L_b) + dot(colR.rgb, R_b);
                    
                    gl_FragColor = vec4(clamp(final_r, 0.0, 1.0), clamp(final_g, 0.0, 1.0), clamp(final_b, 0.0, 1.0), 1.0);
                    
                } else if (uMode == 1) {
                    // SBS Output
                    
                    // Determine which eye this pixel belongs to on SCREEN
                    bool isRightScreenSide = (uv.x >= 0.5);

                    // Eye-local coordinate (0..1 across one eye), then the crop window
                    float eyeX = isRightScreenSide ? (uv.x - 0.5) * 2.0 : uv.x * 2.0;
                    vec2 euv = uCropOffset + vec2(eyeX, uv.y) * uCropScale;

                    vec2 sampleUV = vec2(euv.x * 0.5, euv.y);
                    
                    if (!isRightScreenSide) {
                        // Left Screen Side: sample the left half of the stereo pair
                        if (uSwap == 1) {
                            sampleUV.x += 0.5; // Use Right Half of Input
                        }
                    } else {
                        // Right Screen Side: sample the right half of the stereo pair
                        sampleUV.x += 0.5;
                        
                        // Apply parallax shift to lookup
                        float effectiveP_H = (uSwap == 1) ? -uParallaxH : uParallaxH;
                        float effectiveP_V = (uSwap == 1) ? -uParallaxV : uParallaxV;
                         
                        sampleUV.x += effectiveP_H;
                        sampleUV.y += effectiveP_V;
                         
                        if (uSwap == 1) {
                            sampleUV.x -= 0.5; // Use Left Half of Input
                        }
                    }
                    
                    vec4 color = texture2D(uTexture, sampleUV);
                    
                    if (uVignetteStrength > 0.0) {
                        // For SBS output, we calculate vignette based on the viewport of each eye on screen
                        vec2 vpCoord;
                        if (isRightScreenSide) {
                            vpCoord = vec2((uv.x - 0.5) * 2.0, uv.y);
                        } else {
                            vpCoord = vec2(uv.x * 2.0, uv.y);
                        }
                        float dx = (vpCoord.x - 0.5);
                        float dy = (vpCoord.y - 0.5);
                        float d2 = (dx * dx * 2.0) + (dy * dy * 0.5);
                        float d4 = d2 * d2;
                        float gain = 1.0 + (uVignetteStrength * d4 * 140.0);
                        color.rgb *= gain;
                    }
                    
                    gl_FragColor = color;
                    
                } else {
                    // 2D single-lens mode: if the camera delivers a stereo pair (32:9),
                    // show only one eye. A normal single-lens camera passes through whole.
                    vec2 uv2D = uCropOffset + uv * uCropScale;
                    if (uCrop2D == 1) {
                        uv2D.x = uv2D.x * 0.5;
                    } else if (uCrop2D == 2) {
                        uv2D.x = uv2D.x * 0.5 + 0.5;
                    }
                    vec4 color = texture2D(uTexture, uv2D);
                    if (uVignetteStrength > 0.0) {
                        float dx = (uv.x - 0.5);
                        float dy = (uv.y - 0.5);
                        float d2 = (dx * dx * 2.0) + (dy * dy * 0.5);
                        float d4 = d2 * d2;
                        float gain = 1.0 + (uVignetteStrength * d4 * 140.0);
                        color.rgb *= gain;
                    }
                    gl_FragColor = color;
                }

                // Final color grade: applies to preview, photos and video alike
                gl_FragColor.rgb = gradeColor(gl_FragColor.rgb);
            }
        """
        
        val vertexShader = loadShader(GLES20.GL_VERTEX_SHADER, vertexShaderCode)
        val fragmentShader = loadShader(GLES20.GL_FRAGMENT_SHADER, fragmentShaderCode)

        if (vertexShader == 0 || fragmentShader == 0) {
            val msg = mShaderError ?: "Shader compilation failed"
            Diag.log("renderer", "shader compile failed: $msg")
            listener.onRendererError("Graphics shader failed to build on this device:\n\n$msg")
        }

        mProgramId = GLES20.glCreateProgram()
        GLES20.glAttachShader(mProgramId, vertexShader)
        GLES20.glAttachShader(mProgramId, fragmentShader)
        GLES20.glLinkProgram(mProgramId)

        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(mProgramId, GLES20.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] == 0) {
            val linkLog = GLES20.glGetProgramInfoLog(mProgramId)
            Log.e(TAG, "Could not link program: $linkLog")
            Diag.log("renderer", "program link failed: $linkLog")
            listener.onRendererError("Graphics program failed to link:\n\n$linkLog")
        } else {
            Diag.log("renderer", "shaders compiled and linked OK")
        }
        
        mPositionHandle = GLES20.glGetAttribLocation(mProgramId, "vPosition")
        mTextureCoordHandle = GLES20.glGetAttribLocation(mProgramId, "vTexCoord")
        mMVPMatrixHandle = GLES20.glGetUniformLocation(mProgramId, "uMVPMatrix")
        mTextureHandle = GLES20.glGetUniformLocation(mProgramId, "uTexture")
        mModeHandle = GLES20.glGetUniformLocation(mProgramId, "uMode")
        mParallaxHHandle = GLES20.glGetUniformLocation(mProgramId, "uParallaxH")
        mParallaxVHandle = GLES20.glGetUniformLocation(mProgramId, "uParallaxV")
        mSTMatrixHandle = GLES20.glGetUniformLocation(mProgramId, "uSTMatrix")
        mSwapHandle = GLES20.glGetUniformLocation(mProgramId, "uSwap")
        mCrop2DHandle = GLES20.glGetUniformLocation(mProgramId, "uCrop2D")
        mCropOffsetHandle = GLES20.glGetUniformLocation(mProgramId, "uCropOffset")
        mCropScaleHandle = GLES20.glGetUniformLocation(mProgramId, "uCropScale")
        mVignetteStrengthHandle = GLES20.glGetUniformLocation(mProgramId, "uVignetteStrength")
        mRotate180Handle = GLES20.glGetUniformLocation(mProgramId, "uRotate180")
        mInputRotationHandle = GLES20.glGetUniformLocation(mProgramId, "uInputRotation")
        mInputMirrorHandle = GLES20.glGetUniformLocation(mProgramId, "uInputMirror")
        mEisActiveHandle = GLES20.glGetUniformLocation(mProgramId, "uEisActive")
        mEisOffsetHandle = GLES20.glGetUniformLocation(mProgramId, "uEisOffset")
        mExposureHandle = GLES20.glGetUniformLocation(mProgramId, "uExposure")
        mContrastHandle = GLES20.glGetUniformLocation(mProgramId, "uContrast")
        mSaturationHandle = GLES20.glGetUniformLocation(mProgramId, "uSaturation")
        mVibranceHandle = GLES20.glGetUniformLocation(mProgramId, "uVibrance")
        mTemperatureHandle = GLES20.glGetUniformLocation(mProgramId, "uTemperature")
        mTintHandle = GLES20.glGetUniformLocation(mProgramId, "uTint")
        mGammaHandle = GLES20.glGetUniformLocation(mProgramId, "uGamma")
        mHighlightsHandle = GLES20.glGetUniformLocation(mProgramId, "uHighlights")
        mShadowsHandle = GLES20.glGetUniformLocation(mProgramId, "uShadows")
        mGrainHandle = GLES20.glGetUniformLocation(mProgramId, "uGrain")
        mSeedHandle = GLES20.glGetUniformLocation(mProgramId, "uSeed")
        mLookHandle = GLES20.glGetUniformLocation(mProgramId, "uLook")
    }
    
    // ...

    fun setSwapLeftRight(swap: Boolean) {
        synchronized(mSync) {
            mSwapLeftRight = swap
            requestRender = true
            mSync.notifyAll()
        }
    }
    
    
    private fun loadShader(type: Int, shaderCode: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, shaderCode)
        GLES20.glCompileShader(shader)
        
        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            val typeStr = if (type == GLES20.GL_VERTEX_SHADER) "VERTEX" else "FRAGMENT"
            val infoLog = GLES20.glGetShaderInfoLog(shader)
            mShaderError = "Could not compile $typeStr shader: $infoLog"
            Log.e("CameraRenderer", "Could not compile $typeStr shader: $infoLog")
            Diag.log("renderer", "compile failed ($typeStr): $infoLog")
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }
    
    private fun drawFrame(viewportW: Int, viewportH: Int) {
        mDrawCount++
        GLES20.glClearColor(0.0f, 0.0f, 0.0f, 1.0f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        
        GLES20.glUseProgram(mProgramId)
        
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, mCameraTextureId)
        GLES20.glUniform1i(mTextureHandle, 0)
        
        GLES20.glEnableVertexAttribArray(mPositionHandle)
        GLES20.glVertexAttribPointer(mPositionHandle, 3, GLES20.GL_FLOAT, false, 12, vertexBuffer)
        
        GLES20.glEnableVertexAttribArray(mTextureCoordHandle)
        GLES20.glVertexAttribPointer(mTextureCoordHandle, 2, GLES20.GL_FLOAT, false, 8, textureBuffer)
        
        // Apply aspect ratio to MVP matrix
        val mvpWithAspect = FloatArray(16)
        
        // Does the incoming stream carry two eyes side by side (32:9-ish), or is it a normal single-lens camera?
        val nativeRatio = if (mCameraHeight > 0) mCameraWidth.toFloat() / mCameraHeight else 1.777f
        val dualInput = nativeRatio > 1.8f
        // 2D mode crops to one eye only when the camera actually delivers a stereo pair
        val crop2D = if (mMode == 0 && dualInput) m2DEye else 0

        // Calculate the effective aspect ratio we want to display
        val targetRatio = if (mAspectRatio > 0f) {
            mAspectRatio
        } else {
            // AUTO mode: Use native camera aspect ratio
            if ((mMode == 2 || (mMode == 0 && crop2D != 0)) && nativeRatio > 2.0f) {
                // Anaglyph / single-eye 2D: the output is one eye, so 32:9 becomes 16:9.
                nativeRatio / 2.0f
            } else {
                nativeRatio
            }
        }
        
        // Safety guard: If manually set to Ultra-Wide but in Anaglyph, force 16:9 equivalent behavior
        // because Anaglyph output is always single-frame aspect (16:9).
        val effectiveTargetRatio = if (mMode == 2 && targetRatio > 2.0f) {
             targetRatio / 2.0f
        } else {
             targetRatio
        }
        // SBS on screen holds two eyes side by side: a manually chosen aspect is per-eye,
        // so the displayed quad is twice as wide. AUTO already carries the pair ratio.
        val displayRatio = if (mMode == 1 && mAspectRatio > 0f) effectiveTargetRatio * 2f else effectiveTargetRatio
        
        // --- Aspect crop -----------------------------------------------------
        // A real crop samples a central window of the eye frame that already has the
        // requested aspect, so nothing is distorted. With "stretch" on (the old behaviour)
        // the whole frame is squeezed into the aspect box instead.
        val naturalPerEye = if (dualInput) nativeRatio / 2f else nativeRatio
        var cropScaleX = 1f
        var cropScaleY = 1f
        if (mAspectRatio > 0f && !mStretchToRatio && naturalPerEye > 0f) {
            val r = effectiveTargetRatio / naturalPerEye
            if (r < 1f) {
                cropScaleX = r
            } else {
                cropScaleY = 1f / r
            }
            cropScaleX = cropScaleX.coerceIn(0.05f, 1f)
            cropScaleY = cropScaleY.coerceIn(0.05f, 1f)
        }
        val cropOffsetX = (1f - cropScaleX) / 2f
        val cropOffsetY = (1f - cropScaleY) / 2f

        // Calculate view aspect ratio
        val viewRatio = if (viewportH > 0) viewportW.toFloat() / viewportH else 1.0f
        
        // To avoid stretching, we need to compare ratios and scale accordingly
        // We want 'fit center' behavior
        var scaleX: Float
        var scaleY: Float
        
        if (mIsCaptureMode) {
            // When capturing to FBO, we request the exact mathematical resolution to fit 
            // the full source. Setting scale < 1.0 would add black bars inside the image file,
            // corrupting the L/R split.
            scaleX = 1.0f
            scaleY = 1.0f
        } else {
            if (displayRatio > viewRatio) {
                // Target is wider than view -> scale Y down (bars on top/bottom)
                scaleX = 1.0f
                scaleY = viewRatio / displayRatio
            } else {
                // Target is taller than view -> scale X down (bars on sides)
                scaleX = displayRatio / viewRatio
                scaleY = 1.0f
            }
        }
        
        // Apply Digital Zoom
        scaleX *= mDigitalZoom
        scaleY *= mDigitalZoom

        if (!mIsCaptureMode && !mDrawingOffscreen && viewportW == mViewWidth && viewportH == mViewHeight) {
            emitPreviewGeometry(scaleX, scaleY)
        }
        
        val scaleMatrix = FloatArray(16)
        Matrix.setIdentityM(scaleMatrix, 0)
        Matrix.scaleM(scaleMatrix, 0, scaleX, scaleY, 1.0f)
        Matrix.multiplyMM(mvpWithAspect, 0, mMVPMatrix, 0, scaleMatrix, 0)
        
        GLES20.glUniformMatrix4fv(mMVPMatrixHandle, 1, false, mvpWithAspect, 0)
        GLES20.glUniformMatrix4fv(mSTMatrixHandle, 1, false, mSTMatrix, 0)

        
        // Updates
        GLES20.glUniform1i(mModeHandle, mMode)
        GLES20.glUniform1f(mParallaxHHandle, mParallaxH)
        GLES20.glUniform1f(mParallaxVHandle, mParallaxV)
        GLES20.glUniform1i(mSwapHandle, if (mSwapLeftRight) 1 else 0)
        GLES20.glUniform1i(mCrop2DHandle, crop2D)
        GLES20.glUniform2f(mCropOffsetHandle, cropOffsetX, cropOffsetY)
        GLES20.glUniform2f(mCropScaleHandle, cropScaleX, cropScaleY)
        GLES20.glUniform1f(mVignetteStrengthHandle, mVignetteStrength)
        GLES20.glUniform1i(mRotate180Handle, if (mRotate180) 1 else 0)
        GLES20.glUniform1i(mInputRotationHandle, mInputRotation)
        GLES20.glUniform1i(mInputMirrorHandle, if (mInputMirror) 1 else 0)
        GLES20.glUniform1i(mEisActiveHandle, if (mEisActive) 1 else 0)
        GLES20.glUniform2f(mEisOffsetHandle, mEisOffsetX, mEisOffsetY)

        GLES20.glUniform1f(mExposureHandle, mGrade.exposure)
        GLES20.glUniform1f(mContrastHandle, mGrade.contrast)
        GLES20.glUniform1f(mSaturationHandle, mGrade.saturation)
        GLES20.glUniform1f(mVibranceHandle, mGrade.vibrance)
        GLES20.glUniform1f(mTemperatureHandle, mGrade.temperature)
        GLES20.glUniform1f(mTintHandle, mGrade.tint)
        GLES20.glUniform1f(mGammaHandle, mGrade.gamma)
        GLES20.glUniform1f(mHighlightsHandle, mGrade.highlights)
        GLES20.glUniform1f(mShadowsHandle, mGrade.shadows)
        GLES20.glUniform1f(mGrainHandle, mGrade.grain)
        GLES20.glUniform1f(mSeedHandle, (mDrawCount % 1024).toFloat())
        GLES20.glUniform1i(mLookHandle, mGrade.look)
        
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        
        GLES20.glDisableVertexAttribArray(mPositionHandle)
        GLES20.glDisableVertexAttribArray(mTextureCoordHandle)
    }
    
    private var mDrawCount = 0L

    /**
     * The quad scaled by [scaleX]/[scaleY] covers that fraction of the viewport, centred.
     * Scale above 1.0 (digital zoom) runs past the view edges, so clamp to what is visible.
     */
    private fun emitPreviewGeometry(scaleX: Float, scaleY: Float) {
        val w = scaleX.coerceAtMost(1f)
        val h = scaleY.coerceAtMost(1f)
        val left = (1f - w) / 2f
        val top = (1f - h) / 2f
        val rect = android.graphics.RectF(left, top, left + w, top + h)
        val split = mMode == 1
        val last = mLastGeom
        if (last != null && split == mLastGeomSplit &&
            kotlin.math.abs(last.left - rect.left) < 1e-4f &&
            kotlin.math.abs(last.top - rect.top) < 1e-4f &&
            kotlin.math.abs(last.right - rect.right) < 1e-4f &&
            kotlin.math.abs(last.bottom - rect.bottom) < 1e-4f) {
            return
        }
        mLastGeom = rect
        mLastGeomSplit = split
        try {
            listener.onPreviewGeometry(rect, split)
        } catch (t: Throwable) {
            Diag.log("renderer", "onPreviewGeometry failed: ${t.message}")
        }
    }

    /** Applies the app-side color grade (shader stage). */
    fun setColorGrade(grade: ColorGrade) {
        synchronized(mSync) {
            mGrade = grade.copy()
            requestRender = true
            mSync.notifyAll()
        }
    }

    fun getColorGrade(): ColorGrade = synchronized(mSync) { mGrade.copy() }

    fun setAspectRatio(ratio: Float) {
        synchronized(mSync) {
            mAspectRatio = ratio
            requestRender = true
            mSync.notifyAll()
        }
    }

    fun setStretchToRatio(stretch: Boolean) {
        synchronized(mSync) {
            mStretchToRatio = stretch
            requestRender = true
            mSync.notifyAll()
        }
    }

    fun isStretchToRatio(): Boolean = synchronized(mSync) { mStretchToRatio }
    
    fun setDigitalZoom(zoom: Float) {
        synchronized(mSync) {
            mDigitalZoom = zoom
            requestRender = true
            mSync.notifyAll()
        }
    }
    
    fun setRotate180(rotate: Boolean) {
        synchronized(mSync) {
            mRotate180 = rotate
            requestRender = true
            mSync.notifyAll()
        }
    }
    
    fun isRotate180(): Boolean = mRotate180
    
    // Buffer size of the input SurfaceTexture (set before the phone camera session
    // starts; the USB path sets its own size on the surface it is given).
    fun setInputBufferSize(width: Int, height: Int) {
        val st = mCameraSurfaceTexture ?: return
        try {
            st.setDefaultBufferSize(width, height)
        } catch (e: Exception) {
            Diag.log("renderer", "setDefaultBufferSize failed: ${e.message}")
        }
    }

    // Sensor orientation compensation for the phone camera (0, 90, 180, 270).
    // Positive degrees rotate the picture clockwise, matching SENSOR_ORIENTATION.
    fun setInputRotation(degrees: Int) {
        synchronized(mSync) {
            mInputRotation = ((degrees / 90) % 4 + 4) % 4
            requestRender = true
            mSync.notifyAll()
        }
    }

    fun setInputMirror(mirror: Boolean) {
        synchronized(mSync) {
            if (mInputMirror == mirror) return
            mInputMirror = mirror
            requestRender = true
            mSync.notifyAll()
        }
    }
    
    fun setVignetteStrength(strength: Float) {
        synchronized(mSync) {
            mVignetteStrength = strength
            requestRender = true
            mSync.notifyAll()
        }
    }

    fun setCameraSize(width: Int, height: Int) {
        synchronized(mSync) {
            mCameraWidth = width
            mCameraHeight = height
            requestRender = true
            mSync.notifyAll()
        }
    }
    
    private fun releaseGL() {
        if (mEGLDisplay !== EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(mEGLDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(mEGLDisplay, mEGLSurface)
            EGL14.eglDestroyContext(mEGLDisplay, mEGLContext)
            EGL14.eglTerminate(mEGLDisplay)
        }
        mEGLDisplay = EGL14.EGL_NO_DISPLAY
        mEGLContext = EGL14.EGL_NO_CONTEXT
        mEGLSurface = EGL14.EGL_NO_SURFACE
        
        mCameraSurface?.release()
        mCameraSurface = null
        mCameraSurfaceTexture?.release()
        mCameraSurfaceTexture = null
    }
}
