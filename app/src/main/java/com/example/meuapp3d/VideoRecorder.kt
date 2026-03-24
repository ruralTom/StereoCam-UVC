package com.example.meuapp3d

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.util.Log
import android.view.Surface
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Helper class to record video from an EGL Surface.
 */
class VideoRecorder(
    private val width: Int,
    private val height: Int,
    private val outputFile: File,
    private val sharedContext: EGLContext
) {

    private val TAG = "VideoRecorder"
    
    // Video
    private var mVideoEncoder: MediaCodec? = null
    private var mInputSurface: Surface? = null
    private var mVideoTrackIndex = -1
    private var mVideoConfigured = false
    
    // Audio
    private var mAudioEncoder: MediaCodec? = null
    private var mAudioRecorder: android.media.AudioRecord? = null
    private var mAudioTrackIndex = -1
    private var mAudioConfigured = false
    private var mAudioThread: Thread? = null
    
    // Muxer
    private var mMuxer: MediaMuxer? = null
    private var mMuxerStarted = false
    private val mMuxerLock = Object()
    
    private var mIsRecording = false
    private val mBufferInfo = MediaCodec.BufferInfo() // For Video thread
    
    // EGL
    private var mEGLDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var mEGLContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var mEGLSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    fun start() {
        mIsRecording = true
        try {
            mMuxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            mMuxerStarted = false
            mVideoTrackIndex = -1
            mAudioTrackIndex = -1
            mVideoConfigured = false
            mAudioConfigured = false

            prepareVideoEncoder()
            prepareAudioEncoder()
            prepareEGL()
            
            // Start Audio Loop
            mAudioThread = Thread { audioLoop() }
            mAudioThread?.start()
            
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start recorder", e)
            release()
            throw e
        }
    }

    private fun prepareVideoEncoder() {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        format.setInteger(MediaFormat.KEY_BIT_RATE, calculateBitRate(width, height))
        format.setInteger(MediaFormat.KEY_FRAME_RATE, 30)
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        
        // Tentar usar High Profile para melhor qualidade
        try {
            format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
            format.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel4)
        } catch (e: Exception) {
            Log.w(TAG, "Codec Profile High/Level 4 not supported, using default", e)
        }

        mVideoEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        mVideoEncoder?.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        mInputSurface = mVideoEncoder?.createInputSurface()
        mVideoEncoder?.start()
    }
    
    private fun prepareAudioEncoder() {
        val sampleRate = 44100
        val channelConfig = android.media.AudioFormat.CHANNEL_IN_MONO
        val audioFormat = android.media.AudioFormat.ENCODING_PCM_16BIT
        val minBufferSize = android.media.AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
        val bufferSize = minBufferSize * 2

        // Create AudioRecord
         try {
            mAudioRecorder = android.media.AudioRecord(
                android.media.MediaRecorder.AudioSource.CAMCORDER,
                sampleRate,
                channelConfig,
                audioFormat,
                bufferSize
            )
        } catch (e: Exception) {
            Log.e(TAG, "AudioRecord init failed", e)
            return
        }

        if (mAudioRecorder?.state != android.media.AudioRecord.STATE_INITIALIZED) {
             Log.e(TAG, "AudioRecord not initialized")
             mAudioRecorder = null
             return
        }

        // Create Audio Encoder
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1)
        format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        format.setInteger(MediaFormat.KEY_BIT_RATE, 128000)
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        
        mAudioEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        mAudioEncoder?.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        mAudioEncoder?.start()
        
        mAudioRecorder?.startRecording()
    }

    private fun audioLoop() {
        val recorder = mAudioRecorder ?: return
        val encoder = mAudioEncoder ?: return
        val bufferInfo = MediaCodec.BufferInfo()
        val buffer = ByteBuffer.allocateDirect(4096)
        
        try {
            while (mIsRecording) {
                // Read Audio
                buffer.clear()
                val readBytes = recorder.read(buffer, 4096)
                if (readBytes > 0) {
                    // Feed Encoder
                    try {
                        val inputIndex = encoder.dequeueInputBuffer(10000)
                        if (inputIndex >= 0) {
                            val inputBuffer = encoder.getInputBuffer(inputIndex)
                            inputBuffer?.clear()
                            inputBuffer?.put(buffer)
                            val pts = System.nanoTime() / 1000 // us
                            encoder.queueInputBuffer(inputIndex, 0, readBytes, pts, 0)
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Audio feed failed", e)
                        break
                    }
                } else if (readBytes < 0) {
                    Log.w(TAG, "Audio read error: $readBytes")
                    break 
                }
                
                // Drain Encoder
                drainAudioEncoder(encoder, bufferInfo)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Audio loop failed", e)
        }
    }
    
    private fun drainAudioEncoder(encoder: MediaCodec, bufferInfo: MediaCodec.BufferInfo) {
         while (true) {
            val status = encoder.dequeueOutputBuffer(bufferInfo, 0)
            if (status == MediaCodec.INFO_TRY_AGAIN_LATER) {
                break
            } else if (status == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(mMuxerLock) {
                    if (mMuxerStarted) throw RuntimeException("Audio format changed twice")
                    mAudioTrackIndex = mMuxer?.addTrack(encoder.outputFormat) ?: -1
                    mAudioConfigured = true
                    checkMuxerStart()
                }
            } else if (status >= 0) {
                val encodedData = encoder.getOutputBuffer(status) ?: continue
                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    bufferInfo.size = 0
                }
                
                if (bufferInfo.size != 0) {
                    // Wait for muxer
                    if (!mMuxerStarted) {
                        // Spin wait briefly? 
                        // Or just drop if video isn't ready. 
                        // But Muxer needs both to be added before start.
                        // If we are here, Audio is ready. We verified mAudioConfigured.
                        // We must wait for Video to also be configured.
                        // Ideally we check muxerStarted.
                    }
                    if (mMuxerStarted && mAudioTrackIndex >= 0) {
                        encodedData.position(bufferInfo.offset)
                        encodedData.limit(bufferInfo.offset + bufferInfo.size)
                        synchronized(mMuxerLock) {
                            mMuxer?.writeSampleData(mAudioTrackIndex, encodedData, bufferInfo)
                        }
                    }
                }
                encoder.releaseOutputBuffer(status, false)
            }
         }
    }
    
    private fun checkMuxerStart() {
        if (mVideoConfigured && mAudioConfigured && !mMuxerStarted) {
            mMuxer?.start()
            mMuxerStarted = true
            Log.d(TAG, "Muxer started with Audio and Video")
        } else if (mVideoConfigured && mAudioRecorder == null && !mMuxerStarted) {
            // Fallback: No Audio available, start just video
             mMuxer?.start()
             mMuxerStarted = true
             Log.d(TAG, "Muxer started with Video ONLY")
        }
    }

    private fun calculateBitRate(w: Int, h: Int): Int {
        // Para 1920x1080 -> ~25 Mbps
        // Para ~3840x1080 -> ~50 Mbps
        return (w * h * 30 * 0.40).toInt() // Fator aumentado de 0.15 para 0.40
    }

    private fun prepareEGL() {
        mEGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        EGL14.eglInitialize(mEGLDisplay, version, 0, version, 1)

        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(mEGLDisplay, attribList, 0, configs, 0, 1, numConfigs, 0)
        val config = configs[0]
        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        mEGLContext = EGL14.eglCreateContext(mEGLDisplay, config, sharedContext, ctxAttribs, 0)
        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        mEGLSurface = EGL14.eglCreateWindowSurface(mEGLDisplay, config, mInputSurface, surfaceAttribs, 0)
    }

    fun makeCurrent() {
        EGL14.eglMakeCurrent(mEGLDisplay, mEGLSurface, mEGLSurface, mEGLContext)
    }

    fun swapBuffers() {
        EGL14.eglSwapBuffers(mEGLDisplay, mEGLSurface)
    }
    
    fun setPresentationTime(nsecs: Long) {
        EGLExt.eglPresentationTimeANDROID(mEGLDisplay, mEGLSurface, nsecs)
    }

    // Called from Render Thread (Video)
    fun drainEncoder(endOfStream: Boolean) {
        val encoder = mVideoEncoder ?: return
        if (endOfStream) {
            try {
                encoder.signalEndOfInputStream()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to signal EOS", e)
            }
        }

        while (true) {
            val status = try {
                encoder.dequeueOutputBuffer(mBufferInfo, 0)
            } catch (e: Exception) {
                Log.e(TAG, "dequeueOutputBuffer failed", e)
                break
            }

            if (status == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream) break
                // If endOfStream, we might want to loop a few times, but not infinitely
                // to avoid blocking the GL thread forever if codec is stuck.
                break 
            } else if (status == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(mMuxerLock) {
                    if (mMuxerStarted) {
                        Log.e(TAG, "Video format changed twice")
                    } else {
                        mVideoTrackIndex = mMuxer?.addTrack(encoder.outputFormat) ?: -1
                        mVideoConfigured = true
                        checkMuxerStart()
                    }
                }
            } else if (status >= 0) {
                val encodedData = encoder.getOutputBuffer(status) ?: continue
                if ((mBufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    mBufferInfo.size = 0
                }

                if (mBufferInfo.size != 0) {
                    // Wait for muxer briefly if needed
                    var loops = 0
                    while (!mMuxerStarted && loops < 50) {
                        try { Thread.sleep(5) } catch(e:Exception){}
                        loops++
                    }
                   
                    if (mMuxerStarted && mVideoTrackIndex >= 0) {
                        encodedData.position(mBufferInfo.offset)
                        encodedData.limit(mBufferInfo.offset + mBufferInfo.size)
                        synchronized(mMuxerLock) {
                            try {
                                mMuxer?.writeSampleData(mVideoTrackIndex, encodedData, mBufferInfo)
                            } catch (e: Exception) {
                                Log.e(TAG, "writeSampleData failed", e)
                            }
                        }
                    }
                }

                encoder.releaseOutputBuffer(status, false)
                if ((mBufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    break
                }
            }
        }
    }

    fun release() {
        mIsRecording = false
        // Join audio thread first to avoid muxer being closed while audio thread is writing
        try { mAudioThread?.join(500) } catch(e:Exception){}
        
        try { 
            mVideoEncoder?.stop() 
        } catch(e:Exception) { Log.e(TAG, "VideoEncoder stop failed", e) }
        try { mVideoEncoder?.release() } catch(e:Exception){}
        mVideoEncoder = null
        
        try { 
            mAudioEncoder?.stop() 
        } catch(e:Exception) { Log.e(TAG, "AudioEncoder stop failed", e) }
        try { mAudioEncoder?.release() } catch(e:Exception){}
        mAudioEncoder = null
        
        try { mAudioRecorder?.stop() } catch(e:Exception){}
        try { mAudioRecorder?.release() } catch(e:Exception){}
        mAudioRecorder = null
        
        synchronized(mMuxerLock) {
            if (mMuxer != null) {
                try { 
                    if (mMuxerStarted) {
                        mMuxer?.stop() 
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Muxer stop failed", e)
                }
                try { mMuxer?.release() } catch (e: Exception) {}
                mMuxer = null
                mMuxerStarted = false
            }
        }
        
        if (mEGLDisplay !== EGL14.EGL_NO_DISPLAY) {
             EGL14.eglDestroySurface(mEGLDisplay, mEGLSurface)
             EGL14.eglDestroyContext(mEGLDisplay, mEGLContext)
        }
        mEGLSurface = EGL14.EGL_NO_SURFACE
        mEGLContext = EGL14.EGL_NO_CONTEXT
        mEGLDisplay = EGL14.EGL_NO_DISPLAY
    }
}
