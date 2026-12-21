package com.aethervm.app.core.model

import java.util.UUID

enum class ExecutionTier(val badge: String, val description: String) {
    AVF(
        badge = "AVF",
        description = "Android Virtualization Framework (native hypervisor)"
    ),
    ROOT_KVM(
        badge = "Root KVM",
        description = "Direct /dev/kvm hardware virtualization"
    ),
    QEMU_MTTCG(
        badge = "Non-Root QEMU MTTCG",
        description = "Multi-threaded TCG ARM64 emulation (no root required)"
    ),
    QEMU_X86_LEGACY(
        badge = "Legacy x86_64",
        description = "Software x86_64 emulation for legacy ISOs"
    ),
    NATIVE_PROOT(
        badge = "Native",
        description = "Lightweight userspace Linux container (no VM boot)"
    )
}

enum class OsPreset(
    val label: String,
    val arch: GuestArch,
    val defaultRamMb: Int,
    val defaultDiskGb: Int,
    val defaultGpu: GpuBackend,
    val requiresUefi: Boolean,
    val supportsTpm: Boolean,
    val recommendedDriversIso: Boolean
) {
    WINDOWS_11_ARM64(
        label = "Windows 11 ARM64",
        arch = GuestArch.AARCH64,
        defaultRamMb = 4096,
        defaultDiskGb = 64,
        defaultGpu = GpuBackend.VIRGL_GLES,
        requiresUefi = true,
        supportsTpm = true,
        recommendedDriversIso = true
    ),
    LINUX_ARM64(
        label = "Ubuntu / Debian / Arch / Fedora ARM64",
        arch = GuestArch.AARCH64,
        defaultRamMb = 2048,
        defaultDiskGb = 24,
        defaultGpu = GpuBackend.VIRGL_GLES,
        requiresUefi = true,
        supportsTpm = false,
        recommendedDriversIso = false
    ),
    FREEBSD_ARM64(
        label = "FreeBSD ARM64",
        arch = GuestArch.AARCH64,
        defaultRamMb = 2048,
        defaultDiskGb = 20,
        defaultGpu = GpuBackend.SOFTWARE_PIXMAN,
        requiresUefi = true,
        supportsTpm = false,
        recommendedDriversIso = false
    ),
    CUSTOM_RAW_ISO(
        label = "Custom Raw ISO",
        arch = GuestArch.AARCH64,
        defaultRamMb = 2048,
        defaultDiskGb = 16,
        defaultGpu = GpuBackend.VIRGL_GLES,
        requiresUefi = true,
        supportsTpm = false,
        recommendedDriversIso = false
    )
}

enum class GuestArch(val qemuSystem: String, val soName: String, val label: String) {
    AARCH64("qemu-system-aarch64", "libqemu_system_aarch64.so", "ARM64"),
    X86_64("qemu-system-x86_64", "libqemu_system_x86_64.so", "x86_64");

    companion object {
        fun detectFromIsoName(name: String?): GuestArch? {
            if (name.isNullOrBlank()) return null
            val lower = name.lowercase()
            return when {
                lower.contains("aarch64") || lower.contains("arm64") -> AARCH64
                lower.contains("x86_64") || lower.contains("x64") || lower.contains("amd64") ||
                    lower.contains("i386") || lower.contains("i686") || lower.contains("x86") -> X86_64
                else -> null
            }
        }
    }
}

enum class GuestArchOverride(val label: String) {
    AUTO("Auto-detect"),
    AARCH64("ARM64"),
    X86_64("x86_64")
}

enum class FirmwareType(val label: String) {
    AUTO("Auto"),
    UEFI("UEFI / OVMF"),
    SEABIOS("SeaBIOS (Legacy)")
}

enum class GpuBackend(val label: String) {
    VIRGL_GLES("VirGL (GLES 3.x)"),
    VULKAN_VENUS("Vulkan / Venus (Experimental)"),
    SOFTWARE_PIXMAN("Software (Pixman)")
}

enum class CutoutMode(val label: String) {
    FILL_CUTOUT("Fill Cutout"),
    SAFE_AREA("Safe Area")
}

enum class AspectRatioPreset(val label: String, val ratioWidth: Int, val ratioHeight: Int) {
    NATIVE("Native", 0, 0),
    RATIO_16_9("16:9", 16, 9),
    RATIO_16_10("16:10", 16, 10),
    RATIO_4_3("4:3", 4, 3)
}

enum class FpsCap(val label: String, val value: Float) {
    AUTO("Auto", 0f),
    FPS_30("30 FPS", 30f),
    FPS_60("60 FPS", 60f),
    FPS_120("120 FPS", 120f)
}

enum class DiskFormat(val extension: String, val label: String) {
    QCOW2("qcow2", "Sparse QCOW2"),
    RAW("img", "Sparse Raw"),
    DISKLESS("none", "Live-CD (Diskless)")
}

enum class BootOrder(val label: String) {
    ISO_FIRST("ISO first"),
    DISK_FIRST("Disk first"),
    UEFI_SHELL("Boot Menu / Shell")
}

enum class PointerMode(val label: String) {
    DIRECT_TOUCH("Touch"),
    TRACKPAD("Trackpad")
}

enum class AudioBufferProfile(val label: String, val burstMultiplier: Int) {
    LOW_LATENCY("Low Latency", 2),
    BALANCED("Balanced", 4),
    SAFE("Safe Buffer", 8)
}

enum class DisplayBackendMode(val label: String) {
    GLES3_VIRGL("GLES 3.x Compositor"),
    SOFTWARE_BLIT("Software Blit"),
    DISCONNECTED("Disconnected")
}

enum class GpuVendor(val label: String) {
    ADRENO("Qualcomm Adreno"),
    MALI("ARM Mali"),
    XCLIPSE("AMD Xclipse"),
    POWERVR("PowerVR"),
    OTHER("Unknown GPU")
}

data class IsoDescriptor(
    val uriString: String,
    val displayName: String,
    val sizeBytes: Long,
    val isReadable: Boolean
)

data class VmProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val preset: OsPreset,
    val tier: ExecutionTier,
    val isoUri: String? = null,
    val isoDisplayName: String? = null,
    val driversIsoUri: String? = null,
    val driversIsoDisplayName: String? = null,
    val diskPath: String? = null,
    val diskFormat: DiskFormat = DiskFormat.QCOW2,
    val diskSizeGb: Int = preset.defaultDiskGb,
    val ramMb: Int = preset.defaultRamMb,
    val cpuCores: Int = 2,
    val gpuBackend: GpuBackend = preset.defaultGpu,
    val cutoutMode: CutoutMode = CutoutMode.FILL_CUTOUT,
    val aspectRatio: AspectRatioPreset = AspectRatioPreset.NATIVE,
    val fpsCap: FpsCap = FpsCap.AUTO,
    val enableTpm: Boolean = preset.supportsTpm,
    val enableSecureBoot: Boolean = preset == OsPreset.WINDOWS_11_ARM64,
    val keepWifiAwake: Boolean = true,
    val enableBackgroundAudio: Boolean = true,
    val enableGuestAudio: Boolean = true,
    val pointerMode: PointerMode = PointerMode.DIRECT_TOUCH,
    val audioBufferProfile: AudioBufferProfile = AudioBufferProfile.LOW_LATENCY,
    val bootOrder: BootOrder = BootOrder.ISO_FIRST,
    val guestArchOverride: GuestArchOverride = GuestArchOverride.AUTO,
    val firmwareType: FirmwareType = FirmwareType.AUTO,
    val createdAtMs: Long = System.currentTimeMillis()
)

data class EngineCapabilities(
    val apiLevel: Int,
    val abi: String,
    val isArm64: Boolean,
    val pageSizeBytes: Int,
    val totalCores: Int,
    val perfCores: Int,
    val maxFreqMhz: Int,
    val armFeatures: String,
    val totalRamMb: Long,
    val availableRamMb: Long,
    val maxRefreshHz: Float,
    val avfFeaturePresent: Boolean,
    val avfUnprotectedHint: Boolean,
    val kvmStatus: Int,
    val rootSuPresent: Boolean,
    val shizukuInstalled: Boolean,
    val gpuVendor: GpuVendor,
    val gpuRenderer: String,
    val glesMajor: Int,
    val glesMinor: Int,
    val vulkanMajor: Int,
    val vulkanMinor: Int,
    val recommendedTier: ExecutionTier,
    val availableTiers: List<ExecutionTier>,
    val supportedAbis: List<String> = listOf(abi),
    val hasQemuAarch64: Boolean = false,
    val hasQemuX86_64: Boolean = false
) {
    val isX86_64: Boolean get() = abi == "x86_64" || supportedAbis.contains("x86_64")
    val hasHardwareKvm: Boolean get() = kvmStatus >= 12
    val supportsVulkanVenus: Boolean get() = vulkanMajor > 1 || (vulkanMajor == 1 && vulkanMinor >= 2)
    val supportsVirglGles: Boolean get() = glesMajor >= 3
}

data class PreflightResult(
    val ok: Boolean,
    val blockingReason: String? = null,
    val warnings: List<String> = emptyList()
)

enum class VmRunState {
    STOPPED,
    STARTING,
    RUNNING,
    PAUSED,
    SAVING,
    ERROR
}

enum class BootLogLevel(val tag: String) {
    CMD("CMD"),
    SERIAL("SER"),
    QMP("QMP"),
    INFO("INF"),
    WARN("WRN"),
    ERROR("ERR")
}

data class BootLogLine(
    val id: Long,
    val timestampMs: Long,
    val level: BootLogLevel,
    val source: String,
    val message: String
)

data class QemuRuntimeStatus(
    val qemuBinaryPath: String,
    val qemuExists: Boolean,
    val qemuExecutable: Boolean,
    val efiCodeBundled: Boolean,
    val efiVarsBundled: Boolean,
    val bundleVersion: String? = null,
    val hasVirglSupport: Boolean = false,
    val hasVenusSupport: Boolean = false,
    val hasVirtioSound: Boolean = true,
    val hasSwtpmBinary: Boolean = false,
    val drmRenderNodePresent: Boolean = false,
    val missingReason: String? = null
) {
    val isReady: Boolean
        get() = qemuExists && qemuExecutable && efiCodeBundled
}

data class VmTelemetry(
    val state: VmRunState = VmRunState.STOPPED,
    val activeVmId: String? = null,
    val activeVmName: String? = null,
    val uptimeSec: Long = 0L,
    val hostRenderFps: Float = 0f,
    val guestCommitFps: Float = 0f,
    val frameTimeMs: Float = 0f,
    val frameJitterMs: Float = 0f,
    val guestWidth: Int = 0,
    val guestHeight: Int = 0,
    val displayBackend: DisplayBackendMode = DisplayBackendMode.DISCONNECTED,
    val renderFallbackReason: String? = null,
    val guestRamUsedMb: Long = 0L,
    val hostCpuPercent: Float = 0f,
    val activeTier: ExecutionTier? = null,
    val activeGpuBackend: GpuBackend? = null,
    val audioMuted: Boolean = false,
    val audioBackendLabel: String = "Off",
    val wakeLockHeld: Boolean = false,
    val wifiLockHeld: Boolean = false,
    val serialLogCount: Int = 0,
    val lastSerialLine: String? = null,
    val lastSnapshotPath: String? = null,
    val lastError: String? = null
)
