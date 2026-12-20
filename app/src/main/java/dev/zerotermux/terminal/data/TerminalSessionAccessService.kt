package dev.zerotermux.terminal.data

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.environment.data.EnvironmentRecords
import dev.zerotermux.environment.data.RuntimeProfiles
import dev.zerotermux.environment.data.defaultTermuxEnvironment
import dev.zerotermux.environment.data.readEnvironmentRecords
import dev.zerotermux.environment.profileFor
import dev.zerotermux.terminal.ObservableTransport
import dev.zerotermux.terminal.TerminalSize
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Lets a plugin app (Termux:Float) show a session that runs here: the plugin binds this service,
 * asks for a session in the default Termux environment and gets one byte stream back, the
 * session's output and its input, through [SessionAccessBridge] and the session's fan-out
 * observer. The service only wraps the binder; sessions are [SessionHost] sessions like every
 * other, and a plugin cannot reach any session it did not open. Binding needs the signature
 * permission [SessionAccessProtocol.PERMISSION].
 */
internal class TerminalSessionAccessService : Service() {

    private class Client(val replyTo: Messenger) {
        var sessionId: Long? = null
        var bridge: SessionAccessBridge? = null
        var death: IBinder.DeathRecipient? = null
        var closed = false
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val clients = HashMap<IBinder, Client>()
    private val messenger = Messenger(Handler(Looper.getMainLooper()) { message -> handle(message); true })

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onDestroy() {
        val all = synchronized(clients) { clients.values.toList() }
        all.forEach { end(it, closeSession = true) }
        scope.cancel()
        super.onDestroy()
    }

    private fun handle(message: Message) {
        val replyTo = message.replyTo ?: return
        when (message.what) {
            SessionAccessProtocol.MSG_OPEN -> open(replyTo, message)
            SessionAccessProtocol.MSG_RESIZE -> client(replyTo)?.let { resize(it, message) }
            SessionAccessProtocol.MSG_CLOSE -> client(replyTo)?.let { end(it, closeSession = true) }
            else -> Log.w(TAG, "unknown message ${message.what}")
        }
    }

    private fun client(replyTo: Messenger): Client? = synchronized(clients) { clients[replyTo.binder] }

    private fun open(replyTo: Messenger, message: Message) {
        // One session per plugin: a second request replaces the first.
        client(replyTo)?.let { end(it, closeSession = true) }
        val client = Client(replyTo)
        val death = IBinder.DeathRecipient { end(client, closeSession = true) }
        try {
            replyTo.binder.linkToDeath(death, 0)
        } catch (e: RemoteException) {
            Log.w(TAG, "the plugin died before its session opened", e)
            return
        }
        client.death = death
        synchronized(clients) { clients[replyTo.binder] = client }
        val (columns, rows) = SessionAccessProtocol.clampSize(message.arg1, message.arg2)
        val size = TerminalSize(
            columns,
            rows,
            message.data.getInt(SessionAccessProtocol.KEY_CELL_WIDTH) * columns,
            message.data.getInt(SessionAccessProtocol.KEY_CELL_HEIGHT) * rows,
        )
        scope.launch { start(client, size) }
    }

    private fun start(client: Client, size: TerminalSize) {
        val records = readEnvironmentRecords(getSharedPreferences("environments", MODE_PRIVATE)) as? EnvironmentRecords.Loaded
        val environment = records?.let { defaultTermuxEnvironment(it.environments) }
        if (environment == null) {
            fail(client, SessionAccessProtocol.FAILED_NO_ENVIRONMENT)
            return
        }
        val host = RealSessions.host(this)
        val sessionId = NEXT_SESSION_ID.incrementAndGet()
        val session = TerminalSession(sessionId, environment.id, 0, "", null, System.currentTimeMillis())
        val profile = RuntimeProfiles.store(this).profiles.value.profileFor(environment)
        val transport = host.transport(session, environment, profile) as? ObservableTransport
        if (transport == null) {
            host.close(sessionId)
            fail(client, SessionAccessProtocol.FAILED_CANNOT_START)
            return
        }
        val streams = ParcelFileDescriptor.createSocketPair()
        val local = streams[0]
        val streamsClosed = AtomicBoolean(false)
        val bridge = SessionAccessBridge(
            transport = transport,
            input = FileInputStream(local.fileDescriptor),
            output = FileOutputStream(local.fileDescriptor),
            scope = scope,
            // A read blocked on the socket only returns once the socket is shut down.
            closeStreams = {
                if (streamsClosed.compareAndSet(false, true)) {
                    try {
                        Os.shutdown(local.fileDescriptor, OsConstants.SHUT_RDWR)
                    } catch (e: ErrnoException) {
                        Log.w(TAG, "the session stream was already shut down", e)
                    }
                    try {
                        local.close()
                    } catch (e: IOException) {
                        Log.w(TAG, "the session stream did not close cleanly", e)
                    }
                }
            },
            onEnded = { reason -> ended(client, reason) },
        )
        synchronized(clients) {
            if (client.closed) {
                host.close(sessionId)
                bridge.close()
                streams[1].close()
                return
            }
            client.sessionId = sessionId
            client.bridge = bridge
        }
        transport.resize(size)
        val reply = Message.obtain(null, SessionAccessProtocol.MSG_OPENED)
        reply.data = Bundle().apply { putParcelable(SessionAccessProtocol.KEY_STREAM, streams[1]) }
        send(client, reply)
        // The binder transaction carries its own copy of the remote end.
        streams[1].close()
        bridge.start()
    }

    private fun resize(client: Client, message: Message) {
        val (columns, rows) = SessionAccessProtocol.clampSize(message.arg1, message.arg2)
        val cellWidth = message.data.getInt(SessionAccessProtocol.KEY_CELL_WIDTH)
        val cellHeight = message.data.getInt(SessionAccessProtocol.KEY_CELL_HEIGHT)
        client.bridge?.resize(TerminalSize(columns, rows, cellWidth * columns, cellHeight * rows))
    }

    private fun fail(client: Client, reason: Int) {
        send(client, Message.obtain(null, SessionAccessProtocol.MSG_FAILED, reason, 0))
        end(client, closeSession = false)
    }

    private fun ended(client: Client, reason: SessionAccessEnd) {
        when (reason) {
            is SessionAccessEnd.Exited -> send(client, Message.obtain(null, SessionAccessProtocol.MSG_EXITED, reason.status, 0))
            SessionAccessEnd.Overflowed ->
                send(client, Message.obtain(null, SessionAccessProtocol.MSG_EXITED, SessionAccessProtocol.STATUS_OUTPUT_LOST, 0))
            SessionAccessEnd.Detached -> Unit
        }
        end(client, closeSession = true)
    }

    private fun end(client: Client, closeSession: Boolean) {
        val sessionId: Long?
        val bridge: SessionAccessBridge?
        synchronized(clients) {
            if (client.closed) return
            client.closed = true
            clients.remove(client.replyTo.binder)
            sessionId = client.sessionId
            bridge = client.bridge
        }
        client.death?.let { client.replyTo.binder.unlinkToDeath(it, 0) }
        bridge?.close()
        if (closeSession && sessionId != null) RealSessions.host(this).close(sessionId)
    }

    private fun send(client: Client, message: Message) {
        try {
            client.replyTo.send(message)
        } catch (e: RemoteException) {
            Log.w(TAG, "the plugin is gone", e)
            end(client, closeSession = true)
        }
    }

    private companion object {
        const val TAG = "SessionAccess"

        /** Above the ids the app's own sessions count up from, so the two never meet. */
        val NEXT_SESSION_ID = AtomicLong(1L shl 52)
    }
}
