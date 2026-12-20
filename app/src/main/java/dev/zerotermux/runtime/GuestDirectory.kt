package dev.zerotermux.runtime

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
