package dev.zerotermux.terminal.data

import java.io.File
import java.io.IOException

/**
 * The host directory a session's foreground work runs in, or null when it cannot be read.
 *
 * Official termux-app reads the shell's cwd from `/proc/<shell>/cwd` for a new session. Here
 * the shell runs under PRoot, and the process the person works in is whatever holds the
 * terminal's foreground: the foreground process group of the pty, read from the stat of the
 * engine process that owns the pty. A process that has exited has no working directory to
 * copy, so it is never read.
 */
internal fun foregroundHostDirectory(
    exited: Boolean,
    pid: Int,
    readStat: (Int) -> String?,
    readCwd: (Int) -> String?,
): String? {
    if (exited) return null
    val stat = readStat(pid) ?: return null
    val group = foregroundProcessGroup(stat) ?: return null
    return readCwd(group)
}

/**
 * The foreground process group (the `tpgid` field) of a `/proc/<pid>/stat` line, or null when
 * the process has no controlling terminal (tpgid is -1 or 0).
 */
internal fun foregroundProcessGroup(stat: String): Int? {
    // The command name sits in parentheses and may hold spaces or ')', so the fields
    // start after the last ')'. What follows is: state ppid pgrp session tty_nr tpgid.
    val fields = stat.substring(stat.lastIndexOf(')') + 1).trim().split(' ')
    val tpgid = fields.getOrNull(5)?.toIntOrNull() ?: return null
    return tpgid.takeIf { it > 0 }
}

/** The stat line of [pid] from procfs, or null when it is gone or unreadable. */
internal fun readProcStat(pid: Int): String? = try {
    File("/proc/$pid/stat").readText()
} catch (e: IOException) {
    null
}

/** The directory [pid] works in, resolved from its procfs cwd link; null when unreadable. */
internal fun readProcCwd(pid: Int): String? = try {
    File("/proc/$pid/cwd").canonicalPath
} catch (e: IOException) {
    null
}

/**
 * The start directory of a session opened from [sourceSession]: the directory that session's
 * work is in, or null when there is no current session (the caller then uses the
 * environment's default working directory).
 */
internal fun newSessionDirectory(sourceSession: Long?, directoryOf: (Long) -> String?): String? =
    sourceSession?.let(directoryOf)
