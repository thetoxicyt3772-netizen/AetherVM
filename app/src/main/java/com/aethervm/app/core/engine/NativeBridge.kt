package com.aethervm.app.core.engine

import android.view.Surface

/**
 * Low-overhead JNI bridge for hardware capability probing, POSIX child launching,
 * live RFB/GLES3 ANativeWindow display compositing, input events, and AAudio PCM playback.
 */
object NativeBridge {

    val isLoaded: Boolean = try {
        System.loadLibrary("aethervm_native")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    }

    @JvmStatic
    external fun nativeProbeKvm(): Int

    @JvmStatic
    external fun nativeGetCpuTopology(): IntArray

    @JvmStatic
    external fun nativeGetArmFeatures(): String

    @JvmStatic
    external fun nativeGetPageSize(): Int

    @JvmStatic
    external fun nativeLaunchWithFds(
        argv: Array<String>,
        envp: Array<String>,
        workDir: String?,
        sourceFds: IntArray,
        targetFds: IntArray
    ): IntArray

    @JvmStatic
    external fun nativeWaitPid(pid: Int, noHang: Boolean): Int

    @JvmStatic
    external fun nativeSendSignal(pid: Int, sig: Int): Int

    @JvmStatic
    external fun nativeDisplayStart(socketPath: String)

    @JvmStatic
    external fun nativeDisplayStop()

    @JvmStatic
    external fun nativeDisplayAttachSurface(surface: Surface?, width: Int, height: Int)

    @JvmStatic
    external fun nativeDisplayRenderFrame()

    @JvmStatic
    external fun nativeDisplaySetTransform(
        zoom: Float,
        panX: Float,
        panY: Float,
        aspectW: Int,
        aspectH: Int
    )

    @JvmStatic
    external fun nativeDisplayGetStats(): FloatArray?

    @JvmStatic
    external fun nativeDisplayGetFallbackReason(): String

    @JvmStatic
    external fun nativeSendPointerEvent(x: Int, y: Int, buttonMask: Int)

    @JvmStatic
    external fun nativeSendKeyEvent(keysym: Int, down: Boolean)

    @JvmStatic
    external fun nativeAudioStart(fifoPath: String, burstMultiplier: Int): Boolean

    @JvmStatic
    external fun nativeAudioStop()

    @JvmStatic
    external fun nativeAudioSetMuted(muted: Boolean)

    @JvmStatic
    external fun nativeAudioGetBackend(): String

    fun safeProbeKvm(): Int = if (isLoaded) nativeProbeKvm() else 0

    fun safeGetCpuTopology(): IntArray = if (isLoaded) {
        nativeGetCpuTopology()
    } else {
        intArrayOf(Runtime.getRuntime().availableProcessors().coerceAtLeast(1), 1, 0)
    }

    fun safeGetArmFeatures(): String = if (isLoaded) nativeGetArmFeatures() else "jni-unavailable"

    fun safeGetPageSize(): Int = if (isLoaded) nativeGetPageSize() else 4096

    fun safeLaunchWithFds(
        argv: Array<String>,
        envp: Array<String>,
        workDir: String?,
        sourceFds: IntArray,
        targetFds: IntArray
    ): IntArray = if (isLoaded) {
        nativeLaunchWithFds(argv, envp, workDir, sourceFds, targetFds)
    } else {
        intArrayOf(-1, -1, 38) // ENOSYS
    }

    fun safeWaitPid(pid: Int, noHang: Boolean): Int = if (isLoaded) {
        nativeWaitPid(pid, noHang)
    } else {
        -2
    }

    fun safeSendSignal(pid: Int, sig: Int): Int = if (isLoaded) {
        nativeSendSignal(pid, sig)
    } else {
        -38
    }

    fun safeDisplayStart(socketPath: String) {
        if (isLoaded) nativeDisplayStart(socketPath)
    }

    fun safeDisplayStop() {
        if (isLoaded) nativeDisplayStop()
    }

    fun safeDisplayAttachSurface(surface: Surface?, width: Int, height: Int) {
        if (isLoaded) nativeDisplayAttachSurface(surface, width, height)
    }

    fun safeDisplayRenderFrame() {
        if (isLoaded) nativeDisplayRenderFrame()
    }

    fun safeDisplaySetTransform(zoom: Float, panX: Float, panY: Float, aspectW: Int, aspectH: Int) {
        if (isLoaded) nativeDisplaySetTransform(zoom, panX, panY, aspectW, aspectH)
    }

    fun safeDisplayGetStats(): FloatArray = if (isLoaded) {
        nativeDisplayGetStats()?.takeIf { it.size >= 7 } ?: floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f)
    } else {
        floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f)
    }

    fun safeDisplayGetFallbackReason(): String = if (isLoaded) {
        nativeDisplayGetFallbackReason()
    } else {
        ""
    }

    fun safeSendPointerEvent(x: Int, y: Int, buttonMask: Int) {
        if (isLoaded) nativeSendPointerEvent(x, y, buttonMask)
    }

    fun safeSendKeyEvent(keysym: Int, down: Boolean) {
        if (isLoaded) nativeSendKeyEvent(keysym, down)
    }

    fun safeAudioStart(fifoPath: String, burstMultiplier: Int): Boolean = if (isLoaded) {
        nativeAudioStart(fifoPath, burstMultiplier)
    } else {
        false
    }

    fun safeAudioStop() {
        if (isLoaded) nativeAudioStop()
    }

    fun safeAudioSetMuted(muted: Boolean) {
        if (isLoaded) nativeAudioSetMuted(muted)
    }

    fun safeAudioGetBackend(): String = if (isLoaded) {
        nativeAudioGetBackend()
    } else {
        "Off"
    }
}
