package com.aethervm.app.core.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.aethervm.app.MainActivity
import com.aethervm.app.R
import com.aethervm.app.core.model.VmRunState
import com.aethervm.app.core.model.VmTelemetry

/**
 * Builds the persistent foreground notification with live VM controls:
 *  - Return to VM
 *  - Pause / Resume
 *  - Save State
 *  - Force Stop
 */
object VmNotificationHelper {

    const val CHANNEL_ID = "aethervm_session"
    const val NOTIFICATION_ID = 2042
    const val EXTRA_OPEN_SESSION = "com.aethervm.app.extra.OPEN_SESSION"

    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val existing = nm.getNotificationChannel(CHANNEL_ID)
        if (existing != null) return

        val channel = NotificationChannel(
            CHANNEL_ID,
            "Active VM Session",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Persistent notification and controls for running AetherVM instances."
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(channel)
    }

    fun build(context: Context, telemetry: VmTelemetry): Notification {
        ensureChannel(context)

        val vmName = telemetry.activeVmName ?: "AetherVM"
        val stateLabel = when (telemetry.state) {
            VmRunState.STARTING -> "Booting UEFI…"
            VmRunState.RUNNING -> "Running • ${formatUptime(telemetry.uptimeSec)}"
            VmRunState.PAUSED -> "Paused"
            VmRunState.SAVING -> "Saving State…"
            VmRunState.ERROR -> telemetry.lastError?.take(60) ?: "Error"
            VmRunState.STOPPED -> "Stopped"
        }

        val lockBadges = buildList {
            if (telemetry.wakeLockHeld) add("WakeLock")
            if (telemetry.wifiLockHeld) add("WifiLock")
            if (telemetry.audioMuted) add("Muted")
        }.joinToString(" • ")

        val contentText = if (lockBadges.isNotEmpty()) "$stateLabel  •  $lockBadges" else stateLabel

        val returnIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_SESSION, true)
        }
        val returnPending = PendingIntent.getActivity(
            context,
            1,
            returnIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val isPaused = telemetry.state == VmRunState.PAUSED
        val toggleAction = if (isPaused) {
            VmForegroundService.ACTION_RESUME
        } else {
            VmForegroundService.ACTION_PAUSE
        }
        val toggleLabel = if (isPaused) "Resume" else "Pause"

        val togglePending = serviceActionPending(context, 2, toggleAction)
        val savePending = serviceActionPending(context, 3, VmForegroundService.ACTION_SAVE_STATE)
        val stopPending = serviceActionPending(context, 4, VmForegroundService.ACTION_FORCE_STOP)

        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_vm_notification)
            .setContentTitle(vmName)
            .setContentText(contentText)
            .setSubText(telemetry.activeTier?.badge ?: "QEMU")
            .setContentIntent(returnPending)
            .setOngoing(telemetry.state != VmRunState.STOPPED && telemetry.state != VmRunState.ERROR)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, "Return", returnPending)
            .addAction(0, toggleLabel, togglePending)
            .addAction(0, "Save State", savePending)
            .addAction(0, "Force Stop", stopPending)
            .build()
    }

    fun update(context: Context, telemetry: VmTelemetry) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, build(context, telemetry))
    }

    private fun serviceActionPending(
        context: Context,
        requestCode: Int,
        action: String
    ): PendingIntent {
        val intent = Intent(context, VmForegroundService::class.java).apply {
            this.action = action
        }
        return PendingIntent.getService(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun formatUptime(totalSec: Long): String {
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }
}
