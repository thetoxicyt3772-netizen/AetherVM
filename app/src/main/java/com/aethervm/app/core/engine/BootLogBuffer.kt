package com.aethervm.app.core.engine

import com.aethervm.app.core.model.BootLogLevel
import com.aethervm.app.core.model.BootLogLine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Thread-safe bounded ring buffer for live QEMU command, QMP, and serial/boot logs.
 * Keeps memory usage small on mobile while optionally mirroring lines to an on-disk log file.
 */
class BootLogBuffer(private val maxLines: Int = 1500) {

    private val lock = Any()
    private val idCounter = AtomicLong(0L)
    private val ring = ArrayDeque<BootLogLine>(maxLines)
    private val _lines = MutableStateFlow<List<BootLogLine>>(emptyList())
    val lines: StateFlow<List<BootLogLine>> = _lines.asStateFlow()

    @Volatile
    private var logFile: File? = null

    fun attachLogFile(file: File?) {
        logFile = file
        if (file != null) {
            runCatching {
                file.parentFile?.mkdirs()
                file.writeText("")
            }
        }
    }

    fun append(
        level: BootLogLevel,
        source: String,
        message: String,
        timestampMs: Long = System.currentTimeMillis()
    ): BootLogLine {
        val cleanMsg = message.replace('\r', ' ').trimEnd()
        val entry = BootLogLine(
            id = idCounter.incrementAndGet(),
            timestampMs = timestampMs,
            level = level,
            source = source,
            message = cleanMsg
        )
        val snapshot: List<BootLogLine>
        synchronized(lock) {
            if (ring.size >= maxLines) {
                ring.removeFirst()
            }
            ring.addLast(entry)
            snapshot = ArrayList(ring)
        }
        _lines.value = snapshot

        logFile?.let { file ->
            runCatching {
                file.appendText(formatLine(entry) + "\n")
            }
        }
        return entry
    }

    fun clear() {
        synchronized(lock) {
            ring.clear()
        }
        _lines.value = emptyList()
    }

    fun latestSerialLine(): String? = synchronized(lock) {
        ring.descendingIterator().asSequence()
            .firstOrNull { it.level == BootLogLevel.SERIAL && it.message.isNotBlank() }
            ?.message
    }

    fun serialLineCount(): Int = synchronized(lock) {
        ring.count { it.level == BootLogLevel.SERIAL }
    }

    fun exportText(): String = synchronized(lock) {
        ring.joinToString(separator = "\n") { formatLine(it) }
    }

    companion object {
        fun filter(
            allLines: List<BootLogLine>,
            levelFilter: BootLogLevel?,
            query: String
        ): List<BootLogLine> {
            val trimmed = query.trim()
            return allLines.filter { line ->
                val matchesLevel = levelFilter == null || line.level == levelFilter
                val matchesQuery = trimmed.isEmpty() ||
                    line.message.contains(trimmed, ignoreCase = true) ||
                    line.source.contains(trimmed, ignoreCase = true)
                matchesLevel && matchesQuery
            }
        }

        fun formatLine(entry: BootLogLine): String {
            val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date(entry.timestampMs))
            return "[$ts] [${entry.level.tag}] [${entry.source}] ${entry.message}"
        }
    }
}
