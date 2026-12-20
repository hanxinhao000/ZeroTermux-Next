package dev.zerotermux.environment.data

import android.content.Context
import android.content.pm.PackageManager
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.SystemClock
import java.io.FileDescriptor
import java.io.IOException
import java.util.UUID

/** A connected `LocalSocket`; it owns the descriptor, so closing it closes this app's end only. */
private class LocalApiSocketConnection(private val socket: LocalSocket) : ApiSocketConnection {
    override val descriptor: FileDescriptor get() = socket.fileDescriptor

    override fun sendDescriptor(descriptor: FileDescriptor) {
        // The descriptor travels with the next write; the marker is the byte the termux-api client
        // expects when a descriptor is sent. It is cleared again, or every later write would carry it.
        socket.setFileDescriptorsForSend(arrayOf(descriptor))
        try {
            socket.outputStream.write(DESCRIPTOR_MARKER)
            socket.outputStream.flush()
        } finally {
            socket.setFileDescriptorsForSend(null)
        }
    }

    override fun close() = socket.close()

    private companion object {
        const val DESCRIPTOR_MARKER = '@'.code
    }
}

internal object LocalApiSocketOpener : ApiSocketOpener {
    override fun open(address: ApiSocketAddress): ApiSocketConnection {
        val socket = LocalSocket()
        try {
            socket.connect(
                when (address) {
                    is ApiSocketAddress.Abstract -> LocalSocketAddress(address.name, LocalSocketAddress.Namespace.ABSTRACT)
                    is ApiSocketAddress.Filesystem -> LocalSocketAddress(address.file.path, LocalSocketAddress.Namespace.FILESYSTEM)
                },
            )
        } catch (e: IOException) {
            socket.close()
            throw e
        }
        return LocalApiSocketConnection(socket)
    }
}

/** The one broker of the process: the am socket registers calls with it and the bound service serves them. */
internal object TermuxApiSocketBrokers {
    @Volatile
    private var instance: TermuxApiSocketBroker? = null

    fun get(context: Context): TermuxApiSocketBroker = instance ?: synchronized(this) {
        instance ?: createBroker(context.applicationContext).also { instance = it }
    }

    private fun createBroker(context: Context) = TermuxApiSocketBroker(
        // A plugin is only one of ours when it is signed with this app's key, so a look-alike package gets nothing.
        isOwnPackage = { packageName ->
            context.packageManager.checkSignatures(context.packageName, packageName) == PackageManager.SIGNATURE_MATCH
        },
        opener = LocalApiSocketOpener,
        nextToken = { UUID.randomUUID().toString() },
        now = SystemClock::elapsedRealtime,
    )
}
