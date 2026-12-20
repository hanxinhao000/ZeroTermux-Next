package dev.zerotermux.environment.data

import dev.zerotermux.environment.TermuxGuestPaths
import java.io.File
import java.nio.file.Files

/** What a guest path names inside one environment. */
internal sealed interface GuestLookup {
    /** The path names an entry that exists inside the environment. */
    data class Existing(val file: File) : GuestLookup

    /** The last component is missing but its parent exists, so a write may create it. */
    data class Creatable(val file: File) : GuestLookup

    /** A component on the way does not exist or is not a directory. */
    data object Missing : GuestLookup

    /**
     * The path leaves the environment, names another root, or loops through symbolic links.
     * Callers report it as a permission failure, the same answer the official plugins give
     * for a path they may not open.
     */
    data object Refused : GuestLookup
}

/**
 * Resolves a path as an environment sees it to the real file inside [environmentDir]: the
 * guest's files directory is the environment's `files/`, its cache the environment's `tcache/`.
 *
 * Symbolic links are followed one component at a time, so a link can point inside the
 * environment (its absolute targets written with the guest prefix are mapped back) but never
 * outside it: a target that names a host path, or a `..` above the root, is refused. Relative
 * paths resolve against [workingDirectory], a guest path. A missing component is reported
 * as missing, not created, so a read never leaves a trace.
 */
internal class GuestPathLookup(private val environmentDir: File) {

    private class Root(val guest: String, val host: File)

    private val roots = listOf(
        Root(TermuxGuestPaths.FILES, File(environmentDir, "files")),
        Root(TermuxGuestPaths.CACHE, File(environmentDir, "tcache")),
    )

    fun lookup(path: String, workingDirectory: String = TermuxGuestPaths.HOME): GuestLookup {
        val absolute = if (path.startsWith("/")) path else "${workingDirectory.trimEnd('/')}/$path"
        val root = rootOf(absolute) ?: return GuestLookup.Refused
        val rest = absolute.substring(root.guest.length).split('/')
        return walk(root.host, rest)
    }

    /** The root whose guest prefix is [path] or a directory above it, matched by whole components. */
    private fun rootOf(path: String): Root? = roots.firstOrNull { root ->
        path == root.guest || path.startsWith(root.guest + "/")
    }

    private fun walk(rootHost: File, components: List<String>): GuestLookup {
        var boundary = rootHost
        var current = rootHost
        val pending = ArrayDeque(components)
        var hops = 0
        while (pending.isNotEmpty()) {
            val name = pending.removeFirst()
            if (name.isEmpty() || name == ".") continue
            if (name == "..") {
                // The boundary is the root of the guest path being walked; climbing past it
                // would name a directory the environment cannot see.
                if (current == boundary) return GuestLookup.Refused
                current = checkNotNull(current.parentFile)
                continue
            }
            val candidate = File(current, name)
            if (Files.isSymbolicLink(candidate.toPath())) {
                hops++
                if (hops > MAX_LINKS) return GuestLookup.Refused
                val target = Files.readSymbolicLink(candidate.toPath()).toString()
                val targetParts = if (target.startsWith("/")) {
                    val root = rootOf(target) ?: return GuestLookup.Refused
                    boundary = root.host
                    current = root.host
                    target.substring(root.guest.length).split('/')
                } else {
                    target.split('/')
                }
                // The target's components are walked before the rest of the path.
                for (part in targetParts.asReversed()) pending.addFirst(part)
                continue
            }
            if (pending.isEmpty()) {
                return if (candidate.exists()) GuestLookup.Existing(candidate) else GuestLookup.Creatable(candidate)
            }
            if (!candidate.isDirectory) return GuestLookup.Missing
            current = candidate
        }
        return GuestLookup.Existing(current)
    }

    private companion object {
        /** The limit Linux applies to chains of links (ELOOP). */
        const val MAX_LINKS = 40
    }
}
