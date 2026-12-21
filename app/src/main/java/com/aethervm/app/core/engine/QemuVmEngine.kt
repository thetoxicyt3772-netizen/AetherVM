package com.aethervm.app.core.engine

import android.content.Context
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import android.view.Surface
import com.aethervm.app.core.model.BootLogLevel
import com.aethervm.app.core.model.DisplayBackendMode
import com.aethervm.app.core.model.ExecutionTier
import com.aethervm.app.core.model.VmProfile
import com.aethervm.app.core.model.VmRunState
import com.aethervm.app.core.model.VmTelemetry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicInteger

/**
 * Real non-root QEMU ARM64 execution engine implementing [VmEngine].
 * Spawns `libqemu_system_aarch64.so` via POSIX fork+execve with zero-copy SAF ISO FDs,
 * streams serial/stderr output to [logBuffer], and controls lifecycle via real QMP commands.
 */
class QemuVmEngine(
    private val context: Context,
    val logBuffer: BootLogBuffer
) : VmEngine {

    override val supportedTier: ExecutionTier = ExecutionTier.QEMU_MTTCG

    private val _telemetry = MutableStateFlow(VmTelemetry())
    override val telemetry: StateFlow<VmTelemetry> = _telemetry.asStateFlow()

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val childPid = AtomicInteger(-1)

    private val outputPipeFd = AtomicInteger(-1)

    @Volatile
    private var qmpClient: QmpClient? = null

    @Volatile
    private var activeProfile: VmProfile? = null

    @Volatile
    private var startTimeMs: Long = 0L

    private var readerJob: Job? = null
    private var monitorJob: Job? = null
    private var uptimeJob: Job? = null
    private val processTelemetry = ProcessTelemetryReader()

    @Volatile
    private var attachedSurface: Surface? = null

    override suspend fun start(
        profile: VmProfile,
        isoFileDescriptor: Int?,
        driversIsoFileDescriptor: Int?,
        incomingSnapshotPath: String?
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (childPid.get() > 0) {
            return@withContext Result.failure(
                IllegalStateException("A VM is already running (pid=${childPid.get()}). Stop it first.")
            )
        }

        logBuffer.attachLogFile(FirmwareManager.latestLogFile(context, profile.id))
        logBuffer.append(BootLogLevel.INFO, "engine", "Starting ${profile.name} (${profile.tier.badge})")
        _telemetry.value = VmTelemetry(
            state = VmRunState.STARTING,
            activeVmId = profile.id,
            activeVmName = profile.name,
            activeTier = profile.tier,
            activeGpuBackend = profile.gpuBackend
        )

        val resolvedGuestArch = QemuArgBuilder.resolveGuestArch(profile)
        val runtimeStatus = FirmwareManager.inspectRuntime(context, resolvedGuestArch)
        val firmware = FirmwareManager.prepareForVm(context, profile.id, resolvedGuestArch).getOrElse { err ->
            failWithError(err.message ?: "Firmware/runtime preparation failed for ${resolvedGuestArch.label}.")
            return@withContext Result.failure(err)
        }

        val socketFile = FirmwareManager.qmpSocketFile(context, profile.id)
        if (socketFile.exists()) socketFile.delete()

        val vncSocketFile = FirmwareManager.vncSocketFile(context, profile.id)
        if (vncSocketFile.exists()) vncSocketFile.delete()

        val audioFifoFile = FirmwareManager.audioFifoFile(context, profile.id)
        var audioBackendLabel = "Off"
        val audioActive = if (profile.enableGuestAudio && runtimeStatus.hasVirtioSound) {
            val started = NativeBridge.safeAudioStart(
                audioFifoFile.absolutePath,
                profile.audioBufferProfile.burstMultiplier
            )
            audioBackendLabel = NativeBridge.safeAudioGetBackend()
            if (started) {
                logBuffer.append(BootLogLevel.INFO, "audio", "Guest audio ready via $audioBackendLabel (virtio-sound-pci -> FIFO)")
            } else {
                logBuffer.append(BootLogLevel.WARN, "audio", "AAudio unavailable ($audioBackendLabel); continuing without guest audio.")
            }
            started
        } else {
            false
        }

        val sourceFds = mutableListOf<Int>()
        val targetFds = mutableListOf<Int>()
        var isoFdPath: String? = null
        var driversFdPath: String? = null

        if (isoFileDescriptor != null && isoFileDescriptor >= 0) {
            sourceFds += isoFileDescriptor
            targetFds += QemuArgBuilder.DEFAULT_ISO_FD_SLOT
            isoFdPath = "/proc/self/fd/${QemuArgBuilder.DEFAULT_ISO_FD_SLOT}"
        }
        if (driversIsoFileDescriptor != null && driversIsoFileDescriptor >= 0) {
            sourceFds += driversIsoFileDescriptor
            targetFds += QemuArgBuilder.DEFAULT_DRIVERS_ISO_FD_SLOT
            driversFdPath = "/proc/self/fd/${QemuArgBuilder.DEFAULT_DRIVERS_ISO_FD_SLOT}"
        }

        val hasKvmAccess = NativeBridge.safeProbeKvm() >= 12
        val hostCores = NativeBridge.safeGetCpuTopology().getOrElse(0) { 2 }.coerceAtLeast(1)

        val romFile = File(firmware.dataDir, FirmwareManager.VIRTIO_ROM_ASSET_NAME)
        val hostAbi = android.os.Build.SUPPORTED_ABIS.firstOrNull().orEmpty().ifBlank { "arm64-v8a" }
        val launchConfig = QemuLaunchConfig(
            profile = profile,
            qemuBinaryPath = firmware.qemuBinary.absolutePath,
            efiCodePath = firmware.efiCodeFile.absolutePath,
            efiVarsPath = firmware.efiVarsFile.absolutePath,
            qmpSocketPath = socketFile.absolutePath,
            hostAbi = hostAbi,
            guestArch = resolvedGuestArch,
            ovmfCodePath = firmware.ovmfCodeFile?.absolutePath,
            ovmfVarsPath = firmware.ovmfVarsFile?.absolutePath,
            qemuDataDir = firmware.dataDir.absolutePath,
            virtioNetRomfile = if (romFile.exists() && romFile.length() > 0L) FirmwareManager.VIRTIO_ROM_ASSET_NAME else "",
            vncSocketPath = vncSocketFile.absolutePath,
            audioFifoPath = if (audioActive) audioFifoFile.absolutePath else null,
            tpmSocketPath = FirmwareManager.tpmSocketFile(context, profile.id).absolutePath,
            incomingSnapshotPath = incomingSnapshotPath,
            isoFdPath = isoFdPath,
            driversIsoFdPath = driversFdPath,
            hasKvmAccess = hasKvmAccess,
            hasVirglSupport = runtimeStatus.hasVirglSupport,
            hasVenusSupport = runtimeStatus.hasVenusSupport,
            hasDrmRenderNode = runtimeStatus.drmRenderNodePresent,
            hasVirtioSound = runtimeStatus.hasVirtioSound,
            hasSwtpmBinary = runtimeStatus.hasSwtpmBinary,
            hostTotalCores = hostCores
        )

        val displayPlan = QemuArgBuilder.resolveDisplayPlan(launchConfig)
        displayPlan.fallbackReason?.let { reason ->
            logBuffer.append(BootLogLevel.WARN, "gpu", reason)
        }
        val tpmPlan = QemuArgBuilder.resolveTpmPlan(launchConfig)
        tpmPlan.warningReason?.let { reason ->
            logBuffer.append(BootLogLevel.WARN, "tpm", reason)
        }
        if (profile.enableSecureBoot) {
            logBuffer.append(
                BootLogLevel.INFO,
                "uefi",
                "Secure Boot preset enabled; note stock Termux EDK2 ships unsigned/default keys unless Secure Boot VARS are provisioned."
            )
        }
        incomingSnapshotPath?.let { snap ->
            logBuffer.append(BootLogLevel.INFO, "snapshot", "Restoring snapshot via -incoming file:$snap")
        }

        val argv = QemuArgBuilder.build(launchConfig).getOrElse { err ->
            NativeBridge.safeAudioStop()
            failWithError(err.message ?: "Invalid QEMU arguments.")
            return@withContext Result.failure(err)
        }

        logBuffer.append(BootLogLevel.CMD, "argv", QemuArgBuilder.formatCommandLine(argv))
        logBuffer.append(
            BootLogLevel.INFO,
            "efi",
            "CODE=${firmware.efiCodeFile.name} (${firmware.efiCodeFile.length() / (1024 * 1024)} MiB RO) | VARS=${firmware.efiVarsFile.name} (RW)"
        )

        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val envp = arrayOf(
            "LD_LIBRARY_PATH=$nativeLibDir",
            "TMPDIR=${context.cacheDir.absolutePath}",
            "HOME=${context.filesDir.absolutePath}",
            "PATH=$nativeLibDir:/system/bin"
        )

        var launchRes = NativeBridge.safeLaunchWithFds(
            argv = argv.toTypedArray(),
            envp = envp,
            workDir = context.filesDir.absolutePath,
            sourceFds = sourceFds.toIntArray(),
            targetFds = targetFds.toIntArray()
        )
        var pid = launchRes.getOrElse(0) { -1 }
        var readFd = launchRes.getOrElse(1) { -1 }
        var launchErr = launchRes.getOrElse(2) { 0 }

        // Check for immediate execve failure or kernel loader SIGSEGV/ENOEXEC; fall back to linker64.
        var needLinkerFallback = (pid <= 0 || readFd < 0)
        if (!needLinkerFallback && pid > 0) {
            delay(150L)
            val earlyExit = NativeBridge.safeWaitPid(pid, noHang = true)
            if (earlyExit == 139 || earlyExit == 126 || earlyExit == 127) {
                logBuffer.append(
                    BootLogLevel.WARN,
                    "engine",
                    "Direct execve exited early (code=$earlyExit); retrying via /system/bin/linker64."
                )
                runCatching { ParcelFileDescriptor.adoptFd(readFd).close() }
                needLinkerFallback = true
            }
        }

        if (needLinkerFallback) {
            val linkerArgv = (listOf("/system/bin/linker64") + argv).toTypedArray()
            launchRes = NativeBridge.safeLaunchWithFds(
                argv = linkerArgv,
                envp = envp,
                workDir = context.filesDir.absolutePath,
                sourceFds = sourceFds.toIntArray(),
                targetFds = targetFds.toIntArray()
            )
            pid = launchRes.getOrElse(0) { -1 }
            readFd = launchRes.getOrElse(1) { -1 }
            launchErr = launchRes.getOrElse(2) { 0 }
            if (pid > 0 && readFd >= 0) {
                logBuffer.append(BootLogLevel.INFO, "engine", "Launched QEMU via /system/bin/linker64 fallback (pid=$pid).")
            }
        }

        if (pid <= 0 || readFd < 0) {
            NativeBridge.safeAudioStop()
            val msg = "Failed to spawn QEMU (errno=$launchErr). Verify libaethervm_native.so and $nativeLibDir/${FirmwareManager.QEMU_BINARY_NAME}."
            failWithError(msg)
            return@withContext Result.failure(IllegalStateException(msg))
        }

        childPid.set(pid)
        outputPipeFd.set(readFd)
        activeProfile = profile
        startTimeMs = System.currentTimeMillis()
        qmpClient = QmpClient(socketFile.absolutePath, logBuffer)

        _telemetry.update {
            it.copy(
                activeGpuBackend = displayPlan.effectiveBackend,
                renderFallbackReason = displayPlan.fallbackReason,
                audioBackendLabel = audioBackendLabel
            )
        }

        // Start real native RFB 3.8 display receiver immediately (auto-connects once QEMU binds)
        NativeBridge.safeDisplayStart(vncSocketFile.absolutePath)

        startLogReader(readFd)
        startProcessMonitor(pid)
        startUptimeTicker(pid, hostCores)

        val qmpReady = qmpClient?.waitForReady(timeoutMs = 8000L)
        if (qmpReady?.isSuccess == true && childPid.get() == pid) {
            _telemetry.update { it.copy(state = VmRunState.RUNNING, lastError = null) }
            logBuffer.append(BootLogLevel.INFO, "engine", "QEMU pid=$pid running with QMP ready.")
            Result.success(Unit)
        } else if (childPid.get() != pid) {
            val msg = "QEMU exited during boot. Inspect Serial / Boot Logs for details."
            failWithError(msg)
            Result.failure(IllegalStateException(msg))
        } else {
            // QEMU process is alive, QMP socket still warming up under heavy TCG boot
            _telemetry.update { it.copy(state = VmRunState.RUNNING) }
            logBuffer.append(
                BootLogLevel.WARN,
                "qmp",
                "QMP socket not ready yet (${qmpReady?.exceptionOrNull()?.message}). Process pid=$pid is alive."
            )
            Result.success(Unit)
        }
    }

    override suspend fun pause(): Result<Unit> = withContext(Dispatchers.IO) {
        val client = qmpClient ?: return@withContext Result.failure(
            IllegalStateException("No active VM to pause.")
        )
        client.pause().map {
            _telemetry.update {
                it.copy(
                    state = VmRunState.PAUSED,
                    hostRenderFps = 0f,
                    guestCommitFps = 0f,
                    frameTimeMs = 0f,
                    frameJitterMs = 0f
                )
            }
            logBuffer.append(BootLogLevel.INFO, "engine", "VM paused via QMP.")
            Unit
        }.onFailure { err ->
            logBuffer.append(BootLogLevel.ERROR, "qmp", "Pause failed: ${err.message}")
        }
    }

    override suspend fun resume(): Result<Unit> = withContext(Dispatchers.IO) {
        val client = qmpClient ?: return@withContext Result.failure(
            IllegalStateException("No active VM to resume.")
        )
        client.resume().map {
            _telemetry.update { it.copy(state = VmRunState.RUNNING) }
            logBuffer.append(BootLogLevel.INFO, "engine", "VM resumed via QMP.")
            Unit
        }.onFailure { err ->
            logBuffer.append(BootLogLevel.ERROR, "qmp", "Resume failed: ${err.message}")
        }
    }

    override suspend fun saveState(snapshotName: String): Result<Unit> = withContext(Dispatchers.IO) {
        val client = qmpClient ?: return@withContext Result.failure(
            IllegalStateException("No active VM to snapshot.")
        )
        val profile = activeProfile ?: return@withContext Result.failure(
            IllegalStateException("Active VM profile missing.")
        )
        val previousState = _telemetry.value.state
        _telemetry.update { it.copy(state = VmRunState.SAVING) }

        val target = File(
            FirmwareManager.snapshotsDir(context),
            "${profile.id}-${snapshotName}.vmstate"
        )
        logBuffer.append(BootLogLevel.INFO, "snapshot", "Saving VM state to ${target.name}…")

        client.saveStateToFile(target).map {
            _telemetry.update {
                it.copy(
                    state = previousState,
                    lastSnapshotPath = target.absolutePath
                )
            }
            logBuffer.append(BootLogLevel.INFO, "snapshot", "Save state triggered: ${target.absolutePath}")
            Unit
        }.onFailure { err ->
            _telemetry.update { it.copy(state = previousState) }
            logBuffer.append(BootLogLevel.ERROR, "snapshot", "Save state failed: ${err.message}")
        }
    }

    override suspend fun stop(force: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        val pid = childPid.get()
        if (pid <= 0) {
            cleanupResources()
            _telemetry.update { it.copy(state = VmRunState.STOPPED, uptimeSec = 0L) }
            return@withContext Result.success(Unit)
        }

        logBuffer.append(
            BootLogLevel.INFO,
            "engine",
            if (force) "Force-stopping QEMU pid=$pid…" else "Sending ACPI powerdown to pid=$pid…"
        )

        if (!force) {
            qmpClient?.systemPowerdown()
            delay(1500L)
        } else {
            qmpClient?.quit()
            delay(400L)
        }

        if (NativeBridge.safeWaitPid(pid, noHang = true) == -1) {
            NativeBridge.safeSendSignal(pid, OsConstants.SIGTERM)
            var waited = 0
            while (waited < 1500 && NativeBridge.safeWaitPid(pid, noHang = true) == -1) {
                delay(150L)
                waited += 150
            }
            if (NativeBridge.safeWaitPid(pid, noHang = true) == -1) {
                NativeBridge.safeSendSignal(pid, OsConstants.SIGKILL)
                NativeBridge.safeWaitPid(pid, noHang = false)
            }
        }

        cleanupResources()
        _telemetry.update {
            it.copy(
                state = VmRunState.STOPPED,
                uptimeSec = 0L,
                hostRenderFps = 0f,
                guestCommitFps = 0f,
                frameTimeMs = 0f,
                frameJitterMs = 0f,
                hostCpuPercent = 0f,
                guestRamUsedMb = 0L,
                wakeLockHeld = false,
                wifiLockHeld = false
            )
        }
        logBuffer.append(BootLogLevel.INFO, "engine", "VM stopped cleanly.")
        Result.success(Unit)
    }

    override fun attachSurface(surface: Surface?, width: Int, height: Int, refreshRateHz: Float) {
        attachedSurface = surface
        NativeBridge.safeDisplayAttachSurface(surface, width, height)
    }

    override fun setAudioMuted(muted: Boolean) {
        NativeBridge.safeAudioSetMuted(muted)
        _telemetry.update { it.copy(audioMuted = muted) }
        logBuffer.append(BootLogLevel.INFO, "audio", if (muted) "Audio muted." else "Audio unmuted.")
    }

    fun updateLockState(wakeLockHeld: Boolean, wifiLockHeld: Boolean) {
        _telemetry.update { it.copy(wakeLockHeld = wakeLockHeld, wifiLockHeld = wifiLockHeld) }
    }

    private fun startLogReader(fdInt: Int) {
        readerJob?.cancel()
        readerJob = engineScope.launch {
            val pfd = ParcelFileDescriptor.adoptFd(fdInt)
            try {
                BufferedReader(InputStreamReader(ParcelFileDescriptor.AutoCloseInputStream(pfd))).use { reader ->
                    while (isActive) {
                        val line = reader.readLine() ?: break
                        val level = classifyOutputLine(line)
                        logBuffer.append(level, "qemu", line)
                        if (level == BootLogLevel.SERIAL) {
                            _telemetry.update {
                                it.copy(
                                    serialLogCount = logBuffer.serialLineCount(),
                                    lastSerialLine = line.trim().take(120)
                                )
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
                // Pipe closed on QEMU shutdown
            } finally {
                // AutoCloseInputStream.use() already closed pfd; clear atomically to prevent double-close.
                outputPipeFd.compareAndSet(fdInt, -1)
            }
        }
    }

    private fun startProcessMonitor(pid: Int) {
        monitorJob?.cancel()
        monitorJob = engineScope.launch {
            while (isActive && childPid.get() == pid) {
                val exit = NativeBridge.safeWaitPid(pid, noHang = true)
                if (exit != -1) {
                    logBuffer.append(
                        if (exit == 0) BootLogLevel.INFO else BootLogLevel.ERROR,
                        "proc",
                        "QEMU pid=$pid exited with code $exit"
                    )
                    cleanupResources()
                    _telemetry.update {
                        it.copy(
                            state = if (exit == 0) VmRunState.STOPPED else VmRunState.ERROR,
                            uptimeSec = 0L,
                            hostRenderFps = 0f,
                            guestCommitFps = 0f,
                            frameTimeMs = 0f,
                            frameJitterMs = 0f,
                            hostCpuPercent = 0f,
                            guestRamUsedMb = 0L,
                            lastError = if (exit == 0) null else "QEMU exited with code $exit"
                        )
                    }
                    break
                }
                delay(500L)
            }
        }
    }

    private fun startUptimeTicker(pid: Int, hostCores: Int) {
        uptimeJob?.cancel()
        processTelemetry.reset()
        uptimeJob = engineScope.launch {
            while (isActive && childPid.get() == pid) {
                val elapsed = ((System.currentTimeMillis() - startTimeMs) / 1000L).coerceAtLeast(0L)
                val stats = NativeBridge.safeDisplayGetStats()
                val rawHostFps = stats.getOrElse(0) { 0f }
                val guestFps = stats.getOrElse(1) { 0f }
                val gw = stats.getOrElse(2) { 0f }.toInt()
                val gh = stats.getOrElse(3) { 0f }.toInt()
                val modeInt = stats.getOrElse(4) { 0f }.toInt()
                val rawFrameMs = stats.getOrElse(5) { 0f }
                val rawJitterMs = stats.getOrElse(6) { 0f }
                val displayMode = when (modeInt) {
                    1 -> DisplayBackendMode.GLES3_VIRGL
                    2 -> DisplayBackendMode.SOFTWARE_BLIT
                    else -> DisplayBackendMode.DISCONNECTED
                }
                val fallbackMsg = NativeBridge.safeDisplayGetFallbackReason().ifBlank { null }

                if (childPid.get() != pid) break
                val procSample = processTelemetry.sample(pid, hostCores)

                _telemetry.update {
                    if (childPid.get() != pid ||
                        it.state == VmRunState.STOPPED ||
                        it.state == VmRunState.ERROR
                    ) {
                        it
                    } else {
                        val isRenderingActive =
                            displayMode != DisplayBackendMode.DISCONNECTED && it.state != VmRunState.PAUSED
                        it.copy(
                            uptimeSec = elapsed,
                            hostRenderFps = if (isRenderingActive) rawHostFps else 0f,
                            guestCommitFps = if (it.state == VmRunState.PAUSED) 0f else guestFps,
                            frameTimeMs = if (isRenderingActive) rawFrameMs else 0f,
                            frameJitterMs = if (isRenderingActive) rawJitterMs else 0f,
                            hostCpuPercent = procSample.cpuPercent,
                            guestRamUsedMb = procSample.rssMb,
                            guestWidth = gw,
                            guestHeight = gh,
                            displayBackend = displayMode,
                            renderFallbackReason = fallbackMsg ?: it.renderFallbackReason,
                            serialLogCount = logBuffer.serialLineCount(),
                            lastSerialLine = logBuffer.latestSerialLine()?.take(120)
                        )
                    }
                }
                delay(500L)
            }
        }
    }

    private fun failWithError(message: String) {
        logBuffer.append(BootLogLevel.ERROR, "engine", message)
        cleanupResources()
        _telemetry.update {
            it.copy(
                state = VmRunState.ERROR,
                lastError = message,
                uptimeSec = 0L
            )
        }
    }

    private fun cleanupResources() {
        val pidToClear = childPid.getAndSet(-1)
        qmpClient = null
        uptimeJob?.cancel()
        monitorJob?.cancel()
        processTelemetry.reset()
        NativeBridge.safeDisplayStop()
        NativeBridge.safeAudioStop()
        activeProfile?.let { profile ->
            runCatching { FirmwareManager.qmpSocketFile(context, profile.id).delete() }
            runCatching { FirmwareManager.vncSocketFile(context, profile.id).delete() }
            runCatching { FirmwareManager.audioFifoFile(context, profile.id).delete() }
        }
        val fdToClose = outputPipeFd.getAndSet(-1)
        if (fdToClose >= 0) {
            runCatching { ParcelFileDescriptor.adoptFd(fdToClose).close() }
        }
        if (pidToClear > 0) {
            runCatching { NativeBridge.safeWaitPid(pidToClear, noHang = true) }
        }
    }

    private fun classifyOutputLine(line: String): BootLogLevel {
        val lower = line.lowercase()
        return when {
            lower.contains("error") || lower.contains("failed") || lower.contains("cannot ") ||
                lower.contains("assertion") || lower.contains("panic") || lower.contains("not found") ->
                BootLogLevel.ERROR
            lower.contains("warning") || lower.contains("warn:") -> BootLogLevel.WARN
            else -> BootLogLevel.SERIAL
        }
    }
}
