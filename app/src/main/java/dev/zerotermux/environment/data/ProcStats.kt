package dev.zerotermux.environment.data

import java.io.File

/**
 * Reads the process facts an environment's activity panel needs from /proc. The parsing is pure
 * so JVM tests cover it; [ProcSampler] is the thin file-IO layer on top.
 *
 * Android kernels report times in USER_HZ ticks, which is 100 on every Android kernel; the
 * constant is named so a platform that ever differs is a one-line change.
 */
internal const val PROC_CLOCK_TICK = 100L

/**
 * The fields of /proc/<pid>/stat the sampler uses, pulled out of the line. [cpuJiffies] is
 * utime + stime: the process's own CPU time, not its children's — the process tree walk adds
 * those separately.
 */
internal data class ProcEntry(val ppid: Int, val cpuJiffies: Long)

/**
 * Parses one /proc/<pid>/stat line. The comm field is wrapped in parentheses and may itself
 * contain spaces and parentheses, so the split happens after the LAST ')'. Returns null for
 * anything that does not have the expected shape.
 */
internal fun parseProcStat(text: String): ProcEntry? {
    val close = text.lastIndexOf(')')
    if (close < 0) return null
    val fields = text.substring(close + 1).trim().split(' ')
    // fields[0] is state; ppid is field 2 of stat (index 1 here), utime/stime are fields 14/15
    // (indexes 11/12 here) — see proc(5).
    if (fields.size <= 12) return null
    val ppid = fields[1].toIntOrNull() ?: return null
    val utime = fields[11].toLongOrNull() ?: return null
    val stime = fields[12].toLongOrNull() ?: return null
    return ProcEntry(ppid = ppid, cpuJiffies = utime + stime)
}

/** VmRSS from /proc/<pid>/status text, in bytes; null when the line is absent or unreadable. */
internal fun parseVmRssBytes(statusText: String): Long? {
    val kb = statusText.lineSequence()
        .firstOrNull { it.startsWith("VmRSS:") }
        ?.substringAfter(':')
        ?.trim()
        ?.substringBefore(' ')
        ?.toLongOrNull()
        ?: return null
    return kb * 1024
}

/**
 * The pids that belong to the trees rooted at [rootPids], roots included. [table] maps every
 * live pid to its parent; a pid whose parent is missing (kernel threads, races) simply attaches
 * nowhere.
 */
internal fun processTree(rootPids: Set<Int>, table: Map<Int, ProcEntry>): Set<Int> {
    if (rootPids.isEmpty()) return emptySet()
    val children = HashMap<Int, MutableList<Int>>()
    table.forEach { (pid, entry) -> children.getOrPut(entry.ppid) { mutableListOf() } += pid }
    val result = HashSet<Int>(rootPids.size * 2)
    val queue = ArrayDeque(rootPids)
    while (queue.isNotEmpty()) {
        val pid = queue.removeFirst()
        if (!result.add(pid)) continue
        children[pid]?.let(queue::addAll)
    }
    return result
}

/**
 * CPU percent of one core between two jiffies readings [wallDeltaMs] apart:
 * proc-seconds / wall-seconds * 100. A single saturated core reads ~100; two read ~200.
 */
internal fun cpuPercent(prevJiffies: Long, curJiffies: Long, wallDeltaMs: Long): Float {
    if (wallDeltaMs <= 0 || curJiffies < prevJiffies) return 0f
    val procSeconds = (curJiffies - prevJiffies).toDouble() / PROC_CLOCK_TICK
    val wallSeconds = wallDeltaMs / 1000.0
    return (procSeconds / wallSeconds * 100.0).toFloat()
}

/**
 * The /proc file-IO side of the sampler. One [processTable] pass reads every live process's
 * stat — a few hundred small files, a few tens of milliseconds on device — which is cheap
 * enough for the two-second activity cadence.
 */
internal class ProcSampler(private val procDir: File = File("/proc")) {

    /** pid → entry for every process whose stat could be read; zombies and races drop out. */
    fun processTable(): Map<Int, ProcEntry> {
        val table = HashMap<Int, ProcEntry>()
        val dirs = procDir.listFiles() ?: return table
        for (dir in dirs) {
            val pid = dir.name.toIntOrNull() ?: continue
            val stat = runCatching { File(dir, "stat").readText() }.getOrNull() ?: continue
            val entry = parseProcStat(stat) ?: continue
            table[pid] = entry
        }
        return table
    }

    /** Resident memory of [pid] in bytes; null when its status cannot be read. */
    fun rssBytes(pid: Int): Long? =
        runCatching { File(procDir, "$pid/status").readText() }.getOrNull()?.let(::parseVmRssBytes)
}
