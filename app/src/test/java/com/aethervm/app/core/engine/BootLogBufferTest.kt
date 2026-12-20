package com.aethervm.app.core.engine

import com.aethervm.app.core.model.BootLogLevel
import org.junit.Assert.assertEquals
import org.junit.Test

class BootLogBufferTest {

    @Test
    fun boundsBufferToMaxLinesAndPreservesNewest() {
        val buf = BootLogBuffer(maxLines = 3)
        buf.append(BootLogLevel.INFO, "a", "one")
        buf.append(BootLogLevel.INFO, "a", "two")
        buf.append(BootLogLevel.INFO, "a", "three")
        buf.append(BootLogLevel.SERIAL, "qemu", "four")

        val lines = buf.lines.value
        assertEquals(3, lines.size)
        assertEquals("two", lines.first().message)
        assertEquals("four", lines.last().message)
        assertEquals("four", buf.latestSerialLine())
    }

    @Test
    fun filtersByLevelAndQueryCaseInsensitive() {
        val buf = BootLogBuffer()
        buf.append(BootLogLevel.INFO, "engine", "Starting VM")
        buf.append(BootLogLevel.ERROR, "qemu", "Failed to open EFI image")
        buf.append(BootLogLevel.SERIAL, "qemu", "UEFI Interactive Shell v2.2")

        val errors = BootLogBuffer.filter(buf.lines.value, BootLogLevel.ERROR, "")
        assertEquals(1, errors.size)

        val uefi = BootLogBuffer.filter(buf.lines.value, null, "uefi")
        assertEquals(1, uefi.size)
        assertEquals(BootLogLevel.SERIAL, uefi.first().level)
    }
}
