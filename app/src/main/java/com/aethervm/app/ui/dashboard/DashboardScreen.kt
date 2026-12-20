package com.aethervm.app.ui.dashboard

import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aethervm.app.core.model.BootOrder
import com.aethervm.app.core.model.CutoutMode
import com.aethervm.app.core.model.EngineCapabilities
import com.aethervm.app.core.model.QemuRuntimeStatus
import com.aethervm.app.core.model.VmProfile
import com.aethervm.app.core.model.VmRunState
import com.aethervm.app.core.model.VmTelemetry
import com.aethervm.app.ui.components.GlassCard
import com.aethervm.app.ui.components.MetricPill
import com.aethervm.app.ui.components.TierBadge
import com.aethervm.app.ui.theme.AetherColors

@Composable
fun DashboardScreen(
    capabilities: EngineCapabilities,
    runtimeStatus: QemuRuntimeStatus,
    telemetry: VmTelemetry,
    freeStorageMb: Long,
    profiles: List<VmProfile>,
    activeCutoutMode: CutoutMode,
    statusMessage: String?,
    onToggleCutout: () -> Unit,
    onRefreshProbe: () -> Unit,
    onOpenWizard: () -> Unit,
    onOpenCatalog: () -> Unit,
    onOpenLogs: () -> Unit,
    onOpenSession: () -> Unit,
    onBootRequested: (VmProfile) -> Unit,
    onCycleBootOrder: (VmProfile) -> Unit,
    onInspectCommand: (VmProfile) -> Unit,
    onCloneProfile: (VmProfile) -> Unit,
    onDeleteProfile: (VmProfile) -> Unit
) {
    Scaffold(
        containerColor = AetherColors.AmoledBlack,
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = onOpenWizard,
                containerColor = AetherColors.AccentCyan,
                contentColor = AetherColors.AmoledBlack,
                icon = { Icon(Icons.Outlined.Add, contentDescription = null) },
                text = { Text("New Raw ISO VM") }
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .background(AetherColors.AmoledBlack)
                .then(
                    if (activeCutoutMode == CutoutMode.SAFE_AREA) {
                        Modifier.safeDrawingPadding()
                    } else {
                        Modifier.padding(innerPadding)
                    }
                ),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                DashboardHeader(
                    capabilities = capabilities,
                    activeCutoutMode = activeCutoutMode,
                    onToggleCutout = onToggleCutout,
                    onOpenCatalog = onOpenCatalog,
                    onOpenLogs = onOpenLogs,
                    onRefreshProbe = onRefreshProbe
                )
            }

            if (telemetry.state != VmRunState.STOPPED && telemetry.activeVmName != null) {
                item {
                    GlassCard(elevated = true) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${telemetry.activeVmName} (${telemetry.state.name})",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = AetherColors.AccentEmerald,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = if (telemetry.wakeLockHeld) "Background service + WakeLock active" else "Session active",
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                            TextButton(onClick = onOpenSession) {
                                Text("Open Session", color = AetherColors.AccentCyan)
                            }
                        }
                    }
                }
            }

            if (!statusMessage.isNullOrBlank()) {
                item {
                    GlassCard(elevated = true) {
                        Text(
                            text = statusMessage,
                            style = MaterialTheme.typography.bodyMedium,
                            color = AetherColors.AccentAmber
                        )
                    }
                }
            }

            item {
                HostCapabilityCard(
                    capabilities = capabilities,
                    runtimeStatus = runtimeStatus,
                    freeStorageMb = freeStorageMb
                )
            }

            item {
                ShizukuHelperCard(shizukuInstalled = capabilities.shizukuInstalled)
            }

            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "VM Library (${profiles.size})",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        text = "Phase 4 Ready",
                        style = MaterialTheme.typography.labelSmall,
                        color = AetherColors.AccentCyan
                    )
                }
            }

            if (profiles.isEmpty()) {
                item {
                    EmptyLibraryCard(onOpenWizard = onOpenWizard)
                }
            } else {
                items(profiles, key = { it.id }) { profile ->
                    VmProfileCard(
                        profile = profile,
                        onBoot = { onBootRequested(profile) },
                        onCycleBootOrder = { onCycleBootOrder(profile) },
                        onInspectCommand = { onInspectCommand(profile) },
                        onClone = { onCloneProfile(profile) },
                        onDelete = { onDeleteProfile(profile) }
                    )
                }
            }
        }
    }
}

@Composable
private fun DashboardHeader(
    capabilities: EngineCapabilities,
    activeCutoutMode: CutoutMode,
    onToggleCutout: () -> Unit,
    onOpenCatalog: () -> Unit,
    onOpenLogs: () -> Unit,
    onRefreshProbe: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "AetherVM",
                style = MaterialTheme.typography.headlineSmall
            )
            TierBadge(tier = capabilities.recommendedTier)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onToggleCutout) {
                Icon(
                    imageVector = Icons.Outlined.Smartphone,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = AetherColors.AccentCyan
                )
                Spacer(Modifier.size(4.dp))
                Text(
                    text = activeCutoutMode.label,
                    style = MaterialTheme.typography.labelMedium,
                    color = AetherColors.AccentCyan
                )
            }
            IconButton(onClick = onOpenCatalog) {
                Icon(
                    imageVector = Icons.Outlined.CloudDownload,
                    contentDescription = "Quick Test Catalog",
                    tint = AetherColors.AccentEmerald
                )
            }
            IconButton(onClick = onOpenLogs) {
                Icon(
                    imageVector = Icons.Outlined.Terminal,
                    contentDescription = "Open serial/boot logs",
                    tint = AetherColors.AccentCyan
                )
            }
            IconButton(onClick = onRefreshProbe) {
                Icon(
                    imageVector = Icons.Outlined.Refresh,
                    contentDescription = "Re-probe hardware",
                    tint = AetherColors.TextSecondary
                )
            }
        }
    }
}

@Composable
private fun HostCapabilityCard(
    capabilities: EngineCapabilities,
    runtimeStatus: QemuRuntimeStatus,
    freeStorageMb: Long
) {
    GlassCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Memory,
                    contentDescription = null,
                    tint = AetherColors.AccentCyan,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = "Detected Hardware & Backends",
                    style = MaterialTheme.typography.titleMedium
                )
            }
            Text(
                text = "API ${capabilities.apiLevel}",
                style = MaterialTheme.typography.labelSmall
            )
        }

        Spacer(Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            MetricPill(
                label = "CPU CORES",
                value = "${capabilities.totalCores} (${capabilities.perfCores}P)",
                modifier = Modifier.weight(1f)
            )
            MetricPill(
                label = "FREE RAM",
                value = "${capabilities.availableRamMb}/${capabilities.totalRamMb} MB",
                accent = AetherColors.AccentEmerald,
                modifier = Modifier.weight(1f)
            )
            MetricPill(
                label = "DISPLAY",
                value = "${capabilities.maxRefreshHz.toInt()} Hz",
                accent = AetherColors.AccentCyan,
                modifier = Modifier.weight(1f)
            )
        }

        Spacer(Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            MetricPill(
                label = "GPU",
                value = capabilities.gpuVendor.label,
                modifier = Modifier.weight(1f)
            )
            MetricPill(
                label = "3D API",
                value = buildString {
                    append("GLES ${capabilities.glesMajor}.${capabilities.glesMinor}")
                    if (capabilities.vulkanMajor > 0) {
                        append(" / VK ${capabilities.vulkanMajor}.${capabilities.vulkanMinor}")
                    }
                },
                accent = if (capabilities.supportsVirglGles) AetherColors.AccentEmerald else AetherColors.AccentAmber,
                modifier = Modifier.weight(1f)
            )
        }

        Spacer(Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            MetricPill(
                label = "KVM / AVF",
                value = when {
                    capabilities.hasHardwareKvm -> "KVM v${capabilities.kvmStatus}"
                    capabilities.avfUnprotectedHint -> "AVF Ready"
                    capabilities.avfFeaturePresent -> "AVF Present"
                    else -> "Non-Root"
                },
                accent = if (capabilities.hasHardwareKvm || capabilities.avfUnprotectedHint) {
                    AetherColors.AccentEmerald
                } else {
                    AetherColors.AccentCyan
                },
                modifier = Modifier.weight(1f)
            )
            MetricPill(
                label = "FREE DISK",
                value = "${freeStorageMb / 1024} GB",
                modifier = Modifier.weight(1f)
            )
            MetricPill(
                label = "PAGE / SHZ",
                value = "${capabilities.pageSizeBytes / 1024}K / ${if (capabilities.shizukuInstalled) "Yes" else "No"}",
                modifier = Modifier.weight(1f)
            )
        }

        Spacer(Modifier.height(8.dp))
        Text(
            text = "QEMU/EDK2: ${if (runtimeStatus.isReady) runtimeStatus.bundleVersion ?: "Ready" else "Not bundled yet (built via GitHub Actions)"}",
            style = MaterialTheme.typography.labelSmall,
            color = if (runtimeStatus.isReady) AetherColors.AccentEmerald else AetherColors.AccentAmber,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = "${capabilities.gpuRenderer}  •  ${capabilities.armFeatures}",
            style = MaterialTheme.typography.labelSmall,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun EmptyLibraryCard(onOpenWizard: () -> Unit) {
    GlassCard {
        Text(
            text = "No virtual machines yet",
            style = MaterialTheme.typography.titleMedium
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = "No bundled ISO required. Pick any ARM64 .iso, .img, or .qcow2 via Android SAF to create a sparse VM profile with preflight RAM/storage guards.",
            style = MaterialTheme.typography.bodyMedium
        )
        Spacer(Modifier.height(12.dp))
        Button(
            onClick = onOpenWizard,
            colors = ButtonDefaults.buttonColors(
                containerColor = AetherColors.AccentCyan,
                contentColor = AetherColors.AmoledBlack
            ),
            shape = RoundedCornerShape(12.dp)
        ) {
            Text("Open Raw ISO Wizard")
        }
    }
}

@Composable
private fun VmProfileCard(
    profile: VmProfile,
    onBoot: () -> Unit,
    onCycleBootOrder: () -> Unit,
    onInspectCommand: () -> Unit,
    onClone: () -> Unit,
    onDelete: () -> Unit
) {
    GlassCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = profile.name,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = profile.preset.label,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            TierBadge(tier = profile.tier)
        }

        Spacer(Modifier.height(8.dp))

        Text(
            text = buildString {
                append("${profile.ramMb} MB RAM  •  ${profile.cpuCores} vCPU  •  ")
                append(profile.gpuBackend.label)
                append("  •  ")
                append(profile.diskFormat.label)
                if (profile.diskPath != null) append(" (${profile.diskSizeGb} GB)")
            },
            style = MaterialTheme.typography.labelSmall
        )

        if (!profile.isoDisplayName.isNullOrBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = "ISO: ${profile.isoDisplayName}",
                style = MaterialTheme.typography.labelSmall,
                color = AetherColors.AccentCyan,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (profile.bootOrder == BootOrder.ISO_FIRST && profile.diskPath != null) {
                Text(
                    text = "Tip: Tap Boot Order below to switch to Disk first after install.",
                    style = MaterialTheme.typography.labelSmall,
                    color = AetherColors.TextMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Spacer(Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = onBoot,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AetherColors.AccentEmerald.copy(alpha = 0.18f),
                        contentColor = AetherColors.AccentEmerald
                    ),
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                ) {
                    Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.size(4.dp))
                    Text("Boot VM")
                }
                TextButton(
                    onClick = onCycleBootOrder,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = profile.bootOrder.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = AetherColors.AccentCyan
                    )
                }
            }

            Row {
                IconButton(onClick = onInspectCommand) {
                    Icon(
                        imageVector = Icons.Outlined.Terminal,
                        contentDescription = "Inspect QEMU command",
                        tint = AetherColors.AccentCyan,
                        modifier = Modifier.size(18.dp)
                    )
                }
                IconButton(onClick = onClone) {
                    Icon(
                        imageVector = Icons.Outlined.ContentCopy,
                        contentDescription = "Clone profile",
                        tint = AetherColors.TextSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                }
                IconButton(onClick = onDelete) {
                    Icon(
                        imageVector = Icons.Outlined.DeleteOutline,
                        contentDescription = "Delete profile",
                        tint = AetherColors.AccentRose,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
    }
}
