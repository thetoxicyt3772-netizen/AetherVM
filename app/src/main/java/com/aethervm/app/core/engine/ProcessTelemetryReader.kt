package com.aethervm.app.core.engine

import android.system.Os
import android.system.OsConstants
import java.io.File

/**
 * Reads real CPU load (%) and resident RAM usage (MB) for AetherVM's own child QEMU process
 * directly from `/proc/<pid>/stat` and `/proc/<pid>/status` (works non-root under app UID).
 * Parsing helpers are kept pure so unit tests run directly on the JVM.
 */
class ProcessTelemetryReader {

    private var prevTicks: Long = -1L
    private var prevSampleNs: Long = 0L

    private val clkTck: Long by lazy {
        runCatching { Os.sysconf(OsConstants._SC_CLK_TCK) }.getOrDefault(100L).coerceAtLeast(1L)
    }

    @Synchronized
    fun reset() {
        prevTicks = -1L
        prevSampleNs = 0L
    }

    data class ProcessSample(
        val cpuPercent: Float,
        val rssMb: Long
    )

    @Synchronized
    fun sample(pid: Int, hostCores: Int): ProcessSample {
        if (pid <= 0) return ProcessSample(0f, 0L)
        val nowNs = System.nanoTime()
        val statText = runCatching { File("/proc/$pid/stat").readText() }.getOrNull()
        val ticks = statText?.let(::parseProcStatTicks) ?: -1L

        val cpuPct = if (ticks >= 0L && prevTicks >= 0L && prevSampleNs > 0L) {
            computeCpuPercent(
                deltaTicks = ticks - prevTicks,
                elapsedNs = nowNs - prevSampleNs,
                clockTicksPerSec = clkTck,
                hostCores = hostCores
            )
        } else {
            0f
        }

        if (ticks >= 0L) {
            prevTicks = ticks
            prevSampleNs = nowNs
        }

        val rssMb = readVmRssMbStreaming(pid)
        return ProcessSample(cpuPercent = cpuPct, rssMb = rssMb)
    }

    private fun readVmRssMbStreaming(pid: Int): Long = runCatching {
        File("/proc/$pid/status").bufferedReader().useLines { lines ->
            val rssLine = lines.firstOrNull { it.startsWith("VmRSS:") } ?: return@useLines 0L
            parseVmRssMb(rssLine)
        }
    }.getOrDefault(0L)

    companion object {
        /**
         * Returns `utime + stime` CPU ticks from a `/proc/<pid>/stat` line.
         * Safely skips the comm field inside `(...)` even if the name contains spaces or parens.
         */
        fun parseProcStatTicks(statLine: String): Long? {
            val closeIdx = statLine.lastIndexOf(')')
            if (closeIdx < 0 || closeIdx + 2 >= statLine.length) return null
            val fields = statLine.substring(closeIdx + 2).trim().split(Regex("\\s+"))
            // After comm + ')': index 0 is state (field 3), 11 is utime (field 14), 12 is stime (field 15).
            if (fields.size <= 12) return null
            val utime = fields[11].toLongOrNull() ?: return null
            val stime = fields[12].toLongOrNull() ?: return null
            return utime + stime
        }

        /** Parses `VmRSS:` (in kB) from `/proc/<pid>/status` and converts to MiB. */
        fun parseVmRssMb(statusText: String): Long {
            val line = statusText.lineSequence()
                .firstOrNull { it.startsWith("VmRSS:") } ?: return 0L
            val kb = Regex("""(\d+)""").find(line)?.groupValues?.get(1)?.toLongOrNull() ?: return 0L
            return kb / 1024L
        }

        /** Computes total-device normalized CPU percentage in [0f, 100f]. */
        fun computeCpuPercent(
            deltaTicks: Long,
            elapsedNs: Long,
            clockTicksPerSec: Long,
            hostCores: Int
        ): Float {
            if (deltaTicks <= 0L || elapsedNs <= 0L || clockTicksPerSec <= 0L) return 0f
            val cpuSec = deltaTicks.toDouble() / clockTicksPerSec.toDouble()
            val wallSec = elapsedNs.toDouble() / 1_000_000_000.0
            val cores = hostCores.coerceAtLeast(1).toDouble()
            return ((cpuSec / wallSec) / cores * 100.0).toFloat().coerceIn(0f, 100f)
        }
    }
}
