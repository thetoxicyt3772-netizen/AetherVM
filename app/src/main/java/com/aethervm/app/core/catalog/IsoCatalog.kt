package com.aethervm.app.core.catalog

import com.aethervm.app.core.storage.SafIsoPicker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class CatalogImage(
    val id: String,
    val title: String,
    val flavor: String,
    val version: String,
    val fileName: String,
    val url: String,
    val sizeBytes: Long,
    val sha256: String
)

enum class DownloadStatus {
    IDLE,
    DOWNLOADING,
    VERIFYING,
    READY,
    PAUSED,
    ERROR
}

data class DownloadProgress(
    val imageId: String,
    val status: DownloadStatus = DownloadStatus.IDLE,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val error: String? = null
)

/**
 * Fetches live official ARM64 open-source Linux images (Alpine Virtual & Standard)
 * directly from Alpine's CDN manifest, with HTTP Range resume, cancel support,
 * storage preflight checks, and mandatory SHA256 integrity verification.
 */
object IsoCatalog {

    const val ALPINE_RELEASES_BASE = "https://dl-cdn.alpinelinux.org/alpine/latest-stable/releases/aarch64/"
    const val ALPINE_MANIFEST_URL = "${ALPINE_RELEASES_BASE}latest-releases.yaml"
    private const val MIN_EXTRA_STORAGE_BYTES = 512L * 1024L * 1024L // Keep 512 MiB free

    suspend fun fetchLiveCatalog(): Result<List<CatalogImage>> = withContext(Dispatchers.IO) {
        runCatching {
            val conn = (URL(ALPINE_MANIFEST_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 10_000
                requestMethod = "GET"
            }
            val yaml = try {
                if (conn.responseCode !in 200..299) {
                    error("HTTP ${conn.responseCode} fetching Alpine release manifest.")
                }
                conn.inputStream.bufferedReader().use { it.readText() }
            } finally {
                conn.disconnect()
            }
            parseAlpineYaml(yaml)
        }
    }

    /** Pure-Kotlin parser for Alpine Linux `latest-releases.yaml` (unit-tested on JVM). */
    fun parseAlpineYaml(yaml: String): List<CatalogImage> {
        val entries = mutableListOf<CatalogImage>()
        val allowedFlavors = setOf("alpine-virt", "alpine-standard")
        val blocks = yaml.split(Regex("(?m)^-\\s+")).drop(1)

        for (block in blocks) {
            val fields = mutableMapOf<String, String>()
            block.lines().forEach { line ->
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val key = line.substring(0, idx).trim()
                    val value = line.substring(idx + 1).trim().trim('"', '\'')
                    fields[key] = value
                }
            }
            val flavor = fields["flavor"].orEmpty()
            val fileName = fields["file"].orEmpty()
            val sha256 = fields["sha256"].orEmpty()
            val size = fields["size"]?.toLongOrNull() ?: -1L
            val version = fields["version"].orEmpty()
            val title = fields["title"].orEmpty().ifBlank { flavor }

            if (flavor in allowedFlavors && fileName.endsWith(".iso") && sha256.length == 64 && size > 0L) {
                entries += CatalogImage(
                    id = "$flavor-$version",
                    title = "$title $version (ARM64)",
                    flavor = flavor,
                    version = version,
                    fileName = fileName,
                    url = ALPINE_RELEASES_BASE + fileName,
                    sizeBytes = size,
                    sha256 = sha256.lowercase()
                )
            }
        }
        return entries
    }

    fun targetFile(catalogDir: File, image: CatalogImage): File = File(catalogDir, image.fileName)
    fun partFile(catalogDir: File, image: CatalogImage): File = File(catalogDir, "${image.fileName}.part")

    suspend fun downloadWithResume(
        image: CatalogImage,
        catalogDir: File,
        availableBytes: Long,
        onProgress: (DownloadProgress) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            catalogDir.mkdirs()
            val finalFile = targetFile(catalogDir, image)
            if (finalFile.exists() && finalFile.length() == image.sizeBytes) {
                if (computeSha256(finalFile).equals(image.sha256, ignoreCase = true)) {
                    onProgress(DownloadProgress(image.id, DownloadStatus.READY, image.sizeBytes, image.sizeBytes))
                    return@runCatching finalFile
                }
                finalFile.delete()
            }

            val part = partFile(catalogDir, image)
            val existingBytes = if (part.exists()) part.length() else 0L
            val remainingBytes = (image.sizeBytes - existingBytes).coerceAtLeast(0L)
            if (availableBytes < remainingBytes + MIN_EXTRA_STORAGE_BYTES) {
                error(
                    "Need ${SafIsoPicker.formatBytes(remainingBytes + MIN_EXTRA_STORAGE_BYTES)} free " +
                        "(only ${SafIsoPicker.formatBytes(availableBytes)} available)."
                )
            }

            val conn = (URL(image.url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 20_000
                requestMethod = "GET"
                if (existingBytes > 0L) {
                    setRequestProperty("Range", "bytes=$existingBytes-")
                }
            }

            try {
                val code = conn.responseCode
                val append = (code == HttpURLConnection.HTTP_PARTIAL && existingBytes > 0L)
                if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                    error("HTTP $code downloading ${image.fileName}")
                }
                var downloaded = if (append) existingBytes else 0L
                val total = if (image.sizeBytes > 0L) image.sizeBytes else conn.contentLengthLong + downloaded

                conn.inputStream.use { input ->
                    FileOutputStream(part, append).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var lastEmitMs = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buffer)
                            if (n < 0) break
                            output.write(buffer, 0, n)
                            downloaded += n
                            val now = System.currentTimeMillis()
                            if (now - lastEmitMs > 150L || downloaded >= total) {
                                onProgress(DownloadProgress(image.id, DownloadStatus.DOWNLOADING, downloaded, total))
                                lastEmitMs = now
                            }
                        }
                    }
                }
            } finally {
                conn.disconnect()
            }

            onProgress(DownloadProgress(image.id, DownloadStatus.VERIFYING, image.sizeBytes, image.sizeBytes))
            val actualSha = computeSha256(part)
            if (!actualSha.equals(image.sha256, ignoreCase = true)) {
                part.delete()
                error("SHA256 mismatch! Expected ${image.sha256.take(12)}…, got ${actualSha.take(12)}…. File deleted.")
            }

            if (finalFile.exists()) finalFile.delete()
            if (!part.renameTo(finalFile)) {
                part.copyTo(finalFile, overwrite = true)
                part.delete()
            }
            onProgress(DownloadProgress(image.id, DownloadStatus.READY, image.sizeBytes, image.sizeBytes))
            finalFile
        }
    }

    fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { fis ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = fis.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
