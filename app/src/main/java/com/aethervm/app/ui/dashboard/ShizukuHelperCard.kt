package com.aethervm.app.ui.dashboard

import android.content.Context
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aethervm.app.ui.components.GlassCard
import com.aethervm.app.ui.theme.AetherColors

private const val PHANTOM_FIX_CMD =
    "adb shell \"device_config set_sync_disabled_for_tests persistent && " +
        "device_config put activity_manager max_phantom_processes 2147483647 && " +
        "settings put global settings_enable_monitor_phantom_procs false\""

/**
 * Optional, non-root helper card providing Phantom Process Killer mitigation commands
 * for Android 12+ via Shizuku or ADB so long background VM sessions stay stable.
 */
@Composable
fun ShizukuHelperCard(shizukuInstalled: Boolean) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }

    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = Icons.Outlined.Shield,
                contentDescription = null,
                tint = if (shizukuInstalled) AetherColors.AccentEmerald else AetherColors.AccentAmber,
                modifier = Modifier.size(18.dp)
            )
            Text(
                text = "Background Stability Helper (Optional)",
                style = MaterialTheme.typography.titleMedium
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = if (shizukuInstalled) {
                "Shizuku detected. On Android 12+, disabling Phantom Process Killer prevents Android from killing active QEMU sessions."
            } else {
                "Optional non-root tip: Android 12+ may throttle background QEMU processes. Run this once via ADB (or install Shizuku)."
            },
            style = MaterialTheme.typography.bodyMedium
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = PHANTOM_FIX_CMD,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            color = AetherColors.TextMuted
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = {
                    clipboard.setText(AnnotatedString(PHANTOM_FIX_CMD))
                    copied = true
                },
                shape = RoundedCornerShape(10.dp)
            ) {
                Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(14.dp))
                Spacer(Modifier.size(4.dp))
                Text(if (copied) "Copied!" else "Copy ADB Cmd")
            }
            if (shizukuInstalled) {
                OutlinedButton(
                    onClick = { openShizuku(context) },
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text("Open Shizuku")
                }
            }
        }
    }
}

private fun openShizuku(context: Context) {
    val intent = context.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
    if (intent != null) {
        context.startActivity(intent)
    }
}
