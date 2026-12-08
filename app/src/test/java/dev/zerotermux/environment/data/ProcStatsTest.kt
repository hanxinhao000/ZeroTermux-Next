package dev.zerotermux.environment.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProcStatsTest {

    @Test
    fun `proc stat parses pid fields after a comm containing spaces and parens`() {
        // comm "(my proc)" contains a space and parens; the real fields follow the last ')'.
        val line = "1234 (my proc) S 1 1234 1234 0 -1 4194304 100 0 0 0 30 20 0 0 20 0 1 0 987654 " +
            "0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0"
        val entry = parseProcStat(line)
        assertEquals(1, entry?.ppid)
        // utime=30, stime=20 -> 50 jiffies
        assertEquals(50L, entry?.cpuJiffies)
    }

    @Test
    fun `proc stat rejects truncated lines`() {
        assertNull(parseProcStat("12 (sh) S 1 2"))
        assertNull(parseProcStat("not a stat line"))
    }

    @Test
    fun `vm rss parses kilobytes into bytes`() {
        val status = "Name:\tbash\nState:\tS\nVmRSS:\t  1234 kB\nThreads:\t1\n"
        assertEquals(1234L * 1024, parseVmRssBytes(status))
        assertNull(parseVmRssBytes("Name:\tbash\n"))
    }

    @Test
    fun `process tree collects descendants and roots`() {
        // 100 is the session shell; 200/201 its children; 300 unrelated.
        val table = mapOf(
            100 to ProcEntry(ppid = 1, cpuJiffies = 0),
            200 to ProcEntry(ppid = 100, cpuJiffies = 0),
            201 to ProcEntry(ppid = 200, cpuJiffies = 0),
            300 to ProcEntry(ppid = 1, cpuJiffies = 0),
        )
        assertEquals(setOf(100, 200, 201), processTree(setOf(100), table))
        assertEquals(setOf(100, 200, 201, 300), processTree(setOf(100, 300), table))
        assertEquals(emptySet<Int>(), processTree(emptySet(), table))
    }

    @Test
    fun `cpu percent divides jiffies by wall time`() {
        // 100 jiffies = 1 second of CPU over a 2 second wall window -> 50% of one core.
        assertEquals(50f, cpuPercent(0, 100, 2000), 0.01f)
        assertEquals(0f, cpuPercent(100, 100, 2000), 0.01f)
        assertEquals(0f, cpuPercent(200, 100, 2000), 0.01f)
        assertEquals(0f, cpuPercent(0, 100, 0), 0.01f)
    }
}
