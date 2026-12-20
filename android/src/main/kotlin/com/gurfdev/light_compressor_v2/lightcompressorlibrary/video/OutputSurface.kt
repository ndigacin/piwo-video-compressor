package com.gurfdev.light_compressor_v2.lightcompressorlibrary.video

import android.graphics.SurfaceTexture
import android.graphics.SurfaceTexture.OnFrameAvailableListener
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface

class OutputSurface(
    private val brightness: Float = 0f,
    private val contrast: Float = 1f,
    private val saturation: Float = 1f,
) : OnFrameAvailableListener {

    private var mSurfaceTexture: SurfaceTexture? = null
    private var mSurface: Surface? = null
    private val mFrameSyncObject = Object()
    private var mFrameAvailable = false
    private var mTextureRender: TextureRenderer? = null
    // PV2 PATCH (Piwo 2026-12-20): the "frame ready" signal on its own thread. Without a handler, SurfaceTexture delivers
    // it on the APP'S MAIN THREAD (the conversion thread has no Looper), so every frame of a conversion waited behind
    // the app's own work. See PV2_PATCH.md.
    private var mFrameThread: HandlerThread? = null

    /**
     * Creates an OutputSurface using the current EGL context. This Surface will be
     * passed to MediaCodec.configure().
     */
    init {
        setup()
    }

    /**
     * Creates instances of TextureRender and SurfaceTexture, and a Surface associated
     * with the SurfaceTexture.
     */
    private fun setup() {
        mTextureRender = TextureRenderer(brightness, contrast, saturation)
        mTextureRender?.let {
            it.surfaceCreated()

            // Even if we don't access the SurfaceTexture after the constructor returns, we
            // still need to keep a reference to it. The Surface doesn't retain a reference
            // at the Java level, so if we don't either then the object can get GCed, which
            // causes the native finalizer to run.
            mSurfaceTexture = SurfaceTexture(it.getTextureId())
            mSurfaceTexture?.let { surfaceTexture ->
                val thread = try {
                    HandlerThread("pv2-frames").also { it.start() }
                } catch (e: Exception) {
                    null
                }
                mFrameThread = thread
                if (thread != null) {
                    surfaceTexture.setOnFrameAvailableListener(this, Handler(thread.looper))
                } else {
                    surfaceTexture.setOnFrameAvailableListener(this) // the library's own way (main thread)
                }
                mSurface = Surface(mSurfaceTexture)
            }
        }
    }

    /**
     * Discards all resources held by this class, notably the EGL context.
     */
    fun release() {
        mSurface?.release()
        try { mSurfaceTexture?.setOnFrameAvailableListener(null) } catch (ignored: Exception) {}
        try { mFrameThread?.quitSafely() } catch (ignored: Exception) {}
        mFrameThread = null

        mTextureRender = null
        mSurface = null
        mSurfaceTexture = null
    }

    /**
     * Returns the Surface that we draw onto.
     */
    fun getSurface(): Surface? = mSurface

    /**
     * Latches the next buffer into the texture.  Must be called from the thread that created
     * the OutputSurface object, after the onFrameAvailable callback has signaled that new
     * data is available.
     */
    fun awaitNewImage() {
        // Matches the upstream MediaCodec sample (bigflake). The previous 100ms was
        // too aggressive: under a saturated GPU — e.g. several parallel 4K / HEVC
        // sessions in a batch — the decoder can take longer than that to render a
        // frame, and timing out drops it and corrupts the output. 2.5s tolerates
        // heavy contention while still bailing out on a genuine stall.
        val timeOutMS = 2500
        synchronized(mFrameSyncObject) {
            while (!mFrameAvailable) {
                try {
                    // Wait for onFrameAvailable() to signal us.
                    mFrameSyncObject.wait(timeOutMS.toLong())
                    if (!mFrameAvailable) {
                        throw RuntimeException("Surface frame wait timed out")
                    }
                } catch (ie: InterruptedException) {
                    throw RuntimeException(ie)
                }
            }
            mFrameAvailable = false
        }
        mTextureRender?.checkGlError("before updateTexImage")
        mSurfaceTexture?.updateTexImage()
    }

    /**
     * Draws the data from SurfaceTexture onto the current EGL surface.
     */
    fun drawImage() {
        mTextureRender?.drawFrame(mSurfaceTexture!!)
    }

    override fun onFrameAvailable(p0: SurfaceTexture?) {
        synchronized(mFrameSyncObject) {
            // PV2 PATCH (2026-12-20): never throw here — on the frame thread an exception would end the app; a frame
            // signalled twice is simply latched once (the render loop releases one frame at a time).
            mFrameAvailable = true
            mFrameSyncObject.notifyAll()
        }
    }
}
