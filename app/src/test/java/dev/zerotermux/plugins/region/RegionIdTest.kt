package dev.zerotermux.plugins.region

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class RegionIdTest {

    @Test
    fun `two and three segment names parse with their major version`() {
        assertEquals(RegionId("environment.start", 1), RegionId.parse("environment.start@1"))
        assertEquals(RegionId("terminal.colorScheme", 2), RegionId.parse("terminal.colorScheme@2"))
        assertEquals(RegionId("files.transfer.copy", 12), RegionId.parse("files.transfer.copy@12"))
        assertEquals(RegionId("shell.command", 9999), RegionId.parse("shell.command@9999"))
    }

    @Test
    fun `the string form round-trips`() {
        listOf("environment.start@1", "terminal.colorScheme@3", "a.b.c@40").forEach { text ->
            assertEquals(text, RegionId.parse(text).toString())
        }
    }

    @Test
    fun `the domain is the first segment`() {
        assertEquals("terminal", RegionId("terminal.colorScheme", 1).domain)
        assertEquals("files", RegionId("files.transfer.copy", 1).domain)
    }

    @Test
    fun `malformed ids do not parse`() {
        listOf(
            "",
            "environment.start",
            "environment.start@",
            "@1",
            "environment.start@0",
            "environment.start@01",
            "environment.start@-1",
            "environment.start@1.0",
            "environment.start@10000",
            "environment.start@1@2",
            "environment@1",
            "a.b.c.d@1",
            "Environment.start@1",
            "environment.Start@1",
            "1environment.start@1",
            "environment.start-up@1",
            "environment.start_up@1",
            "environment..start@1",
            ".environment.start@1",
            "environment.start.@1",
            "environment.start @1",
            " environment.start@1",
            "environment.start@ 1",
            "environment.stärt@1",
            "a".repeat(45) + ".start@1",
        ).forEach { text ->
            assertNull("\"$text\" must not parse", RegionId.parse(text))
        }
    }

    @Test
    fun `the constructor refuses what parse refuses`() {
        assertThrows(IllegalArgumentException::class.java) { RegionId("environment", 1) }
        assertThrows(IllegalArgumentException::class.java) { RegionId("environment.Start", 1) }
        assertThrows(IllegalArgumentException::class.java) { RegionId("environment.start", 0) }
        assertThrows(IllegalArgumentException::class.java) { RegionId("environment.start", 10_000) }
    }
}
