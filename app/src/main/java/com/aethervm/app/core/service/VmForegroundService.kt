package com.aethervm.app.core.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import com.aethervm.app.core.model.BootLogLevel
import com.aethervm.app.core.model.VmProfile
import com.aethervm.app.core.model.VmRunState
import com.aethervm.app.core.storage.SafIsoPicker
import com.aethervm.app.core.storage.VmRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Persistent foreground service hosting the running QEMU ARM64 VM session.
 * Holds a partial WakeLock, optional WifiLock, AudioFocus controller, SAF media FDs,
 * and rich notification controls (Return, Pause/Resume, Save State, Force Stop).
 */
class VmForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var telemetryJob: Job? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private lateinit var audioController: VmAudioController

    private var activeIsoPfd: ParcelFileDescriptor? = null
    private var activeDriversPfd: ParcelFileDescriptor? = null

    override fun onCreate() {
        super.onCreate()
        audioController = VmAudioController(this)
        VmNotificationHelper.ensureChannel(this)
        observeTelemetry()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: return START_NOT_STICKY
        when (action) {
            ACTION_START_VM -> {
                val vmId = intent.getStringExtra(EXTRA_VM_ID)
                val snapshotPath = intent.getStringExtra(EXTRA_SNAPSHOT_PATH)
                val profile = VmRepository(this).loadAll().firstOrNull { it.id == vmId }
                if (profile == null) {
                    VmSessionManager.logBuffer(this).append(
                        BootLogLevel.ERROR,
                        "service",
                        "Cannot start VM: profile $vmId not found."
                    )
                    stopSelf()
                    return START_NOT_STICKY
                }
                startVmSession(profile, snapshotPath)
            }
            ACTION_PAUSE -> serviceScope.launch {
                VmSessionManager.engine(this@VmForegroundService).pause()
            }
            ACTION_RESUME -> serviceScope.launch {
                VmSessionManager.engine(this@VmForegroundService).resume()
            }
            ACTION_SAVE_STATE -> serviceScope.launch {
                val tag = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                VmSessionManager.engine(this@VmForegroundService).saveState(tag)
            }
            ACTION_TOGGLE_MUTE -> {
                val nextMuted = !audioController.isMuted
                audioController.setMuted(nextMuted)
                VmSessionManager.engine(this).setAudioMuted(nextMuted)
            }
            ACTION_STOP_GRACEFUL -> serviceScope.launch {
                VmSessionManager.engine(this@VmForegroundService).stop(force = false)
                shutdownSession()
            }
            ACTION_FORCE_STOP -> serviceScope.launch {
                VmSessionManager.engine(this@VmForegroundService).stop(force = true)
                shutdownSession()
            }
        }
        return START_NOT_STICKY
    }

    private fun startVmSession(profile: VmProfile, incomingSnapshotPath: String? = null) {
        val engine = VmSessionManager.engine(this)
        val logBuffer = VmSessionManager.logBuffer(this)
        VmSessionManager.setActiveProfile(profile)

        acquireLocks(profile)
        if (profile.enableBackgroundAudio) {
            audioController.requestBackgroundFocus()
        }

        val initialTelemetry = engine.telemetry.value.copy(
            state = VmRunState.STARTING,
            activeVmId = profile.id,
            activeVmName = profile.name,
            activeTier = profile.tier,
            wakeLockHeld = wakeLock?.isHeld == true,
            wifiLockHeld = wifiLock?.isHeld == true
        )
        startForegroundCompat(initialTelemetry)

        serviceScope.launch(Dispatchers.IO) {
            closeMediaFds()

            val isoFd = profile.isoUri?.let { uriStr ->
                SafIsoPicker.openReadOnlyFd(this@VmForegroundService, Uri.parse(uriStr))?.also {
                    activeIsoPfd = it
                }?.fd
            }
            if (profile.isoUri != null && isoFd == null) {
                logBuffer.append(
                    BootLogLevel.WARN,
                    "saf",
                    "Could not open ISO URI (permission may have expired). Continuing without cd0."
                )
            }

            val driversFd = profile.driversIsoUri?.let { uriStr ->
                SafIsoPicker.openReadOnlyFd(this@VmForegroundService, Uri.parse(uriStr))?.also {
                    activeDriversPfd = it
                }?.fd
            }

            val result = engine.start(
                profile = profile,
                isoFileDescriptor = isoFd,
                driversIsoFileDescriptor = driversFd,
                incomingSnapshotPath = incomingSnapshotPath
            )
            if (result.isFailure) {
                logBuffer.append(
                    BootLogLevel.ERROR,
                    "service",
                    result.exceptionOrNull()?.message ?: "VM start failed."
                )
                releaseLocks()
                audioController.abandonFocus()
                closeMediaFds()
                // Keep notification updated briefly with error state, then detach foreground
                ServiceCompat.stopForeground(this@VmForegroundService, ServiceCompat.STOP_FOREGROUND_DETACH)
                VmNotificationHelper.update(this@VmForegroundService, engine.telemetry.value)
            }
        }
    }

    private fun startForegroundCompat(telemetry: com.aethervm.app.core.model.VmTelemetry) {
        val notification = VmNotificationHelper.build(this, telemetry)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                VmNotificationHelper.NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(VmNotificationHelper.NOTIFICATION_ID, notification)
        }
    }

    private fun observeTelemetry() {
        telemetryJob?.cancel()
        telemetryJob = serviceScope.launch {
            VmSessionManager.telemetry(this@VmForegroundService).collect { telemetry ->
                if (telemetry.activeVmId != null) {
                    VmNotificationHelper.update(this@VmForegroundService, telemetry)
                }
                if (telemetry.state == VmRunState.STOPPED) {
                    releaseLocks()
                    audioController.abandonFocus()
                    closeMediaFds()
                }
            }
        }
    }

    private fun acquireLocks(profile: VmProfile) {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (wakeLock == null) {
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "AetherVM:VmSessionWakeLock"
            ).apply { setReferenceCounted(false) }
        }
        if (wakeLock?.isHeld == false) {
            wakeLock?.acquire(12 * 60 * 60 * 1000L) // Safety cap: 12 hours
        }

        if (profile.keepWifiAwake) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            if (wifiLock == null) {
                @Suppress("DEPRECATION")
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "AetherVM:VmWifiLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) {
                runCatching { wifiLock?.acquire() }
            }
        }

        VmSessionManager.engine(this).updateLockState(
            wakeLockHeld = wakeLock?.isHeld == true,
            wifiLockHeld = wifiLock?.isHeld == true
        )
    }

    private fun releaseLocks() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        VmSessionManager.engine(this).updateLockState(
            wakeLockHeld = false,
            wifiLockHeld = false
        )
    }

    private fun closeMediaFds() {
        runCatching { activeIsoPfd?.close() }
        activeIsoPfd = null
        runCatching { activeDriversPfd?.close() }
        activeDriversPfd = null
    }

    private fun shutdownSession() {
        releaseLocks()
        audioController.abandonFocus()
        closeMediaFds()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        telemetryJob?.cancel()
        releaseLocks()
        audioController.abandonFocus()
        closeMediaFds()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START_VM = "com.aethervm.app.action.START_VM"
        const val ACTION_PAUSE = "com.aethervm.app.action.PAUSE_VM"
        const val ACTION_RESUME = "com.aethervm.app.action.RESUME_VM"
        const val ACTION_SAVE_STATE = "com.aethervm.app.action.SAVE_STATE"
        const val ACTION_TOGGLE_MUTE = "com.aethervm.app.action.TOGGLE_MUTE"
        const val ACTION_STOP_GRACEFUL = "com.aethervm.app.action.STOP_GRACEFUL"
        const val ACTION_FORCE_STOP = "com.aethervm.app.action.FORCE_STOP"
        const val EXTRA_VM_ID = "com.aethervm.app.extra.VM_ID"
        const val EXTRA_SNAPSHOT_PATH = "com.aethervm.app.extra.SNAPSHOT_PATH"

        fun startVm(context: Context, vmId: String, snapshotPath: String? = null) {
            val intent = Intent(context, VmForegroundService::class.java).apply {
                action = ACTION_START_VM
                putExtra(EXTRA_VM_ID, vmId)
                if (!snapshotPath.isNullOrBlank()) {
                    putExtra(EXTRA_SNAPSHOT_PATH, snapshotPath)
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun sendAction(context: Context, action: String) {
            val intent = Intent(context, VmForegroundService::class.java).apply {
                this.action = action
            }
            context.startService(intent)
        }
    }
}
