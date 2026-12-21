package com.aethervm.app.core.engine

import com.aethervm.app.core.model.BootOrder
import com.aethervm.app.core.model.DiskFormat
import com.aethervm.app.core.model.ExecutionTier
import com.aethervm.app.core.model.FirmwareType
import com.aethervm.app.core.model.GpuBackend
import com.aethervm.app.core.model.GuestArch
import com.aethervm.app.core.model.GuestArchOverride
import com.aethervm.app.core.model.OsPreset
import com.aethervm.app.core.model.VmProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QemuArgBuilderTest {

    private fun baseProfile(
        tier: ExecutionTier = ExecutionTier.QEMU_MTTCG,
        diskFormat: DiskFormat = DiskFormat.QCOW2,
        diskPath: String? = "/data/user/0/com.aethervm.app/files/vm_disks/test.qcow2",
        ramMb: Int = 2048,
        cpuCores: Int = 2,
        bootOrder: BootOrder = BootOrder.ISO_FIRST
    ) = VmProfile(
        id = "test-vm-1",
        name = "Ubuntu ARM64",
        preset = OsPreset.LINUX_ARM64,
        tier = tier,
        diskFormat = diskFormat,
        diskPath = diskPath,
        ramMb = ramMb,
        cpuCores = cpuCores,
        bootOrder = bootOrder
    )

    private fun baseConfig(
        profile: VmProfile = baseProfile(),
        isoFdPath: String? = "/proc/self/fd/100",
        driversIsoFdPath: String? = null,
        hasKvmAccess: Boolean = false,
        hostTotalCores: Int = 8
    ) = QemuLaunchConfig(
        profile = profile,
        qemuBinaryPath = "/data/app/lib/arm64/libqemu_system_aarch64.so",
        efiCodePath = "/data/user/0/com.aethervm.app/files/firmware/QEMU_EFI.fd",
        efiVarsPath = "/data/user/0/com.aethervm.app/files/vm_vars/test-vm-1-VARS.fd",
        qmpSocketPath = "/data/user/0/com.aethervm.app/cache/qmp/test-vm-1.sock",
        isoFdPath = isoFdPath,
        driversIsoFdPath = driversIsoFdPath,
        hasKvmAccess = hasKvmAccess,
        hostTotalCores = hostTotalCores
    )

    @Test
    fun nonRootMttcgBootIncludesUefiIsoQmpAndSerial() {
        val result = QemuArgBuilder.build(baseConfig())
        assertTrue(result.isSuccess)
        val args = result.getOrThrow()

        assertEquals("/data/app/lib/arm64/libqemu_system_aarch64.so", args.first())
        assertTrue(args.contains("virt,gic-version=3,highmem=on"))
        assertTrue(args.contains("tcg,thread=multi,tb-size=512"))
        assertTrue(args.contains("cortex-a76"))
        assertTrue(args.any { it.contains("if=pflash,format=raw,readonly=on,file=") && it.endsWith("QEMU_EFI.fd") })
        assertTrue(args.any { it.contains("if=pflash,format=raw,file=") && it.endsWith("test-vm-1-VARS.fd") })
        assertTrue(args.contains("virtio-scsi-pci,id=scsi0"))
        assertTrue(args.contains("if=none,id=cd0,media=cdrom,readonly=on,file=/proc/self/fd/100"))
        assertTrue(args.contains("scsi-cd,bus=scsi0.0,drive=cd0,bootindex=1"))
        assertTrue(args.any { it.startsWith("if=none,id=hd0,") && it.contains("format=qcow2") })
        assertTrue(args.any { it.startsWith("unix:") && it.endsWith(",server=on,wait=off") })
        assertTrue(args.contains("-serial"))
        assertTrue(args.contains("stdio"))
    }

    @Test
    fun rootKvmUsesHostCpuOnlyWhenAccessConfirmed() {
        val kvmProfile = baseProfile(tier = ExecutionTier.ROOT_KVM)

        val granted = QemuArgBuilder.build(baseConfig(profile = kvmProfile, hasKvmAccess = true)).getOrThrow()
        assertTrue(granted.contains("kvm"))
        assertTrue(granted.contains("host"))
        assertFalse(granted.contains("cortex-a76"))

        val denied = QemuArgBuilder.build(baseConfig(profile = kvmProfile, hasKvmAccess = false)).getOrThrow()
        assertFalse(denied.contains("kvm"))
        assertTrue(denied.any { it.startsWith("tcg,thread=multi") })
    }

    @Test
    fun disklessAndDriversIsoAreHandledCleanly() {
        val profile = baseProfile(diskFormat = DiskFormat.DISKLESS, diskPath = null)
        val args = QemuArgBuilder.build(
            baseConfig(profile = profile, driversIsoFdPath = "/proc/self/fd/101")
        ).getOrThrow()

        assertFalse(args.any { it.contains("id=hd0") })
        assertTrue(args.contains("if=none,id=cd1,media=cdrom,readonly=on,file=/proc/self/fd/101"))
        assertTrue(args.contains("scsi-cd,bus=scsi0.0,drive=cd1"))
    }

    @Test
    fun clampsSmpCoresToHostCount() {
        val args = QemuArgBuilder.build(baseConfig(profile = baseProfile(cpuCores = 16), hostTotalCores = 4)).getOrThrow()
        assertTrue(args.contains("cores=4,sockets=1,threads=1"))
    }

    @Test
    fun rejectsInvalidRamAndBlankPaths() {
        val lowRam = QemuArgBuilder.build(baseConfig(profile = baseProfile(ramMb = 64)))
        assertTrue(lowRam.isFailure)

        val zeroCpu = QemuArgBuilder.build(baseConfig(profile = baseProfile(cpuCores = 0)))
        assertTrue(zeroCpu.isFailure)

        val blankEfi = QemuArgBuilder.build(baseConfig().copy(efiCodePath = "   "))
        assertTrue(blankEfi.isFailure)
    }

    @Test
    fun formatCommandLineQuotesSpacesSafely() {
        val formatted = QemuArgBuilder.formatCommandLine(listOf("/bin/qemu", "-name", "My ARM VM"))
        assertEquals("/bin/qemu -name 'My ARM VM'", formatted)
    }

    @Test
    fun liveVncAudioAndIncomingSnapshotFlagsAreEmitted() {
        val cfg = baseConfig().copy(
            vncSocketPath = "/cache/qmp/test-vnc.sock",
            audioFifoPath = "/cache/qmp/test-audio.wav.fifo",
            incomingSnapshotPath = "/files/snapshots/test.vmstate"
        )
        val args = QemuArgBuilder.build(cfg).getOrThrow()

        assertTrue(args.contains("-vnc"))
        assertTrue(args.contains("unix:/cache/qmp/test-vnc.sock,lossy=off"))
        assertTrue(args.contains("virtio-gpu-pci"))
        assertTrue(args.contains("ramfb"))
        assertTrue(args.contains("virtio-sound-pci,audiodev=snd0"))
        assertTrue(args.any { it.startsWith("wav,id=snd0,path=/cache/qmp/test-audio.wav.fifo") && it.contains("out.frequency=48000") })
        assertTrue(args.contains("-incoming"))
        assertTrue(args.contains("file:/files/snapshots/test.vmstate"))
    }

    @Test
    fun virglAndVenusFallBackSafelyWithoutDrmRenderNode() {
        val virglProfile = baseProfile().copy(gpuBackend = GpuBackend.VIRGL_GLES)
        val fallbackCfg = baseConfig(profile = virglProfile).copy(
            hasVirglSupport = true,
            hasDrmRenderNode = false
        )
        val fallbackPlan = QemuArgBuilder.resolveDisplayPlan(fallbackCfg)
        assertEquals(GpuBackend.SOFTWARE_PIXMAN, fallbackPlan.effectiveBackend)
        assertFalse(fallbackPlan.useEglHeadless)
        assertTrue(fallbackPlan.fallbackReason?.contains("renderD") == true)

        val enabledCfg = fallbackCfg.copy(hasDrmRenderNode = true)
        val enabledPlan = QemuArgBuilder.resolveDisplayPlan(enabledCfg)
        assertEquals(GpuBackend.VIRGL_GLES, enabledPlan.effectiveBackend)
        assertTrue(enabledPlan.useEglHeadless)
        assertEquals(listOf("virtio-gpu-gl-pci"), enabledPlan.gpuDeviceArgs)

        val venusCfg = baseConfig(profile = baseProfile().copy(gpuBackend = GpuBackend.VULKAN_VENUS)).copy(
            hasVenusSupport = true,
            hasDrmRenderNode = true
        )
        val venusPlan = QemuArgBuilder.resolveDisplayPlan(venusCfg)
        assertEquals(GpuBackend.VULKAN_VENUS, venusPlan.effectiveBackend)
        assertTrue(venusPlan.gpuDeviceArgs.first().contains("venus=on"))
    }

    @Test
    fun windows11PresetGuardsMissingSwtpmAndMountsVirtioWinCd1() {
        val win11 = VmProfile(
            id = "win11-test",
            name = "Windows 11 ARM64",
            preset = OsPreset.WINDOWS_11_ARM64,
            tier = ExecutionTier.QEMU_MTTCG,
            ramMb = 4096,
            cpuCores = 4,
            diskFormat = DiskFormat.QCOW2,
            diskPath = "/files/vm_disks/win11-test.qcow2",
            driversIsoDisplayName = "virtio-win-arm64.iso",
            enableTpm = true,
            enableSecureBoot = true
        )

        // Without swtpm binary: never emits a fake TPM device
        val noTpmCfg = baseConfig(profile = win11, driversIsoFdPath = "/proc/self/fd/101").copy(
            tpmSocketPath = "/cache/qmp/win11-swtpm.sock",
            hasSwtpmBinary = false
        )
        val noTpmPlan = QemuArgBuilder.resolveTpmPlan(noTpmCfg)
        assertFalse(noTpmPlan.attachTpm)
        assertTrue(noTpmPlan.warningReason?.contains("libswtpm.so") == true)
        val noTpmArgs = QemuArgBuilder.build(noTpmCfg).getOrThrow()
        assertFalse(noTpmArgs.any { it.contains("tpm-tis-device") })
        assertTrue(noTpmArgs.contains("if=none,id=cd0,media=cdrom,readonly=on,file=/proc/self/fd/100"))
        assertTrue(noTpmArgs.contains("if=none,id=cd1,media=cdrom,readonly=on,file=/proc/self/fd/101"))

        // With real swtpm binary + socket: emits real tpm-tis-device
        val realTpmCfg = noTpmCfg.copy(hasSwtpmBinary = true)
        val realTpmPlan = QemuArgBuilder.resolveTpmPlan(realTpmCfg)
        assertTrue(realTpmPlan.attachTpm)
        val realTpmArgs = QemuArgBuilder.build(realTpmCfg).getOrThrow()
        assertTrue(realTpmArgs.contains("tpm-tis-device,tpmdev=tpm0"))
        assertTrue(realTpmArgs.contains("socket,id=chrtpm,path=/cache/qmp/win11-swtpm.sock"))
    }

    @Test
    fun bootOrderControlsBootIndexAndUefiMenu() {
        val diskFirst = baseProfile().copy(bootOrder = BootOrder.DISK_FIRST)
        val diskArgs = QemuArgBuilder.build(baseConfig(profile = diskFirst)).getOrThrow()
        assertTrue(diskArgs.contains("virtio-blk-pci,drive=hd0,bootindex=1"))
        assertTrue(diskArgs.contains("scsi-cd,bus=scsi0.0,drive=cd0,bootindex=2"))

        val uefiShell = baseProfile().copy(bootOrder = BootOrder.UEFI_SHELL)
        val uefiArgs = QemuArgBuilder.build(
            baseConfig(profile = uefiShell, driversIsoFdPath = "/proc/self/fd/101")
        ).getOrThrow()
        assertTrue(uefiArgs.contains("-boot"))
        assertTrue(uefiArgs.contains("menu=on"))
        assertTrue(uefiArgs.contains("scsi-cd,bus=scsi0.0,drive=cd1"))
        assertFalse(uefiArgs.any { it.contains("bootindex=") })
    }

    @Test
    fun bootOrderPromotesSingleTargetAndHandlesEmptyTargets() {
        // ISO_FIRST without ISO promotes hd0 to bootindex=1
        val isoFirstNoIso = QemuArgBuilder.build(
            baseConfig(profile = baseProfile(bootOrder = BootOrder.ISO_FIRST), isoFdPath = null)
        ).getOrThrow()
        assertTrue(isoFirstNoIso.contains("virtio-blk-pci,drive=hd0,bootindex=1"))
        assertFalse(isoFirstNoIso.any { it.contains("id=cd0") })

        // DISK_FIRST on diskless profile promotes cd0 to bootindex=1
        val diskFirstDiskless = QemuArgBuilder.build(
            baseConfig(
                profile = baseProfile(
                    diskFormat = DiskFormat.DISKLESS,
                    diskPath = null,
                    bootOrder = BootOrder.DISK_FIRST
                )
            )
        ).getOrThrow()
        assertTrue(diskFirstDiskless.contains("scsi-cd,bus=scsi0.0,drive=cd0,bootindex=1"))
        assertFalse(diskFirstDiskless.any { it.contains("id=hd0") })

        // Empty boot targets across all 3 BootOrder values emit valid args with no bootindex
        BootOrder.entries.forEach { order ->
            val args = QemuArgBuilder.build(
                baseConfig(
                    profile = baseProfile(
                        diskFormat = DiskFormat.DISKLESS,
                        diskPath = null,
                        bootOrder = order
                    ),
                    isoFdPath = null
                )
            ).getOrThrow()
            assertFalse(args.any { it.contains("bootindex=") })
            assertFalse(args.any { it.contains("id=cd0") || it.contains("id=hd0") })
            if (order == BootOrder.UEFI_SHELL) {
                assertTrue(args.contains("-boot") && args.contains("menu=on"))
            }
        }
    }

    @Test
    fun emitsDataDirRomfileAndEnforcesUnixSocketLengthLimit() {
        val withDataDir = QemuArgBuilder.build(
            baseConfig().copy(
                qemuDataDir = "/data/user/0/com.aethervm.app/files/firmware",
                virtioNetRomfile = "efi-virtio.rom"
            )
        ).getOrThrow()
        assertTrue(withDataDir.contains("-L"))
        assertTrue(withDataDir.contains("/data/user/0/com.aethervm.app/files/firmware"))
        assertTrue(withDataDir.contains("virtio-net-pci,netdev=net0,romfile=efi-virtio.rom"))

        val emptyRom = QemuArgBuilder.build(
            baseConfig().copy(virtioNetRomfile = "")
        ).getOrThrow()
        assertTrue(emptyRom.contains("virtio-net-pci,netdev=net0,romfile="))

        val tooLongSock = "/data/user/0/com.aethervm.app/cache/" + "a".repeat(80) + ".sock"
        assertTrue(QemuArgBuilder.build(baseConfig().copy(qmpSocketPath = tooLongSock)).isFailure)
        assertTrue(QemuArgBuilder.build(baseConfig().copy(vncSocketPath = tooLongSock)).isFailure)
    }

    @Test
    fun multiAbiMatrixSelectsMachineFirmwareAndKvmSafely() {
        // 1. arm64 host + arm64 guest (KVM when permitted, virt + EDK2)
        val armOnArm = QemuArgBuilder.build(
            baseConfig(profile = baseProfile(tier = ExecutionTier.ROOT_KVM), hasKvmAccess = true).copy(
                hostAbi = "arm64-v8a",
                guestArch = GuestArch.AARCH64
            )
        ).getOrThrow()
        assertTrue(armOnArm.contains("virt,gic-version=3,highmem=on"))
        assertTrue(armOnArm.contains("kvm"))
        assertTrue(armOnArm.contains("host"))
        assertTrue(armOnArm.any { it.endsWith("QEMU_EFI.fd") })

        // 2. arm64 host + x86_64 guest (MUST force TCG even when hasKvmAccess=true)
        val x64OnArm = QemuArgBuilder.build(
            baseConfig(
                profile = baseProfile(tier = ExecutionTier.ROOT_KVM).copy(
                    isoDisplayName = "alpine-standard-3.20-x86_64.iso",
                    firmwareType = FirmwareType.AUTO
                ),
                hasKvmAccess = true
            ).copy(
                hostAbi = "arm64-v8a",
                qemuBinaryPath = "/lib/arm64-v8a/libqemu_system_x86_64.so",
                ovmfCodePath = "/files/firmware/OVMF_CODE.fd",
                ovmfVarsPath = "/files/vm_vars/vm-OVMF_VARS.fd"
            )
        ).getOrThrow()
        assertTrue(x64OnArm.contains("q35"))
        assertFalse(x64OnArm.contains("kvm"))
        assertTrue(x64OnArm.any { it.startsWith("tcg,thread=multi") })
        assertTrue(x64OnArm.contains("max"))
        assertTrue(x64OnArm.any { it.endsWith("OVMF_CODE.fd") })

        // 3. x86_64 host + x86_64 guest (KVM permitted + SeaBIOS override)
        val x64OnX64 = QemuArgBuilder.build(
            baseConfig(
                profile = baseProfile(tier = ExecutionTier.ROOT_KVM).copy(
                    guestArchOverride = GuestArchOverride.X86_64,
                    firmwareType = FirmwareType.SEABIOS
                ),
                hasKvmAccess = true
            ).copy(
                hostAbi = "x86_64",
                qemuBinaryPath = "/lib/x86_64/libqemu_system_x86_64.so"
            )
        ).getOrThrow()
        assertTrue(x64OnX64.contains("q35"))
        assertTrue(x64OnX64.contains("kvm"))
        assertTrue(x64OnX64.contains("host"))
        assertTrue(x64OnX64.contains("-bios") && x64OnX64.contains("bios-256k.bin"))

        // 4. x86_64 host + arm64 guest (MUST force TCG even when hasKvmAccess=true)
        val armOnX64 = QemuArgBuilder.build(
            baseConfig(
                profile = baseProfile(tier = ExecutionTier.ROOT_KVM).copy(
                    isoDisplayName = "alpine-virt-3.25.1-aarch64.iso"
                ),
                hasKvmAccess = true
            ).copy(
                hostAbi = "x86_64",
                qemuBinaryPath = "/lib/x86_64/libqemu_system_aarch64.so"
            )
        ).getOrThrow()
        assertTrue(armOnX64.contains("virt,gic-version=3,highmem=on"))
        assertFalse(armOnX64.contains("kvm"))
        assertTrue(armOnX64.any { it.startsWith("tcg,thread=multi") })
        assertTrue(armOnX64.contains("cortex-a76"))
        assertTrue(armOnX64.any { it.endsWith("QEMU_EFI.fd") })

        // Verify ISO auto-detection & manual override precedence
        assertEquals(GuestArch.X86_64, GuestArch.detectFromIsoName("ubuntu-24.04-desktop-amd64.iso"))
        assertEquals(GuestArch.AARCH64, GuestArch.detectFromIsoName("Fedora-ARM64.iso"))
        assertEquals(
            GuestArch.AARCH64,
            QemuArgBuilder.resolveGuestArch(
                baseProfile().copy(
                    isoDisplayName = "ubuntu-amd64.iso",
                    guestArchOverride = GuestArchOverride.AARCH64
                )
            )
        )
    }
}
