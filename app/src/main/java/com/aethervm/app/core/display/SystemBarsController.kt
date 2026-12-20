package com.aethervm.app.core.display

import android.app.Activity
import android.os.Build
import android.view.WindowManager
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.aethervm.app.core.model.CutoutMode

/**
 * Manages true edge-to-edge full-screen immersive mode and per-VM display cutout policy
 * (Fill Cutout vs Safe Area) safely across Android 10 (API 29) through Android 15/16 (API 35/36).
 */
object SystemBarsController {

    fun applyCutoutMode(activity: Activity, cutoutMode: CutoutMode) {
        val attrs = activity.window.attributes
        val mode = when (cutoutMode) {
            CutoutMode.FILL_CUTOUT -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                } else {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            CutoutMode.SAFE_AREA -> {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER
            }
        }
        if (attrs.layoutInDisplayCutoutMode != mode) {
            attrs.layoutInDisplayCutoutMode = mode
            activity.window.attributes = attrs
        }
    }

    fun applyImmersiveMode(activity: Activity, hideBars: Boolean) {
        WindowCompat.setDecorFitsSystemWindows(activity.window, false)
        val controller = WindowInsetsControllerCompat(activity.window, activity.window.decorView)
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false

        if (hideBars) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }
}
