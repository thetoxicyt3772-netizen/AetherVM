package com.aethervm.app.core.display

import android.app.Activity
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.util.Rational
import com.aethervm.app.core.model.AspectRatioPreset
import com.aethervm.app.core.model.VmRunState
import com.aethervm.app.core.service.VmForegroundService

/**
 * Configures Picture-in-Picture (PiP) mini-window support cleanly across Android 10–16.
 * Clamps aspect ratios to Android's strict [1/2.39 .. 2.39] bounds to avoid IllegalArgumentException.
 */
object PipController {

    fun buildParams(
        activity: Activity,
        aspectRatio: AspectRatioPreset,
        state: VmRunState
    ): PictureInPictureParams {
        val ratio = toValidRational(aspectRatio)
        val isPaused = state == VmRunState.PAUSED
        val toggleAction = if (isPaused) {
            VmForegroundService.ACTION_RESUME
        } else {
            VmForegroundService.ACTION_PAUSE
        }

        val actions = listOf(
            RemoteAction(
                Icon.createWithResource(
                    activity,
                    if (isPaused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause
                ),
                if (isPaused) "Resume" else "Pause",
                if (isPaused) "Resume VM" else "Pause VM",
                PendingIntent.getService(
                    activity,
                    201,
                    Intent(activity, VmForegroundService::class.java).setAction(toggleAction),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            ),
            RemoteAction(
                Icon.createWithResource(activity, android.R.drawable.ic_menu_close_clear_cancel),
                "Stop",
                "Force stop VM",
                PendingIntent.getService(
                    activity,
                    202,
                    Intent(activity, VmForegroundService::class.java)
                        .setAction(VmForegroundService.ACTION_FORCE_STOP),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
        )

        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(ratio)
            .setActions(actions)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val active = state == VmRunState.RUNNING || state == VmRunState.PAUSED || state == VmRunState.STARTING
            builder.setAutoEnterEnabled(active)
            builder.setSeamlessResizeEnabled(true)
        }
        return builder.build()
    }

    fun updateAutoEnter(activity: Activity, aspectRatio: AspectRatioPreset, state: VmRunState) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                activity.setPictureInPictureParams(buildParams(activity, aspectRatio, state))
            }
        }
    }

    fun enterPip(activity: Activity, aspectRatio: AspectRatioPreset, state: VmRunState): Boolean {
        return runCatching {
            activity.enterPictureInPictureMode(buildParams(activity, aspectRatio, state))
        }.getOrDefault(false)
    }

    private fun toValidRational(preset: AspectRatioPreset): Rational {
        return when (preset) {
            AspectRatioPreset.RATIO_16_9 -> Rational(16, 9)
            AspectRatioPreset.RATIO_16_10 -> Rational(16, 10)
            AspectRatioPreset.RATIO_4_3 -> Rational(4, 3)
            AspectRatioPreset.NATIVE -> Rational(16, 9)
        }
    }
}
