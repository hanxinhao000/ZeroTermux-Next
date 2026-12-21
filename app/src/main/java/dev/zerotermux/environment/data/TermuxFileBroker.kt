package dev.zerotermux.environment.data

import dev.zerotermux.environment.AmArguments
import dev.zerotermux.environment.TermuxFileAccess
import dev.zerotermux.environment.TermuxFileExtra
import dev.zerotermux.environment.TermuxFileIntents
import dev.zerotermux.environment.TermuxFileTable
import dev.zerotermux.environment.absoluteGuestPath
import java.io.File

/** Grants content URIs to plugins. The Android implementation is [AndroidPluginFileGrants]. */
internal interface PluginFileGrants {
    /** Whether [packageName] is one of this app's own plugins, signed with the same key. */
    fun isOwnPackage(packageName: String): Boolean

    /** The content URI the file provider serves [file] under. [file] must be inside the provider's roots. */
    fun uriFor(file: File): String

    fun grant(packageName: String, uri: String, access: TermuxFileAccess)

    fun revoke(packageName: String, uri: String, access: TermuxFileAccess)
}

/** Runs [action] once after [delayMillis] unless the returned cancel function runs first. */
internal interface LeaseTimer {
    fun schedule(delayMillis: Long, action: () -> Unit): () -> Unit
}

/**
 * Forwards the file arguments of a termux-api call from an environment to a plugin.
 *
 * Each path an extra names (see [TermuxFileTable]) is resolved inside the calling
 * environment, refused when it cannot be reached, and replaced by a content URI. The target
 * plugin receives a read or write grant for exactly those files, under one lease token. The
 * plugin releases the lease after it has opened the files (the release intent); the lease
 * timer revokes it when the plugin never does, so a grant never outlives the call.
 */
internal class TermuxFileBroker(
    private val grants: PluginFileGrants,
    private val timer: LeaseTimer,
    private val nextToken: () -> String,
    private val leaseMillis: Long = LEASE_MILLIS,
) {
    private class Grant(val uri: String, val access: TermuxFileAccess)

    private class Lease(val pluginPackage: String, val grants: List<Grant>, val cancel: () -> Unit)

    /**
     * A file extra of the call: its extra, the index of its value in the arguments, the path as
     * named, and the absolute path the plugin prints for it.
     */
    private class Named(val extra: TermuxFileExtra, val index: Int, val path: String, val shown: String)

    private val leases = HashMap<String, Lease>()

    /** The outcome of [forward]: the arguments to send on, or the output a refused call gets. */
    sealed interface Forwarded {
        data class Ready(val args: List<String>) : Forwarded

        /** The call was not sent. [output] is what the caller prints, as the official client does. */
        data class Refused(val output: String) : Forwarded
    }

    /**
     * Rewrites the file extras of the `am` arguments [args] for the calling environment at
     * [environmentDir]. Relative paths resolve against [workingDirectory], a guest path.
     */
    @Synchronized
    fun forward(args: List<String>, environmentDir: File, workingDirectory: String): Forwarded {
        val method = AmArguments.stringExtraValueIndex(args, TermuxFileTable.METHOD_EXTRA)
            ?.let { args[it] } ?: return Forwarded.Ready(args)
        val extras = TermuxFileTable.BY_METHOD[method] ?: return Forwarded.Ready(args)
        val named = extras.mapNotNull { extra ->
            AmArguments.stringExtraValueIndex(args, extra.key)?.let { index ->
                Named(extra, index, args[index], absoluteGuestPath(args[index], workingDirectory))
            }
        }
        if (named.isEmpty()) return Forwarded.Ready(args)

        val pluginPackage = AmArguments.targetPackage(args)
        if (pluginPackage == null || !grants.isOwnPackage(pluginPackage)) {
            return Forwarded.Refused(refusal(NOT_A_PLUGIN, pluginPackage.orEmpty()))
        }

        val lookup = GuestPathLookup(environmentDir)
        val resolved = ArrayList<Pair<Named, Grant>>(named.size)
        for (file in named) {
            when (val outcome = resolve(lookup, file.path, workingDirectory, file.extra.access)) {
                is Resolution.Ok -> resolved += file to Grant(grants.uriFor(outcome.file), file.extra.access)
                is Resolution.Failed -> return Forwarded.Refused(outcome.output)
            }
        }

        val token = nextToken()
        val grantList = resolved.map { it.second }
        val rewritten = args.toMutableList()
        for ((file, grant) in resolved) rewritten[file.index] = grant.uri
        for ((file, _) in resolved) {
            rewritten += listOf("--es", TermuxFileIntents.PATH_EXTRA_PREFIX + file.extra.key, file.shown)
        }
        rewritten += listOf("--es", TermuxFileIntents.LEASE_EXTRA, token)

        val cancel = timer.schedule(leaseMillis) { release(token) }
        leases[token] = Lease(pluginPackage, grantList, cancel)
        grantList.forEach { grants.grant(pluginPackage, it.uri, it.access) }
        return Forwarded.Ready(rewritten)
    }

    /** Revokes the grants of [token]; a token that is not live (already released or expired) does nothing. */
    @Synchronized
    fun release(token: String) {
        val lease = leases.remove(token) ?: return
        lease.cancel()
        lease.grants.forEach { grants.revoke(lease.pluginPackage, it.uri, it.access) }
    }

    /** The number of live leases, for the tests. */
    @Synchronized
    internal fun liveLeases(): Int = leases.size

    private sealed interface Resolution {
        data class Ok(val file: File) : Resolution
        data class Failed(val output: String) : Resolution
    }

    private fun resolve(lookup: GuestPathLookup, path: String, workingDirectory: String, access: TermuxFileAccess): Resolution {
        val found = lookup.lookup(path, workingDirectory)
        return when (access) {
            TermuxFileAccess.Read -> when (found) {
                is GuestLookup.Existing ->
                    if (found.file.isFile) Resolution.Ok(found.file)
                    else Resolution.Failed(refusal(NON_REGULAR, "file", path))
                GuestLookup.Missing, is GuestLookup.Creatable -> Resolution.Failed(refusal(NOT_FOUND, "file", path))
                GuestLookup.Refused -> Resolution.Failed(refusal(NOT_READABLE, "file", path))
            }
            TermuxFileAccess.Write -> when (found) {
                is GuestLookup.Existing ->
                    if (found.file.isFile) Resolution.Ok(found.file)
                    else Resolution.Failed(refusal(NON_REGULAR, "file", path))
                is GuestLookup.Creatable -> Resolution.Ok(found.file)
                GuestLookup.Missing -> Resolution.Failed(refusal(NOT_FOUND, "file parent directory", path.substringBeforeLast('/', "/")))
                GuestLookup.Refused -> Resolution.Failed(refusal(NOT_WRITABLE, "file", path))
            }
        }
    }

    private fun refusal(message: String, vararg args: String): String =
        ERROR_PREFIX + message.format(*args)

    internal companion object {
        /** A lease outlives the plugin's open by a wide margin; a plugin that never opens loses it here. */
        const val LEASE_MILLIS = 60_000L

        /** The prefix of every refusal, as the official client prints its errors. */
        const val ERROR_PREFIX = "ERROR: "

        private const val NOT_FOUND = "The %1\$s not found at path \"%2\$s\"."
        private const val NOT_READABLE = "The %1\$s at path \"%2\$s\" is not readable. Permission Denied."
        private const val NOT_WRITABLE = "The %1\$s at path \"%2\$s\" is not writable. Permission Denied."
        private const val NON_REGULAR = "Non-regular file found at %1\$s path \"%2\$s\"."
        private const val NOT_A_PLUGIN = "The app \"%1\$s\" is not a plugin of this app."
    }
}
