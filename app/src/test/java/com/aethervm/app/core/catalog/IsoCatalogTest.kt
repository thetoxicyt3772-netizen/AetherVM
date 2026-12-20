package com.aethervm.app.core.catalog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class IsoCatalogTest {

    @Test
    fun parsesOfficialAlpineAarch64YamlEntries() {
        val sample = """
            - title: Standard
              desc: Alpine as it was intended.
              branch: v3.21
              arch: aarch64
              version: 3.21.2
              flavor: alpine-standard
              file: alpine-standard-3.21.2-aarch64.iso
              size: 268435456
              sha256: 0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef
            - title: Virtual
              desc: Similar to standard, slim kernel.
              branch: v3.21
              arch: aarch64
              version: 3.21.2
              flavor: alpine-virt
              file: alpine-virt-3.21.2-aarch64.iso
              size: 62914560
              sha256: fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210
            - title: Raspberry Pi
              flavor: alpine-rpi
              file: alpine-rpi-3.21.2-aarch64.tar.gz
              size: 12345678
              sha256: aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
        """.trimIndent()

        val parsed = IsoCatalog.parseAlpineYaml(sample)
        assertEquals(2, parsed.size)
        assertEquals("alpine-standard", parsed[0].flavor)
        assertTrue(parsed[0].url.endsWith("alpine-standard-3.21.2-aarch64.iso"))
        assertEquals("alpine-virt", parsed[1].flavor)
        assertEquals(62914560L, parsed[1].sizeBytes)
    }
}
