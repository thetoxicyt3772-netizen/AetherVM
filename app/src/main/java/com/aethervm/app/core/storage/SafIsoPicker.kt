package com.aethervm.app.core.storage

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import com.aethervm.app.core.model.IsoDescriptor
import java.util.Locale

/**
 * Zero-copy Storage Access Framework helper for raw .iso, .img, and .qcow2 media.
 * Persists read permission across reboots and opens ParcelFileDescriptors directly for QEMU.
 */
object SafIsoPicker {

    val mimeTypes: Array<String> = arrayOf(
        "application/octet-stream",
        "application/x-iso9660-image",
        "application/x-cd-image",
        "application/x-raw-disk-image",
        "*/*"
    )

    val supportedExtensions: Set<String> = setOf("iso", "img", "qcow2", "raw")

    fun persistReadPermission(context: Context, uri: Uri, allowWrite: Boolean = false) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
            if (allowWrite) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0
        runCatching {
            context.contentResolver.takePersistableUriPermission(uri, flags)
        }
    }

    fun inspectUri(context: Context, uri: Uri): IsoDescriptor {
        var displayName = uri.lastPathSegment?.substringAfterLast('/') ?: "image.iso"
        var sizeBytes = -1L

        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                        displayName = cursor.getString(nameIdx)
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        sizeBytes = cursor.getLong(sizeIdx)
                    }
                }
            }
        }

        val readable = openReadOnlyFd(context, uri)?.use { true } ?: false
        return IsoDescriptor(
            uriString = uri.toString(),
            displayName = displayName,
            sizeBytes = sizeBytes,
            isReadable = readable
        )
    }

    /**
     * Opens a detached-ready ParcelFileDescriptor in read-only mode (zero copy).
     * Supports both Android SAF `content://` URIs and local catalog `file://` URIs.
     * Caller owns closing the returned descriptor (or handing its fd to QEMU).
     */
    fun openReadOnlyFd(context: Context, uri: Uri): ParcelFileDescriptor? = runCatching {
        if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
            ParcelFileDescriptor.open(
                java.io.File(uri.path!!),
                ParcelFileDescriptor.MODE_READ_ONLY
            )
        } else {
            context.contentResolver.openFileDescriptor(uri, "r")
        }
    }.getOrNull()

    fun hasKnownExtension(displayName: String): Boolean {
        val ext = displayName.substringAfterLast('.', "").lowercase()
        return ext in supportedExtensions
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 0L) return "Unknown size"
        val kb = 1024.0
        val mb = kb * 1024.0
        val gb = mb * 1024.0
        return when {
            bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
            bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
            bytes >= kb -> String.format(Locale.US, "%.0f KB", bytes / kb)
            else -> "$bytes B"
        }
    }
}
