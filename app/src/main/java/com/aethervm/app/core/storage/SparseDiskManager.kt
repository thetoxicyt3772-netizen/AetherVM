package com.aethervm.app.core.storage

import android.content.Context
import android.os.StatFs
import android.system.Os
import android.system.OsConstants
import com.aethervm.app.core.model.DiskFormat
import com.aethervm.app.core.model.EngineCapabilities
import com.aethervm.app.core.model.PreflightResult
import com.aethervm.app.core.model.VmProfile
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Manages sparse virtual disks (spec-compliant QCOW2 v3 and ftruncate Raw)
 * plus RAM/storage pre-launch safety guards so Android avoids OOM kills or disk exhaustion.
 */
object SparseDiskManager {

    private const val QCOW2_CLUSTER_BITS = 16
    private const val QCOW2_CLUSTER_SIZE = 1 shl QCOW2_CLUSTER_BITS // 64 KiB
    private const val QCOW2_L2_ENTRIES = QCOW2_CLUSTER_SIZE / 8 // 8192
    private const val BYTES_PER_L1_ENTRY = QCOW2_L2_ENTRIES.toLong() * QCOW2_CLUSTER_SIZE.toLong()
    private const val MIN_HOST_FREE_STORAGE_MB = 1024L
    private const val MIN_HOST_RAM_HEADROOM_MB = 1024L

    fun disksDirectory(context: Context): File {
        val dir = File(context.filesDir, "vm_disks")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    fun availableStorageMb(context: Context): Long {
        val stat = StatFs(context.filesDir.absolutePath)
        return stat.availableBytes / (1024L * 1024L)
    }

    fun createSparseDisk(
        context: Context,
        vmId: String,
        format: DiskFormat,
        virtualSizeGb: Int
    ): Result<File?> = runCatching {
        if (format == DiskFormat.DISKLESS) return@runCatching null
        require(virtualSizeGb in 1..2048) { "Disk size must be between 1 and 2048 GB" }

        val target = File(disksDirectory(context), "${vmId}.${format.extension}")
        val virtualBytes = virtualSizeGb.toLong() * 1024L * 1024L * 1024L

        when (format) {
            DiskFormat.RAW -> createSparseRaw(target, virtualBytes)
            DiskFormat.QCOW2 -> createSparseQcow2V3(target, virtualBytes)
            DiskFormat.DISKLESS -> Unit
        }
        target
    }

    private fun createSparseRaw(target: File, virtualBytes: Long) {
        val fd = Os.open(
            target.absolutePath,
            OsConstants.O_CREAT or OsConstants.O_TRUNC or OsConstants.O_RDWR,
            0b110_000_000 // 0600
        )
        try {
            Os.ftruncate(fd, virtualBytes)
        } finally {
            Os.close(fd)
        }
    }

    /**
     * Writes a minimal spec-compliant QCOW2 v3 sparse image header + refcount table/block + empty L1.
     * Physical footprint on disk is ~256 KiB even for a 64 GiB virtual disk.
     */
    private fun createSparseQcow2V3(target: File, virtualBytes: Long) {
        val l1Size = ((virtualBytes + BYTES_PER_L1_ENTRY - 1L) / BYTES_PER_L1_ENTRY).toInt()
        val l1Bytes = l1Size.toLong() * 8L
        val l1Clusters = ((l1Bytes + QCOW2_CLUSTER_SIZE - 1L) / QCOW2_CLUSTER_SIZE).toInt().coerceAtLeast(1)

        val refcountTableOffset = 1L * QCOW2_CLUSTER_SIZE
        val refcountBlockOffset = 2L * QCOW2_CLUSTER_SIZE
        val l1TableOffset = 3L * QCOW2_CLUSTER_SIZE
        val totalMetadataClusters = 3 + l1Clusters
        val totalInitialBytes = totalMetadataClusters.toLong() * QCOW2_CLUSTER_SIZE.toLong()

        val header = ByteBuffer.allocate(104).order(ByteOrder.BIG_ENDIAN).apply {
            // Magic: "QFI\xfb"
            put(0x51.toByte())
            put(0x46.toByte())
            put(0x49.toByte())
            put(0xFB.toByte())
            putInt(3)                       // version = 3
            putLong(0L)                     // backing_file_offset
            putInt(0)                       // backing_file_size
            putInt(QCOW2_CLUSTER_BITS)      // cluster_bits = 16 (64 KiB)
            putLong(virtualBytes)           // virtual size in bytes
            putInt(0)                       // crypt_method = none
            putInt(l1Size)                  // l1_size
            putLong(l1TableOffset)          // l1_table_offset
            putLong(refcountTableOffset)    // refcount_table_offset
            putInt(1)                       // refcount_table_clusters
            putInt(0)                       // nb_snapshots
            putLong(0L)                     // snapshots_offset
            putLong(0L)                     // incompatible_features
            putLong(0L)                     // compatible_features
            putLong(0L)                     // autoclear_features
            putInt(4)                       // refcount_order = 4 (16-bit refcounts)
            putInt(104)                     // header_length
        }

        RandomAccessFile(target, "rw").use { raf ->
            raf.setLength(totalInitialBytes)
            // Cluster 0: Header
            raf.seek(0L)
            raf.write(header.array())
            // Cluster 1: Refcount table entry 0 -> refcount block (Cluster 2)
            raf.seek(refcountTableOffset)
            raf.writeLong(refcountBlockOffset)
            // Cluster 2: Refcount block marking metadata clusters as allocated (refcount = 1)
            val refBlock = ByteBuffer.allocate(totalMetadataClusters * 2).order(ByteOrder.BIG_ENDIAN)
            repeat(totalMetadataClusters) {
                refBlock.putShort(1)
            }
            raf.seek(refcountBlockOffset)
            raf.write(refBlock.array())
        }
    }

    fun deleteDisk(diskPath: String?): Boolean {
        if (diskPath.isNullOrBlank()) return true
        val file = File(diskPath)
        return !file.exists() || file.delete()
    }

    fun runPreflightCheck(
        context: Context,
        profile: VmProfile,
        capabilities: EngineCapabilities
    ): PreflightResult {
        val warnings = mutableListOf<String>()
        val freeStorageMb = availableStorageMb(context)

        if (freeStorageMb < MIN_HOST_FREE_STORAGE_MB) {
            return PreflightResult(
                ok = false,
                blockingReason = "Only ${freeStorageMb} MB free storage left. Keep at least ${MIN_HOST_FREE_STORAGE_MB} MB free before creating or booting VMs."
            )
        }

        if (profile.ramMb + MIN_HOST_RAM_HEADROOM_MB > capabilities.totalRamMb) {
            return PreflightResult(
                ok = false,
                blockingReason = "Guest RAM (${profile.ramMb} MB) leaves too little headroom on ${capabilities.totalRamMb} MB total device RAM."
            )
        }

        if (profile.ramMb > capabilities.availableRamMb) {
            warnings += "Only ${capabilities.availableRamMb} MB RAM is currently free; Android may reclaim background apps."
        }

        if (profile.cpuCores > capabilities.totalCores) {
            warnings += "Assigned ${profile.cpuCores} vCPUs exceeds ${capabilities.totalCores} physical cores."
        }

        if (profile.isoUri == null && profile.diskPath == null) {
            warnings += "No ISO attached yet — select a raw ISO before booting in Phase 2."
        }

        if (!capabilities.isArm64) {
            return PreflightResult(
                ok = false,
                blockingReason = "Unsupported ABI (${capabilities.abi}). AetherVM requires arm64-v8a."
            )
        }

        return PreflightResult(ok = true, warnings = warnings)
    }
}
