package com.aethervm.app.ui.wizard

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.aethervm.app.core.model.AspectRatioPreset
import com.aethervm.app.core.model.BootOrder
import com.aethervm.app.core.model.CutoutMode
import com.aethervm.app.core.model.DiskFormat
import com.aethervm.app.core.model.EngineCapabilities
import com.aethervm.app.core.model.FirmwareType
import com.aethervm.app.core.model.FpsCap
import com.aethervm.app.core.model.GpuBackend
import com.aethervm.app.core.model.GuestArch
import com.aethervm.app.core.model.GuestArchOverride
import com.aethervm.app.core.model.IsoDescriptor
import com.aethervm.app.core.model.OsPreset
import com.aethervm.app.core.model.VmProfile
import com.aethervm.app.core.storage.SafIsoPicker
import com.aethervm.app.ui.theme.AetherColors
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun IsoWizardSheet(
    capabilities: EngineCapabilities,
    hasSwtpmBinary: Boolean = false,
    onDismiss: () -> Unit,
    onCreateVm: (VmProfile) -> Unit
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var vmName by remember { mutableStateOf("ARM64 Linux VM") }
    var preset by remember { mutableStateOf(OsPreset.LINUX_ARM64) }
    var selectedIso by remember { mutableStateOf<IsoDescriptor?>(null) }
    var selectedDriversIso by remember { mutableStateOf<IsoDescriptor?>(null) }
    var gpuBackend by remember { mutableStateOf(preset.defaultGpu) }
    var cutoutMode by remember { mutableStateOf(CutoutMode.FILL_CUTOUT) }
    var aspectRatio by remember { mutableStateOf(AspectRatioPreset.NATIVE) }
    var fpsCap by remember { mutableStateOf(FpsCap.AUTO) }
    var bootOrder by remember { mutableStateOf(BootOrder.ISO_FIRST) }
    var guestArchOverride by remember { mutableStateOf(GuestArchOverride.AUTO) }
    var firmwareType by remember { mutableStateOf(FirmwareType.AUTO) }
    var diskFormat by remember { mutableStateOf(DiskFormat.QCOW2) }
    var diskSizeGb by remember { mutableFloatStateOf(preset.defaultDiskGb.toFloat()) }
    val maxGuestRam = (capabilities.totalRamMb - 1024L).coerceAtLeast(1024L).toFloat()
    var ramMb by remember {
        mutableFloatStateOf(preset.defaultRamMb.toFloat().coerceIn(512f, maxGuestRam))
    }
    var cpuCores by remember {
        mutableFloatStateOf(capabilities.perfCores.coerceIn(1, capabilities.totalCores).toFloat())
    }
    var enableTpm by remember { mutableStateOf(preset.supportsTpm) }
    var enableSecureBoot by remember { mutableStateOf(false) }

    val isoLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            SafIsoPicker.persistReadPermission(context, uri)
            val descriptor = SafIsoPicker.inspectUri(context, uri)
            selectedIso = descriptor
            if (vmName == "ARM64 Linux VM" || vmName.isBlank()) {
                vmName = descriptor.displayName.substringBeforeLast('.')
            }
        }
    }

    val driversIsoLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            SafIsoPicker.persistReadPermission(context, uri)
            selectedDriversIso = SafIsoPicker.inspectUri(context, uri)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = AetherColors.GlassSurfaceElevated
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "One-Tap Raw ISO Wizard",
                style = MaterialTheme.typography.headlineSmall
            )

            OutlinedTextField(
                value = vmName,
                onValueChange = { vmName = it },
                label = { Text("VM Name") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            SectionLabel("1. Boot Media (Zero-Copy SAF FD)")
            OutlinedButton(
                onClick = { isoLauncher.launch(SafIsoPicker.mimeTypes) },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text(
                    text = selectedIso?.let {
                        "${it.displayName} (${SafIsoPicker.formatBytes(it.sizeBytes)})"
                    } ?: "Select raw .iso / .img / .qcow2"
                )
            }
            if (selectedIso != null && !selectedIso!!.isReadable) {
                Text(
                    text = "Warning: Android could not open a readable descriptor for this URI.",
                    style = MaterialTheme.typography.labelSmall,
                    color = AetherColors.AccentRose
                )
            }

            SectionLabel("2. OS Preset")
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OsPreset.entries.forEach { option ->
                    FilterChip(
                        selected = preset == option,
                        onClick = {
                            preset = option
                            gpuBackend = option.defaultGpu
                            diskSizeGb = option.defaultDiskGb.toFloat()
                            ramMb = option.defaultRamMb.toFloat().coerceIn(512f, maxGuestRam)
                            enableTpm = option.supportsTpm
                            enableSecureBoot = option == OsPreset.WINDOWS_11_ARM64
                        },
                        label = { Text(option.label) }
                    )
                }
            }

            if (preset.recommendedDriversIso || preset == OsPreset.CUSTOM_RAW_ISO) {
                OutlinedButton(
                    onClick = { driversIsoLauncher.launch(SafIsoPicker.mimeTypes) },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(
                        text = selectedDriversIso?.let { "CD1 Drivers ISO: ${it.displayName}" }
                            ?: "Optional CD1: Attach virtio-win drivers ISO (blk/net/snd/gpu)"
                    )
                }
            }
            if (preset == OsPreset.WINDOWS_11_ARM64) {
                Text(
                    text = "Windows 11 ARM64 tip: attach virtio-win ARM64 ISO on CD1 to load storage/network/audio drivers during Setup.",
                    style = MaterialTheme.typography.labelSmall,
                    color = AetherColors.AccentCyan
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (hasSwtpmBinary) "vTPM 2.0 (swtpm detected)" else "vTPM / swtpm Hook (not bundled)",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Switch(checked = enableTpm, onCheckedChange = { enableTpm = it })
                }
                if (enableTpm && !hasSwtpmBinary) {
                    Text(
                        text = "Honest check: libswtpm.so is absent, so AetherVM will not fake a TPM. Use Win11 Setup bypass (Shift+F10) or bundle swtpm.",
                        style = MaterialTheme.typography.labelSmall,
                        color = AetherColors.AccentAmber
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("UEFI Secure Boot Preset", style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = enableSecureBoot, onCheckedChange = { enableSecureBoot = it })
                }
            }

            SectionLabel("2b. Guest Architecture & Firmware")
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                GuestArchOverride.entries.forEach { archOpt ->
                    FilterChip(
                        selected = guestArchOverride == archOpt,
                        onClick = { guestArchOverride = archOpt },
                        label = { Text(archOpt.label) }
                    )
                }
            }
            val detectedArch = GuestArch.detectFromIsoName(selectedIso?.displayName)
            val effectiveArch = when (guestArchOverride) {
                GuestArchOverride.AARCH64 -> GuestArch.AARCH64
                GuestArchOverride.X86_64 -> GuestArch.X86_64
                GuestArchOverride.AUTO -> detectedArch ?: preset.arch
            }
            if (effectiveArch == GuestArch.X86_64) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FirmwareType.entries.forEach { fw ->
                        FilterChip(
                            selected = firmwareType == fw,
                            onClick = { firmwareType = fw },
                            label = { Text(fw.label) }
                        )
                    }
                }
            } else {
                Text(
                    text = "Detected: ${effectiveArch.label} (EDK2 UEFI • q35/OVMF/SeaBIOS available for x86_64 guests)",
                    style = MaterialTheme.typography.labelSmall,
                    color = AetherColors.TextMuted
                )
            }

            SectionLabel("3. GPU Backend")
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                GpuBackend.entries.forEach { backend ->
                    val supported = when (backend) {
                        GpuBackend.VIRGL_GLES -> capabilities.supportsVirglGles
                        GpuBackend.VULKAN_VENUS -> capabilities.supportsVulkanVenus
                        GpuBackend.SOFTWARE_PIXMAN -> true
                    }
                    FilterChip(
                        selected = gpuBackend == backend,
                        enabled = supported,
                        onClick = { gpuBackend = backend },
                        label = { Text(backend.label) }
                    )
                }
            }

            SectionLabel("4. Display, Cutout & Refresh Cap")
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CutoutMode.entries.forEach { mode ->
                    FilterChip(
                        selected = cutoutMode == mode,
                        onClick = { cutoutMode = mode },
                        label = { Text(mode.label) }
                    )
                }
                FpsCap.entries.forEach { cap ->
                    FilterChip(
                        selected = fpsCap == cap,
                        onClick = { fpsCap = cap },
                        label = { Text(cap.label) }
                    )
                }
            }
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                AspectRatioPreset.entries.forEach { ratio ->
                    FilterChip(
                        selected = aspectRatio == ratio,
                        onClick = { aspectRatio = ratio },
                        label = { Text(ratio.label) }
                    )
                }
            }

            SectionLabel("5. Boot Order & Virtual Storage")
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                BootOrder.entries.forEach { order ->
                    FilterChip(
                        selected = bootOrder == order,
                        onClick = { bootOrder = order },
                        label = { Text(order.label) }
                    )
                }
            }
            if (bootOrder == BootOrder.UEFI_SHELL) {
                Text(
                    text = "Adds -boot menu=on without forced bootindex. Press Esc early in EDK2 to open Boot Manager or UEFI Shell.",
                    style = MaterialTheme.typography.labelSmall,
                    color = AetherColors.AccentAmber
                )
            } else if (bootOrder == BootOrder.ISO_FIRST && diskFormat != DiskFormat.DISKLESS) {
                Text(
                    text = "Tip: Switch Boot Order to Disk first after OS installation finishes so reboots don't re-enter the installer ISO.",
                    style = MaterialTheme.typography.labelSmall,
                    color = AetherColors.TextMuted
                )
            }
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                DiskFormat.entries.forEach { fmt ->
                    FilterChip(
                        selected = diskFormat == fmt,
                        onClick = { diskFormat = fmt },
                        label = { Text(fmt.label) }
                    )
                }
            }
            if (diskFormat != DiskFormat.DISKLESS) {
                Text(
                    text = "Sparse Virtual Disk Size: ${diskSizeGb.roundToInt()} GB (~256 KB initial on phone)",
                    style = MaterialTheme.typography.labelSmall
                )
                Slider(
                    value = diskSizeGb,
                    onValueChange = { diskSizeGb = it },
                    valueRange = 4f..128f
                )
            }

            SectionLabel("6. Guest Memory & vCPUs")
            Text(
                text = "RAM: ${(ramMb / 128f).roundToInt() * 128} MB  (Host max safe: ${maxGuestRam.toInt()} MB)",
                style = MaterialTheme.typography.labelSmall
            )
            Slider(
                value = ramMb,
                onValueChange = { ramMb = it },
                valueRange = 512f..maxGuestRam
            )
            Text(
                text = "vCPUs: ${cpuCores.roundToInt()}  (Perf cores: ${capabilities.perfCores})",
                style = MaterialTheme.typography.labelSmall
            )
            Slider(
                value = cpuCores,
                onValueChange = { cpuCores = it },
                valueRange = 1f..capabilities.totalCores.toFloat().coerceAtLeast(1f)
            )

            Spacer(Modifier.height(4.dp))
            Button(
                onClick = {
                    val profile = VmProfile(
                        name = vmName.trim().ifEmpty { preset.label },
                        preset = preset,
                        tier = capabilities.recommendedTier,
                        isoUri = selectedIso?.uriString,
                        isoDisplayName = selectedIso?.displayName,
                        driversIsoUri = selectedDriversIso?.uriString,
                        driversIsoDisplayName = selectedDriversIso?.displayName,
                        diskFormat = diskFormat,
                        diskSizeGb = diskSizeGb.roundToInt(),
                        ramMb = ((ramMb / 128f).roundToInt() * 128).coerceIn(512, maxGuestRam.toInt()),
                        cpuCores = cpuCores.roundToInt().coerceIn(1, capabilities.totalCores),
                        gpuBackend = gpuBackend,
                        cutoutMode = cutoutMode,
                        aspectRatio = aspectRatio,
                        fpsCap = fpsCap,
                        bootOrder = bootOrder,
                        guestArchOverride = guestArchOverride,
                        firmwareType = firmwareType,
                        enableTpm = enableTpm,
                        enableSecureBoot = enableSecureBoot
                    )
                    onCreateVm(profile)
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = AetherColors.AccentCyan,
                    contentColor = AetherColors.AmoledBlack
                ),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Create Sparse VM Profile")
            }
            Spacer(Modifier.height(20.dp))
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = AetherColors.AccentCyan
    )
}
