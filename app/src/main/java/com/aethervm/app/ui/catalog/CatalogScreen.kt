package com.aethervm.app.ui.catalog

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
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Cancel
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aethervm.app.core.catalog.CatalogImage
import com.aethervm.app.core.catalog.DownloadProgress
import com.aethervm.app.core.catalog.DownloadStatus
import com.aethervm.app.core.catalog.IsoCatalog
import com.aethervm.app.core.engine.FirmwareManager
import com.aethervm.app.core.storage.SafIsoPicker
import com.aethervm.app.core.storage.SparseDiskManager
import com.aethervm.app.ui.components.GlassCard
import com.aethervm.app.ui.theme.AetherColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File

@Composable
fun CatalogScreen(
    onBack: () -> Unit,
    onCreateVmFromIso: (image: CatalogImage, localFile: File) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val catalogDir = remember { FirmwareManager.catalogDir(context) }

    var images by remember { mutableStateOf<List<CatalogImage>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    val progressMap = remember { mutableStateMapOf<String, DownloadProgress>() }
    val jobsMap = remember { mutableStateMapOf<String, Job>() }

    fun refreshCatalog() {
        loading = true
        loadError = null
        scope.launch {
            IsoCatalog.fetchLiveCatalog()
                .onSuccess { list ->
                    images = list
                    list.forEach { img ->
                        val existing = IsoCatalog.targetFile(catalogDir, img)
                        val part = IsoCatalog.partFile(catalogDir, img)
                        when {
                            existing.exists() && existing.length() == img.sizeBytes -> {
                                progressMap[img.id] = DownloadProgress(
                                    img.id, DownloadStatus.READY, img.sizeBytes, img.sizeBytes
                                )
                            }
                            part.exists() && part.length() > 0L -> {
                                progressMap[img.id] = DownloadProgress(
                                    img.id, DownloadStatus.PAUSED, part.length(), img.sizeBytes
                                )
                            }
                        }
                    }
                }
                .onFailure { err -> loadError = err.message ?: "Failed to load catalog." }
            loading = false
        }
    }

    LaunchedEffect(Unit) { refreshCatalog() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(AetherColors.AmoledBlack)
            .safeDrawingPadding()
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back", tint = AetherColors.TextPrimary)
                }
                Column {
                    Text("Quick Test Catalog", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = "Official Alpine Linux ARM64 • SHA256 verified",
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            }
            IconButton(onClick = { refreshCatalog() }) {
                Icon(Icons.Outlined.Refresh, contentDescription = "Refresh catalog", tint = AetherColors.AccentCyan)
            }
        }

        if (loading) {
            GlassCard(modifier = Modifier.fillMaxWidth()) {
                Text("Fetching official release manifest…", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = AetherColors.AccentCyan)
            }
        } else if (!loadError.isNullOrBlank()) {
            GlassCard(modifier = Modifier.fillMaxWidth()) {
                Text("Could not reach dl-cdn.alpinelinux.org", style = MaterialTheme.typography.titleMedium, color = AetherColors.AccentRose)
                Spacer(Modifier.height(4.dp))
                Text(loadError!!, style = MaterialTheme.typography.bodyMedium)
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(images, key = { it.id }) { image ->
                    val progress = progressMap[image.id] ?: DownloadProgress(image.id, totalBytes = image.sizeBytes)
                    val activeJob = jobsMap[image.id]
                    CatalogImageCard(
                        image = image,
                        progress = progress,
                        onDownloadOrResume = {
                            if (activeJob?.isActive == true) return@CatalogImageCard
                            val freeBytes = SparseDiskManager.availableStorageMb(context) * 1024L * 1024L
                            val job = scope.launch {
                                try {
                                    IsoCatalog.downloadWithResume(
                                        image = image,
                                        catalogDir = catalogDir,
                                        availableBytes = freeBytes,
                                        onProgress = { progressMap[image.id] = it }
                                    ).onFailure { err ->
                                        if (err is CancellationException) throw err
                                        progressMap[image.id] = progress.copy(
                                            status = DownloadStatus.ERROR,
                                            error = err.message
                                        )
                                    }
                                } catch (_: CancellationException) {
                                    val partLen = IsoCatalog.partFile(catalogDir, image).length()
                                    progressMap[image.id] = DownloadProgress(
                                        image.id,
                                        if (partLen > 0L) DownloadStatus.PAUSED else DownloadStatus.IDLE,
                                        partLen,
                                        image.sizeBytes
                                    )
                                } finally {
                                    jobsMap.remove(image.id)
                                }
                            }
                            jobsMap[image.id] = job
                        },
                        onCancel = { activeJob?.cancel() },
                        onDelete = {
                            activeJob?.cancel()
                            IsoCatalog.partFile(catalogDir, image).delete()
                            IsoCatalog.targetFile(catalogDir, image).delete()
                            progressMap[image.id] = DownloadProgress(image.id, DownloadStatus.IDLE, 0L, image.sizeBytes)
                        },
                        onCreateVm = {
                            onCreateVmFromIso(image, IsoCatalog.targetFile(catalogDir, image))
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun CatalogImageCard(
    image: CatalogImage,
    progress: DownloadProgress,
    onDownloadOrResume: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
    onCreateVm: () -> Unit
) {
    val ratio = if (progress.totalBytes > 0L) {
        (progress.downloadedBytes.toFloat() / progress.totalBytes.toFloat()).coerceIn(0f, 1f)
    } else 0f

    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Text(image.title, style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(2.dp))
        Text(
            text = "${image.fileName}  •  ${SafIsoPicker.formatBytes(image.sizeBytes)}",
            style = MaterialTheme.typography.labelSmall,
            color = AetherColors.AccentCyan
        )
        Text(
            text = "SHA256: ${image.sha256.take(24)}…",
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            color = AetherColors.TextMuted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )

        if (progress.status == DownloadStatus.DOWNLOADING ||
            progress.status == DownloadStatus.VERIFYING ||
            progress.status == DownloadStatus.PAUSED
        ) {
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(
                progress = { ratio },
                modifier = Modifier.fillMaxWidth(),
                color = if (progress.status == DownloadStatus.VERIFYING) AetherColors.AccentEmerald else AetherColors.AccentCyan
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = when (progress.status) {
                    DownloadStatus.VERIFYING -> "Verifying SHA256 checksum…"
                    DownloadStatus.PAUSED -> "Paused at ${SafIsoPicker.formatBytes(progress.downloadedBytes)}"
                    else -> "${SafIsoPicker.formatBytes(progress.downloadedBytes)} / ${SafIsoPicker.formatBytes(progress.totalBytes)}"
                },
                style = MaterialTheme.typography.labelSmall
            )
        }

        if (!progress.error.isNullOrBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(progress.error, style = MaterialTheme.typography.labelSmall, color = AetherColors.AccentRose)
        }

        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            when (progress.status) {
                DownloadStatus.READY -> {
                    Button(
                        onClick = onCreateVm,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = AetherColors.AccentEmerald.copy(alpha = 0.2f),
                            contentColor = AetherColors.AccentEmerald
                        ),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.size(4.dp))
                        Text("Add Live VM")
                    }
                    Icon(Icons.Outlined.CheckCircle, contentDescription = "Verified", tint = AetherColors.AccentEmerald)
                }
                DownloadStatus.DOWNLOADING, DownloadStatus.VERIFYING -> {
                    Button(
                        onClick = onCancel,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = AetherColors.AccentAmber.copy(alpha = 0.2f),
                            contentColor = AetherColors.AccentAmber
                        ),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(Icons.Outlined.Cancel, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.size(4.dp))
                        Text("Cancel")
                    }
                }
                else -> {
                    Button(
                        onClick = onDownloadOrResume,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = AetherColors.AccentCyan,
                            contentColor = AetherColors.AmoledBlack
                        ),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(Icons.Outlined.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.size(4.dp))
                        Text(if (progress.status == DownloadStatus.PAUSED) "Resume" else "Download")
                    }
                }
            }
            if (progress.downloadedBytes > 0L || progress.status == DownloadStatus.READY) {
                IconButton(onClick = onDelete) {
                    Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete image", tint = AetherColors.AccentRose)
                }
            }
        }
    }
}
