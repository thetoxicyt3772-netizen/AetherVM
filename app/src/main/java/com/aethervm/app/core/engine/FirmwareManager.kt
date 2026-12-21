package com.aethervm.app.core.engine

import android.content.Context
import com.aethervm.app.core.model.QemuRuntimeStatus
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * Resolves the bundled qemu-system-aarch64 native executable and EDK2/AAVMF UEFI firmware.
 * Maintains one read-only QEMU_EFI.fd code image and a writable per-VM VARS flash copy.
 */
object FirmwareManager {

    const val QEMU_BINARY_NAME = "libqemu_system_aarch64.so"
    const val SWTPM_BINARY_NAME = "libswtpm.so"
    const val VIRTIO_ROM_ASSET_NAME = "efi-virtio.rom"
    private const val ASSETS_FIRMWARE_DIR = "firmware"
    private const val CODE_ASSET_NAME = "QEMU_EFI.fd"
    private const val VARS_ASSET_NAME = "QEMU_VARS.fd"
    private const val KEYMAPS_DIR_NAME = "keymaps"
    private const val MANIFEST_ASSET_NAME = "qemu_bundle_manifest.json"
    private const val MIN_FLASH_SIZE_BYTES = 64L * 1024L * 1024L // Standard 64 MiB AAVMF pflash

    data class PreparedFirmware(
        val qemuBinary: File,
        val efiCodeFile: File,
        val efiVarsFile: File,
        val dataDir: File
    )

    fun qemuBinaryFile(context: Context): File =
        File(context.applicationInfo.nativeLibraryDir, QEMU_BINARY_NAME)

    fun firmwareDir(context: Context): File =
        File(context.filesDir, "firmware").apply { if (!exists()) mkdirs() }

    fun varsDir(context: Context): File =
        File(context.filesDir, "vm_vars").apply { if (!exists()) mkdirs() }

    fun logsDir(context: Context): File =
        File(context.filesDir, "logs").apply { if (!exists()) mkdirs() }

    fun snapshotsDir(context: Context): File =
        File(context.filesDir, "snapshots").apply { if (!exists()) mkdirs() }

    fun socketsDir(context: Context): File =
        File(context.cacheDir, "qmp").apply { if (!exists()) mkdirs() }

    /** Builds a socket file guaranteed to stay under POSIX sun_path limit (107 bytes + NUL). */
    private fun shortSocketFile(context: Context, vmId: String, suffix: String): File {
        val dir = socketsDir(context)
        val direct = File(dir, "$vmId$suffix")
        if (direct.absolutePath.toByteArray(Charsets.UTF_8).size <= QemuArgBuilder.MAX_UNIX_SOCKET_PATH_BYTES) {
            return direct
        }
        val hash = java.security.MessageDigest.getInstance("SHA-1")
            .digest(vmId.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(8)
        return File(dir, "$hash$suffix")
    }

    fun qmpSocketFile(context: Context, vmId: String): File =
        shortSocketFile(context, vmId, ".sock")

    fun vncSocketFile(context: Context, vmId: String): File =
        shortSocketFile(context, vmId, "-v.sock")

    fun audioFifoFile(context: Context, vmId: String): File =
        shortSocketFile(context, vmId, "-a.wav")

    fun tpmSocketFile(context: Context, vmId: String): File =
        shortSocketFile(context, vmId, "-t.sock")

    fun catalogDir(context: Context): File =
        File(context.filesDir, "catalog").apply { if (!exists()) mkdirs() }

    fun hasSwtpmBinary(context: Context): Boolean {
        val f = File(context.applicationInfo.nativeLibraryDir, SWTPM_BINARY_NAME)
        return f.exists() && f.canExecute()
    }

    fun listSnapshotsForVm(context: Context, vmId: String): List<File> {
        val prefix = "$vmId-"
        return snapshotsDir(context)
            .listFiles { f -> f.isFile && f.name.startsWith(prefix) && f.name.endsWith(".vmstate") }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
    }

    fun hasDrmRenderNode(): Boolean = runCatching {
        File("/dev/dri").listFiles { f -> f.name.startsWith("renderD") }?.isNotEmpty() == true
    }.getOrDefault(false)

    fun latestLogFile(context: Context, vmId: String): File =
        File(logsDir(context), "$vmId-latest.log")

    fun varsFileForVm(context: Context, vmId: String): File =
        File(varsDir(context), "$vmId-VARS.fd")

    fun deleteVmArtifacts(context: Context, vmId: String) {
        runCatching { varsFileForVm(context, vmId).delete() }
        runCatching { qmpSocketFile(context, vmId).delete() }
        runCatching { vncSocketFile(context, vmId).delete() }
        runCatching { audioFifoFile(context, vmId).delete() }
        runCatching { latestLogFile(context, vmId).delete() }
        listSnapshotsForVm(context, vmId).forEach { runCatching { it.delete() } }
    }

    fun inspectRuntime(context: Context): QemuRuntimeStatus {
        val qemuFile = qemuBinaryFile(context)
        val exists = qemuFile.exists()
        val executable = exists && qemuFile.canExecute()

        val assetNames = runCatching {
            context.assets.list(ASSETS_FIRMWARE_DIR)?.toSet().orEmpty()
        }.getOrDefault(emptySet())

        val codeBundled = CODE_ASSET_NAME in assetNames
        val varsBundled = VARS_ASSET_NAME in assetNames
        val manifest = readManifest(context, assetNames)
        val drmNode = hasDrmRenderNode()

        val missingReason = when {
            !exists ->
                "Missing $QEMU_BINARY_NAME in nativeLibraryDir. Run GitHub Actions build-apk.yml with bundle_qemu=true."
            !executable ->
                "$QEMU_BINARY_NAME exists but is not executable (check useLegacyPackaging=true / ABI)."
            !codeBundled ->
                "Missing assets/$ASSETS_FIRMWARE_DIR/$CODE_ASSET_NAME (EDK2 AAVMF UEFI firmware)."
            else -> null
        }

        return QemuRuntimeStatus(
            qemuBinaryPath = qemuFile.absolutePath,
            qemuExists = exists,
            qemuExecutable = executable,
            efiCodeBundled = codeBundled,
            efiVarsBundled = varsBundled,
            bundleVersion = manifest?.summary,
            hasVirglSupport = manifest?.hasVirgl ?: false,
            hasVenusSupport = manifest?.hasVenus ?: false,
            hasVirtioSound = manifest?.hasVirtioSound ?: true,
            hasSwtpmBinary = hasSwtpmBinary(context),
            drmRenderNodePresent = drmNode,
            missingReason = missingReason
        )
    }

    /**
     * Copies bundled EDK2 code/vars into app-private storage if missing and clones a dedicated
     * writable VARS pflash image for [vmId] so UEFI boot entries persist per VM.
     */
    fun prepareForVm(context: Context, vmId: String): Result<PreparedFirmware> = runCatching {
        val status = inspectRuntime(context)
        require(status.isReady) {
            status.missingReason ?: "QEMU runtime or EDK2 firmware is not ready."
        }

        val codeTarget = File(firmwareDir(context), CODE_ASSET_NAME)
        if (!codeTarget.exists() || codeTarget.length() == 0L) {
            copyAssetAtomically(context, "$ASSETS_FIRMWARE_DIR/$CODE_ASSET_NAME", codeTarget)
            ensurePflashSize(codeTarget, codeTarget.length().coerceAtLeast(MIN_FLASH_SIZE_BYTES))
            codeTarget.setReadOnly()
        }

        val varsTarget = varsFileForVm(context, vmId)
        if (!varsTarget.exists() || varsTarget.length() == 0L) {
            if (status.efiVarsBundled) {
                copyAssetAtomically(context, "$ASSETS_FIRMWARE_DIR/$VARS_ASSET_NAME", varsTarget)
                ensurePflashSize(varsTarget, codeTarget.length())
            } else {
                // Blank zero-filled writable flash matching QEMU_EFI.fd pflash geometry
                varsTarget.parentFile?.mkdirs()
                java.io.RandomAccessFile(varsTarget, "rw").use { raf ->
                    raf.setLength(codeTarget.length())
                }
            }
        }

        val fwDir = firmwareDir(context)
        val romTarget = File(fwDir, VIRTIO_ROM_ASSET_NAME)
        if (VIRTIO_ROM_ASSET_NAME in runCatching { context.assets.list(ASSETS_FIRMWARE_DIR)?.toSet().orEmpty() }.getOrDefault(emptySet()) &&
            (!romTarget.exists() || romTarget.length() == 0L)
        ) {
            copyAssetAtomically(context, "$ASSETS_FIRMWARE_DIR/$VIRTIO_ROM_ASSET_NAME", romTarget)
        }

        val keymapAssets = runCatching {
            context.assets.list("$ASSETS_FIRMWARE_DIR/$KEYMAPS_DIR_NAME").orEmpty()
        }.getOrDefault(emptyArray())
        if (keymapAssets.isNotEmpty()) {
            val kmDir = File(fwDir, KEYMAPS_DIR_NAME).apply { if (!exists()) mkdirs() }
            keymapAssets.forEach { kmName ->
                val kmTarget = File(kmDir, kmName)
                if (!kmTarget.exists() || kmTarget.length() == 0L) {
                    copyAssetAtomically(context, "$ASSETS_FIRMWARE_DIR/$KEYMAPS_DIR_NAME/$kmName", kmTarget)
                }
            }
        }

        PreparedFirmware(
            qemuBinary = File(status.qemuBinaryPath),
            efiCodeFile = codeTarget,
            efiVarsFile = varsTarget,
            dataDir = fwDir
        )
    }

    private fun copyAssetAtomically(context: Context, assetPath: String, target: File) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        context.assets.open(assetPath).use { input ->
            FileOutputStream(tmp).use { output ->
                input.copyTo(output, bufferSize = 64 * 1024)
            }
        }
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    /**
     * AAVMF QEMU virt pflash requires CODE and VARS images to be exact multiples of 64 MiB
     * (matching QEMU's flash bank size) or equal to the firmware bank size.
     */
    private fun ensurePflashSize(file: File, targetBytes: Long) {
        if (file.length() >= targetBytes) return
        java.io.RandomAccessFile(file, "rw").use { raf ->
            raf.setLength(targetBytes)
        }
    }

    private data class BundleManifest(
        val summary: String,
        val hasVirgl: Boolean,
        val hasVenus: Boolean,
        val hasVirtioSound: Boolean
    )

    private fun readManifest(context: Context, assetNames: Set<String>): BundleManifest? {
        if (MANIFEST_ASSET_NAME !in assetNames) return null
        return runCatching {
            val raw = context.assets.open("$ASSETS_FIRMWARE_DIR/$MANIFEST_ASSET_NAME")
                .bufferedReader()
                .use { it.readText() }
            val json = JSONObject(raw)
            val qemuVer = json.optString("qemu_version").ifBlank { "unknown" }
            val edkVer = json.optString("edk2_version").ifBlank { "unknown" }
            val libs = json.optInt("bundled_so_count", 0)
            val variant = json.optString("package_variant").ifBlank { "headless" }
            BundleManifest(
                summary = "QEMU $qemuVer ($variant) • EDK2 $edkVer • $libs libs",
                hasVirgl = json.optBoolean("has_virgl_support", false),
                hasVenus = json.optBoolean("has_venus_support", false),
                hasVirtioSound = json.optBoolean("has_virtio_sound", true)
            )
        }.getOrNull()
    }
}
