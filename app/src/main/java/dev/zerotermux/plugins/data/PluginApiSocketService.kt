package dev.zerotermux.plugins.data

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import dev.zerotermux.environment.ApiSocketChannel
import dev.zerotermux.environment.ApiSocketTransactions
import dev.zerotermux.environment.data.TermuxApiSocketBroker
import dev.zerotermux.environment.data.TermuxApiSocketBrokers

/**
 * Gives the Termux:API plugin the sockets of a `termux-api` call. The plugin cannot connect to
 * them itself (it does not share this app's uid), so it binds this service, presents the lease
 * token of the call and receives the connected descriptor. The manifest guards the service with
 * the signature permission `dev.zerotermux.permission.PLUGIN_FILES`, so only the plugins this
 * app signs bind it, and the broker accepts a lease only from the package it was addressed to.
 * The protocol is in [ApiSocketTransactions].
 */
internal class PluginApiSocketService : Service() {

    override fun onBind(intent: Intent?): IBinder {
        val broker = TermuxApiSocketBrokers.get(this)
        return object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code !in ApiSocketTransactions.CONNECT..ApiSocketTransactions.RELEASE) {
                    return super.onTransact(code, data, reply, flags)
                }
                data.enforceInterface(ApiSocketTransactions.DESCRIPTOR)
                val token = checkNotNull(data.readString()) { "The lease token is missing." }
                val callerPackages = packageManager.getPackagesForUid(getCallingUid()).orEmpty().asList()
                when (code) {
                    ApiSocketTransactions.CONNECT -> connect(broker, token, callerPackages, data, checkNotNull(reply))
                    ApiSocketTransactions.SEND_DESCRIPTOR -> {
                        val descriptor = checkNotNull(data.readFileDescriptor()) { "The descriptor is missing." }
                        descriptor.use { broker.sendDescriptor(token, callerPackages, it.fileDescriptor) }
                        reply?.writeNoException()
                    }
                    else -> {
                        broker.release(token, callerPackages)
                        reply?.writeNoException()
                    }
                }
                return true
            }
        }
    }

    private fun connect(
        broker: TermuxApiSocketBroker,
        token: String,
        callerPackages: List<String>,
        data: Parcel,
        reply: Parcel,
    ) {
        val channel = checkNotNull(ApiSocketChannel.ofCode(data.readInt())) { "Unknown socket." }
        val keep = data.readInt() != 0
        broker.connect(token, callerPackages, channel, keep) { descriptor ->
            reply.writeNoException()
            reply.writeFileDescriptor(descriptor)
        }
    }
}
