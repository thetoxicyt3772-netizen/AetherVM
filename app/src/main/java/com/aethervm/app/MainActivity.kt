package com.aethervm.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.aethervm.app.core.display.PipController
import com.aethervm.app.core.display.SystemBarsController
import com.aethervm.app.core.engine.EngineDetector
import com.aethervm.app.core.engine.FirmwareManager
import com.aethervm.app.core.engine.QemuArgBuilder
import com.aethervm.app.core.engine.QemuLaunchConfig
import com.aethervm.app.core.model.AspectRatioPreset
import com.aethervm.app.core.model.BootLogLevel
import com.aethervm.app.core.model.BootOrder
import com.aethervm.app.core.model.CutoutMode
import com.aethervm.app.core.model.DiskFormat
import com.aethervm.app.core.model.OsPreset
import com.aethervm.app.core.model.VmProfile
import com.aethervm.app.core.model.VmRunState
import com.aethervm.app.core.service.VmForegroundService
import com.aethervm.app.core.service.VmNotificationHelper
import com.aethervm.app.core.service.VmSessionManager
import com.aethervm.app.core.storage.SparseDiskManager
import com.aethervm.app.ui.catalog.CatalogScreen
import com.aethervm.app.ui.console.BootLogScreen
import com.aethervm.app.ui.console.VmPipView
import com.aethervm.app.ui.console.VmSessionScreen
import com.aethervm.app.ui.dashboard.DashboardScreen
import com.aethervm.app.ui.theme.AetherTheme
import com.aethervm.app.ui.wizard.IsoWizardSheet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class AppScreen {
    DASHBOARD,
    CATALOG,
    SESSION,
    LOGS
}

class MainActivity : ComponentActivity() {

    private var inPipModeState = mutableStateOf(false)
    private var currentScreenState = mutableStateOf(AppScreen.DASHBOARD)
    private var pendingBootProfile: VmProfile? = null

    private val notificationPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
            // Start VM regardless of notification grant; Android still runs FGS cleanly.
            pendingBootProfile?.let { profile ->
                pendingBootProfile = null
                launchVmService(profile)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val repository = (application as AetherApp).vmRepository
        SystemBarsController.applyCutoutMode(this, CutoutMode.FILL_CUTOUT)
        SystemBarsController.applyImmersiveMode(this, hideBars = false)
        handleIncomingIntent(intent)

        setContent {
            AetherTheme {
                val scope = rememberCoroutineScope()
                val telemetry by VmSessionManager.telemetry(this).collectAsState()
                val logs by VmSessionManager.logs(this).collectAsState()
                val activeProfile by VmSessionManager.activeProfile.collectAsState()
                val inPip by inPipModeState
                val currentScreen by currentScreenState

                var capabilities by remember { mutableStateOf(EngineDetector.detect(this)) }
                var runtimeStatus by remember { mutableStateOf(FirmwareManager.inspectRuntime(this)) }
                var freeStorageMb by remember {
                    mutableLongStateOf(SparseDiskManager.availableStorageMb(this))
                }
                var profiles by remember { mutableStateOf(repository.loadAll()) }
                var cutoutMode by remember { mutableStateOf(CutoutMode.FILL_CUTOUT) }
                var showWizard by remember { mutableStateOf(false) }
                var statusMessage by remember { mutableStateOf<String?>(null) }

                LaunchedEffect(cutoutMode, inPip) {
                    if (!inPip) {
                        SystemBarsController.applyCutoutMode(this@MainActivity, cutoutMode)
                    }
                }

                LaunchedEffect(telemetry.state, activeProfile?.aspectRatio) {
                    PipController.updateAutoEnter(
                        activity = this@MainActivity,
                        aspectRatio = activeProfile?.aspectRatio ?: AspectRatioPreset.RATIO_16_9,
                        state = telemetry.state
                    )
                }

                if (inPip) {
                    VmPipView(
                        telemetry = telemetry,
                        maxRefreshHz = capabilities.maxRefreshHz
                    )
                } else {
                    when (currentScreen) {
                        AppScreen.DASHBOARD -> DashboardScreen(
                            capabilities = capabilities,
                            runtimeStatus = runtimeStatus,
                            telemetry = telemetry,
                            freeStorageMb = freeStorageMb,
                            profiles = profiles,
                            activeCutoutMode = cutoutMode,
                            statusMessage = statusMessage,
                            onToggleCutout = {
                                cutoutMode = if (cutoutMode == CutoutMode.FILL_CUTOUT) {
                                    CutoutMode.SAFE_AREA
                                } else {
                                    CutoutMode.FILL_CUTOUT
                                }
                            },
                            onRefreshProbe = {
                                capabilities = EngineDetector.detect(this)
                                runtimeStatus = FirmwareManager.inspectRuntime(this)
                                freeStorageMb = SparseDiskManager.availableStorageMb(this)
                                statusMessage = "Hardware probe & runtime check refreshed."
                            },
                            onOpenWizard = { showWizard = true },
                            onOpenCatalog = { currentScreenState.value = AppScreen.CATALOG },
                            onOpenLogs = {
                                runtimeStatus = FirmwareManager.inspectRuntime(this)
                                currentScreenState.value = AppScreen.LOGS
                            },
                            onOpenSession = { currentScreenState.value = AppScreen.SESSION },
                            onBootRequested = { profile ->
                                val check = SparseDiskManager.runPreflightCheck(this, profile, capabilities)
                                if (!check.ok) {
                                    statusMessage = "Blocked: ${check.blockingReason}"
                                    return@DashboardScreen
                                }
                                if (!runtimeStatus.isReady) {
                                    statusMessage = runtimeStatus.missingReason
                                    VmSessionManager.logBuffer(this).append(
                                        BootLogLevel.ERROR,
                                        "preflight",
                                        runtimeStatus.missingReason ?: "QEMU runtime or EDK2 firmware missing."
                                    )
                                    currentScreenState.value = AppScreen.LOGS
                                    return@DashboardScreen
                                }
                                requestNotificationAndBoot(profile)
                            },
                            onCycleBootOrder = { target ->
                                val all = BootOrder.entries
                                val nextOrder = all[(all.indexOf(target.bootOrder) + 1) % all.size]
                                val updated = profiles.map {
                                    if (it.id == target.id) it.copy(bootOrder = nextOrder) else it
                                }
                                profiles = updated
                                repository.saveAll(updated)
                                statusMessage = "${target.name} boot order set to ${nextOrder.label}."
                            },
                            onInspectCommand = { profile ->
                                val config = QemuLaunchConfig(
                                    profile = profile,
                                    qemuBinaryPath = FirmwareManager.qemuBinaryFile(this).absolutePath,
                                    efiCodePath = "${FirmwareManager.firmwareDir(this).absolutePath}/QEMU_EFI.fd",
                                    efiVarsPath = FirmwareManager.varsFileForVm(this, profile.id).absolutePath,
                                    qmpSocketPath = FirmwareManager.qmpSocketFile(this, profile.id).absolutePath,
                                    vncSocketPath = FirmwareManager.vncSocketFile(this, profile.id).absolutePath,
                                    audioFifoPath = if (profile.enableGuestAudio) {
                                        FirmwareManager.audioFifoFile(this, profile.id).absolutePath
                                    } else null,
                                    isoFdPath = profile.isoUri?.let { "/proc/self/fd/${QemuArgBuilder.DEFAULT_ISO_FD_SLOT}" },
                                    driversIsoFdPath = profile.driversIsoUri?.let {
                                        "/proc/self/fd/${QemuArgBuilder.DEFAULT_DRIVERS_ISO_FD_SLOT}"
                                    },
                                    hasKvmAccess = capabilities.hasHardwareKvm,
                                    hasVirglSupport = runtimeStatus.hasVirglSupport,
                                    hasVenusSupport = runtimeStatus.hasVenusSupport,
                                    hasDrmRenderNode = runtimeStatus.drmRenderNodePresent,
                                    hasVirtioSound = runtimeStatus.hasVirtioSound,
                                    hostTotalCores = capabilities.totalCores
                                )
                                val logBuf = VmSessionManager.logBuffer(this)
                                QemuArgBuilder.build(config).onSuccess { args ->
                                    logBuf.append(
                                        BootLogLevel.CMD,
                                        "preview:${profile.name}",
                                        QemuArgBuilder.formatCommandLine(args)
                                    )
                                }.onFailure { err ->
                                    logBuf.append(
                                        BootLogLevel.ERROR,
                                        "preview:${profile.name}",
                                        err.message ?: "Invalid VM config."
                                    )
                                }
                                currentScreenState.value = AppScreen.LOGS
                            },
                            onCloneProfile = { source ->
                                val cloned = repository.cloneProfile(source)
                                val updated = listOf(cloned) + profiles
                                profiles = updated
                                repository.saveAll(updated)
                                statusMessage = "Cloned profile metadata for ${source.name}."
                            },
                            onDeleteProfile = { target ->
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                        SparseDiskManager.deleteDisk(target.diskPath)
                                        FirmwareManager.deleteVmArtifacts(this@MainActivity, target.id)
                                    }
                                    val updated = profiles.filterNot { it.id == target.id }
                                    profiles = updated
                                    repository.saveAll(updated)
                                    freeStorageMb = SparseDiskManager.availableStorageMb(this@MainActivity)
                                    statusMessage = "Deleted ${target.name}."
                                }
                            }
                        )

                        AppScreen.CATALOG -> CatalogScreen(
                            onBack = { currentScreenState.value = AppScreen.DASHBOARD },
                            onCreateVmFromIso = { image, localFile ->
                                val liveProfile = VmProfile(
                                    name = image.title,
                                    preset = OsPreset.LINUX_ARM64,
                                    tier = capabilities.recommendedTier,
                                    isoUri = "file://${localFile.absolutePath}",
                                    isoDisplayName = image.fileName,
                                    diskFormat = DiskFormat.DISKLESS,
                                    ramMb = 1024.coerceAtMost((capabilities.totalRamMb - 1024L).toInt().coerceAtLeast(512)),
                                    cpuCores = capabilities.perfCores.coerceIn(1, capabilities.totalCores)
                                )
                                val updated = listOf(liveProfile) + profiles
                                profiles = updated
                                repository.saveAll(updated)
                                statusMessage = "Added verified live VM: ${image.title}"
                                currentScreenState.value = AppScreen.DASHBOARD
                            }
                        )

                        AppScreen.SESSION -> {
                            val snapshots = remember(activeProfile?.id, telemetry.lastSnapshotPath) {
                                activeProfile?.let { FirmwareManager.listSnapshotsForVm(this, it.id) }.orEmpty()
                            }
                            VmSessionScreen(
                                profile = activeProfile,
                                telemetry = telemetry,
                                maxRefreshHz = capabilities.maxRefreshHz,
                                cutoutMode = cutoutMode,
                                snapshots = snapshots,
                                onBack = { currentScreenState.value = AppScreen.DASHBOARD },
                                onToggleCutout = {
                                    cutoutMode = if (cutoutMode == CutoutMode.FILL_CUTOUT) {
                                        CutoutMode.SAFE_AREA
                                    } else {
                                        CutoutMode.FILL_CUTOUT
                                    }
                                },
                                onTogglePause = {
                                    val action = if (telemetry.state == VmRunState.PAUSED) {
                                        VmForegroundService.ACTION_RESUME
                                    } else {
                                        VmForegroundService.ACTION_PAUSE
                                    }
                                    VmForegroundService.sendAction(this, action)
                                },
                                onSaveState = {
                                    VmForegroundService.sendAction(this, VmForegroundService.ACTION_SAVE_STATE)
                                },
                                onRestoreSnapshot = { snapshotFile ->
                                    activeProfile?.let { prof ->
                                        launchVmService(prof, snapshotPath = snapshotFile.absolutePath)
                                    }
                                },
                                onToggleMute = {
                                    VmForegroundService.sendAction(this, VmForegroundService.ACTION_TOGGLE_MUTE)
                                },
                                onEnterPip = {
                                    PipController.enterPip(
                                        activity = this,
                                        aspectRatio = activeProfile?.aspectRatio ?: AspectRatioPreset.RATIO_16_9,
                                        state = telemetry.state
                                    )
                                },
                                onOpenLogs = {
                                    runtimeStatus = FirmwareManager.inspectRuntime(this)
                                    currentScreenState.value = AppScreen.LOGS
                                },
                                onForceStop = {
                                    VmForegroundService.sendAction(this, VmForegroundService.ACTION_FORCE_STOP)
                                }
                            )
                        }

                        AppScreen.LOGS -> BootLogScreen(
                            logs = logs,
                            runtimeStatus = runtimeStatus,
                            onBack = {
                                currentScreenState.value = if (telemetry.state != VmRunState.STOPPED) {
                                    AppScreen.SESSION
                                } else {
                                    AppScreen.DASHBOARD
                                }
                            },
                            onClear = { VmSessionManager.logBuffer(this).clear() }
                        )
                    }
                }

                if (showWizard && !inPip) {
                    IsoWizardSheet(
                        capabilities = capabilities,
                        hasSwtpmBinary = runtimeStatus.hasSwtpmBinary,
                        onDismiss = { showWizard = false },
                        onCreateVm = { draft ->
                            val preflight = SparseDiskManager.runPreflightCheck(
                                this, draft, capabilities
                            )
                            if (!preflight.ok) {
                                statusMessage = "Cannot create VM: ${preflight.blockingReason}"
                                showWizard = false
                                return@IsoWizardSheet
                            }
                            scope.launch {
                                val diskResult = withContext(Dispatchers.IO) {
                                    SparseDiskManager.createSparseDisk(
                                        context = this@MainActivity,
                                        vmId = draft.id,
                                        format = draft.diskFormat,
                                        virtualSizeGb = draft.diskSizeGb
                                    )
                                }
                                diskResult.onSuccess { diskFile ->
                                    val saved: VmProfile = draft.copy(diskPath = diskFile?.absolutePath)
                                    val updated = listOf(saved) + profiles
                                    profiles = updated
                                    repository.saveAll(updated)
                                    freeStorageMb = SparseDiskManager.availableStorageMb(this@MainActivity)
                                    statusMessage = if (preflight.warnings.isNotEmpty()) {
                                        "Created ${saved.name}. Note: ${preflight.warnings.joinToString(" | ")}"
                                    } else {
                                        "Created ${saved.name} (${saved.diskFormat.label})."
                                    }
                                }.onFailure { err ->
                                    statusMessage = "Disk creation failed: ${err.message}"
                                }
                                showWizard = false
                            }
                        }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            val state = VmSessionManager.telemetry(this).value.state
            if (state == VmRunState.RUNNING || state == VmRunState.PAUSED || state == VmRunState.STARTING) {
                val ratio = VmSessionManager.activeProfile.value?.aspectRatio ?: AspectRatioPreset.RATIO_16_9
                PipController.enterPip(this, ratio, state)
            }
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPipModeState.value = isInPictureInPictureMode
        if (!isInPictureInPictureMode) {
            SystemBarsController.applyImmersiveMode(this, hideBars = false)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Re-assert window decor safely on orientation or split-screen transitions to avoid black frames.
        if (!inPipModeState.value) {
            SystemBarsController.applyImmersiveMode(this, hideBars = false)
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(VmNotificationHelper.EXTRA_OPEN_SESSION, false) == true) {
            currentScreenState.value = AppScreen.SESSION
        }
    }

    private fun requestNotificationAndBoot(profile: VmProfile) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                pendingBootProfile = profile
                notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        launchVmService(profile)
    }

    private fun launchVmService(profile: VmProfile, snapshotPath: String? = null) {
        VmSessionManager.setActiveProfile(profile)
        VmForegroundService.startVm(this, profile.id, snapshotPath = snapshotPath)
        currentScreenState.value = AppScreen.SESSION
    }
}
