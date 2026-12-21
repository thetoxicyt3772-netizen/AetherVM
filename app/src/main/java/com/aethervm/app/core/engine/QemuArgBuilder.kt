package com.aethervm.app.core.engine

import com.aethervm.app.core.model.BootOrder
import com.aethervm.app.core.model.DiskFormat
import com.aethervm.app.core.model.ExecutionTier
import com.aethervm.app.core.model.FirmwareType
import com.aethervm.app.core.model.GpuBackend
import com.aethervm.app.core.model.GuestArch
import com.aethervm.app.core.model.GuestArchOverride
import com.aethervm.app.core.model.VmProfile

/**
 * Pure-Kotlin launch configuration and deterministic argv builder for qemu-system-aarch64.
 * Kept free of Android framework imports so unit tests run directly on the JVM in CI.
 */
data class QemuLaunchConfig(
    val profile: VmProfile,
    val qemuBinaryPath: String,
    val efiCodePath: String,
    val efiVarsPath: String,
    val qmpSocketPath: String,
    val hostAbi: String = "arm64-v8a",
    val guestArch: GuestArch? = null,
    val ovmfCodePath: String? = null,
    val ovmfVarsPath: String? = null,
    val qemuDataDir: String? = null,
    val virtioNetRomfile: String? = "efi-virtio.rom",
    val vncSocketPath: String? = null,
    val audioFifoPath: String? = null,
    val tpmSocketPath: String? = null,
    val incomingSnapshotPath: String? = null,
    val isoFdPath: String? = null,
    val driversIsoFdPath: String? = null,
    val hasKvmAccess: Boolean = false,
    val hasVirglSupport: Boolean = false,
    val hasVenusSupport: Boolean = false,
    val hasDrmRenderNode: Boolean = false,
    val hasVirtioSound: Boolean = true,
    val hasSwtpmBinary: Boolean = false,
    val hostTotalCores: Int = 4,
    val tbCacheMb: Int = 512,
    val enableRamfb: Boolean = true,
    val noReboot: Boolean = false
)

data class QemuTpmPlan(
    val attachTpm: Boolean,
    val warningReason: String? = null
)

data class QemuDisplayPlan(
    val effectiveBackend: GpuBackend,
    val useEglHeadless: Boolean,
    val gpuDeviceArgs: List<String>,
    val fallbackReason: String? = null
)

object QemuArgBuilder {

    const val MIN_RAM_MB = 128
    const val MAX_RAM_MB = 32768
    const val MAX_UNIX_SOCKET_PATH_BYTES = 107
    const val DEFAULT_ISO_FD_SLOT = 100
    const val DEFAULT_DRIVERS_ISO_FD_SLOT = 101
    const val AUDIO_SAMPLE_RATE_HZ = 48000
    const val AUDIO_CHANNELS = 2

    fun hostMatchesGuest(hostAbi: String, guestArch: GuestArch): Boolean = when (guestArch) {
        GuestArch.AARCH64 -> hostAbi == "arm64-v8a" || hostAbi == "aarch64"
        GuestArch.X86_64 -> hostAbi == "x86_64"
    }

    fun resolveGuestArch(profile: VmProfile, explicitOverride: GuestArch? = null): GuestArch {
        if (explicitOverride != null) return explicitOverride
        return when (profile.guestArchOverride) {
            GuestArchOverride.AARCH64 -> GuestArch.AARCH64
            GuestArchOverride.X86_64 -> GuestArch.X86_64
            GuestArchOverride.AUTO -> GuestArch.detectFromIsoName(profile.isoDisplayName) ?: profile.preset.arch
        }
    }

    fun resolveFirmwareType(
        guestArch: GuestArch,
        requested: FirmwareType,
        hasOvmf: Boolean
    ): FirmwareType {
        if (guestArch == GuestArch.AARCH64) return FirmwareType.UEFI
        return when (requested) {
            FirmwareType.SEABIOS -> FirmwareType.SEABIOS
            FirmwareType.UEFI -> FirmwareType.UEFI
            FirmwareType.AUTO -> if (hasOvmf) FirmwareType.UEFI else FirmwareType.SEABIOS
        }
    }

    fun resolveTpmPlan(config: QemuLaunchConfig): QemuTpmPlan {
        if (!config.profile.enableTpm) return QemuTpmPlan(attachTpm = false)
        return when {
            !config.hasSwtpmBinary -> QemuTpmPlan(
                attachTpm = false,
                warningReason = "vTPM requested, but libswtpm.so is not bundled. Skipping fake TPM — use Windows 11 Setup bypass (Shift+F10) or supply swtpm."
            )
            config.tpmSocketPath.isNullOrBlank() -> QemuTpmPlan(
                attachTpm = false,
                warningReason = "vTPM socket path missing; skipping tpm-tis-device."
            )
            else -> QemuTpmPlan(attachTpm = true)
        }
    }

    fun resolveDisplayPlan(config: QemuLaunchConfig): QemuDisplayPlan {
        val requested = config.profile.gpuBackend
        val canUseHostEgl = config.hasDrmRenderNode
        return when (requested) {
            GpuBackend.VULKAN_VENUS -> {
                if (config.hasVenusSupport && canUseHostEgl) {
                    QemuDisplayPlan(
                        effectiveBackend = GpuBackend.VULKAN_VENUS,
                        useEglHeadless = true,
                        gpuDeviceArgs = listOf("virtio-gpu-gl-pci,venus=on,hostmem=256M")
                    )
                } else {
                    val reason = when {
                        !config.hasVenusSupport -> "Bundled QEMU lacks Venus support; using virtio-gpu + GLES3 host compositor."
                        else -> "No /dev/dri/renderD* node (non-root Android); using virtio-gpu + GLES3 host compositor."
                    }
                    QemuDisplayPlan(
                        effectiveBackend = GpuBackend.SOFTWARE_PIXMAN,
                        useEglHeadless = false,
                        gpuDeviceArgs = listOf("virtio-gpu-pci"),
                        fallbackReason = reason
                    )
                }
            }
            GpuBackend.VIRGL_GLES -> {
                if (config.hasVirglSupport && canUseHostEgl) {
                    QemuDisplayPlan(
                        effectiveBackend = GpuBackend.VIRGL_GLES,
                        useEglHeadless = true,
                        gpuDeviceArgs = listOf("virtio-gpu-gl-pci")
                    )
                } else {
                    val reason = when {
                        !config.hasVirglSupport -> "Bundled QEMU lacks virglrenderer; using virtio-gpu + GLES3 host compositor."
                        else -> "No /dev/dri/renderD* node (non-root Android); using virtio-gpu + GLES3 host compositor."
                    }
                    QemuDisplayPlan(
                        effectiveBackend = GpuBackend.SOFTWARE_PIXMAN,
                        useEglHeadless = false,
                        gpuDeviceArgs = listOf("virtio-gpu-pci"),
                        fallbackReason = reason
                    )
                }
            }
            GpuBackend.SOFTWARE_PIXMAN -> QemuDisplayPlan(
                effectiveBackend = GpuBackend.SOFTWARE_PIXMAN,
                useEglHeadless = false,
                gpuDeviceArgs = listOf("virtio-gpu-pci")
            )
        }
    }

    fun build(config: QemuLaunchConfig): Result<List<String>> = runCatching {
        val p = config.profile
        val resolvedGuestArch = resolveGuestArch(p, config.guestArch)
        val hasOvmf = !config.ovmfCodePath.isNullOrBlank() && !config.ovmfVarsPath.isNullOrBlank()
        val resolvedFirmware = resolveFirmwareType(resolvedGuestArch, p.firmwareType, hasOvmf)

        require(config.qemuBinaryPath.isNotBlank()) { "QEMU binary path cannot be blank." }
        if (resolvedGuestArch == GuestArch.AARCH64) {
            require(config.efiCodePath.isNotBlank()) { "EDK2 code firmware path cannot be blank." }
            require(config.efiVarsPath.isNotBlank()) { "EDK2 writable VARS path cannot be blank." }
        } else if (resolvedFirmware == FirmwareType.UEFI) {
            require(hasOvmf) { "OVMF_CODE.fd / OVMF_VARS.fd required for x86_64 UEFI boot (switch Firmware to SeaBIOS if absent)." }
        }
        require(config.qmpSocketPath.isNotBlank()) { "QMP socket path cannot be blank." }
        require(config.qmpSocketPath.toByteArray(Charsets.UTF_8).size <= MAX_UNIX_SOCKET_PATH_BYTES) {
            "QMP socket path exceeds $MAX_UNIX_SOCKET_PATH_BYTES bytes (POSIX sun_path limit): ${config.qmpSocketPath}"
        }
        if (!config.vncSocketPath.isNullOrBlank()) {
            require(config.vncSocketPath.toByteArray(Charsets.UTF_8).size <= MAX_UNIX_SOCKET_PATH_BYTES) {
                "VNC socket path exceeds $MAX_UNIX_SOCKET_PATH_BYTES bytes (POSIX sun_path limit): ${config.vncSocketPath}"
            }
        }
        require(p.ramMb in MIN_RAM_MB..MAX_RAM_MB) {
            "VM RAM (${p.ramMb} MB) must be between $MIN_RAM_MB and $MAX_RAM_MB MB."
        }
        require(p.cpuCores >= 1) { "VM CPU cores must be at least 1." }

        // Only use KVM when host ABI matches guest arch AND /dev/kvm is accessible; otherwise TCG.
        val useKvm = config.hasKvmAccess &&
            hostMatchesGuest(config.hostAbi, resolvedGuestArch) &&
            p.tier == ExecutionTier.ROOT_KVM
        val smpCores = p.cpuCores.coerceAtMost(config.hostTotalCores.coerceAtLeast(1))
        val displayPlan = resolveDisplayPlan(config)
        val tpmPlan = resolveTpmPlan(config)

        if (tpmPlan.attachTpm && !config.tpmSocketPath.isNullOrBlank()) {
            require(config.tpmSocketPath.toByteArray(Charsets.UTF_8).size <= MAX_UNIX_SOCKET_PATH_BYTES) {
                "TPM socket path exceeds $MAX_UNIX_SOCKET_PATH_BYTES bytes (POSIX sun_path limit): ${config.tpmSocketPath}"
            }
        }

        buildList {
            add(config.qemuBinaryPath)

            // Search path for bundled QEMU data files (efi-virtio.rom, keymaps/en-us)
            if (!config.qemuDataDir.isNullOrBlank()) {
                add("-L")
                add(config.qemuDataDir)
            }

            // Explicit clean machine definition without legacy x86 defaults
            add("-nodefaults")
            add("-no-user-config")
            add("-name")
            add(sanitizeName(p.name))

            // Machine & acceleration (root KVM only when host ABI == guest arch, otherwise TCG)
            add("-machine")
            add(if (resolvedGuestArch == GuestArch.AARCH64) "virt,gic-version=3,highmem=on" else "q35")

            if (useKvm) {
                add("-accel")
                add("kvm")
                add("-cpu")
                add("host")
            } else {
                add("-accel")
                add("tcg,thread=multi,tb-size=${config.tbCacheMb.coerceIn(64, 2048)}")
                add("-cpu")
                add(if (resolvedGuestArch == GuestArch.AARCH64) "cortex-a76" else "max")
            }

            add("-smp")
            add("cores=$smpCores,sockets=1,threads=1")
            add("-m")
            add(p.ramMb.toString())

            // Firmware by guest arch: ARM64 -> EDK2 AAVMF; x86_64 -> OVMF or SeaBIOS
            if (resolvedGuestArch == GuestArch.AARCH64) {
                add("-drive")
                add("if=pflash,format=raw,readonly=on,file=${config.efiCodePath}")
                add("-drive")
                add("if=pflash,format=raw,file=${config.efiVarsPath}")
            } else if (resolvedFirmware == FirmwareType.UEFI) {
                add("-drive")
                add("if=pflash,format=raw,readonly=on,file=${config.ovmfCodePath}")
                add("-drive")
                add("if=pflash,format=raw,file=${config.ovmfVarsPath}")
            } else {
                add("-bios")
                add("bios-256k.bin")
            }

            // Live display: Unix-socket RFB consumed by native GLES3 / fallback software compositor
            if (displayPlan.useEglHeadless) {
                add("-display")
                add("egl-headless,gl=es")
            } else {
                add("-display")
                add("none")
            }

            if (!config.vncSocketPath.isNullOrBlank()) {
                add("-vnc")
                add("unix:${config.vncSocketPath},lossy=off")
            }

            // ramfb gives instant early UEFI / Windows PE framebuffer before OS virtio-gpu loads
            if (config.enableRamfb) {
                add("-device")
                add("ramfb")
            }
            displayPlan.gpuDeviceArgs.forEach { devArg ->
                add("-device")
                add(devArg)
            }

            // Virtual SCSI controller so raw ARM64 ISOs boot reliably in EDK2 UEFI
            val hasIso = !config.isoFdPath.isNullOrBlank()
            val hasDrivers = !config.driversIsoFdPath.isNullOrBlank()
            val hasDisk = p.diskFormat != DiskFormat.DISKLESS && !p.diskPath.isNullOrBlank()
            if (hasIso || hasDrivers) {
                add("-device")
                add("virtio-scsi-pci,id=scsi0")
            }

            // Boot order mapping: assign explicit UEFI bootindex or enter EDK2 menu/shell.
            val cd0BootIndex: Int?
            val hd0BootIndex: Int?
            when (p.bootOrder) {
                BootOrder.ISO_FIRST -> {
                    cd0BootIndex = if (hasIso) 1 else null
                    hd0BootIndex = if (hasDisk) (if (hasIso) 2 else 1) else null
                }
                BootOrder.DISK_FIRST -> {
                    hd0BootIndex = if (hasDisk) 1 else null
                    cd0BootIndex = if (hasIso) (if (hasDisk) 2 else 1) else null
                }
                BootOrder.UEFI_SHELL -> {
                    cd0BootIndex = null
                    hd0BootIndex = null
                    add("-boot")
                    add("menu=on")
                }
            }

            if (hasIso) {
                add("-drive")
                add("if=none,id=cd0,media=cdrom,readonly=on,file=${config.isoFdPath}")
                add("-device")
                add(buildString {
                    append("scsi-cd,bus=scsi0.0,drive=cd0")
                    if (cd0BootIndex != null) append(",bootindex=$cd0BootIndex")
                })
            }

            if (hasDrivers) {
                add("-drive")
                add("if=none,id=cd1,media=cdrom,readonly=on,file=${config.driversIsoFdPath}")
                add("-device")
                add("scsi-cd,bus=scsi0.0,drive=cd1")
            }

            // Writable virtual disk (QCOW2 sparse or Raw sparse)
            if (hasDisk) {
                val qemuFormat = when (p.diskFormat) {
                    DiskFormat.QCOW2 -> "qcow2"
                    DiskFormat.RAW -> "raw"
                    DiskFormat.DISKLESS -> error("unreachable")
                }
                add("-drive")
                add("if=none,id=hd0,file=${p.diskPath},format=$qemuFormat,cache=writeback,aio=threads")
                add("-device")
                add(buildString {
                    append("virtio-blk-pci,drive=hd0")
                    if (hd0BootIndex != null) append(",bootindex=$hd0BootIndex")
                })
            }

            // USB controller & input devices (compatible with RFB pointer/keyboard forwarding)
            add("-device")
            add("qemu-xhci,id=xhci")
            add("-device")
            add("usb-kbd,bus=xhci.0")
            add("-device")
            add("usb-tablet,bus=xhci.0")

            // User-mode non-root SLIRP networking
            add("-netdev")
            add("user,id=net0")
            add("-device")
            val romArg = config.virtioNetRomfile ?: ""
            add("virtio-net-pci,netdev=net0,romfile=$romArg")

            // Entropy & clock accuracy
            add("-device")
            add("virtio-rng-pci")
            add("-rtc")
            add("base=utc,clock=host")

            // Guest audio: virtio-sound-pci bridged over WAV FIFO to native low-latency AAudio
            val useAudioFifo = p.enableGuestAudio && config.hasVirtioSound && !config.audioFifoPath.isNullOrBlank()
            if (useAudioFifo) {
                add("-audiodev")
                add(
                    "wav,id=snd0,path=${config.audioFifoPath}," +
                        "out.frequency=$AUDIO_SAMPLE_RATE_HZ,out.channels=$AUDIO_CHANNELS,out.format=s16"
                )
                add("-device")
                add("virtio-sound-pci,audiodev=snd0")
            } else {
                add("-audiodev")
                add("none,id=snd0")
            }

            // Optional real vTPM (only emitted when swtpm binary & socket are actually present)
            if (tpmPlan.attachTpm) {
                add("-chardev")
                add("socket,id=chrtpm,path=${config.tpmSocketPath}")
                add("-tpmdev")
                add("emulator,id=tpm0,chardev=chrtpm")
                add("-device")
                add("tpm-tis-device,tpmdev=tpm0")
            }

            // Real QMP control socket for Pause / Resume / Save State / Stop
            add("-qmp")
            add("unix:${config.qmpSocketPath},server=on,wait=off")

            // Serial console piped directly into AetherVM Boot Log Viewer
            add("-serial")
            add("stdio")

            // Snapshot restore via QEMU native file: incoming migration URI
            if (!config.incomingSnapshotPath.isNullOrBlank()) {
                add("-incoming")
                add("file:${config.incomingSnapshotPath}")
            }

            if (config.noReboot) {
                add("-no-reboot")
            }
        }
    }

    /** Formats argv safely for display/copying inside the Boot Log Viewer. */
    fun formatCommandLine(args: List<String>): String =
        args.joinToString(" ") { arg ->
            if (arg.any { it.isWhitespace() || it == '"' || it == '\'' }) {
                "'" + arg.replace("'", "'\\''") + "'"
            } else {
                arg
            }
        }

    private fun sanitizeName(raw: String): String =
        raw.replace(",", " ").replace("\n", " ").replace("\r", " ").trim().ifBlank { "AetherVM" }
}
