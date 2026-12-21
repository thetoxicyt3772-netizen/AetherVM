package com.aethervm.app.core.engine

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.os.Build
import android.view.Display
import com.aethervm.app.core.model.EngineCapabilities
import com.aethervm.app.core.model.ExecutionTier
import com.aethervm.app.core.model.GpuVendor
import com.aethervm.app.core.model.GuestArch
import java.io.File
import java.util.Locale

/**
 * Probes real runtime hardware, virtualization, GPU, and privilege capabilities
 * on Android 10+ (API 29+) arm64-v8a devices without invoking heavy root prompts.
 */
object EngineDetector {

    private const val FEATURE_AVF = "android.software.virtualization_framework"
    private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"

    private val commonSuPaths = listOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/su/bin/su",
        "/data/local/su",
        "/data/local/bin/su",
        "/data/local/xbin/su"
    )

    fun detect(context: Context): EngineCapabilities {
        val pm = context.packageManager
        val supportedAbis = Build.SUPPORTED_ABIS.toList()
        val primaryAbi = supportedAbis.firstOrNull().orEmpty()
        val isArm64 = supportedAbis.contains("arm64-v8a")
        val hasQemuAarch64 = FirmwareManager.qemuBinaryFile(context, GuestArch.AARCH64).let { it.exists() && it.canExecute() }
        val hasQemuX86_64 = FirmwareManager.qemuBinaryFile(context, GuestArch.X86_64).let { it.exists() && it.canExecute() }

        val cpuInfo = NativeBridge.safeGetCpuTopology()
        val totalCores = cpuInfo.getOrElse(0) { 1 }.coerceAtLeast(1)
        val perfCores = cpuInfo.getOrElse(1) { 1 }.coerceIn(1, totalCores)
        val maxFreqMhz = cpuInfo.getOrElse(2) { 0 }.coerceAtLeast(0)
        val armFeatures = NativeBridge.safeGetArmFeatures()
        val pageSizeBytes = NativeBridge.safeGetPageSize()

        val memInfo = ActivityManager.MemoryInfo()
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        am.getMemoryInfo(memInfo)
        val totalRamMb = memInfo.totalMem / (1024L * 1024L)
        val availableRamMb = memInfo.availMem / (1024L * 1024L)

        val maxRefreshHz = detectMaxRefreshRate(context)

        val avfFeature = pm.hasSystemFeature(FEATURE_AVF)
        // Android 15 (API 35+) may expose unprotected VM APIs when device firmware permits it
        val avfUnprotectedHint = avfFeature && Build.VERSION.SDK_INT >= 35 && hasAvfManagerClass()

        val kvmStatus = NativeBridge.safeProbeKvm()
        val rootSuPresent = commonSuPaths.any { path ->
            runCatching { File(path).exists() }.getOrDefault(false)
        }
        val shizukuInstalled = isPackageInstalled(pm, SHIZUKU_PACKAGE)

        val (gpuRenderer, glesMajor, glesMinor) = probeEglInfo()
        val gpuVendor = classifyGpuVendor(gpuRenderer)
        val (vulkanMajor, vulkanMinor) = probeVulkanVersion(pm)

        val availableTiers = buildList {
            if (avfFeature) add(ExecutionTier.AVF)
            if (kvmStatus >= 12) add(ExecutionTier.ROOT_KVM)
            add(ExecutionTier.QEMU_MTTCG)
            add(ExecutionTier.QEMU_X86_LEGACY)
            add(ExecutionTier.NATIVE_PROOT)
        }

        val recommendedTier = when {
            kvmStatus >= 12 -> ExecutionTier.ROOT_KVM
            avfUnprotectedHint -> ExecutionTier.AVF
            else -> ExecutionTier.QEMU_MTTCG
        }

        return EngineCapabilities(
            apiLevel = Build.VERSION.SDK_INT,
            abi = primaryAbi,
            isArm64 = isArm64,
            pageSizeBytes = pageSizeBytes,
            totalCores = totalCores,
            perfCores = perfCores,
            maxFreqMhz = maxFreqMhz,
            armFeatures = armFeatures,
            totalRamMb = totalRamMb,
            availableRamMb = availableRamMb,
            maxRefreshHz = maxRefreshHz,
            avfFeaturePresent = avfFeature,
            avfUnprotectedHint = avfUnprotectedHint,
            kvmStatus = kvmStatus,
            rootSuPresent = rootSuPresent,
            shizukuInstalled = shizukuInstalled,
            gpuVendor = gpuVendor,
            gpuRenderer = gpuRenderer,
            glesMajor = glesMajor,
            glesMinor = glesMinor,
            vulkanMajor = vulkanMajor,
            vulkanMinor = vulkanMinor,
            recommendedTier = recommendedTier,
            availableTiers = availableTiers,
            supportedAbis = supportedAbis,
            hasQemuAarch64 = hasQemuAarch64,
            hasQemuX86_64 = hasQemuX86_64
        )
    }

    private fun hasAvfManagerClass(): Boolean = runCatching {
        Class.forName("android.system.virtualmachine.VirtualMachineManager")
        true
    }.getOrDefault(false)

    private fun isPackageInstalled(pm: PackageManager, pkg: String): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(pkg, 0)
        }
        true
    }.getOrDefault(false)

    private fun detectMaxRefreshRate(context: Context): Float {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return 60f
        val maxMode = display.supportedModes.maxOfOrNull { it.refreshRate } ?: display.refreshRate
        return maxMode.coerceAtLeast(60f)
    }

    private fun probeVulkanVersion(pm: PackageManager): Pair<Int, Int> {
        val feature = pm.systemAvailableFeatures
            .firstOrNull { it.name == PackageManager.FEATURE_VULKAN_HARDWARE_VERSION }
            ?: return 0 to 0
        val v = feature.version
        val major = (v ushr 22) and 0x3FF
        val minor = (v ushr 12) and 0x3FF
        return major to minor
    }

    private fun classifyGpuVendor(renderer: String): GpuVendor {
        val lower = renderer.lowercase(Locale.ROOT)
        return when {
            lower.contains("adreno") -> GpuVendor.ADRENO
            lower.contains("mali") || lower.contains("immortalis") -> GpuVendor.MALI
            lower.contains("xclipse") -> GpuVendor.XCLIPSE
            lower.contains("powervr") || lower.contains("rogue") -> GpuVendor.POWERVR
            else -> GpuVendor.OTHER
        }
    }

    private data class EglProbeResult(
        val renderer: String,
        val glesMajor: Int,
        val glesMinor: Int
    )

    private fun probeEglInfo(): EglProbeResult {
        var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var context: EGLContext = EGL14.EGL_NO_CONTEXT
        var surface: EGLSurface = EGL14.EGL_NO_SURFACE

        return try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) return EglProbeResult("Unavailable", 0, 0)

            val version = IntArray(2)
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
                return EglProbeResult("Unavailable", 0, 0)
            }

            val configAttribs = intArrayOf(
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, numConfigs, 0) ||
                numConfigs[0] == 0
            ) {
                return EglProbeResult("Unavailable", 0, 0)
            }
            val chosenConfig = configs[0] ?: return EglProbeResult("Unavailable", 0, 0)

            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
            var glesMajor = 3
            context = EGL14.eglCreateContext(display, chosenConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (context == EGL14.EGL_NO_CONTEXT) {
                glesMajor = 2
                val fallbackAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
                context = EGL14.eglCreateContext(
                    display, chosenConfig, EGL14.EGL_NO_CONTEXT, fallbackAttribs, 0
                )
            }
            if (context == EGL14.EGL_NO_CONTEXT) return EglProbeResult("Unavailable", 0, 0)

            val pbufferAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
            surface = EGL14.eglCreatePbufferSurface(display, chosenConfig, pbufferAttribs, 0)
            if (surface == EGL14.EGL_NO_SURFACE) return EglProbeResult("Unavailable", glesMajor, 0)

            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
                return EglProbeResult("Unavailable", glesMajor, 0)
            }

            val renderer = GLES20.glGetString(GLES20.GL_RENDERER)?.trim().orEmpty().ifEmpty { "Unknown" }
            val versionStr = GLES20.glGetString(GLES20.GL_VERSION).orEmpty()
            val parsed = Regex("""ES\s+(\d+)\.(\d+)""").find(versionStr)
            val maj = parsed?.groupValues?.get(1)?.toIntOrNull() ?: glesMajor
            val min = parsed?.groupValues?.get(2)?.toIntOrNull() ?: 0
            EglProbeResult(renderer, maj, min)
        } catch (_: Throwable) {
            EglProbeResult("Probe Failed", 0, 0)
        } finally {
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(
                    display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
                )
                if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
            }
        }
    }
}
