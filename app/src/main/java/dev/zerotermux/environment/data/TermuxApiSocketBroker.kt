package dev.zerotermux.environment.data

import dev.zerotermux.environment.AmArguments
import dev.zerotermux.environment.ApiSocketChannel
import dev.zerotermux.environment.TermuxApiSocketIntents
import java.io.File
import java.io.FileDescriptor
import java.io.IOException

/** One connected socket to a `termux-api` client. The Android implementation wraps a `LocalSocket`. */
internal interface ApiSocketConnection : AutoCloseable {
    /** The descriptor of the connected socket, for passing to the plugin. */
    val descriptor: FileDescriptor

    /** Passes [descriptor] to the client as ancillary data with a marker byte, as the official plugin does. */
    @Throws(IOException::class)
    fun sendDescriptor(descriptor: FileDescriptor)
}

/** Connects to the sockets a client listens on. */
internal interface ApiSocketOpener {
    @Throws(IOException::class)
    fun open(address: ApiSocketAddress): ApiSocketConnection
}

/** Where a client listens: an abstract name, or a socket file on the host. */
internal sealed interface ApiSocketAddress {
    data class Abstract(val name: String) : ApiSocketAddress
    data class Filesystem(val file: File) : ApiSocketAddress
}

/**
 * Hands the sockets of `termux-api` calls to the Termux:API plugin.
 *
 * [forward] registers a call that goes to one of this app's plugins and adds a lease token to
 * its arguments. The plugin presents the token to [connect], which connects to the client at that
 * moment (a connection made earlier would start the client's thread that forwards the terminal's
 * input) and gives the plugin the descriptor. A lease is only usable by the package it was
 * addressed to, and each channel is handed over once. The plugin ends the lease with [release];
 * a lease nobody ends is dropped after [ttlMillis], so a plugin that died leaves nothing behind.
 */
internal class TermuxApiSocketBroker(
    private val isOwnPackage: (String) -> Boolean,
    private val opener: ApiSocketOpener,
    private val nextToken: () -> String,
    private val now: () -> Long,
    private val ttlMillis: Long = TTL_MILLIS,
) {
    private class Lease(
        val pluginPackage: String,
        val addresses: Map<ApiSocketChannel, ApiSocketAddress>,
        val createdAt: Long,
    ) {
        val handedOver = HashSet<ApiSocketChannel>()

        /** The output connection, kept only while the plugin sends descriptors through it. */
        var kept: ApiSocketConnection? = null
    }

    private val leases = HashMap<String, Lease>()

    /**
     * Adds a lease to the `am` arguments [args] of a call from the environment at [environmentDir].
     * Arguments that are not a termux-api call to one of the plugins pass through unchanged.
     */
    @Synchronized
    fun forward(args: List<String>, environmentDir: File): TermuxFileBroker.Forwarded {
        val outputIndex = AmArguments.stringExtraValueIndex(args, TermuxApiSocketIntents.OUTPUT_EXTRA)
            ?: return TermuxFileBroker.Forwarded.Ready(args)
        val pluginPackage = AmArguments.targetPackage(args)
        if (pluginPackage == null || !isOwnPackage(pluginPackage)) return TermuxFileBroker.Forwarded.Ready(args)

        val addresses = LinkedHashMap<ApiSocketChannel, ApiSocketAddress>()
        addresses[ApiSocketChannel.Output] = addressOf(args[outputIndex], environmentDir)
            ?: return TermuxFileBroker.Forwarded.Refused(refusal(args[outputIndex]))
        AmArguments.stringExtraValueIndex(args, TermuxApiSocketIntents.INPUT_EXTRA)?.let { index ->
            addresses[ApiSocketChannel.Input] = addressOf(args[index], environmentDir)
                ?: return TermuxFileBroker.Forwarded.Refused(refusal(args[index]))
        }

        dropExpired()
        val token = nextToken()
        leases[token] = Lease(pluginPackage, addresses, now())
        return TermuxFileBroker.Forwarded.Ready(args + listOf("--es", TermuxApiSocketIntents.LEASE_EXTRA, token))
    }

    /**
     * Connects [channel] of the lease [token] and passes the connected descriptor to [handOver]
     * (which writes it into the reply). [callerPackages] are the packages of the calling uid.
     * With [keep] the output connection stays open for [sendDescriptor] until [release]; without
     * it the main app's end is closed as soon as the descriptor is handed over, so the client
     * sees the end of the output when the plugin closes its own.
     */
    @Synchronized
    fun connect(
        token: String,
        callerPackages: Collection<String>,
        channel: ApiSocketChannel,
        keep: Boolean,
        handOver: (FileDescriptor) -> Unit,
    ) {
        val lease = leaseOf(token, callerPackages)
        val address = lease.addresses[channel] ?: throw IllegalStateException("The call has no $channel socket.")
        check(!keep || channel == ApiSocketChannel.Output) { "Only the output socket carries descriptors." }
        check(lease.handedOver.add(channel)) { "The $channel socket was already handed over." }
        val connection = try {
            opener.open(address)
        } catch (e: IOException) {
            // The plugin tells a refused connection from the system's own message by this prefix.
            throw IllegalStateException(IO_ERROR_PREFIX + e.message, e)
        }
        if (keep) lease.kept = connection
        try {
            handOver(connection.descriptor)
        } finally {
            if (!keep) connection.close()
        }
    }

    /** Passes [descriptor] to the client through the output connection that [connect] kept. */
    @Synchronized
    fun sendDescriptor(token: String, callerPackages: Collection<String>, descriptor: FileDescriptor) {
        val connection = leaseOf(token, callerPackages).kept
            ?: throw IllegalStateException("The output socket was not opened for descriptors.")
        try {
            connection.sendDescriptor(descriptor)
        } catch (e: IOException) {
            throw IllegalStateException(IO_ERROR_PREFIX + e.message, e)
        }
    }

    /** Ends the lease [token]; a token that is not live (already ended or expired) does nothing. */
    @Synchronized
    fun release(token: String, callerPackages: Collection<String>) {
        val lease = leases[token] ?: return
        if (lease.pluginPackage !in callerPackages) throw SecurityException(NOT_THE_PLUGIN)
        leases.remove(token)
        lease.kept?.close()
    }

    /** The number of live leases, for the tests. */
    @Synchronized
    internal fun liveLeases(): Int = leases.size

    private fun leaseOf(token: String, callerPackages: Collection<String>): Lease {
        val lease = leases[token] ?: throw IllegalStateException("The call is not live.")
        if (lease.pluginPackage !in callerPackages) throw SecurityException(NOT_THE_PLUGIN)
        return lease
    }

    private fun dropExpired() {
        val limit = now() - ttlMillis
        val expired = leases.filterValues { it.createdAt < limit }.keys.toList()
        expired.forEach { leases.remove(it)?.kept?.close() }
    }

    /** A name is abstract; a path is a guest path in the environment and becomes the host's file. */
    private fun addressOf(value: String, environmentDir: File): ApiSocketAddress? {
        if (!value.startsWith("/")) return ApiSocketAddress.Abstract(value)
        val found = GuestPathLookup(environmentDir).lookup(value)
        return (found as? GuestLookup.Existing)?.let { ApiSocketAddress.Filesystem(it.file) }
    }

    private fun refusal(address: String): String =
        TermuxFileBroker.ERROR_PREFIX + "The socket at \"$address\" is not inside the environment."

    internal companion object {
        /** A call's sockets are connected within seconds; an hour is far beyond any command that waits for a person. */
        const val TTL_MILLIS = 60 * 60 * 1000L

        /** Marks the message of a failed connection so the plugin can rebuild the `IOException`. */
        const val IO_ERROR_PREFIX = "java.io.IOException: "

        private const val NOT_THE_PLUGIN = "The lease belongs to another app."
    }
}
