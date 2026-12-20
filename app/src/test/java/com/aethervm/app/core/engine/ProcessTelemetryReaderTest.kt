package com.aethervm.app.core.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProcessTelemetryReaderTest {

    @Test
    fun parsesProcStatTicksSafelyWithSpacesAndParensInComm() {
        // fields 1..15 where comm contains spaces & nested parens, utime=120, stime=80
        val line = "12345 (qemu (arm64)) R 1 12345 12345 0 -1 4194304 100 0 0 0 120 80 0 0 20 0 4 0"
        assertEquals(200L, ProcessTelemetryReader.parseProcStatTicks(line))
    }

    @Test
    fun returnsNullOnMalformedOrIncompleteProcStat() {
        assertNull(ProcessTelemetryReader.parseProcStatTicks(""))
        assertNull(ProcessTelemetryReader.parseProcStatTicks("12345 incomplete"))
        assertNull(ProcessTelemetryReader.parseProcStatTicks("123 ()"))
        assertNull(ProcessTelemetryReader.parseProcStatTicks("12345 (qemu) R 1 2"))
        // Exactly 12 fields after ')': utime present (index 11), stime missing (index 12)
        assertNull(ProcessTelemetryReader.parseProcStatTicks("1 (qemu) R 1 1 1 0 -1 0 0 0 0 0 120"))
        // Non-numeric utime / stime
        assertNull(ProcessTelemetryReader.parseProcStatTicks("1 (qemu) R 1 1 1 0 -1 0 0 0 0 0 abc 80"))
        assertNull(ProcessTelemetryReader.parseProcStatTicks("1 (qemu) R 1 1 1 0 -1 0 0 0 0 0 120 xyz"))
    }

    @Test
    fun parsesVmRssInMegabytesAndHandlesMalformedLines() {
        val status = """
            Name:   qemu-system-aar
            State:  R (running)
            VmSize: 4194304 kB
            VmRSS:   524288 kB
        """.trimIndent()
        assertEquals(512L, ProcessTelemetryReader.parseVmRssMb(status))
        assertEquals(1L, ProcessTelemetryReader.parseVmRssMb("VmRSS:\t1024 kB\n"))
        assertEquals(0L, ProcessTelemetryReader.parseVmRssMb("VmRSS:\t512 kB\n"))
        assertEquals(0L, ProcessTelemetryReader.parseVmRssMb("VmRSS: N/A kB\n"))
        assertEquals(0L, ProcessTelemetryReader.parseVmRssMb("Name: idle\n"))
    }

    @Test
    fun computesNormalizedCpuPercentAndHandlesInvalidInputs() {
        // 200 ticks at 100 Hz = 2.0 CPU-sec over 1.0 wall-sec on 4 cores = 50%
        val pct = ProcessTelemetryReader.computeCpuPercent(
            deltaTicks = 200L,
            elapsedNs = 1_000_000_000L,
            clockTicksPerSec = 100L,
            hostCores = 4
        )
        assertEquals(50f, pct, 0.01f)

        // Zero / negative deltas, elapsed time, and clock ticks
        assertEquals(0f, ProcessTelemetryReader.computeCpuPercent(0L, 1_000_000_000L, 100L, 4), 0.001f)
        assertEquals(0f, ProcessTelemetryReader.computeCpuPercent(-50L, 1_000_000_000L, 100L, 4), 0.001f)
        assertEquals(0f, ProcessTelemetryReader.computeCpuPercent(100L, 0L, 100L, 4), 0.001f)
        assertEquals(0f, ProcessTelemetryReader.computeCpuPercent(100L, -100L, 100L, 4), 0.001f)
        assertEquals(0f, ProcessTelemetryReader.computeCpuPercent(100L, 1_000_000_000L, 0L, 4), 0.001f)
        assertEquals(0f, ProcessTelemetryReader.computeCpuPercent(100L, 1_000_000_000L, -10L, 4), 0.001f)

        // hostCores <= 0 clamps safely to 1 (no divide-by-zero)
        assertEquals(50f, ProcessTelemetryReader.computeCpuPercent(50L, 1_000_000_000L, 100L, 0), 0.01f)
        assertEquals(50f, ProcessTelemetryReader.computeCpuPercent(50L, 1_000_000_000L, 100L, -4), 0.01f)

        // Upper clamp
        assertEquals(100f, ProcessTelemetryReader.computeCpuPercent(5000L, 1_000_000_000L, 100L, 4), 0.001f)
    }

    @Test
    fun sampleHandlesInvalidAndDeadPidsWithoutThrowing() {
        val reader = ProcessTelemetryReader()
        assertEquals(ProcessTelemetryReader.ProcessSample(0f, 0L), reader.sample(pid = -1, hostCores = 4))
        assertEquals(ProcessTelemetryReader.ProcessSample(0f, 0L), reader.sample(pid = 999999, hostCores = 4))
    }
}
