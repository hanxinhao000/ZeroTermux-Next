package dev.zerotermux.runtime

import java.io.File

/**
 * The guest path a host directory appears at inside an engine launch with [binds], or null
 * when no bind holds it. The longest host prefix wins, so a bind nested in another one
 * shows its own guest path. A sibling that only shares a name prefix ("/a/bc" under "/a/b")
 * is not inside the bind.
 */
internal fun guestDirectoryOf(hostDirectory: String, binds: List<ChrootBind>): String? {
    val match = binds
        .filter { bind ->
            val host = bind.hostPath.trimEnd('/')
            // A root bind ("/") trims to an empty prefix, so every absolute path is inside it.
            hostDirectory == host || hostDirectory.startsWith("$host/") || (host.isEmpty() && hostDirectory.startsWith("/"))
        }
        .maxByOrNull { it.hostPath.trimEnd('/').length }
        ?: return null
    val rest = hostDirectory.removePrefix(match.hostPath.trimEnd('/'))
    return match.guestPath.trimEnd('/') + rest
}

/**
 * [binds] as the table [guestDirectoryOf] needs for a directory read from /proc/<pid>/cwd,
 * which names the real host path: /data/data/... for a bind given as /data/user/0/... .
 * A launch without a rootfs has the host root as its guest root, so a directory under no
 * bind is the same path on both sides, which the trailing root entry says (the longest
 * prefix wins, it matches last). An engine that reported no binds stays empty.
 */
internal fun realDirectoryBinds(binds: List<ChrootBind>): List<ChrootBind> =
    if (binds.isEmpty()) {
        binds
    } else {
        binds.map { it.copy(hostPath = File(it.hostPath).canonicalPath) } + ChrootBind("/", "/")
    }
