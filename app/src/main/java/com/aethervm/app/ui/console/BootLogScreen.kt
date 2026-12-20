package com.aethervm.app.ui.console

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.VerticalAlignBottom
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aethervm.app.core.engine.BootLogBuffer
import com.aethervm.app.core.model.BootLogLevel
import com.aethervm.app.core.model.BootLogLine
import com.aethervm.app.core.model.QemuRuntimeStatus
import com.aethervm.app.ui.components.GlassCard
import com.aethervm.app.ui.theme.AetherColors

@Composable
fun BootLogScreen(
    logs: List<BootLogLine>,
    runtimeStatus: QemuRuntimeStatus,
    onBack: () -> Unit,
    onClear: () -> Unit
) {
    val clipboard = LocalClipboardManager.current
    var levelFilter by remember { mutableStateOf<BootLogLevel?>(null) }
    var searchQuery by remember { mutableStateOf("") }
    var autoScroll by remember { mutableStateOf(true) }
    var copiedBanner by remember { mutableStateOf(false) }

    val filtered = remember(logs, levelFilter, searchQuery) {
        BootLogBuffer.filter(logs, levelFilter, searchQuery)
    }
    val listState = rememberLazyListState()

    LaunchedEffect(filtered.size, autoScroll) {
        if (autoScroll && filtered.isNotEmpty()) {
            listState.animateScrollToItem(filtered.lastIndex)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(AetherColors.AmoledBlack)
            .safeDrawingPadding()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                        contentDescription = "Back",
                        tint = AetherColors.TextPrimary
                    )
                }
                Column {
                    Text(
                        text = "Serial / Boot Logs",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        text = "${filtered.size}/${logs.size} lines",
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            }
            Row {
                IconButton(onClick = { autoScroll = !autoScroll }) {
                    Icon(
                        imageVector = Icons.Outlined.VerticalAlignBottom,
                        contentDescription = "Toggle auto-scroll",
                        tint = if (autoScroll) AetherColors.AccentCyan else AetherColors.TextMuted
                    )
                }
                IconButton(onClick = {
                    val text = filtered.joinToString("\n") { BootLogBuffer.formatLine(it) }
                    clipboard.setText(AnnotatedString(text))
                    copiedBanner = true
                }) {
                    Icon(
                        imageVector = Icons.Outlined.ContentCopy,
                        contentDescription = "Copy visible logs",
                        tint = AetherColors.TextSecondary
                    )
                }
                IconButton(onClick = onClear) {
                    Icon(
                        imageVector = Icons.Outlined.DeleteSweep,
                        contentDescription = "Clear logs",
                        tint = AetherColors.AccentRose
                    )
                }
            }
        }

        RuntimeStatusBanner(status = runtimeStatus)

        if (copiedBanner) {
            Text(
                text = "Copied ${filtered.size} log lines to clipboard.",
                style = MaterialTheme.typography.labelSmall,
                color = AetherColors.AccentEmerald
            )
        }

        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            placeholder = { Text("Filter boot errors, QMP, UEFI…", fontSize = 12.sp) },
            singleLine = true,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth()
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            FilterChip(
                selected = levelFilter == null,
                onClick = { levelFilter = null },
                label = { Text("ALL", style = MaterialTheme.typography.labelSmall) },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = AetherColors.AccentCyan.copy(alpha = 0.2f),
                    selectedLabelColor = AetherColors.AccentCyan
                )
            )
            BootLogLevel.entries.forEach { level ->
                val accent = logLevelColor(level)
                FilterChip(
                    selected = levelFilter == level,
                    onClick = { levelFilter = if (levelFilter == level) null else level },
                    label = { Text(level.name, style = MaterialTheme.typography.labelSmall) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = accent.copy(alpha = 0.2f),
                        selectedLabelColor = accent
                    )
                )
            }
        }

        GlassCard(modifier = Modifier.weight(1f)) {
            if (filtered.isEmpty()) {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = "No log output yet",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "Boot a VM or tap Inspect Cmd on any profile to view its exact QEMU argv, QMP handshake, and EDK2 serial output.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(filtered, key = { it.id }) { line ->
                        LogLineRow(line = line)
                    }
                }
            }
        }
    }
}

@Composable
private fun RuntimeStatusBanner(status: QemuRuntimeStatus) {
    val okColor = if (status.isReady) AetherColors.AccentEmerald else AetherColors.AccentAmber
    GlassCard(elevated = true) {
        Text(
            text = if (status.isReady) {
                "Engine Ready  •  ${status.bundleVersion ?: "QEMU + EDK2 bundled"}"
            } else {
                "Engine Not Bundled  •  ${status.missingReason ?: "Missing QEMU/EDK2"}"
            },
            style = MaterialTheme.typography.labelMedium,
            color = okColor,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = "QEMU: ${if (status.qemuExecutable) "exec" else if (status.qemuExists) "noexec" else "missing"}  •  EFI: ${if (status.efiCodeBundled) "OK" else "missing"}  •  VirGL: ${if (status.hasVirglSupport) "yes" else "no"}  •  DRM: ${if (status.drmRenderNodePresent) "yes" else "no"}  •  Sound: ${if (status.hasVirtioSound) "virtio-snd" else "no"}",
            style = MaterialTheme.typography.labelSmall
        )
    }
}

@Composable
private fun LogLineRow(line: BootLogLine) {
    val color = logLevelColor(line.level)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(
            text = line.level.tag,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            color = color
        )
        Text(
            text = line.message,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            lineHeight = 14.sp,
            color = if (line.level == BootLogLevel.ERROR || line.level == BootLogLevel.WARN) {
                color
            } else {
                AetherColors.TextPrimary
            },
            modifier = Modifier.weight(1f)
        )
    }
}

private fun logLevelColor(level: BootLogLevel): Color = when (level) {
    BootLogLevel.CMD -> AetherColors.AccentViolet
    BootLogLevel.SERIAL -> AetherColors.TextPrimary
    BootLogLevel.QMP -> AetherColors.AccentCyan
    BootLogLevel.INFO -> AetherColors.AccentEmerald
    BootLogLevel.WARN -> AetherColors.AccentAmber
    BootLogLevel.ERROR -> AetherColors.AccentRose
}
