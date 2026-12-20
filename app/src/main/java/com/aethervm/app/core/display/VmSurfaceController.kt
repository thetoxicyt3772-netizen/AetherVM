package com.aethervm.app.core.display

import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.Choreographer
import android.view.Surface
import com.aethervm.app.core.engine.NativeBridge
import com.aethervm.app.core.model.AspectRatioPreset
import com.aethervm.app.core.model.FpsCap

/**
 * Dedicated vsync-aligned Choreographer render loop driving the native GLES3 / fallback
 * ANativeWindow compositor with Surface.setFrameRate() pacing (Auto / 30 / 60 / 120 FPS).
 */
class VmSurfaceController {

    private var renderThread: HandlerThread? = null
    private var renderHandler: Handler? = null
    private var choreographer: Choreographer? = null

    @Volatile
    private var activeSurface: Surface? = null

    @Volatile
    private var fpsCap: FpsCap = FpsCap.AUTO

    @Volatile
    private var minFrameIntervalNs: Long = 0L

    private var lastRenderNs: Long = 0L
    private var running: Boolean = false

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            val interval = minFrameIntervalNs
            if (interval <= 0L || frameTimeNanos - lastRenderNs >= interval - 1_500_000L) {
                lastRenderNs = frameTimeNanos
                NativeBridge.safeDisplayRenderFrame()
            }
            choreographer?.postFrameCallback(this)
        }
    }

    fun attachSurface(surface: Surface?, width: Int, height: Int, maxRefreshHz: Float) {
        activeSurface = surface
        if (surface != null && surface.isValid) {
            ensureThread()
            applyFrameRateHint(surface, maxRefreshHz)
            renderHandler?.post {
                NativeBridge.safeDisplayAttachSurface(surface, width, height)
                if (!running) {
                    running = true
                    lastRenderNs = 0L
                    choreographer?.postFrameCallback(frameCallback)
                }
            }
        } else {
            detach()
        }
    }

    fun setFpsCap(cap: FpsCap, maxRefreshHz: Float) {
        fpsCap = cap
        minFrameIntervalNs = if (cap.value > 0f) {
            (1_000_000_000f / cap.value).toLong()
        } else {
            0L
        }
        activeSurface?.let { surf ->
            if (surf.isValid) applyFrameRateHint(surf, maxRefreshHz)
        }
    }

    fun setViewportTransform(
        zoom: Float,
        panX: Float,
        panY: Float,
        aspectRatio: AspectRatioPreset
    ) {
        NativeBridge.safeDisplaySetTransform(
            zoom = zoom,
            panX = panX,
            panY = panY,
            aspectW = aspectRatio.ratioWidth,
            aspectH = aspectRatio.ratioHeight
        )
    }

    fun detach() {
        val handler = renderHandler
        if (handler != null) {
            handler.post {
                running = false
                choreographer?.removeFrameCallback(frameCallback)
                NativeBridge.safeDisplayAttachSurface(null, 0, 0)
            }
        } else {
            running = false
            NativeBridge.safeDisplayAttachSurface(null, 0, 0)
        }
        activeSurface = null
    }

    fun release() {
        detach()
        renderThread?.quitSafely()
        renderThread = null
        renderHandler = null
        choreographer = null
    }

    private fun ensureThread() {
        if (renderThread != null) return
        val thread = HandlerThread("AetherVM-VsyncRender", android.os.Process.THREAD_PRIORITY_DISPLAY)
        thread.start()
        val handler = Handler(thread.looper)
        renderThread = thread
        renderHandler = handler
        handler.post {
            choreographer = Choreographer.getInstance()
            if (running) {
                choreographer?.postFrameCallback(frameCallback)
            }
        }
    }

    private fun applyFrameRateHint(surface: Surface, maxRefreshHz: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val targetHz = if (fpsCap.value > 0f) {
            fpsCap.value.coerceAtMost(maxRefreshHz.coerceAtLeast(60f))
        } else {
            maxRefreshHz.coerceAtLeast(60f)
        }
        runCatching {
            val compatibility = if (fpsCap == FpsCap.AUTO) {
                Surface.FRAME_RATE_COMPATIBILITY_DEFAULT
            } else {
                Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE
            }
            surface.setFrameRate(targetHz, compatibility)
        }
    }
}
